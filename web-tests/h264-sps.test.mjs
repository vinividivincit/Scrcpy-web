import test from 'node:test';
import assert from 'node:assert/strict';
import { splitAnnexBNalus, extractSpsPps, parseSps } from '../app/src/main/assets/web/h264-sps.js';

// Baseline 1280x720 H.264 SPS (no start code)
const SAMPLE_SPS_1280x720 = new Uint8Array([
  0x67, 0x42, 0xc0, 0x1f, 0xda, 0x01, 0x40, 0x16, 0xec, 0x04, 0x40, 0x00, 0x00, 0x03, 0x00, 0x40, 0x00, 0x00, 0x0f, 0x03, 0xc6, 0x0c, 0x65, 0x80
]);
const SAMPLE_PPS = new Uint8Array([0x68, 0xce, 0x3c, 0x80]);

test('splitAnnexBNalus splits 3-byte and 4-byte start codes', () => {
  const stream = new Uint8Array([
    0, 0, 0, 1, ...SAMPLE_SPS_1280x720,
    0, 0, 1, ...SAMPLE_PPS
  ]);
  const nalus = splitAnnexBNalus(stream);
  assert.equal(nalus.length, 2);
  assert.deepEqual(Array.from(nalus[0]), Array.from(SAMPLE_SPS_1280x720));
  assert.deepEqual(Array.from(nalus[1]), Array.from(SAMPLE_PPS));
});

test('extractSpsPps extracts SPS and PPS', () => {
  const stream = new Uint8Array([
    0, 0, 0, 1, ...SAMPLE_SPS_1280x720,
    0, 0, 0, 1, ...SAMPLE_PPS
  ]);
  const { sps, pps } = extractSpsPps(stream);
  assert.ok(sps && pps);
  assert.equal(sps[0] & 0x1f, 7);
  assert.equal(pps[0] & 0x1f, 8);
});

test('parseSps decodes 1280x720 Baseline SPS with emulation prevention', () => {
  const info = parseSps(SAMPLE_SPS_1280x720);
  assert.ok(info);
  assert.equal(info.width, 1280);
  assert.equal(info.height, 720);
  assert.equal(info.codecString, 'avc1.42c01f');
});
