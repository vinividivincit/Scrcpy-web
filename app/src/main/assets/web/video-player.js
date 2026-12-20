/**
 * Dual-mode H.264 video player:
 *  - WebCodecs (VideoDecoder -> <canvas>) on secure contexts (HTTPS / localhost)
 *  - MSE fMP4 (MediaSource -> <video>) fallback on plain HTTP
 */
import { extractSpsPps, parseSps } from './h264-sps.js';
import { annexBToAvcc, createInitSegment, createMediaSegment } from './fmp4-muxer.js';

function concat(a, b) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}

export class VideoPlayer {
  constructor(canvas, videoEl, onStats) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d', { alpha: false });
    this.videoEl = videoEl;
    this.onStats = onStats || (() => {});

    this.mode = 'init';
    this.width = 0;
    this.height = 0;
    this.codecString = 'avc1.42e01f';

    // WebCodecs state
    this.decoder = null;
    this.waitingForKey = true;
    this.latestConfig = null;

    // MSE state
    this.mediaSource = null;
    this.sourceBuffer = null;
    this.mseQueue = [];
    this.mseReady = false;
    this.mseSeq = 1;
    this.mseBaseTime = 0;
    this.lastPtsUs = null;
    this.mseNeedsInit = true;
    this.pendingMseKeyFrame = null;
    this.pendingPruneEnd = null;
    this.sps = null;
    this.pps = null;

    // FPS tracking
    this.frameCount = 0;
    this.fpsTimer = setInterval(() => {
      this.onStats({
        mode: this.mode,
        width: this.width,
        height: this.height,
        fps: this.frameCount
      });
      this.frameCount = 0;
    }, 1000);

    this.useWebCodecs = Boolean(
      window.isSecureContext && typeof window.VideoDecoder !== 'undefined'
    );
    this.initMode(this.useWebCodecs ? 'WebCodecs' : 'MSE');
  }

  initMode(mode) {
    this.destroyDecoderOnly();
    this.mode = mode;
    this.waitingForKey = true;

    if (mode === 'WebCodecs') {
      this.videoEl.classList.add('hidden');
      this.canvas.classList.remove('hidden');
      this.setupWebCodecs();
    } else {
      this.canvas.classList.add('hidden');
      this.videoEl.classList.remove('hidden');
      this.setupMse();
    }
  }

  setupWebCodecs() {
    this.decoder = new window.VideoDecoder({
      output: (frame) => {
        try {
          if (this.canvas.width !== frame.displayWidth || this.canvas.height !== frame.displayHeight) {
            this.canvas.width = frame.displayWidth;
            this.canvas.height = frame.displayHeight;
            this.width = frame.displayWidth;
            this.height = frame.displayHeight;
          }
          this.ctx.drawImage(frame, 0, 0);
          this.frameCount++;
        } finally {
          frame.close();
        }
      },
      error: (err) => {
        console.warn('WebCodecs decoder error, falling back to MSE:', err);
        if (this.mode === 'WebCodecs' && typeof window.MediaSource !== 'undefined') {
          this.initMode('MSE');
        }
      }
    });
    try {
      this.decoder.configure({
        codec: this.codecString,
        optimizeForLatency: true,
        hardwareAcceleration: 'prefer-hardware'
      });
    } catch (e) {
      console.warn('WebCodecs configure failed, falling back to MSE:', e);
      this.initMode('MSE');
    }
  }

  setupMse() {
    if (typeof window.MediaSource === 'undefined') {
      this.mode = 'Unsupported';
      return;
    }
    this.mseQueue = [];
    this.mseReady = false;
    this.mseSeq = 1;
    this.mseBaseTime = 0;
    this.lastPtsUs = null;
    this.mseNeedsInit = true;
    this.pendingMseKeyFrame = null;
    this.pendingPruneEnd = null;

    const ms = new MediaSource();
    this.mediaSource = ms;
    this.videoEl.src = URL.createObjectURL(ms);
    ms.addEventListener('sourceopen', () => {
      if (this.mediaSource !== ms) return;
      this.mseReady = true;
      this.tryInitMseBuffer();
    });
    this.videoEl.play().catch(() => {});
  }

  tryInitMseBuffer() {
    if (!this.mseReady || !this.sps || !this.pps || this.sourceBuffer) return;
    const mime = `video/mp4; codecs="${this.codecString}"`;
    if (!MediaSource.isTypeSupported(mime)) {
      console.warn('MSE mime not supported:', mime);
      return;
    }
    try {
      const sb = this.mediaSource.addSourceBuffer(mime);
      sb.mode = 'segments';
      sb.addEventListener('updateend', () => this.flushMseQueue());
      this.sourceBuffer = sb;
      this.appendMseInit();
      if (this.pendingMseKeyFrame) {
        const kf = this.pendingMseKeyFrame;
        this.pendingMseKeyFrame = null;
        this.appendMseMediaPacket(kf.payload, kf.ptsUs, true);
      }
    } catch (e) {
      console.warn('Failed to create MSE SourceBuffer:', e);
    }
  }

  appendMseInit() {
    if (!this.sourceBuffer || !this.sps || !this.pps || !this.width || !this.height) return;
    const initSeg = createInitSegment(this.sps, this.pps, this.width, this.height, 90000);
    this.mseNeedsInit = false;
    this.enqueueMse(initSeg);
  }

  enqueueMse(bytes) {
    if (this.mseQueue.length > 60) {
      this.mseQueue.length = 0;
      this.waitingForKey = true;
      return;
    }
    this.mseQueue.push(bytes);
    this.flushMseQueue();
  }

  flushMseQueue() {
    const sb = this.sourceBuffer;
    if (!sb || sb.updating) return;

    if (sb.buffered.length > 0) {
      const start = sb.buffered.start(0);
      const end = sb.buffered.end(sb.buffered.length - 1);
      if (end - this.videoEl.currentTime > 0.3) {
        this.videoEl.currentTime = Math.max(start, end - 0.05);
      }
      if (this.pendingPruneEnd !== null && this.pendingPruneEnd !== undefined) {
        const pruneEnd = this.pendingPruneEnd;
        this.pendingPruneEnd = null;
        if (pruneEnd > start) {
          try {
            sb.remove(start, pruneEnd);
            return;
          } catch (e) {
            console.warn('MSE prune failed:', e);
          }
        }
      }
      if (end - start > 6) {
        try {
          sb.remove(start, end - 2);
          return;
        } catch (e) {
          console.warn('MSE prune failed:', e);
        }
      }
    }

    if (this.mseQueue.length === 0) return;
    const chunk = this.mseQueue.shift();
    try {
      sb.appendBuffer(chunk);
      if (this.videoEl.paused) {
        this.videoEl.play().catch(() => {});
      }
    } catch (e) {
      if (e && e.name === 'QuotaExceededError' && sb.buffered.length > 0) {
        this.mseQueue.unshift(chunk);
        const start = sb.buffered.start(0);
        const end = sb.buffered.end(sb.buffered.length - 1);
        this.pendingPruneEnd = Math.max(start + 0.1, end - 0.5);
        try {
          sb.remove(start, this.pendingPruneEnd);
          this.pendingPruneEnd = null;
        } catch (removeErr) {
          console.warn('MSE quota prune failed:', removeErr);
        }
        return;
      }
      console.warn('MSE appendBuffer failed:', e);
    }
  }

  handlePacket(payload, ptsUs, isConfig, isKeyFrame) {
    if (isConfig) {
      const { sps, pps } = extractSpsPps(payload);
      let sizeChanged = false;
      if (sps && pps) {
        this.sps = sps;
        this.pps = pps;
        const info = parseSps(sps);
        if (info) {
          if (info.width !== this.width || info.height !== this.height || info.codecString !== this.codecString) {
            sizeChanged = true;
          }
          this.width = info.width;
          this.height = info.height;
          this.codecString = info.codecString;
        }
      }
      this.latestConfig = payload;

      if (this.mode === 'WebCodecs' && this.decoder && this.decoder.state === 'configured' && sizeChanged) {
        try {
          this.decoder.configure({
            codec: this.codecString,
            optimizeForLatency: true,
            hardwareAcceleration: 'prefer-hardware'
          });
          this.waitingForKey = true;
        } catch (e) {
          console.warn('WebCodecs reconfigure failed:', e);
        }
      } else if (this.mode === 'MSE') {
        if (!this.sourceBuffer) {
          this.tryInitMseBuffer();
        } else if (sizeChanged) {
          this.appendMseInit();
        }
      }
      return;
    }

    if (this.mode === 'WebCodecs') {
      if (!this.decoder || this.decoder.state !== 'configured') return;
      if (this.waitingForKey) {
        if (!isKeyFrame) return;
        this.waitingForKey = false;
      }
      let data = payload;
      if (isKeyFrame && this.latestConfig) {
        data = concat(this.latestConfig, payload);
      }
      try {
        this.decoder.decode(new window.EncodedVideoChunk({
          type: isKeyFrame ? 'key' : 'delta',
          timestamp: Number(ptsUs),
          data
        }));
      } catch (e) {
        console.warn('WebCodecs decode error:', e);
        this.waitingForKey = true;
      }
    } else if (this.mode === 'MSE') {
      if (!this.sourceBuffer || this.mseNeedsInit) {
        if (isKeyFrame) {
          this.pendingMseKeyFrame = { payload, ptsUs };
        }
        if (this.sps && this.pps && !this.sourceBuffer) this.tryInitMseBuffer();
        return;
      }
      if (this.waitingForKey) {
        if (!isKeyFrame) return;
        this.waitingForKey = false;
      }
      this.appendMseMediaPacket(payload, ptsUs, isKeyFrame);
    }
  }

  appendMseMediaPacket(payload, ptsUs, isKeyFrame) {
    const avcc = annexBToAvcc(payload);
    if (avcc.length === 0) return;

    this.waitingForKey = false;
    let duration = 1500; // ~60fps default (90000/60)
    if (this.lastPtsUs !== null) {
      const diffUs = Number(ptsUs) - this.lastPtsUs;
      if (diffUs > 1000 && diffUs < 200000) {
        duration = Math.round((diffUs * 90000) / 1000000);
      }
    }
    this.lastPtsUs = Number(ptsUs);
    const seg = createMediaSegment(avcc, this.mseSeq++, this.mseBaseTime, duration, isKeyFrame);
    this.mseBaseTime = (this.mseBaseTime + duration) >>> 0;
    this.enqueueMse(seg);
    this.frameCount++;
  }

  setServerSize(width, height) {
    if (width > 0 && height > 0) {
      this.width = width;
      this.height = height;
    }
  }

  getActiveElement() {
    return this.mode === 'WebCodecs' ? this.canvas : this.videoEl;
  }

  getDisplayRect() {
    const el = this.getActiveElement();
    const rect = el.getBoundingClientRect();
    const srcW = this.width || el.videoWidth || el.width || 1;
    const srcH = this.height || el.videoHeight || el.height || 1;
    const elemRatio = rect.width / Math.max(1, rect.height);
    const srcRatio = srcW / Math.max(1, srcH);

    let drawW = rect.width;
    let drawH = rect.height;
    let offsetX = 0;
    let offsetY = 0;

    if (elemRatio > srcRatio) {
      drawW = rect.height * srcRatio;
      offsetX = (rect.width - drawW) / 2;
    } else {
      drawH = rect.width / srcRatio;
      offsetY = (rect.height - drawH) / 2;
    }

    return {
      left: rect.left + offsetX,
      top: rect.top + offsetY,
      width: drawW,
      height: drawH,
      sourceWidth: srcW,
      sourceHeight: srcH
    };
  }

  destroyDecoderOnly() {
    if (this.decoder) {
      try {
        this.decoder.close();
      } catch {}
      this.decoder = null;
    }
    if (this.mediaSource) {
      try {
        if (this.videoEl.src) URL.revokeObjectURL(this.videoEl.src);
      } catch {}
      this.videoEl.removeAttribute('src');
      this.mediaSource = null;
      this.sourceBuffer = null;
    }
  }

  destroy() {
    clearInterval(this.fpsTimer);
    this.destroyDecoderOnly();
  }
}
