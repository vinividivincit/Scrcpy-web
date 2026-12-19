import test from 'node:test';
import assert from 'node:assert/strict';
import { createCluster, createInitSegment, defaultOpusHead, extractOpusHead } from '../app/src/main/assets/web/webm-opus-muxer.js';

test('extractOpusHead handles raw OpusHead', () => {
  const raw = defaultOpusHead(2, 48000);
  const extracted = extractOpusHead(raw);
  assert.equal(extracted.length, 19);
  assert.equal(String.fromCharCode(...extracted.subarray(0, 8)), 'OpusHead');
});

test('extractOpusHead unwraps Android MediaCodec AOPUSHDR CSD', () => {
  const head = defaultOpusHead(2, 48000);
  const csd = new Uint8Array(16 + head.length);
  csd.set(new TextEncoder().encode('AOPUSHDR'), 0);
  new DataView(csd.buffer).setBigUint64(8, BigInt(head.length), true);
  csd.set(head, 16);

  const extracted = extractOpusHead(csd);
  assert.deepEqual(Array.from(extracted), Array.from(head));
});

test('createInitSegment starts with EBML header and contains A_OPUS', () => {
  const init = createInitSegment(defaultOpusHead());
  assert.deepEqual(Array.from(init.subarray(0, 4)), [0x1a, 0x45, 0xdf, 0xa3]);
  const text = new TextDecoder('latin1').decode(init);
  assert.ok(text.includes('webm'));
  assert.ok(text.includes('A_OPUS'));
});

test('createCluster starts with Cluster EBML ID', () => {
  const cluster = createCluster(new Uint8Array([0xfc, 0x01, 0x02]), 20);
  assert.deepEqual(Array.from(cluster.subarray(0, 4)), [0x1f, 0x43, 0xb6, 0x75]);
});
