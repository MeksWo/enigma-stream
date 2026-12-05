/**
 * ENIGMA GPU Video Upscaler (Nuvio Anime4K & FidelityFX CAS Engine)
 * Real-time 60 FPS WebGL fragment shader upscaling & line reconstruction.
 * Adapted from NuvioCodeineXO (Anime4K Fast, Line Recovery, Sharp HQ) + AMD FidelityFX CAS.
 * 
 * Includes:
 * 1. Strict Aspect Ratio Preserving Canvas (Zero Stretch for 4:3, 16:9, 21:9)
 * 2. Real-time paused frame redraw on mode change
 * 3. Full interactive dropdown menu with descriptions & active indicators
 */

class EnigmaGpuUpscaler {
  constructor(videoEl, canvasEl) {
    this.video = videoEl;
    this.canvas = canvasEl;
    this.gl = null;
    this.currentMode = 'off'; // 'off' | 'anime4k_fast' | 'anime4k_line' | 'anime4k_sharp' | 'cas_ultra'
    this.contentGroup = 'cinema'; // 'anime' | 'cinema' (separates cel-shader preset from live-action cinema)
    this.animId = null;
    this.vfcId = null;
    this.programs = {};
    this.texture = null;
    this.quadBuffer = null;
    this.isInitialized = false;
    this.lastFrameTime = 0;
    this._texW = 0;
    this._texH = 0;
    this._boxW = 0;
    this._boxH = 0;
  }

  updateBoxMetrics() {
    const parent = this.canvas?.parentElement;
    const w = (parent && parent.clientWidth) || this.canvas?.clientWidth || window.innerWidth || 0;
    const h = (parent && parent.clientHeight) || this.canvas?.clientHeight || window.innerHeight || 0;
    if (w > 0 && h > 0) {
      this._boxW = w;
      this._boxH = h;
    }
  }

  static getStorageKeyForGroup(group) {
    return group === 'anime' ? 'enigma_upscaler_mode_anime' : 'enigma_upscaler_mode_cinema';
  }

  static get MODES() {
    return [
      { id: 'off', label: 'OFF', fullLabel: 'Native (Bypass)', badge: 'OFF', meta: 'Hardware decode langsung (paling jernih & tajam untuk 1080p)' },
      { id: 'anime4k_fast', label: 'A4K Fast', fullLabel: 'Anime4K Fast (Smooth)', badge: 'A4K FAST', meta: 'Haluskan tepi & garis bersih (khusus anime modern)' },
      { id: 'anime4k_line', label: 'A4K Line', fullLabel: 'Anime4K Line Recovery', badge: 'A4K LINE', meta: 'Rekonstruksi garis tinta cel-animation (khusus anime)' },
      { id: 'anime4k_sharp', label: 'A4K Sharp', fullLabel: 'Anime4K Sharp HQ', badge: 'A4K SHARP', meta: 'Pemulihan detail tepi kontras tinggi tanpa artifact' },
      { id: 'cas_ultra', label: 'CAS Ultra', fullLabel: 'FidelityFX CAS (Film & Drama)', badge: 'CAS ULTRA', meta: 'AMD Contrast Adaptive Sharpening untuk film bioskop & K-Drama' }
    ];
  }

  initGL() {
    if (this.isInitialized) return true;
    try {
      if (this.canvas && !this._ctxEventsBound) {
        this._ctxEventsBound = true;
        this.canvas.addEventListener('webglcontextlost', (e) => {
          e.preventDefault();
          this.stop();
          this.isInitialized = false;
          this.programs = {};
          this._texW = 0;
          this._texH = 0;
          if (this.canvas) this.canvas.style.display = 'none';
          if (this.video) this.video.style.opacity = '1';
        });
        this.canvas.addEventListener('webglcontextrestored', () => {
          if (this.currentMode !== 'off') this.setMode(this.currentMode, false);
        });
        window.addEventListener('resize', () => this.updateBoxMetrics());
        document.addEventListener('fullscreenchange', () => this.updateBoxMetrics());
      }
      this._texW = 0;
      this._texH = 0;
      this.updateBoxMetrics();
      const ctxOpts = { preserveDrawingBuffer: false, alpha: false, antialias: false, depth: false, stencil: false, desynchronized: true, powerPreference: 'high-performance' };
      const gl = this.canvas.getContext('webgl2', ctxOpts)
        || this.canvas.getContext('webgl', ctxOpts);
      if (!gl) {
        console.warn('[Upscaler] WebGL not supported on this device');
        return false;
      }
      this.gl = gl;

      // Full-screen Quad Vertex Shader
      const vsSource = `
        attribute vec2 a_pos;
        varying vec2 v_texCoord;
        void main() {
          v_texCoord = vec2((a_pos.x + 1.0) * 0.5, (1.0 - a_pos.y) * 0.5);
          gl_Position = vec4(a_pos, 0.0, 1.0);
        }
      `;

      // 1. Anime4K Fast (De-ring + Adaptive Edge Refinement in full highp float32)
      const fsAnimeFast = `
        precision highp float;
        uniform sampler2D u_image;
        uniform vec2 u_resolution;
        varying vec2 v_texCoord;

        float getLuma(vec3 c) {
          return dot(c, vec3(0.299, 0.587, 0.114));
        }

        void main() {
          vec2 dx = vec2(1.0 / u_resolution.x, 0.0);
          vec2 dy = vec2(0.0, 1.0 / u_resolution.y);

          vec3 c = texture2D(u_image, v_texCoord).rgb;
          vec3 t = texture2D(u_image, v_texCoord - dy).rgb;
          vec3 b = texture2D(u_image, v_texCoord + dy).rgb;
          vec3 l = texture2D(u_image, v_texCoord - dx).rgb;
          vec3 r = texture2D(u_image, v_texCoord + dx).rgb;

          float edgeX = getLuma(r) - getLuma(l);
          float edgeY = getLuma(b) - getLuma(t);
          float edgeMag = length(vec2(edgeX, edgeY));

          vec3 minColor = min(c, min(min(t, b), min(l, r)));
          vec3 maxColor = max(c, max(max(t, b), max(l, r)));

          vec3 smoothed = (t + b + l + r + c * 2.0) / 6.0;
          vec3 sharp = clamp(c + (c - smoothed) * 1.15, minColor, maxColor);

          vec3 result = mix(c, sharp, smoothstep(0.04, 0.22, edgeMag));
          gl_FragColor = vec4(clamp(result, 0.0, 1.0), 1.0);
        }
      `;

      // 2. Anime4K Line Recovery (Sobel Outline Reconstruction in full highp float32)
      const fsAnimeLine = `
        precision highp float;
        uniform sampler2D u_image;
        uniform vec2 u_resolution;
        varying vec2 v_texCoord;

        float getLuma(vec3 c) {
          return dot(c, vec3(0.299, 0.587, 0.114));
        }

        void main() {
          vec2 d = 1.0 / u_resolution;

          vec3 tl = texture2D(u_image, v_texCoord + vec2(-d.x, -d.y)).rgb;
          vec3 tc = texture2D(u_image, v_texCoord + vec2( 0.0, -d.y)).rgb;
          vec3 tr = texture2D(u_image, v_texCoord + vec2( d.x, -d.y)).rgb;
          vec3 ml = texture2D(u_image, v_texCoord + vec2(-d.x,  0.0)).rgb;
          vec3 mc = texture2D(u_image, v_texCoord).rgb;
          vec3 mr = texture2D(u_image, v_texCoord + vec2( d.x,  0.0)).rgb;
          vec3 bl = texture2D(u_image, v_texCoord + vec2(-d.x,  d.y)).rgb;
          vec3 bc = texture2D(u_image, v_texCoord + vec2( 0.0,  d.y)).rgb;
          vec3 br = texture2D(u_image, v_texCoord + vec2( d.x,  d.y)).rgb;

          float ltl = getLuma(tl); float ltc = getLuma(tc); float ltr = getLuma(tr);
          float lml = getLuma(ml); float lmr = getLuma(mr);
          float lbl = getLuma(bl); float lbc = getLuma(bc); float lbr = getLuma(br);

          float gx = (ltr + 2.0 * lmr + lbr) - (ltl + 2.0 * lml + lbl);
          float gy = (lbl + 2.0 * lbc + lbr) - (ltl + 2.0 * ltc + ltr);
          float grad = sqrt(gx * gx + gy * gy);

          vec2 dir = (grad > 0.002) ? normalize(vec2(gx, gy)) : vec2(0.0);
          vec3 pPos = texture2D(u_image, v_texCoord + dir * d * 0.75).rgb;
          vec3 pNeg = texture2D(u_image, v_texCoord - dir * d * 0.75).rgb;

          vec3 darkColor = (getLuma(pPos) < getLuma(pNeg)) ? pPos : pNeg;
          float lineMask = smoothstep(0.06, 0.32, grad);
          vec3 refinedLine = mix(mc, darkColor, 0.55 * lineMask);

          gl_FragColor = vec4(clamp(refinedLine, 0.0, 1.0), 1.0);
        }
      `;

      // 3. Anime4K Sharp HQ (Luma-preserving, noise-gated sharpening without DCT block amplification)
      const fsAnimeSharp = `
        precision highp float;
        uniform sampler2D u_image;
        uniform vec2 u_resolution;
        varying vec2 v_texCoord;

        float getLuma(vec3 c) {
          return dot(c, vec3(0.299, 0.587, 0.114));
        }

        void main() {
          vec2 d = 1.0 / u_resolution;
          vec3 c = texture2D(u_image, v_texCoord).rgb;
          vec3 t = texture2D(u_image, v_texCoord + vec2(0.0, -d.y)).rgb;
          vec3 b = texture2D(u_image, v_texCoord + vec2(0.0,  d.y)).rgb;
          vec3 l = texture2D(u_image, v_texCoord + vec2(-d.x, 0.0)).rgb;
          vec3 r = texture2D(u_image, v_texCoord + vec2( d.x, 0.0)).rgb;
          vec3 tl = texture2D(u_image, v_texCoord + vec2(-d.x, -d.y)).rgb;
          vec3 tr = texture2D(u_image, v_texCoord + vec2( d.x, -d.y)).rgb;
          vec3 bl = texture2D(u_image, v_texCoord + vec2(-d.x,  d.y)).rgb;
          vec3 br = texture2D(u_image, v_texCoord + vec2( d.x,  d.y)).rgb;

          float lc = getLuma(c);
          float lt = getLuma(t);
          float lb = getLuma(b);
          float ll = getLuma(l);
          float lr = getLuma(r);
          float lAvg = ((lt + lb + ll + lr) * 2.0 + getLuma(tl) + getLuma(tr) + getLuma(bl) + getLuma(br)) / 12.0;

          float minL = min(lc, min(min(lt, lb), min(ll, lr)));
          float maxL = max(lc, max(max(lt, lb), max(ll, lr)));
          float localContrast = maxL - minL;

          // Gate out flat low-contrast gradients to avoid magnifying H.264 macroblocks
          float detailGate = smoothstep(0.03, 0.14, localContrast);
          float sharpL = clamp(lc + (lc - lAvg) * 0.92 * detailGate, minL, maxL);
          vec3 outColor = c + vec3(sharpL - lc);

          gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
        }
      `;

      // 4. AMD FidelityFX CAS (Contrast Adaptive Sharpening in full highp float32 for Film & Drama)
      const fsCasUltra = `
        precision highp float;
        uniform sampler2D u_image;
        uniform vec2 u_resolution;
        varying vec2 v_texCoord;

        void main() {
          vec2 d = 1.0 / u_resolution;

          vec3 a = texture2D(u_image, v_texCoord + vec2( 0.0, -d.y)).rgb;
          vec3 b = texture2D(u_image, v_texCoord + vec2(-d.x,  0.0)).rgb;
          vec3 e = texture2D(u_image, v_texCoord).rgb;
          vec3 f = texture2D(u_image, v_texCoord + vec2( d.x,  0.0)).rgb;
          vec3 g = texture2D(u_image, v_texCoord + vec2( 0.0,  d.y)).rgb;

          vec3 minRgb = min(e, min(min(a, b), min(f, g)));
          vec3 maxRgb = max(e, max(max(a, b), max(f, g)));

          // Authentic AMD CAS Contrast Adaptive Lobe + compression noise safety
          vec3 ampRgb = clamp(min(minRgb, 2.0 - maxRgb) / max(maxRgb, 1e-4), 0.0, 1.0);
          vec3 rangeGate = smoothstep(vec3(0.02), vec3(0.10), maxRgb - minRgb);
          vec3 wRgb = -sqrt(ampRgb) * 0.165 * rangeGate;

          vec3 result = (a * wRgb + b * wRgb + f * wRgb + g * wRgb + e) / (1.0 + 4.0 * wRgb);
          gl_FragColor = vec4(clamp(result, 0.0, 1.0), 1.0);
        }
      `;

      // Compile programs
      this.programs.anime4k_fast = this.createProgram(gl, vsSource, fsAnimeFast);
      this.programs.anime4k_line = this.createProgram(gl, vsSource, fsAnimeLine);
      this.programs.anime4k_sharp = this.createProgram(gl, vsSource, fsAnimeSharp);
      this.programs.cas_ultra = this.createProgram(gl, vsSource, fsCasUltra);
      if (!Object.values(this.programs).some(Boolean)) return false;

      // Geometry buffer (full screen quad)
      const quad = new Float32Array([
        -1.0, -1.0,
         1.0, -1.0,
        -1.0,  1.0,
        -1.0,  1.0,
         1.0, -1.0,
         1.0,  1.0
      ]);
      this.quadBuffer = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, this.quadBuffer);
      gl.bufferData(gl.ARRAY_BUFFER, quad, gl.STATIC_DRAW);

      // Texture setup
      this.texture = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, this.texture);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

      this.isInitialized = true;
      return true;
    } catch (err) {
      console.error('[Upscaler] Failed to initialize WebGL shaders:', err);
      return false;
    }
  }

  createProgram(gl, vs, fs) {
    const vShader = gl.createShader(gl.VERTEX_SHADER);
    gl.shaderSource(vShader, vs);
    gl.compileShader(vShader);
    if (!gl.getShaderParameter(vShader, gl.COMPILE_STATUS)) {
      console.error('[Upscaler] VS Error:', gl.getShaderInfoLog(vShader));
      gl.deleteShader(vShader);
      return null;
    }

    const fShader = gl.createShader(gl.FRAGMENT_SHADER);
    gl.shaderSource(fShader, fs);
    gl.compileShader(fShader);
    if (!gl.getShaderParameter(fShader, gl.COMPILE_STATUS)) {
      console.error('[Upscaler] FS Error:', gl.getShaderInfoLog(fShader));
      gl.deleteShader(vShader);
      gl.deleteShader(fShader);
      return null;
    }

    const prog = gl.createProgram();
    gl.attachShader(prog, vShader);
    gl.attachShader(prog, fShader);
    gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      console.error('[Upscaler] Program Link Error:', gl.getProgramInfoLog(prog));
      gl.deleteProgram(prog);
      gl.deleteShader(vShader);
      gl.deleteShader(fShader);
      return null;
    }
    gl.deleteShader(vShader);
    gl.deleteShader(fShader);

    prog.uResolution = gl.getUniformLocation(prog, 'u_resolution');
    prog.uImage = gl.getUniformLocation(prog, 'u_image');
    prog.aPos = gl.getAttribLocation(prog, 'a_pos');
    return prog;
  }

  setMode(modeId, persist = true) {
    const valid = EnigmaGpuUpscaler.MODES.some(m => m.id === modeId);
    if (!valid) modeId = 'off';
    this.currentMode = modeId;

    if (persist) {
      try {
        localStorage.setItem(EnigmaGpuUpscaler.getStorageKeyForGroup(this.contentGroup), modeId);
      } catch {}
    }

    if (modeId === 'off') {
      this.stop();
      this.canvas.style.display = 'none';
      this.video.style.opacity = '1';
      if (typeof applyDesktopVideoAspectLayout === 'function') {
        applyDesktopVideoAspectLayout();
      }
    } else {
      const ok = this.initGL();
      if (!ok || !this.programs[modeId]) {
        this.currentMode = 'off';
        this.canvas.style.display = 'none';
        this.video.style.opacity = '1';
        if (typeof applyDesktopVideoAspectLayout === 'function') {
          applyDesktopVideoAspectLayout();
        }
        this.updateUiBadge();
        return;
      }
      this.canvas.style.display = 'block';
      this.video.style.opacity = '0.001'; // Keep playing in DOM for audio & HW video decode
      this.updateBoxMetrics();
      if (typeof applyDesktopVideoAspectLayout === 'function') {
        applyDesktopVideoAspectLayout();
      }

      // If playing, start continuous loop; if paused, immediately render current frozen frame
      if (this.video && !this.video.paused && !this.video.ended) {
        this.start();
      } else {
        this.renderFrame();
      }
    }
    this.updateUiBadge();
    if (typeof renderUpscaleMenuItems === 'function') {
      renderUpscaleMenuItems();
    }
  }

  cycleMode() {
    const modes = EnigmaGpuUpscaler.MODES;
    const curIdx = modes.findIndex(m => m.id === this.currentMode);
    const nextIdx = (curIdx + 1) % modes.length;
    const nextMode = modes[nextIdx];
    this.setMode(nextMode.id);
    return nextMode;
  }

  updateUiBadge() {
    const modes = EnigmaGpuUpscaler.MODES;
    const m = modes.find(x => x.id === this.currentMode) || modes[0];
    const lbl = document.getElementById('labelPlayerUpscale');
    const btn = document.getElementById('btnPlayerUpscale');
    const topName = document.getElementById('playerActiveUpscaleName');
    const topBtn = document.getElementById('playerUpscaleBtn');

    if (lbl) {
      lbl.textContent = `Upscale: ${m.badge}`;
    }
    if (topName) {
      topName.textContent = `Upscale: ${m.badge}`;
    }

    [btn, topBtn].forEach(b => {
      if (!b) return;
      if (this.currentMode === 'off') {
        b.classList.remove('active-upscaler');
        b.style.color = '';
        b.style.borderColor = '';
      } else {
        b.classList.add('active-upscaler');
        b.style.color = '#38bdf8';
        b.style.borderColor = 'rgba(56, 189, 248, 0.45)';
      }
    });
  }

  start() {
    this.stop();
    const renderLoop = (now, metadata) => {
      if (this.currentMode === 'off' || !this.video || this.video.paused || this.video.ended) {
        return;
      }
      this.renderFrame();
      if ('requestVideoFrameCallback' in this.video) {
        this.vfcId = this.video.requestVideoFrameCallback(renderLoop);
      } else {
        this.animId = requestAnimationFrame(renderLoop);
      }
    };

    if ('requestVideoFrameCallback' in this.video) {
      this.vfcId = this.video.requestVideoFrameCallback(renderLoop);
    } else {
      this.animId = requestAnimationFrame(renderLoop);
    }
  }

  stop() {
    if (this.vfcId && 'cancelVideoFrameCallback' in this.video) {
      this.video.cancelVideoFrameCallback(this.vfcId);
      this.vfcId = null;
    }
    if (this.animId) {
      cancelAnimationFrame(this.animId);
      this.animId = null;
    }
    this._texW = 0;
    this._texH = 0;
  }

  renderFrame() {
    if (!this.gl || this.currentMode === 'off') return;
    const v = this.video;
    if (!v.videoWidth || !v.videoHeight) return;
    if (v.readyState < 2) return;

    const gl = this.gl;
    const prog = this.programs[this.currentMode];
    if (!prog) {
      this.canvas.style.display = 'none';
      this.video.style.opacity = '1';
      return;
    }

    // Calculate EXACT aspect ratio of the decoded video stream (e.g. 4:3, 16:9, 21:9)
    const videoAspect = v.videoWidth / v.videoHeight;
    if (this._boxW <= 0 || this._boxH <= 0) this.updateBoxMetrics();
    const clientW = this._boxW || window.innerWidth;
    const clientH = this._boxH || window.innerHeight;
    const dpr = Math.min(window.devicePixelRatio || 1, 1.5);

    // Compute display size preserving EXACT aspect ratio (Fit uses contain math, Zoom uses cover math)
    const containerAspect = clientW / clientH;
    const isZoomMode = typeof playerAspectMode !== 'undefined' && playerAspectMode === 'zoom';
    let renderW, renderH;
    if (isZoomMode ? (containerAspect < videoAspect) : (containerAspect > videoAspect)) {
      renderH = Math.round(clientH * dpr);
      renderW = Math.round(renderH * videoAspect);
    } else {
      renderW = Math.round(clientW * dpr);
      renderH = Math.round(renderW / videoAspect);
    }

    // Cap internal pixel buffer to physical screen width to avoid wasted >monitor shader passes
    const screenPhysW = Math.max(1920, Math.min(3840, Math.round((window.screen?.width || 1920) * (window.devicePixelRatio || 1))));
    const targetW = Math.min(screenPhysW, Math.max(v.videoWidth, renderW));
    const targetH = Math.max(1, Math.round(targetW / videoAspect));

    if (this.canvas.width !== targetW || this.canvas.height !== targetH) {
      this.canvas.width = targetW;
      this.canvas.height = targetH;
      gl.viewport(0, 0, targetW, targetH);
      if (typeof applyDesktopVideoAspectLayout === 'function') {
        applyDesktopVideoAspectLayout();
      }
    }

    try {
      // Upload video frame to texture (reuse texture storage when dimensions match)
      gl.bindTexture(gl.TEXTURE_2D, this.texture);
      if (this._texW === v.videoWidth && this._texH === v.videoHeight) {
        gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, gl.RGBA, gl.UNSIGNED_BYTE, v);
      } else {
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, v);
        this._texW = v.videoWidth;
        this._texH = v.videoHeight;
      }

      // Render with active shader
      gl.useProgram(prog);
      gl.uniform2f(prog.uResolution, v.videoWidth, v.videoHeight);

      gl.bindBuffer(gl.ARRAY_BUFFER, this.quadBuffer);
      gl.enableVertexAttribArray(prog.aPos);
      gl.vertexAttribPointer(prog.aPos, 2, gl.FLOAT, false, 0, 0);

      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, this.texture);
      gl.uniform1i(prog.uImage, 0);

      gl.drawArrays(gl.TRIANGLES, 0, 6);
    } catch (err) {
      // Silently ignore transient frame decode frames
    }
  }
}

// Global instance handle
window.enigmaUpscaler = null;

function initPlayerUpscaler(mediaItem = null) {
  const v = document.getElementById('enigmaVideo');
  const c = document.getElementById('enigmaUpscaleCanvas');
  if (!v || !c) return;

  const isAnime = Boolean(
    mediaItem
      ? mediaItem.type === 'anime'
      : (typeof activeMedia !== 'undefined' && activeMedia?.type === 'anime')
  );
  const contentGroup = isAnime ? 'anime' : 'cinema';

  if (!window.enigmaUpscaler) {
    window.enigmaUpscaler = new EnigmaGpuUpscaler(v, c);

    v.addEventListener('play', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.start();
      }
    });

    v.addEventListener('pause', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.stop();
        window.enigmaUpscaler.renderFrame();
      }
    });

    v.addEventListener('loadedmetadata', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.renderFrame();
      }
    });

    v.addEventListener('loadeddata', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.renderFrame();
      }
    });

    v.addEventListener('seeked', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.renderFrame();
      }
    });

    v.addEventListener('resize', () => {
      if (window.enigmaUpscaler.currentMode !== 'off') {
        window.enigmaUpscaler.renderFrame();
      }
    });
  }

  window.enigmaUpscaler.contentGroup = contentGroup;
  let saved = 'off';
  try {
    const groupVal = localStorage.getItem(EnigmaGpuUpscaler.getStorageKeyForGroup(contentGroup));
    if (groupVal !== null) {
      saved = groupVal;
    } else if (contentGroup === 'anime') {
      saved = localStorage.getItem('enigma_upscaler_mode') || 'off';
    } else {
      // Live-action movies/series should never auto-inherit cel-shaded Anime4K filters
      const legacy = localStorage.getItem('enigma_upscaler_mode') || 'off';
      saved = legacy === 'cas_ultra' ? 'cas_ultra' : 'off';
    }
  } catch {}
  window.enigmaUpscaler.setMode(saved, false);
}

function renderUpscaleMenuItems() {
  const container = document.getElementById('playerUpscaleListContainer');
  if (!container || !window.enigmaUpscaler) return;

  const current = window.enigmaUpscaler.currentMode;
  const modes = EnigmaGpuUpscaler.MODES;

  let html = '';
  modes.forEach(m => {
    const active = m.id === current;
    html += `
      <button type="button" class="menu-dropdown-item ${active ? 'active' : ''}" onclick="selectUpscaleMode('${m.id}')">
        <div class="srv-item-info">
          <div class="srv-item-title">${m.fullLabel}</div>
          <div class="srv-item-meta">
            <span class="srv-quality-tag" style="${active ? 'border-color: #38bdf8; color: #38bdf8;' : ''}">${m.badge}</span>
            <span>${m.meta}</span>
          </div>
        </div>
        <span class="sub-check-indicator ${active ? 'active' : ''}">${active ? '✓' : ''}</span>
      </button>
    `;
  });

  container.innerHTML = html;
}

function selectUpscaleMode(modeId) {
  if (!window.enigmaUpscaler) initPlayerUpscaler();
  if (!window.enigmaUpscaler) return;

  window.enigmaUpscaler.setMode(modeId);
  renderUpscaleMenuItems();

  const modes = EnigmaGpuUpscaler.MODES;
  const m = modes.find(x => x.id === modeId) || modes[0];
  const toastMsg = modeId === 'off' 
    ? 'Upscaler GPU: Dinonaktifkan (Native)' 
    : `Upscaler Aktif: ${m.fullLabel} (GPU 60fps)`;
  
  if (typeof showToast === 'function') {
    showToast(toastMsg);
  }

  // Flash center ripple
  const flash = document.getElementById('playerCenterFlash');
  if (flash) {
    flash.textContent = modeId === 'off' ? 'UPSCALER OFF' : `UPSCALER: ${m.badge}`;
    flash.classList.add('show');
    setTimeout(() => flash.classList.remove('show'), 900);
  }

  // Close menu after selection
  setTimeout(() => {
    if (typeof closeAllPlayerMenus === 'function') closeAllPlayerMenus();
  }, 120);
}

function cyclePlayerUpscaler() {
  if (!window.enigmaUpscaler) initPlayerUpscaler();
  if (!window.enigmaUpscaler) return;

  const mode = window.enigmaUpscaler.cycleMode();
  renderUpscaleMenuItems();
  const toastMsg = mode.id === 'off' 
    ? 'Upscaler GPU: Dinonaktifkan (Native)' 
    : `Upscaler Aktif: ${mode.fullLabel} (GPU 60fps)`;
  
  if (typeof showToast === 'function') {
    showToast(toastMsg);
  }

  // Flash center ripple
  const flash = document.getElementById('playerCenterFlash');
  if (flash) {
    flash.textContent = mode.id === 'off' ? 'UPSCALER OFF' : `UPSCALER: ${mode.badge}`;
    flash.classList.add('show');
    setTimeout(() => flash.classList.remove('show'), 900);
  }
}
