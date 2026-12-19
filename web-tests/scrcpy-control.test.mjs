import test from 'node:test';
import assert from 'node:assert/strict';
import {
  AMOTION_ACTION_DOWN,
  AKEY_ACTION_DOWN,
  AKEYCODE_HOME,
  TYPE_INJECT_KEYCODE,
  TYPE_INJECT_SCROLL_EVENT,
  TYPE_INJECT_TEXT,
  TYPE_INJECT_TOUCH_EVENT,
  TYPE_SET_CLIPBOARD,
  TYPE_SET_DISPLAY_POWER,
  WS_CHAN_CONTROL,
  encodeKeycode,
  encodeScroll,
  encodeSetClipboard,
  encodeSetDisplayPower,
  encodeText,
  encodeTouch
} from '../app/src/main/assets/web/scrcpy-control.js';

test('encodeTouch matches scrcpy v3.3.1 32-byte layout + ws channel byte', () => {
  const msg = encodeTouch(AMOTION_ACTION_DOWN, 7, 100, 200, 1080, 2400, 1.0, 0, 0);
  assert.equal(msg.length, 33);
  assert.equal(msg[0], WS_CHAN_CONTROL);
  const dv = new DataView(msg.buffer, 1);
  assert.equal(dv.getUint8(0), TYPE_INJECT_TOUCH_EVENT);
  assert.equal(dv.getUint8(1), AMOTION_ACTION_DOWN);
  assert.equal(dv.getBigInt64(2, false), 7n);
  assert.equal(dv.getInt32(10, false), 100);
  assert.equal(dv.getInt32(14, false), 200);
  assert.equal(dv.getUint16(18, false), 1080);
  assert.equal(dv.getUint16(20, false), 2400);
  assert.equal(dv.getUint16(22, false), 0xffff);
});

test('encodeScroll matches scrcpy v3.3.1 21-byte layout with i16 fixed-point', () => {
  const msg = encodeScroll(50, 60, 1080, 2400, 0, -16, 0);
  assert.equal(msg.length, 22);
  const dv = new DataView(msg.buffer, 1);
  assert.equal(dv.getUint8(0), TYPE_INJECT_SCROLL_EVENT);
  assert.equal(dv.getInt16(13, false), 0);
  assert.equal(dv.getInt16(15, false), -32767);
});

test('encodeKeycode matches scrcpy v3.3.1 14-byte layout', () => {
  const msg = encodeKeycode(AKEY_ACTION_DOWN, AKEYCODE_HOME, 0, 0);
  assert.equal(msg.length, 15);
  const dv = new DataView(msg.buffer, 1);
  assert.equal(dv.getUint8(0), TYPE_INJECT_KEYCODE);
  assert.equal(dv.getInt32(2, false), AKEYCODE_HOME);
});

test('encodeText, encodeSetClipboard, encodeSetDisplayPower lengths match v3.3.1', () => {
  const txt = encodeText('hello');
  assert.equal(txt.length, 1 + 5 + 5);
  assert.equal(txt[1], TYPE_INJECT_TEXT);

  const clip = encodeSetClipboard(42n, true, 'abc');
  assert.equal(clip.length, 1 + 14 + 3);
  assert.equal(clip[1], TYPE_SET_CLIPBOARD);

  const pwr = encodeSetDisplayPower(false);
  assert.deepEqual(Array.from(pwr), [WS_CHAN_CONTROL, TYPE_SET_DISPLAY_POWER, 0]);
});
