package io.github.scrcpyweb.scrcpy

import java.util.Locale

/**
 * Pure-Kotlin H.264 Annex-B SPS parser for detecting dynamic resolution changes
 * (e.g. device rotation) and generating WebCodecs/MSE codec strings.
 */
object H264SpsParser {

    data class SpsInfo(
        val width: Int,
        val height: Int,
        val profileIdc: Int,
        val constraintFlags: Int,
        val levelIdc: Int
    ) {
        val codecString: String
            get() = String.format(Locale.US, "avc1.%02x%02x%02x", profileIdc, constraintFlags, levelIdc)
    }

    fun parseFromAnnexB(data: ByteArray): SpsInfo? {
        val nalus = splitAnnexBNalus(data)
        for (nalu in nalus) {
            if (nalu.isNotEmpty() && (nalu[0].toInt() and 0x1F) == 7) {
                parseSpsNalu(nalu)?.let { return it }
            }
        }
        return null
    }

    fun splitAnnexBNalus(data: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var i = 0
        var naluStart = -1
        while (i < data.size) {
            val scLen = startCodeLength(data, i)
            if (scLen > 0) {
                if (naluStart >= 0 && i > naluStart) {
                    result.add(data.copyOfRange(naluStart, i))
                }
                i += scLen
                naluStart = i
            } else {
                i++
            }
        }
        if (naluStart >= 0 && naluStart < data.size) {
            result.add(data.copyOfRange(naluStart, data.size))
        } else if (naluStart == -1 && data.isNotEmpty()) {
            result.add(data)
        }
        return result
    }

    private fun startCodeLength(data: ByteArray, pos: Int): Int {
        if (pos + 2 >= data.size) return 0
        if (data[pos].toInt() == 0 && data[pos + 1].toInt() == 0) {
            if (data[pos + 2].toInt() == 1) return 3
            if (pos + 3 < data.size && data[pos + 2].toInt() == 0 && data[pos + 3].toInt() == 1) return 4
        }
        return 0
    }

    private fun removeEmulationPrevention(nalu: ByteArray): ByteArray {
        val out = ByteArray(nalu.size)
        var outLen = 0
        var zeroCount = 0
        for (b in nalu) {
            val v = b.toInt() and 0xFF
            if (zeroCount >= 2 && v == 0x03) {
                zeroCount = 0
                continue
            }
            out[outLen++] = b
            if (v == 0) zeroCount++ else zeroCount = 0
        }
        return out.copyOf(outLen)
    }

    fun parseSpsNalu(rawNalu: ByteArray): SpsInfo? {
        if (rawNalu.size < 4) return null
        val rbsp = removeEmulationPrevention(rawNalu)
        if (rbsp.size < 4) return null
        val br = BitReader(rbsp, 1) // skip NAL header byte

        return try {
            val profileIdc = br.readBits(8)
            val constraintFlags = br.readBits(8)
            val levelIdc = br.readBits(8)
            br.readUE() // seq_parameter_set_id

            var chromaFormatIdc = 1
            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 ||
                profileIdc == 244 || profileIdc == 44 || profileIdc == 83 ||
                profileIdc == 86 || profileIdc == 118 || profileIdc == 128 ||
                profileIdc == 138 || profileIdc == 139 || profileIdc == 134 || profileIdc == 135
            ) {
                chromaFormatIdc = br.readUE()
                if (chromaFormatIdc == 3) {
                    br.readBits(1) // separate_colour_plane_flag
                }
                br.readUE() // bit_depth_luma_minus8
                br.readUE() // bit_depth_chroma_minus8
                br.readBits(1) // qpprime_y_zero_transform_bypass_flag
                val seqScalingMatrixPresent = br.readBits(1)
                if (seqScalingMatrixPresent == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        val present = br.readBits(1)
                        if (present == 1) {
                            skipScalingList(br, if (i < 6) 16 else 64)
                        }
                    }
                }
            }

            br.readUE() // log2_max_frame_num_minus4
            val picOrderCntType = br.readUE()
            if (picOrderCntType == 0) {
                br.readUE() // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                br.readBits(1) // delta_pic_order_always_zero_flag
                br.readSE() // offset_for_non_ref_pic
                br.readSE() // offset_for_top_to_bottom_field
                val numRef = br.readUE()
                repeat(numRef) { br.readSE() }
            }

            br.readUE() // max_num_ref_frames
            br.readBits(1) // gaps_in_frame_num_value_allowed_flag
            val picWidthInMbsMinus1 = br.readUE()
            val picHeightInMapUnitsMinus1 = br.readUE()
            val frameMbsOnlyFlag = br.readBits(1)
            if (frameMbsOnlyFlag == 0) {
                br.readBits(1) // mb_adaptive_frame_field_flag
            }
            br.readBits(1) // direct_8x8_inference_flag

            val frameCroppingFlag = br.readBits(1)
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (frameCroppingFlag == 1) {
                cropLeft = br.readUE()
                cropRight = br.readUE()
                cropTop = br.readUE()
                cropBottom = br.readUE()
            }

            val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            val cropUnitX = if (chromaFormatIdc == 0) 1 else subWidthC
            val cropUnitY = (if (chromaFormatIdc == 0) 1 else subHeightC) * (2 - frameMbsOnlyFlag)

            val width = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * cropUnitX
            val height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * cropUnitY
            if (width <= 0 || height <= 0) return null

            SpsInfo(width, height, profileIdc, constraintFlags, levelIdc)
        } catch (_: Throwable) {
            null
        }
    }

    private fun skipScalingList(br: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val delta = br.readSE()
                nextScale = (lastScale + delta + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private class BitReader(private val data: ByteArray, startByte: Int) {
        private var bitPos = startByte * 8
        private val totalBits = data.size * 8

        fun readBits(count: Int): Int {
            var value = 0
            for (i in 0 until count) {
                if (bitPos >= totalBits) throw IndexOutOfBoundsException("End of SPS bitstream")
                val byteIdx = bitPos ushr 3
                val bitIdx = 7 - (bitPos and 7)
                val bit = (data[byteIdx].toInt() ushr bitIdx) and 1
                value = (value shl 1) or bit
                bitPos++
            }
            return value
        }

        fun readUE(): Int {
            var zeros = 0
            while (readBits(1) == 0) {
                zeros++
                if (zeros > 31) throw IllegalStateException("Invalid Exp-Golomb code")
            }
            return if (zeros == 0) 0 else ((1 shl zeros) - 1) + readBits(zeros)
        }

        fun readSE(): Int {
            val ue = readUE()
            return if ((ue and 1) == 1) (ue + 1) / 2 else -(ue / 2)
        }
    }
}
