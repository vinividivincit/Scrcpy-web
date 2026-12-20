package io.github.scrcpyweb.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.scrcpyweb.AppConfig
import io.github.scrcpyweb.LogBuffer
import io.github.scrcpyweb.MainActivity
import io.github.scrcpyweb.NetworkUtils
import io.github.scrcpyweb.R
import io.github.scrcpyweb.scrcpy.ScrcpyProtocol
import io.github.scrcpyweb.scrcpy.ScrcpySession
import io.github.scrcpyweb.scrcpy.ScrcpySessionListener
import io.github.scrcpyweb.server.AuthManager
import io.github.scrcpyweb.server.EmbeddedWebServer
import io.github.scrcpyweb.server.SelfSignedCertGenerator
import io.github.scrcpyweb.server.WebServerListener
import io.github.scrcpyweb.server.WebSocketConnection
import io.github.scrcpyweb.shizuku.ShizukuController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

data class MirrorServiceState(
    val running: Boolean = false,
    val httpUrl: String = "",
    val httpsUrl: String = "",
    val pin: String = "",
    val quickToken: String = "",
    val requirePin: Boolean = true,
    val viewerCount: Int = 0,
    val resolution: String = "",
    val audioActive: Boolean = false,
    val lastError: String? = null
)

class MirrorService : Service() {

    companion object {
        const val ACTION_START = "io.github.scrcpyweb.START"
        const val ACTION_STOP = "io.github.scrcpyweb.STOP"
        const val ACTION_REGEN_PIN = "io.github.scrcpyweb.REGEN_PIN"

        private const val CHANNEL_ID = "scrcpyweb_server"
        private const val NOTIFICATION_ID = 4201
        private const val IDLE_STOP_GRACE_MS = 3000L

        private val _state = MutableStateFlow(MirrorServiceState())
        val state: StateFlow<MirrorServiceState> = _state.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, MirrorService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_STOP))
        }

        fun regeneratePin(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_REGEN_PIN))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var appConfig: AppConfig
    private lateinit var shizukuController: ShizukuController
    private lateinit var authManager: AuthManager

    private var webServer: EmbeddedWebServer? = null
    private var scrcpySession: ScrcpySession? = null
    private var sessionStartLock = Any()
    private var idleStopJob: Job? = null
    private var isStarted = false

    override fun onCreate() {
        super.onCreate()
        appConfig = AppConfig(this)
        authManager = AuthManager(appConfig.load().requirePin)
        shizukuController = ShizukuController(this).also { it.register() }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_REGEN_PIN -> {
                val (pin, quick) = authManager.regeneratePin()
                LogBuffer.log("PIN regenerated")
                _state.value = _state.value.copy(pin = pin, quickToken = quick)
                updateNotification()
                return START_STICKY
            }
            ACTION_START, null -> {
                if (!isStarted) {
                    startServerForeground()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopServerInternal()
        shizukuController.unregister()
        scope.cancel()
        super.onDestroy()
    }

    private fun startServerForeground() {
        val settings = appConfig.load()
        authManager.requirePin = settings.requirePin

        val initialNotif = buildNotification("Starting server…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, initialNotif)
        }

        isStarted = true
        scope.launch {
            try {
                val lanIps = NetworkUtils.getLanIpv4Addresses()
                val primaryIp = lanIps.firstOrNull() ?: "127.0.0.1"
                val tls = SelfSignedCertGenerator.loadOrGenerate(filesDir, lanIps)

                val server = EmbeddedWebServer(
                    httpPort = settings.httpPort,
                    httpsPort = settings.httpsPort,
                    sslContext = tls.sslContext,
                    authManager = authManager,
                    assetLoader = { path -> loadWebAsset(path) },
                    listener = serverListener,
                    caCertPem = tls.caPem().toByteArray(Charsets.UTF_8)
                )
                server.start()
                webServer = server

                val httpUrl = "http://$primaryIp:${server.actualHttpPort}"
                val httpsUrl = "https://$primaryIp:${server.actualHttpsPort}"
                LogBuffer.log("Web server started: $httpsUrl (HTTP fallback: $httpUrl)")

                _state.value = MirrorServiceState(
                    running = true,
                    httpUrl = httpUrl,
                    httpsUrl = httpsUrl,
                    pin = authManager.currentPin,
                    quickToken = authManager.quickToken,
                    requirePin = settings.requirePin,
                    viewerCount = 0
                )
                updateNotification()
            } catch (t: Throwable) {
                LogBuffer.log("Failed to start web server: ${t.message}")
                _state.value = _state.value.copy(running = false, lastError = t.message)
                stopServerAndSelf()
            }
        }
    }

    private fun loadWebAsset(path: String): ByteArray? {
        return try {
            assets.open("web/$path").use { it.readBytes() }
        } catch (_: Throwable) {
            null
        }
    }

    private val serverListener = object : WebServerListener {
        override fun onClientConnected(client: WebSocketConnection) {
            idleStopJob?.cancel()
            idleStopJob = null
            val count = webServer?.clientCount ?: 1
            LogBuffer.log("Browser connected from ${client.remoteAddress} (viewers=$count)")
            _state.value = _state.value.copy(viewerCount = count)
            updateNotification()

            scope.launch {
                val session = ensureScrcpySession()
                if (session != null) {
                    client.sendText(session.buildHelloJson())
                    session.latestVideoConfigFrame?.let { client.sendBinary(it) }
                    session.latestVideoKeyFrame?.let { client.sendBinary(it) }
                    session.latestAudioConfigFrame?.let { client.sendBinary(it) }
                    if (count > 1) {
                        session.requestResetVideo()
                    }
                } else {
                    client.sendText(
                        JSONObject()
                            .put("type", "error")
                            .put("message", _state.value.lastError ?: "Failed to start scrcpy via Shizuku")
                            .toString()
                    )
                }
            }
        }

        override fun onClientDisconnected(client: WebSocketConnection) {
            val count = webServer?.clientCount ?: 0
            LogBuffer.log("Browser disconnected (viewers=$count)")
            _state.value = _state.value.copy(viewerCount = count)
            updateNotification()
            if (count == 0) {
                idleStopJob?.cancel()
                idleStopJob = scope.launch {
                    delay(IDLE_STOP_GRACE_MS)
                    if ((webServer?.clientCount ?: 0) == 0) {
                        LogBuffer.log("No viewers connected; stopping scrcpy-server to save battery")
                        stopScrcpySessionOnly()
                    }
                }
            }
        }

        override fun onClientBinaryMessage(client: WebSocketConnection, data: ByteArray) {
            if (data.size < 2) return
            if (data[0] == ScrcpyProtocol.WS_CHAN_CONTROL) {
                val payload = data.copyOfRange(1, data.size)
                scrcpySession?.sendControlMessage(payload)
            }
        }

        override fun onClientTextMessage(client: WebSocketConnection, text: String) {
            try {
                val obj = JSONObject(text)
                when (obj.optString("type")) {
                    "ping" -> client.sendText(
                        JSONObject()
                            .put("type", "pong")
                            .put("t", obj.optDouble("t", 0.0))
                            .toString()
                    )
                    "request_keyframe" -> scrcpySession?.requestResetVideo()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun ensureScrcpySession(): ScrcpySession? {
        synchronized(sessionStartLock) {
            val existing = scrcpySession
            if (existing != null && existing.isActive()) {
                return existing
            }
        }

        return try {
            val shell = shizukuController.ensureBound()
            val jarBytes = assets.open("scrcpy-server").use { it.readBytes() }
            if (!shell.installServerJar(jarBytes)) {
                throw IllegalStateException("Failed to install scrcpy-server jar via Shizuku")
            }

            val settings = appConfig.load()
            val session = ScrcpySession(shell, sessionListener)
            synchronized(sessionStartLock) {
                scrcpySession = session
            }
            session.start(
                maxSize = settings.maxSize,
                videoBitRate = settings.videoBitRateMbps * 1_000_000,
                maxFps = settings.maxFps,
                audioEnabled = settings.audioEnabled,
                stayAwake = settings.stayAwake,
                powerOffOnClose = settings.powerOffOnClose
            )
            _state.value = _state.value.copy(lastError = null)
            session
        } catch (t: Throwable) {
            synchronized(sessionStartLock) {
                scrcpySession = null
            }
            LogBuffer.log("Failed to start scrcpy session: ${t.message}")
            _state.value = _state.value.copy(lastError = t.message)
            null
        }
    }

    private val sessionListener = object : ScrcpySessionListener {
        override fun onVideoPacket(wsFrame: ByteArray, isConfig: Boolean, isKeyFrame: Boolean) {
            webServer?.broadcastBinary(wsFrame)
        }

        override fun onAudioPacket(wsFrame: ByteArray, isConfig: Boolean) {
            webServer?.broadcastBinary(wsFrame)
        }

        override fun onJsonEvent(json: String) {
            webServer?.broadcastText(json)
        }

        override fun onSessionMetaUpdated(deviceName: String, width: Int, height: Int, audioEnabled: Boolean) {
            val res = if (width > 0 && height > 0) "${width}×${height}" else ""
            _state.value = _state.value.copy(resolution = res, audioActive = audioEnabled)
        }

        override fun onSessionClosed(reason: String) {
            LogBuffer.log("scrcpy session closed: $reason")
            _state.value = _state.value.copy(resolution = "", audioActive = false)
        }
    }

    private fun stopScrcpySessionOnly() {
        val sess = synchronized(sessionStartLock) {
            val s = scrcpySession
            scrcpySession = null
            s
        }
        sess?.stop("Idle timeout")
    }

    private fun stopServerInternal() {
        isStarted = false
        idleStopJob?.cancel()
        idleStopJob = null
        stopScrcpySessionOnly()
        webServer?.stop()
        webServer = null
        _state.value = MirrorServiceState(running = false)
    }

    private fun stopServerAndSelf() {
        stopServerInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ScrcpyWeb Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows the active local ScrcpyWeb server URL"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_mirror)
            .setContentTitle("ScrcpyWeb")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification() {
        val st = _state.value
        val text = if (st.running) {
            val viewers = if (st.viewerCount > 0) " • ${st.viewerCount} viewer(s)" else ""
            "${st.httpsUrl}$viewers"
        } else {
            "Starting…"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
