package io.github.scrcpyweb.server

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal RFC 6455 WebSocket connection implementation with thread-safe writes.
 */
class WebSocketConnection(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
    val remoteAddress: String
) {
    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_FRAME_BYTES = 1 * 1024 * 1024 // 1 MiB incoming frame limit

        const val OP_CONT = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA

        fun computeAcceptKey(secWebSocketKey: String): String {
            val md = MessageDigest.getInstance("SHA-1")
            val digest = md.digest((secWebSocketKey.trim() + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            return Base64.getEncoder().encodeToString(digest)
        }
    }

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)

    val isOpen: Boolean
        get() = !closed.get() && !socket.isClosed

    fun readLoop(
        onBinary: (ByteArray) -> Unit,
        onText: (String) -> Unit,
        onClose: () -> Unit
    ) {
        val fragBuffer = ByteArrayOutputStream()
        var fragOpcode = -1
        try {
            while (!closed.get()) {
                val b0 = try {
                    input.readUnsignedByte()
                } catch (_: EOFException) {
                    break
                }
                val b1 = input.readUnsignedByte()
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()

                when (payloadLen) {
                    126L -> payloadLen = input.readUnsignedShort().toLong()
                    127L -> {
                        payloadLen = input.readLong()
                        if (payloadLen < 0) throw IOException("Negative WebSocket length")
                    }
                }
                if (payloadLen > MAX_FRAME_BYTES) {
                    throw IOException("WebSocket frame too large: $payloadLen")
                }

                val maskKey = if (masked) {
                    ByteArray(4).also { input.readFully(it) }
                } else {
                    null
                }

                val payload = ByteArray(payloadLen.toInt())
                if (payload.isNotEmpty()) {
                    input.readFully(payload)
                }
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    OP_CLOSE -> {
                        sendControlFrame(OP_CLOSE, ByteArray(0))
                        break
                    }
                    OP_PING -> {
                        sendControlFrame(OP_PONG, payload)
                    }
                    OP_PONG -> {
                        // keep-alive ack
                    }
                    OP_CONT -> {
                        if (fragOpcode == -1) continue
                        fragBuffer.write(payload)
                        if (fin) {
                            val data = fragBuffer.toByteArray()
                            val op = fragOpcode
                            fragBuffer.reset()
                            fragOpcode = -1
                            dispatchMessage(op, data, onBinary, onText)
                        }
                    }
                    OP_TEXT, OP_BINARY -> {
                        if (fin) {
                            dispatchMessage(opcode, payload, onBinary, onText)
                        } else {
                            fragOpcode = opcode
                            fragBuffer.reset()
                            fragBuffer.write(payload)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Connection dropped or closed
        } finally {
            close()
            onClose()
        }
    }

    private fun dispatchMessage(
        opcode: Int,
        data: ByteArray,
        onBinary: (ByteArray) -> Unit,
        onText: (String) -> Unit
    ) {
        if (opcode == OP_BINARY) {
            onBinary(data)
        } else if (opcode == OP_TEXT) {
            onText(String(data, StandardCharsets.UTF_8))
        }
    }

    fun sendBinary(data: ByteArray): Boolean = sendFrame(OP_BINARY, data)

    fun sendText(text: String): Boolean = sendFrame(OP_TEXT, text.toByteArray(StandardCharsets.UTF_8))

    private fun sendControlFrame(opcode: Int, data: ByteArray): Boolean {
        val trimmed = if (data.size > 125) data.copyOf(125) else data
        return sendFrame(opcode, trimmed)
    }

    private fun sendFrame(opcode: Int, data: ByteArray): Boolean {
        if (closed.get()) return false
        return try {
            synchronized(writeLock) {
                if (closed.get()) return false
                output.write(0x80 or opcode)
                val len = data.size
                when {
                    len <= 125 -> output.write(len)
                    len <= 65535 -> {
                        output.write(126)
                        output.write((len ushr 8) and 0xFF)
                        output.write(len and 0xFF)
                    }
                    else -> {
                        output.write(127)
                        val l = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            output.write(((l ushr shift) and 0xFFL).toInt())
                        }
                    }
                }
                if (len > 0) {
                    output.write(data)
                }
                output.flush()
            }
            true
        } catch (_: Throwable) {
            close()
            false
        }
    }

    fun close() {
        if (!closed.getAndSet(true)) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }
}
