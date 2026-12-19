/**
 * H.264 Annex-B splitter and SPS Exp-Golomb parser.
 */

function startCodeLength(data, pos) {
  if (pos + 2 >= data.length) return 0;
  if (data[pos] === 0 && data[pos + 1] === 0) {
    if (data[pos + 2] === 1) return 3;
    if (pos + 3 < data.length && data[pos + 2] === 0 && data[pos + 3] === 1) return 4;
  }
  return 0;
}

export function splitAnnexBNalus(data) {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  const nalus = [];
  let i = 0;
  let naluStart = -1;
  while (i < bytes.length) {
    const scLen = startCodeLength(bytes, i);
    if (scLen > 0) {
      if (naluStart >= 0 && i > naluStart) {
        nalus.push(bytes.subarray(naluStart, i));
      }
      i += scLen;
      naluStart = i;
    } else {
      i++;
    }
  }
  if (naluStart >= 0 && naluStart < bytes.length) {
    nalus.push(bytes.subarray(naluStart));
  } else if (naluStart === -1 && bytes.length > 0) {
    nalus.push(bytes);
  }
  return nalus;
}

export function extractSpsPps(configBytes) {
  const nalus = splitAnnexBNalus(configBytes);
  let sps = null;
  let pps = null;
  for (const nalu of nalus) {
    if (nalu.length === 0) continue;
    const type = nalu[0] & 0x1f;
    if (type === 7 && !sps) sps = nalu;
    else if (type === 8 && !pps) pps = nalu;
  }
  return { sps, pps };
}

function removeEmulationPrevention(nalu) {
  const out = [];
  let zeros = 0;
  for (let i = 0; i < nalu.length; i++) {
    const b = nalu[i];
    if (zeros >= 2 && b === 0x03) {
      zeros = 0;
      continue;
    }
    out.push(b);
    if (b === 0) zeros++;
    else zeros = 0;
  }
  return new Uint8Array(out);
}

class BitReader {
  constructor(bytes, startByte = 0) {
    this.bytes = bytes;
    this.bitPos = startByte * 8;
    this.totalBits = bytes.length * 8;
  }

  readBits(count) {
    let val = 0;
    for (let i = 0; i < count; i++) {
      if (this.bitPos >= this.totalBits) {
        throw new Error('Unexpected end of SPS bitstream');
      }
      const byteIdx = this.bitPos >>> 3;
      const bitIdx = 7 - (this.bitPos & 7);
      const bit = (this.bytes[byteIdx] >>> bitIdx) & 1;
      val = (val << 1) | bit;
      this.bitPos++;
    }
    return val;
  }

  readUE() {
    let zeros = 0;
    while (this.readBits(1) === 0) {
      zeros++;
      if (zeros > 31) throw new Error('Invalid Exp-Golomb code');
    }
    return zeros === 0 ? 0 : ((1 << zeros) - 1) + this.readBits(zeros);
  }

  readSE() {
    const ue = this.readUE();
    return (ue & 1) === 1 ? (ue + 1) / 2 : -(ue / 2);
  }
}

function skipScalingList(br, size) {
  let lastScale = 8;
  let nextScale = 8;
  for (let j = 0; j < size; j++) {
    if (nextScale !== 0) {
      const delta = br.readSE();
      nextScale = (lastScale + delta + 256) % 256;
    }
    lastScale = nextScale === 0 ? lastScale : nextScale;
  }
}

function hex2(n) {
  return (n & 0xff).toString(16).padStart(2, '0');
}

export function parseSps(rawNalu) {
  if (!rawNalu || rawNalu.length < 4) return null;
  const rbsp = removeEmulationPrevention(rawNalu);
  if (rbsp.length < 4) return null;

  try {
    const br = new BitReader(rbsp, 1);
    const profileIdc = br.readBits(8);
    const constraintFlags = br.readBits(8);
    const levelIdc = br.readBits(8);
    br.readUE(); // seq_parameter_set_id

    let chromaFormatIdc = 1;
    if (
      profileIdc === 100 || profileIdc === 110 || profileIdc === 122 ||
      profileIdc === 244 || profileIdc === 44 || profileIdc === 83 ||
      profileIdc === 86 || profileIdc === 118 || profileIdc === 128 ||
      profileIdc === 138 || profileIdc === 139 || profileIdc === 134 ||
      profileIdc === 135
    ) {
      chromaFormatIdc = br.readUE();
      if (chromaFormatIdc === 3) {
        br.readBits(1);
      }
      br.readUE(); // bit_depth_luma_minus8
      br.readUE(); // bit_depth_chroma_minus8
      br.readBits(1); // qpprime_y_zero_transform_bypass_flag
      if (br.readBits(1) === 1) {
        const count = chromaFormatIdc !== 3 ? 8 : 12;
        for (let i = 0; i < count; i++) {
          if (br.readBits(1) === 1) {
            skipScalingList(br, i < 6 ? 16 : 64);
          }
        }
      }
    }

    br.readUE(); // log2_max_frame_num_minus4
    const picOrderCntType = br.readUE();
    if (picOrderCntType === 0) {
      br.readUE();
    } else if (picOrderCntType === 1) {
      br.readBits(1);
      br.readSE();
      br.readSE();
      const numRef = br.readUE();
      for (let i = 0; i < numRef; i++) br.readSE();
    }

    br.readUE(); // max_num_ref_frames
    br.readBits(1); // gaps_in_frame_num_value_allowed_flag
    const picWidthInMbsMinus1 = br.readUE();
    const picHeightInMapUnitsMinus1 = br.readUE();
    const frameMbsOnlyFlag = br.readBits(1);
    if (frameMbsOnlyFlag === 0) br.readBits(1);
    br.readBits(1); // direct_8x8_inference_flag

    let cropLeft = 0;
    let cropRight = 0;
    let cropTop = 0;
    let cropBottom = 0;
    if (br.readBits(1) === 1) {
      cropLeft = br.readUE();
      cropRight = br.readUE();
      cropTop = br.readUE();
      cropBottom = br.readUE();
    }

    const subWidthC = chromaFormatIdc === 1 || chromaFormatIdc === 2 ? 2 : 1;
    const subHeightC = chromaFormatIdc === 1 ? 2 : 1;
    const cropUnitX = chromaFormatIdc === 0 ? 1 : subWidthC;
    const cropUnitY = (chromaFormatIdc === 0 ? 1 : subHeightC) * (2 - frameMbsOnlyFlag);

    const width = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * cropUnitX;
    const height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * cropUnitY;
    if (width <= 0 || height <= 0) return null;

    return {
      width,
      height,
      profileIdc,
      constraintFlags,
      levelIdc,
      codecString: `avc1.${hex2(profileIdc)}${hex2(constraintFlags)}${hex2(levelIdc)}`
    };
  } catch {
    return null;
  }
}
