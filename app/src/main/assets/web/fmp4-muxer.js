/**
 * Minimal ISO BMFF fragmented MP4 (fMP4) muxer for H.264 MSE playback over plain HTTP.
 */
import { splitAnnexBNalus } from './h264-sps.js';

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

function u32(v) {
  const b = new Uint8Array(4);
  new DataView(b.buffer).setUint32(0, v >>> 0, false);
  return b;
}

function u16(v) {
  const b = new Uint8Array(2);
  new DataView(b.buffer).setUint16(0, v & 0xffff, false);
  return b;
}

function u8(v) {
  return new Uint8Array([v & 0xff]);
}

function str4(s) {
  return new Uint8Array([
    s.charCodeAt(0),
    s.charCodeAt(1),
    s.charCodeAt(2),
    s.charCodeAt(3)
  ]);
}

function box(type, ...payloads) {
  let size = 8;
  for (const p of payloads) size += p.length;
  return concatBytes(u32(size), str4(type), ...payloads);
}

function fullBox(type, version, flags, ...payloads) {
  const vf = new Uint8Array([
    version & 0xff,
    (flags >>> 16) & 0xff,
    (flags >>> 8) & 0xff,
    flags & 0xff
  ]);
  return box(type, vf, ...payloads);
}

const IDENTITY_MATRIX = concatBytes(
  u32(0x00010000), u32(0), u32(0),
  u32(0), u32(0x00010000), u32(0),
  u32(0), u32(0), u32(0x40000000)
);

function buildAvcC(sps, pps) {
  return box(
    'avcC',
    u8(1), // configurationVersion
    u8(sps[1]), // AVCProfileIndication
    u8(sps[2]), // profile_compatibility
    u8(sps[3]), // AVCLevelIndication
    u8(0xff), // lengthSizeMinusOne = 3 (4-byte lengths)
    u8(0xe1), // numOfSequenceParameterSets = 1
    u16(sps.length),
    sps,
    u8(1), // numOfPictureParameterSets = 1
    u16(pps.length),
    pps
  );
}

export function createInitSegment(sps, pps, width, height, timescale = 90000) {
  const ftyp = box(
    'ftyp',
    str4('isom'),
    u32(0x200),
    str4('isom'),
    str4('iso6'),
    str4('avc1'),
    str4('mp41')
  );

  const mvhd = fullBox(
    'mvhd', 0, 0,
    u32(0), // creation_time
    u32(0), // modification_time
    u32(timescale),
    u32(0), // duration
    u32(0x00010000), // rate 1.0
    u16(0x0100), // volume 1.0
    new Uint8Array(10), // reserved
    IDENTITY_MATRIX,
    new Uint8Array(24), // pre_defined
    u32(2) // next_track_ID
  );

  const tkhd = fullBox(
    'tkhd', 0, 0x000003, // enabled + in_movie
    u32(0),
    u32(0),
    u32(1), // track_ID
    u32(0),
    u32(0), // duration
    new Uint8Array(8),
    u16(0),
    u16(0),
    u16(0),
    u16(0),
    IDENTITY_MATRIX,
    u32(width << 16),
    u32(height << 16)
  );

  const mdhd = fullBox(
    'mdhd', 0, 0,
    u32(0),
    u32(0),
    u32(timescale),
    u32(0),
    u16(0x55c4), // 'und'
    u16(0)
  );

  const hdlr = fullBox(
    'hdlr', 0, 0,
    u32(0),
    str4('vide'),
    new Uint8Array(12),
    new TextEncoder().encode('VideoHandler\0')
  );

  const vmhd = fullBox('vmhd', 0, 1, new Uint8Array(8));
  const url = fullBox('url ', 0, 1);
  const dref = fullBox('dref', 0, 0, u32(1), url);
  const dinf = box('dinf', dref);

  const avc1 = box(
    'avc1',
    new Uint8Array(6), // reserved
    u16(1), // data_reference_index
    new Uint8Array(16), // pre_defined + reserved
    u16(width),
    u16(height),
    u32(0x00480000), // horizresolution 72dpi
    u32(0x00480000), // vertresolution 72dpi
    u32(0), // reserved
    u16(1), // frame_count
    new Uint8Array(32), // compressorname
    u16(0x0018), // depth
    u16(0xffff), // pre_defined = -1
    buildAvcC(sps, pps)
  );

  const stsd = fullBox('stsd', 0, 0, u32(1), avc1);
  const stts = fullBox('stts', 0, 0, u32(0));
  const stsc = fullBox('stsc', 0, 0, u32(0));
  const stsz = fullBox('stsz', 0, 0, u32(0), u32(0));
  const stco = fullBox('stco', 0, 0, u32(0));
  const stbl = box('stbl', stsd, stts, stsc, stsz, stco);
  const minf = box('minf', vmhd, dinf, stbl);
  const mdia = box('mdia', mdhd, hdlr, minf);
  const trak = box('trak', tkhd, mdia);

  const trex = fullBox(
    'trex', 0, 0,
    u32(1), // track_ID
    u32(1), // default_sample_description_index
    u32(0), // default_sample_duration
    u32(0), // default_sample_size
    u32(0)  // default_sample_flags
  );
  const mvex = box('mvex', trex);
  const moov = box('moov', mvhd, trak, mvex);

  return concatBytes(ftyp, moov);
}

export function annexBToAvcc(annexBBytes) {
  const nalus = splitAnnexBNalus(annexBBytes);
  const parts = [];
  for (const nalu of nalus) {
    if (nalu.length === 0) continue;
    const type = nalu[0] & 0x1f;
    // Strip SPS (7) and PPS (8) from media samples; they belong in avcC.
    if (type === 7 || type === 8) continue;
    parts.push(u32(nalu.length));
    parts.push(nalu);
  }
  return concatBytes(...parts);
}

export function createMediaSegment(avccPayload, sequenceNumber, baseDecodeTime, duration, isKeyframe) {
  const mfhd = fullBox('mfhd', 0, 0, u32(sequenceNumber));
  // tfhd: default-base-is-moof (0x020000) | sample-duration-present (0x000008) | sample-flags-present (0x000020)
  const sampleFlags = isKeyframe ? 0x02000000 : 0x01010000;
  const tfhd = fullBox('tfhd', 0, 0x020000, u32(1));
  // Use tfdt version 0 for 32-bit baseMediaDecodeTime (good for >13 hours at 90kHz)
  const tfdt = fullBox('tfdt', 0, 0, u32(baseDecodeTime >>> 0));

  // trun: data-offset-present (0x000001) | sample-duration (0x000100) | sample-size (0x000200) | sample-flags (0x000400)
  const trunFlags = 0x000701;
  const placeholderTrun = fullBox(
    'trun', 0, trunFlags,
    u32(1), // sample_count
    u32(0), // data_offset (patched below)
    u32(duration >>> 0),
    u32(avccPayload.length),
    u32(sampleFlags)
  );
  const traf = box('traf', tfhd, tfdt, placeholderTrun);
  const moof = box('moof', mfhd, traf);

  // Patch data_offset = moof.length + 8 (mdat header size)
  const dataOffset = moof.length + 8;
  const trunOffset = moof.length - 16; // 4x u32 after version+flags+count (data_offset is 16 bytes from end of moof)
  new DataView(moof.buffer, moof.byteOffset).setUint32(trunOffset, dataOffset, false);

  const mdat = box('mdat', avccPayload);
  return concatBytes(moof, mdat);
}
