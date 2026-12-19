package io.github.scrcpyweb

import io.github.scrcpyweb.scrcpy.H264SpsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class H264SpsParserTest {

    @Test
    fun parses1280x720BaselineSps() {
        val annexB = byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x67, 0x42, 0xc0.toByte(), 0x1f, 0xda.toByte(), 0x01, 0x40, 0x16,
            0xec.toByte(), 0x04, 0x40, 0x00, 0x00, 0x03, 0x00, 0x40,
            0x00, 0x00, 0x0f, 0x03, 0xc6.toByte(), 0x0c, 0x65, 0x80.toByte()
        )
        val info = H264SpsParser.parseFromAnnexB(annexB)
        assertNotNull(info)
        assertEquals(1280, info!!.width)
        assertEquals(720, info.height)
        assertEquals("avc1.42c01f", info.codecString)
    }
}
