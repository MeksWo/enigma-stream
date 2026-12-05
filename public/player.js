// ============================================================================
// ENIGMA NATIVE CINEMA PLAYER ENGINE (HTML5 Video + HLS.js + Netflix OSD)
// ============================================================================

let hlsInstance = null;
let providerSubtitles = [];
let currentSubtitleSource = 'off';
let activeMediaOrigLang = 'en';
let activeSkipIntro = null;
let activeSkipOutro = null;
let streamWatchdogTimer = null;
let playerIdleTimer = null;
let resumeSaveTimer = null;
let subtitleRafId = null;
let nextUpInterval = null;
let nextUpDismissed = false;
let failedServerIndices = new Set();
let playbackSpeeds = [1, 1.25, 1.5, 2, 0.5, 0.75];
let speedIdx = 0;
let lastPlayerMediaSig = '';
let isScrubbing = false;
let videoEventsBound = false;
let isTearingDown = false;
let hlsQualityAutoPicked = false;
let hlsAudioAutoPicked = false;
let hlsAudioManualPick = false;
let activeServerFetchCtrl = null;
let hlsRecoveryAttempts = { net: 0, media: 0 };
let centerFlashTimer = null;
let subtitleReqSeq = 0;
let currentSubIsManual = false;
let autoSubCandidates = [];
let autoSubCandidateIdx = 0;
let playbackMonitorTimer = null;
let lastPlayCheckTime = -1;
let stallSeconds = 0;
let lastRecoveryAt = 0;
let lastAutoSkippedIntroEp = '';
let pendingManualQualityLabel = '';
let lastVerifiedPixelKey = '';
let manualHlsLevelIdx = null; // null = unset, -1 = manual Auto, >= 0 = locked level index
let pendingSourceSwitchResumeSec = 0;
let playerAspectMode = 'fit'; // 'fit' (Asli) | 'zoom' (Crop) | 'fill' (Stretch)
const PLAYER_ASPECT_MODES = [
  { key: 'fit',  label: 'Asli', title: 'Rasio Asli (Letterbox)' },
  { key: 'zoom', label: 'Zoom', title: 'Zoom Penuh (Crop Tepi, Anti Gepeng)' },
  { key: 'fill', label: 'Isi',  title: 'Isi Layar Penuh (Stretch)' }
];
let globalAspectEventsBound = false;
let globalHudEventsBound = false;
let lastHudMouseX = -1;
let lastHudMouseY = -1;
let lastHudHideAt = 0;
let lastHudWakeAt = 0;
let cachedAutoHidePref = null;
let acousticDeferTimer = null;
let acousticTier1Failed = false;
let lastAspectLayoutSig = '';
let lastRenderedTimeText = '';
let lastRenderedProgressPct = '';
let lastRenderedBufferPct = '';
let movieCompletedRemoved = false;
let autoSubInFlightSeq = 0;
let autoSubRetryCount = 0;
let autoSubWatchdogTimer = null;
let currentSubtitleIsSameProvider = false;
function resetPlayerPlaybackSessionFlags() {
  movieCompletedRemoved = false;
  autoSubInFlightSeq = 0;
  autoSubRetryCount = 0;
  currentSubtitleIsSameProvider = false;
  lastRenderedProgressPct = '';
  lastRenderedBufferPct = '';
  lastRenderedTimeText = '';
  clearTimeout(autoSubWatchdogTimer);
  autoSubWatchdogTimer = null;
}
function checkAndHandleMovieCompletion(curSec, durSec, forceEnded = false) {
  if (!activeMedia) return false;
  const isSeries = activeMedia.type === 'tv' || activeMedia.type === 'anime' || activeMedia.type === 'drakor' || activeMedia.type === 'series';
  const isMovie = activeMedia.type === 'movie' || !isSeries;
  if (!isMovie) return false;

  const validDur = Number.isFinite(durSec) && durSec > 60;
  const validCur = Number.isFinite(curSec) && curSec >= 0;
  const reached99 = validDur && validCur && (curSec / durSec) >= 0.99;
  const endedCleanly = Boolean(forceEnded && validDur && validCur && curSec > 25);

  if (reached99 || endedCleanly) {
    movieCompletedRemoved = true;
    try {
      const key = getResumeKey();
      if (key) localStorage.removeItem(key);
    } catch {}
    if (typeof removeFromHistory === 'function') removeFromHistory(activeMedia);
    return true;
  }
  if (movieCompletedRemoved && validDur && validCur && (curSec / durSec) < 0.95) {
    movieCompletedRemoved = false;
  }
  return movieCompletedRemoved;
}
const subRenderCache = {
  ref: null,
  enabled: null,
  rate: 1,
  offset: 0,
  checkT: -1,
  validUntil: -1,
  overlayDisp: '',
  boxDisp: '',
  boxText: ''
};
function resetSubtitleRenderCache() {
  subRenderCache.ref = null;
  subRenderCache.enabled = null;
  subRenderCache.checkT = -1;
  subRenderCache.validUntil = -1;
  subRenderCache.overlayDisp = '';
  subRenderCache.boxDisp = '';
  subRenderCache.boxText = '';
}

let currentSubtitleMaxEnds = [];
let acousticAnalyser = null;
let acousticAnalyserBins = null;
let acousticLiveRing = [];
let acousticLiveTimer = null;
let acousticLastLiveSolveAt = 0;
let acousticFetchCtrl = null;
let acousticWindowCache = { url: '', audioUrl: '', mediaPl: null, wins: null, totalDur: 0 };
let acousticLockedStreamSig = '';
let acousticLockedSubKey = '';
let acousticSyncSeq = 0;
let acousticSeekTimer = null;
let acousticLastSeekCheckT = -999;
let acousticLocalAutoApplied = 0;
let acousticSyncState = { status: 'idle', text: 'Belum dianalisis', r: 0, margin: 0, offset: 0, scale: 1 };

let enigmaAudioCtx = null;
let enigmaAudioNodes = null;

const AUDIO_DSP_PRESETS = {
  cinema: { label: 'Cinema DSP',  desc: 'Dialog jernih + Bass seimbang', low: 1.8,  mud: -1.5, presence: 2.2, air: 1.6, gain: 1.12 },
  vocal:  { label: 'Vocal DSP',   desc: 'Fokus frekuensi vokal & dialog', low: -1.5, mud: -2.8, presence: 4.5, air: 1.8, gain: 1.12 },
  bass:   { label: 'Bass DSP',    desc: 'Sub-bass & efek aksi lebih kuat', low: 4.2,  mud: -1.5, presence: 2.0, air: 1.8, gain: 1.06 },
  night:  { label: 'Malam DSP',   desc: 'Kompresi rata agar tidak berisik', low: -2.0, mud: -1.5, presence: 3.2, air: 1.0, gain: 1.08 },
  flat:   { label: 'Original',    desc: 'Tanpa efek ekualiser tambahan', low: 0.0,  mud: 0.0,  presence: 0.0, air: 0.0, gain: 1.00 }
};

function getPref(key) {
  if (typeof getEnigmaPref === 'function') return getEnigmaPref(key);
  const fallbacks = {
    qualityPref: '1080p', bufferMode: 'stable', pictureMode: 'cinema', statsHud: '0',
    audioProfile: 'cinema', audioNorm: '1', audioBoost: '1.0', subPriority: 'smart',
    subSize: 'md', subStyle: 'box', subPosition: 'low', autoHideDuration: '3500',
    autoSkipIntro: '0', autoNextEp: '1', autoResume: '1', shortcuts: '1'
  };
  return fallbacks[key] || '';
}

function setPref(key, val) {
  const map = (typeof ENIGMA_PREF_DEFS !== 'undefined' && ENIGMA_PREF_DEFS[key]) ? ENIGMA_PREF_DEFS[key].storageKey : null;
  if (map) {
    try { localStorage.setItem(map, String(val)); } catch {}
  }
}

function initEnigmaAudioEngine() {
  const v = getVideoEl();
  if (!v) return null;
  const Ctx = window.AudioContext || window.webkitAudioContext;
  if (!Ctx) return null;

  try {
    if (!enigmaAudioCtx) {
      try {
        enigmaAudioCtx = new Ctx({ latencyHint: 'playback' });
      } catch {
        enigmaAudioCtx = new Ctx();
      }
    }
    if (!enigmaAudioNodes && !v._enigmaMediaSource) {
      const source = enigmaAudioCtx.createMediaElementSource(v);
      const hp = enigmaAudioCtx.createBiquadFilter();
      hp.type = 'highpass';
      hp.frequency.value = 32;

      const lowShelf = enigmaAudioCtx.createBiquadFilter();
      lowShelf.type = 'lowshelf';
      lowShelf.frequency.value = 95;

      const lowMid = enigmaAudioCtx.createBiquadFilter();
      lowMid.type = 'peaking';
      lowMid.frequency.value = 310;
      lowMid.Q.value = 1.1;

      const presence = enigmaAudioCtx.createBiquadFilter();
      presence.type = 'peaking';
      presence.frequency.value = 3100;
      presence.Q.value = 1.0;

      const air = enigmaAudioCtx.createBiquadFilter();
      air.type = 'highshelf';
      air.frequency.value = 10500;

      const comp = enigmaAudioCtx.createDynamicsCompressor();
      const analyser = enigmaAudioCtx.createAnalyser();
      analyser.fftSize = 2048;
      analyser.smoothingTimeConstant = 0.0;
      acousticAnalyser = analyser;
      acousticAnalyserBins = new Float32Array(analyser.frequencyBinCount);

      const masterGain = enigmaAudioCtx.createGain();
      // Brickwall output limiter prevents digital clipping when EQ boost + master gain stack
      const limiter = enigmaAudioCtx.createDynamicsCompressor();
      limiter.threshold.value = -0.8;
      limiter.knee.value = 2.0;
      limiter.ratio.value = 20.0;
      limiter.attack.value = 0.001;
      limiter.release.value = 0.06;

      source.connect(hp);
      hp.connect(lowShelf);
      lowShelf.connect(lowMid);
      lowMid.connect(presence);
      presence.connect(air);
      air.connect(comp);
      comp.connect(analyser);
      analyser.connect(masterGain);
      masterGain.connect(limiter);
      limiter.connect(enigmaAudioCtx.destination);

      v._enigmaMediaSource = source;
      enigmaAudioNodes = { source, hp, lowShelf, lowMid, presence, air, comp, analyser, masterGain, limiter };
    }
    if (enigmaAudioCtx.state === 'suspended') {
      enigmaAudioCtx.resume().catch(() => {});
    }
    if (typeof startLiveAcousticSampler === 'function') startLiveAcousticSampler();
    return enigmaAudioNodes;
  } catch {
    return null;
  }
}

function applyAudioSettings() {
  const profile = getPref('audioProfile') || 'cinema';
  const normOn = getPref('audioNorm') !== '0';
  const boost = Math.min(1.5, Math.max(0.8, parseFloat(getPref('audioBoost') || '1.0') || 1.0));
  const preset = AUDIO_DSP_PRESETS[profile] || AUDIO_DSP_PRESETS.cinema;

  const nodes = initEnigmaAudioEngine();
  if (nodes && enigmaAudioCtx) {
    const now = enigmaAudioCtx.currentTime;
    nodes.lowShelf.gain.setTargetAtTime(preset.low, now, 0.04);
    nodes.lowMid.gain.setTargetAtTime(preset.mud, now, 0.04);
    nodes.presence.gain.setTargetAtTime(preset.presence, now, 0.04);
    nodes.air.gain.setTargetAtTime(preset.air, now, 0.04);

    if (normOn) {
      nodes.comp.threshold.setTargetAtTime(profile === 'night' ? -26 : -19, now, 0.05);
      nodes.comp.knee.setTargetAtTime(20, now, 0.05);
      nodes.comp.ratio.setTargetAtTime(profile === 'night' ? 5.5 : 2.6, now, 0.05);
      nodes.comp.attack.setTargetAtTime(0.006, now, 0.02);
      nodes.comp.release.setTargetAtTime(0.24, now, 0.05);
    } else {
      nodes.comp.threshold.setTargetAtTime(0, now, 0.05);
      nodes.comp.ratio.setTargetAtTime(1, now, 0.05);
    }

    const gainMul = !normOn
      ? (profile === 'flat' ? boost : Math.min(1.35, preset.gain * boost * 0.96))
      : (preset.gain * boost);
    nodes.masterGain.gain.setTargetAtTime(Math.min(1.6, gainMul), now, 0.04);
  }

  const activeEl = document.getElementById('playerActiveAudioName');
  if (activeEl) {
    const curTrk = (hlsInstance?.audioTracks?.length > 1) ? hlsInstance.audioTracks[hlsInstance.audioTrack] : null;
    const curSrv = streamServers[currentServerIndex];
    const trkTag = curTrk
      ? (curTrk.name || curTrk.lang || '').slice(0, 12)
      : (curSrv?.isOriginalAudio ? `Orig (${String(curSrv.audioLang || activeMediaOrigLang || 'OR').toUpperCase()})` : '');
    activeEl.textContent = trkTag ? `${trkTag} · ${preset.label}` : preset.label;
  }
}

function renderAudioDspMenu() {
  const dspBox = document.getElementById('playerAudioDspContainer');
  if (!dspBox) return;
  dspBox.innerHTML = '';

  const curProfile = getPref('audioProfile') || 'cinema';
  const normOn = getPref('audioNorm') !== '0';

  Object.entries(AUDIO_DSP_PRESETS).forEach(([key, preset]) => {
    const isAct = curProfile === key;
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `menu-dropdown-item ${isAct ? 'active' : ''}`;
    btn.innerHTML = `
      <div class="srv-item-info">
        <div class="srv-item-title">${preset.label}</div>
        <div class="srv-item-meta"><span class="srv-quality-tag">${preset.desc}</span></div>
      </div>
      <span class="sub-check-indicator">${isAct ? '&#10003;' : ''}</span>
    `;
    btn.onclick = (e) => {
      if (e) { e.preventDefault(); e.stopPropagation(); }
      switchAudioDspProfile(key);
    };
    dspBox.appendChild(btn);
  });

  const normBtn = document.createElement('button');
  normBtn.type = 'button';
  normBtn.className = `menu-dropdown-item ${normOn ? 'active' : ''}`;
  normBtn.innerHTML = `
    <div class="srv-item-info">
      <div class="srv-item-title">Normalisasi Volume</div>
      <div class="srv-item-meta"><span class="srv-quality-tag">${normOn ? 'Aktif (Seimbang)' : 'Nonaktif'}</span></div>
    </div>
    <span class="sub-check-indicator">${normOn ? '&#10003;' : ''}</span>
  `;
  normBtn.onclick = (e) => {
    if (e) { e.preventDefault(); e.stopPropagation(); }
    const next = normOn ? '0' : '1';
    setPref('audioNorm', next);
    applyAudioSettings();
    renderAudioDspMenu();
    updatePlayerStatsHud();
    if (typeof updateSettingsPageUI === 'function') updateSettingsPageUI();
    showToast(`Normalisasi volume ${next === '1' ? 'diaktifkan' : 'dimatikan'}`);
  };
  dspBox.appendChild(normBtn);
}

function switchAudioDspProfile(profile) {
  if (!AUDIO_DSP_PRESETS[profile]) return;
  setPref('audioProfile', profile);
  applyAudioSettings();
  renderAudioDspMenu();
  updatePlayerStatsHud();
  if (typeof updateSettingsPageUI === 'function') updateSettingsPageUI();
  showToast(`Profil Audio: ${AUDIO_DSP_PRESETS[profile].label}`);
}

function applyVideoPictureSettings() {
  const v = getVideoEl();
  const c = document.getElementById('enigmaUpscaleCanvas');
  if (!v && !c) return;
  const mode = getPref('pictureMode') || 'cinema';
  const filters = {
    cinema: 'none',
    vivid:  'contrast(1.08) saturate(1.14) brightness(1.03)',
    bright: 'brightness(1.18) contrast(1.06)',
    night:  'sepia(0.14) brightness(0.92) contrast(1.03)'
  };
  const cssFilter = filters[mode] || 'none';
  if (v) v.style.filter = cssFilter;
  if (c) c.style.filter = cssFilter;
}

function applySubtitleAppearance() {
  const overlay = document.getElementById('playerSubtitleOverlay');
  const box = document.getElementById('subtitleTextBox');
  const styleMode = getPref('subStyle') || 'box';
  const posMode = getPref('subPosition') || 'low';
  if (box) {
    box.classList.remove('sub-style-shadow', 'sub-style-solid', 'sub-style-box');
    box.classList.add(`sub-style-${styleMode}`);
  }
  if (overlay) {
    overlay.classList.remove('sub-pos-low', 'sub-pos-mid', 'sub-pos-high');
    overlay.classList.add(`sub-pos-${posMode}`);
  }
}

function updatePlayerStatsHud() {
  const hud = document.getElementById('playerStatsHud');
  const txt = document.getElementById('playerStatsHudText');
  if (!hud || !txt) return;
  if (!isPlayerOpen || getPref('statsHud') !== '1') {
    hud.style.display = 'none';
    return;
  }
  const v = getVideoEl();
  const w = v?.videoWidth || 0;
  const h = v?.videoHeight || 0;
  const resPart = (w > 0 && h > 0) ? `${w}×${h}` : 'Menunggu frame';
  let bufAhead = 0;
  if (v && v.buffered && v.buffered.length > 0) {
    try {
      for (let i = 0; i < v.buffered.length; i++) {
        if (v.buffered.start(i) <= v.currentTime + 0.5 && v.buffered.end(i) >= v.currentTime) {
          bufAhead = Math.max(0, v.buffered.end(i) - v.currentTime);
          break;
        }
      }
    } catch {}
  }
  const dspLabel = (AUDIO_DSP_PRESETS[getPref('audioProfile') || 'cinema'] || AUDIO_DSP_PRESETS.cinema).label;
  txt.textContent = `${resPart} · ${dspLabel} · Buf ${Math.round(bufAhead)}s`;
  hud.style.display = 'inline-flex';
}

function classifyVideoTier(w, h) {
  const width = Number(w) || 0;
  const height = Number(h) || 0;
  if (width <= 0 && height <= 0) return 0;
  const pixels = width * height;
  if (width >= 3800 || height >= 2000 || pixels >= 5800000) return 2160;
  if (width >= 2480 || height >= 1380 || pixels >= 2900000) return 1440;
  if ((width >= 1880 && height >= 760) || height >= 1000 || pixels >= 1420000) return 1080;
  if ((width >= 1240 && height >= 520) || height >= 680 || pixels >= 680000) return 720;
  if ((width >= 940 && height >= 390) || height >= 520 || pixels >= 460000) return 540;
  if ((width >= 800 && height >= 340) || height >= 440 || pixels >= 280000) return 480;
  if (height > 0 && height <= 390) return 360;
  return height || 480;
}

function syncPlayerAspectButton() {
  const btn = document.getElementById('btnPlayerAspect');
  if (!btn) return;
  const meta = PLAYER_ASPECT_MODES.find(m => m.key === playerAspectMode) || PLAYER_ASPECT_MODES[0];
  btn.textContent = meta.label;
  btn.title = `${meta.title} - Shortcut: A`;
  btn.classList.toggle('active', playerAspectMode !== 'fit');
}

function resetPlayerAspectMode() {
  playerAspectMode = 'fit';
  lastAspectLayoutSig = '';
  syncPlayerAspectButton();
  const v = getVideoEl();
  const canvas = document.getElementById('enigmaUpscaleCanvas');
  [v, canvas].forEach(el => {
    if (!el) return;
    el.style.position = '';
    el.style.left = '';
    el.style.top = '';
    el.style.width = '';
    el.style.height = '';
    el.style.objectFit = 'contain';
  });
}

function applyDesktopVideoAspectLayout() {
  if (!isPlayerOpen) return;
  const container = document.getElementById('playerScreenBox');
  const v = getVideoEl();
  const canvas = document.getElementById('enigmaUpscaleCanvas');
  if (!container || !v) return;

  const boxW = container.clientWidth || window.innerWidth || 0;
  const boxH = container.clientHeight || window.innerHeight || 0;
  if (boxW <= 0 || boxH <= 0) return;

  const vw = v.videoWidth || 0;
  const vh = v.videoHeight || 0;
  if (vw <= 0 || vh <= 0) {
    const emptySig = `empty|${playerAspectMode}`;
    if (lastAspectLayoutSig === emptySig) return;
    lastAspectLayoutSig = emptySig;
    [v, canvas].forEach(el => {
      if (!el) return;
      el.style.position = '';
      el.style.left = '';
      el.style.top = '';
      el.style.width = '100%';
      el.style.height = '100%';
      el.style.objectFit = playerAspectMode === 'fill' ? 'fill' : 'contain';
    });
    return;
  }

  const sig = `${boxW}x${boxH}|${vw}x${vh}|${playerAspectMode}`;
  if (lastAspectLayoutSig === sig) return;
  lastAspectLayoutSig = sig;

  const dar = vw / vh;
  const boxAspect = boxW / boxH;
  let targetW = boxW;
  let targetH = boxH;
  let objFit = 'contain';

  if (playerAspectMode === 'fill') {
    targetW = boxW;
    targetH = boxH;
    objFit = 'fill';
  } else if (playerAspectMode === 'zoom') {
    if (boxAspect > dar) {
      targetW = boxW;
      targetH = Math.max(1, Math.round(boxW / dar));
    } else {
      targetH = boxH;
      targetW = Math.max(1, Math.round(boxH * dar));
    }
    objFit = 'contain';
  } else {
    if (boxAspect > dar) {
      targetH = boxH;
      targetW = Math.max(1, Math.round(boxH * dar));
    } else {
      targetW = boxW;
      targetH = Math.max(1, Math.round(boxW / dar));
    }
    objFit = 'contain';
  }

  const leftPx = Math.round((boxW - targetW) / 2);
  const topPx = Math.round((boxH - targetH) / 2);
  [v, canvas].forEach(el => {
    if (!el) return;
    el.style.position = 'absolute';
    el.style.left = `${leftPx}px`;
    el.style.top = `${topPx}px`;
    el.style.width = `${targetW}px`;
    el.style.height = `${targetH}px`;
    el.style.objectFit = objFit;
  });
}

function cyclePlayerAspectMode() {
  const idx = PLAYER_ASPECT_MODES.findIndex(m => m.key === playerAspectMode);
  const next = PLAYER_ASPECT_MODES[(idx + 1) % PLAYER_ASPECT_MODES.length];
  playerAspectMode = next.key;
  syncPlayerAspectButton();
  applyDesktopVideoAspectLayout();
  if (typeof showToast === 'function') showToast(`Rasio Layar: ${next.title}`);
}

function pickPreferredHlsLevel(levels, prefQ, forAutoStart = false) {
  if (!Array.isArray(levels) || levels.length === 0) return -1;
  if (prefQ === 'auto' && !forAutoStart) return -1;
  const ranked = levels.map((l, idx) => {
    const w = l.width || 0;
    const h = l.height || 0;
    const effH = classifyVideoTier(w, h);
    return { idx, w, h, effH, b: l.bitrate || 0 };
  });
  ranked.sort((a, b) => (b.effH - a.effH) || (b.h - a.h) || (b.b - a.b));
  if (prefQ === 'max') return ranked[0].idx;
  if (prefQ === '720p') {
    const exact720 = ranked.find(r => r.effH >= 680 && r.effH <= 760);
    if (exact720) return exact720.idx;
    const under = ranked.find(r => r.effH <= 760);
    return under ? under.idx : ranked[ranked.length - 1].idx;
  }
  // Default '1080p' (and best starting level for 'auto'): prefer highest bitrate 1080p, else highest <= 1150p
  const exact1080 = ranked.find(r => r.effH >= 1000 && r.effH <= 1150);
  if (exact1080) return exact1080.idx;
  const underOrEq = ranked.find(r => r.effH > 0 && r.effH <= 1150);
  if (underOrEq) return underOrEq.idx;
  const known = ranked.find(r => r.effH > 0 || r.b > 0);
  return known ? known.idx : ranked[0].idx;
}

function getVideoEl() {
  return document.getElementById('enigmaVideo');
}

function formatDuration(sec) {
  if (!Number.isFinite(sec) || sec < 0) return '0:00';
  const total = Math.floor(sec);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  const pad = n => String(n).padStart(2, '0');
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${m}:${pad(s)}`;
}

function getResumeKey() {
  if (!activeMedia) return '';
  return `enigma_resume_${activeMedia.type}_${activeMedia.id}_s${currentSeason}_e${currentEpisode}`;
}

function loadResumeSeconds() {
  if (getPref('autoResume') === '0') return 0;
  try {
    const raw = localStorage.getItem(getResumeKey());
    if (!raw) return 0;
    const obj = JSON.parse(raw);
    if (obj && Number.isFinite(obj.time) && Number.isFinite(obj.duration) && obj.duration > 30 && obj.time > 10 && obj.time < obj.duration - 25) {
      return obj.time;
    }
  } catch {}
  return 0;
}

function saveResumeSeconds(clear = false) {
  const key = getResumeKey();
  const v = getVideoEl();
  if (!key) return;
  try {
    if (clear) {
      localStorage.removeItem(key);
      return;
    }
    if (!v || isTearingDown || !isPlayerOpen) return;
    if (checkAndHandleMovieCompletion(v.currentTime, v.duration)) return;
    if (Number.isFinite(v.currentTime) && Number.isFinite(v.duration) && v.duration > 30 && v.currentTime > 5 && v.currentTime < v.duration - 15) {
      localStorage.setItem(key, JSON.stringify({
        time: Math.floor(v.currentTime),
        duration: Math.floor(v.duration),
        ts: Date.now()
      }));
    } else if (Number.isFinite(v.duration) && v.duration > 30 && Number.isFinite(v.currentTime) && v.currentTime >= v.duration - 15) {
      localStorage.removeItem(key);
    }
  } catch {}
}

function showCenterFlash(htmlContent) {
  const el = document.getElementById('playerCenterFlash');
  if (!el) return;
  el.innerHTML = htmlContent;
  el.classList.add('show');
  clearTimeout(centerFlashTimer);
  centerFlashTimer = setTimeout(() => el.classList.remove('show'), 450);
}

function hasNextEpisode() {
  if (!activeMedia || activeMedia.type === 'movie') return false;
  const nextNum = currentEpisode + 1;
  const epObj = Array.isArray(currentEpisodesData) ? currentEpisodesData.find(e => e.episode_number === nextNum) : null;
  if (epObj && epObj.released === false) return false;
  return nextNum <= totalEpisodes;
}

function teardownVideoElement() {
  isTearingDown = true;
  clearTimeout(streamWatchdogTimer);
  clearInterval(resumeSaveTimer);
  clearInterval(nextUpInterval);
  nextUpInterval = null;
  clearInterval(playbackMonitorTimer);
  playbackMonitorTimer = null;
  clearInterval(acousticLiveTimer);
  acousticLiveTimer = null;
  clearTimeout(acousticSeekTimer);
  acousticSeekTimer = null;
  clearTimeout(acousticDeferTimer);
  acousticDeferTimer = null;
  acousticTier1Failed = false;
  acousticLiveRing = [];
  acousticLastLiveSolveAt = 0;
  acousticLastSeekCheckT = -999;
  acousticLocalAutoApplied = 0;
  acousticLockedStreamSig = '';
  acousticLockedSubKey = '';
  acousticSyncSeq++;
  if (acousticFetchCtrl) {
    try { acousticFetchCtrl.abort(); } catch {}
    acousticFetchCtrl = null;
  }
  stallSeconds = 0;
  lastPlayCheckTime = -1;
  isScrubbing = false;
  pendingManualQualityLabel = '';
  lastVerifiedPixelKey = '';
  manualHlsLevelIdx = null;
  lastAspectLayoutSig = '';
  lastRenderedTimeText = '';
  lastRenderedProgressPct = '';
  lastRenderedBufferPct = '';
  resetSubtitleRenderCache();
  clearInterval(subtitleRafId);
  subtitleRafId = null;
  if (enigmaAudioCtx && enigmaAudioCtx.state === 'running') {
    enigmaAudioCtx.suspend().catch(() => {});
  }

  if (hlsInstance) {
    try { hlsInstance.destroy(); } catch {}
    hlsInstance = null;
  }

  const v = getVideoEl();
  const canvas = document.getElementById('enigmaUpscaleCanvas');
  if (v) {
    v.onloadedmetadata = null;
    try { v.pause(); } catch {}
    v.removeAttribute('src');
    try { v.load(); } catch {}
  }
  [v, canvas].forEach(el => {
    if (!el) return;
    el.style.position = '';
    el.style.left = '';
    el.style.top = '';
    el.style.width = '';
    el.style.height = '';
    el.style.objectFit = 'contain';
  });

  const skipBtn = document.getElementById('btnSkipIntro');
  if (skipBtn) skipBtn.style.display = 'none';
  const nextCard = document.getElementById('playerNextUpCard');
  if (nextCard) nextCard.style.display = 'none';
  setTimeout(() => { isTearingDown = false; }, 50);
}

function showPlayerLoader(title, sub) {
  const loader = document.getElementById('playerLoader');
  if (!loader) return;
  loader.style.display = 'flex';
  loader.style.opacity = '1';
  loader.style.visibility = 'visible';
  const titleEl = document.getElementById('playerLoaderTitle');
  if (titleEl) titleEl.textContent = title || 'Memuat Tayangan...';
  const subEl = document.getElementById('playerLoaderSub');
  if (subEl) subEl.textContent = sub || 'Menyiapkan stream Full HD...';
}

function hidePlayerLoader() {
  const loader = document.getElementById('playerLoader');
  if (!loader) return;
  loader.style.opacity = '0';
  loader.style.visibility = 'hidden';
  setTimeout(() => {
    if (loader.style.opacity === '0') loader.style.display = 'none';
  }, 320);
}

function hidePlayerRecoveryCard() {
  const rec = document.getElementById('playerRecoveryCard');
  if (rec) rec.style.display = 'none';
}

function showPlayerRecoveryCard(customMsg) {
  hidePlayerLoader();
  const rec = document.getElementById('playerRecoveryCard');
  if (!rec) return;

  const desc = document.getElementById('recoveryDesc');
  const isAnime = activeMedia && (activeMedia.type === 'anime' || activeMedia.isAnime);
  if (desc) {
    if (customMsg) {
      desc.textContent = customMsg;
    } else if (streamServers.length === 0 && isAnime && currentEpisode > 1) {
      desc.textContent = `Episode ${currentEpisode} baru saja tayang / belum diunggah oleh server streaming. Kamu bisa menonton Episode ${currentEpisode - 1} yang sudah tersedia, atau cek kembali beberapa saat lagi.`;
    } else if (streamServers.length === 0) {
      desc.textContent = 'Semua sumber streaming untuk judul/episode ini sedang sibuk atau belum tersedia.';
    } else {
      desc.textContent = 'Semua sumber streaming untuk judul ini sedang sibuk atau belum tersedia.';
    }
  }

  const list = document.getElementById('recoveryServersList');
  if (list) {
    list.innerHTML = '';
    if (streamServers.length === 0 && isAnime && currentEpisode > 1) {
      const prevBtn = document.createElement('button');
      prevBtn.type = 'button';
      prevBtn.className = 'recovery-srv-btn active';
      prevBtn.style.background = '#e50914';
      prevBtn.style.color = '#fff';
      prevBtn.style.fontWeight = '700';
      prevBtn.textContent = `▶ Putar Episode ${currentEpisode - 1} (Tersedia)`;
      prevBtn.onclick = () => {
        hidePlayerRecoveryCard();
        openPlayer(activeMedia, currentSeason, currentEpisode - 1);
      };
      list.appendChild(prevBtn);
    } else {
      streamServers.forEach((srv, idx) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = `recovery-srv-btn ${idx === currentServerIndex ? 'active' : ''}`;
        btn.textContent = `${srv.name}`;
        btn.onclick = () => {
          hidePlayerRecoveryCard();
          failedServerIndices.delete(idx);
          switchServer(idx);
        };
        list.appendChild(btn);
      });
    }
  }
  rec.style.display = 'flex';
}

function retryCurrentServer() {
  hidePlayerRecoveryCard();
  failedServerIndices.clear();
  startSmartStream(currentServerIndex, true);
}

function handleStreamFailure(failedIndex) {
  const curV = getVideoEl();
  if (curV && Number.isFinite(curV.currentTime) && curV.currentTime > 3 && (!Number.isFinite(curV.duration) || curV.duration <= 30 || curV.currentTime < curV.duration - 10)) {
    pendingSourceSwitchResumeSec = curV.currentTime;
    saveResumeSeconds(false);
  }
  failedServerIndices.add(failedIndex);
  let nextIdx = -1;
  for (let step = 1; step < streamServers.length; step++) {
    const candidate = (failedIndex + step) % streamServers.length;
    const srvCand = streamServers[candidate];
    if (!failedServerIndices.has(candidate) && srvCand && srvCand.isOriginalAudio && !srvCand.wrongDefaultAudio) {
      nextIdx = candidate;
      break;
    }
  }
  if (nextIdx === -1) {
    for (let step = 1; step < streamServers.length; step++) {
      const candidate = (failedIndex + step) % streamServers.length;
      if (!failedServerIndices.has(candidate)) {
        nextIdx = candidate;
        break;
      }
    }
  }
  if (nextIdx !== -1) {
    const nxt = streamServers[nextIdx];
    showToast(`Mengalihkan ke ${nxt.provider} (${nxt.audioBadge || 'HD'})...`);
    startSmartStream(nextIdx, false);
  } else {
    pendingSourceSwitchResumeSec = 0;
    showPlayerRecoveryCard();
  }
}

function refreshCachedAutoHidePref() {
  try {
    cachedAutoHidePref = localStorage.getItem('enigma_pref_autoHideDuration') || '3500';
  } catch {
    cachedAutoHidePref = '3500';
  }
  return cachedAutoHidePref;
}
window.refreshPlayerAutoHidePref = refreshCachedAutoHidePref;

window.wakeControls = function (evt) {
  if (!isPlayerOpen) return;
  const now = Date.now();
  const isMoveEvt = Boolean(evt && (evt.type === 'mousemove' || evt.type === 'pointermove'));
  if (isMoveEvt) {
    const x = evt.clientX;
    const y = evt.clientY;
    if (Number.isFinite(x) && Number.isFinite(y)) {
      const dx = lastHudMouseX >= 0 ? (x - lastHudMouseX) : 999;
      const dy = lastHudMouseY >= 0 ? (y - lastHudMouseY) : 999;
      const distSq = (dx * dx) + (dy * dy);
      if (distSq < 4 || (now - lastHudHideAt < 180 && distSq < 16)) {
        return;
      }
      lastHudMouseX = x;
      lastHudMouseY = y;
    }
  }

  const playerView = document.getElementById('netflixPlayerView');
  const wasHidden = Boolean(playerView && playerView.classList.contains('hud-hidden'));
  if (!wasHidden && isMoveEvt && (now - lastHudWakeAt < 220)) {
    return;
  }
  lastHudWakeAt = now;

  const topbar = document.getElementById('playerTopBar');
  const bottombar = document.getElementById('playerBottomBar');
  const v = getVideoEl();

  if (wasHidden) {
    if (topbar) topbar.classList.remove('idle-hidden');
    if (bottombar) bottombar.classList.remove('idle-hidden');
    if (playerView) {
      playerView.classList.remove('hud-hidden');
      playerView.style.cursor = '';
    }
    if (typeof updateProgressAndSkipUI === 'function') {
      updateProgressAndSkipUI(true);
    }
  }

  const durationStr = cachedAutoHidePref !== null ? cachedAutoHidePref : refreshCachedAutoHidePref();
  if (durationStr === 'always') return;
  const hideMs = parseInt(durationStr, 10) || 3500;

  clearTimeout(playerIdleTimer);
  playerIdleTimer = setTimeout(() => {
    if (!isPlayerOpen) return;
    if (v && v.paused && !v.ended) return; // Keep HUD visible when paused
    if (isScrubbing) return;
    if ((topbar && topbar.matches(':hover')) || (bottombar && bottombar.matches(':hover'))) return;

    const openDropdown = ['playerSubDropdown', 'playerQualityDropdown', 'playerAudioDropdown', 'playerResDropdown', 'playerUpscaleDropdown', 'playerEpisodeDrawer']
      .some(id => {
        const el = document.getElementById(id);
        return el && el.style.display !== 'none';
      });

    if (!openDropdown) {
      if (topbar) topbar.classList.add('idle-hidden');
      if (bottombar) bottombar.classList.add('idle-hidden');
      if (playerView) {
        playerView.classList.add('hud-hidden');
        playerView.style.cursor = '';
      }
      lastHudHideAt = Date.now();
    }
  }, hideMs);
};

function initPlayerAutoHide() {
  bindVideoEventsOnce();
  bindProgressBarOnce();
  refreshCachedAutoHidePref();
  lastHudMouseX = -1;
  lastHudMouseY = -1;
  lastHudHideAt = 0;
  lastHudWakeAt = 0;

  const playerView = document.getElementById('netflixPlayerView');
  if (playerView) {
    playerView.onmousemove = null;
    playerView.onclick = null;
  }

  if (!globalHudEventsBound) {
    globalHudEventsBound = true;
    window.addEventListener('pointermove', (e) => { if (isPlayerOpen) window.wakeControls(e); }, true);
    window.addEventListener('mousedown', () => { if (isPlayerOpen) window.wakeControls(); }, true);
    window.addEventListener('touchstart', () => { if (isPlayerOpen) window.wakeControls(); }, true);
    window.addEventListener('wheel', () => { if (isPlayerOpen) window.wakeControls(); }, { capture: true, passive: true });
    const topbar = document.getElementById('playerTopBar');
    const bottombar = document.getElementById('playerBottomBar');
    if (topbar) topbar.addEventListener('mouseleave', () => { if (isPlayerOpen) window.wakeControls(); });
    if (bottombar) bottombar.addEventListener('mouseleave', () => { if (isPlayerOpen) window.wakeControls(); });
  }

  window.wakeControls();
}

function closeAllPlayerMenus(exceptId = '') {
  ['playerQualityDropdown', 'playerSubDropdown', 'playerAudioDropdown', 'playerResDropdown', 'playerUpscaleDropdown'].forEach(id => {
    if (id === exceptId) return;
    const el = document.getElementById(id);
    if (el) el.style.display = 'none';
  });
}

function toggleDropdownById(dropId, e) {
  if (e) {
    e.preventDefault();
    e.stopPropagation();
  }
  const drop = document.getElementById(dropId);
  if (!drop) return;
  const open = drop.style.display === 'none' || !drop.style.display;
  closeAllPlayerMenus(open ? dropId : '');
  drop.style.display = open ? 'block' : 'none';
  window.wakeControls();
}

function toggleQualityMenu(e) { toggleDropdownById('playerQualityDropdown', e); }
function toggleSubtitleMenu(e) { if (typeof updateAcousticStatusUI === 'function') updateAcousticStatusUI(); toggleDropdownById('playerSubDropdown', e); }
function toggleAudioMenu(e) { toggleDropdownById('playerAudioDropdown', e); }
function toggleResMenu(e) {
  if (typeof renderHlsQualityMenu === 'function') renderHlsQualityMenu();
  toggleDropdownById('playerResDropdown', e);
}
function toggleUpscaleMenu(e) {
  if (typeof renderUpscaleMenuItems === 'function') renderUpscaleMenuItems();
  toggleDropdownById('playerUpscaleDropdown', e);
}

function closePlayer() {
  if (activeServerFetchCtrl) {
    try { activeServerFetchCtrl.abort(); } catch {}
    activeServerFetchCtrl = null;
  }
  const preTeardownVid = getVideoEl();
  const watchedTimeSec = (preTeardownVid && Number.isFinite(preTeardownVid.currentTime) && preTeardownVid.currentTime > 2)
    ? Math.round(preTeardownVid.currentTime)
    : 0;
  const watchedDurSec = (preTeardownVid && Number.isFinite(preTeardownVid.duration) && preTeardownVid.duration > 60)
    ? Math.round(preTeardownVid.duration)
    : 0;
  const wasMovieCompleted = movieCompletedRemoved || checkAndHandleMovieCompletion(watchedTimeSec, watchedDurSec);
  saveResumeSeconds(wasMovieCompleted);
  teardownVideoElement();
  speedIdx = 0;
  lastPlayerMediaSig = '';
  const speedBtnReset = document.getElementById('btnPlaybackSpeed');
  if (speedBtnReset) speedBtnReset.textContent = '1x';
  const vidElReset = getVideoEl();
  if (vidElReset) vidElReset.playbackRate = 1;
  hidePlayerLoader();
  hidePlayerRecoveryCard();

  streamServers = [];
  providerSubtitles = [];
  currentServerIndex = 0;
  renderServerControls();
  renderProviderSubtitlesMenu();

  if (playerSessionStart > 0 && activeMedia) {
    if (wasMovieCompleted) {
      if (typeof removeFromHistory === 'function') removeFromHistory(activeMedia);
    } else {
      const watched = watchedTimeSec > 2
        ? watchedTimeSec
        : Math.max(2, Math.round((Date.now() - playerSessionStart) / 1000));
      saveToHistory(activeMedia, currentSeason, currentEpisode, watched, watchedDurSec);
    }
  }
  playerSessionStart = 0;
  resetPlayerPlaybackSessionFlags();

  if (document.pictureInPictureElement) {
    document.exitPictureInPicture().catch(() => {});
  }

  // Release any active WebTorrent swarm cleanly on close
  window._lastStreamWasP2P = false;
  fetch('/api/torrent/stop').catch(() => {});

  if (window.enigmaUpscaler) {
    try {
      window.enigmaUpscaler.stop();
      if (window.enigmaUpscaler.canvas) window.enigmaUpscaler.canvas.style.display = 'none';
      if (window.enigmaUpscaler.video) window.enigmaUpscaler.video.style.opacity = '1';
    } catch {}
  }
  resetPlayerAspectMode();
  pendingSourceSwitchResumeSec = 0;
  manualHlsLevelIdx = null;

  closeAllPlayerMenus();
  const drawer = document.getElementById('playerEpisodeDrawer');
  if (drawer) drawer.style.display = 'none';
  const hud = document.getElementById('playerStatsHud');
  if (hud) hud.style.display = 'none';
  const playerView = document.getElementById('netflixPlayerView');
  const topbar = document.getElementById('playerTopBar');
  const bottombar = document.getElementById('playerBottomBar');
  clearTimeout(playerIdleTimer);

  if (topbar) topbar.classList.remove('idle-hidden');
  if (bottombar) bottombar.classList.remove('idle-hidden');
  if (playerView) {
    playerView.classList.remove('hud-hidden');
    playerView.style.cursor = '';
    playerView.onmousemove = null;
    playerView.onclick = null;
    playerView.style.display = 'none';
  }
  lastHudMouseX = -1;
  lastHudMouseY = -1;
  lastHudHideAt = 0;

  isPlayerOpen = false;
  document.documentElement.classList.remove('player-open');
  document.body.style.overflow = '';
  if (document.fullscreenElement) {
    document.exitFullscreen().catch(() => {});
  }

  currentSubtitleCues = [];
  currentSubtitleRawCues = [];
  currentSubtitleMaxEnds = [];
  currentSubtitleUrl = '';
  providerSubtitles = [];
  autoSubCandidates = [];
  autoSubCandidateIdx = 0;
  subtitleReqSeq++;
  currentSubIsManual = false;
  clearTimeout(acousticSeekTimer);
  acousticSeekTimer = null;
  acousticLastSeekCheckT = -999;
  acousticLocalAutoApplied = 0;
  acousticWindowCache = { url: '', audioUrl: '', mediaPl: null, wins: null, totalDur: 0 };
  acousticLockedStreamSig = '';
  acousticLockedSubKey = '';
  setAcousticSyncState('idle', 'Belum dianalisis');
  if (typeof updateAltSubButtonUI === 'function') updateAltSubButtonUI(null);
  const subOverlay = document.getElementById('playerSubtitleOverlay');
  const subBox = document.getElementById('subtitleTextBox');
  if (subOverlay) subOverlay.style.display = 'none';
  if (subBox) subBox.textContent = '';
  resetSubtitleRenderCache();
  const activeSubName = document.getElementById('playerActiveSubName');
  if (activeSubName) activeSubName.textContent = 'Sub: Off';
  closeSubtitleModal();

  const catalog = document.getElementById('catalogViews');
  const catPage = document.getElementById('categoryPageView');
  const searchSec = document.getElementById('searchResultsSection');
  const settingsPage = document.getElementById('settingsPageView');
  if (catalog) catalog.style.display = currentActiveTab === 'all' ? 'block' : 'none';
  if (searchSec) searchSec.style.display = currentActiveTab === 'search' ? 'block' : 'none';
  if (settingsPage) settingsPage.style.display = currentActiveTab === 'settings' ? 'block' : 'none';
  if (catPage) {
    catPage.style.display = (currentActiveTab !== 'all' && currentActiveTab !== 'search' && currentActiveTab !== 'settings') ? 'block' : 'none';
  }

  renderHistoryRow();
  if (savedScrollY > 0) window.scrollTo({ top: savedScrollY, behavior: 'instant' });
}

async function refreshStreamServers() {
  if (activeServerFetchCtrl) {
    try { activeServerFetchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  activeServerFetchCtrl = ctrl;

  clearTimeout(streamWatchdogTimer);
  failedServerIndices.clear();
  hidePlayerRecoveryCard();
  streamServers = [];
  providerSubtitles = [];
  autoSubCandidates = [];
  autoSubCandidateIdx = 0;
  currentServerIndex = 0;
  if (typeof updateAltSubButtonUI === 'function') updateAltSubButtonUI(null);
  activeSkipIntro = null;
  activeSkipOutro = null;
  nextUpDismissed = false;
  renderServerControls();
  renderProviderSubtitlesMenu();

  const audioMenu = document.getElementById('playerAudioMenuBox');
  const resMenu = document.getElementById('playerResMenuBox');
  if (audioMenu) audioMenu.style.display = 'block';
  if (resMenu) resMenu.style.display = 'none';
  renderAudioDspMenu();
  applyAudioSettings();
  const nextBottomBtn = document.getElementById('btnBottomNextEp');
  if (nextBottomBtn) nextBottomBtn.style.display = hasNextEpisode() ? 'inline-flex' : 'none';

  showPlayerLoader(activeMedia.title, 'Memverifikasi stream Original Audio terbaik...');

  try {
    const data = (typeof getOrFetchServersData === 'function')
      ? await getOrFetchServersData(activeMedia, currentSeason, currentEpisode, ctrl.signal)
      : await (await fetch(`/api/servers?type=${encodeURIComponent(activeMedia.type)}&id=${encodeURIComponent(activeMedia.id)}&title=${encodeURIComponent(activeMedia.title || '')}&year=${encodeURIComponent(activeMedia.year || '')}&season=${currentSeason}&episode=${currentEpisode}&quality=${encodeURIComponent(getPref('qualityPref') || '1080p')}${activeMedia.source ? `&source=${encodeURIComponent(activeMedia.source)}` : ''}${activeMedia.tmdb_id ? `&tmdb_id=${encodeURIComponent(activeMedia.tmdb_id)}` : ''}${activeMedia.idMal ? `&mal_id=${encodeURIComponent(activeMedia.idMal)}` : ''}${activeMedia.imdb_id ? `&imdb_id=${encodeURIComponent(activeMedia.imdb_id)}` : ''}`, { signal: ctrl.signal })).json();
    if (ctrl.signal.aborted || !isPlayerOpen || !data) return;

    if (data.meta) {
      activeMediaOrigLang = data.meta.origLang || 'en';
      if (data.meta.imdbId) activeMedia.imdb_id = data.meta.imdbId;
      if (data.meta.tmdbId) activeMedia.tmdb_id = data.meta.tmdbId;
      if (data.meta.malId) activeMedia.idMal = data.meta.malId;
      if (data.meta.season) activeMedia.resolvedSeason = data.meta.season;
    }

    streamServers = data.servers || [];
    providerSubtitles = data.subtitles || [];
    activeSkipIntro = data.intro || null;
    activeSkipOutro = data.outro || null;

    renderServerControls();
    renderProviderSubtitlesMenu();

    if (streamServers.length === 0) {
      showPlayerRecoveryCard();
      return;
    }

    startSmartStream(0, false);
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    showPlayerRecoveryCard();
  }
}

function renderServerControls() {
  const container = document.getElementById('playerServerListContainer');
  if (!container) return;
  container.innerHTML = '';

  const activeLabel = document.getElementById('playerActiveServerName');
  const curSrv = streamServers[currentServerIndex];
  const activeQ = curSrv ? String(curSrv.quality || 'HD').split(/[|\n]/)[0].trim().slice(0, 12) : 'HD';
  if (activeLabel) {
    activeLabel.textContent = curSrv ? `${curSrv.provider} • ${activeQ}` : 'Auto-Pick';
  }

  streamServers.forEach((srv, idx) => {
    const item = document.createElement('button');
    item.type = 'button';
    item.className = `menu-dropdown-item ${idx === currentServerIndex ? 'active' : ''}`;
    item.id = `serverOpt_${idx}`;

    const info = document.createElement('div');
    info.className = 'srv-item-info';

    const title = document.createElement('div');
    title.className = 'srv-item-title';
    const rawName = String(srv.name || srv.provider || 'Server')
      .replace(/[\u{1F1E6}-\u{1F1FF}\u{1F300}-\u{1FAFF}\u2600-\u27BF]/gu, '')
      .replace(/[\r\n]+/g, ' · ')
      .replace(/\s{2,}/g, ' ')
      .trim();
    title.textContent = rawName || srv.provider || 'Server';

    const meta = document.createElement('div');
    meta.className = 'srv-item-meta';

    const qTag = document.createElement('span');
    qTag.className = 'srv-quality-tag';
    const qClean = String(srv.quality || 'HD').split(/[|\n]/)[0].replace(/\s+/g, ' ').trim().slice(0, 14) || 'HD';
    const cleanSize = (srv.size && String(srv.size).length <= 16 && /[\d.]+\s*(MB|GB|KB)/i.test(srv.size)) ? String(srv.size).trim() : '';
    qTag.textContent = cleanSize ? `${qClean} · ${cleanSize}` : qClean;
    meta.appendChild(qTag);

    if (srv.audioBadge) {
      const aTag = document.createElement('span');
      aTag.className = srv.isOriginalAudio ? 'srv-sub-tag-original' : (srv.wrongDefaultAudio ? 'srv-sub-tag-dub' : 'srv-sub-tag-global');
      aTag.textContent = srv.audioBadge;
      meta.appendChild(aTag);
    }

    info.appendChild(title);
    info.appendChild(meta);

    const check = document.createElement('span');
    check.className = 'sub-check-indicator';
    check.innerHTML = idx === currentServerIndex ? '&#10003;' : '';

    item.appendChild(info);
    item.appendChild(check);
    item.onclick = (e) => {
      if (e) { e.preventDefault(); e.stopPropagation(); }
      closeAllPlayerMenus();
      switchServer(idx);
    };
    container.appendChild(item);
  });
}

function renderProviderSubtitlesMenu() {
  const box = document.getElementById('playerProviderSubsContainer');
  if (!box) return;
  box.innerHTML = '';

  const curProv = String(streamServers[currentServerIndex]?.provider || '').toLowerCase();
  const provScoped = curProv
    ? providerSubtitles.filter(s => s && s.provider && s.provider.toLowerCase() === curProv)
    : providerSubtitles;

  const translateBtn = document.getElementById('btnForceTranslateProv');
  if (translateBtn) {
    const provHasTranslatable = Boolean(curProv) && provScoped.some(s =>
      /\b(?:eng|en|english)\b/i.test(`${s.lang} ${s.label}`) && !/\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(`${s.lang} ${s.label}`) && !/\((?:dub|signs|forced)\)|\bsigns\b|\bsongs\b|\bforced\b/i.test(`${s.label} ${s.url}`)
    );
    translateBtn.style.display = provHasTranslatable ? 'flex' : 'none';
  }

  if (!provScoped.length) return;

  const hdr = document.createElement('div');
  hdr.style.cssText = 'font-size:0.7rem;color:#888;padding:4px 10px;text-transform:uppercase;letter-spacing:0.05em;';
  hdr.textContent = `Subtitle Bawaan (${provScoped.length})`;
  box.appendChild(hdr);

  const isMalaySub = (key) => /\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(key);
  const rankSub = (s) => {
    const key = `${s.lang || ''} ${s.label || ''}`.toLowerCase();
    if (isMalaySub(key)) return 4;
    if (/\b(?:indo|ind|id|indonesian)\b/.test(key)) return 0;
    if (/\b(?:eng|en|english)\b/.test(key)) return 1;
    return 3;
  };
  const sortedSubs = [...provScoped].sort((a, b) => rankSub(a) - rankSub(b));
  const seenUrls = new Set();
  const seenLangCount = new Map();
  const diverse = [];
  const extras = [];
  for (const s of sortedSubs) {
    if (!s || !s.url || seenUrls.has(s.url)) continue;
    seenUrls.add(s.url);
    const base = String(s.label || s.lang || 'Sub').trim();
    const k = base.toLowerCase().replace(/\s*\(.*?\)/g, '').trim();
    const cnt = (seenLangCount.get(k) || 0) + 1;
    seenLangCount.set(k, cnt);
    const entry = { sub: s, displayLabel: cnt > 1 ? `${base} #${cnt}` : base };
    if (cnt === 1) diverse.push(entry); else extras.push(entry);
  }

  const ordered = [...diverse, ...extras];
  let topSubs = ordered.slice(0, 6);
  const canHighlightProv = Boolean(subtitleEnabled && currentSubtitleSource === 'provider' && currentSubtitleUrl);
  if (canHighlightProv && !topSubs.some(e => e.sub.url === currentSubtitleUrl)) {
    const activeEntry = ordered.find(e => e.sub.url === currentSubtitleUrl);
    if (activeEntry) topSubs = [activeEntry, ...topSubs.slice(0, 5)];
  }

  let matchedActive = false;
  topSubs.forEach(({ sub, displayLabel }) => {
    const isAct = canHighlightProv && !matchedActive && sub.url === currentSubtitleUrl;
    if (isAct) matchedActive = true;
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `menu-dropdown-item ${isAct ? 'active' : ''}`;
    const subKeyStr = `${sub.lang || ''} ${sub.label || ''}`;
    const isIndo = !/\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(subKeyStr) && /\b(?:indo|ind|id|indonesian)\b/i.test(subKeyStr);
    const esc = typeof escapeHtml === 'function' ? escapeHtml : (v) => String(v || '');
    btn.innerHTML = `
      <div class="srv-item-info">
        <div class="srv-item-title">${esc(displayLabel)}</div>
        <div class="srv-item-meta"><span class="srv-quality-tag">${isIndo ? 'Indonesia' : 'Bawaan'}</span></div>
      </div>
      <span class="sub-check-indicator">${isAct ? '&#10003;' : ''}</span>
    `;
    btn.onclick = (e) => {
      if (e) { e.preventDefault(); e.stopPropagation(); }
      closeAllPlayerMenus();
      const curSrv = streamServers[currentServerIndex];
      const curProv = String(curSrv?.provider || '').toLowerCase();
      const isSameProv = Boolean(curProv && sub.provider && sub.provider.toLowerCase() === curProv);
      applySubtitle(sub.url, sub.label || sub.lang, isIndo, false, null, 'provider', isSameProv ? { skipAutoAcousticSync: true } : null);
    };
    box.appendChild(btn);
  });

  const sep = document.createElement('div');
  sep.style.cssText = 'height:1px;background:rgba(255,255,255,0.08);margin:6px 0;';
  box.appendChild(sep);
}

function startSmartStream(index, isManual = false) {
  if (index >= streamServers.length) index = 0;
  currentServerIndex = index;
  const srv = streamServers[index];
  const v = getVideoEl();
  if (!srv || !v) return;

  teardownVideoElement();
  v._p2pRetries = 0;
  if (window._lastStreamWasP2P && !srv.isP2P) {
    fetch('/api/torrent/stop').catch(() => {});
  }
  window._lastStreamWasP2P = Boolean(srv.isP2P);
  hlsRecoveryAttempts = { net: 0, media: 0 };
  hlsQualityAutoPicked = false;
  hlsAudioAutoPicked = false;
  hlsAudioManualPick = false;
  activeSkipIntro = srv.intro || activeSkipIntro;
  activeSkipOutro = srv.outro || activeSkipOutro;

  renderServerControls();

  const savedVol = parseFloat(localStorage.getItem('enigma_pref_volume') || '1');
  v.volume = Number.isFinite(savedVol) ? Math.min(1, Math.max(0, savedVol)) : 1;
  v.playbackRate = playbackSpeeds[speedIdx] || 1;
  const volSlider = document.getElementById('playerVolumeSlider');
  if (volSlider) volSlider.value = v.volume;

  showPlayerLoader(
    activeMedia.title,
    srv.isP2P
      ? `Menghubungkan peer WebTorrent (${srv.name})...`
      : `Memutar ${srv.provider} · ${srv.audioBadge || 'HD'}...`
  );

  // Manage Subtitles cleanly for hardsub vs clean stream & cross-server switching
  const overlay = document.getElementById('playerSubtitleOverlay');
  if (srv.audioBadge === 'Sub Indo Hardsub') {
    if (overlay) overlay.style.display = 'none';
    const subLabel = document.getElementById('playerActiveSubName');
    if (subLabel) subLabel.textContent = 'Hardsub Indo';
    currentSubtitleUrl = '';
    currentSubtitleSource = 'off';
    setActiveSubtitleCues([], []);
    syncSubtitleMenuState('off');
    renderProviderSubtitlesMenu();
    setAcousticSyncState('unavailable', 'Hardsub bawaan video');
  } else {
    const isLocalFileSub = currentSubtitleSource === 'file' || String(currentSubtitleUrl || '').startsWith('local://');
    const isProvBoundSub = currentSubtitleSource === 'provider'
      || (Array.isArray(providerSubtitles) && providerSubtitles.some(s => s && s.url === currentSubtitleUrl && String(s.provider || '').toLowerCase() !== String(srv.provider || '').toLowerCase()));
    const shouldResetSubForSwitch = Boolean(currentSubtitleUrl) && !isLocalFileSub && (isProvBoundSub || isManual);

    if (shouldResetSubForSwitch) {
      setActiveSubtitleCues([], []);
      currentSubtitleUrl = '';
      currentSubtitleSource = 'off';
      currentSubIsManual = false;
      acousticLockedStreamSig = '';
      acousticLockedSubKey = '';
      acousticLastSeekCheckT = -999;
      acousticLocalAutoApplied = 0;
      subtitleReqSeq++;
      syncSubtitleMenuState('off');
      renderProviderSubtitlesMenu();
    }
    if (!currentSubtitleCues || currentSubtitleCues.length === 0) {
      const curProvLower = String(srv.provider || '').toLowerCase();
      const provHasIndoForSrv = (getPref('subPriority') || 'smart') !== 'opensub' && curProvLower && Array.isArray(providerSubtitles) && providerSubtitles.some(s =>
        s && s.provider && s.provider.toLowerCase() === curProvLower &&
        !/\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(`${s.lang} ${s.label}`) &&
        /\b(?:indo|ind|id|indonesian)\b/i.test(`${s.lang} ${s.label}`)
      );
      const keepInflightSub = !isManual && autoSubInFlightSeq !== 0 && autoSubInFlightSeq === subtitleReqSeq && !provHasIndoForSrv;
      if (!keepInflightSub) {
        autoLoadIndonesianSubtitle();
      }
    } else {
      // External or local subtitle kept across server switch: check if native to new server or re-lock
      const curProvLower = String(srv.provider || '').toLowerCase();
      const sameProvMatch = Boolean(
        curProvLower && currentSubtitleUrl && Array.isArray(providerSubtitles) &&
        providerSubtitles.some(s => s && s.url === currentSubtitleUrl && s.provider && s.provider.toLowerCase() === curProvLower)
      );
      currentSubtitleIsSameProvider = sameProvMatch;
      if (Array.isArray(currentSubtitleRawCues) && currentSubtitleRawCues.length > 0 && !userManualSubSync) {
        setActiveSubtitleCues(currentSubtitleRawCues, false);
      }
      if (typeof resetSubtitleRenderCache === 'function') resetSubtitleRenderCache();
      updateSubtitleDisplay(v.currentTime || 0);
      if (overlay && subtitleEnabled) overlay.style.display = 'flex';
      if (sameProvMatch) {
        resetLocalAcousticState(false);
        setAcousticSyncState('verified', 'Sinkron Bawaan Server');
        acousticLockedStreamSig = getActiveStreamSig();
        acousticLockedSubKey = getActiveSubSyncKey();
      } else if (typeof scheduleAcousticSync === 'function') {
        scheduleAcousticSync({ force: true });
      }
    }
  }

  if (srv.isP2P) {
    let p2pHash = '';
    try {
      const parsed = new URL(srv.url, window.location.origin);
      p2pHash = parsed.searchParams.get('hash') || '';
    } catch {}
    const startedAt = Date.now();
    let lastDlBytes = 0;
    let lastProgressAt = startedAt;
    const pollP2pWatchdog = async () => {
      const videoEl = getVideoEl();
      if (!isPlayerOpen || isTearingDown || currentServerIndex !== index || !videoEl || videoEl.readyState >= 2) return;
      const now = Date.now();
      const elapsed = now - startedAt;
      let st = null;
      if (p2pHash) {
        try {
          st = await fetch(`/api/torrent/status?hash=${encodeURIComponent(p2pHash)}`).then(r => r.ok ? r.json() : null);
        } catch {}
      }
      if (!isPlayerOpen || isTearingDown || currentServerIndex !== index) return;
      const latestEl = getVideoEl();
      if (!latestEl || latestEl.readyState >= 2) return;
      if (st && st.found) {
        const kb = Math.round((st.downloadSpeed || 0) / 1024);
        const speedStr = kb >= 1024 ? `${(kb / 1024).toFixed(1)} MB/s` : `${kb} KB/s`;
        const dlMb = ((st.downloaded || 0) / (1024 * 1024)).toFixed(1);
        showPlayerLoader(activeMedia.title, `WebTorrent (${st.peers || 0} peers • ${speedStr} • ${dlMb} MB)...`);
        if ((st.downloaded || 0) > lastDlBytes + 8192 || (st.downloadSpeed || 0) >= 8192) {
          lastDlBytes = Math.max(lastDlBytes, st.downloaded || 0);
          lastProgressAt = now;
        }
      }
      const peers = Number(st?.peers || 0);
      const dlBytes = Number(st?.downloaded || 0);
      const dlSpeed = Number(st?.downloadSpeed || 0);
      const hasProgress = Boolean(st && (dlBytes >= 32768 || dlSpeed >= 4096));
      const deadNoPeers = elapsed >= 18000 && (!st || (peers === 0 && dlBytes === 0 && !st.ready));
      const chokedSwarm = elapsed >= (peers > 0 ? 36000 : 20000) && !hasProgress;
      // Extend deadline dynamically while peers are actively downloading initial header/moov pieces.
      const stalledAfterProgress = hasProgress && (now - lastProgressAt >= 24000) && dlSpeed < 4096;
      const maxWaitExceeded = elapsed >= 110000;
      if (deadNoPeers || chokedSwarm || stalledAfterProgress || maxWaitExceeded) {
        showToast(
          hasProgress
            ? 'Swarm P2P terlalu lambat atau header tertahan. Beralih ke server cadangan...'
            : 'P2P Torrent tidak merespons (0 seeder/diblokir ISP). Beralih ke server cadangan...'
        );
        handleStreamFailure(index);
        return;
      }
      streamWatchdogTimer = setTimeout(pollP2pWatchdog, 1800);
    };
    streamWatchdogTimer = setTimeout(pollP2pWatchdog, 1800);
  } else {
    const watchdogMs = (srv.kind === 'hls' || /\.m3u8/i.test(srv.url))
      ? (isManual ? 11000 : 17500)
      : (isManual ? 8000 : 10500);
    streamWatchdogTimer = setTimeout(() => {
      const videoEl = getVideoEl();
      if (!videoEl || videoEl.readyState < 2) {
        handleStreamFailure(index);
      }
    }, watchdogMs);
  }

  const switchResumeSec = pendingSourceSwitchResumeSec > 3 ? pendingSourceSwitchResumeSec : 0;
  pendingSourceSwitchResumeSec = 0;
  const resumeSec = switchResumeSec > 0 ? switchResumeSec : (!isManual ? loadResumeSeconds() : 0);
  const startAtSec = resumeSec > 3 ? resumeSec : -1;
  let resumeSeekPending = resumeSec > 3;
  const tryApplyResumeSeek = () => {
    if (!resumeSeekPending || !v || v.readyState < 1) return false;
    if (Number.isFinite(v.duration) && v.duration > resumeSec + 8) {
      resumeSeekPending = false;
      if (Math.abs((v.currentTime || 0) - resumeSec) > 4) {
        v.currentTime = resumeSec;
      }
      if (typeof resetSubtitleRenderCache === 'function') resetSubtitleRenderCache();
      updateSubtitleDisplay(v.currentTime || resumeSec);
      showToast(`Melanjutkan dari ${formatDuration(resumeSec)}`);
      return true;
    }
    return false;
  };
  v.onloadedmetadata = () => {
    v.onloadedmetadata = null;
    applyDesktopVideoAspectLayout();
    updateActiveResLabel();
    updatePlayerStatsHud();
    tryApplyResumeSeek();
    // Cold-start duration arrival: verify/sync subtitles once real stream duration is known
    if (subtitleEnabled && currentSubtitleRawCues.length >= 20 && !userManualSubSync && typeof scheduleAcousticSync === 'function') {
      scheduleAcousticSync({ force: false });
    }
  };
  if (resumeSeekPending) {
    v.addEventListener('canplay', function onSwitchCanPlay() {
      if (!resumeSeekPending) {
        v.removeEventListener('canplay', onSwitchCanPlay);
        return;
      }
      if (tryApplyResumeSeek()) {
        v.removeEventListener('canplay', onSwitchCanPlay);
      }
    });
  }
  applyVideoPictureSettings();
  applySubtitleAppearance();
  renderAudioDspMenu();
  applyAudioSettings();
  updatePlayerStatsHud();
  isTearingDown = false;

  const bufferProfile = getPref('bufferMode') || 'stable';
  const bufCfg = bufferProfile === 'lite'
    ? { maxBufferLength: 12, maxMaxBufferLength: 24, backBufferLength: 8 }
    : (bufferProfile === 'normal'
      ? { maxBufferLength: 16, maxMaxBufferLength: 30, backBufferLength: 10 }
      : { maxBufferLength: 20, maxMaxBufferLength: 36, backBufferLength: 10 });

  const useHls = (srv.kind === 'hls' || /\.m3u8/i.test(srv.url)) && window.Hls && window.Hls.isSupported();
  if (useHls) {
    hlsInstance = new window.Hls({
      enableWorker: true,
      lowLatencyMode: false,
      autoStartLoad: false,
      startPosition: startAtSec,
      startFragPrefetch: true,
      capLevelToPlayerSize: false,
      abrEwmaDefaultEstimate: 25000000,
      maxBufferLength: bufCfg.maxBufferLength,
      maxMaxBufferLength: bufCfg.maxMaxBufferLength,
      backBufferLength: bufCfg.backBufferLength,
      manifestLoadingTimeOut: 7500,
      manifestLoadingMaxRetry: 2,
      manifestLoadingRetryDelay: 150,
      levelLoadingTimeOut: 12000,
      levelLoadingMaxRetry: 3,
      levelLoadingRetryDelay: 150,
      fragLoadingTimeOut: 7500,
      fragLoadingMaxRetry: 4,
      fragLoadingRetryDelay: 180,
      nudgeOffset: 0.15,
      nudgeMaxRetry: 6
    });

    hlsInstance.loadSource(srv.url);
    hlsInstance.attachMedia(v);

    let nextEpWarmed = false;
    const warmNextEpisodeOnce = () => {
      if (nextEpWarmed) return;
      nextEpWarmed = true;
      const warmMedia = activeMedia;
      const warmSeason = currentSeason;
      const warmEp = currentEpisode + 1;
      setTimeout(() => {
        if (!isPlayerOpen || !warmMedia || activeMedia !== warmMedia || currentEpisode !== warmEp - 1) return;
        if (typeof hasNextEpisode === 'function' && hasNextEpisode() && typeof prewarmMediaStreams === 'function') {
          prewarmMediaStreams(warmMedia, warmSeason, warmEp);
        }
      }, 2200);
    };

    hlsInstance.on(window.Hls.Events.MANIFEST_PARSED, () => {
      if (v.readyState < 2) {
        clearTimeout(streamWatchdogTimer);
        streamWatchdogTimer = setTimeout(() => {
          const videoEl = getVideoEl();
          if (!videoEl || videoEl.readyState < 2) handleStreamFailure(index);
        }, 13500);
      }
      if (!hlsQualityAutoPicked) {
        hlsQualityAutoPicked = true;
        const prefQ = getPref('qualityPref') || '1080p';
        const targetIdx = pickPreferredHlsLevel(hlsInstance.levels, prefQ, false);
        if (targetIdx !== -1) {
          manualHlsLevelIdx = targetIdx;
          hlsInstance.startLevel = targetIdx;
          hlsInstance.loadLevel = targetIdx;
          hlsInstance.nextLevel = targetIdx;
          hlsInstance.currentLevel = targetIdx;
        } else {
          manualHlsLevelIdx = -1;
          const autoStartIdx = pickPreferredHlsLevel(hlsInstance.levels, 'auto', true);
          if (autoStartIdx !== -1) {
            hlsInstance.startLevel = autoStartIdx;
          }
        }
      }
      enforceOriginalHlsAudioTrack();
      renderHlsQualityMenu();
      renderHlsAudioMenu();
      hlsInstance.startLoad(startAtSec);
      v.play().catch(() => {});
    });

    hlsInstance.once(window.Hls.Events.LEVEL_LOADED, (_ev, data) => {
      if (startAtSec > 10 && data?.details?.totalduration && startAtSec >= data.details.totalduration - 15) {
        try { hlsInstance.startLoad(0); v.currentTime = 0; } catch {}
      }
    });

    hlsInstance.on(window.Hls.Events.AUDIO_TRACKS_UPDATED, () => {
      enforceOriginalHlsAudioTrack();
      renderHlsAudioMenu();
    });

    hlsInstance.on(window.Hls.Events.LEVEL_SWITCHED, () => {
      applyDesktopVideoAspectLayout();
      if (document.getElementById('playerResDropdown')?.style.display === 'block') {
        renderHlsQualityMenu();
      } else {
        updateActiveResLabel();
      }
      updatePlayerStatsHud();
    });

    hlsInstance.on(window.Hls.Events.LEVEL_UPDATED, () => {
      applyDesktopVideoAspectLayout();
      updateActiveResLabel();
    });

    hlsInstance.on(window.Hls.Events.FRAG_BUFFERED, () => {
      warmNextEpisodeOnce();
      applyDesktopVideoAspectLayout();
      updateActiveResLabel();
      updatePlayerStatsHud();
    });

    let lastMediaRecoverAt = 0;
    hlsInstance.on(window.Hls.Events.ERROR, (_, data) => {
      if (!hlsInstance || isTearingDown || !isPlayerOpen || currentServerIndex !== index) return;
      if (!data.fatal) {
        if ((data.details === 'bufferStalledError' || data.details === 'bufferSeekOverHole') && v && !v.paused && Date.now() - lastRecoveryAt > 3500) {
          lastRecoveryAt = Date.now();
          recoverPlaybackStall(v, false);
        }
        return;
      }
      if (data.type === window.Hls.ErrorTypes.NETWORK_ERROR && hlsRecoveryAttempts.net < 3) {
        hlsRecoveryAttempts.net++;
        hlsInstance.startLoad();
        return;
      }
      if (data.type === window.Hls.ErrorTypes.MEDIA_ERROR && hlsRecoveryAttempts.media < 3) {
        const now = Date.now();
        if (now - lastMediaRecoverAt >= 1000) {
          lastMediaRecoverAt = now;
          hlsRecoveryAttempts.media++;
          if (hlsRecoveryAttempts.media === 2) {
            try { hlsInstance.swapAudioCodec(); } catch {}
          }
          hlsInstance.recoverMediaError();
        }
        return;
      }
      clearTimeout(streamWatchdogTimer);
      handleStreamFailure(index);
    });
  } else {
    renderDirectQualityMenu();
    document.getElementById('playerAudioMenuBox').style.display = 'block';
    const audioTracksSec = document.getElementById('playerAudioTracksSection');
    if (audioTracksSec) audioTracksSec.style.display = 'none';
    renderAudioDspMenu();
    applyAudioSettings();
    v.src = srv.url;
    v.play().catch(() => {});
  }
}

function renderDirectQualityMenu() {
  const box = document.getElementById('playerResMenuBox');
  const list = document.getElementById('playerResListContainer');
  if (!box) return;
  const v = getVideoEl();
  const decodedW = v?.videoWidth || 0;
  const decodedH = v?.videoHeight || 0;
  const decodedTierH = classifyVideoTier(decodedW, decodedH);
  box.style.display = 'block';
  if (list) {
    const esc = typeof escapeHtml === 'function' ? escapeHtml : (x) => String(x || '');
    const srv = streamServers[currentServerIndex] || {};
    const claimed = String(srv.quality || '').trim() || 'Stream Langsung';
    const dimText = decodedW > 0 ? `${decodedW}×${decodedH} (${decodedTierH}p)` : 'Memeriksa frame...';
    list.innerHTML = `
      <div class="menu-dropdown-item active" style="cursor: default;">
        <div class="srv-item-info">
          <div class="srv-item-title">${decodedTierH > 0 ? `${decodedTierH}p (Stream Langsung)` : esc(claimed)}</div>
          <div class="srv-item-meta"><span class="srv-quality-tag">${esc(dimText)}</span></div>
        </div>
        <span class="sub-check-indicator">&#10003;</span>
      </div>
    `;
  }
  updateActiveResLabel();
}

function getEffectiveManualHlsIndex() {
  if (!hlsInstance) return -1;
  if (manualHlsLevelIdx !== null) return manualHlsLevelIdx;
  if (!hlsInstance.autoLevelEnabled && Number.isInteger(hlsInstance.manualLevel) && hlsInstance.manualLevel >= 0) {
    return hlsInstance.manualLevel;
  }
  return -1;
}

function renderHlsQualityMenu() {
  const box = document.getElementById('playerResMenuBox');
  const list = document.getElementById('playerResListContainer');
  if (!box || !list || !hlsInstance || !hlsInstance.levels || hlsInstance.levels.length < 1) {
    renderDirectQualityMenu();
    return;
  }
  box.style.display = 'block';
  list.innerHTML = '';

  const effectiveManualIdx = getEffectiveManualHlsIndex();

  const addOpt = (lvlIdx, label, tag) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    const isAct = lvlIdx === -1
      ? effectiveManualIdx === -1
      : effectiveManualIdx === lvlIdx;
    btn.className = `menu-dropdown-item ${isAct ? 'active' : ''}`;
    btn.innerHTML = `
      <div class="srv-item-info">
        <div class="srv-item-title">${label}</div>
        <div class="srv-item-meta"><span class="srv-quality-tag">${tag}</span></div>
      </div>
      <span class="sub-check-indicator">${isAct ? '&#10003;' : ''}</span>
    `;
    btn.onclick = (e) => {
      if (e) { e.preventDefault(); e.stopPropagation(); }
      const targetLvl = lvlIdx >= 0 ? hlsInstance.levels[lvlIdx] : null;
      const tierH = targetLvl ? classifyVideoTier(targetLvl.width, targetLvl.height) : 0;
      const targetTag = tierH > 0 ? `${tierH}p` : (lvlIdx === -1 ? 'Auto' : label);
      pendingManualQualityLabel = lvlIdx === -1 ? '' : targetTag;
      manualHlsLevelIdx = lvlIdx;
      // Use nextLevel + loadLevel so hls.js switches seamlessly WITHOUT flushing active buffer / freezing playback!
      hlsInstance.nextLevel = lvlIdx;
      hlsInstance.loadLevel = lvlIdx;
      const vid = getVideoEl();
      if (vid && !vid.paused && vid.readyState >= 2) {
        vid.play().catch(() => {});
      }
      closeAllPlayerMenus();
      renderHlsQualityMenu();
      updateActiveResLabel();
      showToast(lvlIdx === -1 ? 'Mode resolusi: Auto Adaptif' : `Mengubah kualitas ke ${targetTag}...`);
    };
    list.appendChild(btn);
  };

  if (hlsInstance.levels.length > 1) {
    addOpt(-1, 'Auto (Adaptif)', 'Otomatis');
  }
  [...hlsInstance.levels].map((lvl, idx) => ({ lvl, idx, tierH: classifyVideoTier(lvl.width, lvl.height) }))
    .sort((a, b) => (b.tierH - a.tierH) || ((b.lvl.height || 0) - (a.lvl.height || 0)) || ((b.lvl.width || 0) - (a.lvl.width || 0)) || ((b.lvl.bitrate || 0) - (a.lvl.bitrate || 0)))
    .forEach(({ lvl, idx, tierH }) => {
      const lbl = tierH ? `${tierH}p` : `Level ${idx + 1}`;
      const dimTag = (lvl.width && lvl.height) ? `${lvl.width}×${lvl.height}` : '';
      const mbps = lvl.bitrate ? `${(lvl.bitrate / 1000000).toFixed(1)} Mbps` : 'HLS';
      const metaTag = dimTag ? `${dimTag} · ${mbps}` : mbps;
      addOpt(idx, lbl, metaTag);
    });
  updateActiveResLabel();
}

function updateActiveResLabel(fromResize = false) {
  const el = document.getElementById('playerActiveResName');
  const metaEl = document.getElementById('playerResVerifiedMeta');
  if (!el) return;

  const v = getVideoEl();
  const decodedW = v?.videoWidth || 0;
  const decodedH = v?.videoHeight || 0;
  const decodedTierH = classifyVideoTier(decodedW, decodedH);

  const curSrv = streamServers[currentServerIndex];
  const srvLabel = document.getElementById('playerActiveServerName');

  if (!hlsInstance) {
    if (decodedW > 0 && decodedTierH > 0) {
      el.textContent = `${decodedTierH}p`;
      if (metaEl) metaEl.textContent = `Aktual: ${decodedW}×${decodedH} (${decodedTierH}p)`;
      if (curSrv && srvLabel) {
        if (decodedTierH < 1000 && /1080p|4k|uhd/i.test(String(curSrv.quality || ''))) {
          srvLabel.textContent = `${curSrv.provider} • ${decodedTierH}p (Asli)`;
        } else if (decodedTierH >= 1000) {
          srvLabel.textContent = `${curSrv.provider} • ${curSrv.quality || `${decodedTierH}p`}`;
        }
      }
      const resList = document.getElementById('playerResListContainer');
      if (resList && document.getElementById('playerResDropdown')?.style.display !== 'block') {
        resList.innerHTML = `
          <div class="menu-dropdown-item active" style="cursor: default;">
            <div class="srv-item-info">
              <div class="srv-item-title">${decodedTierH}p (Stream Langsung)</div>
              <div class="srv-item-meta"><span class="srv-quality-tag">${decodedW}×${decodedH}</span></div>
            </div>
            <span class="sub-check-indicator">&#10003;</span>
          </div>
        `;
      }
    } else {
      const qTxt = curSrv?.quality ? String(curSrv.quality) : 'HD';
      el.textContent = qTxt;
      if (metaEl) metaEl.textContent = 'Menunggu frame video...';
    }
    return;
  }

  const effectiveManualIdx = getEffectiveManualHlsIndex();
  const isManualLocked = effectiveManualIdx >= 0;
  const isAuto = !isManualLocked && (manualHlsLevelIdx === -1 || hlsInstance.autoLevelEnabled);
  const curIdx = isManualLocked
    ? effectiveManualIdx
    : (hlsInstance.currentLevel >= 0 ? hlsInstance.currentLevel : hlsInstance.nextLevel);
  const lvl = hlsInstance.levels?.[curIdx] || null;
  const lvlW = lvl?.width || 0;
  const lvlH = lvl?.height || 0;
  const targetH = classifyVideoTier(lvlW, lvlH);

  const maxLvlTier = Array.isArray(hlsInstance.levels)
    ? hlsInstance.levels.reduce((mx, l) => Math.max(mx, classifyVideoTier(l?.width, l?.height)), 0)
    : 0;

  const matchesTarget = decodedW > 0 && targetH > 0 && decodedTierH >= targetH;

  if (isAuto) {
    const shownTier = decodedTierH > 0 ? decodedTierH : targetH;
    el.textContent = shownTier > 0 ? `Auto (${shownTier}p)` : 'Auto HD';
  } else if (targetH > 0) {
    if (decodedW === 0 || (isManualLocked && decodedTierH === targetH) || (!isManualLocked && matchesTarget)) {
      el.textContent = `${targetH}p`;
    } else if (decodedTierH > 0 && decodedTierH !== targetH) {
      el.textContent = `${targetH}p (${decodedTierH}p)`;
    } else {
      el.textContent = `${targetH}p`;
    }
  } else {
    el.textContent = decodedTierH > 0 ? `${decodedTierH}p` : 'Auto HD';
  }

  // Always keep active server pill honest when upstream falsely labeled 360p/480p/540p/720p as 1080p
  if (curSrv && srvLabel) {
    const claimed1080 = /1080p|4k|uhd/i.test(String(curSrv.quality || ''));
    const maxIsUnder1080 = maxLvlTier > 0 && maxLvlTier < 1000;
    const lockedAndUnder1080 = isManualLocked && decodedW > 0 && decodedTierH > 0 && decodedTierH < 1000 && matchesTarget;
    if (claimed1080 && (maxIsUnder1080 || lockedAndUnder1080 || ((hlsInstance.levels?.length || 0) <= 1 && decodedTierH > 0 && decodedTierH < 1000))) {
      const honestTier = decodedTierH > 0 ? decodedTierH : maxLvlTier;
      srvLabel.textContent = `${curSrv.provider} • ${honestTier}p (Asli)`;
    } else if (decodedTierH >= 1000 || (isManualLocked && targetH >= 1000 && decodedW === 0)) {
      srvLabel.textContent = `${curSrv.provider} • ${curSrv.quality || '1080p'}`;
    }
  }

  if (metaEl) {
    const pixelInfo = decodedW > 0 ? `${decodedW}×${decodedH}` : 'Menunggu frame...';
    const mbpsInfo = lvl?.bitrate ? ` · ${(lvl.bitrate / 1000000).toFixed(1)} Mbps` : '';
    const stateTag = (decodedW > 0 && isManualLocked && targetH > 0 && decodedTierH !== targetH)
      ? ` · Beralih ke ${targetH}p`
      : '';
    metaEl.textContent = `Aktual: ${pixelInfo}${mbpsInfo}${stateTag}`;
  }

  if (pendingManualQualityLabel && matchesTarget) {
    const pKey = `${decodedW}x${decodedH}_${targetH}`;
    if (fromResize || pKey !== lastVerifiedPixelKey) {
      lastVerifiedPixelKey = pKey;
      showToast(`Resolusi aktif terverifikasi: ${decodedW}×${decodedH}`);
    }
    pendingManualQualityLabel = '';
  }
}

const HLS_AUDIO_ALIAS_MAP = {
  en: ['english', 'anglais', 'ang', 'eng', 'en', 'us', 'uk', 'ingles', 'inglese'],
  ja: ['japanese', 'japonais', 'jap', 'jpn', 'ja', 'nihongo', '日本語'],
  ko: ['korean', 'coreen', 'cor', 'kor', 'ko', 'hangul', '한국어', '조선말'],
  zh: ['chinese', 'chinois', 'mandarin', 'cantonese', 'zho', 'chi', 'zh', 'cmn', 'yue', '中文', '普通话', '國語'],
  es: ['spanish', 'espagnol', 'espanol', 'spa', 'es', 'castellano', 'latino'],
  fr: ['french', 'francais', 'fra', 'fre', 'fr', 'vff', 'vfq', 'truefrench', 'vf'],
  de: ['german', 'allemand', 'deutsch', 'deu', 'ger', 'de'],
  it: ['italian', 'italien', 'italiano', 'ita', 'it'],
  pt: ['portuguese', 'portugais', 'portugues', 'por', 'pt', 'brasil', 'brasileiro'],
  ru: ['russian', 'russe', 'rus', 'ru', 'русский'],
  th: ['thai', 'thailandais', 'tha', 'th', 'ไทย'],
  hi: ['hindi', 'hin', 'hi', 'हिन्दी'],
  id: ['indonesian', 'indonesien', 'indonesia', 'ind', 'id', 'bahasa'],
  vi: ['vietnamese', 'vietnamien', 'vie', 'vi'],
  tr: ['turkish', 'turc', 'turkce', 'tur', 'tr'],
  ar: ['arabic', 'arabe', 'ara', 'ar'],
  nl: ['dutch', 'neerlandais', 'nederlands', 'nld', 'dut', 'nl'],
  pl: ['polish', 'polonais', 'polski', 'pol', 'pl'],
  sv: ['swedish', 'suedois', 'svenska', 'swe', 'sv'],
  da: ['danish', 'danois', 'dansk', 'dan', 'da'],
  no: ['norwegian', 'norvegien', 'norsk', 'nor', 'no']
};

function normAudioLabel(txt) {
  return String(txt || '')
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase();
}

function pickOriginalHlsAudioTrackIndex(tracks, origIso) {
  if (!Array.isArray(tracks) || tracks.length <= 1) return -1;
  const iso = String(origIso || '').toLowerCase().trim();
  const aliases = HLS_AUDIO_ALIAS_MAP[iso] || (iso ? [iso] : []);
  const voTokens = ['original', 'orig', 'vo', 'vost', 'native', 'natif'];
  const nonOrigDubRe = /\b(vf|vff|vfq|truefrench|francais|french|dub|dubbed|vf2|hindi|tamil|latino|castellano)\b/i;

  const scored = tracks.map((t, idx) => {
    const rawLang = String(t.lang || '').trim();
    const rawName = String(t.name || '').trim();
    const norm = normAudioLabel(`${rawLang} ${rawName}`);
    const words = norm.split(/[^a-z0-9\u3000-\u9fff\uac00-\ud7af\u0e00-\u0e7f\u0400-\u04ff\u0900-\u097f]+/).filter(Boolean);

    const langCodePrefix = iso && rawLang.toLowerCase().split(/[-_]/)[0] === iso;
    const aliasHit = aliases.some((a) => {
      const na = normAudioLabel(a);
      if (/^[a-z0-9]+$/.test(na)) return words.includes(na);
      return rawLang.toLowerCase().includes(a) || rawName.toLowerCase().includes(a);
    });
    const isExplicitDubForOtherLang = iso !== 'fr' && nonOrigDubRe.test(norm);
    const voHit = !isExplicitDubForOtherLang && voTokens.some(v => words.includes(v));
    const matchesOrig = Boolean(langCodePrefix || aliasHit || voHit);

    return {
      idx,
      matchesOrig: matchesOrig ? 1 : 0,
      isDub: isExplicitDubForOtherLang ? 1 : 0,
      bitrate: t.bitrate || 0,
      isDef: t.default ? 1 : 0
    };
  });

  scored.sort((a, b) =>
    (b.matchesOrig - a.matchesOrig) ||
    (a.isDub - b.isDub) ||
    (b.bitrate - a.bitrate) ||
    (b.isDef - a.isDef)
  );
  if (scored[0].matchesOrig === 1) return scored[0].idx;
  const nonDub = scored.find(s => s.isDub === 0);
  return nonDub ? nonDub.idx : -1;
}

function enforceOriginalHlsAudioTrack() {
  if (!hlsInstance || !Array.isArray(hlsInstance.audioTracks) || hlsInstance.audioTracks.length <= 1) return;
  if (hlsAudioManualPick) return;
  const bestIdx = pickOriginalHlsAudioTrackIndex(hlsInstance.audioTracks, activeMediaOrigLang);
  if (bestIdx >= 0 && hlsInstance.audioTrack !== bestIdx) {
    hlsInstance.audioTrack = bestIdx;
    hlsAudioAutoPicked = true;
  }
}

function renderHlsAudioMenu() {
  const box = document.getElementById('playerAudioMenuBox');
  const sec = document.getElementById('playerAudioTracksSection');
  const list = document.getElementById('playerAudioListContainer');
  if (box) box.style.display = 'block';
  renderAudioDspMenu();

  if (!list || !hlsInstance || !hlsInstance.audioTracks || hlsInstance.audioTracks.length <= 1) {
    if (sec) sec.style.display = 'none';
    applyAudioSettings();
    return;
  }

  enforceOriginalHlsAudioTrack();

  if (sec) sec.style.display = 'block';
  list.innerHTML = '';
  applyAudioSettings();

  const esc = typeof escapeHtml === 'function' ? escapeHtml : (val) => String(val || '');
  hlsInstance.audioTracks.forEach((trk, idx) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    const isAct = idx === hlsInstance.audioTrack;
    btn.className = `menu-dropdown-item ${isAct ? 'active' : ''}`;
    btn.innerHTML = `
      <div class="srv-item-info">
        <div class="srv-item-title">${esc(trk.name || trk.lang || `Audio ${idx + 1}`)}</div>
        <div class="srv-item-meta"><span class="srv-quality-tag">${esc((trk.lang || 'AUDIO').toUpperCase())}</span></div>
      </div>
      <span class="sub-check-indicator">${isAct ? '&#10003;' : ''}</span>
    `;
    btn.onclick = (e) => {
      if (e) { e.preventDefault(); e.stopPropagation(); }
      hlsAudioManualPick = true;
      hlsAudioAutoPicked = true;
      hlsInstance.audioTrack = idx;
      acousticWindowCache = { url: '', audioUrl: '', mediaPl: null, wins: null, totalDur: 0 };
      acousticLockedStreamSig = '';
      acousticLockedSubKey = '';
      acousticLiveRing = [];
      acousticLastLiveSolveAt = 0;
      acousticLastSeekCheckT = -999;
      closeAllPlayerMenus();
      renderHlsAudioMenu();
      if (subtitleEnabled && !userManualSubSync && Array.isArray(currentSubtitleRawCues) && currentSubtitleRawCues.length >= 20 && typeof scheduleAcousticSync === 'function') {
        scheduleAcousticSync({ force: true });
      }
    };
    list.appendChild(btn);
  });
}

function switchServer(idx) {
  if (streamServers[idx]) {
    const v = getVideoEl();
    if (v && Number.isFinite(v.currentTime) && v.currentTime > 3 && (!Number.isFinite(v.duration) || v.duration <= 30 || v.currentTime < v.duration - 10)) {
      pendingSourceSwitchResumeSec = v.currentTime;
      saveResumeSeconds(false);
    }
    failedServerIndices.delete(idx);
    startSmartStream(idx, true);
  }
}

function togglePlayPause() {
  const v = getVideoEl();
  if (!v) return;
  if (v.paused || v.ended) {
    v.play().catch(() => {});
    showCenterFlash('<svg viewBox="0 0 24 24" fill="currentColor" width="28" height="28"><polygon points="6 4 20 12 6 20 6 4"></polygon></svg>');
  } else {
    v.pause();
    showCenterFlash('<svg viewBox="0 0 24 24" fill="currentColor" width="28" height="28"><rect x="6" y="4" width="4" height="16"></rect><rect x="14" y="4" width="4" height="16"></rect></svg>');
  }
  window.wakeControls();
}

function seekRelative(deltaSec) {
  const v = getVideoEl();
  if (!v || !Number.isFinite(v.duration)) return;
  v.currentTime = Math.max(0, Math.min(v.duration, v.currentTime + deltaSec));
  showCenterFlash(deltaSec > 0 ? `+${deltaSec}s` : `${deltaSec}s`);
  updateSubtitleDisplay(v.currentTime);
  window.wakeControls();
}

function toggleMutePlayer() {
  const v = getVideoEl();
  if (!v) return;
  v.muted = !v.muted;
  updateVolumeUI();
  window.wakeControls();
}

function setPlayerVolume(val) {
  const v = getVideoEl();
  if (!v) return;
  const vol = Math.min(1, Math.max(0, parseFloat(val)));
  v.volume = vol;
  if (vol > 0 && v.muted) v.muted = false;
  localStorage.setItem('enigma_pref_volume', String(vol));
  updateVolumeUI();
}

function updateVolumeUI() {
  const v = getVideoEl();
  if (!v) return;
  const muted = v.muted || v.volume === 0;
  const on = document.getElementById('iconVolOn');
  const off = document.getElementById('iconVolOff');
  if (on) on.style.display = muted ? 'none' : 'block';
  if (off) off.style.display = muted ? 'block' : 'none';
  const slider = document.getElementById('playerVolumeSlider');
  if (slider) slider.value = muted ? 0 : v.volume;
}

function togglePictureInPicture() {
  const v = getVideoEl();
  if (!v) return;
  if (!document.pictureInPictureEnabled || typeof v.requestPictureInPicture !== 'function') {
    showToast('Picture-in-Picture tidak didukung pada perangkat ini.');
    return;
  }
  if (document.pictureInPictureElement) {
    document.exitPictureInPicture().catch(() => {});
  } else {
    v.requestPictureInPicture().catch(() => {
      showToast('Putar video terlebih dahulu untuk mode PiP.');
    });
  }
}

function cyclePlaybackSpeed() {
  speedIdx = (speedIdx + 1) % playbackSpeeds.length;
  const rate = playbackSpeeds[speedIdx];
  const v = getVideoEl();
  if (v) v.playbackRate = rate;
  const btn = document.getElementById('btnPlaybackSpeed');
  if (btn) btn.textContent = `${rate}x`;
  showToast(`Kecepatan putar: ${rate}x`);
}

function executeSkipSegment() {
  const v = getVideoEl();
  if (!v) return;
  const t = v.currentTime;
  if (activeSkipIntro && t >= activeSkipIntro.start && t < activeSkipIntro.end) {
    v.currentTime = activeSkipIntro.end;
    showToast('Intro dilewati');
  } else if (activeSkipOutro && t >= activeSkipOutro.start && t < activeSkipOutro.end) {
    v.currentTime = activeSkipOutro.end;
  }
  const btn = document.getElementById('btnSkipIntro');
  if (btn) btn.style.display = 'none';
}

function updateProgressAndSkipUI(forceBar = false) {
  const v = getVideoEl();
  if (!v || !isPlayerOpen) return;
  const cur = v.currentTime || 0;
  const dur = Number.isFinite(v.duration) ? v.duration : 0;
  if (dur > 60) checkAndHandleMovieCompletion(cur, dur);
  const force = forceBar === true;
  const pv = document.getElementById('netflixPlayerView');
  const hudVisible = force || isScrubbing || !(pv && pv.classList.contains('hud-hidden'));

  if (hudVisible) {
    if (!isScrubbing && dur > 0) {
      const pctStr = `${Math.min(100, (cur / dur) * 100).toFixed(2)}%`;
      if (lastRenderedProgressPct !== pctStr) {
        const fill = document.getElementById('playerProgressFill');
        if (fill) fill.style.width = pctStr;
        lastRenderedProgressPct = pctStr;
      }

      if (v.buffered && v.buffered.length > 0) {
        const bufEnd = v.buffered.end(v.buffered.length - 1);
        const bufStr = `${Math.min(100, (bufEnd / dur) * 100).toFixed(2)}%`;
        if (lastRenderedBufferPct !== bufStr) {
          const bufEl = document.getElementById('playerBufferFill');
          if (bufEl) bufEl.style.width = bufStr;
          lastRenderedBufferPct = bufStr;
        }
      }
    }

    const timeText = `${formatDuration(cur)} / ${formatDuration(dur)}`;
    if (lastRenderedTimeText !== timeText) {
      const timeEl = document.getElementById('playerTimeDisplay');
      if (timeEl) timeEl.textContent = timeText;
      lastRenderedTimeText = timeText;
    }
  }

  // Skip Intro / Outro Pill (+ Optional Auto-Skip Intro setting)
  const skipBtn = document.getElementById('btnSkipIntro');
  if (skipBtn) {
    if (activeSkipIntro && cur >= activeSkipIntro.start && cur < activeSkipIntro.end - 1) {
      const epKey = `${activeMedia?.id}_${currentSeason}_${currentEpisode}`;
      if (getPref('autoSkipIntro') === '1' && lastAutoSkippedIntroEp !== epKey) {
        lastAutoSkippedIntroEp = epKey;
        v.currentTime = activeSkipIntro.end;
        showToast('Intro dilewati otomatis');
        return;
      }
      skipBtn.querySelector('span').textContent = 'Lewati Intro';
      skipBtn.style.display = 'inline-flex';
    } else if (activeSkipOutro && cur >= activeSkipOutro.start && cur < activeSkipOutro.end - 1) {
      skipBtn.querySelector('span').textContent = 'Lewati Outro';
      skipBtn.style.display = 'inline-flex';
    } else {
      skipBtn.style.display = 'none';
    }
  }

  // Up Next Auto-Play Countdown in final 12 seconds (requires actual playback of at least 30s)
  if (getPref('autoNextEp') !== '0' && cur > 30 && dur > 60 && dur - cur <= 12 && hasNextEpisode() && !nextUpDismissed && !nextUpInterval) {
    triggerNextUpCountdown(Math.min(10, Math.max(3, Math.ceil(dur - cur))));
  }
}

function triggerNextUpCountdown(startSec = 5) {
  const card = document.getElementById('playerNextUpCard');
  const cdEl = document.getElementById('nextUpCountdown');
  const titleEl = document.getElementById('nextUpTitle');
  if (!card || !hasNextEpisode()) return;

  const nextNum = currentEpisode + 1;
  const epObj = Array.isArray(currentEpisodesData) ? currentEpisodesData.find(e => e.episode_number === nextNum) : null;
  if (titleEl) titleEl.textContent = epObj ? `Eps ${nextNum}: ${epObj.name}` : `Episode ${nextNum}`;

  let secLeft = startSec;
  if (cdEl) cdEl.textContent = String(secLeft);
  card.style.display = 'flex';

  clearInterval(nextUpInterval);
  nextUpInterval = setInterval(() => {
    const v = getVideoEl();
    if (!isPlayerOpen || !v) {
      clearInterval(nextUpInterval);
      nextUpInterval = null;
      return;
    }
    if (Number.isFinite(v.duration) && v.duration > 0 && (v.duration - (v.currentTime || 0)) > 18) {
      clearInterval(nextUpInterval);
      nextUpInterval = null;
      card.style.display = 'none';
      return;
    }
    if (v.paused) return;
    secLeft--;
    if (cdEl) cdEl.textContent = String(Math.max(0, secLeft));
    if (secLeft <= 0) {
      clearInterval(nextUpInterval);
      nextUpInterval = null;
      playNextUpNow();
    }
  }, 1000);
}

function playNextUpNow() {
  clearInterval(nextUpInterval);
  nextUpInterval = null;
  const card = document.getElementById('playerNextUpCard');
  if (card) card.style.display = 'none';
  nextEpisode();
}

function cancelNextUp() {
  nextUpDismissed = true;
  clearInterval(nextUpInterval);
  nextUpInterval = null;
  const card = document.getElementById('playerNextUpCard');
  if (card) card.style.display = 'none';
}

function bindVideoEventsOnce() {
  if (videoEventsBound) return;
  const v = getVideoEl();
  if (!v) return;
  videoEventsBound = true;

  let clickTimeout = null;
  v.addEventListener('click', (e) => {
    e.stopPropagation();
    closeAllPlayerMenus();
    clearTimeout(clickTimeout);
    clickTimeout = setTimeout(() => togglePlayPause(), 200);
  });
  v.addEventListener('dblclick', (e) => {
    e.stopPropagation();
    clearTimeout(clickTimeout);
    toggleFullscreenPlayer();
  });

  v.addEventListener('loadedmetadata', () => {
    applyDesktopVideoAspectLayout();
    updateActiveResLabel();
    updatePlayerStatsHud();
    updateSubtitleDisplay(v.currentTime);
  });

  v.addEventListener('loadeddata', () => {
    updateSubtitleDisplay(v.currentTime);
  });

  v.addEventListener('play', () => {
    if (enigmaAudioCtx && enigmaAudioCtx.state === 'suspended') {
      enigmaAudioCtx.resume().catch(() => {});
    }
    updateSubtitleDisplay(v.currentTime);
    startSubtitleSyncLoop();
  });

  v.addEventListener('playing', () => {
    clearTimeout(streamWatchdogTimer);
    hidePlayerLoader();
    stallSeconds = 0;
    lastPlayCheckTime = v.currentTime || 0;
    initEnigmaAudioEngine();
    if (enigmaAudioCtx && enigmaAudioCtx.state === 'suspended') {
      enigmaAudioCtx.resume().catch(() => {});
    }
    applyAudioSettings();
    applyDesktopVideoAspectLayout();
    updateActiveResLabel();
    updatePlayerStatsHud();
    const pIcon = document.getElementById('iconPlay');
    const paIcon = document.getElementById('iconPause');
    if (pIcon) pIcon.style.display = 'none';
    if (paIcon) paIcon.style.display = 'block';
    if (typeof resetSubtitleRenderCache === 'function') resetSubtitleRenderCache();
    updateSubtitleDisplay(v.currentTime);
    startSubtitleSyncLoop();
    startPlaybackFreezeMonitor();
    clearInterval(resumeSaveTimer);
    resumeSaveTimer = setInterval(() => saveResumeSeconds(false), 5000);
    clearTimeout(autoSubWatchdogTimer);
    const watchdogSrv = streamServers[currentServerIndex];
    if (isPlayerOpen && !isTearingDown && subtitleEnabled && (getPref('subPriority') || 'smart') !== 'off' && watchdogSrv?.audioBadge !== 'Sub Indo Hardsub') {
      autoSubWatchdogTimer = setTimeout(() => {
        autoSubWatchdogTimer = null;
        if (!isPlayerOpen || isTearingDown || !subtitleEnabled) return;
        if ((getPref('subPriority') || 'smart') === 'off') return;
        const srvNow = streamServers[currentServerIndex];
        if (srvNow?.audioBadge === 'Sub Indo Hardsub') return;
        if ((!currentSubtitleCues || currentSubtitleCues.length === 0) && autoSubInFlightSeq === 0 && autoSubRetryCount < 1) {
          autoSubRetryCount++;
          autoLoadIndonesianSubtitle({ isRetry: true });
        }
      }, 2500);
    }
    window.wakeControls();
  });

  v.addEventListener('canplay', () => {
    clearTimeout(streamWatchdogTimer);
    hidePlayerLoader();
    updateSubtitleDisplay(v.currentTime);
  });

  v.addEventListener('resize', () => {
    applyDesktopVideoAspectLayout();
    updateActiveResLabel(true);
    updatePlayerStatsHud();
  });

  if (!globalAspectEventsBound) {
    globalAspectEventsBound = true;
    const relayout = () => {
      if (!isPlayerOpen) return;
      requestAnimationFrame(() => applyDesktopVideoAspectLayout());
      setTimeout(() => { if (isPlayerOpen) applyDesktopVideoAspectLayout(); }, 80);
    };
    window.addEventListener('resize', relayout);
    document.addEventListener('fullscreenchange', relayout);
  }

  v.addEventListener('pause', () => {
    clearInterval(playbackMonitorTimer);
    playbackMonitorTimer = null;
    clearInterval(subtitleRafId);
    subtitleRafId = null;
    clearInterval(acousticLiveTimer);
    acousticLiveTimer = null;
    if (enigmaAudioCtx && enigmaAudioCtx.state === 'running') {
      enigmaAudioCtx.suspend().catch(() => {});
    }
    const pIcon = document.getElementById('iconPlay');
    const paIcon = document.getElementById('iconPause');
    if (pIcon) pIcon.style.display = 'block';
    if (paIcon) paIcon.style.display = 'none';
    if (isPlayerOpen && !isTearingDown) saveResumeSeconds(false);
    window.wakeControls();
  });

  v.addEventListener('timeupdate', () => {
    updateProgressAndSkipUI();
    updateSubtitleDisplay(v.currentTime);
  });

  v.addEventListener('seeked', () => {
    resetSubtitleRenderCache();
    updateSubtitleDisplay(v.currentTime);
    if (Number.isFinite(v.duration) && v.duration > 60) {
      checkAndHandleMovieCompletion(v.currentTime, v.duration);
    }
    if (!v.paused && !v.ended) startSubtitleSyncLoop();
    acousticLiveRing = [];
    acousticLastLiveSolveAt = 0;
    clearTimeout(acousticSeekTimer);
    if (!isPlayerOpen || isTearingDown || !subtitleEnabled || userManualSubSync) return;
    if (!Array.isArray(currentSubtitleCues) || currentSubtitleCues.length < 20) return;
    const seekT = v.currentTime || 0;
    if (Math.abs(seekT - acousticLastSeekCheckT) < 8) return;
    acousticSeekTimer = setTimeout(() => {
      if (typeof verifyLocalAcousticAtTime === 'function') {
        verifyLocalAcousticAtTime(getVideoEl()?.currentTime || seekT);
      }
    }, 650);
  });

  v.addEventListener('progress', updateProgressAndSkipUI);

  v.addEventListener('ended', () => {
    clearInterval(playbackMonitorTimer);
    playbackMonitorTimer = null;
    clearInterval(subtitleRafId);
    subtitleRafId = null;
    clearInterval(acousticLiveTimer);
    acousticLiveTimer = null;
    if (!isPlayerOpen || isTearingDown) return;
    const dur = v.duration || 0;
    const cur = v.currentTime || 0;
    checkAndHandleMovieCompletion(cur, dur, true);
    saveResumeSeconds(true);
    if (Number.isFinite(dur) && dur > 90 && cur > 25 && getPref('autoNextEp') !== '0' && hasNextEpisode() && !nextUpDismissed && !nextUpInterval) {
      triggerNextUpCountdown(5);
    }
  });

  v.addEventListener('error', async () => {
    if (!isPlayerOpen || isTearingDown || !v.getAttribute('src')) return;
    if (hlsInstance) return; // hls.js manages recoverable HLS errors via Hls.Events.ERROR
    const curSrv = streamServers[currentServerIndex];
    const errCode = v.error?.code || 0;
    // Retry transient network/502 error on active P2P swarm instead of skipping prematurely
    if (curSrv?.isP2P && errCode !== 3 && errCode !== 4 && (v._p2pRetries || 0) < 2) {
      let hash = '';
      try { hash = new URL(curSrv.url, window.location.origin).searchParams.get('hash') || ''; } catch {}
      const st = hash
        ? await fetch(`/api/torrent/status?hash=${encodeURIComponent(hash)}`).then(r => r.ok ? r.json() : null).catch(() => null)
        : null;
      if (isPlayerOpen && !isTearingDown && streamServers[currentServerIndex] === curSrv && (!st || st.ready || st.peers > 0 || st.downloaded > 0)) {
        v._p2pRetries = (v._p2pRetries || 0) + 1;
        setTimeout(() => {
          const curEl = getVideoEl();
          if (!isPlayerOpen || isTearingDown || !curEl || streamServers[currentServerIndex] !== curSrv) return;
          curEl.src = curSrv.url;
          curEl.load();
          curEl.play().catch(() => {});
        }, 1200);
        return;
      }
    }
    clearTimeout(streamWatchdogTimer);
    handleStreamFailure(currentServerIndex);
  });
}

function recoverPlaybackStall(v, aggressive = false) {
  if (!v || !isPlayerOpen || isTearingDown) return;
  const cur = v.currentTime || 0;
  try {
    if (v.buffered && v.buffered.length > 0) {
      for (let i = 0; i < v.buffered.length; i++) {
        const s = v.buffered.start(i);
        const e = v.buffered.end(i);
        if (s > cur + 0.04 && s - cur <= 3.0 && e > s + 0.1) {
          v.currentTime = s + 0.05;
          v.play().catch(() => {});
          return;
        }
      }
    }
  } catch {}

  if (hlsInstance) {
    if (aggressive && hlsRecoveryAttempts.media < 3) {
      hlsRecoveryAttempts.media++;
      try { hlsInstance.recoverMediaError(); } catch {}
    } else {
      try { hlsInstance.startLoad(cur); } catch {}
    }
    v.play().catch(() => {});
  } else {
    if (aggressive && Number.isFinite(v.duration) && cur + 0.1 < v.duration) {
      try { v.currentTime = cur + 0.08; } catch {}
    }
    v.play().catch(() => {});
  }
}

function startPlaybackFreezeMonitor() {
  clearInterval(playbackMonitorTimer);
  playbackMonitorTimer = setInterval(() => {
    const v = getVideoEl();
    if (!isPlayerOpen || isTearingDown || isScrubbing || !v || v.paused || v.ended) {
      stallSeconds = 0;
      return;
    }
    updatePlayerStatsHud();
    const cur = v.currentTime || 0;
    if (Math.abs(cur - lastPlayCheckTime) >= 0.05) {
      if (stallSeconds >= 3) hidePlayerLoader();
      lastPlayCheckTime = cur;
      stallSeconds = 0;
      return;
    }
    stallSeconds++;
    const maxFreezeSec = streamServers[currentServerIndex]?.isP2P ? 28 : 15;
    if (stallSeconds === 3) {
      showPlayerLoader(activeMedia?.title || 'ENIGMA', 'Menstabilkan buffering & paket jaringan...');
      recoverPlaybackStall(v, false);
    } else if (stallSeconds === 7) {
      recoverPlaybackStall(v, true);
    } else if (stallSeconds >= maxFreezeSec) {
      clearInterval(playbackMonitorTimer);
      playbackMonitorTimer = null;
      handleStreamFailure(currentServerIndex);
    }
  }, 1000);
}

function bindProgressBarOnce() {
  const wrap = document.getElementById('playerProgressWrap');
  const track = document.getElementById('playerProgressTrack');
  if (!wrap || !track || wrap.dataset.bound) return;
  wrap.dataset.bound = '1';

  let hoverPreviewVisible = false;
  let lastScrubSeekAt = 0;
  let pendingScrubTimeSec = -1;
  let scrubSeekTimer = null;

  const calcFrac = (clientX) => {
    const rect = track.getBoundingClientRect();
    return Math.min(1, Math.max(0, (clientX - rect.left) / Math.max(1, rect.width)));
  };

  const commitVideoSeek = (targetSec) => {
    const v = getVideoEl();
    if (!v || !Number.isFinite(v.duration) || v.duration <= 0) return;
    v.currentTime = Math.max(0, Math.min(v.duration, targetSec));
    updateSubtitleDisplay(v.currentTime);
    lastScrubSeekAt = Date.now();
    pendingScrubTimeSec = -1;
  };

  const showHoverPreview = (clientX) => {
    const v = getVideoEl();
    if (!v || !Number.isFinite(v.duration) || v.duration <= 0) return;
    const frac = calcFrac(clientX);
    const hoverEl = document.getElementById('playerHoverTime');
    if (hoverEl) {
      hoverEl.textContent = formatDuration(frac * v.duration);
      hoverEl.style.left = `${frac * 100}%`;
      if (!hoverPreviewVisible) {
        hoverEl.style.display = 'block';
        hoverPreviewVisible = true;
      }
    }
  };

  const hideHoverAndRestoreBar = () => {
    if (hoverPreviewVisible && !isScrubbing) {
      const hoverEl = document.getElementById('playerHoverTime');
      if (hoverEl) hoverEl.style.display = 'none';
      hoverPreviewVisible = false;
    }
    if (!isScrubbing) updateProgressAndSkipUI();
  };

  const applyScrub = (clientX, immediateSeek = false) => {
    const v = getVideoEl();
    if (!v || !Number.isFinite(v.duration) || v.duration <= 0) return;
    const frac = calcFrac(clientX);
    const targetSec = frac * v.duration;
    const pctStr = `${(frac * 100).toFixed(2)}%`;
    const fill = document.getElementById('playerProgressFill');
    if (fill) fill.style.width = pctStr;
    lastRenderedProgressPct = pctStr;
    const timeText = `${formatDuration(targetSec)} / ${formatDuration(v.duration)}`;
    const timeEl = document.getElementById('playerTimeDisplay');
    if (timeEl) {
      timeEl.textContent = timeText;
      lastRenderedTimeText = timeText;
    }
    const hoverEl = document.getElementById('playerHoverTime');
    if (hoverEl) {
      hoverEl.textContent = formatDuration(targetSec);
      hoverEl.style.left = `${frac * 100}%`;
      if (!hoverPreviewVisible) {
        hoverEl.style.display = 'block';
        hoverPreviewVisible = true;
      }
    }
    updateSubtitleDisplay(targetSec);
    const now = Date.now();
    if (immediateSeek || (now - lastScrubSeekAt >= 180)) {
      clearTimeout(scrubSeekTimer);
      scrubSeekTimer = null;
      commitVideoSeek(targetSec);
    } else {
      pendingScrubTimeSec = targetSec;
      if (!scrubSeekTimer) {
        scrubSeekTimer = setTimeout(() => {
          scrubSeekTimer = null;
          if (pendingScrubTimeSec >= 0) commitVideoSeek(pendingScrubTimeSec);
        }, Math.max(20, 180 - (now - lastScrubSeekAt)));
      }
    }
  };

  wrap.addEventListener('mousemove', (e) => {
    if (!isScrubbing) showHoverPreview(e.clientX);
  });

  wrap.addEventListener('mouseleave', hideHoverAndRestoreBar);
  wrap.addEventListener('pointerleave', hideHoverAndRestoreBar);

  wrap.addEventListener('mousedown', (e) => {
    e.stopPropagation();
    isScrubbing = true;
    applyScrub(e.clientX, true);
  });

  window.addEventListener('mousemove', (e) => {
    if (isScrubbing) {
      if ((e.buttons & 1) === 0) {
        isScrubbing = false;
        clearTimeout(scrubSeekTimer);
        scrubSeekTimer = null;
        if (pendingScrubTimeSec >= 0) commitVideoSeek(pendingScrubTimeSec);
        hideHoverAndRestoreBar();
        return;
      }
      applyScrub(e.clientX, false);
    } else if (hoverPreviewVisible && isPlayerOpen) {
      if (!(e.target && e.target.closest && e.target.closest('#playerProgressWrap'))) {
        hideHoverAndRestoreBar();
      }
    }
  });

  const endScrub = () => {
    if (isScrubbing) {
      isScrubbing = false;
      clearTimeout(scrubSeekTimer);
      scrubSeekTimer = null;
      if (pendingScrubTimeSec >= 0) commitVideoSeek(pendingScrubTimeSec);
      hideHoverAndRestoreBar();
    }
  };
  window.addEventListener('mouseup', endScrub);
  window.addEventListener('blur', () => {
    isScrubbing = false;
    clearTimeout(scrubSeekTimer);
    scrubSeekTimer = null;
    pendingScrubTimeSec = -1;
    hideHoverAndRestoreBar();
  });
}

function startSubtitleSyncLoop() {
  clearInterval(subtitleRafId);
  subtitleRafId = setInterval(() => {
    const v = getVideoEl();
    if (!isPlayerOpen || !v || v.paused || v.ended) {
      clearInterval(subtitleRafId);
      subtitleRafId = null;
      return;
    }
    updateSubtitleDisplay(v.currentTime);
  }, 120);
}

function syncSubtitleMenuState(mode = '') {
  const toggleBtn = document.getElementById('btnSubToggle');
  if (toggleBtn) {
    toggleBtn.textContent = subtitleEnabled ? 'Matikan Subtitle' : 'Nyalakan Subtitle';
  }
  if (mode && mode !== 'off') {
    currentSubtitleSource = mode;
  } else if (mode === 'off' && !currentSubtitleUrl) {
    currentSubtitleSource = 'off';
  }

  let effectiveMode = (!subtitleEnabled || mode === 'off')
    ? 'off'
    : (mode || (currentSubtitleSource && currentSubtitleSource !== 'off' ? currentSubtitleSource : ''));
  if (!effectiveMode && subtitleEnabled && currentSubtitleUrl) {
    if (providerSubtitles.some(s => s && s.url === currentSubtitleUrl)) {
      const activeText = (document.getElementById('playerActiveSubName')?.textContent || '').toLowerCase();
      effectiveMode = activeText.includes('(vtt)') ? 'id' : 'provider';
    } else {
      const activeText = (document.getElementById('playerActiveSubName')?.textContent || '').toLowerCase();
      if (activeText.includes('(auto)')) effectiveMode = 'id-auto';
      else if (activeText.includes('indo')) effectiveMode = 'id';
      else if (activeText.includes('eng')) effectiveMode = 'en';
      else effectiveMode = 'custom';
    }
  }

  const isOff = !subtitleEnabled || effectiveMode === 'off';
  const isProvider = !isOff && effectiveMode === 'provider';
  const isProvTr = !isOff && effectiveMode === 'provider-tr';
  const isAuto = !isOff && !isProvider && !isProvTr && effectiveMode === 'id-auto';
  const isId = !isOff && !isProvider && !isProvTr && !isAuto && effectiveMode === 'id';
  const isEn = !isOff && !isProvider && !isProvTr && !isAuto && !isId && effectiveMode === 'en';

  if (!isProvider) {
    document.querySelectorAll('#playerProviderSubsContainer .menu-dropdown-item').forEach(el => {
      el.classList.remove('active');
      const chk = el.querySelector('.sub-check-indicator');
      if (chk) chk.innerHTML = '';
    });
  }

  const setOptCheck = (id, active) => {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.toggle('active', Boolean(active));
    const chk = el.querySelector('.sub-check-indicator');
    if (chk) chk.innerHTML = active ? '&#10003;' : '';
  };
  setOptCheck('subOptIndo', isId);
  setOptCheck('subOptIndoAuto', isAuto);
  setOptCheck('subOptEng', isEn);
  setOptCheck('subOptOff', isOff);
  setOptCheck('btnForceTranslateProv', isProvTr);
}

function setActiveSubtitleCues(cues, rawCues = null) {
  const clean = Array.isArray(cues)
    ? cues
        .filter(c => c && Number.isFinite(c.start) && Number.isFinite(c.end) && c.end > c.start && c.text)
        .map(c => ({ start: c.start, end: c.end, text: c.text }))
        .sort((a, b) => (a.start - b.start) || (a.end - b.end))
    : [];
  currentSubtitleCues = clean;
  if (rawCues !== false) {
    currentSubtitleRawCues = (Array.isArray(rawCues) && rawCues.length)
      ? rawCues.filter(c => c && Number.isFinite(c.start) && Number.isFinite(c.end) && c.end > c.start && c.text)
               .map(c => ({ start: c.start, end: c.end, text: c.text }))
      : clean.map(c => ({ start: c.start, end: c.end, text: c.text }));
  }
  const maxEnds = new Float64Array(clean.length);
  let curMax = -Infinity;
  for (let i = 0; i < clean.length; i++) {
    if (clean[i].end > curMax) curMax = clean[i].end;
    maxEnds[i] = curMax;
  }
  currentSubtitleMaxEnds = maxEnds;
  resetSubtitleRenderCache();
}

function updateSubtitleDisplay(time) {
  const cues = currentSubtitleCues;
  const enabledNow = Boolean(subtitleEnabled && cues && cues.length > 0);
  const rate = (typeof subtitleSyncRate === 'number' && Number.isFinite(subtitleSyncRate)) ? subtitleSyncRate : 1.0;
  const offset = subtitleSyncOffset || 0;
  const baseTime = Number.isFinite(time) ? time : (getVideoEl()?.currentTime || 0);
  const target = (baseTime * rate) + offset;

  if (!enabledNow) {
    if (
      subRenderCache.enabled === false &&
      subRenderCache.overlayDisp === 'none' &&
      subRenderCache.boxText === '' &&
      subRenderCache.boxDisp === ''
    ) {
      return;
    }
    const overlay = document.getElementById('playerSubtitleOverlay');
    const box = document.getElementById('subtitleTextBox');
    if (!overlay || !box) return;
    if (subRenderCache.boxText !== '') { box.textContent = ''; subRenderCache.boxText = ''; }
    if (subRenderCache.boxDisp !== '') { box.style.display = ''; subRenderCache.boxDisp = ''; }
    if (subRenderCache.overlayDisp !== 'none') { overlay.style.display = 'none'; subRenderCache.overlayDisp = 'none'; }
    subRenderCache.ref = cues;
    subRenderCache.enabled = false;
    subRenderCache.checkT = -1;
    subRenderCache.validUntil = -1;
    return;
  }

  if (
    subRenderCache.enabled === true &&
    subRenderCache.ref === cues &&
    subRenderCache.rate === rate &&
    subRenderCache.offset === offset &&
    target >= subRenderCache.checkT &&
    target < subRenderCache.validUntil
  ) {
    return;
  }

  const overlay = document.getElementById('playerSubtitleOverlay');
  const box = document.getElementById('subtitleTextBox');
  if (!overlay || !box) return;

  if (subRenderCache.overlayDisp !== 'flex') {
    overlay.style.display = 'flex';
    subRenderCache.overlayDisp = 'flex';
  }

  const n = cues.length;
  let lo = 0, hi = n - 1, ub = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (cues[mid].start <= target) {
      ub = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }

  const matches = [];
  let minActiveEnd = Infinity;
  for (let i = ub; i >= 0; i--) {
    if (currentSubtitleMaxEnds[i] < target) break;
    if (target <= cues[i].end) {
      matches.push(cues[i]);
      if (cues[i].end < minActiveEnd) minActiveEnd = cues[i].end;
    }
  }
  matches.reverse();

  let nextText = '';
  if (matches.length === 1) {
    nextText = String(matches[0].text || '').trim();
  } else if (matches.length > 1) {
    const seen = new Set();
    const cuesText = [];
    for (const m of matches) {
      const t = String(m.text || '').trim();
      const k = t.toLowerCase();
      if (t && !seen.has(k)) {
        seen.add(k);
        cuesText.push(t);
      }
    }
    const cappedCues = cuesText.length > 3 ? cuesText.slice(-3) : cuesText;
    const visualLines = cappedCues.join('\n').split(/\r?\n/).map(l => l.trim()).filter(Boolean);
    nextText = (visualLines.length > 4 ? visualLines.slice(-4) : visualLines).join('\n');
  }

  if (subRenderCache.boxText !== nextText) {
    box.textContent = nextText;
    subRenderCache.boxText = nextText;
  }
  const nextBoxDisp = nextText ? 'inline-block' : 'none';
  if (subRenderCache.boxDisp !== nextBoxDisp) {
    box.style.display = nextBoxDisp;
    subRenderCache.boxDisp = nextBoxDisp;
  }

  const nextCueStart = (ub + 1 < n) ? cues[ub + 1].start : Infinity;
  subRenderCache.ref = cues;
  subRenderCache.enabled = true;
  subRenderCache.rate = rate;
  subRenderCache.offset = offset;
  subRenderCache.checkT = target;
  subRenderCache.validUntil = Math.min(minActiveEnd + 0.0001, nextCueStart);
}

function bakeCueAlignment(cues, scale = 1.0, offset = 0.0, piecewiseSegments = null) {
  if (!Array.isArray(cues) || !cues.length) return [];
  const s = (Number.isFinite(scale) && scale > 0.9 && scale < 1.1) ? scale : 1.0;
  if (Array.isArray(piecewiseSegments) && piecewiseSegments.length >= 2) {
    const baked = [];
    for (let idx = 0; idx < cues.length; idx++) {
      const c = cues[idx];
      const mid = (c.start + c.end) * 0.5;
      let seg = piecewiseSegments[piecewiseSegments.length - 1];
      for (let i = 0; i < piecewiseSegments.length; i++) {
        if (mid <= piecewiseSegments[i].untilSec) { seg = piecewiseSegments[i]; break; }
      }
      const off = Number.isFinite(seg?.bakeOffset) ? seg.bakeOffset : 0.0;
      const sc = (Number.isFinite(seg?.bakeScale) && seg.bakeScale > 0.9 && seg.bakeScale < 1.1) ? seg.bakeScale : s;
      const rawStart = c.start * sc + off;
      const rawEnd = c.end * sc + off;
      // Drop cues whose shifted end falls at or before 0:00 so negative offsets never pile cues at t=0.
      if (!Number.isFinite(rawStart) || !Number.isFinite(rawEnd) || rawEnd <= 0.05) continue;
      const start = Math.max(0, rawStart);
      const end = Math.max(start + 0.05, rawEnd);
      baked.push({ start, end, text: c.text });
    }
    return baked;
  }
  const d = Number.isFinite(offset) ? offset : 0.0;
  if (Math.abs(s - 1.0) < 0.0005 && Math.abs(d) < 0.20) {
    return cues
      .filter(c => c && Number.isFinite(c.start) && Number.isFinite(c.end) && c.end > 0.05)
      .map(c => ({ start: Math.max(0, c.start), end: Math.max(Math.max(0, c.start) + 0.05, c.end), text: c.text }));
  }
  const baked = [];
  for (let idx = 0; idx < cues.length; idx++) {
    const c = cues[idx];
    const rawStart = c.start * s + d;
    const rawEnd = c.end * s + d;
    if (!Number.isFinite(rawStart) || !Number.isFinite(rawEnd) || rawEnd <= 0.05) continue;
    const start = Math.max(0, rawStart);
    const end = Math.max(start + 0.05, rawEnd);
    baked.push({ start, end, text: c.text });
  }
  return baked;
}

const CLIENT_ID_STOP_RE = /\b(aku|kamu|kau|kita|kami|tidak|tak|nggak|gak|yang|itu|ini|ada|bisa|sudah|udah|akan|untuk|dengan|apa|saya|dia|jangan|kalau|tapi|karena|harus|jadi|mau|lagi|dari|adalah|bukan|sangat|semua|saja|cuma|seperti|kenapa|siapa)\b/gi;
const CLIENT_EN_STOP_RE = /\b(the|and|you|that|this|with|have|what|your|from|they|was|were|are|for|not|but|his|her|she|there|been|would|could|should)\b/gi;
const CLIENT_MALAY_EXCLUSIVE_RE = /\b(awak|encik|puan|cikgu|kerana|selepas|sahaja|bercakap|hendak|macam\s+mana|macam\s+tu|macam\s+ni|takde|takkan|korang|diorang|depa|kat\s+sini|kat\s+situ|kat\s+mana|kat\s+dalam|kat\s+luar|pasal\s+apa|bila\s+awak|boleh\s+tak|kenapa\s+awak|apa\s+hal|terima\s+kasih\s+kerana|kerajaan|polis|hospital|pejabat|bilik|kereta|lapangan\s+terbang|seronok|risau|pening|beritahu\s+awak|jumpa\s+awak|tengok\s+ni|jangan\s+risau|betul\s+ke|agaknya|sebenarnya\s+awak|khabar|perkataan|pelajar|kolej|universiti|semester\s+akhir|emak|bapa|datuk)\b/gi;
const CLIENT_INDO_EXCLUSIVE_RE = /\b(kamu|anda|kalian|karena|setelah|saja|bicara|ngomong|ingin|nggak|enggak|gak|udah|banget|gimana|kenapa\s+kamu|terima\s+kasih\s+karena|pemerintah|polisi|rumah\s+sakit|kantor|kamar|mobil|bandara|senang|khawatir|pusing|bilang|lihat\s+ini|jangan\s+khawatir|beneran|memangnya|sebenarnya\s+kamu|kabar|mahasiswa|kampus|universitas|semester\s+terakhir|ayah|ibu|kakek)\b/gi;

function isGenuineIndonesianCues(cues) {
  if (!Array.isArray(cues) || cues.length < 5) return false;
  const maxSample = Math.min(180, cues.length);
  const step = Math.max(1, Math.floor(cues.length / maxSample));
  const parts = [];
  for (let i = 0; i < cues.length && parts.length < maxSample; i += step) {
    parts.push(cues[i]?.text || '');
  }
  const sample = parts.join(' ');
  const letters = (sample.match(/[a-zA-Z\u0400-\u04FF\u0600-\u06FF\u3040-\u9FFF\uAC00-\uD7AF]/g) || []).length;
  const nonLatin = (sample.match(/[\u0400-\u04FF\u0600-\u06FF\u3040-\u9FFF\uAC00-\uD7AF]/g) || []).length;
  if (letters > 20 && (nonLatin / letters) > 0.2) return false;

  const idHits = (sample.match(CLIENT_ID_STOP_RE) || []).length;
  const enHits = (sample.match(CLIENT_EN_STOP_RE) || []).length;
  if (enHits >= 8 && idHits <= 2) return false;
  if (cues.length >= 20 && idHits < 2) return false;

  const malayHits = (sample.match(CLIENT_MALAY_EXCLUSIVE_RE) || []).length;
  const indoExHits = (sample.match(CLIENT_INDO_EXCLUSIVE_RE) || []).length;
  if (
    (malayHits >= 3 && malayHits >= indoExHits) ||
    (malayHits >= 2 && indoExHits === 0) ||
    (malayHits >= 5 && malayHits > indoExHits * 0.75)
  ) {
    return false;
  }
  return true;
}

function resetLocalAcousticState(showAnalyzingBadge = false) {
  acousticLockedSubKey = '';
  acousticLocalAutoApplied = 0;
  acousticLastSeekCheckT = -999;
  clearTimeout(acousticSeekTimer);
  clearTimeout(acousticDeferTimer);
  acousticDeferTimer = null;
  acousticLastLiveSolveAt = 0;
  if (showAnalyzingBadge) {
    const srv = streamServers[currentServerIndex];
    setAcousticSyncState(
      canUseTier1HlsAudio(srv) ? 'analyzing' : 'listening',
      canUseTier1HlsAudio(srv) ? 'Menganalisis audio stream...' : 'Menunggu dialog stream...'
    );
    const v = getVideoEl();
    if (isPlayerOpen && v && !v.paused && !v.ended && typeof startLiveAcousticSampler === 'function') {
      startLiveAcousticSampler();
    }
  }
}

function configurePostMountAcousticSync(opts) {
  currentSubtitleIsSameProvider = Boolean(opts?.skipAutoAcousticSync);
  if (opts?.acousticLockState) {
    resetLocalAcousticState(false);
    setAcousticSyncState(opts.acousticLockState.status, opts.acousticLockState.text, opts.acousticLockState);
    acousticLockedStreamSig = opts.acousticStreamSig || getActiveStreamSig();
    acousticLockedSubKey = getActiveSubSyncKey();
  } else if (opts?.skipAutoAcousticSync) {
    resetLocalAcousticState(false);
    setAcousticSyncState('verified', opts?.skipAutoAcousticLabel || 'Sinkron Bawaan Server');
    acousticLockedStreamSig = opts?.acousticStreamSig || getActiveStreamSig();
    acousticLockedSubKey = getActiveSubSyncKey();
  } else if (opts?.skipTier1Retry) {
    acousticTier1Failed = true;
    resetLocalAcousticState(false);
    setAcousticSyncState('listening', 'Live Analisis Audio (Fallback)');
    if (typeof startLiveAcousticSampler === 'function') startLiveAcousticSampler();
  } else if (!userManualSubSync && (opts?.deferAcousticSyncMs || 0) > 0 && typeof scheduleAcousticSync === 'function') {
    resetLocalAcousticState(false);
    setAcousticSyncState('listening', 'Menunggu stabilisasi video...');
    const deferSeq = subtitleReqSeq;
    acousticDeferTimer = setTimeout(() => {
      acousticDeferTimer = null;
      if (isPlayerOpen && !isTearingDown && subtitleEnabled && !userManualSubSync && subtitleReqSeq === deferSeq && typeof scheduleAcousticSync === 'function') {
        resetLocalAcousticState(true);
        scheduleAcousticSync({ force: true });
      }
    }, opts.deferAcousticSyncMs);
  } else if (!userManualSubSync && typeof scheduleAcousticSync === 'function') {
    resetLocalAcousticState(true);
    scheduleAcousticSync({ force: true });
  } else {
    resetLocalAcousticState(false);
  }
}

async function applySubtitle(subUrl, subName, isIndo = false, isSilent = false, reqSeq = null, sourceType = '', opts = null) {
  try {
    let effSeq = reqSeq;
    if (!isSilent) {
      effSeq = ++subtitleReqSeq;
      currentSubIsManual = true;
      showToast(`Memuat subtitle: ${subName}...`);
    } else if (reqSeq !== null && reqSeq !== subtitleReqSeq) {
      return false;
    }

    let rawCues = null;
    if (opts && Array.isArray(opts.prefetchedCues) && opts.prefetchedCues.length > 0) {
      rawCues = opts.prefetchedCues;
    } else {
      const vttApi = subUrl.startsWith('/api/subtitles/') ? subUrl : `/api/subtitles/vtt?url=${encodeURIComponent(subUrl)}`;
      const res = await fetch(vttApi);
      if (!res.ok) throw new Error('Gagal mengunduh subtitle');
      const text = await res.text();
      if (!isPlayerOpen || (effSeq !== null && effSeq !== subtitleReqSeq)) return false;
      rawCues = parseSubtitlesClient(text);
    }

    if (!rawCues || !rawCues.length) {
      if (!isSilent) showToast('Format subtitle tidak memiliki dialog valid.');
      return false;
    }

    if (isIndo && !currentSubIsManual && !opts?.skipLangVerify && !isGenuineIndonesianCues(rawCues)) {
      return false;
    }

    const hasSavedManual = typeof hasSavedSubSyncEntry === 'function' && hasSavedSubSyncEntry(subUrl);
    const bakedCues = !hasSavedManual
      ? bakeCueAlignment(rawCues, opts?.autoScale || 1.0, opts?.autoOffset || 0.0, opts?.piecewiseSegments || null)
      : rawCues.map(c => ({ start: c.start, end: c.end, text: c.text }));
    setActiveSubtitleCues(bakedCues, rawCues);
    currentSubtitleUrl = subUrl;
    subtitleEnabled = true;
    if (typeof loadSubtitleSyncForMedia === 'function') loadSubtitleSyncForMedia(subUrl);

    const subLabel = document.getElementById('playerActiveSubName');
    const isEnTrack = /eng|\ben\b/i.test(String(subName || ''));
    if (subLabel) subLabel.textContent = isIndo ? 'Sub: Indonesia' : (isEnTrack ? 'Sub: English' : `Sub: ${String(subName || 'ON').slice(0, 14)}`);

    const resolvedSource = sourceType || (
      Array.isArray(providerSubtitles) && providerSubtitles.some(s => s && s.url === subUrl)
        ? 'provider'
        : (isIndo ? 'id' : (isEnTrack ? 'en' : 'custom'))
    );
    syncSubtitleMenuState(resolvedSource);
    renderProviderSubtitlesMenu();
    highlightActiveSubtitleCard(subUrl);
    updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
    configurePostMountAcousticSync(opts);
    if (!isSilent) {
      showToast(`Subtitle terpasang (${bakedCues.length} dialog)`);
    } else if (opts && Math.abs(opts.autoOffset || 0) >= 0.35 && !opts.acousticLockState) {
      const fmt = (opts.autoOffset >= 0 ? '+' : '') + Number(opts.autoOffset).toFixed(1) + 's';
      showToast(`Auto-sync subtitle (${fmt})`);
    }
    return true;
  } catch (e) {
    if (!isSilent) showToast('Gagal memasang subtitle');
    return false;
  }
}

function buildSubSearchUrl(langParam = 'id') {
  if (!activeMedia) return '';
  const curSrv = streamServers[currentServerIndex];
  const curStreamHint = curSrv ? `${curSrv.name || ''} ${curSrv.quality || ''}`.trim() : '';
  const effSeason = activeMedia.resolvedSeason || currentSeason || 1;
  const tmdbVal = activeMedia.tmdb_id || (activeMedia.type !== 'anime' ? activeMedia.id : '');
  const tmdbParam = tmdbVal ? `&tmdb_id=${encodeURIComponent(tmdbVal)}` : '';
  const imdbParam = activeMedia.imdb_id ? `&imdb_id=${encodeURIComponent(activeMedia.imdb_id)}` : '';
  const malParam = activeMedia.idMal ? `&mal_id=${encodeURIComponent(activeMedia.idMal)}` : '';
  const durSec = Math.round(getVideoEl()?.duration || 0);
  const durParam = durSec > 60 ? `&dur=${durSec}` : '';
  const yearParam = activeMedia.year ? `&year=${encodeURIComponent(String(activeMedia.year).slice(0, 4))}` : '';
  const altParam = (activeMedia.original_title || activeMedia.original_name) ? `&alt_title=${encodeURIComponent(activeMedia.original_title || activeMedia.original_name)}` : '';
  const srcParam = activeMedia.source ? `&source=${encodeURIComponent(activeMedia.source)}` : '';
  const langQ = langParam ? `&lang=${encodeURIComponent(langParam)}` : '';
  return `/api/subtitles/search?type=${encodeURIComponent(activeMedia.type)}&id=${encodeURIComponent(activeMedia.id)}${srcParam}${tmdbParam}${imdbParam}${malParam}&season=${effSeason}&episode=${currentEpisode}&query=${encodeURIComponent(activeMedia.title || '')}${altParam}${yearParam}${langQ}&stream=${encodeURIComponent(curStreamHint)}${durParam}`;
}

function waitForVideoDuration(timeoutMs = 2800) {
  return new Promise((resolve) => {
    const v = getVideoEl();
    if (!v) return resolve(0);
    if (Number.isFinite(v.duration) && v.duration > 60) return resolve(v.duration);
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      v.removeEventListener('loadedmetadata', onDur);
      v.removeEventListener('durationchange', onDur);
      clearTimeout(t);
      resolve(Number.isFinite(v.duration) && v.duration > 60 ? v.duration : 0);
    };
    const onDur = () => { if (Number.isFinite(v.duration) && v.duration > 60) finish(); };
    const t = setTimeout(finish, timeoutMs);
    v.addEventListener('loadedmetadata', onDur);
    v.addEventListener('durationchange', onDur);
  });
}

function updateAltSubButtonUI(activeItem = null) {
  const btn = document.getElementById('btnSubTryAlt');
  const tag = document.getElementById('subAltCounterTag');
  const indoMeta = document.getElementById('subOptIndoMeta');
  if (indoMeta) {
    if (activeItem && activeItem.sourceLabel && activeItem.isIndo) {
      const cuesInfo = activeItem.cueCount ? ` • ${activeItem.cueCount} dialog` : '';
      indoMeta.textContent = `${activeItem.sourceLabel}${cuesInfo}`;
    } else {
      indoMeta.textContent = 'WEB-DL & OpenSub';
    }
  }
  if (!btn) return;
  if (autoSubCandidates.length > 1) {
    const nextIdx = (autoSubCandidateIdx + 1) % autoSubCandidates.length;
    const nextCand = autoSubCandidates[nextIdx];
    const nextLabel = nextCand?.sourceLabel || (nextCand?.needsTranslation ? 'Auto-Translate WEB' : 'Alternatif');
    btn.style.display = 'flex';
    if (tag) tag.textContent = `${autoSubCandidateIdx + 1}/${autoSubCandidates.length} • Coba ${nextLabel}`;
  } else {
    btn.style.display = 'none';
  }
}

async function applyCandidateSubtitle(cand, isSilent, mySeq) {
  if (!cand || !cand.url) return false;
  const opts = {
    prefetchedCues: cand._prefetchedCues || null,
    autoOffset: cand._autoOffset || 0,
    autoScale: cand._autoScale || 1.0,
    piecewiseSegments: cand._piecewiseSegments || null,
    acousticLockState: cand._acousticLockState || null,
    acousticStreamSig: cand._acousticStreamSig || '',
    skipTier1Retry: Boolean(cand._skipTier1Retry),
    skipAutoAcousticSync: Boolean(cand._skipAutoAcousticSync),
    deferAcousticSyncMs: cand._deferAcousticSyncMs || 0,
    menuMode: cand.menuMode || (cand.needsTranslation ? 'id' : (cand.sourceType || 'id'))
  };
  if (cand.needsTranslation) {
    return await applyTranslatedSubtitleUrl(cand.url, cand.playerLabel || 'Sub: Indo (Auto)', isSilent, mySeq, opts);
  }
  return await applySubtitle(cand.url, cand.name || cand.label || 'Indonesia', cand.isIndo !== false, isSilent, mySeq, cand.sourceType || 'id', opts);
}

async function cycleAlternateSubtitle(event) {
  if (event) { event.preventDefault(); event.stopPropagation(); }
  closeAllPlayerMenus();
  if (!autoSubCandidates.length) {
    openSubtitleModal();
    return;
  }
  if (typeof resetSubOffset === 'function') resetSubOffset(true);
  currentSubIsManual = true;
  const total = autoSubCandidates.length;
  for (let step = 1; step <= total; step++) {
    const tryIdx = (autoSubCandidateIdx + step) % total;
    const cand = autoSubCandidates[tryIdx];
    if (!cand) continue;
    const mySeq = ++subtitleReqSeq;
    showToast(`Mencoba sumber (${tryIdx + 1}/${total}): ${cand.sourceLabel || cand.name}...`);
    const ok = await applyCandidateSubtitle(cand, true, mySeq);
    if (ok) {
      autoSubCandidateIdx = tryIdx;
      updateAltSubButtonUI(cand);
      const shortName = String(cand.name || cand.sourceLabel || '').slice(0, 38);
      showToast(`Aktif (${tryIdx + 1}/${total}): ${cand.sourceLabel || 'Sub'} — ${shortName}`);
      return;
    }
  }
  showToast('Semua alternatif dicoba. Membuka daftar lengkap...');
  openSubtitleModal();
}

async function applyTranslatedSubtitleUrl(subUrl, labelText, isSilent, mySeq, opts = null) {
  if (!subUrl) return false;
  try {
    let targetUrl = subUrl;
    let extraParam = '';
    if (String(subUrl).startsWith('/api/subtitles/vtt?')) {
      const qs = new URLSearchParams(subUrl.split('?')[1] || '');
      if (qs.get('url')) targetUrl = qs.get('url');
      if (qs.get('hid')) extraParam += `&hid=${encodeURIComponent(qs.get('hid'))}`;
      if (qs.get('season')) extraParam += `&season=${encodeURIComponent(qs.get('season'))}`;
      if (qs.get('ep')) extraParam += `&ep=${encodeURIComponent(qs.get('ep'))}`;
    } else if (activeMedia && activeMedia.type !== 'movie') {
      const effSeason = activeMedia.resolvedSeason || currentSeason || 1;
      if (currentEpisode > 0) extraParam += `&season=${encodeURIComponent(effSeason)}&ep=${encodeURIComponent(currentEpisode)}`;
    }
    const trRes = await fetch(`/api/subtitles/translate?url=${encodeURIComponent(targetUrl)}${extraParam}`);
    const trData = await trRes.json();
    if (mySeq !== null && (mySeq !== subtitleReqSeq || !isPlayerOpen)) return false;
    if (trData && Array.isArray(trData.cues) && trData.cues.length > 0 && trData.translated !== false) {
      const rawCues = trData.cues;
      const hasSavedManual = typeof hasSavedSubSyncEntry === 'function' && hasSavedSubSyncEntry(subUrl);
      const bakedCues = !hasSavedManual
        ? bakeCueAlignment(rawCues, opts?.autoScale || 1.0, opts?.autoOffset || 0.0, opts?.piecewiseSegments || null)
        : rawCues.map(c => ({ start: c.start, end: c.end, text: c.text }));
      setActiveSubtitleCues(bakedCues, rawCues);
      currentSubtitleUrl = subUrl;
      subtitleEnabled = true;
      if (typeof loadSubtitleSyncForMedia === 'function') loadSubtitleSyncForMedia(subUrl);
      const subLabel = document.getElementById('playerActiveSubName');
      if (subLabel) subLabel.textContent = labelText || 'Sub: Indo (Auto)';
      syncSubtitleMenuState(opts?.menuMode || 'id-auto');
      renderProviderSubtitlesMenu();
      highlightActiveSubtitleCard(subUrl);
      updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
      configurePostMountAcousticSync(opts);
      if (!isSilent) showToast(`Subtitle diterjemahkan (${bakedCues.length} dialog)`);
      return true;
    }
  } catch {}
  return false;
}

function pickBestProviderEnSub(curProv) {
  if (!curProv || !Array.isArray(providerSubtitles)) return null;
  const enList = providerSubtitles.filter(s => s && s.provider && s.provider.toLowerCase() === curProv && /eng|\ben\b/i.test(`${s.lang} ${s.label}`));
  if (!enList.length) return null;
  const clean = enList.filter(s => !/\((?:dub|signs|forced)\)|\bsigns\b|\bsongs\b|\bforced\b/i.test(`${s.label} ${s.url}`));
  const full = clean.find(s => s.isFullDialogue || /full\s*dialogue|\bfull\b|english\s*2/i.test(s.label));
  return full || clean[0] || enList[0];
}

function pickBestAnyProviderEnSub(excludeProv = '') {
  if (!Array.isArray(providerSubtitles) || !providerSubtitles.length) return null;
  const rankProv = (p) => {
    const k = String(p || '').toLowerCase();
    if (k === 'purstream') return 4;
    if (k === 'megaplay') return 3;
    if (k === 'castle') return 2;
    if (k === 'kisskh') return 1;
    return 0;
  };
  const enList = providerSubtitles.filter(s => {
    if (!s || !s.url) return false;
    if (excludeProv && String(s.provider || '').toLowerCase() === excludeProv) return false;
    return /eng|\ben\b/i.test(`${s.lang} ${s.label}`) && !/\((?:dub|signs|forced)\)|\bsigns\b|\bsongs\b|\bforced\b/i.test(`${s.label} ${s.url}`);
  });
  enList.sort((a, b) => {
    const aFull = a.isFullDialogue || /full\s*dialogue|\bfull\b|english\s*2/i.test(a.label);
    const bFull = b.isFullDialogue || /full\s*dialogue|\bfull\b|english\s*2/i.test(b.label);
    if (aFull && !bFull) return -1;
    if (!aFull && bFull) return 1;
    return rankProv(b.provider) - rankProv(a.provider);
  });
  return enList[0] || null;
}

function extractSpeechCuesForAlign(cues) {
  if (!Array.isArray(cues) || !cues.length) return [];
  const speech = cues.filter(c => !/^[\[\(♪].*[\]\)♪]$/.test((c.text || '').trim()));
  let list = speech.length >= 10 ? speech.slice() : cues.slice();
  if (list.length >= 25 && list[0].start < 15 && (list[1].start - list[0].end) >= 10) list = list.slice(1);
  if (list.length >= 25 && (list[list.length - 1].start - list[list.length - 2].end) >= 15) list = list.slice(0, -1);
  return list;
}

function nearestStartDelta(t, sortedStarts) {
  let lo = 0, hi = sortedStarts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (sortedStarts[mid] < t) lo = mid + 1;
    else hi = mid;
  }
  let bestT = sortedStarts[lo];
  let bestDist = Math.abs(bestT - t);
  if (lo > 0) {
    const prevT = sortedStarts[lo - 1];
    const prevDist = Math.abs(prevT - t);
    if (prevDist < bestDist) {
      bestT = prevT;
      bestDist = prevDist;
    }
  }
  return { dist: bestDist, delta: bestT - t };
}

function evalSampleTimingStats(sampleStarts, refStarts, scale, shift) {
  const n = sampleStarts.length;
  const errs = new Array(n);
  const qBins = [[], [], [], []];
  for (let i = 0; i < n; i++) {
    const shiftedT = sampleStarts[i] * scale + shift;
    const { dist } = nearestStartDelta(shiftedT, refStarts);
    errs[i] = dist;
    const qi = Math.min(3, Math.floor((i * 4) / n));
    qBins[qi].push(dist);
  }
  const sorted = errs.slice().sort((a, b) => a - b);
  const med = sorted[Math.floor(n * 0.5)] ?? 99;
  const p80 = sorted[Math.floor(n * 0.8)] ?? 99;
  const w040 = errs.filter(e => e <= 0.40).length / n;
  const w080 = errs.filter(e => e <= 0.80).length / n;
  const qMeds = qBins.map(bin => {
    if (!bin.length) return 99;
    const s = bin.slice().sort((a, b) => a - b);
    return s[Math.floor(s.length * 0.5)];
  });
  const qMax = Math.max(...qMeds);
  return { med, p80, w040, w080, qMeds, qMax };
}

function findPeakShiftForScale(sampleStarts, refStarts, scale) {
  const deltas = [];
  const hist = new Map();
  const binW = 0.25;
  for (let i = 0; i < sampleStarts.length; i++) {
    const scaledT = sampleStarts[i] * scale;
    const { dist, delta } = nearestStartDelta(scaledT, refStarts);
    if (dist <= 60) {
      deltas.push(delta);
      const bin = Math.round(delta / binW);
      hist.set(bin - 1, (hist.get(bin - 1) || 0) + 0.5);
      hist.set(bin, (hist.get(bin) || 0) + 1.0);
      hist.set(bin + 1, (hist.get(bin + 1) || 0) + 0.5);
    }
  }
  if (deltas.length < 10) return 0;
  let peakBin = 0, peakScore = -1;
  for (const [b, sc] of hist.entries()) {
    if (sc > peakScore) { peakScore = sc; peakBin = b; }
  }
  const roughD = peakBin * binW;
  const cluster = deltas.filter(d => Math.abs(d - roughD) <= 1.2).sort((a, b) => a - b);
  if (cluster.length < 6) return Math.round(roughD * 10) / 10;
  const refined = cluster[Math.floor(cluster.length * 0.5)];
  return Math.abs(refined) < 0.25 ? 0 : (Math.round(refined * 10) / 10);
}

function computeFullRefAlignment(candCues, refSpeech, allowShiftAlign = true) {
  const cleanCand = extractSpeechCuesForAlign(candCues);
  const cleanRef = extractSpeechCuesForAlign(refSpeech);
  if (cleanCand.length < 25 || cleanRef.length < 25) return null;

  const refStarts = cleanRef.map(c => c.start);
  const sampleN = Math.min(140, cleanCand.length);
  const sampleStarts = Array.from({ length: sampleN }, (_, idx) => {
    const p = Math.floor((idx * (cleanCand.length - 1)) / (sampleN - 1));
    return cleanCand[p].start;
  });

  const zeroStats = evalSampleTimingStats(sampleStarts, refStarts, 1.0, 0.0);
  const isZeroSynced = zeroStats.med <= 0.45 && (zeroStats.w040 >= 0.45 || zeroStats.w080 >= 0.70) && zeroStats.qMax <= 0.65;

  let bestScale = 1.0;
  let bestD = 0;
  let bestStats = zeroStats;
  let bestFitScore = -Infinity;

  const scales = allowShiftAlign ? [1.0, 23.976 / 25, 25 / 23.976, 23.976 / 24, 24 / 23.976] : [1.0];
  for (const sc of scales) {
    const d = findPeakShiftForScale(sampleStarts, refStarts, sc);
    const st = evalSampleTimingStats(sampleStarts, refStarts, sc, d);
    const fitScore = st.w040 * 100 - st.med * 25 - st.qMax * 15 - (sc !== 1.0 ? 2 : 0);
    if (fitScore > bestFitScore) {
      bestFitScore = fitScore;
      bestScale = sc;
      bestD = d;
      bestStats = st;
    }
  }

  const isShiftSynced = allowShiftAlign && !isZeroSynced && (Math.abs(bestD) >= 0.25 || bestScale !== 1.0)
    && bestStats.med <= 0.40 && (bestStats.w040 >= 0.45 || bestStats.w080 >= 0.70) && bestStats.qMax <= 0.60;

  return {
    zeroStats,
    bestScale,
    bestD,
    bestStats,
    isZeroSynced,
    isShiftSynced,
    aligned: isZeroSynced || isShiftSynced
  };
}

// ============================================================================
// DUAL-TIER ACOUSTIC AUDIO-TO-SUBTITLE SYNC ENGINE
// Tier 1: HLS multi-window dialogue-guided cross-correlation (TS / ADTS / fMP4 / AES-128)
// Tier 2: WebAudio AnalyserNode 380-2800Hz live ring buffer (WebTorrent P2P / Direct MP4)
// ============================================================================

const ACOUSTIC_BIN_HZ = 10;
const ACOUSTIC_SCALES = [1.0, 23.976 / 25.0, 25.0 / 23.976, 24.0 / 25.0, 25.0 / 24.0, 23.976 / 24.0, 24.0 / 23.976];

function getActiveStreamSig() {
  const srv = streamServers[currentServerIndex];
  return srv ? `${srv.provider || ''}|${srv.url || ''}` : '';
}

function getActiveSubSyncKey() {
  const streamSig = getActiveStreamSig();
  if (!streamSig || !currentSubtitleUrl) return '';
  return `${streamSig}|${currentSubtitleUrl}|${currentSubtitleSource || ''}|${currentSubtitleRawCues?.length || 0}`;
}

function canUseTier1HlsAudio(srv) {
  return Boolean(srv && !srv.isP2P && srv.url && (srv.kind === 'hls' || /\.m3u8/i.test(srv.url)));
}

function setAcousticSyncState(status, text, extras = null) {
  acousticSyncState = {
    status: status || 'idle',
    text: text || 'Belum dianalisis',
    r: extras?.r || 0,
    margin: extras?.margin || 0,
    offset: extras?.offset || 0,
    scale: extras?.scale || 1.0
  };
  updateAcousticStatusUI();
}

function updateAcousticStatusUI() {
  const badge = document.getElementById('subAcousticStatusBadge');
  const btn = document.getElementById('btnRunAcousticSync');
  if (badge) {
    badge.textContent = acousticSyncState.text || 'Belum dianalisis';
    badge.dataset.state = acousticSyncState.status || 'idle';
  }
  if (btn) {
    const busy = acousticSyncState.status === 'analyzing';
    btn.disabled = busy;
    btn.textContent = busy ? 'Menganalisis...' : 'Sync Audio';
  }
}

function acousticToBakeTransform(bestScale, bestOffset) {
  const sc = (Number.isFinite(bestScale) && bestScale > 0.85 && bestScale < 1.15) ? bestScale : 1.0;
  const off = Number.isFinite(bestOffset) ? bestOffset : 0.0;
  return {
    bakeScale: 1.0 / sc,
    bakeOffset: -off / sc
  };
}

function formatAcousticLabel(bestOffset, bestScale, bestR, isPiecewise = false) {
  const fmt = `${bestOffset >= 0 ? '+' : ''}${Number(bestOffset).toFixed(1)}s`;
  let fpsTag = '';
  if (Math.abs(bestScale - 1.0) >= 0.002) {
    fpsTag = bestScale < 1.0 ? ', 25fps→24fps' : ', 24fps→25fps';
  } else if (Math.abs(bestScale - 1.0) >= 0.0005) {
    fpsTag = ', 23.976↔24';
  }
  if (!isPiecewise && Math.abs(bestOffset) < 0.20 && Math.abs(bestScale - 1.0) < 0.0006) {
    return `Audio Terverifikasi (±${Math.abs(bestOffset).toFixed(1)}s, r=${bestR.toFixed(2)})`;
  }
  if (isPiecewise) {
    return `Audio Lock Multi-Seg (${fmt}${fpsTag}, r=${bestR.toFixed(2)})`;
  }
  return `Audio Lock (${fmt}${fpsTag}, r=${bestR.toFixed(2)})`;
}

async function fetchAcousticBytes(url, parentSignal, timeoutMs = 8500) {
  const ctrl = new AbortController();
  const onAbort = () => { try { ctrl.abort(); } catch {} };
  if (parentSignal) {
    if (parentSignal.aborted) throw new DOMException('Aborted', 'AbortError');
    parentSignal.addEventListener('abort', onAbort, { once: true });
  }
  const timer = setTimeout(onAbort, timeoutMs);
  try {
    const res = await fetch(url, { signal: ctrl.signal });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return new Uint8Array(await res.arrayBuffer());
  } finally {
    clearTimeout(timer);
    if (parentSignal) parentSignal.removeEventListener('abort', onAbort);
  }
}

async function fetchAcousticText(url, parentSignal, timeoutMs = 8500) {
  const bytes = await fetchAcousticBytes(url, parentSignal, timeoutMs);
  return new TextDecoder('utf-8').decode(bytes);
}

function parseHlsKeyTag(line, baseUrl) {
  const method = (line.match(/METHOD=([^,\s]+)/i)?.[1] || 'NONE').toUpperCase();
  if (method === 'NONE') return null;
  const uriRaw = line.match(/URI="([^"]+)"/i)?.[1] || '';
  const iv = line.match(/IV=(0x[0-9a-fA-F]+|[0-9a-fA-F]+)/i)?.[1] || '';
  let uri = '';
  try { uri = uriRaw ? new URL(uriRaw, baseUrl).href : ''; } catch { uri = uriRaw; }
  return { method, uri, iv };
}

function parseHlsPlaylistForAudio(text, baseUrl) {
  const resolveU = (u) => {
    try { return new URL(u, baseUrl).href; } catch { return u; }
  };
  const lines = String(text || '').split(/\r?\n/).map(l => l.trim()).filter(Boolean);
  const audioTracks = [];
  const variants = [];

  for (let i = 0; i < lines.length; i++) {
    const l = lines[i];
    if (l.startsWith('#EXT-X-MEDIA:') && /TYPE=AUDIO/i.test(l)) {
      const lang = l.match(/LANGUAGE="([^"]+)"/i)?.[1] || '';
      const name = l.match(/NAME="([^"]+)"/i)?.[1] || '';
      const isDef = /DEFAULT=YES/i.test(l);
      const uri = l.match(/URI="([^"]+)"/i)?.[1] || '';
      if (uri) audioTracks.push({ lang, name, isDef, url: resolveU(uri) });
    } else if (l.startsWith('#EXT-X-STREAM-INF:')) {
      const h = parseInt(l.match(/RESOLUTION=\d+x(\d+)/i)?.[1] || '0', 10);
      const bw = parseInt(l.match(/BANDWIDTH=(\d+)/i)?.[1] || '0', 10);
      const next = lines[i + 1];
      if (next && !next.startsWith('#')) variants.push({ height: h, bw, url: resolveU(next) });
    }
  }

  if (variants.length > 0) {
    variants.sort((a, b) => (a.height - b.height) || (a.bw - b.bw));
    return { isMaster: true, variants, audioTracks };
  }

  const segments = [];
  let dur = 0;
  let t = 0;
  let mapUri = null;
  let keyInfo = null;
  let mediaSeq = 0;
  let discId = 0;
  let unsupportedKey = false;

  for (const l of lines) {
    if (l.startsWith('#EXT-X-MEDIA-SEQUENCE:')) {
      const seqVal = parseInt(l.slice(22), 10);
      if (Number.isFinite(seqVal)) mediaSeq = seqVal;
    } else if (l.startsWith('#EXT-X-DISCONTINUITY')) {
      discId++;
    } else if (l.startsWith('#EXT-X-MAP:')) {
      const m = l.match(/URI="([^"]+)"/i);
      if (m) mapUri = resolveU(m[1]);
    } else if (l.startsWith('#EXT-X-KEY:')) {
      const k = parseHlsKeyTag(l, baseUrl);
      if (k && k.method !== 'AES-128') unsupportedKey = true;
      keyInfo = k;
    } else if (l.startsWith('#EXTINF:')) {
      dur = parseFloat(l.slice(8).split(',')[0]) || 0;
    } else if (!l.startsWith('#')) {
      segments.push({
        url: resolveU(l),
        start: t,
        duration: dur,
        mapUri,
        keyInfo,
        seq: mediaSeq + segments.length,
        discId
      });
      t += dur;
      dur = 0;
    }
  }
  return { isMaster: false, segments, totalDur: t, unsupportedKey };
}

async function decryptHlsSegment(u8, keyInfo, seqNum, keyCache, signal) {
  if (!keyInfo || keyInfo.method !== 'AES-128' || !keyInfo.uri || !window.crypto?.subtle) return u8;
  let cryptoKey = keyCache.get(keyInfo.uri);
  if (!cryptoKey) {
    const rawKey = await fetchAcousticBytes(keyInfo.uri, signal, 6000);
    cryptoKey = await window.crypto.subtle.importKey('raw', rawKey, { name: 'AES-CBC' }, false, ['decrypt']);
    keyCache.set(keyInfo.uri, cryptoKey);
  }
  const iv = new Uint8Array(16);
  if (keyInfo.iv) {
    const hex = keyInfo.iv.replace(/^0x/i, '').padStart(32, '0').slice(-32);
    for (let i = 0; i < 16; i++) iv[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16) || 0;
  } else {
    let n = seqNum;
    for (let i = 15; i >= 8; i--) {
      iv[i] = n & 0xff;
      n = Math.floor(n / 256);
    }
  }
  const plain = await window.crypto.subtle.decrypt({ name: 'AES-CBC', iv }, cryptoKey, u8);
  return new Uint8Array(plain);
}

function extractAudioFromSegment(u8, hasMapInit) {
  if (!u8 || u8.length < 32) return null;
  if (hasMapInit) return u8;

  // Handle ID3-wrapped elementary AAC audio segments (e.g. EXT-X-MEDIA audio .aac)
  let work = u8;
  if (work.length > 10 && work[0] === 0x49 && work[1] === 0x44 && work[2] === 0x33) {
    const id3Len = ((work[6] & 0x7f) << 21) | ((work[7] & 0x7f) << 14) | ((work[8] & 0x7f) << 7) | (work[9] & 0x7f);
    if (10 + id3Len < work.length) work = work.subarray(10 + id3Len);
  }
  if (work.length > 16 && work[0] === 0xFF && (work[1] & 0xF6) === 0xF0) {
    const fl = ((work[3] & 0x03) << 11) | (work[4] << 3) | ((work[5] & 0xE0) >> 5);
    if (fl > 7 && fl + 1 < work.length && work[fl] === 0xFF && (work[fl + 1] & 0xF6) === 0xF0) {
      return work;
    }
  }

  // Demux MPEG-2 Transport Stream (PAT -> PMT -> Audio PES 0xC0..0xDF -> ADTS AAC)
  let start = -1;
  for (let i = 0; i + 376 < u8.length && i < 4096; i++) {
    if (u8[i] === 0x47 && u8[i + 188] === 0x47 && u8[i + 376] === 0x47) {
      start = i;
      break;
    }
  }
  if (start < 0) return null;

  const pids = new Map();
  const pmtPids = new Set();
  const pmtAudioPids = new Set();

  for (let pos = start; pos + 188 <= u8.length; pos += 188) {
    if (u8[pos] !== 0x47) {
      let rs = -1;
      for (let j = pos; j + 188 < u8.length && j < pos + 512; j++) {
        if (u8[j] === 0x47 && u8[j + 188] === 0x47) { rs = j; break; }
      }
      if (rs < 0) break;
      pos = rs;
    }
    const pusi = (u8[pos + 1] & 0x40) !== 0;
    const pid = ((u8[pos + 1] & 0x1F) << 8) | u8[pos + 2];
    const afc = (u8[pos + 3] & 0x30) >> 4;
    if (afc === 0 || afc === 2) continue;
    const off = afc === 3 ? 5 + u8[pos + 4] : 4;
    if (off >= 188) continue;

    if (pid === 0 && pusi) {
      const sec = pos + off + 1 + u8[pos + off];
      if (sec + 12 < pos + 188 && u8[sec] === 0) {
        const sl = ((u8[sec + 1] & 0x0F) << 8) | u8[sec + 2];
        for (let p = sec + 8; p + 4 <= Math.min(pos + 188, sec + 3 + sl - 4); p += 4) {
          if ((u8[p] << 8) | u8[p + 1]) pmtPids.add(((u8[p + 2] & 0x1F) << 8) | u8[p + 3]);
        }
      }
      continue;
    }

    if (pmtPids.has(pid) && pusi) {
      const sec = pos + off + 1 + u8[pos + off];
      if (sec + 12 < pos + 188 && u8[sec] === 2) {
        const sl = ((u8[sec + 1] & 0x0F) << 8) | u8[sec + 2];
        let p = sec + 12 + (((u8[sec + 10] & 0x0F) << 8) | u8[sec + 11]);
        while (p + 5 <= Math.min(pos + 188, sec + 3 + sl - 4)) {
          const st = u8[p];
          const ep = ((u8[p + 1] & 0x1F) << 8) | u8[p + 2];
          const eil = ((u8[p + 3] & 0x0F) << 8) | u8[p + 4];
          if (st === 0x0F || st === 0x03 || st === 0x04 || st === 0x11) pmtAudioPids.add(ep);
          p += 5 + eil;
        }
      }
      continue;
    }

    let ch = u8.subarray(pos + off, pos + 188);
    let e = pids.get(pid);
    if (!e) { e = { isAud: false, parts: [] }; pids.set(pid, e); }
    if (pusi && ch.length >= 9 && ch[0] === 0 && ch[1] === 0 && ch[2] === 1) {
      e.isAud = (ch[3] >= 0xC0 && ch[3] <= 0xDF);
      ch = ch.subarray(Math.min(ch.length, 9 + ch[8]));
    } else if (!e.isAud) {
      continue;
    }
    if (e.isAud && ch.length) e.parts.push(ch);
  }

  let chosenPid = null;
  for (const p of pmtAudioPids) {
    const e = pids.get(p);
    if (e && e.isAud && e.parts.length) { chosenPid = p; break; }
  }
  if (chosenPid === null) {
    let bestLen = 0;
    for (const [p, e] of pids.entries()) {
      if (e.isAud) {
        const len = e.parts.reduce((x, y) => x + y.length, 0);
        if (len > bestLen) { bestLen = len; chosenPid = p; }
      }
    }
  }
  if (chosenPid === null) return null;

  const parts = pids.get(chosenPid).parts;
  const out = new Uint8Array(parts.reduce((a, b) => a + b.length, 0));
  let o = 0;
  for (const pt of parts) { out.set(pt, o); o += pt.length; }

  let trim = 0;
  for (let i = 0; i + 7 < Math.min(out.length, 4096); i++) {
    if (out[i] === 0xFF && (out[i + 1] & 0xF6) === 0xF0) {
      const fl = ((out[i + 3] & 0x03) << 11) | (out[i + 4] << 3) | ((out[i + 5] & 0xE0) >> 5);
      if (fl > 7 && i + fl + 1 < out.length && out[i + fl] === 0xFF && (out[i + fl + 1] & 0xF6) === 0xF0) {
        trim = i;
        break;
      }
    }
  }
  return trim > 0 ? out.subarray(trim) : out;
}

function normalizeRmsToSpeechEnv(rmsArr) {
  const nb = rmsArr.length;
  const env = new Float32Array(nb);
  let mean = 0;
  for (let b = 0; b < nb; b++) {
    const l = Math.max(0, b - 25);
    const r = Math.min(nb - 1, b + 25);
    const sl = [];
    for (let j = l; j <= r; j++) sl.push(rmsArr[j]);
    sl.sort((a, b) => a - b);
    const bg = sl[Math.floor(sl.length * 0.20)] || 0;
    env[b] = Math.log1p(Math.max(0, (rmsArr[b] - bg) / Math.max(1e-5, bg + 0.002)));
    mean += env[b];
  }
  mean /= Math.max(1, nb);
  let v = 0;
  for (let b = 0; b < nb; b++) {
    env[b] -= mean;
    v += env[b] * env[b];
  }
  return { env, std: Math.sqrt(v) };
}

function pickDialogueCentersForAudio(cues, maxDur, k = 5) {
  const candidates = [];
  const minT = Math.max(70, maxDur * 0.08);
  const maxT = maxDur * 0.87;
  if (Array.isArray(cues) && cues.length >= 20) {
    for (let c = minT; c <= maxT; c += 25) {
      const near = cues.filter(q => q.end >= c - 15 && q.start <= c + 15);
      if (near.length < 4) continue;
      const cov = near.reduce((a, q) => a + Math.min(c + 15, q.end) - Math.max(c - 15, q.start), 0) / 30;
      if (cov >= 0.23 && cov <= 0.74) {
        candidates.push({ c, score: near.length * (1 - Math.abs(cov - 0.48)) });
      }
    }
  }
  if (candidates.length < k) return [0.14, 0.30, 0.48, 0.65, 0.80].map(x => maxDur * x);
  const picked = [];
  for (let i = 0; i < k; i++) {
    const lo = Math.floor(i * candidates.length / k);
    const hi = Math.floor((i + 1) * candidates.length / k);
    let best = candidates[lo];
    for (let j = lo; j < hi; j++) {
      if (candidates[j].score > best.score) best = candidates[j];
    }
    picked.push(best.c);
  }
  return picked;
}

function getAudioPlaylistCandidates(pl) {
  if (!pl || !pl.isMaster) return [];
  const urls = [];
  const addU = (u) => { if (u && !urls.includes(u)) urls.push(u); };
  if (pl.audioTracks.length) {
    if (hlsInstance && Array.isArray(hlsInstance.audioTracks) && hlsInstance.audioTrack >= 0) {
      const sel = hlsInstance.audioTracks[hlsInstance.audioTrack];
      if (sel) {
        const sLang = String(sel.lang || '').toLowerCase();
        const sName = String(sel.name || '').toLowerCase();
        const matched = pl.audioTracks.find(a =>
          (sLang && a.lang.toLowerCase() === sLang && (!sName || a.name.toLowerCase() === sName))
          || (sName && a.name.toLowerCase() === sName)
          || (sLang && a.lang.toLowerCase() === sLang)
        );
        if (matched) addU(matched.url);
      }
    }
    const enTrack = pl.audioTracks.find(a => a.isDef && !/fr|es|de|ru|hi|ita|por/i.test(a.lang))
      || pl.audioTracks.find(a => /^en|^ja|^ko|^zh/i.test(a.lang) || /eng|orig/i.test(a.name))
      || pl.audioTracks.find(a => a.isDef)
      || pl.audioTracks[0];
    if (enTrack) addU(enTrack.url);
    pl.audioTracks.forEach(a => addU(a.url));
    return urls;
  }
  pl.variants.forEach(v => addU(v.url));
  return urls;
}

function selectPreferredAudioPlaylistUrl(pl) {
  return getAudioPlaylistCandidates(pl)[0] || null;
}

async function decodeHlsSegmentWindow(mediaPl, cSec, keyCache, initCache, actx, parentSignal, targetDur = 26, maxSegs = 4) {
  const idx0 = mediaPl.segments.findIndex(s => s.start + s.duration >= cSec);
  if (idx0 < 0) return null;
  const baseDisc = mediaPl.segments[idx0].discId;
  const baseMap = mediaPl.segments[idx0].mapUri || null;
  const group = [];
  let dAcc = 0;
  for (let k = idx0; k < mediaPl.segments.length && dAcc < targetDur && group.length < maxSegs; k++) {
    if (mediaPl.segments[k].discId !== baseDisc) break;
    if ((mediaPl.segments[k].mapUri || null) !== baseMap) break;
    group.push(mediaPl.segments[k]);
    dAcc += mediaPl.segments[k].duration;
  }
  if (!group.length) return null;

  const mapPromise = baseMap ? (() => {
    let p = initCache.get(baseMap);
    if (!p) {
      p = fetchAcousticBytes(baseMap, parentSignal, 5500).catch((e) => {
        if (initCache.get(baseMap) === p) initCache.delete(baseMap);
        throw e;
      });
      initCache.set(baseMap, p);
    }
    return p;
  })() : null;

  const segResults = await Promise.all(group.map(async (sg) => {
    try {
      let u8 = await fetchAcousticBytes(sg.url, parentSignal, 6800);
      if (sg.keyInfo) u8 = await decryptHlsSegment(u8, sg.keyInfo, sg.seq, keyCache, parentSignal);
      if (sg.mapUri) return u8;
      const es = extractAudioFromSegment(u8, false);
      return (es && es.length > 50) ? es : null;
    } catch {
      return null;
    }
  }));

  const parts = [];
  if (mapPromise) {
    try { parts.push(await mapPromise); } catch { return null; }
  }
  for (const r of segResults) {
    if (!r) break;
    parts.push(r);
  }
  if (parts.length <= (mapPromise ? 1 : 0)) return null;

  const merged = new Uint8Array(parts.reduce((a, b) => a + b.length, 0));
  let off = 0;
  for (const p of parts) { merged.set(p, off); off += p.length; }

  const OffCtx = window.OfflineAudioContext || window.webkitOfflineAudioContext;
  const dec = await actx.decodeAudioData(merged.buffer);
  const sr = dec.sampleRate;
  const octx = new OffCtx(1, dec.length, sr);
  const src = octx.createBufferSource();
  src.buffer = dec;
  const hp = octx.createBiquadFilter();
  hp.type = 'highpass';
  hp.frequency.value = 380;
  const lp = octx.createBiquadFilter();
  lp.type = 'lowpass';
  lp.frequency.value = 2800;
  src.connect(hp);
  hp.connect(lp);
  lp.connect(octx.destination);
  src.start(0);
  const filt = await octx.startRendering();
  const pcm = filt.getChannelData(0);
  const step = Math.max(1, Math.round(sr / ACOUSTIC_BIN_HZ));
  const nb = Math.floor(pcm.length / step);
  if (nb < 30) return null;
  const rms = new Float32Array(nb);
  for (let b = 0; b < nb; b++) {
    let s2 = 0;
    const base = b * step;
    for (let k = 0; k < step; k++) {
      const v = pcm[base + k];
      s2 += v * v;
    }
    rms[b] = Math.sqrt(s2 / step);
  }
  const { env, std } = normalizeRmsToSpeechEnv(rms);
  if (std <= 1e-4) return null;
  return { start: group[0].start, dur: dec.duration, env, std };
}

async function extractHlsAcousticWindows(streamUrl, guideCues, parentSignal, opts = {}) {
  if (!streamUrl) return null;
  const absMaster = new URL(streamUrl, window.location.origin).href;
  const masterTxt = await fetchAcousticText(absMaster, parentSignal, 6500);
  let pl = parseHlsPlaylistForAudio(masterTxt, absMaster);
  let chosenAudioUrl = absMaster;
  const useCache = !opts?.isManual;

  if (pl.isMaster) {
    const candUrls = getAudioPlaylistCandidates(pl);
    if (!candUrls.length) return null;
    if (useCache && acousticWindowCache.url === streamUrl && candUrls.includes(acousticWindowCache.audioUrl) && Array.isArray(acousticWindowCache.wins) && acousticWindowCache.wins.length >= 3) {
      return acousticWindowCache;
    }
    const loadValidVariant = async (u, tMs) => {
      const mediaTxt = await fetchAcousticText(u, parentSignal, tMs);
      const parsed = parseHlsPlaylistForAudio(mediaTxt, u);
      if (!parsed.segments || parsed.segments.length < 4 || parsed.unsupportedKey || parsed.totalDur < 90) {
        throw new Error('Invalid variant playlist');
      }
      return { url: u, pl: parsed };
    };
    let chosen = null;
    try {
      chosen = await loadValidVariant(candUrls[0], candUrls.length > 1 ? 4800 : 7500);
    } catch {
      if (parentSignal && parentSignal.aborted) return null;
      const fallbacks = candUrls.slice(1, 3);
      if (fallbacks.length > 0) {
        try {
          chosen = await Promise.any(fallbacks.map(u => loadValidVariant(u, 6800)));
        } catch {}
      }
    }
    if (!chosen) return null;
    chosenAudioUrl = chosen.url;
    pl = chosen.pl;
  } else if (useCache && acousticWindowCache.url === streamUrl && Array.isArray(acousticWindowCache.wins) && acousticWindowCache.wins.length >= 3) {
    return acousticWindowCache;
  }

  if (!pl.segments || pl.segments.length < 4 || pl.unsupportedKey || pl.totalDur < 90) return null;

  const centers = pickDialogueCentersForAudio(guideCues, pl.totalDur, 3);
  const anchorSec = Number.isFinite(opts?.anchorTimeSec) ? Math.max(12, Math.min(pl.totalDur - 30, opts.anchorTimeSec)) : -1;
  if (anchorSec > 12 && !centers.some(c => Math.abs(c - anchorSec) < 28)) {
    centers.unshift(anchorSec);
  }
  const keyCache = new Map();
  const initCache = new Map();
  const ACtx = window.AudioContext || window.webkitAudioContext;
  const OffCtx = window.OfflineAudioContext || window.webkitOfflineAudioContext;
  if (!ACtx || !OffCtx) return null;

  const gatherCtrl = new AbortController();
  const onParentAbort = () => { try { gatherCtrl.abort(); } catch {} };
  if (parentSignal) {
    if (parentSignal.aborted) return null;
    parentSignal.addEventListener('abort', onParentAbort, { once: true });
  }
  const gatherTimer = setTimeout(() => { try { gatherCtrl.abort(); } catch {} }, 12500);

  const actx = new ACtx();
  const windows = [];
  try {
    let cursor = 0;
    const workerCount = 1;
    await Promise.all(Array.from({ length: workerCount }, async () => {
      while (!gatherCtrl.signal.aborted && cursor < centers.length) {
        const cSec = centers[cursor++];
        try {
          const w = await decodeHlsSegmentWindow(pl, cSec, keyCache, initCache, actx, gatherCtrl.signal, 16, 2);
          if (w) windows.push(w);
        } catch {}
      }
    }));
  } finally {
    clearTimeout(gatherTimer);
    if (parentSignal) parentSignal.removeEventListener('abort', onParentAbort);
    actx.close().catch(() => {});
  }

  if (parentSignal && parentSignal.aborted) return null;
  windows.sort((a, b) => a.start - b.start);
  if (windows.length >= 3) {
    acousticWindowCache = { url: streamUrl, audioUrl: chosenAudioUrl, mediaPl: pl, wins: windows, totalDur: pl.totalDur };
  }
  return { wins: windows, totalDur: pl.totalDur, mediaPl: pl };
}

function solveAcousticAlignment(cues, wins, mediaDur = 0) {
  if (!Array.isArray(cues) || cues.length < 20 || !Array.isArray(wins) || wins.length < 2) {
    return { ok: false, locked: false };
  }
  const cleanCues = extractSpeechCuesForAlign(cues);
  const srcCues = cleanCues.length >= 15 ? cleanCues : cues;
  const maxCueEnd = srcCues[srcCues.length - 1]?.end || 0;
  const maskLen = Math.ceil((Math.max(mediaDur || 0, maxCueEnd) + 400) * ACOUSTIC_BIN_HZ);
  const mask = new Uint8Array(maskLen);
  for (const c of srcCues) {
    const b0 = Math.max(0, Math.floor(c.start * ACOUSTIC_BIN_HZ));
    const b1 = Math.min(maskLen - 1, Math.ceil(c.end * ACOUSTIC_BIN_HZ));
    for (let b = b0; b <= b1; b++) mask[b] = 1;
  }

  const minPosWins = Math.max(2, Math.ceil(wins.length * 0.55));
  const midSpan = wins.length >= 2 ? (wins[0].start + wins[wins.length - 1].start) * 0.5 : 0;

  const evalModelDetailed = (sc, off) => {
    let sumR = 0;
    let usedWins = 0;
    let posWins = 0;
    let firstHalfPos = false;
    let secondHalfPos = false;
    for (const w of wins) {
      const nb = w.env.length;
      let s = 0;
      let as = 0;
      for (let b = 0; b < nb; b++) {
        const mi = Math.round((w.start + (b + 0.5) / ACOUSTIC_BIN_HZ) * sc * ACOUSTIC_BIN_HZ + off * ACOUSTIC_BIN_HZ);
        if (mi >= 0 && mi < maskLen && mask[mi]) {
          s++;
          as += w.env[b];
        }
      }
      const varS = s - (s * s) / nb;
      if (varS >= 6.0 && s >= 8) {
        const rw = as / (w.std * Math.sqrt(varS));
        sumR += rw;
        usedWins++;
        if (rw >= 0.12) {
          posWins++;
          if (w.start <= midSpan) firstHalfPos = true;
          if (w.start >= midSpan) secondHalfPos = true;
        }
      }
    }
    if (usedWins < Math.max(2, Math.floor(wins.length * 0.5))) {
      return { r: -1, usedWins, posWins: 0, spanOk: false };
    }
    const spanOk = wins.length <= 2 ? (posWins >= 2) : (firstHalfPos && secondHalfPos);
    return { r: sumR / wins.length, usedWins, posWins, spanOk };
  };

  const searchScale = (sc, step) => {
    const grid = [];
    let bestOff = 0;
    let bestR = -99;
    let bestDet = { r: -99, usedWins: 0, posWins: 0, spanOk: false };
    let secondR = -99;
    for (let off = -90; off <= 90; off += step) {
      const d = evalModelDetailed(sc, off);
      grid.push({ off, r: d.r });
      const eligible = sc === 1.0 || (d.spanOk && d.posWins >= minPosWins);
      if (eligible && d.r > bestR) {
        bestR = d.r;
        bestOff = off;
        bestDet = d;
      }
    }
    for (const g of grid) {
      if (Math.abs(g.off - bestOff) >= 2.5 && g.r > secondR) secondR = g.r;
    }
    return {
      scale: sc,
      off: bestOff,
      r: bestR,
      posWins: bestDet.posWins,
      usedWins: bestDet.usedWins,
      spanOk: bestDet.spanOk,
      margin: bestR - Math.max(0, secondR)
    };
  };

  const s1 = searchScale(1.0, 0.25);
  let bestAlt = null;
  for (const sc of ACOUSTIC_SCALES) {
    if (sc === 1.0) continue;
    const alt = searchScale(sc, 0.5);
    if (!alt.spanOk || alt.posWins < minPosWins) continue;
    if (!bestAlt || alt.r > bestAlt.r) bestAlt = alt;
  }

  if (bestAlt) {
    let bfO = bestAlt.off;
    let bfD = evalModelDetailed(bestAlt.scale, bestAlt.off);
    for (let off = bestAlt.off - 0.6; off <= bestAlt.off + 0.6; off += 0.05) {
      const d = evalModelDetailed(bestAlt.scale, off);
      if (d.r > bfD.r) {
        bfD = d;
        bfO = Number(off.toFixed(2));
      }
    }
    bestAlt = {
      ...bestAlt,
      off: bfO,
      margin: Math.max(0, bestAlt.margin + (bfD.r - bestAlt.r)),
      r: bfD.r,
      posWins: bfD.posWins,
      usedWins: bfD.usedWins,
      spanOk: bfD.spanOk
    };
  }

  const isSubtleFps = bestAlt ? Math.abs(bestAlt.scale - 1.0) < 0.005 : false;
  const isExtremeAlt = bestAlt ? Math.abs(bestAlt.off) > 55 : false;
  const reqMargin = isExtremeAlt ? 0.08 : (isSubtleFps ? 0.03 : 0.055);
  const altAllowed = Boolean(
    bestAlt &&
    bestAlt.posWins >= s1.posWins &&
    bestAlt.r >= 0.215 &&
    bestAlt.margin >= 0.045 &&
    (!isExtremeAlt || (bestAlt.posWins >= Math.max(3, Math.ceil(wins.length * 0.75)) && bestAlt.margin >= 0.06)) &&
    bestAlt.r >= s1.r + reqMargin
  );
  const chosen = altAllowed ? bestAlt : s1;

  let fineOff = chosen.off;
  let fineDet = evalModelDetailed(chosen.scale, chosen.off);
  for (let off = chosen.off - 0.8; off <= chosen.off + 0.8; off += 0.05) {
    const d = evalModelDetailed(chosen.scale, off);
    if (d.r > fineDet.r) {
      fineDet = d;
      fineOff = Number(off.toFixed(2));
    }
  }
  const zeroDet = evalModelDetailed(1.0, 0);
  const marginVal = Number(Math.max(0, chosen.margin + (fineDet.r - chosen.r)).toFixed(3));
  const bestRVal = Number(fineDet.r.toFixed(3));
  const isExtremeShift = Math.abs(fineOff) > 55;
  const unanimousStrong = fineDet.posWins >= wins.length && wins.length >= 4 && marginVal >= 0.055;
  const strongHighCoverage = wins.length >= 6 && fineDet.posWins >= wins.length - 1 && marginVal >= 0.055 && fineDet.spanOk;
  const reqR = isExtremeShift ? 0.265 : (unanimousStrong ? 0.19 : (strongHighCoverage ? 0.215 : 0.235));
  const reqMarginLock = isExtremeShift ? 0.055 : 0.04;
  let locked = (
    wins.length >= 3 &&
    bestRVal >= reqR &&
    marginVal >= reqMarginLock &&
    fineDet.posWins >= minPosWins &&
    fineDet.spanOk
  );

  // Piecewise act-break detection (for broadcast TV / WEB-DL releases with commercial cut shifts)
  let piecewiseSegments = null;
  let isPiecewise = false;
  let outBestR = bestRVal;
  if (wins.length >= 4 && Math.abs(chosen.scale - 1.0) < 0.0005) {
    const evalWinOff = (w, off) => {
      const nb = w.env.length;
      let s = 0, as = 0;
      for (let b = 0; b < nb; b++) {
        const mi = Math.round((w.start + (b + 0.5) / ACOUSTIC_BIN_HZ + off) * ACOUSTIC_BIN_HZ);
        if (mi >= 0 && mi < maskLen && mask[mi]) { s++; as += w.env[b]; }
      }
      const varS = s - (s * s) / nb;
      return (varS >= 10.0 && s >= 12) ? (as / (w.std * Math.sqrt(varS))) : -1;
    };

    const spanLo = fineOff - 9;
    const spanHi = fineOff + 9;
    const perWin = wins.map(w => {
      const rg = evalWinOff(w, fineOff);
      let bO = fineOff, bR = -99, sR = -99;
      const gList = [];
      for (let o = spanLo; o <= spanHi; o += 0.2) {
        const r = evalWinOff(w, o);
        gList.push({ o, r });
        if (r > bR) { bR = r; bO = o; }
      }
      for (const g of gList) {
        if (Math.abs(g.o - bO) >= 2.5 && g.r > sR) sR = g.r;
      }
      let fO = bO, fR = bR;
      for (let o = bO - 0.6; o <= bO + 0.6; o += 0.05) {
        const r = evalWinOff(w, o);
        if (r > fR) { fR = r; fO = Number(o.toFixed(2)); }
      }
      const lm = fR - Math.max(0, sR);
      const divergent = (
        fR >= 0.34 &&
        lm >= 0.08 &&
        Math.abs(fO - fineOff) >= 0.8 &&
        Math.abs(fO - fineOff) <= 8.5 &&
        (fR - Math.max(0, rg)) >= 0.12
      );
      return { w, rg, fO, fR, lm, divergent };
    });

    const divergentCount = perWin.filter(x => x.divergent).length;
    if (divergentCount >= 2) {
      const trustOff = perWin.map(x => (
        x.divergent
          ? x.fO
          : fineOff
      ));
      let sumPw = 0;
      for (let i = 0; i < perWin.length; i++) {
        sumPw += (trustOff[i] === fineOff ? perWin[i].rg : perWin[i].fR);
      }
      const pwR = sumPw / perWin.length;
      if (pwR >= Math.max(0.32, bestRVal + 0.06)) {
        const buildGapSplit = (tStart, tEnd) => {
          const mid = (tStart + tEnd) * 0.5;
          let bestSplit = mid;
          let bestScore = -1;
          for (let ci = 0; ci < srcCues.length - 1; ci++) {
            const gStart = srcCues[ci].end;
            const gEnd = srcCues[ci + 1].start;
            const gap = gEnd - gStart;
            const gMid = (gStart + gEnd) * 0.5;
            if (gap >= 1.5 && gMid >= tStart && gMid <= tEnd) {
              const distPenalty = Math.abs(gMid - mid) / Math.max(60, (tEnd - tStart) * 0.5);
              const sc = gap - distPenalty;
              if (sc > bestScore) { bestScore = sc; bestSplit = gMid; }
            }
          }
          return bestSplit;
        };

        const rawSegs = perWin.map((x, idx) => ({
          mid: x.w.start + x.w.dur * 0.5,
          off: trustOff[idx]
        }));
        const merged = [rawSegs[0]];
        for (let i = 1; i < rawSegs.length; i++) {
          const prev = merged[merged.length - 1];
          if (Math.abs(rawSegs[i].off - prev.off) < 0.45) {
            prev.off = Number(((prev.off + rawSegs[i].off) * 0.5).toFixed(2));
            prev.midEnd = rawSegs[i].mid;
          } else {
            merged.push({ ...rawSegs[i] });
          }
        }
        if (merged.length >= 2) {
          piecewiseSegments = merged.map((m, idx) => {
            const untilSec = (idx === merged.length - 1)
              ? 1e9
              : buildGapSplit(m.midEnd || m.mid, merged[idx + 1].mid);
            const tf = acousticToBakeTransform(1.0, m.off);
            return { untilSec, bakeScale: tf.bakeScale, bakeOffset: tf.bakeOffset, rawOffset: m.off };
          });
          isPiecewise = true;
          locked = true;
          outBestR = Number(pwR.toFixed(3));
        }
      }
    }
  }

  return {
    ok: true,
    locked,
    isPiecewise,
    piecewiseSegments,
    bestOffset: fineOff,
    bestScale: Number(chosen.scale.toFixed(5)),
    bestR: outBestR,
    zeroR: Number(zeroDet.r.toFixed(3)),
    margin: marginVal,
    posWins: fineDet.posWins,
    spanOk: fineDet.spanOk,
    winsUsed: wins.length
  };
}

function applyAcousticResultToCurrentSub(res, rawCues, isManualReq = false) {
  if (!res || !res.locked || !Array.isArray(rawCues) || rawCues.length < 20) return false;
  const { bakeScale, bakeOffset } = acousticToBakeTransform(res.bestScale, res.bestOffset);
  const needsShift = Boolean(res.isPiecewise) || Math.abs(res.bestOffset) >= 0.20 || Math.abs(res.bestScale - 1.0) >= 0.0006;
  const zeroBase = Math.max(0, Number.isFinite(res.zeroR) ? res.zeroR : 0);
  const rGain = res.bestR - zeroBase;
  const isLargeShift = Math.abs(res.bestOffset) > 15;
  const reqAutoR = isLargeShift ? 0.34 : 0.25;
  const reqAutoMargin = isLargeShift ? 0.075 : 0.045;
  const reqAutoGain = isLargeShift ? 0.12 : 0.055;
  const autoShiftSafe = Boolean(res.isPiecewise)
    ? (res.bestR >= 0.30 && (res.margin || 0) >= 0.055 && rGain >= 0.07)
    : (res.bestR >= reqAutoR && (res.margin || 0) >= reqAutoMargin && rGain >= reqAutoGain);
  const improvesOverZero = Boolean(isManualReq || autoShiftSafe);
  const label = formatAcousticLabel(res.bestOffset, res.bestScale, res.bestR, Boolean(res.isPiecewise));

  if (!isManualReq && needsShift && !autoShiftSafe) {
    setAcousticSyncState('verified', `Tetap 0.0s (r=${Number(res.bestR || 0).toFixed(2)})`, {
      r: res.bestR, margin: res.margin, offset: 0, scale: 1
    });
    acousticLockedStreamSig = getActiveStreamSig();
    acousticLockedSubKey = getActiveSubSyncKey();
    return true;
  }

  if (needsShift && improvesOverZero && (!userManualSubSync || isManualReq)) {
    const baked = bakeCueAlignment(rawCues, bakeScale, bakeOffset, res.piecewiseSegments || null);
    setActiveSubtitleCues(baked, false);
    subtitleSyncOffset = 0.0;
    subtitleSyncRate = 1.0;
    acousticLocalAutoApplied = 0;
    userManualSubSync = false;
    if (typeof syncSubTimingUI === 'function') syncSubTimingUI();
    updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
    setAcousticSyncState('locked', label, { r: res.bestR, margin: res.margin, offset: res.bestOffset, scale: res.bestScale });
    acousticLockedStreamSig = getActiveStreamSig();
    acousticLockedSubKey = getActiveSubSyncKey();
    showToast(label);
    return true;
  }

  setAcousticSyncState('verified', label, { r: res.bestR, margin: res.margin, offset: res.bestOffset, scale: res.bestScale });
  acousticLockedStreamSig = getActiveStreamSig();
  acousticLockedSubKey = getActiveSubSyncKey();
  if (isManualReq) showToast(label);
  return true;
}

function solveLiveRingAlignment(rawCues, appliedSyncOffset = 0) {
  if (!Array.isArray(rawCues) || rawCues.length < 20 || acousticLiveRing.length < 160) {
    return { ok: false, locked: false };
  }
  const runs = [];
  let cur = [acousticLiveRing[0]];
  for (let i = 1; i < acousticLiveRing.length; i++) {
    const prev = acousticLiveRing[i - 1];
    const next = acousticLiveRing[i];
    if (next.t >= prev.t && next.t - prev.t <= 0.45) {
      cur.push(next);
    } else {
      if (cur.length >= 40) runs.push(cur);
      cur = [next];
    }
  }
  if (cur.length >= 40) runs.push(cur);

  const windows = [];
  let totalBins = 0;
  for (const r of runs) {
    const rms = new Float32Array(r.length);
    for (let i = 0; i < r.length; i++) rms[i] = r[i].e;
    const { env, std } = normalizeRmsToSpeechEnv(rms);
    if (std > 1e-4) {
      windows.push({ run: r, env, std });
      totalBins += r.length;
    }
  }
  if (totalBins < 150 || !windows.length) return { ok: false, locked: false };

  const cleanCues = extractSpeechCuesForAlign(rawCues);
  const srcCues = cleanCues.length >= 15 ? cleanCues : rawCues;
  const maxCueEnd = srcCues[srcCues.length - 1]?.end || 0;
  const maxT = Math.max(maxCueEnd, (acousticLiveRing[acousticLiveRing.length - 1]?.t || 0) + Math.abs(appliedSyncOffset || 0));
  const maskLen = Math.ceil((maxT + 200) * ACOUSTIC_BIN_HZ);
  const mask = new Uint8Array(maskLen);
  for (const c of srcCues) {
    const b0 = Math.max(0, Math.floor(c.start * ACOUSTIC_BIN_HZ));
    const b1 = Math.min(maskLen - 1, Math.ceil(c.end * ACOUSTIC_BIN_HZ));
    for (let b = b0; b <= b1; b++) mask[b] = 1;
  }

  const baseShift = Number.isFinite(appliedSyncOffset) ? appliedSyncOffset : 0;
  const evalOff = (off) => {
    let weightedSum = 0;
    let totalW = 0;
    let totalS = 0;
    for (const w of windows) {
      const nb = w.run.length;
      let s = 0;
      let as = 0;
      for (let b = 0; b < nb; b++) {
        const mi = Math.round((w.run[b].t + baseShift + off) * ACOUSTIC_BIN_HZ);
        if (mi >= 0 && mi < maskLen && mask[mi]) {
          s++;
          as += w.env[b];
        }
      }
      const varS = s - (s * s) / nb;
      if (varS >= 14.0 && s >= 16) {
        const r = as / (w.std * Math.sqrt(varS));
        weightedSum += r * nb;
        totalW += nb;
        totalS += s;
      }
    }
    return (totalW >= 180 && totalS >= 24) ? (weightedSum / totalW) : -1;
  };

  const grid = [];
  let bestOff = 0;
  let bestR = -99;
  let secondR = -99;
  for (let off = -45; off <= 45; off += 0.25) {
    const r = evalOff(off);
    grid.push({ off, r });
    if (r > bestR) { bestR = r; bestOff = off; }
  }
  for (const g of grid) {
    if (Math.abs(g.off - bestOff) >= 2.5 && g.r > secondR) secondR = g.r;
  }
  let fineOff = bestOff;
  let fineR = bestR;
  for (let off = bestOff - 0.8; off <= bestOff + 0.8; off += 0.05) {
    const r = evalOff(off);
    if (r > fineR) { fineR = r; fineOff = Number(off.toFixed(2)); }
  }
  const zeroR = evalOff(0);
  const marginVal = Number(Math.max(0, fineR - Math.max(0, secondR)).toFixed(3));
  const bestRVal = Number(fineR.toFixed(3));
  const zeroOk = zeroR > -0.5;
  const liveLocked = zeroOk
    ? (bestRVal >= 0.30 && marginVal >= 0.070 && (bestRVal - Math.max(0, zeroR)) >= 0.07 && totalBins >= 210)
    : (bestRVal >= 0.36 && marginVal >= 0.090 && totalBins >= 260);

  return {
    ok: true,
    locked: liveLocked,
    bestOffset: fineOff,
    bestScale: 1.0,
    bestR: bestRVal,
    zeroR: Number(zeroR.toFixed(3)),
    margin: marginVal,
    bins: totalBins
  };
}

function applyLocalAutoOffsetDelta(deltaSec, rVal, tagPrefix = 'Local Lock') {
  const stepDelta = Math.round(deltaSec * 10) / 10;
  if (!Number.isFinite(stepDelta) || Math.abs(stepDelta) < 0.3) return false;
  subtitleSyncOffset = Math.round(((subtitleSyncOffset || 0) + stepDelta) * 10) / 10;
  acousticLocalAutoApplied = Math.round(((acousticLocalAutoApplied || 0) + stepDelta) * 10) / 10;
  if (typeof syncSubTimingUI === 'function') syncSubTimingUI();
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  const totalFmt = `${subtitleSyncOffset >= 0 ? '+' : ''}${subtitleSyncOffset.toFixed(1)}s`;
  setAcousticSyncState('locked', `${tagPrefix} (${totalFmt}, r=${Number(rVal).toFixed(2)})`, {
    r: rVal, margin: 0, offset: -subtitleSyncOffset, scale: 1
  });
  return true;
}

async function verifyLocalAcousticAtTime(targetTimeSec) {
  const srv = streamServers[currentServerIndex];
  const subKey = getActiveSubSyncKey();
  if (!isPlayerOpen || isTearingDown || !subtitleEnabled || userManualSubSync || currentSubtitleIsSameProvider || !subKey) return false;
  if (acousticLockedSubKey !== subKey) return false;
  if (!canUseTier1HlsAudio(srv) || !acousticWindowCache.mediaPl || acousticWindowCache.url !== srv.url) return false;
  if (!Array.isArray(currentSubtitleCues) || currentSubtitleCues.length < 20) return false;

  const mediaPl = acousticWindowCache.mediaPl;
  acousticLastSeekCheckT = targetTimeSec;
  const ACtx = window.AudioContext || window.webkitAudioContext;
  if (!ACtx) return false;

  const ctrl = new AbortController();
  const actx = new ACtx();
  try {
    const win = await decodeHlsSegmentWindow(mediaPl, Math.max(0, targetTimeSec), new Map(), new Map(), actx, ctrl.signal, 26, 4);
    if (!win || !isPlayerOpen || userManualSubSync || getActiveSubSyncKey() !== subKey) return false;

    const cleanCues = extractSpeechCuesForAlign(currentSubtitleCues);
    const srcCues = cleanCues.length >= 15 ? cleanCues : currentSubtitleCues;
    const maxCueEnd = srcCues[srcCues.length - 1]?.end || 0;
    const maskLen = Math.ceil((Math.max(acousticWindowCache.totalDur || 0, maxCueEnd) + 200) * ACOUSTIC_BIN_HZ);
    const mask = new Uint8Array(maskLen);
    for (const c of srcCues) {
      const b0 = Math.max(0, Math.floor(c.start * ACOUSTIC_BIN_HZ));
      const b1 = Math.min(maskLen - 1, Math.ceil(c.end * ACOUSTIC_BIN_HZ));
      for (let b = b0; b <= b1; b++) mask[b] = 1;
    }

    const baseShift = Number.isFinite(subtitleSyncOffset) ? subtitleSyncOffset : 0;
    const nb = win.env.length;
    const evalLocal = (off) => {
      let s = 0, as = 0;
      for (let b = 0; b < nb; b++) {
        const mi = Math.round((win.start + (b + 0.5) / ACOUSTIC_BIN_HZ + baseShift + off) * ACOUSTIC_BIN_HZ);
        if (mi >= 0 && mi < maskLen && mask[mi]) { s++; as += win.env[b]; }
      }
      const varS = s - (s * s) / nb;
      return (varS >= 16.0 && s >= 22) ? (as / (win.std * Math.sqrt(varS))) : -1;
    };

    const grid = [];
    let bestO = 0, bestR = -99, secondR = -99;
    for (let o = -20; o <= 20; o += 0.2) {
      const r = evalLocal(o);
      grid.push({ o, r });
      if (r > bestR) { bestR = r; bestO = o; }
    }
    for (const g of grid) {
      if (Math.abs(g.o - bestO) >= 2.5 && g.r > secondR) secondR = g.r;
    }
    let fineO = bestO, fineR = bestR;
    for (let o = bestO - 0.6; o <= bestO + 0.6; o += 0.05) {
      const r = evalLocal(o);
      if (r > fineR) { fineR = r; fineO = Number(o.toFixed(2)); }
    }
    const r0 = evalLocal(0);
    const margin = fineR - Math.max(0, secondR);
    if (r0 > -0.5 && fineR >= 0.36 && margin >= 0.085 && (fineR - Math.max(0, r0)) >= 0.14 && Math.abs(fineO) >= 0.40 && Math.abs(fineO) <= 10.0) {
      return applyLocalAutoOffsetDelta(fineO, fineR, 'Local Lock');
    }
    return false;
  } catch {
    return false;
  } finally {
    actx.close().catch(() => {});
  }
}

function startLiveAcousticSampler() {
  clearInterval(acousticLiveTimer);
  acousticLiveTimer = null;
  if (!isPlayerOpen || currentSubtitleIsSameProvider) return;
  const curSrv = streamServers[currentServerIndex];
  if (curSrv && canUseTier1HlsAudio(curSrv) && !acousticTier1Failed) return;
  const initSubKey = getActiveSubSyncKey();
  if (initSubKey && acousticLockedSubKey === initSubKey) return;
  acousticLiveTimer = setInterval(() => {
    const v = getVideoEl();
    if (!isPlayerOpen || isTearingDown || isScrubbing || !v || v.paused || v.ended || v.seeking || v.readyState < 2) return;
    if (!subtitleEnabled || userManualSubSync || !Array.isArray(currentSubtitleCues) || currentSubtitleCues.length < 20) return;
    const subKey = getActiveSubSyncKey();
    if (subKey && acousticLockedSubKey === subKey) {
      clearInterval(acousticLiveTimer);
      acousticLiveTimer = null;
      return;
    }
    if (!enigmaAudioCtx || enigmaAudioCtx.state !== 'running' || !acousticAnalyser || !acousticAnalyserBins) return;
    if (v.muted || v.volume < 0.05) return;

    acousticAnalyser.getFloatFrequencyData(acousticAnalyserBins);
    const binFreq = (enigmaAudioCtx.sampleRate || 48000) / acousticAnalyser.fftSize;
    const b0 = Math.max(1, Math.floor(380 / binFreq));
    const b1 = Math.min(acousticAnalyserBins.length - 1, Math.ceil(2800 / binFreq));
    let sumPow = 0;
    for (let i = b0; i <= b1; i++) {
      const db = acousticAnalyserBins[i];
      if (db > -95) sumPow += Math.pow(10, db * 0.1);
    }
    acousticLiveRing.push({ t: v.currentTime, e: Math.sqrt(sumPow) });
    if (acousticLiveRing.length > 450) acousticLiveRing.shift();

    if (
      !subKey ||
      acousticLiveRing.length < 210 ||
      Date.now() - acousticLastLiveSolveAt < 7000
    ) {
      return;
    }
    acousticLastLiveSolveAt = Date.now();
    const srv = streamServers[currentServerIndex];
    const hasWholeTier1 = Boolean(
      srv && canUseTier1HlsAudio(srv) &&
      acousticWindowCache.url === srv.url &&
      Array.isArray(acousticWindowCache.wins) && acousticWindowCache.wins.length >= 3
    );
    if (!hasWholeTier1) {
      const rawSrc = (Array.isArray(currentSubtitleRawCues) && currentSubtitleRawCues.length >= 20) ? currentSubtitleRawCues : currentSubtitleCues;
      const liveRes = solveLiveRingAlignment(rawSrc, 0);
      if (liveRes.locked) {
        applyAcousticResultToCurrentSub(liveRes, rawSrc, false);
        clearInterval(acousticLiveTimer);
        acousticLiveTimer = null;
      }
    }
  }, 100);
}

async function scheduleAcousticSync({ force = false, isManual = false, anchorTimeSec = -1 } = {}) {
  const srv = streamServers[currentServerIndex];
  const rawCues = (Array.isArray(currentSubtitleRawCues) && currentSubtitleRawCues.length >= 20)
    ? currentSubtitleRawCues
    : currentSubtitleCues;
  if (!isPlayerOpen || !srv || !subtitleEnabled || !Array.isArray(rawCues) || rawCues.length < 20) {
    return false;
  }
  const subKey = getActiveSubSyncKey();
  if (!force && subKey && acousticLockedSubKey === subKey) return true;
  if (!isManual && currentSubtitleIsSameProvider) {
    setAcousticSyncState('verified', 'Sinkron Bawaan Server');
    return true;
  }

  if (!canUseTier1HlsAudio(srv)) {
    const liveRes = solveLiveRingAlignment(rawCues, 0);
    if (liveRes.locked) {
      return applyAcousticResultToCurrentSub(liveRes, rawCues, isManual);
    }
    const secHave = Math.floor(acousticLiveRing.length / 10);
    setAcousticSyncState('listening', secHave >= 5 ? `Live Analisis Audio (${secHave}s/22s)` : 'Menunggu dialog stream...');
    if (isManual) showToast(`Mode Live P2P/MP4: butuh ~${Math.max(5, 22 - secHave)}s audio dialog lagi.`);
    return false;
  }

  const myAcousticSeq = ++acousticSyncSeq;
  if (acousticFetchCtrl) {
    try { acousticFetchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  acousticFetchCtrl = ctrl;
  setAcousticSyncState('analyzing', 'Menganalisis audio stream...');

  try {
    const extracted = await extractHlsAcousticWindows(srv.url, rawCues, ctrl.signal, {
      isManual,
      anchorTimeSec: anchorTimeSec >= 0 ? anchorTimeSec : (getVideoEl()?.currentTime || 0)
    });
    if (ctrl.signal.aborted || !isPlayerOpen || myAcousticSeq !== acousticSyncSeq || getActiveSubSyncKey() !== subKey) {
      return false;
    }
    if (!extracted || !extracted.wins || extracted.wins.length < 3) {
      acousticTier1Failed = true;
      setAcousticSyncState('listening', 'Live Analisis Audio (Fallback)');
      if (typeof startLiveAcousticSampler === 'function') startLiveAcousticSampler();
      if (isManual) showToast('Segmen audio terproteksi — beralih ke analisis Live Audio...');
      return false;
    }

    const res = solveAcousticAlignment(rawCues, extracted.wins, extracted.totalDur || (getVideoEl()?.duration || 0));
    if (res.locked) {
      return applyAcousticResultToCurrentSub(res, rawCues, isManual);
    }
    setAcousticSyncState('unavailable', `Korelasi rendah (r=${res.bestR.toFixed(2)}) — cek sub lain`);
    if (isManual) showToast(`Audio tidak cocok dengan subtitle ini (r=${res.bestR.toFixed(2)}). Coba sumber subtitle lain.`);
    return false;
  } catch (e) {
    if (e && e.name === 'AbortError') return false;
    acousticTier1Failed = true;
    setAcousticSyncState('listening', 'Live Analisis Audio (Standby)');
    if (typeof startLiveAcousticSampler === 'function') startLiveAcousticSampler();
    if (isManual) showToast('Analisis segmen audio gagal — menggunakan pemantauan Live Audio.');
    return false;
  }
}

window.runManualAcousticSync = async function(event) {
  if (event) { event.preventDefault(); event.stopPropagation(); }
  const prevOffset = subtitleSyncOffset || 0.0;
  const prevRate = subtitleSyncRate || 1.0;
  const prevWasManual = Boolean(userManualSubSync);
  userManualSubSync = false;
  acousticLockedStreamSig = '';
  acousticLockedSubKey = '';
  acousticLocalAutoApplied = 0;
  const rawCues = (Array.isArray(currentSubtitleRawCues) && currentSubtitleRawCues.length >= 20)
    ? currentSubtitleRawCues
    : currentSubtitleCues;
  if (!rawCues || rawCues.length < 20) {
    showToast('Pasang subtitle terlebih dahulu untuk disinkronkan dengan audio.');
    return;
  }
  const curPosSec = getVideoEl()?.currentTime || 0;
  showToast('Mencocokkan timestamp subtitle langsung ke sinyal audio...');
  const ok = await scheduleAcousticSync({ force: true, isManual: true, anchorTimeSec: curPosSec });
  if (!ok && (prevWasManual || prevOffset !== 0.0 || prevRate !== 1.0)) {
    subtitleSyncOffset = prevOffset;
    subtitleSyncRate = prevRate;
    userManualSubSync = prevWasManual || Math.abs(prevOffset) >= 0.05 || Math.abs(prevRate - 1.0) >= 0.001;
    if (typeof syncSubTimingUI === 'function') syncSubTimingUI();
    updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  }
};

async function forceTranslateProviderSub() {
  closeAllPlayerMenus();
  const curSrv = streamServers[currentServerIndex];
  const curProv = String(curSrv?.provider || '').toLowerCase();
  const provSub = pickBestProviderEnSub(curProv);
  if (!provSub) {
    showToast('Subtitle sumber tidak tersedia pada server aktif.');
    return;
  }
  const mySeq = ++subtitleReqSeq;
  currentSubIsManual = true;
  if (typeof resetSubOffset === 'function') resetSubOffset(true);
  showToast('Menerjemahkan subtitle bawaan server...');
  const isSameProvSub = Boolean(curProv && provSub.provider && provSub.provider.toLowerCase() === curProv);
  const ok = await applyTranslatedSubtitleUrl(provSub.url, 'Sub: Indo (Terj.)', false, mySeq, {
    menuMode: 'provider-tr',
    skipAutoAcousticSync: isSameProvSub
  });
  if (!ok) showToast('Gagal menerjemahkan subtitle server, coba sumber lain.');
}

async function autoLoadIndonesianSubtitle(opts = {}) {
  if (!activeMedia) return;
  const subPriority = getPref('subPriority') || 'smart';
  if (subPriority === 'off') {
    subtitleEnabled = false;
    autoSubCandidates = [];
    autoSubCandidateIdx = 0;
    updateAltSubButtonUI(null);
    const subLabel = document.getElementById('playerActiveSubName');
    if (subLabel) subLabel.textContent = 'Sub: Off';
    syncSubtitleMenuState('off');
    updateSubtitleDisplay(0);
    setAcousticSyncState('idle', 'Subtitle dimatikan');
    return;
  }

  subtitleEnabled = true;
  const mySeq = ++subtitleReqSeq;
  autoSubInFlightSeq = mySeq;
  try {
    const curSrv = streamServers[currentServerIndex];
    const curProv = String(curSrv?.provider || '').toLowerCase();
    const provMatches = (s) => curProv && s && s.provider && s.provider.toLowerCase() === curProv;

    const provIndoList = providerSubtitles.filter(s =>
      provMatches(s) &&
      !/\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(`${s.lang} ${s.label}`) &&
      /\b(?:indo|ind|id|indonesian)\b/i.test(`${s.lang} ${s.label}`)
    );
    const provEnSame = pickBestProviderEnSub(curProv);

    // 1. Native Indonesian subtitle from active provider (verified against Malay + instant mount; frame-synced to server)
    if (subPriority !== 'opensub' && provIndoList.length > 0) {
      for (const provIndoSame of provIndoList) {
        const ok = await applySubtitle(provIndoSame.url, provIndoSame.label || 'Indonesia', true, true, mySeq, 'provider', { skipAutoAcousticSync: true });
        if (mySeq !== subtitleReqSeq) return;
        if (ok) {
          autoSubCandidates = [{
            url: provIndoSame.url,
            name: provIndoSame.label || 'Indonesia',
            sourceLabel: `${curSrv?.provider || 'Server'} Bawaan`,
            sourceType: 'provider',
            isIndo: true,
            _skipAutoAcousticSync: true,
            cueCount: currentSubtitleCues.length
          }];
          autoSubCandidateIdx = 0;
          updateAltSubButtonUI(autoSubCandidates[0]);
          return;
        }
      }
    }

    // 2. Provider priority OR Anime without native provider ID: translate frame-synced provider English
    const preferProviderTranslateFirst = (subPriority === 'provider') || (subPriority === 'smart' && activeMedia.type === 'anime');
    if (preferProviderTranslateFirst && provEnSame) {
      const ok = await applyTranslatedSubtitleUrl(provEnSame.url, 'Sub: Indo (VTT)', true, mySeq, { menuMode: 'id', skipAutoAcousticSync: true });
      if (ok || mySeq !== subtitleReqSeq) {
        if (ok && isPlayerOpen) {
          autoSubCandidates = [
            {
              url: provEnSame.url,
              name: provEnSame.label || 'English',
              needsTranslation: true,
              isIndo: true,
              menuMode: 'id',
              playerLabel: 'Sub: Indo (VTT)',
              sourceLabel: `${curSrv?.provider || 'Server'} VTT`,
              _skipAutoAcousticSync: true,
              cueCount: currentSubtitleCues.length
            },
            {
              url: provEnSame.url,
              name: provEnSame.label || 'English',
              isIndo: false,
              sourceType: 'provider',
              _skipAutoAcousticSync: true,
              sourceLabel: `${curSrv?.provider || 'Server'} EN`
            }
          ];
          autoSubCandidateIdx = 0;
          updateAltSubButtonUI(autoSubCandidates[0]);
        }
        return;
      }
    }

    // Fire subtitle search & provider reference VTT fetch immediately in parallel (zero waitForVideoDuration stall)
    const hasExactRef = Boolean(provEnSame);
    const refSub = provEnSame || pickBestAnyProviderEnSub(curProv);
    const refUrl = (refSub && subPriority !== 'opensub')
      ? (refSub.url.startsWith('/api/subtitles/')
          ? `${refSub.url}${refSub.url.includes('?') ? '&' : '?'}format=json`
          : `/api/subtitles/vtt?url=${encodeURIComponent(refSub.url)}&format=json`)
      : '';
    const refPromise = refUrl
      ? fetch(refUrl, { signal: AbortSignal.timeout(5500) }).then(r => r.ok ? r.json() : null).catch(() => null)
      : Promise.resolve(null);
    const searchUrl = buildSubSearchUrl('id');
    const searchPromise = searchUrl
      ? fetch(searchUrl, { signal: AbortSignal.timeout(15500) }).then(r => r.ok ? r.json() : null).catch(() => null)
      : Promise.resolve(null);

    const [dId, refData] = await Promise.all([searchPromise, refPromise]);
    if (!isPlayerOpen || mySeq !== subtitleReqSeq) return;
    if (!dId && !refSub) {
      if (!opts?.isRetry && (!currentSubtitleCues || currentSubtitleCues.length === 0)) {
        setTimeout(() => {
          if (isPlayerOpen && !isTearingDown && mySeq === subtitleReqSeq && (!currentSubtitleCues || currentSubtitleCues.length === 0) && (getPref('subPriority') || 'smart') !== 'off') {
            autoLoadIndonesianSubtitle({ isRetry: true });
          }
        }, 1600);
      }
      return;
    }

    const vDurNow = getVideoEl()?.duration || 0;
    const waitedDur = (Number.isFinite(vDurNow) && vDurNow > 60) ? vDurNow : 0;
    const rawRefCues = Array.isArray(refData?.cues) ? refData.cues : [];
    const refEndSec = rawRefCues.length ? (rawRefCues[rawRefCues.length - 1].end || 0) : 0;
    const refDurValid = waitedDur <= 300 || (refEndSec <= waitedDur + 35 && refEndSec >= waitedDur * 0.72);
    const refSpeech = (rawRefCues.length >= 25 && (hasExactRef || refDurValid)) ? rawRefCues : [];

    const list = Array.isArray(dId?.subtitles) ? dId.subtitles : [];
    const queue = [];
    const pushedKeys = new Set();
    const pushCand = (item) => {
      if (!item || !item.url) return;
      const key = `${item.url}|${Boolean(item.needsTranslation)}`;
      if (pushedKeys.has(key)) return;
      pushedKeys.add(key);
      queue.push(item);
    };

    const rawIndoPool = list.filter(s => s.isIndonesian && !s.isCamSync && !s.durationMismatch);
    const tier1Indo = [];
    const tier2Indo = [];
    const tier3Indo = [];

    const topFetchPool = rawIndoPool.slice(0, 3);
    const restPool = rawIndoPool.slice(3);
    if (topFetchPool.length > 0) {
      await Promise.allSettled(topFetchPool.map(async (s) => {
        const jUrl = s.url.startsWith('/api/subtitles/')
          ? `${s.url}${s.url.includes('?') ? '&' : '?'}format=json`
          : `/api/subtitles/vtt?url=${encodeURIComponent(s.url)}&format=json`;
        const resp = await fetch(jUrl, { signal: AbortSignal.timeout(3800) });
        if (!resp.ok) return;
        const j = await resp.json();
        if (Array.isArray(j?.cues) && j.cues.length >= 5) {
          if (!isGenuineIndonesianCues(j.cues)) {
            s._rejectedMalay = true;
          } else if (j.cues.length >= 25) {
            s._prefetchedCues = j.cues;
          }
        }
      }));
      if (!isPlayerOpen || mySeq !== subtitleReqSeq) return;
    }

    const validTopPool = topFetchPool.filter(s => !s._rejectedMalay);

    if (refSpeech.length >= 25 && subPriority !== 'opensub' && validTopPool.length > 0) {
      // Fast pure-math cue-to-ref timing alignment (<2ms, zero segment downloads)
      for (const s of validTopPool) {
        if (Array.isArray(s._prefetchedCues)) {
          const align = computeFullRefAlignment(s._prefetchedCues, refSpeech, hasExactRef);
          if (align) {
            s._alignMed0 = align.zeroStats.med;
            s._alignW040_0 = align.zeroStats.w040;
            s._alignMedBest = align.bestStats.med;
            s._alignW040Best = align.bestStats.w040;
            if (align.isZeroSynced) {
              tier1Indo.push(s);
              continue;
            }
            if (align.isShiftSynced) {
              s._autoOffset = align.bestD;
              s._autoScale = align.bestScale;
              const shiftTag = `${align.bestD >= 0 ? '+' : ''}${align.bestD.toFixed(1)}s`;
              s._autoSyncLabel = `${s.sourceLabel || s.releaseType || 'OpenSubtitles'} (Sync ${shiftTag})`;
              tier2Indo.push(s);
              continue;
            }
            tier3Indo.push(s);
            continue;
          }
        }
        tier3Indo.push(s);
      }
      tier3Indo.push(...restPool);

      tier1Indo.sort((a, b) => ((a._alignMed0 - a._alignW040_0 * 0.25) - (b._alignMed0 - b._alignW040_0 * 0.25)));
      tier2Indo.sort((a, b) => ((a._alignMedBest - a._alignW040Best * 0.25) - (b._alignMedBest - b._alignW040Best * 0.25)));
      tier3Indo.sort((a, b) => (a._alignMed0 ?? 99) - (b._alignMed0 ?? 99));
    } else {
      // Mount best genuine Indonesian subtitle immediately; acoustic verification runs non-blocking after 3.5s
      const prefetchedValid = validTopPool.filter(s => Array.isArray(s._prefetchedCues));
      const unprefetchedValid = validTopPool.filter(s => !Array.isArray(s._prefetchedCues));
      tier1Indo.push(...prefetchedValid, ...unprefetchedValid, ...restPool);
    }

    const toIndoItem = (s) => ({
      ...s,
      isIndo: true,
      sourceType: 'id',
      _deferAcousticSyncMs: 3500,
      sourceLabel: s._autoSyncLabel || s.sourceLabel || s.releaseType || 'OpenSubtitles'
    });

    const pushRefAutoTranslate = () => {
      if (!refSub || subPriority === 'opensub') return;
      pushCand({
        url: refSub.url,
        name: refSub.label || 'English',
        needsTranslation: true,
        isIndo: true,
        menuMode: 'id',
        _deferAcousticSyncMs: 3500,
        playerLabel: 'Sub: Indo (VTT)',
        sourceLabel: `${refSub.provider || curSrv?.provider || 'Server'} VTT`
      });
    };

    const allExtBroken = refSpeech.length >= 25 && tier1Indo.length === 0 && tier2Indo.length === 0
      && (tier3Indo.length === 0 || tier3Indo.every(s => (s._alignMedBest ?? 99) > 1.2 || (s._alignMed0 ?? 99) > 1.5));

    tier1Indo.forEach(s => pushCand(toIndoItem(s)));
    tier2Indo.forEach(s => pushCand(toIndoItem(s)));
    if (hasExactRef || allExtBroken) {
      pushRefAutoTranslate();
    }
    tier3Indo.forEach(s => pushCand(toIndoItem(s)));
    if (!(hasExactRef || allExtBroken)) {
      pushRefAutoTranslate();
    }

    list.filter(s => s.needsTranslation && !s.durationMismatch).slice(0, 2).forEach(s => {
      pushCand({
        ...s,
        isIndo: true,
        _deferAcousticSyncMs: 3500,
        playerLabel: 'Sub: Indo (Auto)',
        sourceLabel: `Auto-Translate ${s.sourceLabel || s.releaseType || 'WEB'}`
      });
    });
    list.filter(s => s.isIndonesian && !s._rejectedMalay).forEach(s => pushCand(toIndoItem(s)));
    if (provEnSame) {
      pushCand({ url: provEnSame.url, name: provEnSame.label || 'English', isIndo: false, sourceType: 'provider', sourceLabel: `${curSrv?.provider || 'Server'} EN`, _deferAcousticSyncMs: 3500 });
    }
    list.filter(s => s.isEnglish && !s.needsTranslation).slice(0, 2).forEach(s => {
      pushCand({ ...s, isIndo: false, sourceType: 'en', sourceLabel: `${s.sourceLabel || 'OpenSub'} EN`, _deferAcousticSyncMs: 3500 });
    });

    autoSubCandidates = queue;
    autoSubCandidateIdx = 0;

    for (let i = 0; i < queue.length; i++) {
      const cand = queue[i];
      const ok = await applyCandidateSubtitle(cand, true, mySeq);
      if (mySeq !== subtitleReqSeq || !isPlayerOpen) return;
      if (ok) {
        autoSubCandidateIdx = i;
        updateAltSubButtonUI({ ...cand, cueCount: currentSubtitleCues.length || cand.cueCount });
        return;
      }
    }
    if (mySeq === subtitleReqSeq) {
      updateAltSubButtonUI(null);
      if (!opts?.isRetry && isPlayerOpen && !isTearingDown && (!currentSubtitleCues || currentSubtitleCues.length === 0) && (getPref('subPriority') || 'smart') !== 'off') {
        setTimeout(() => {
          if (isPlayerOpen && !isTearingDown && mySeq === subtitleReqSeq && (!currentSubtitleCues || currentSubtitleCues.length === 0) && (getPref('subPriority') || 'smart') !== 'off') {
            autoLoadIndonesianSubtitle({ isRetry: true });
          }
        }, 1800);
      }
    }
  } catch {}
  finally {
    if (autoSubInFlightSeq === mySeq) autoSubInFlightSeq = 0;
  }
}

const CLIENT_SUB_PROMO_RE = /(?:\*?\s*open[*_.\s-]*sub(?:titles)?|\*?\s*sub[*_.\s-]*dl\b|opensubtitles\.(org|com)|osdb\.link|subscene\.com|yifysubtitles|subdl\.com|freepalestina|\brawe\b|advertise your product|become vip member|remove all ads|please rate this subtitle|downloaded from)/i;

function decodeClientEntities(str) {
  return String(str || '')
    .replace(/&amp;/gi, '&')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&nbsp;/gi, ' ');
}

function filterReadableClientCues(cues) {
  if (!Array.isArray(cues) || !cues.length) return [];
  const sampleMax = Math.min(cues.length, 30);
  const step = Math.max(1, Math.floor(cues.length / sampleMax));
  let sampled = 0, bad = 0;
  for (let i = 0; i < cues.length && sampled < sampleMax; i += step) {
    sampled++;
    const lines = String(cues[i]?.text || '').split('\n').map(x => x.trim()).filter(Boolean);
    const isCipher = lines.some(l => l.length >= 20 && l.length % 4 === 0 && !/\s/.test(l) && /^[A-Za-z0-9+/]+={0,2}$/.test(l) && (/[+/=]/.test(l) || (/[A-Z]/.test(l) && /[a-z]/.test(l) && /\d/.test(l))));
    const isCorrupt = lines.some(l => l.includes('\uFFFD') || /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/.test(l));
    if (isCipher || isCorrupt) bad++;
  }
  if ((sampled <= 2 && bad > 0) || (sampled > 2 && bad / sampled >= 0.35)) return [];
  return cues;
}

// Parse .srt, .vtt, and .ass/.ssa subtitle formats smoothly on client
function parseSubtitlesClient(content) {
  if (!content) return [];
  const normalized = content.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n');

  // ASS / SSA dialogue support
  if (/^\[Script Info\]/im.test(normalized) || /^Dialogue:\s/im.test(normalized)) {
    let formatCols = ['layer', 'start', 'end', 'style', 'name', 'marginl', 'marginr', 'marginv', 'effect', 'text'];
    const assCues = [];
    for (const line of normalized.split('\n')) {
      const trimmedLine = line.trim();
      if (/^Format:\s*/i.test(trimmedLine) && trimmedLine.toLowerCase().includes('text')) {
        formatCols = trimmedLine.slice(trimmedLine.indexOf(':') + 1).split(',').map(x => x.trim().toLowerCase());
        continue;
      }
      if (!/^Dialogue:\s*/i.test(trimmedLine)) continue;
      const payload = trimmedLine.slice(trimmedLine.indexOf(':') + 1);
      const colCount = Math.max(2, formatCols.length);
      const parts = [];
      let cursor = 0;
      for (let ci = 0; ci < colCount - 1; ci++) {
        const comma = payload.indexOf(',', cursor);
        if (comma === -1) break;
        parts.push(payload.slice(cursor, comma));
        cursor = comma + 1;
      }
      parts.push(payload.slice(cursor));
      if (parts.length < colCount) continue;
      const parseAssT = (ts) => {
        const m = String(ts || '').trim().match(/(\d+):(\d+):(\d+(?:\.\d+)?)/);
        return m ? parseInt(m[1], 10) * 3600 + parseInt(m[2], 10) * 60 + parseFloat(m[3]) : 0;
      };
      const startIdx = formatCols.indexOf('start') >= 0 ? formatCols.indexOf('start') : 1;
      const endIdx = formatCols.indexOf('end') >= 0 ? formatCols.indexOf('end') : 2;
      const textIdx = formatCols.indexOf('text') >= 0 ? formatCols.indexOf('text') : (colCount - 1);
      const start = parseAssT(parts[startIdx]);
      const end = parseAssT(parts[endIdx]);
      const rawBody = String(parts[textIdx] || '');
      if (/\{[^}]*\\p[1-9][^}]*\}/.test(rawBody)) continue;
      const rawTxt = decodeClientEntities(rawBody.replace(/\{[^}]*\}/g, '').replace(/<[^>]*>/g, '').replace(/\\h/gi, ' ').replace(/\\[Nn]/g, '\n')).trim();
      if (rawTxt && !CLIENT_SUB_PROMO_RE.test(rawTxt) && end > start) assCues.push({ start, end, text: rawTxt });
    }
    if (assCues.length) return filterReadableClientCues(assCues);
  }

  const cues = [];
  const parseTs = (t) => {
    const p = String(t || '').trim().replace(',', '.').split(':');
    if (p.length === 3) return parseFloat(p[0]) * 3600 + parseFloat(p[1]) * 60 + parseFloat(p[2]);
    if (p.length === 2) return parseFloat(p[0]) * 60 + parseFloat(p[1]);
    return 0;
  };

  for (const block of normalized.split(/\n\s*\n/)) {
    const lines = block.trim().split('\n');
    if (/^(?:WEBVTT|NOTE)(?:\s|$)/i.test(lines[0] || '')) continue;
    const tIdx = lines.findIndex(l => l.includes('-->'));
    if (tIdx === -1) continue;
    const [sStr, eStr] = lines[tIdx].split('-->').map(s => s.trim().split(/\s+/)[0]);
    const start = parseTs(sStr);
    const end = parseTs(eStr);
    const rawJoin = lines.slice(tIdx + 1).join('\n');
    if (CLIENT_SUB_PROMO_RE.test(rawJoin)) continue;
    const rawLines = lines.slice(tIdx + 1).map(l => decodeClientEntities(l.replace(/\{[^}]*\}/g, '').replace(/<[^>]*>/g, '').replace(/\\h/gi, ' ').replace(/\\[Nn]/g, '\n')).trim()).filter(Boolean);
    const distinct = [];
    for (const tl of rawLines) {
      if (!distinct.some(d => d.toLowerCase() === tl.toLowerCase())) distinct.push(tl);
    }
    const txt = distinct.join('\n');
    if (txt && end > start) cues.push({ start, end, text: txt });
  }
  return filterReadableClientCues(cues);
}

function setupKeyboardShortcuts() {
  document.addEventListener('keydown', (e) => {
    const tag = (e.target && e.target.tagName) ? e.target.tagName.toLowerCase() : '';
    const inputType = tag === 'input' ? String(e.target.type || '').toLowerCase() : '';
    if (tag === 'textarea' || tag === 'select' || (tag === 'input' && !['range', 'button', 'checkbox', 'submit'].includes(inputType))) {
      return;
    }
    if (inputType === 'range' && ['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(e.key)) {
      return;
    }

    if (e.key === '/' && !isPlayerOpen) {
      e.preventDefault();
      focusSearch();
      return;
    }

    if (!isPlayerOpen) {
      if (e.key === 'Escape') {
        closeSubtitleModal();
        closeDetailModal();
      }
      return;
    }

    if (e.key !== 'Escape' && getPref('shortcuts') === '0') return;

    switch (e.key) {
      case ' ':
      case 'k':
      case 'K':
        e.preventDefault();
        togglePlayPause();
        break;
      case 'ArrowLeft':
      case 'j':
      case 'J':
        e.preventDefault();
        seekRelative(-10);
        break;
      case 'ArrowRight':
      case 'l':
      case 'L':
        e.preventDefault();
        seekRelative(10);
        break;
      case 'ArrowUp':
        e.preventDefault();
        setPlayerVolume((getVideoEl()?.volume ?? 1) + 0.1);
        break;
      case 'ArrowDown':
        e.preventDefault();
        setPlayerVolume((getVideoEl()?.volume ?? 1) - 0.1);
        break;
      case 'm':
      case 'M':
        e.preventDefault();
        toggleMutePlayer();
        break;
      case 'f':
      case 'F':
        e.preventDefault();
        toggleFullscreenPlayer();
        break;
      case 'c':
      case 'C':
        e.preventDefault();
        toggleSubtitleDisplay();
        break;
      case 'a':
      case 'A':
        e.preventDefault();
        if (typeof cyclePlayerAspectMode === 'function') cyclePlayerAspectMode();
        break;
      case 'u':
      case 'U':
        e.preventDefault();
        if (typeof cyclePlayerUpscaler === 'function') cyclePlayerUpscaler();
        break;
      case 'n':
      case 'N':
        if (hasNextEpisode()) nextEpisode();
        break;
      case 'p':
      case 'P':
        prevEpisode();
        break;
      case 'g':
        e.preventDefault();
        if (typeof adjustSubOffset === 'function') adjustSubOffset(-0.2);
        break;
      case 'G':
        e.preventDefault();
        if (typeof adjustSubOffset === 'function') adjustSubOffset(-1.0);
        break;
      case 'h':
        e.preventDefault();
        if (typeof adjustSubOffset === 'function') adjustSubOffset(0.2);
        break;
      case 'H':
        e.preventDefault();
        if (typeof adjustSubOffset === 'function') adjustSubOffset(1.0);
        break;
      case 'Escape':
        e.preventDefault();
        const subModal = document.getElementById('subtitleSearchModal');
        const epDrawer = document.getElementById('playerEpisodeDrawer');
        if (subModal && subModal.style.display !== 'none') {
          closeSubtitleModal();
        } else if (epDrawer && epDrawer.style.display !== 'none' && typeof togglePlayerEpisodeDrawer === 'function') {
          togglePlayerEpisodeDrawer();
        } else {
          closePlayer();
        }
        break;
    }
  });
}

// Dismiss open player dropdowns when clicking outside
document.addEventListener('click', (e) => {
  if (!isPlayerOpen) return;
  if (!e.target.closest('.player-menu-box')) closeAllPlayerMenus();
});
