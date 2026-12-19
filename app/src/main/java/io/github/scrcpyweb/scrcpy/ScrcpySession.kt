package io.github.scrcpyweb.scrcpy

import io.github.scrcpyweb.LogBuffer
import io.github.scrcpyweb.shizuku.IScrcpyShellService
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

interface ScrcpySessionListener {
    fun onVideoPacket(wsFrame: ByteArray, isConfig: Boolean, isKeyFrame: Boolean)
    fun onAudioPacket(wsFrame: ByteArray, isConfig: Boolean)
    fun onJsonEvent(json: String)
    fun onSessionMetaUpdated(deviceName: String, width: Int, height: Int, audioEnabled: Boolean)
    fun onSessionClosed(reason: String)
}

/**
 * Owns one active scrcpy-server-v3.3.1 session bridged through Shizuku's
 * authenticated loopback TCP server.
 */
class ScrcpySession(
    private val shellService: IScrcpyShellService,
    private val listener: ScrcpySessionListener
) {
    private val active = AtomicBoolean(false)
    private val controlWriteLock = Any()

    private var videoSocket: Socket? = null
    private var audioSocket: Socket? = null
    private var controlSocket: Socket? = null

    @Volatile
    var deviceName: String = "Android"
        private set

    @Volatile
    var videoWidth: Int = 0
        private set

    @Volatile
    var videoHeight: Int = 0
        private set

    @Volatile
    var audioAvailable: Boolean = false
        private set

    @Volatile
    var latestVideoConfigFrame: ByteArray? = null
        private set

    @Volatile
    var latestVideoKeyFrame: ByteArray? = null
        private set

    @Volatile
    var latestAudioConfigFrame: ByteArray? = null
        private set

    @Volatile
    var latestClipboard: String? = null
        private set

    fun start(
        maxSize: Int,
        videoBitRate: Int,
        maxFps: Int,
        audioEnabled: Boolean,
        stayAwake: Boolean,
        powerOffOnClose: Boolean
    ) {
        val rawResult = shellService.startScrcpyBridge(
            maxSize,
            videoBitRate,
            maxFps,
            audioEnabled,
            stayAwake,
            powerOffOnClose,
            ""
        )
        val result = JSONObject(rawResult)
        if (result.has("error")) {
            throw IOException(result.getString("error"))
        }

        val port = result.getInt("port")
        val secret = result.getString("secret")
        val audioRequested = result.optBoolean("audioRequested", false)
        val scid = result.optString("scid", "")
        LogBuffer.log("Connecting to Shizuku bridge 127.0.0.1:$port (scid=$scid)")

        try {
            val vSock = openAuthenticatedChannel(port, secret, 'V')
            videoSocket = vSock
            val aSock = if (audioRequested) openAuthenticatedChannel(port, secret, 'A') else null
            audioSocket = aSock
            val cSock = openAuthenticatedChannel(port, secret, 'C')
            controlSocket = cSock
            active.set(true)

            // Read dummy byte + 64-byte device name + video codec header on video socket.
            val vIn = vSock.getInputStream()
            deviceName = ScrcpyProtocol.readDummyByteAndDeviceMeta(vIn)
            val vMeta = ScrcpyProtocol.readVideoCodecMeta(vIn)
            videoWidth = vMeta.width
            videoHeight = vMeta.height
            LogBuffer.log("scrcpy connected: $deviceName ${videoWidth}x${videoHeight} (h264)")

            // Start video reader thread.
            thread(name = "scrcpy-video-reader", isDaemon = true) {
                try {
                    while (active.get()) {
                        val pkt = ScrcpyProtocol.readMediaPacket(vIn)
                        val wsFrame = pkt.toWebSocketFrame(ScrcpyProtocol.WS_CHAN_VIDEO)
                        if (pkt.isConfig) {
                            latestVideoConfigFrame = wsFrame
                            val sps = H264SpsParser.parseFromAnnexB(pkt.payload)
                            if (sps != null && (sps.width != videoWidth || sps.height != videoHeight)) {
                                videoWidth = sps.width
                                videoHeight = sps.height
                                LogBuffer.log("Video resized: ${videoWidth}x${videoHeight}")
                                listener.onSessionMetaUpdated(deviceName, videoWidth, videoHeight, audioAvailable)
                                listener.onJsonEvent(
                                    JSONObject()
                                        .put("type", "video_size")
                                        .put("width", videoWidth)
                                        .put("height", videoHeight)
                                        .toString()
                                )
                            }
                        } else if (pkt.isKeyFrame) {
                            latestVideoKeyFrame = wsFrame
                        }
                        listener.onVideoPacket(wsFrame, pkt.isConfig, pkt.isKeyFrame)
                    }
                } catch (t: Throwable) {
                    if (active.get()) {
                        LogBuffer.log("Video stream ended: ${t.message}")
                        stop("Video stream ended: ${t.message}")
                    }
                }
            }

            // Start audio reader thread if requested.
            if (aSock != null) {
                thread(name = "scrcpy-audio-reader", isDaemon = true) {
                    try {
                        val aIn = aSock.getInputStream()
                        val codecId = ScrcpyProtocol.readAudioCodecMeta(aIn)
                        if (codecId == ScrcpyProtocol.CODEC_DISABLED) {
                            LogBuffer.log("Audio disabled by device (code=0); continuing video-only")
                            audioAvailable = false
                            listener.onSessionMetaUpdated(deviceName, videoWidth, videoHeight, false)
                            listener.onJsonEvent(
                                JSONObject().put("type", "audio_status").put("enabled", false).toString()
                            )
                            return@thread
                        }
                        if (codecId == ScrcpyProtocol.CODEC_ERROR) {
                            LogBuffer.log("Audio codec error (code=1); continuing video-only")
                            audioAvailable = false
                            listener.onSessionMetaUpdated(deviceName, videoWidth, videoHeight, false)
                            listener.onJsonEvent(
                                JSONObject().put("type", "audio_status").put("enabled", false).toString()
                            )
                            return@thread
                        }
                        audioAvailable = true
                        LogBuffer.log("Audio stream ready (opus)")
                        listener.onSessionMetaUpdated(deviceName, videoWidth, videoHeight, true)
                        listener.onJsonEvent(
                            JSONObject().put("type", "audio_status").put("enabled", true).toString()
                        )
                        while (active.get()) {
                            val pkt = ScrcpyProtocol.readMediaPacket(aIn)
                            val wsFrame = pkt.toWebSocketFrame(ScrcpyProtocol.WS_CHAN_AUDIO)
                            if (pkt.isConfig) {
                                latestAudioConfigFrame = wsFrame
                            }
                            listener.onAudioPacket(wsFrame, pkt.isConfig)
                        }
                    } catch (t: Throwable) {
                        if (active.get()) {
                            LogBuffer.log("Audio stream stopped: ${t.message}")
                            audioAvailable = false
                            listener.onJsonEvent(
                                JSONObject().put("type", "audio_status").put("enabled", false).toString()
                            )
                        }
                    }
                }
            }

            // Start device message reader thread (clipboard sync, etc.).
            thread(name = "scrcpy-device-msg-reader", isDaemon = true) {
                try {
                    val cIn = cSock.getInputStream()
                    while (active.get()) {
                        when (val msg = ScrcpyProtocol.readDeviceMessage(cIn)) {
                            is ScrcpyProtocol.DeviceMessage.Clipboard -> {
                                latestClipboard = msg.text
                                listener.onJsonEvent(
                                    JSONObject()
                                        .put("type", "clipboard")
                                        .put("text", msg.text)
                                        .toString()
                                )
                            }
                            is ScrcpyProtocol.DeviceMessage.AckClipboard -> {
                                listener.onJsonEvent(
                                    JSONObject()
                                        .put("type", "clipboard_ack")
                                        .put("sequence", msg.sequence)
                                        .toString()
                                )
                            }
                            is ScrcpyProtocol.DeviceMessage.UhidOutput -> {
                                // Ignored for browser client
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Control socket closed
                }
            }

            listener.onSessionMetaUpdated(deviceName, videoWidth, videoHeight, audioAvailable)
        } catch (t: Throwable) {
            forceCleanup()
            throw t
        }
    }

    fun sendControlMessage(rawControlMsg: ByteArray) {
        if (!active.get()) return
        if (!ScrcpyProtocol.isValidControlMessage(rawControlMsg)) {
            return
        }
        val out = controlSocket?.getOutputStream() ?: return
        try {
            synchronized(controlWriteLock) {
                out.write(rawControlMsg)
                out.flush()
            }
        } catch (t: Throwable) {
            if (active.get()) {
                LogBuffer.log("Control write failed: ${t.message}")
            }
        }
    }

    fun requestResetVideo() {
        sendControlMessage(ScrcpyProtocol.buildResetVideo())
    }

    fun buildHelloJson(): String {
        return JSONObject()
            .put("type", "hello")
            .put("deviceName", deviceName)
            .put("width", videoWidth)
            .put("height", videoHeight)
            .put("audioEnabled", audioAvailable)
            .put("clipboard", latestClipboard ?: "")
            .toString()
    }

    private fun forceCleanup() {
        active.set(false)
        closeQuietly(videoSocket)
        videoSocket = null
        closeQuietly(audioSocket)
        audioSocket = null
        closeQuietly(controlSocket)
        controlSocket = null
        try {
            shellService.stopScrcpyBridge()
        } catch (_: Throwable) {
        }
    }

    fun stop(reason: String = "Stopped") {
        if (!active.getAndSet(false)) return
        forceCleanup()
        listener.onSessionClosed(reason)
    }

    fun isActive(): Boolean = active.get()

    private fun openAuthenticatedChannel(port: Int, secretHex: String, channel: Char): Socket {
        val sock = Socket()
        sock.tcpNoDelay = true
        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        sock.connect(InetSocketAddress(ipv4Loopback, port), 3000)
        val header = (secretHex + channel).toByteArray(StandardCharsets.US_ASCII)
        sock.getOutputStream().write(header)
        sock.getOutputStream().flush()
        return sock
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }
}
