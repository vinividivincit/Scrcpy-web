package io.github.scrcpyweb.server

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

interface WebServerListener {
    fun onClientConnected(client: WebSocketConnection)
    fun onClientDisconnected(client: WebSocketConnection)
    fun onClientBinaryMessage(client: WebSocketConnection, data: ByteArray)
    fun onClientTextMessage(client: WebSocketConnection, text: String)
}

/**
 * Dual-stack embedded HTTP + HTTPS + WebSocket server.
 * Zero external HTTP framework dependencies.
 */
class EmbeddedWebServer(
    private val httpPort: Int,
    private val httpsPort: Int,
    private val sslContext: SSLContext?,
    private val authManager: AuthManager,
    private val assetLoader: (String) -> ByteArray?,
    private val listener: WebServerListener,
    private val caCertPem: ByteArray? = null
) {
    private val running = AtomicBoolean(false)
    private var httpServerSocket: ServerSocket? = null
    private var httpsServerSocket: ServerSocket? = null
    private val clients = CopyOnWriteArraySet<WebSocketConnection>()

    var actualHttpPort: Int = httpPort
        private set

    var actualHttpsPort: Int = httpsPort
        private set

    val clientCount: Int
        get() = clients.size

    fun start() {
        if (running.getAndSet(true)) return

        val http = ServerSocket()
        http.reuseAddress = true
        http.bind(InetSocketAddress(httpPort))
        httpServerSocket = http
        actualHttpPort = http.localPort
        startAcceptLoop(http, isHttps = false)

        if (sslContext != null) {
            val https = sslContext.serverSocketFactory.createServerSocket()
            https.reuseAddress = true
            https.bind(InetSocketAddress(httpsPort))
            httpsServerSocket = https
            actualHttpsPort = https.localPort
            startAcceptLoop(https, isHttps = true)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            httpServerSocket?.close()
        } catch (_: Throwable) {
        }
        httpServerSocket = null

        try {
            httpsServerSocket?.close()
        } catch (_: Throwable) {
        }
        httpsServerSocket = null

        for (client in clients) {
            client.close()
        }
        clients.clear()
    }

    fun broadcastBinary(data: ByteArray) {
        for (client in clients) {
            if (!client.sendBinary(data)) {
                clients.remove(client)
            }
        }
    }

    fun broadcastText(text: String) {
        for (client in clients) {
            if (!client.sendText(text)) {
                clients.remove(client)
            }
        }
    }

    private fun startAcceptLoop(serverSocket: ServerSocket, isHttps: Boolean) {
        val label = if (isHttps) "https" else "http"
        thread(name = "scrcpyweb-$label-accept", isDaemon = true) {
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break else continue
                }
                thread(name = "scrcpyweb-$label-conn", isDaemon = true) {
                    handleConnection(socket, isHttps)
                }
            }
        }
    }

    private fun handleConnection(socket: Socket, isHttps: Boolean) {
        var upgradedToWs = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()
            val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"

            // WebSocket upgrade route
            if (path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val token = query["token"]
                if (!authManager.isValidToken(token)) {
                    writeHttpResponse(output, 401, "Unauthorized", "application/json", """{"error":"unauthorized"}""".toByteArray())
                    return
                }
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    writeHttpResponse(output, 400, "Bad Request", "text/plain", "Missing Sec-WebSocket-Key".toByteArray())
                    return
                }

                val accept = WebSocketConnection.computeAcceptKey(wsKey)
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
                }
                output.write(handshake.toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                socket.soTimeout = 0

                val ws = WebSocketConnection(socket, DataInputStream(input), output, remoteIp)
                clients.add(ws)
                upgradedToWs = true
                listener.onClientConnected(ws)

                ws.readLoop(
                    onBinary = { data -> listener.onClientBinaryMessage(ws, data) },
                    onText = { text -> listener.onClientTextMessage(ws, text) },
                    onClose = {
                        clients.remove(ws)
                        listener.onClientDisconnected(ws)
                    }
                )
                return
            }

            // API routes
            if (path == "/api/info" && method == "GET") {
                val body = JSONObject()
                    .put("app", "ScrcpyWeb")
                    .put("requirePin", authManager.requirePin)
                    .put("httpPort", actualHttpPort)
                    .put("httpsPort", actualHttpsPort)
                    .put("isHttps", isHttps)
                    .toString()
                    .toByteArray(StandardCharsets.UTF_8)
                writeHttpResponse(output, 200, "OK", "application/json", body)
                return
            }

            if (path == "/api/auth" && method == "POST") {
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength < 0 || contentLength > 4096) {
                    writeHttpResponse(output, 400, "Bad Request", "application/json", """{"error":"bad_body"}""".toByteArray())
                    return
                }
                val reqBytes = ByteArray(contentLength)
                readFully(input, reqBytes)
                val submittedPin = try {
                    JSONObject(String(reqBytes, StandardCharsets.UTF_8)).optString("pin", "")
                } catch (_: Throwable) {
                    ""
                }
                when (val result = authManager.authenticateWithPin(remoteIp, submittedPin)) {
                    is AuthManager.AuthResult.Success -> {
                        val body = JSONObject().put("token", result.token).toString().toByteArray(StandardCharsets.UTF_8)
                        writeHttpResponse(output, 200, "OK", "application/json", body)
                    }
                    is AuthManager.AuthResult.InvalidPin -> {
                        writeHttpResponse(output, 401, "Unauthorized", "application/json", """{"error":"invalid_pin"}""".toByteArray())
                    }
                    is AuthManager.AuthResult.RateLimited -> {
                        writeHttpResponse(output, 429, "Too Many Requests", "application/json", """{"error":"rate_limited"}""".toByteArray())
                    }
                }
                return
            }

            // Local Root CA download route (for optional trust on personal PCs)
            if (path == "/ca.crt" && (method == "GET" || method == "HEAD")) {
                val pem = caCertPem
                if (pem == null || pem.isEmpty()) {
                    writeHttpResponse(output, 404, "Not Found", "text/plain", "CA certificate not available".toByteArray())
                } else {
                    writeHttpResponse(
                        output,
                        200,
                        "OK",
                        "application/x-x509-ca-cert",
                        if (method == "HEAD") ByteArray(0) else pem,
                        mapOf("Content-Disposition" to "attachment; filename=\"scrcpyweb-ca.crt\"")
                    )
                }
                return
            }

            // Static assets from assets/web/
            if (method == "GET" || method == "HEAD") {
                val cleanPath = sanitizePath(path)
                if (cleanPath == null) {
                    writeHttpResponse(output, 400, "Bad Request", "text/plain", "Bad path".toByteArray())
                    return
                }
                val assetData = assetLoader(cleanPath)
                if (assetData == null) {
                    writeHttpResponse(output, 404, "Not Found", "text/plain", "Not Found".toByteArray())
                    return
                }
                writeHttpResponse(
                    output,
                    200,
                    "OK",
                    contentTypeFor(cleanPath),
                    if (method == "HEAD") ByteArray(0) else assetData
                )
                return
            }

            writeHttpResponse(output, 405, "Method Not Allowed", "text/plain", "Method Not Allowed".toByteArray())
        } catch (_: Throwable) {
            // Connection closed or malformed request
        } finally {
            if (!upgradedToWs) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun sanitizePath(rawPath: String): String? {
        val target = if (rawPath == "/" || rawPath.isEmpty()) "index.html" else rawPath.trimStart('/')
        if (target.contains("..") || target.contains('\\') || target.contains('\u0000')) {
            return null
        }
        return target
    }

    private fun contentTypeFor(path: String): String = when {
        path.endsWith(".html") -> "text/html; charset=utf-8"
        path.endsWith(".css") -> "text/css; charset=utf-8"
        path.endsWith(".js") || path.endsWith(".mjs") -> "application/javascript; charset=utf-8"
        path.endsWith(".json") -> "application/json; charset=utf-8"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".ico") -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private fun writeHttpResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-cache\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0) null else out.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val arr = out.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.US_ASCII)
            }
            if (out.size() > 8192) throw IOException("HTTP line too long")
            out.write(b)
            prev = b
        }
    }

    private fun readFully(input: BufferedInputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n <= 0) throw IOException("Unexpected EOF reading request body")
            offset += n
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (query.isEmpty()) return map
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }
}
