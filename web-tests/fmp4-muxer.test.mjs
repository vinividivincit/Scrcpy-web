import test from 'node:test';
import assert from 'node:assert/strict';
import { annexBToAvcc, createInitSegment, createMediaSegment } from '../app/src/main/assets/web/fmp4-muxer.js';

const SAMPLE_SPS = new Uint8Array([0x67, 0x42, 0xc0, 0x1f, 0xda, 0x01, 0x40, 0x16, 0xec]);
const SAMPLE_PPS = new Uint8Array([0x68, 0xce, 0x3c, 0x80]);

function readFourCC(bytes, offset) {
  return String.fromCharCode(bytes[offset], bytes[offset + 1], bytes[offset + 2], bytes[offset + 3]);
}

test('createInitSegment produces ftyp + moov with valid box sizes', () => {
  const seg = createInitSegment(SAMPLE_SPS, SAMPLE_PPS, 1280, 720);
  const dv = new DataView(seg.buffer, seg.byteOffset, seg.byteLength);
  const ftypSize = dv.getUint32(0, false);
  assert.equal(readFourCC(seg, 4), 'ftyp');
  assert.equal(readFourCC(seg, ftypSize + 4), 'moov');
  const moovSize = dv.getUint32(ftypSize, false);
  assert.equal(ftypSize + moovSize, seg.length);
});

test('annexBToAvcc strips SPS/PPS and length-prefixes IDR slice', () => {
  const idr = new Uint8Array([0x65, 0x88, 0x84, 0x00, 0x10]);
  const annexB = new Uint8Array([
    0, 0, 0, 1, ...SAMPLE_SPS,
    0, 0, 0, 1, ...SAMPLE_PPS,
    0, 0, 0, 1, ...idr
  ]);
  const avcc = annexBToAvcc(annexB);
  assert.equal(avcc.length, 4 + idr.length);
  assert.equal(new DataView(avcc.buffer).getUint32(0, false), idr.length);
  assert.deepEqual(Array.from(avcc.subarray(4)), Array.from(idr));
});

test('createMediaSegment patches trun data_offset to point into mdat payload', () => {
  const payload = new Uint8Array([0, 0, 0, 5, 0x65, 1, 2, 3, 4]);
  const seg = createMediaSegment(payload, 1, 0, 1500, true);
  const dv = new DataView(seg.buffer, seg.byteOffset, seg.byteLength);
  const moofSize = dv.getUint32(0, false);
  assert.equal(readFourCC(seg, 4), 'moof');
  assert.equal(readFourCC(seg, moofSize + 4), 'mdat');
  const dataOffset = dv.getUint32(moofSize - 16, false);
  assert.equal(dataOffset, moofSize + 8);
  assert.equal(moofSize + 8 + payload.length, seg.length);
});
