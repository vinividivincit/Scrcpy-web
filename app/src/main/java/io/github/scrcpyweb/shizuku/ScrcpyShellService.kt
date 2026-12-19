package io.github.scrcpyweb.shizuku

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process (typically UID 2000 shell).
 *
 * Launches upstream scrcpy-server-v3.3.1 via app_process, connects to its
 * abstract LocalSockets from the shell domain (avoiding SELinux cross-domain
 * denials on Android 10–16), and bridges them to MirrorService over an
 * authenticated 127.0.0.1 loopback TCP server.
 */
@Keep
class ScrcpyShellService : IScrcpyShellService.Stub {

    companion object {
        private const val SERVER_JAR_PATH = "/data/local/tmp/scrcpyweb-server.jar"
        private const val SCRCPY_VERSION = "3.3.1"
        private const val MAX_LOG_LINES = 120
        private const val CONNECT_TIMEOUT_MS = 6000L
        private const val CONNECT_RETRY_DELAY_MS = 50L
        private const val SECRET_BYTES = 32
        private const val SECRET_HEX_LEN = SECRET_BYTES * 2
    }

    private val random = SecureRandom()
    private val stateLock = Any()
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    private val logLock = Any()

    private var serverProcess: java.lang.Process? = null
    private var videoLocalSocket: LocalSocket? = null
    private var audioLocalSocket: LocalSocket? = null
    private var controlLocalSocket: LocalSocket? = null
    private var loopbackServer: ServerSocket? = null
    private val activeClientSockets = CopyOnWriteArrayList<Socket>()
    private val running = AtomicBoolean(false)

    @Keep
    constructor() : super()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        stopScrcpyBridge()
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun installServerJar(jarBytes: ByteArray?): Boolean {
        if (jarBytes == null || jarBytes.isEmpty()) {
            appendLog("installServerJar: empty payload")
            return false
        }
        return try {
            val target = File(SERVER_JAR_PATH)
            val tmp = File("$SERVER_JAR_PATH.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(jarBytes)
                fos.fd.sync()
            }
            tmp.setReadable(true, false)
            if (target.exists()) {
                target.delete()
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { fos ->
                    fos.write(jarBytes)
                    fos.fd.sync()
                }
                tmp.delete()
            }
            target.setReadable(true, false)
            appendLog("Installed scrcpy-server (${jarBytes.size} bytes) to $SERVER_JAR_PATH")
            true
        } catch (t: Throwable) {
            appendLog("installServerJar failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    override fun startScrcpyBridge(
        maxSize: Int,
        videoBitRate: Int,
        maxFps: Int,
        audioEnabled: Boolean,
        stayAwake: Boolean,
        powerOffOnClose: Boolean,
        extraArgs: String?
    ): String {
        synchronized(stateLock) {
            stopLocked()

            val jarFile = File(SERVER_JAR_PATH)
            if (!jarFile.exists() || jarFile.length() == 0L) {
                return JSONObject().put("error", "scrcpy-server jar not installed").toString()
            }

            // 31-bit non-negative scid
            val scidInt = random.nextInt() and 0x7FFFFFFF
            val scidHex = String.format(Locale.US, "%08x", scidInt)
            val socketName = "scrcpy_$scidHex"
            val secretBytes = ByteArray(SECRET_BYTES).also { random.nextBytes(it) }
            val secretHex = secretBytes.joinToString("") { "%02x".format(it) }
            val expectedSecret = secretHex.toByteArray(StandardCharsets.US_ASCII)

            val cmd = mutableListOf(
                "app_process",
                "/",
                "com.genymobile.scrcpy.Server",
                SCRCPY_VERSION,
                "scid=$scidHex",
                "log_level=info",
                "tunnel_forward=true",
                "video=true",
                "video_codec=h264",
                "video_codec_options=i-frame-interval=2",
                "video_bit_rate=$videoBitRate",
                "audio=$audioEnabled",
                "audio_codec=opus",
                "audio_source=output",
                "control=true",
                "send_device_meta=true",
                "send_frame_meta=true",
                "send_dummy_byte=true",
                "send_codec_meta=true",
                "clipboard_autosync=true",
                "stay_awake=$stayAwake",
                "power_off_on_close=$powerOffOnClose",
                "cleanup=false"
            )
            if (maxSize > 0) {
                cmd.add("max_size=$maxSize")
            }
            if (maxFps > 0) {
                cmd.add("max_fps=$maxFps")
            }
            if (!extraArgs.isNullOrBlank()) {
                extraArgs.trim().split(Regex("\\s+")).forEach { token ->
                    if (token.contains('=')) {
                        cmd.add(token)
                    }
                }
            }

            appendLog("Starting scrcpy-server scid=$scidHex uid=${Process.myUid()} audio=$audioEnabled")

            val proc: java.lang.Process
            try {
                val pb = ProcessBuilder(cmd)
                pb.environment()["CLASSPATH"] = SERVER_JAR_PATH
                pb.redirectErrorStream(true)
                proc = pb.start()
            } catch (t: Throwable) {
                appendLog("Failed to launch app_process: ${t.message}")
                return JSONObject().put("error", "Failed to launch app_process: ${t.message}").toString()
            }

            serverProcess = proc
            startLogPump(proc.inputStream)

            // Connect abstract LocalSockets from the shell domain.
            val vSock: LocalSocket
            val aSock: LocalSocket?
            val cSock: LocalSocket
            try {
                vSock = connectAbstractSocketWithRetry(socketName, proc, CONNECT_TIMEOUT_MS)
                aSock = if (audioEnabled) {
                    connectAbstractSocketWithRetry(socketName, proc, CONNECT_TIMEOUT_MS)
                } else {
                    null
                }
                cSock = connectAbstractSocketWithRetry(socketName, proc, CONNECT_TIMEOUT_MS)
            } catch (t: Throwable) {
                appendLog("Failed to connect scrcpy abstract sockets: ${t.message}")
                stopLocked()
                return JSONObject().put("error", "Socket connect failed: ${t.message}").toString()
            }

            videoLocalSocket = vSock
            audioLocalSocket = aSock
            controlLocalSocket = cSock

            val server = try {
                val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                ServerSocket(0, 8, ipv4Loopback)
            } catch (t: Throwable) {
                appendLog("Failed to bind loopback server: ${t.message}")
                stopLocked()
                return JSONObject().put("error", "Loopback bind failed: ${t.message}").toString()
            }

            loopbackServer = server
            running.set(true)

            startAcceptLoop(server, expectedSecret, vSock, aSock, cSock)

            val port = server.localPort
            appendLog("Loopback bridge ready on 127.0.0.1:$port")
            return JSONObject()
                .put("port", port)
                .put("secret", secretHex)
                .put("audioRequested", audioEnabled)
                .put("scid", scidHex)
                .toString()
        }
    }

    override fun stopScrcpyBridge() {
        synchronized(stateLock) {
            stopLocked()
        }
    }

    override fun isRunning(): Boolean {
        val proc = serverProcess
        return running.get() && proc != null && proc.isAlive
    }

    override fun getLastLogs(): String {
        synchronized(logLock) {
            return logLines.joinToString("\n")
        }
    }

    private fun stopLocked() {
        running.set(false)

        try {
            loopbackServer?.close()
        } catch (_: Throwable) {
        }
        loopbackServer = null

        for (sock in activeClientSockets) {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
        activeClientSockets.clear()

        closeQuietly(videoLocalSocket)
        videoLocalSocket = null
        closeQuietly(audioLocalSocket)
        audioLocalSocket = null
        closeQuietly(controlLocalSocket)
        controlLocalSocket = null

        val proc = serverProcess
        serverProcess = null
        if (proc != null) {
            try {
                proc.destroy()
                proc.waitFor()
            } catch (_: Throwable) {
                try {
                    proc.destroyForcibly()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun connectAbstractSocketWithRetry(
        name: String,
        proc: java.lang.Process,
        timeoutMs: Long
    ): LocalSocket {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: IOException? = null
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                val exit = try {
                    proc.exitValue()
                } catch (_: Throwable) {
                    -1
                }
                throw IOException("scrcpy-server exited early (code=$exit). Logs: ${getLastLogs().takeLast(300)}")
            }
            val sock = LocalSocket()
            try {
                sock.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                return sock
            } catch (e: IOException) {
                lastError = e
                closeQuietly(sock)
                Thread.sleep(CONNECT_RETRY_DELAY_MS)
            }
        }
        throw IOException("Timed out connecting to localabstract:$name (${lastError?.message})")
    }

    private fun startAcceptLoop(
        server: ServerSocket,
        expectedSecret: ByteArray,
        videoSock: LocalSocket,
        audioSock: LocalSocket?,
        controlSock: LocalSocket
    ) {
        val expectedChannels = if (audioSock != null) 3 else 2
        thread(name = "scrcpy-bridge-accept", isDaemon = true) {
            var accepted = 0
            try {
                while (running.get() && accepted < expectedChannels) {
                    val client = server.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = 5000

                    val input = client.getInputStream()
                    val header = ByteArray(SECRET_HEX_LEN + 1)
                    if (!readFully(input, header)) {
                        client.close()
                        continue
                    }
                    val providedSecret = header.copyOfRange(0, SECRET_HEX_LEN)
                    if (!MessageDigest.isEqual(providedSecret, expectedSecret)) {
                        appendLog("Rejected unauthorized loopback connection")
                        client.close()
                        continue
                    }
                    client.soTimeout = 0

                    val channel = header[SECRET_HEX_LEN].toInt().toChar()
                    val target: LocalSocket? = when (channel) {
                        'V' -> videoSock
                        'A' -> audioSock
                        'C' -> controlSock
                        else -> null
                    }
                    if (target == null) {
                        client.close()
                        continue
                    }

                    activeClientSockets.add(client)
                    accepted++
                    bridgeSockets(channel, client, target)
                }
            } catch (_: Throwable) {
                // Server socket closed on shutdown
            } finally {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun bridgeSockets(channel: Char, tcp: Socket, local: LocalSocket) {
        // Local -> TCP (video, audio, device control messages)
        thread(name = "scrcpy-pump-$channel-out", isDaemon = true) {
            try {
                copyStream(local.inputStream, tcp.getOutputStream())
            } catch (_: Throwable) {
            } finally {
                closeQuietly(tcp)
                closeQuietly(local)
            }
        }

        // Only control channel carries TCP -> Local traffic (control messages)
        if (channel == 'C') {
            thread(name = "scrcpy-pump-$channel-in", isDaemon = true) {
                try {
                    copyStream(tcp.getInputStream(), local.outputStream)
                } catch (_: Throwable) {
                } finally {
                    closeQuietly(tcp)
                    closeQuietly(local)
                }
            }
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (running.get()) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }

    private fun readFully(input: InputStream, dest: ByteArray): Boolean {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun startLogPump(input: InputStream) {
        thread(name = "scrcpy-server-log", isDaemon = true) {
            try {
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        appendLog("[scrcpy] $line")
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun appendLog(line: String) {
        runCatching { android.util.Log.i("ScrcpyShell", line) }
        synchronized(logLock) {
            if (logLines.size >= MAX_LOG_LINES) {
                logLines.removeFirst()
            }
            logLines.addLast(line)
        }
    }

    private fun closeQuietly(socket: LocalSocket?) {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }
}
