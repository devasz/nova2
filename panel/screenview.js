// ScreenView: H.264 via WebCodecs when available, polled JPEG screenshot fallback.
export class ScreenView {
  /**
   * @param {HTMLCanvasElement} canvas
   * @param {object} io  { getToken(): string, screenshotUrl: string, pollMs?: number }
   */
  constructor(canvas, io) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d');
    this.io = io;
    this.codecOk = typeof window !== 'undefined' && 'VideoDecoder' in window;
    this.decoder = null;
    this.pollTimer = null;
    this.frameCount = 0;
    this.stopped = false;
  }

  get notice() {
    return this.codecOk
      ? 'H.264 decode via WebCodecs available; falling back to screenshots if configure fails.'
      : 'H.264 decode requires WebCodecs; browser support: no. Showing polled screenshots instead.';
  }

  start() {
    this.stopped = false;
    if (!this.codecOk) this.startPolling();
  }

  stop() {
    this.stopped = true;
    if (this.pollTimer) { clearInterval(this.pollTimer); this.pollTimer = null; }
    if (this.decoder) { try { this.decoder.close(); } catch { /* already closed */ } this.decoder = null; }
  }

  startPolling() {
    if (this.pollTimer || this.stopped) return;
    this.pollTimer = setInterval(() => this.pollScreenshot(), this.io.pollMs ?? 1000);
    this.pollScreenshot();
  }

  async pollScreenshot() {
    if (this.stopped) return;
    try {
      const res = await fetch(this.io.screenshotUrl, {
        headers: { Authorization: 'Bearer ' + this.io.getToken() },
      });
      if (!res.ok) return;
      const blob = await res.blob();
      const bmp = await createImageBitmap(blob);
      this.canvas.width = bmp.width;
      this.canvas.height = bmp.height;
      this.ctx.drawImage(bmp, 0, 0);
      bmp.close();
    } catch { /* device offline or screenshot unavailable; keep last frame */ }
  }

  /** Configure decoder from an SPS/PPS (avcC-style) description, or default profile. */
  async configure(description) {
    if (!this.codecOk) return false;
    const cfg = {
      codec: 'avc1.640028',
      optimizeForLatency: true,
      ...(description ? { description } : {}),
    };
    try {
      this.decoder = new VideoDecoder({
        output: (frame) => this.drawFrame(frame),
        error: () => { this.decoder = null; this.startPolling(); },
      });
      this.decoder.configure(cfg);
      return true;
    } catch {
      this.decoder = null;
      this.startPolling();
      return false;
    }
  }

  /** Feed one Annex-B H.264 access unit. p.b bytes, key = keyframe. */
  handleFrame(bytes, key) {
    if (this.stopped || !this.decoder) return;
    if (key && this.decoder.state === 'unconfigured') return;
    try {
      this.decoder.decode(new EncodedVideoChunk({
        type: key ? 'key' : 'delta',
        timestamp: this.frameCount++ * (1e6 / 30),
        data: bytes,
      }));
    } catch {
      this.decoder = null;
      this.startPolling();
    }
  }

  drawFrame(frame) {
    this.canvas.width = frame.displayWidth;
    this.canvas.height = frame.displayHeight;
    this.ctx.drawImage(frame, 0, 0);
    frame.close();
  }
}

/** Scale panel canvas coordinates to device display pixels. Pure, exported for tests. */
export function scalePoint(clientX, clientY, canvas, deviceW, deviceH) {
  const rect = canvas.getBoundingClientRect();
  const x = Math.round((clientX - rect.left) / rect.width * deviceW);
  const y = Math.round((clientY - rect.top) / rect.height * deviceH);
  return {
    x: Math.min(Math.max(x, 0), deviceW - 1),
    y: Math.min(Math.max(y, 0), deviceH - 1),
  };
}
