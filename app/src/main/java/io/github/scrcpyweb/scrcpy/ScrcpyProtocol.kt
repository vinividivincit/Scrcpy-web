package io.github.scrcpyweb.scrcpy

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Binary protocol helpers matching upstream scrcpy-server-v3.3.1 byte-for-byte.
 */
object ScrcpyProtocol {
    // Codec IDs (4-byte big-endian ASCII)
    const val CODEC_DISABLED = 0
    const val CODEC_ERROR = 1
    const val CODEC_H264 = 0x68323634 // "h264"
    const val CODEC_H265 = 0x68323635 // "h265"
    const val CODEC_AV1 = 0x00617631  // "\0av1"
    const val CODEC_OPUS = 0x6f707573 // "opus"
    const val CODEC_AAC = 0x00616163  // "\0aac"
    const val CODEC_FLAC = 0x666c6163 // "flac"
    const val CODEC_RAW = 0x00726177  // "\0raw"

    // Frame meta header flags (high bits of 64-bit ptsAndFlags)
    const val PACKET_FLAG_CONFIG: Long = 1L shl 63
    const val PACKET_FLAG_KEY_FRAME: Long = 1L shl 62
    const val PTS_MASK: Long = (PACKET_FLAG_CONFIG or PACKET_FLAG_KEY_FRAME).inv()

    const val DEVICE_NAME_FIELD_LENGTH = 64
    const val FRAME_HEADER_LENGTH = 12
    const val MAX_PACKET_SIZE = 16 * 1024 * 1024 // 16 MiB sanity guard
    const val CONTROL_MESSAGE_MAX_SIZE = 1 shl 18 // 256 KiB

    // Control message types (client -> scrcpy-server)
    const val CTRL_INJECT_KEYCODE = 0
    const val CTRL_INJECT_TEXT = 1
    const val CTRL_INJECT_TOUCH_EVENT = 2
    const val CTRL_INJECT_SCROLL_EVENT = 3
    const val CTRL_BACK_OR_SCREEN_ON = 4
    const val CTRL_EXPAND_NOTIFICATION_PANEL = 5
    const val CTRL_EXPAND_SETTINGS_PANEL = 6
    const val CTRL_COLLAPSE_PANELS = 7
    const val CTRL_GET_CLIPBOARD = 8
    const val CTRL_SET_CLIPBOARD = 9
    const val CTRL_SET_DISPLAY_POWER = 10
    const val CTRL_ROTATE_DEVICE = 11
    const val CTRL_UHID_CREATE = 12
    const val CTRL_UHID_INPUT = 13
    const val CTRL_UHID_DESTROY = 14
    const val CTRL_OPEN_HARD_KEYBOARD_SETTINGS = 15
    const val CTRL_START_APP = 16
    const val CTRL_RESET_VIDEO = 17

    // Device message types (scrcpy-server -> client)
    const val DEV_CLIPBOARD = 0
    const val DEV_ACK_CLIPBOARD = 1
    const val DEV_UHID_OUTPUT = 2

    // WebSocket binary channel prefix bytes (app <-> browser)
    const val WS_CHAN_VIDEO: Byte = 0x01
    const val WS_CHAN_AUDIO: Byte = 0x02
    const val WS_CHAN_CONTROL: Byte = 0x03

    data class VideoCodecMeta(val codecId: Int, val width: Int, val height: Int)

    data class MediaPacket(
        val ptsUs: Long,
        val isConfig: Boolean,
        val isKeyFrame: Boolean,
        val rawHeader: ByteArray,
        val payload: ByteArray
    ) {
        fun toWebSocketFrame(channel: Byte): ByteArray {
            val out = ByteArray(1 + FRAME_HEADER_LENGTH + payload.size)
            out[0] = channel
            System.arraycopy(rawHeader, 0, out, 1, FRAME_HEADER_LENGTH)
            System.arraycopy(payload, 0, out, 1 + FRAME_HEADER_LENGTH, payload.size)
            return out
        }
    }

    sealed class DeviceMessage {
        data class Clipboard(val text: String) : DeviceMessage()
        data class AckClipboard(val sequence: Long) : DeviceMessage()
        data class UhidOutput(val id: Int, val data: ByteArray) : DeviceMessage()
    }

    fun readDummyByteAndDeviceMeta(input: InputStream): String {
        val dummy = input.read()
        if (dummy < 0) throw EOFException("Stream closed before dummy byte")
        val nameBuf = ByteArray(DEVICE_NAME_FIELD_LENGTH)
        DataInputStream(input).readFully(nameBuf)
        val zeroIdx = nameBuf.indexOf(0)
        val len = if (zeroIdx >= 0) zeroIdx else nameBuf.size
        return String(nameBuf, 0, len, StandardCharsets.UTF_8).trim()
    }

    fun readVideoCodecMeta(input: InputStream): VideoCodecMeta {
        val dis = DataInputStream(input)
        val codecId = dis.readInt()
        if (codecId == CODEC_DISABLED || codecId == CODEC_ERROR) {
            throw IOException("Video stream disabled/error by scrcpy-server (code=$codecId)")
        }
        val width = dis.readInt()
        val height = dis.readInt()
        return VideoCodecMeta(codecId, width, height)
    }

    fun readAudioCodecMeta(input: InputStream): Int {
        val dis = DataInputStream(input)
        return dis.readInt()
    }

    fun readMediaPacket(input: InputStream): MediaPacket {
        val dis = DataInputStream(input)
        val rawHeader = ByteArray(FRAME_HEADER_LENGTH)
        dis.readFully(rawHeader)
        val headerBb = ByteBuffer.wrap(rawHeader).order(ByteOrder.BIG_ENDIAN)
        val ptsAndFlags = headerBb.getLong()
        val size = headerBb.getInt()
        if (size < 0 || size > MAX_PACKET_SIZE) {
            throw IOException("Invalid scrcpy packet size: $size")
        }
        val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
        val isKeyFrame = !isConfig && (ptsAndFlags and PACKET_FLAG_KEY_FRAME) != 0L
        val ptsUs = if (isConfig) 0L else (ptsAndFlags and PTS_MASK)

        val payload = ByteArray(size)
        if (size > 0) {
            dis.readFully(payload)
        }
        return MediaPacket(ptsUs, isConfig, isKeyFrame, rawHeader, payload)
    }

    fun readDeviceMessage(input: InputStream): DeviceMessage {
        val dis = DataInputStream(input)
        return when (val type = dis.readUnsignedByte()) {
            DEV_CLIPBOARD -> {
                val len = dis.readInt()
                if (len < 0 || len > CONTROL_MESSAGE_MAX_SIZE) {
                    throw IOException("Invalid clipboard length: $len")
                }
                val bytes = ByteArray(len)
                dis.readFully(bytes)
                DeviceMessage.Clipboard(String(bytes, StandardCharsets.UTF_8))
            }
            DEV_ACK_CLIPBOARD -> {
                val seq = dis.readLong()
                DeviceMessage.AckClipboard(seq)
            }
            DEV_UHID_OUTPUT -> {
                val id = dis.readUnsignedShort()
                val len = dis.readUnsignedShort()
                val bytes = ByteArray(len)
                dis.readFully(bytes)
                DeviceMessage.UhidOutput(id, bytes)
            }
            else -> throw IOException("Unknown scrcpy device message type: $type")
        }
    }

    /**
     * Validates a single raw scrcpy-server-v3.3.1 control message so a malformed
     * or truncated browser frame can never desync the scrcpy control socket.
     */
    fun isValidControlMessage(msg: ByteArray): Boolean {
        if (msg.isEmpty() || msg.size > CONTROL_MESSAGE_MAX_SIZE) return false
        val bb = ByteBuffer.wrap(msg).order(ByteOrder.BIG_ENDIAN)
        val type = bb.get().toInt() and 0xFF
        return when (type) {
            CTRL_INJECT_KEYCODE -> msg.size == 14
            CTRL_INJECT_TEXT -> {
                if (msg.size < 5) return false
                val len = bb.getInt()
                len >= 0 && msg.size == 5 + len
            }
            CTRL_INJECT_TOUCH_EVENT -> msg.size == 32
            CTRL_INJECT_SCROLL_EVENT -> msg.size == 21
            CTRL_BACK_OR_SCREEN_ON -> msg.size == 2
            CTRL_EXPAND_NOTIFICATION_PANEL,
            CTRL_EXPAND_SETTINGS_PANEL,
            CTRL_COLLAPSE_PANELS,
            CTRL_ROTATE_DEVICE,
            CTRL_OPEN_HARD_KEYBOARD_SETTINGS,
            CTRL_RESET_VIDEO -> msg.size == 1
            CTRL_GET_CLIPBOARD -> msg.size == 2
            CTRL_SET_CLIPBOARD -> {
                if (msg.size < 14) return false
                bb.getLong() // sequence
                bb.get()     // paste
                val len = bb.getInt()
                len >= 0 && msg.size == 14 + len
            }
            CTRL_SET_DISPLAY_POWER -> msg.size == 2
            CTRL_UHID_CREATE -> {
                if (msg.size < 10) return false
                bb.position(7)
                val nameLen = bb.get().toInt() and 0xFF
                if (msg.size < 8 + nameLen + 2) return false
                bb.position(8 + nameLen)
                val dataLen = bb.getShort().toInt() and 0xFFFF
                msg.size == 8 + nameLen + 2 + dataLen
            }
            CTRL_UHID_INPUT -> {
                if (msg.size < 5) return false
                bb.position(3)
                val dataLen = bb.getShort().toInt() and 0xFFFF
                msg.size == 5 + dataLen
            }
            CTRL_UHID_DESTROY -> msg.size == 3
            CTRL_START_APP -> {
                if (msg.size < 2) return false
                val nameLen = bb.get().toInt() and 0xFF
                msg.size == 2 + nameLen
            }
            else -> false
        }
    }

    fun buildResetVideo(): ByteArray = byteArrayOf(CTRL_RESET_VIDEO.toByte())

    fun buildSetDisplayPower(on: Boolean): ByteArray =
        byteArrayOf(CTRL_SET_DISPLAY_POWER.toByte(), if (on) 1 else 0)

    fun buildFramePacket(
        ptsUs: Long,
        isConfig: Boolean,
        isKeyFrame: Boolean,
        payload: ByteArray
    ): MediaPacket {
        val header = ByteArray(FRAME_HEADER_LENGTH)
        val ptsAndFlags = if (isConfig) {
            PACKET_FLAG_CONFIG
        } else {
            ptsUs or (if (isKeyFrame) PACKET_FLAG_KEY_FRAME else 0L)
        }
        ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            .putLong(ptsAndFlags)
            .putInt(payload.size)
        return MediaPacket(ptsUs, isConfig, isKeyFrame, header, payload)
    }
}
