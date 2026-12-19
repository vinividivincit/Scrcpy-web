/**
 * Byte-exact scrcpy-server-v3.3.1 control message encoders.
 * Every encoded message is prefixed with WebSocket channel byte 0x03.
 */

export const WS_CHAN_VIDEO = 0x01;
export const WS_CHAN_AUDIO = 0x02;
export const WS_CHAN_CONTROL = 0x03;

// Control message types (scrcpy v3.3.1 ControlMessage.java)
export const TYPE_INJECT_KEYCODE = 0;
export const TYPE_INJECT_TEXT = 1;
export const TYPE_INJECT_TOUCH_EVENT = 2;
export const TYPE_INJECT_SCROLL_EVENT = 3;
export const TYPE_BACK_OR_SCREEN_ON = 4;
export const TYPE_EXPAND_NOTIFICATION_PANEL = 5;
export const TYPE_EXPAND_SETTINGS_PANEL = 6;
export const TYPE_COLLAPSE_PANELS = 7;
export const TYPE_GET_CLIPBOARD = 8;
export const TYPE_SET_CLIPBOARD = 9;
export const TYPE_SET_DISPLAY_POWER = 10;
export const TYPE_ROTATE_DEVICE = 11;
export const TYPE_RESET_VIDEO = 17;

// Android MotionEvent actions
export const AMOTION_ACTION_DOWN = 0;
export const AMOTION_ACTION_UP = 1;
export const AMOTION_ACTION_MOVE = 2;
export const AMOTION_ACTION_CANCEL = 3;

// Android KeyEvent actions
export const AKEY_ACTION_DOWN = 0;
export const AKEY_ACTION_UP = 1;

// Android KeyEvent meta states
export const AMETA_ALT_ON = 0x02;
export const AMETA_SHIFT_ON = 0x01;
export const AMETA_CTRL_ON = 0x1000;
export const AMETA_META_ON = 0x10000;

// Common Android keycodes
export const AKEYCODE_HOME = 3;
export const AKEYCODE_BACK = 4;
export const AKEYCODE_VOLUME_UP = 24;
export const AKEYCODE_VOLUME_DOWN = 25;
export const AKEYCODE_POWER = 26;
export const AKEYCODE_APP_SWITCH = 187;

const textEncoder = new TextEncoder();

function wrapChannel(payload) {
  const out = new Uint8Array(1 + payload.length);
  out[0] = WS_CHAN_CONTROL;
  out.set(payload, 1);
  return out;
}

function clampU16(v) {
  return Math.max(0, Math.min(0xffff, Math.round(v)));
}

function floatToU16Fixed(value) {
  if (value <= 0) return 0;
  if (value >= 1) return 0xffff;
  return Math.round(value * 0xffff) & 0xffff;
}

function floatToI16FixedScroll(value) {
  // scrcpy v3.3.1 maps [-16, 16] to i16 [-32768, 32767]
  const clamped = Math.max(-16, Math.min(16, value)) / 16;
  const scaled = Math.round(clamped * 0x7fff);
  return Math.max(-32768, Math.min(32767, scaled));
}

export function encodeTouch(
  action,
  pointerId,
  x,
  y,
  screenW,
  screenH,
  pressure = 1.0,
  actionButton = 0,
  buttons = 0
) {
  const buf = new Uint8Array(32);
  const dv = new DataView(buf.buffer);
  dv.setUint8(0, TYPE_INJECT_TOUCH_EVENT);
  dv.setUint8(1, action & 0xff);
  dv.setBigInt64(2, BigInt(pointerId), false);
  dv.setInt32(10, Math.round(x), false);
  dv.setInt32(14, Math.round(y), false);
  dv.setUint16(18, clampU16(screenW), false);
  dv.setUint16(20, clampU16(screenH), false);
  dv.setUint16(22, floatToU16Fixed(action === AMOTION_ACTION_UP ? 0 : pressure), false);
  dv.setInt32(24, actionButton | 0, false);
  dv.setInt32(28, buttons | 0, false);
  return wrapChannel(buf);
}

export function encodeScroll(x, y, screenW, screenH, hScroll, vScroll, buttons = 0) {
  const buf = new Uint8Array(21);
  const dv = new DataView(buf.buffer);
  dv.setUint8(0, TYPE_INJECT_SCROLL_EVENT);
  dv.setInt32(1, Math.round(x), false);
  dv.setInt32(5, Math.round(y), false);
  dv.setUint16(9, clampU16(screenW), false);
  dv.setUint16(11, clampU16(screenH), false);
  dv.setInt16(13, floatToI16FixedScroll(hScroll), false);
  dv.setInt16(15, floatToI16FixedScroll(vScroll), false);
  dv.setInt32(17, buttons | 0, false);
  return wrapChannel(buf);
}

export function encodeKeycode(action, keycode, repeat = 0, metaState = 0) {
  const buf = new Uint8Array(14);
  const dv = new DataView(buf.buffer);
  dv.setUint8(0, TYPE_INJECT_KEYCODE);
  dv.setUint8(1, action & 0xff);
  dv.setInt32(2, keycode | 0, false);
  dv.setInt32(6, repeat | 0, false);
  dv.setInt32(10, metaState | 0, false);
  return wrapChannel(buf);
}

export function encodeText(text) {
  const raw = textEncoder.encode(text);
  const buf = new Uint8Array(5 + raw.length);
  const dv = new DataView(buf.buffer);
  dv.setUint8(0, TYPE_INJECT_TEXT);
  dv.setUint32(1, raw.length, false);
  buf.set(raw, 5);
  return wrapChannel(buf);
}

export function encodeBackOrScreenOn(action) {
  return wrapChannel(new Uint8Array([TYPE_BACK_OR_SCREEN_ON, action & 0xff]));
}

export function encodeExpandNotificationPanel() {
  return wrapChannel(new Uint8Array([TYPE_EXPAND_NOTIFICATION_PANEL]));
}

export function encodeCollapsePanels() {
  return wrapChannel(new Uint8Array([TYPE_COLLAPSE_PANELS]));
}

export function encodeSetDisplayPower(on) {
  return wrapChannel(new Uint8Array([TYPE_SET_DISPLAY_POWER, on ? 1 : 0]));
}

export function encodeRotateDevice() {
  return wrapChannel(new Uint8Array([TYPE_ROTATE_DEVICE]));
}

export function encodeGetClipboard(copyKey = 0) {
  return wrapChannel(new Uint8Array([TYPE_GET_CLIPBOARD, copyKey & 0xff]));
}

export function encodeSetClipboard(sequence, paste, text) {
  const raw = textEncoder.encode(text);
  const buf = new Uint8Array(14 + raw.length);
  const dv = new DataView(buf.buffer);
  dv.setUint8(0, TYPE_SET_CLIPBOARD);
  dv.setBigInt64(1, BigInt(sequence), false);
  dv.setUint8(9, paste ? 1 : 0);
  dv.setUint32(10, raw.length, false);
  buf.set(raw, 14);
  return wrapChannel(buf);
}

export function encodeResetVideo() {
  return wrapChannel(new Uint8Array([TYPE_RESET_VIDEO]));
}

export const KEY_CODE_MAP = {
  Enter: 66,
  NumpadEnter: 160,
  Backspace: 67,
  Delete: 112,
  Tab: 61,
  Escape: 111,
  Space: 62,
  ArrowUp: 19,
  ArrowDown: 20,
  ArrowLeft: 21,
  ArrowRight: 22,
  Home: 122,
  End: 123,
  PageUp: 92,
  PageDown: 93,
  Insert: 124,
  ShiftLeft: 59,
  ShiftRight: 60,
  ControlLeft: 113,
  ControlRight: 114,
  AltLeft: 57,
  AltRight: 58,
  MetaLeft: 117,
  MetaRight: 118,
  F1: 131, F2: 132, F3: 133, F4: 134, F5: 135, F6: 136,
  F7: 137, F8: 138, F9: 139, F10: 140, F11: 141, F12: 142,
  Digit0: 7, Digit1: 8, Digit2: 9, Digit3: 10, Digit4: 11,
  Digit5: 12, Digit6: 13, Digit7: 14, Digit8: 15, Digit9: 16,
  KeyA: 29, KeyB: 30, KeyC: 31, KeyD: 32, KeyE: 33, KeyF: 34, KeyG: 35,
  KeyH: 36, KeyI: 37, KeyJ: 38, KeyK: 39, KeyL: 40, KeyM: 41, KeyN: 42,
  KeyO: 43, KeyP: 44, KeyQ: 45, KeyR: 46, KeyS: 47, KeyT: 48, KeyU: 49,
  KeyV: 50, KeyW: 51, KeyX: 52, KeyY: 53, KeyZ: 54,
  Comma: 55, Period: 56, Minus: 69, Equal: 70, BracketLeft: 71,
  BracketRight: 72, Backslash: 73, Semicolon: 74, Quote: 75,
  Slash: 76, Backquote: 68
};

export function eventMetaState(e) {
  let meta = 0;
  if (e.shiftKey) meta |= AMETA_SHIFT_ON;
  if (e.ctrlKey) meta |= AMETA_CTRL_ON;
  if (e.altKey) meta |= AMETA_ALT_ON;
  if (e.metaKey) meta |= AMETA_META_ON;
  return meta;
}
