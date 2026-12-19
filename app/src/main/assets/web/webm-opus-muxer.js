/**
 * Minimal streaming WebM EBML muxer for Opus audio MSE playback over plain HTTP.
 */

function concatBytes(...arrays) {
  let total = 0;
  for (const a of arrays) total += a.length;
  const out = new Uint8Array(total);
  let offset = 0;
  for (const a of arrays) {
    out.set(a, offset);
    offset += a.length;
  }
  return out;
}

function encodeVintSize(size) {
  if (size < 0x7f) return new Uint8Array([0x80 | size]);
  if (size < 0x3fff) {
    return new Uint8Array([0x40 | (size >>> 8), size & 0xff]);
  }
  if (size < 0x1fffff) {
    return new Uint8Array([0x20 | (size >>> 16), (size >>> 8) & 0xff, size & 0xff]);
  }
  return new Uint8Array([
    0x10 | (size >>> 24),
    (size >>> 16) & 0xff,
    (size >>> 8) & 0xff,
    size & 0xff
  ]);
}

function el(idBytes, ...children) {
  const body = concatBytes(...children);
  return concatBytes(new Uint8Array(idBytes), encodeVintSize(body.length), body);
}

function elUnknownSize(idBytes, ...children) {
  const unknown = new Uint8Array([0x01, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff]);
  return concatBytes(new Uint8Array(idBytes), unknown, ...children);
}

function uintBytes(val) {
  if (val === 0) return new Uint8Array([0]);
  const bytes = [];
  let v = val >>> 0;
  while (v > 0) {
    bytes.unshift(v & 0xff);
    v >>>= 8;
  }
  return new Uint8Array(bytes);
}

function float64Bytes(val) {
  const b = new Uint8Array(8);
  new DataView(b.buffer).setFloat64(0, val, false);
  return b;
}

function ascii(s) {
  const out = new Uint8Array(s.length);
  for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
  return out;
}

export function defaultOpusHead(channels = 2, sampleRate = 48000) {
  const head = new Uint8Array(19);
  head.set(ascii('OpusHead'), 0);
  head[8] = 1; // version
  head[9] = channels;
  const dv = new DataView(head.buffer);
  dv.setUint16(10, 312, true); // pre-skip (typical Android encoder)
  dv.setUint32(12, sampleRate, true);
  dv.setInt16(16, 0, true); // output gain
  head[18] = 0; // mapping family 0
  return head;
}

/**
 * Extracts raw OpusHead bytes from either a raw OpusHead packet (sent by
 * scrcpy-server v3.3.1) or an Android MediaCodec AOPUSHDR CSD packet.
 */
export function extractOpusHead(configBytes) {
  if (!configBytes || configBytes.length === 0) return defaultOpusHead();
  const bytes = configBytes instanceof Uint8Array ? configBytes : new Uint8Array(configBytes);

  // Already starts with "OpusHead"
  if (
    bytes.length >= 19 &&
    bytes[0] === 0x4f && bytes[1] === 0x70 && bytes[2] === 0x75 && bytes[3] === 0x73 &&
    bytes[4] === 0x48 && bytes[5] === 0x65 && bytes[6] === 0x61 && bytes[7] === 0x64
  ) {
    return bytes.subarray(0, 19);
  }

  // Android MediaCodec CSD "AOPUSHDR" + uint64 LE size + OpusHead
  if (
    bytes.length >= 16 + 19 &&
    bytes[0] === 0x41 && bytes[1] === 0x4f && bytes[2] === 0x50 && bytes[3] === 0x55 &&
    bytes[4] === 0x53 && bytes[5] === 0x48 && bytes[6] === 0x44 && bytes[7] === 0x52
  ) {
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const size = Number(dv.getBigUint64(8, true));
    if (size >= 19 && 16 + size <= bytes.length) {
      return bytes.subarray(16, 16 + size);
    }
  }

  return defaultOpusHead();
}

export function createInitSegment(opusHead) {
  const head = opusHead && opusHead.length >= 19 ? opusHead : defaultOpusHead();
  const channels = head[9] || 2;

  const ebmlHeader = el(
    [0x1a, 0x45, 0xdf, 0xa3],
    el([0x42, 0x86], uintBytes(1)), // EBMLVersion
    el([0x42, 0xf7], uintBytes(1)), // EBMLReadVersion
    el([0x42, 0xf2], uintBytes(4)), // EBMLMaxIDLength
    el([0x42, 0xf3], uintBytes(8)), // EBMLMaxSizeLength
    el([0x42, 0x82], ascii('webm')), // DocType
    el([0x42, 0x87], uintBytes(2)), // DocTypeVersion
    el([0x42, 0x85], uintBytes(2))  // DocTypeReadVersion
  );

  const info = el(
    [0x15, 0x49, 0xa9, 0x66],
    el([0x2a, 0xd7, 0xb1], uintBytes(1000000)), // TimecodeScale: 1ms
    el([0x4d, 0x80], ascii('ScrcpyWeb')), // MuxingApp
    el([0x57, 0x41], ascii('ScrcpyWeb'))  // WritingApp
  );

  const audioTrack = el(
    [0xe1],
    el([0xb5], float64Bytes(48000.0)), // SamplingFrequency
    el([0x9f], uintBytes(channels))   // Channels
  );

  const trackEntry = el(
    [0xae],
    el([0xd7], uintBytes(1)), // TrackNumber
    el([0x73, 0xc5], uintBytes(1)), // TrackUID
    el([0x83], uintBytes(2)), // TrackType: audio
    el([0x86], ascii('A_OPUS')), // CodecID
    el([0x63, 0xa2], head), // CodecPrivate = OpusHead
    el([0x56, 0xaa], uintBytes(6500000)), // CodecDelay (6.5ms in ns)
    el([0x56, 0xbb], uintBytes(80000000)), // SeekPreRoll (80ms in ns)
    audioTrack
  );

  const tracks = el([0x16, 0x54, 0xae, 0x6b], trackEntry);
  const segment = elUnknownSize([0x18, 0x53, 0x80, 0x67], info, tracks);

  return concatBytes(ebmlHeader, segment);
}

export function createCluster(opusPacket, timestampMs) {
  const pkt = opusPacket instanceof Uint8Array ? opusPacket : new Uint8Array(opusPacket);
  const simpleBlockBody = new Uint8Array(4 + pkt.length);
  simpleBlockBody[0] = 0x81; // track 1 vint
  simpleBlockBody[1] = 0x00; // relative timestamp hi
  simpleBlockBody[2] = 0x00; // relative timestamp lo
  simpleBlockBody[3] = 0x80; // keyframe flag
  simpleBlockBody.set(pkt, 4);

  return el(
    [0x1f, 0x43, 0xb6, 0x75],
    el([0xe7], uintBytes(Math.max(0, Math.floor(timestampMs)))),
    el([0xa3], simpleBlockBody)
  );
}
