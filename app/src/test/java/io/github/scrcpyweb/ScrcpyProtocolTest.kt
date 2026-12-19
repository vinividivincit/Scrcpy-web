package io.github.scrcpyweb

import io.github.scrcpyweb.scrcpy.ScrcpyProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class ScrcpyProtocolTest {

    @Test
    fun readsDeviceMetaAndVideoCodecHeader() {
        val out = ByteArrayOutputStream()
        out.write(0) // dummy byte
        val name = ByteArray(64)
        val raw = "Pixel 9".toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(raw, 0, name, 0, raw.size)
        out.write(name)

        val codecMeta = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(ScrcpyProtocol.CODEC_H264)
            .putInt(1080)
            .putInt(2400)
            .array()
        out.write(codecMeta)

        val input = ByteArrayInputStream(out.toByteArray())
        assertEquals("Pixel 9", ScrcpyProtocol.readDummyByteAndDeviceMeta(input))
        val meta = ScrcpyProtocol.readVideoCodecMeta(input)
        assertEquals(ScrcpyProtocol.CODEC_H264, meta.codecId)
        assertEquals(1080, meta.width)
        assertEquals(2400, meta.height)
    }

    @Test
    fun roundTripsMediaPacketAndWsFrame() {
        val payload = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
        val built = ScrcpyProtocol.buildFramePacket(ptsUs = 123456L, isConfig = false, isKeyFrame = true, payload = payload)
        val rawStream = ByteArrayOutputStream().apply {
            write(built.rawHeader)
            write(built.payload)
        }.toByteArray()

        val parsed = ScrcpyProtocol.readMediaPacket(ByteArrayInputStream(rawStream))
        assertFalse(parsed.isConfig)
        assertTrue(parsed.isKeyFrame)
        assertEquals(123456L, parsed.ptsUs)
        assertArrayEquals(payload, parsed.payload)

        val wsFrame = parsed.toWebSocketFrame(ScrcpyProtocol.WS_CHAN_VIDEO)
        assertEquals(ScrcpyProtocol.WS_CHAN_VIDEO, wsFrame[0])
        assertEquals(1 + 12 + payload.size, wsFrame.size)
    }

    @Test
    fun validatesControlMessages() {
        assertTrue(ScrcpyProtocol.isValidControlMessage(ScrcpyProtocol.buildResetVideo()))
        assertTrue(ScrcpyProtocol.isValidControlMessage(ScrcpyProtocol.buildSetDisplayPower(true)))
        assertTrue(ScrcpyProtocol.isValidControlMessage(ByteArray(32).apply { this[0] = ScrcpyProtocol.CTRL_INJECT_TOUCH_EVENT.toByte() }))
        assertFalse(ScrcpyProtocol.isValidControlMessage(ByteArray(10).apply { this[0] = ScrcpyProtocol.CTRL_INJECT_TOUCH_EVENT.toByte() }))
        assertFalse(ScrcpyProtocol.isValidControlMessage(byteArrayOf(99)))
    }
}
