/**
 * Dual-mode Opus audio player:
 *  - WebCodecs AudioDecoder + Web Audio API on secure contexts
 *  - MSE WebM Opus (<audio>) fallback on plain HTTP
 */
import { createCluster, createInitSegment, extractOpusHead } from './webm-opus-muxer.js';

export class AudioPlayer {
  constructor(audioEl) {
    this.audioEl = audioEl;
    this.muted = true;
    this.opusHead = null;
    this.useWebCodecs = Boolean(
      window.isSecureContext && typeof window.AudioDecoder !== 'undefined'
    );

    // WebCodecs + Web Audio state
    this.audioCtx = null;
    this.decoder = null;
    this.nextPlayTime = 0;

    // MSE state
    this.mediaSource = null;
    this.sourceBuffer = null;
    this.mseQueue = [];
    this.mseInited = false;
    this.startPtsUs = null;
  }

  setMuted(muted) {
    this.muted = muted;
    this.audioEl.muted = muted;
    if (!muted) {
      if (this.useWebCodecs) {
        this.ensureAudioCtx();
        this.audioCtx?.resume?.().catch(() => {});
      } else {
        this.audioEl.play().catch(() => {});
      }
    }
  }

  ensureAudioCtx() {
    if (!this.audioCtx) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (Ctx) {
        this.audioCtx = new Ctx({ sampleRate: 48000 });
      }
    }
  }

  ensureWebCodecsDecoder() {
    if (this.decoder && this.decoder.state === 'configured') return true;
    if (!this.useWebCodecs) return false;
    try {
      this.decoder = new window.AudioDecoder({
        output: (audioData) => this.playAudioData(audioData),
        error: (e) => {
          console.warn('AudioDecoder error:', e);
        }
      });
      const cfg = {
        codec: 'opus',
        sampleRate: 48000,
        numberOfChannels: this.opusHead ? (this.opusHead[9] || 2) : 2
      };
      if (this.opusHead) {
        cfg.description = this.opusHead;
      }
      this.decoder.configure(cfg);
      return true;
    } catch (e) {
      console.warn('AudioDecoder configure failed:', e);
      return false;
    }
  }

  playAudioData(audioData) {
    try {
      if (this.muted || !this.audioCtx || this.audioCtx.state !== 'running') return;
      const channels = audioData.numberOfChannels;
      const frames = audioData.numberOfFrames;
      const buf = this.audioCtx.createBuffer(channels, frames, audioData.sampleRate);
      for (let ch = 0; ch < channels; ch++) {
        const dst = buf.getChannelData(ch);
        audioData.copyTo(dst, { planeIndex: ch, format: 'f32-planar' });
      }
      const src = this.audioCtx.createBufferSource();
      src.buffer = buf;
      src.connect(this.audioCtx.destination);

      const now = this.audioCtx.currentTime;
      if (this.nextPlayTime < now || this.nextPlayTime - now > 0.25) {
        this.nextPlayTime = now + 0.04;
      }
      src.start(this.nextPlayTime);
      this.nextPlayTime += buf.duration;
    } catch {
      // Ignore transient format mismatch
    } finally {
      audioData.close();
    }
  }

  ensureMse() {
    if (this.mediaSource) return;
    if (typeof window.MediaSource === 'undefined') return;
    if (!MediaSource.isTypeSupported('audio/webm; codecs="opus"')) return;
    const ms = new MediaSource();
    this.mediaSource = ms;
    this.audioEl.src = URL.createObjectURL(ms);
    this.audioEl.muted = this.muted;
    ms.addEventListener('sourceopen', () => {
      if (this.mediaSource !== ms) return;
      try {
        const sb = ms.addSourceBuffer('audio/webm; codecs="opus"');
        sb.mode = 'segments';
        sb.addEventListener('updateend', () => this.flushMse());
        this.sourceBuffer = sb;
        this.tryAppendInit();
      } catch (e) {
        console.warn('Audio MSE init failed:', e);
      }
    });
  }

  tryAppendInit() {
    if (!this.sourceBuffer || this.mseInited) return;
    const head = this.opusHead || extractOpusHead(null);
    this.mseInited = true;
    this.enqueueMse(createInitSegment(head));
  }

  enqueueMse(bytes) {
    if (this.mseQueue.length > 40) this.mseQueue.length = 0;
    this.mseQueue.push(bytes);
    this.flushMse();
  }

  flushMse() {
    const sb = this.sourceBuffer;
    if (!sb || sb.updating || this.mseQueue.length === 0) return;
    try {
      sb.appendBuffer(this.mseQueue.shift());
      if (sb.buffered.length > 0 && !this.muted) {
        const end = sb.buffered.end(sb.buffered.length - 1);
        if (end - this.audioEl.currentTime > 0.35) {
          this.audioEl.currentTime = Math.max(sb.buffered.start(0), end - 0.08);
        }
        if (this.audioEl.paused) this.audioEl.play().catch(() => {});
      }
    } catch {
      // Ignore transient buffer errors
    }
  }

  handlePacket(payload, ptsUs, isConfig) {
    if (isConfig) {
      this.opusHead = extractOpusHead(payload);
      if (this.useWebCodecs) {
        if (this.decoder) {
          try { this.decoder.close(); } catch {}
          this.decoder = null;
        }
        this.ensureWebCodecsDecoder();
      } else {
        this.ensureMse();
        this.tryAppendInit();
      }
      return;
    }

    if (this.muted) return;

    if (this.useWebCodecs) {
      this.ensureAudioCtx();
      if (!this.ensureWebCodecsDecoder()) return;
      try {
        this.decoder.decode(new window.EncodedAudioChunk({
          type: 'key',
          timestamp: Number(ptsUs),
          data: payload
        }));
      } catch {
        // Skip malformed packet
      }
    } else {
      this.ensureMse();
      if (!this.sourceBuffer) return;
      if (!this.mseInited) this.tryAppendInit();
      if (this.startPtsUs === null) this.startPtsUs = Number(ptsUs);
      const tsMs = (Number(ptsUs) - this.startPtsUs) / 1000;
      this.enqueueMse(createCluster(payload, tsMs));
    }
  }

  destroy() {
    if (this.decoder) {
      try { this.decoder.close(); } catch {}
      this.decoder = null;
    }
    if (this.audioCtx) {
      try { this.audioCtx.close(); } catch {}
      this.audioCtx = null;
    }
    if (this.mediaSource) {
      try { if (this.audioEl.src) URL.revokeObjectURL(this.audioEl.src); } catch {}
      this.audioEl.removeAttribute('src');
      this.mediaSource = null;
      this.sourceBuffer = null;
    }
  }
}
