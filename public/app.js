/**
 * ENIGMA — 100% AUTHENTIC NETFLIX DESKTOP ENGINE
 * Full Cinema Architecture, Micro-interactions & Zero-Lag Playback
 */

// =========================================================
// GLOBAL STATE & STORAGE & MEDIA REGISTRY
// =========================================================
window.mediaRegistry = new Map();

function mediaKey(itemOrId, type) {
  if (itemOrId && typeof itemOrId === 'object') {
    return `${itemOrId.type || 'media'}:${itemOrId.id}`;
  }
  return type ? `${type}:${itemOrId}` : String(itemOrId);
}

function isSameMedia(a, b) {
  return Boolean(a && b && String(a.id) === String(b.id) && (!a.type || !b.type || a.type === b.type));
}

function registerMedia(item) {
  if (item && item.id) {
    window.mediaRegistry.set(mediaKey(item), item);
    window.mediaRegistry.set(String(item.id), item);
  }
}

function getMedia(id, type) {
  return (type && window.mediaRegistry.get(mediaKey(id, type))) || window.mediaRegistry.get(String(id));
}

function openDetailModalById(id, type) {
  const item = getMedia(id, type);
  if (item) openDetailModal(item);
}


let activeMedia = null;
let currentSeason = 1;
let currentEpisode = 1;
let totalEpisodes = 12;
let streamServers = [];
let currentServerIndex = 0;

const prewarmCache = new Map();
const prewarmInFlight = new Map();
let categoryRowsCtrl = null;
let isCategoryLoadingMore = false;

function safeCssUrl(raw) {
  const s = String(raw || '').trim();
  if (!s || /^(?:javascript|data:text|vbscript):/i.test(s)) return '';
  return s.replace(/['"()\\\r\n]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);
}

function buildServersApiUrl(item, season = 1, ep = 1) {
  if (!item) return '';
  const sameModal = typeof currentModalItem !== 'undefined' && isSameMedia(currentModalItem, item);
  const tmdbVal = item.tmdb_id || (sameModal ? currentModalItem.tmdb_id : '');
  const malVal = item.idMal || (sameModal ? currentModalItem.idMal : '');
  const imdbVal = item.imdb_id || (sameModal ? currentModalItem.imdb_id : '');
  const origVal = item.original_language || item.origLang || (sameModal ? (currentModalItem.original_language || currentModalItem.origLang) : '') || '';
  const srcVal = item.source || (sameModal ? currentModalItem.source : '') || '';
  const qPref = (typeof getEnigmaPref === 'function' ? getEnigmaPref('qualityPref') : null) || '1080p';
  const titleParam = encodeURIComponent(item.title || '');
  const tmdbParam = tmdbVal ? `&tmdb_id=${encodeURIComponent(tmdbVal)}` : '';
  const malParam = malVal ? `&mal_id=${encodeURIComponent(malVal)}` : '';
  const imdbParam = imdbVal ? `&imdb_id=${encodeURIComponent(imdbVal)}` : '';
  const origParam = origVal ? `&orig_lang=${encodeURIComponent(origVal)}` : '';
  const srcParam = srcVal ? `&source=${encodeURIComponent(srcVal)}` : '';
  const qParam = `&quality=${encodeURIComponent(qPref)}`;
  return `/api/servers?type=${encodeURIComponent(item.type)}&id=${encodeURIComponent(item.id)}&title=${titleParam}&year=${encodeURIComponent(item.year || '')}&season=${season}&episode=${ep}${tmdbParam}${malParam}${imdbParam}${origParam}${srcParam}${qParam}`;
}

function getPrewarmKey(item, season = 1, ep = 1) {
  const qPref = (typeof getEnigmaPref === 'function' ? getEnigmaPref('qualityPref') : null) || '1080p';
  return item ? `${item.type || 'media'}:${item.id}:${season}:${ep}:${qPref}` : '';
}

function prewarmMediaStreams(item, season = 1, ep = 1) {
  const key = getPrewarmKey(item, season, ep);
  const url = buildServersApiUrl(item, season, ep);
  if (!key || !url) return null;

  const cached = prewarmCache.get(key);
  if (cached && (Date.now() - cached.ts < 150000)) return Promise.resolve(cached.data);
  if (prewarmInFlight.has(key)) return prewarmInFlight.get(key);

  const p = fetch(url, { priority: 'low' })
    .then(r => (r.ok ? r.json() : null))
    .then((data) => {
      if (data && Array.isArray(data.servers) && data.servers.length > 0) {
        prewarmCache.set(key, { ts: Date.now(), data });
        const topSrv = data.servers[0];
        if (!document.documentElement.classList.contains('player-open') && topSrv?.url && String(topSrv.url).includes('/api/proxy')) {
          fetch(`/api/warm-stream?url=${encodeURIComponent(topSrv.url)}`, { priority: 'low' }).catch(() => {});
        }
        if (prewarmCache.size > 16) {
          const oldest = prewarmCache.keys().next().value;
          if (oldest) prewarmCache.delete(oldest);
        }
      }
      return data;
    })
    .catch(() => null)
    .finally(() => {
      if (prewarmInFlight.get(key) === p) prewarmInFlight.delete(key);
    });

  prewarmInFlight.set(key, p);
  return p;
}

async function getOrFetchServersData(item, season, ep, signal) {
  const key = getPrewarmKey(item, season, ep);
  const cached = prewarmCache.get(key);
  if (cached && (Date.now() - cached.ts < 150000)) return cached.data;

  const inflight = prewarmInFlight.get(key);
  if (inflight) {
    const data = await new Promise((resolve, reject) => {
      if (signal?.aborted) return reject(new DOMException('Aborted', 'AbortError'));
      const onAbort = () => reject(new DOMException('Aborted', 'AbortError'));
      if (signal) signal.addEventListener('abort', onAbort, { once: true });
      inflight.then((d) => {
        if (signal) signal.removeEventListener('abort', onAbort);
        resolve(d);
      }).catch((e) => {
        if (signal) signal.removeEventListener('abort', onAbort);
        reject(e);
      });
    });
    if (data && Array.isArray(data.servers)) return data;
  }

  const url = buildServersApiUrl(item, season, ep);
  const res = await fetch(url, { signal });
  const data = await res.json();
  if (data && Array.isArray(data.servers) && data.servers.length > 0) {
    prewarmCache.set(key, { ts: Date.now(), data });
    if (prewarmCache.size > 16) {
      const oldest = prewarmCache.keys().next().value;
      if (oldest) prewarmCache.delete(oldest);
    }
  }
  return data;
}
let episodesCache = {};

// Active Subtitle Engine State
let currentSubtitleCues = [];
let currentSubtitleRawCues = [];
let currentSubtitleUrl = '';
let currentSubtitleLang = '';
let subtitleSyncOffset = 0.0;
let subtitleSyncRate = 1.0;
let userManualSubSync = false;
let subtitleFontSize = 'md';
let subtitleEnabled = true;

let modalDetailsCtrl = null;
let playerDetailsCtrl = null;
let categoryFetchCtrl = null;
let liveSearchCtrl = null;
let catalogSearchCtrl = null;
let subSearchCtrl = null;

function escapeHtml(str) {
  return String(str == null ? '' : str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

const ENIGMA_PREF_DEFS = {
  qualityPref:      { storageKey: 'enigma_pref_quality',          def: '1080p',  el: 'settingQualityPref',   type: 'select', label: 'Resolusi default' },
  bufferMode:       { storageKey: 'enigma_pref_bufferMode',       def: 'stable', el: 'settingBufferMode',    type: 'select', label: 'Mode buffer anti-freeze' },
  pictureMode:      { storageKey: 'enigma_pref_pictureMode',      def: 'cinema', el: 'settingPictureMode',   type: 'select', label: 'Profil gambar video' },
  statsHud:         { storageKey: 'enigma_pref_statsHud',         def: '0',      el: 'settingStatsHud',      type: 'toggle', label: 'Info resolusi HUD' },
  audioProfile:     { storageKey: 'enigma_pref_audioProfile',     def: 'cinema', el: 'settingAudioProfile',  type: 'select', label: 'Profil audio DSP' },
  audioNorm:        { storageKey: 'enigma_pref_audioNorm',        def: '1',      el: 'settingAudioNorm',     type: 'toggle', label: 'Normalisasi volume' },
  audioBoost:       { storageKey: 'enigma_pref_audioBoost',       def: '1.0',    el: 'settingAudioBoost',    type: 'select', label: 'Penguat volume master' },
  subPriority:      { storageKey: 'enigma_pref_subPriority',      def: 'smart',  el: 'settingSubPriority',   type: 'select', label: 'Prioritas auto-subtitle' },
  subSize:          { storageKey: 'enigma_pref_sub_size',         def: 'md',     el: 'settingSubSize',       type: 'select', label: 'Ukuran teks subtitle' },
  subStyle:         { storageKey: 'enigma_pref_subStyle',         def: 'box',    el: 'settingSubStyle',      type: 'select', label: 'Gaya latar subtitle' },
  subPosition:      { storageKey: 'enigma_pref_subPosition',      def: 'low',    el: 'settingSubPosition',   type: 'select', label: 'Posisi subtitle' },
  autoHideDuration: { storageKey: 'enigma_pref_autoHideDuration', def: '3500',   el: 'settingAutoHidePref',  type: 'select', label: 'Durasi auto-hide kontrol' },
  autoSkipIntro:    { storageKey: 'enigma_pref_autoSkipIntro',    def: '0',      el: 'settingAutoSkipIntro', type: 'toggle', label: 'Otomatis lewati intro' },
  autoNextEp:       { storageKey: 'enigma_pref_autoNextEp',       def: '1',      el: 'settingAutoNextEp',    type: 'toggle', label: 'Auto-next episode' },
  autoResume:       { storageKey: 'enigma_pref_autoResume',       def: '1',      el: 'settingAutoResume',    type: 'toggle', label: 'Auto-resume tontonan' },
  shortcuts:        { storageKey: 'enigma_pref_shortcuts',        def: '1',      el: 'settingShortcuts',     type: 'toggle', label: 'Pintasan keyboard' }
};

function getEnigmaPref(key) {
  const spec = ENIGMA_PREF_DEFS[key];
  if (!spec) return null;
  try {
    const v = localStorage.getItem(spec.storageKey);
    return (v !== null && v !== '') ? v : spec.def;
  } catch {
    return spec.def;
  }
}

function getCurrentSubSyncKey() {
  if (!activeMedia || !activeMedia.id) return '';
  const curSrv = (typeof streamServers !== 'undefined' && Array.isArray(streamServers)) ? streamServers[currentServerIndex] : null;
  const prov = String(curSrv?.provider || '').toLowerCase().replace(/[^a-z0-9]/g, '') || 'def';
  if (activeMedia.type === 'movie') return `movie_${activeMedia.id}_${prov}`;
  return `${activeMedia.type || 'series'}_${activeMedia.id}_s${currentSeason || 1}_e${currentEpisode || 1}_${prov}`;
}

function loadSavedSubSyncMap() {
  try {
    const raw = localStorage.getItem('enigma_sub_sync_v1');
    const parsed = raw ? JSON.parse(raw) : {};
    return (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) ? parsed : {};
  } catch {
    return {};
  }
}

function syncSubTimingUI() {
  const formatted = (subtitleSyncOffset >= 0 ? '+' : '') + subtitleSyncOffset.toFixed(1) + 's';
  const valEl = document.getElementById('subOffsetVal');
  const quickEl = document.getElementById('quickSubOffsetVal');
  if (valEl) valEl.textContent = formatted;
  if (quickEl) quickEl.textContent = formatted;

  const rateBtns = [
    ['quickSubRateNormal', Math.abs((subtitleSyncRate || 1) - 1.0) < 0.005],
    ['quickSubRateSlow',   Math.abs((subtitleSyncRate || 1) - 0.959) < 0.005],
    ['quickSubRateFast',   Math.abs((subtitleSyncRate || 1) - 1.0427) < 0.005]
  ];
  rateBtns.forEach(([id, isAct]) => {
    const el = document.getElementById(id);
    if (el) el.classList.toggle('active', isAct);
  });
}

function persistCurrentSubSync() {
  const key = getCurrentSubSyncKey();
  if (!key) return;
  try {
    const map = loadSavedSubSyncMap();
    if (Math.abs(subtitleSyncOffset) < 0.05 && Math.abs((subtitleSyncRate || 1) - 1) < 0.001) {
      delete map[key];
    } else {
      map[key] = {
        offset: subtitleSyncOffset,
        rate: subtitleSyncRate || 1.0,
        subUrl: currentSubtitleUrl || '',
        ts: Date.now()
      };
      const entries = Object.entries(map).sort((a, b) => (b[1]?.ts || 0) - (a[1]?.ts || 0)).slice(0, 80);
      localStorage.setItem('enigma_sub_sync_v1', JSON.stringify(Object.fromEntries(entries)));
      return;
    }
    localStorage.setItem('enigma_sub_sync_v1', JSON.stringify(map));
  } catch {}
}

function hasSavedSubSyncEntry(forSubUrl = '') {
  const key = getCurrentSubSyncKey();
  const entry = (key && forSubUrl) ? loadSavedSubSyncMap()[key] : null;
  return Boolean(
    entry && entry.subUrl && entry.subUrl === forSubUrl &&
    ((Number.isFinite(entry.offset) && Math.abs(entry.offset) >= 0.05) || (Number.isFinite(entry.rate) && Math.abs(entry.rate - 1.0) >= 0.001))
  );
}

function loadSubtitleSyncForMedia(forSubUrl = '') {
  const key = getCurrentSubSyncKey();
  const entry = (key && forSubUrl) ? loadSavedSubSyncMap()[key] : null;
  const matched = Boolean(entry && entry.subUrl && entry.subUrl === forSubUrl);
  subtitleSyncOffset = (matched && Number.isFinite(entry.offset)) ? Math.round(entry.offset * 10) / 10 : 0.0;
  subtitleSyncRate = (matched && Number.isFinite(entry.rate) && entry.rate > 0.8 && entry.rate < 1.2) ? entry.rate : 1.0;
  userManualSubSync = Boolean(matched && (Math.abs(subtitleSyncOffset) >= 0.05 || Math.abs(subtitleSyncRate - 1.0) >= 0.001));
  syncSubTimingUI();
}

function buildDetailsUrl(item, season = 1) {
  const srcParam = item?.source === 'tmdb'
    ? `&source=tmdb&media_type=${encodeURIComponent(item.media_type || (item.seasons_count || item.seasons ? 'tv' : 'movie'))}`
    : '';
  return `/api/details?type=${encodeURIComponent(item.type)}&id=${encodeURIComponent(item.id)}&season=${encodeURIComponent(season)}${srcParam}`;
}
let allFetchedSubtitles = [];
let activeSubFilterLang = '';
let currentVideoTime = 0;

let currentActiveTab = 'all';
let savedScrollY = 0;
let fallbackTimer = null;

let spotlightItems = [];
let currentSpotlightIndex = 0;
let carouselTimer = null;
let activeTrendingTab = 'all';

let trendingData = { all: [], movies: [], tv: [], top10: [] };
let categoryItems = [];
let categoryPage = 1;
let currentCategoryType = 'anime';
let currentCategory = 'anime';
let currentGenre = '';
let currentSort = 'popular';
let genresByCategory = { movie: [], tv: [], anime: [] };
let isPlayerOpen = false;
let currentModalItem = null;

const CLEAN_POSTER_SVG = "data:image/svg+xml;charset=utf-8,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 500 750' width='500' height='750'%3E%3Crect width='500' height='750' fill='%23181818'/%3E%3Cg fill='%23282828'%3E%3Crect x='190' y='325' width='120' height='100' rx='8'/%3E%3Cpolygon points='240,355 270,375 240,395' fill='%23555555'/%3E%3C/g%3E%3C/svg%3E";

function handlePosterError(img, rawUrl, title) {
  if (!img) return;
  if (!img.dataset.proxyTried && rawUrl && /^https:\/\//i.test(rawUrl)) {
    img.dataset.proxyTried = '1';
    img.src = `/api/img?url=${encodeURIComponent(rawUrl)}`;
    return;
  }
  img.onerror = null;
  const safeTxt = String(title || 'ENIGMA').slice(0, 26).replace(/[&<>'"]/g, '');
  const svg = `<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 500 750' width='500' height='750'><defs><linearGradient id='g' x1='0' y1='0' x2='0' y2='1'><stop offset='0%' stop-color='%23261316'/><stop offset='100%' stop-color='%23121214'/></linearGradient></defs><rect width='500' height='750' fill='url(%23g)'/><text x='250' y='345' text-anchor='middle' fill='%23e50914' font-family='sans-serif' font-size='44' font-weight='900'>ENIGMA</text><text x='250' y='405' text-anchor='middle' fill='%23d4d4d8' font-family='sans-serif' font-size='22' font-weight='600'>${safeTxt}</text></svg>`;
  img.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
}

function getStorage(key, def = []) {
  try {
    const d = localStorage.getItem(key);
    return d ? JSON.parse(d) : def;
  } catch (e) {
    return def;
  }
}

function setStorage(key, val) {
  try {
    localStorage.setItem(key, JSON.stringify(val));
  } catch (e) {}
}

// =========================================================
// INITIALIZATION
// =========================================================
document.addEventListener('DOMContentLoaded', () => {
  initApp();
});

async function initApp() {
  setupNavbarScroll();
  setupSearch();
  setupKeyboardShortcuts();
  
  // Load initial content
  loadTrending();
  loadAnimeRow();
  loadMoviesRow();
  loadDrakorRow();
  loadSeriesRow();
  sanitizeHistoryStorage();
  renderHistoryRow();
  renderFavoritesRow();
  loadGenres();
  fetch('/api/version')
    .then(r => r.json())
    .then(d => {
      if (d?.version) {
        const el = document.getElementById('appVersionDesc');
        if (el) el.textContent = `Versi ${d.version} — Build Desktop`;
        document.querySelectorAll('.settings-badge-pill').forEach(pill => {
          pill.textContent = `v${d.version}`;
        });
        const badgeSpan = document.querySelector('.settings-page-badge span:last-child');
        if (badgeSpan) badgeSpan.textContent = `Sistem Siap · v${d.version}`;
      }
    })
    .catch(() => {});
}

function setupNavbarScroll() {
  const nav = document.getElementById('mainNavbar');
  let ticking = false;
  window.addEventListener('scroll', () => {
    if (!ticking) {
      window.requestAnimationFrame(() => {
        if (window.scrollY > 40) {
          nav.classList.add('scrolled');
        } else {
          nav.classList.remove('scrolled');
        }
        ticking = false;
      });
      ticking = true;
    }
  }, { passive: true });
}

// =========================================================
// ROUTING & NAVIGATION
// =========================================================
function navigateTo(tab) {
  const searchSec = document.getElementById('searchResultsSection');

  // If user is already on this tab and not coming from search, do NOT scroll or reset!
  if (currentActiveTab === tab && searchSec.style.display === 'none') {
    return;
  }
  currentActiveTab = tab;
  if (tab !== 'anime' && tab !== 'drakor' && typeof scheduleClockTimer !== 'undefined' && scheduleClockTimer) {
    clearInterval(scheduleClockTimer);
    scheduleClockTimer = null;
  }
  if (categoryRowsCtrl) {
    try { categoryRowsCtrl.abort(); } catch {}
    categoryRowsCtrl = null;
  }
  isCategoryLoadingMore = false;

  // Update navbar active state
  document.querySelectorAll('.nav-link-btn').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.tab === tab);
  });

  const catalog = document.getElementById('catalogViews');
  const catPage = document.getElementById('categoryPageView');
  const settingsPage = document.getElementById('settingsPageView');
  const catTitle = document.getElementById('categoryPageTitle');
  const catCount = document.getElementById('categoryPageCount');
  const filterToolbar = document.getElementById('categoryFiltersToolbar');

  searchSec.style.display = 'none';

  if (tab === 'settings') {
    catalog.style.display = 'none';
    catPage.style.display = 'none';
    if (settingsPage) {
      settingsPage.style.display = 'block';
      updateSettingsPageUI();
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
    return;
  }

  if (settingsPage) settingsPage.style.display = 'none';

  if (tab === 'all') {
    catalog.style.display = 'block';
    catPage.style.display = 'none';
    window.scrollTo({ top: 0, behavior: 'instant' });
    renderHistoryRow();
    renderFavoritesRow();
    return;
  }

  // Category Pages
  catalog.style.display = 'none';
  catPage.style.display = 'block';
  window.scrollTo({ top: 0, behavior: 'instant' });

  const newSec = document.getElementById('categoryRowNewSection');
  const popSec = document.getElementById('categoryRowPopSection');
  const schedSec = document.getElementById('animeScheduleSection');

  if (tab === 'favorites') {
    if (newSec) newSec.style.display = 'none';
    if (popSec) popSec.style.display = 'none';
    if (schedSec) schedSec.style.display = 'none';
    catTitle.textContent = 'Daftar Saya';
    catCount.textContent = 'Disimpan';
    filterToolbar.style.display = 'none';
    document.getElementById('categoryLoadMore').style.display = 'none';
    renderFavoritesPage();
  } else if (tab === 'history') {
    if (newSec) newSec.style.display = 'none';
    if (popSec) popSec.style.display = 'none';
    if (schedSec) schedSec.style.display = 'none';
    catTitle.textContent = 'Riwayat Nonton';
    catCount.textContent = 'Aktivitas Terakhir';
    filterToolbar.style.display = 'none';
    document.getElementById('categoryLoadMore').style.display = 'none';
    renderHistoryPage();
  } else {
    filterToolbar.style.display = 'flex';
    document.getElementById('categoryLoadMore').style.display = 'flex';
    currentCategoryType = tab;
    currentCategory = tab;
    categoryPage = 1;
    categoryItems = [];
    currentGenre = '';
    currentSort = 'popular';
    const sortSel = document.getElementById('sortSelect');
    if (sortSel) sortSel.value = 'popular';
    populateGenreSelect(tab);

    const names = {
      anime: 'Koleksi Anime Lengkap',
      movies: 'Film Bioskop Blockbuster',
      drakor: 'Drama Korea & Asia',
      series: 'Series Barat Populer'
    };
    catTitle.textContent = names[tab] || 'Katalog';
    catCount.textContent = 'Koleksi Lengkap';

    // Load dedicated Showcase Rows (Rilis Baru & Paling Populer) matching homepage
    loadCategoryRows(tab);

    fetchCategoryItems(false);
  }
}

async function loadCategoryRows(tab) {
  const newSec = document.getElementById('categoryRowNewSection');
  const newTitle = document.getElementById('categoryRowNewTitle');
  const newGrid = document.getElementById('categoryRowNewGrid');

  const popSec = document.getElementById('categoryRowPopSection');
  const popTitle = document.getElementById('categoryRowPopTitle');
  const popGrid = document.getElementById('categoryRowPopGrid');
  const schedSec = document.getElementById('animeScheduleSection');

  if (!newSec || !popSec) return;

  if (tab === 'favorites' || tab === 'history') {
    newSec.style.display = 'none';
    popSec.style.display = 'none';
    if (schedSec) schedSec.style.display = 'none';
    return;
  }

  // Manage Live Airing Schedule (Anime & Drakor Calendar)
  if (tab === 'anime' || tab === 'drakor') {
    if (schedSec) {
      schedSec.style.display = 'block';
      loadLiveSchedule(tab, 0);
    }
  } else {
    if (schedSec) schedSec.style.display = 'none';
  }

  newGrid.innerHTML = '<div class="loading-state-container" style="padding: 24px;"><div class="netflix-spinner"></div></div>';
  popGrid.innerHTML = '<div class="loading-state-container" style="padding: 24px;"><div class="netflix-spinner"></div></div>';
  newSec.style.display = 'block';
  popSec.style.display = 'block';

  let newEndpoint = '';
  let popEndpoint = '';

  if (tab === 'anime') {
    newTitle.textContent = 'Anime Rilis Baru & Sedang Tayang (Ongoing / Simulcast)';
    popTitle.textContent = 'Anime Rating Tertinggi Sepanjang Masa';
    newEndpoint = '/api/anime?page=1&sort=TRENDING_DESC&status=RELEASING';
    popEndpoint = '/api/anime?page=1&sort=SCORE_DESC';
  } else if (tab === 'series') {
    newTitle.textContent = 'Series Barat Rilis Baru & Update Musim';
    popTitle.textContent = 'Series Barat Rating Tertinggi';
    newEndpoint = '/api/series?type=western&page=1&sort=latest';
    popEndpoint = '/api/series?type=western&page=1&sort=top_rated';
  } else if (tab === 'drakor') {
    newTitle.textContent = 'Drama Korea Rilis Baru & On-Going';
    popTitle.textContent = 'Drama Korea Rating Tertinggi';
    newEndpoint = '/api/series?type=drakor&page=1&sort=latest';
    popEndpoint = '/api/series?type=drakor&page=1&sort=top_rated';
  } else if (tab === 'movies') {
    newTitle.textContent = 'Film Bioskop Rilis Baru (Digital HD)';
    popTitle.textContent = 'Film Bioskop Rating Tertinggi';
    newEndpoint = '/api/movies?page=1&sort=latest';
    popEndpoint = '/api/movies?page=1&sort=top_rated';
  } else {
    newSec.style.display = 'none';
    popSec.style.display = 'none';
    return;
  }

  if (categoryRowsCtrl) {
    try { categoryRowsCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  categoryRowsCtrl = ctrl;

  try {
    const [resNew, resPop] = await Promise.all([
      fetch(newEndpoint, { signal: ctrl.signal }).then(r => r.json()).catch(() => ({ items: [] })),
      fetch(popEndpoint, { signal: ctrl.signal }).then(r => r.json()).catch(() => ({ items: [] }))
    ]);
    if (ctrl.signal.aborted) return;

    newGrid.innerHTML = '';
    const newItems = resNew.items || [];
    if (newItems.length > 0) {
      newItems.slice(0, 18).forEach(item => newGrid.appendChild(createNetflixCard(item)));
    } else {
      newSec.style.display = 'none';
    }

    popGrid.innerHTML = '';
    const popItems = resPop.items || [];
    if (popItems.length > 0) {
      popItems.slice(0, 18).forEach(item => popGrid.appendChild(createNetflixCard(item)));
    } else {
      popSec.style.display = 'none';
    }
  } catch(e) {
    if (e && e.name === 'AbortError') return;
    newSec.style.display = 'none';
    popSec.style.display = 'none';
  }
}

// =========================================================
// HERO BILLBOARD ENGINE
// =========================================================
async function loadTrending(retryCount = 0) {
  try {
    const res = await fetch('/api/trending');
    const data = await res.json();
    
    trendingData.all = [
      ...(data.movies || []),
      ...(data.anime || []),
      ...(data.drakor || []),
      ...(data.series || [])
    ].sort(() => 0.5 - Math.random());

    trendingData.movies = data.movies || [];
    trendingData.tv = [...(data.series || []), ...(data.drakor || []), ...(data.anime || [])];
    trendingData.top10 = (data.top10 && data.top10.length > 0) ? data.top10 : trendingData.all.slice(0, 10);

    // Priority to verified streamable blockbusters for hero billboard
    spotlightItems = (data.spotlight && data.spotlight.length >= 3)
      ? data.spotlight.slice(0, 6)
      : trendingData.all.slice(0, 5);

    if (spotlightItems.length > 0) {
      currentSpotlightIndex = 0;
      setupHero(spotlightItems[0]);
      buildHeroDots();
      startHeroCarousel();
    }
    renderTrendingGrid();
    renderTop10Grid();
  } catch (e) {
    console.error('Error loadTrending:', e);
    if (retryCount < 2) {
      setTimeout(() => loadTrending(retryCount + 1), 1500);
    }
  }
}

function setupHero(item) {
  if (!item) return;

  const typeLabel = item.type === 'anime' ? 'Anime' : (item.type === 'movie' ? 'Film' : 'Series');
  const bg = document.getElementById('heroBackdrop');
  const bgUrl = safeCssUrl(item.backdrop || item.poster || '');
  if (bg) {
    bg.style.backgroundImage = bgUrl ? `url('${bgUrl}')` : 'none';
  }

  const titleEl = document.getElementById('heroTitle');
  if (titleEl) titleEl.textContent = item.title || 'ENIGMA';

  const badgeEl = document.getElementById('heroBadge');
  if (badgeEl) badgeEl.style.display = 'none';

  const heroRatingEl = document.getElementById('heroRating');
  if (heroRatingEl) {
    if (item.rating) {
      heroRatingEl.textContent = `★ ${item.rating}`;
      heroRatingEl.style.display = 'inline-block';
    } else {
      heroRatingEl.style.display = 'none';
    }
  }
  
  const heroYearEl = document.getElementById('heroYear');
  if (heroYearEl) {
    if (item.year) {
      heroYearEl.textContent = item.year;
      heroYearEl.style.display = 'inline-block';
    } else {
      heroYearEl.style.display = 'none';
    }
  }

  const heroAgeEl = document.getElementById('heroAge');
  if (heroAgeEl) {
    if (item.adult) {
      heroAgeEl.textContent = '18+';
      heroAgeEl.style.display = 'inline-block';
    } else if (item.age_rating) {
      heroAgeEl.textContent = item.age_rating;
      heroAgeEl.style.display = 'inline-block';
    } else {
      heroAgeEl.style.display = 'none';
    }
  }

  const heroGenresEl = document.getElementById('heroGenres');
  if (heroGenresEl) {
    heroGenresEl.textContent = (item.genres && item.genres.length) ? item.genres.slice(0, 3).join(' • ') : typeLabel;
  }

  const heroOverviewEl = document.getElementById('heroOverview');
  if (heroOverviewEl) {
    heroOverviewEl.textContent = item.overview || 'Sinopsis belum tersedia.';
  }

  const playBtn = document.getElementById('heroPlayBtn');
  if (playBtn) playBtn.onclick = () => openPlayer(item);

  const infoBtn = document.getElementById('heroInfoBtn');
  if (infoBtn) infoBtn.onclick = () => openDetailModal(item);

  updateHeroDots();
}

function buildHeroDots() {
  const container = document.getElementById('heroDots');
  container.innerHTML = '';
  spotlightItems.forEach((_, idx) => {
    const bar = document.createElement('div');
    bar.className = `carousel-bar ${idx === currentSpotlightIndex ? 'active' : ''}`;
    bar.onclick = () => {
      currentSpotlightIndex = idx;
      setupHero(spotlightItems[idx]);
      restartHeroCarousel();
    };
    container.appendChild(bar);
  });
}

function updateHeroDots() {
  document.querySelectorAll('.carousel-bar').forEach((bar, idx) => {
    bar.classList.toggle('active', idx === currentSpotlightIndex);
  });
}

function startHeroCarousel() {
  clearInterval(carouselTimer);
  carouselTimer = setInterval(nextHeroSlide, 7000);
}

function restartHeroCarousel() {
  startHeroCarousel();
}

function pauseCarousel() {
  clearInterval(carouselTimer);
}

function resumeCarousel() {
  startHeroCarousel();
}

function nextHeroSlide() {
  if (isPlayerOpen || document.documentElement.classList.contains('player-open')) return;
  if (spotlightItems.length > 1) {
    currentSpotlightIndex = (currentSpotlightIndex + 1) % spotlightItems.length;
    setupHero(spotlightItems[currentSpotlightIndex]);
  }
}

function prevHeroSlide() {
  if (spotlightItems.length > 1) {
    currentSpotlightIndex = (currentSpotlightIndex - 1 + spotlightItems.length) % spotlightItems.length;
    setupHero(spotlightItems[currentSpotlightIndex]);
  }
}


// =========================================================
// NETFLIX CARD COMPONENT
// =========================================================
function createNetflixCard(item, rankNumber = null, progress = null) {
  registerMedia(item);
  const card = document.createElement('div');
  card.className = 'netflix-card';
  card.onclick = () => openDetailModal(item);

  const displayTitle = typeof item.title === 'string'
    ? item.title
    : (item.title?.english || item.title?.romaji || item.title?.native || item.name || 'Untitled');
  item.title = displayTitle;

  const typeLabel = item.type === 'anime' ? 'Anime' : (item.type === 'tv' ? 'Series' : 'Film');
  const genresStr = (item.genres && item.genres.length) ? item.genres.slice(0, 2).join(' • ') : typeLabel;

  // Favorites check
  const favs = getStorage('enigma_favorites_v2');
  const isFav = favs.some(f => isSameMedia(f, item));

  // Progress Bar HTML (for Continue Watching)
  const progressBarHtml = progress !== null
    ? `<div class="netflix-progress-bar"><div class="netflix-progress-fill" style="width: ${progress}%;"></div></div>`
    : '';

  const rawPoster = item.poster || item.backdrop || '';
  const posterSrc = escapeHtml(rawPoster || CLEAN_POSTER_SVG);
  const safeTitle = escapeHtml(displayTitle);
  const safeTypeLabel = escapeHtml(typeLabel);
  const safeYear = escapeHtml(item.year || '');
  const safeRating = escapeHtml(item.rating || '');
  const favSvg = isFav
    ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" width="14" height="14"><polyline points="20 6 9 17 4 12"></polyline></svg>'
    : '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" width="14" height="14"><line x1="12" y1="5" x2="12" y2="19"></line><line x1="5" y1="12" x2="19" y2="12"></line></svg>';
  const posterInner = `
    <img class="netflix-card-img" src="${posterSrc}" alt="${safeTitle}" loading="lazy" decoding="async">
    <button type="button" class="card-fav-btn ${isFav ? 'active' : ''}" title="${isFav ? 'Hapus dari Daftar Saya' : 'Tambah ke Daftar Saya'}" aria-label="Daftar Saya">${favSvg}</button>
    <span class="card-type-tag">${safeTypeLabel}</span>
    ${item.rating ? `<span class="card-rating-tag">&#9733; ${safeRating}</span>` : ''}
    <div class="card-quick-play-btn" title="Buka Langsung Nonton">
      <svg viewBox="0 0 24 24" fill="currentColor" width="22" height="22">
        <polygon points="6 3 20 12 6 21 6 3"></polygon>
      </svg>
    </div>
    ${progressBarHtml}
  `;

  if (rankNumber !== null) {
    card.innerHTML = `
      <div class="top10-number-container">
        <span class="top10-giant-rank">${rankNumber}</span>
        <div class="netflix-card-poster-box">
          ${posterInner}
        </div>
      </div>
      <div class="netflix-card-meta">
        <h4 class="netflix-card-name">${safeTitle}</h4>
      </div>
    `;
  } else {
    const isSeries = item.type === 'tv' || item.type === 'anime' || item.type === 'drakor' || item.type === 'series';
    const showEpisode = isSeries && item.episode && item.type !== 'movie';
    card.innerHTML = `
      <div class="netflix-card-poster-box">
        ${posterInner}
      </div>
      <div class="netflix-card-meta">
        <h4 class="netflix-card-name">${safeTitle}</h4>
        <div class="netflix-card-subline">
          <span>${safeYear}</span>
          ${showEpisode ? `&bull; <span style="color: var(--color-primary); font-weight: 700;">Ep ${escapeHtml(item.episode)}</span>` : ''}
        </div>
      </div>
    `;
  }

  const posterImg = card.querySelector('.netflix-card-img');
  if (posterImg) {
    posterImg.onerror = () => handlePosterError(posterImg, rawPoster, displayTitle);
  }
  const favBtn = card.querySelector('.card-fav-btn');
  if (favBtn) {
    favBtn.onclick = (e) => {
      e.stopPropagation();
      toggleCardFavorite(favBtn, item);
    };
  }
  const quickPlay = card.querySelector('.card-quick-play-btn');
  if (quickPlay) {
    quickPlay.onclick = (e) => {
      e.stopPropagation();
      openPlayer(item, item.season || 1, item.episode || 1);
    };
  }

  let cardHoverTimer = null;
  card.onmouseenter = () => {
    clearTimeout(cardHoverTimer);
    cardHoverTimer = setTimeout(() => {
      if (document.documentElement.classList.contains('player-open')) return;
      if (prewarmInFlight.size === 0 && typeof prewarmMediaStreams === 'function') {
        prewarmMediaStreams(item, item.season || 1, item.episode || 1);
      }
    }, 160);
  };
  card.onmouseleave = () => clearTimeout(cardHoverTimer);

  return card;
}

// =========================================================
// LIVE ANIME AIRING SCHEDULE ENGINE (CRUNCHYROLL / ANISCHEDULE)
// =========================================================
let currentScheduleOffset = 0;
let currentScheduleFilter = 'all';
let currentScheduleData = null;
let scheduleClockTimer = null;

function updateScheduleClock() {
  if (isPlayerOpen || document.documentElement.classList.contains('player-open')) return;
  const clockEl = document.getElementById('animeScheduleClock');
  if (!clockEl) return;
  const now = new Date();
  clockEl.textContent = now.toLocaleTimeString('id-ID', { timeZone: 'Asia/Jakarta', hour: '2-digit', minute: '2-digit' }) + ' WIB';
}

function createAnimeScheduleCard(item) {
  registerMedia(item);
  const card = document.createElement('div');
  card.className = 'netflix-card anime-schedule-card';
  card.onclick = () => openDetailModal(item);

  const displayTitle = typeof item.title === 'string'
    ? item.title
    : (item.title?.english || item.title?.romaji || item.title?.native || item.name || 'Untitled');
  item.title = displayTitle;

  const genresStr = (item.genres && item.genres.length) ? item.genres.slice(0, 2).join(' • ') : (item.format || 'Anime');
  const posterSrc = escapeHtml(item.poster || item.backdrop || CLEAN_POSTER_SVG);
  const safeTitle = escapeHtml(displayTitle);

  const isDrakorCard = Boolean(item.isDrakor || item.type === 'drakor' || (item.type === 'tv' && item.network));
  const isStreamReady = Boolean(item.isStreamReady);
  const isAired = Boolean(item.isAired);

  const ribbonClass = (isStreamReady || (isDrakorCard && isAired)) ? 'aired' : (isAired ? 'encoding' : 'upcoming');
  const ribbonText = isStreamReady
    ? `Sudah Tayang (${escapeHtml(item.airingTime || '')})`
    : (isAired
      ? (isDrakorCard ? `Sudah Tayang (${escapeHtml(item.airingTime || '')})` : `Proses Rilis (${escapeHtml(item.airingTime || '')})`)
      : escapeHtml(item.statusLabel || `Tayang ${item.airingTime || ''}`));

  const timePillText = (isStreamReady || (isDrakorCard && isAired))
    ? escapeHtml(item.airingTime || '')
    : (isAired
      ? `Rilis (${escapeHtml(item.airingTime || '')})`
      : escapeHtml(item.airingTime || ''));

  card.innerHTML = `
    <div class="netflix-card-poster-box">
      <!-- Airing Time Pill -->
      <span class="sched-badge-time">
        <svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5"><circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/></svg>
        ${timePillText}
      </span>

      <!-- Episode Badge -->
      <span class="sched-badge-ep">EP ${escapeHtml(String(item.episode || '1'))}</span>

      <img class="netflix-card-img" src="${posterSrc}" alt="${safeTitle}" loading="lazy" decoding="async">
      <div class="netflix-card-gradient"></div>

      <!-- Quick Play Button Overlay -->
      <div class="card-quick-play-btn" title="Buka Langsung Nonton">
        <svg viewBox="0 0 24 24" fill="currentColor" width="22" height="22">
          <polygon points="6 3 20 12 6 21 6 3"></polygon>
        </svg>
      </div>

      <!-- Status Ribbon -->
      <div class="sched-card-ribbon ${ribbonClass}">${ribbonText}</div>
    </div>

    <div class="netflix-card-meta">
      <div class="netflix-card-name" title="${safeTitle}">${safeTitle}</div>
      <div class="netflix-card-subline">
        <span class="rating-badge">&#9733; ${escapeHtml(item.rating || 'N/A')}</span>
        ${(() => {
          const tag = item.network || (item.studio && item.studio !== 'Studio' ? item.studio : '') || (item.format === 'TV_SHORT' ? 'TV' : (item.format || ''));
          return tag ? `<span>&bull;</span><span class="card-extra-tag">${escapeHtml(tag)}</span>` : '';
        })()}
      </div>
      <div style="font-size: 0.72rem; color: #888; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; margin-top: 2px;">
        ${escapeHtml(genresStr)}
      </div>
    </div>
  `;

  const posterImg = card.querySelector('.netflix-card-img');
  if (posterImg) {
    posterImg.onerror = () => handlePosterError(posterImg, item.poster || item.backdrop || '', displayTitle);
  }
  const quickPlay = card.querySelector('.card-quick-play-btn');
  if (quickPlay) {
    quickPlay.onclick = (e) => {
      e.stopPropagation();
      const targetEp = (isStreamReady || isDrakorCard) ? (item.episode || 1) : Math.max(1, (item.episode || 1) - 1);
      openPlayer(item, item.season || 1, targetEp);
    };
  }

  card.onclick = () => {
    item.targetEpisode = (isStreamReady || isDrakorCard) ? (item.episode || 1) : Math.max(1, (item.episode || 1) - 1);
    openDetailModal(item);
  };

  let cardHoverTimer = null;
  card.onmouseenter = () => {
    clearTimeout(cardHoverTimer);
    cardHoverTimer = setTimeout(() => {
      if (document.documentElement.classList.contains('player-open')) return;
      if (prewarmInFlight.size === 0 && typeof prewarmMediaStreams === 'function') {
        prewarmMediaStreams(item, item.season || 1, item.episode || 1);
      }
    }, 160);
  };
  card.onmouseleave = () => clearTimeout(cardHoverTimer);

  return card;
}

function getActiveScheduleCategory() {
  if (typeof currentCategory === 'string' && (currentCategory === 'drakor' || currentCategory === 'anime')) {
    return currentCategory;
  }
  if (typeof currentCategoryType === 'string' && (currentCategoryType === 'drakor' || currentCategoryType === 'anime')) {
    return currentCategoryType;
  }
  if (typeof currentActiveTab === 'string' && (currentActiveTab === 'drakor' || currentActiveTab === 'anime')) {
    return currentActiveTab;
  }
  return 'anime';
}

let scheduleFetchCtrl = null;

async function loadLiveSchedule(tab, offset = 0) {
  const activeTab = tab || getActiveScheduleCategory();
  currentScheduleOffset = offset;
  currentCategory = activeTab;
  currentCategoryType = activeTab;
  const isDrakor = activeTab === 'drakor';
  const track = document.getElementById('animeScheduleTrack');
  const daysBar = document.getElementById('animeScheduleDaysBar');
  const heading = document.getElementById('schedActiveDayHeading');
  const schedTitle = document.getElementById('schedSectionTitle');
  const schedSubtitle = document.getElementById('schedSectionSubtitle');
  const schedSourceTag = document.getElementById('schedSourceTag');
  if (!track) return;

  // Reset cross-category state when switching category or initial load (offset 0) so Anime filters/counts never leak into Drama Korea
  currentScheduleData = null;
  if (offset === 0) {
    currentScheduleFilter = 'all';
    document.querySelectorAll('.sched-filter-chip').forEach(chip => {
      chip.classList.toggle('active', chip.getAttribute('data-filter') === 'all');
    });
  }
  const countAllEl = document.getElementById('schedCountAll');
  const countAiredEl = document.getElementById('schedCountAired');
  const countUpcomingEl = document.getElementById('schedCountUpcoming');
  if (countAllEl) countAllEl.textContent = '...';
  if (countAiredEl) countAiredEl.textContent = '...';
  if (countUpcomingEl) countUpcomingEl.textContent = '...';
  if (heading) heading.textContent = offset === 0 ? 'Hari Ini' : 'Memuat jadwal...';

  if (schedSourceTag) {
    schedSourceTag.textContent = isDrakor
      ? 'tvN • JTBC • SBS • Disney+ • Netflix'
      : 'Crunchyroll • AniSchedule • LiveChart';
  }
  if (schedTitle) {
    schedTitle.textContent = isDrakor
      ? 'Jadwal Tayang Drakor (On-Air Drama Calendar)'
      : 'Jadwal Tayang Anime (Live Airing Calendar)';
  }
  if (schedSubtitle) {
    schedSubtitle.textContent = isDrakor
      ? 'Episode baru Drama Korea tvN, JTBC, SBS, Disney+ & Netflix sesuai waktu rilis resmi (WIB)'
      : 'Episode baru anime yang tayang hari ini & mingguan sesuai waktu rilis resmi (WIB)';
  }

  if (scheduleFetchCtrl) {
    try { scheduleFetchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  scheduleFetchCtrl = ctrl;

  if (daysBar) {
    daysBar.querySelectorAll('.sched-day-btn').forEach(btn => {
      btn.classList.toggle('active', Number(btn.dataset.offset) === Number(offset));
    });
  }

  track.innerHTML = '<div class="loading-state-container" style="padding: 30px;"><div class="netflix-spinner"></div></div>';
  updateScheduleClock();
  if (!scheduleClockTimer) {
    scheduleClockTimer = setInterval(updateScheduleClock, 30000);
  }

  try {
    const endpoint = isDrakor ? `/api/drakor/schedule?offset=${offset}` : `/api/anime/schedule?offset=${offset}`;
    const res = await fetch(endpoint, { signal: ctrl.signal });
    const data = await res.json();
    if (ctrl.signal.aborted) return;
    if (!data.success) {
      track.innerHTML = `<div class="sched-empty-state">Jadwal ${isDrakor ? 'drakor' : 'anime'} sedang disinkronkan... Silakan tekan tombol segarkan.</div>`;
      return;
    }

    currentScheduleData = data;

    // Render Days Bar (never wipe existing day bar if server returned empty days array)
    if (daysBar && Array.isArray(data.days) && data.days.length > 0) {
      daysBar.innerHTML = '';
      data.days.forEach(d => {
        const btn = document.createElement('button');
        btn.setAttribute('type', 'button');
        btn.dataset.offset = String(d.offset);
        btn.className = `sched-day-btn ${d.isActive ? 'active' : ''} ${d.isToday ? 'is-today' : ''}`;
        btn.onclick = (e) => {
          if (e) {
            e.preventDefault();
            e.stopPropagation();
          }
          switchScheduleDay(d.offset);
        };
        btn.innerHTML = `
          <span class="day-title">${escapeHtml(d.dayName)}</span>
          <span class="day-subtitle">${escapeHtml(d.dateFormatted)}</span>
        `;
        daysBar.appendChild(btn);
      });
    }

    // Update active day heading
    if (heading && data.dayInfo) {
      const isTodayText = data.dayInfo.isToday ? ' (Hari Ini)' : '';
      heading.textContent = `${data.dayInfo.dayName}, ${data.dayInfo.dateFormatted}${isTodayText}`;
    }

    // Update counters
    const countAll = document.getElementById('schedCountAll');
    const countAired = document.getElementById('schedCountAired');
    const countUpcoming = document.getElementById('schedCountUpcoming');
    if (countAll) countAll.textContent = data.totalCount || 0;
    if (countAired) countAired.textContent = data.airedCount || 0;
    if (countUpcoming) countUpcoming.textContent = data.upcomingCount || 0;

    renderFilteredScheduleCards();
  } catch (err) {
    if (err && err.name === 'AbortError') return;
    console.error('Failed to load schedule:', err);
    track.innerHTML = `<div class="sched-empty-state">Gagal memuat jadwal tayang ${isDrakor ? 'drama Korea' : 'anime'}. Pastikan koneksi internet aktif.</div>`;
  }
}

function loadAnimeSchedule(offset = 0) {
  loadLiveSchedule(getActiveScheduleCategory(), offset);
}

function switchScheduleDay(offset) {
  loadLiveSchedule(getActiveScheduleCategory(), offset);
}

function refreshAnimeSchedule() {
  loadLiveSchedule(getActiveScheduleCategory(), currentScheduleOffset);
}

function filterScheduleView(filterType) {
  currentScheduleFilter = filterType;
  document.querySelectorAll('.sched-filter-chip').forEach(chip => {
    if (chip.getAttribute('data-filter') === filterType) {
      chip.classList.add('active');
    } else {
      chip.classList.remove('active');
    }
  });
  renderFilteredScheduleCards();
}

function renderFilteredScheduleCards() {
  const track = document.getElementById('animeScheduleTrack');
  if (!track || !currentScheduleData) return;

  track.innerHTML = '';
  const rawItems = currentScheduleData.items || [];
  let filtered = rawItems;
  if (currentScheduleFilter === 'aired') {
    filtered = rawItems.filter(x => x.isAired);
  } else if (currentScheduleFilter === 'upcoming') {
    filtered = rawItems.filter(x => !x.isAired);
  }

  if (filtered.length === 0) {
    const isDrakor = getActiveScheduleCategory() === 'drakor';
    const subj = isDrakor ? 'drama Korea' : 'anime';
    const filterLabels = {
      all: `${subj} yang dijadwalkan tayang`,
      aired: `${subj} yang sudah tayang`,
      upcoming: `${subj} yang akan segera tayang`
    };
    track.innerHTML = `<div class="sched-empty-state">Tidak ada ${filterLabels[currentScheduleFilter] || subj} pada hari ini.</div>`;
    return;
  }

  filtered.forEach(item => {
    track.appendChild(createAnimeScheduleCard(item));
  });
}

// =========================================================
// NETFLIX CAROUSEL ROWS
// =========================================================
function scrollRow(trackId, direction) {
  const track = document.getElementById(trackId);
  if (!track) return;
  const scrollAmount = track.clientWidth * 0.75 * direction;
  track.scrollBy({ left: scrollAmount, behavior: 'smooth' });
}

function switchTrendingFilter(type, btn) {
  document.querySelectorAll('#trendingSection .row-tab-pill').forEach(b => b.classList.remove('active'));
  btn.classList.add('active');
  activeTrendingTab = type;
  renderTrendingGrid();
}

function renderTrendingGrid() {
  const grid = document.getElementById('trendingGrid');
  grid.innerHTML = '';
  let items = trendingData.all;
  if (activeTrendingTab === 'movies') items = trendingData.movies;
  if (activeTrendingTab === 'tv') items = trendingData.tv;

  items.slice(0, 20).forEach(item => {
    grid.appendChild(createNetflixCard(item));
  });
}

function renderTop10Grid() {
  const grid = document.getElementById('top10Grid');
  grid.innerHTML = '';
  const top10 = (trendingData.top10 && trendingData.top10.length > 0)
    ? trendingData.top10.slice(0, 10)
    : trendingData.all.slice(0, 10);
  top10.forEach((item, idx) => {
    grid.appendChild(createNetflixCard(item, idx + 1));
  });
}

async function loadAnimeRow() {
  try {
    const res = await fetch('/api/anime?page=1&sort=TRENDING_DESC');
    const data = await res.json();
    const grid = document.getElementById('animeRowGrid');
    grid.innerHTML = '';
    (data.items || []).slice(0, 18).forEach(item => {
      grid.appendChild(createNetflixCard(item));
    });
  } catch (e) {}
}

async function loadMoviesRow() {
  try {
    const res = await fetch('/api/movies?page=1&sort=popular');
    const data = await res.json();
    const grid = document.getElementById('moviesRowGrid');
    grid.innerHTML = '';
    (data.items || []).slice(0, 18).forEach(item => {
      grid.appendChild(createNetflixCard(item));
    });
  } catch (e) {}
}

async function loadDrakorRow() {
  try {
    const res = await fetch('/api/series?type=drakor&page=1');
    const data = await res.json();
    const grid = document.getElementById('drakorRowGrid');
    if (!grid) return;
    grid.innerHTML = '';
    (data.items || []).slice(0, 18).forEach(item => {
      grid.appendChild(createNetflixCard(item));
    });
  } catch (e) {}
}

async function loadSeriesRow() {
  try {
    const res = await fetch('/api/series?type=western&page=1');
    const data = await res.json();
    const grid = document.getElementById('seriesRowGrid');
    if (!grid) return;
    grid.innerHTML = '';
    (data.items || []).slice(0, 18).forEach(item => {
      grid.appendChild(createNetflixCard(item));
    });
  } catch (e) {}
}

function renderHistoryRow() {
  const history = getStorage('enigma_history_v2');
  const sec = document.getElementById('historySection');
  const grid = document.getElementById('historyGrid');

  if (!history || history.length === 0) {
    sec.style.display = 'none';
    return;
  }

  sec.style.display = 'block';
  grid.innerHTML = '';
  history.slice(0, 15).forEach(item => {
    if (!item) return;
    const isSeries = item.type === 'tv' || item.type === 'anime' || item.type === 'drakor' || item.type === 'series';
    if (!isSeries || item.type === 'movie') {
      item.type = 'movie';
      item.episode = null;
      item.season = null;
    }
    const pct = typeof item.progress === 'number' ? item.progress : 10;
    grid.appendChild(createNetflixCard(item, null, pct));
  });
}

function renderFavoritesRow() {
  const favs = getStorage('enigma_favorites_v2');
  const sec = document.getElementById('favoritesSection');
  const grid = document.getElementById('favoritesRowGrid');

  if (favs.length === 0) {
    sec.style.display = 'none';
    return;
  }

  sec.style.display = 'block';
  grid.innerHTML = '';
  favs.slice(0, 15).forEach(item => {
    grid.appendChild(createNetflixCard(item));
  });
}

// =========================================================
// CATEGORY PAGES (Infinite Grid Views)
// =========================================================
async function fetchCategoryItems(append = false) {
  const grid = document.getElementById('categoryGrid');
  if (categoryFetchCtrl) {
    try { categoryFetchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  categoryFetchCtrl = ctrl;
  if (!append) {
    grid.innerHTML = `
      <div class="loading-state-container" style="grid-column: 1 / -1; padding: 70px 0;">
        <div class="netflix-spinner"></div>
        <span class="loading-label">Memuat katalog tayangan...</span>
      </div>
    `;
  }

  try {
    let url = '';
    if (currentCategoryType === 'anime') {
      const sortMap = { popular: 'POPULARITY_DESC', top_rated: 'SCORE_DESC', latest: 'TRENDING_DESC' };
      url = `/api/anime?page=${categoryPage}&sort=${sortMap[currentSort] || 'TRENDING_DESC'}&genre=${encodeURIComponent(currentGenre)}`;
    } else if (currentCategoryType === 'movies') {
      url = `/api/movies?page=${categoryPage}&sort=${currentSort}&genre=${encodeURIComponent(currentGenre)}`;
    } else if (currentCategoryType === 'drakor') {
      url = `/api/series?type=drakor&page=${categoryPage}&sort=${currentSort}&genre=${encodeURIComponent(currentGenre)}`;
    } else if (currentCategoryType === 'series') {
      url = `/api/series?type=western&page=${categoryPage}&sort=${currentSort}&genre=${encodeURIComponent(currentGenre)}`;
    }

    const res = await fetch(url, { signal: ctrl.signal });
    const data = await res.json();
    if (ctrl.signal.aborted) return;
    const items = data.items || [];
    const loadMoreBox = document.getElementById('categoryLoadMore');

    if (!append) grid.innerHTML = '';

    const hasMore = items.length > 0
      && (!data.total_pages || categoryPage < data.total_pages)
      && (!data.pageInfo || data.pageInfo.hasNextPage !== false);
    if (loadMoreBox) loadMoreBox.style.display = hasMore ? 'flex' : 'none';

    if (items.length === 0 && !append) {
      grid.innerHTML = `<p style="grid-column: 1/-1; text-align: center; color: #888888; padding: 40px;">Tidak ada tayangan ditemukan untuk kategori ini.</p>`;
      return;
    }

    items.forEach(item => {
      grid.appendChild(createNetflixCard(item));
    });
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    if (!append) {
      grid.innerHTML = `<p style="grid-column: 1/-1; text-align: center; color: var(--color-primary); padding: 40px;">Gagal memuat tayangan. Silakan coba lagi.</p>`;
    }
  } finally {
    if (categoryFetchCtrl === ctrl) isCategoryLoadingMore = false;
  }
}

function loadMoreCategory() {
  if (isCategoryLoadingMore) return;
  isCategoryLoadingMore = true;
  categoryPage++;
  fetchCategoryItems(true);
}

function onGenreSelect(genre) {
  currentGenre = genre;
  categoryPage = 1;
  fetchCategoryItems(false);
}

function onSortSelect(sort) {
  currentSort = sort;
  categoryPage = 1;
  fetchCategoryItems(false);
}

function populateGenreSelect(tab = currentCategoryType) {
  const select = document.getElementById('genreSelect');
  if (!select) return;
  const key = tab === 'anime' ? 'anime' : (tab === 'movies' ? 'movie' : 'tv');
  const list = genresByCategory[key] || [];
  select.innerHTML = '';
  if (!list.some(g => String(g.id ?? '') === '')) {
    const defOpt = document.createElement('option');
    defOpt.value = '';
    defOpt.textContent = 'Semua Genre';
    select.appendChild(defOpt);
  }
  list.forEach(g => {
    const opt = document.createElement('option');
    opt.value = g.id ?? '';
    opt.textContent = g.name;
    select.appendChild(opt);
  });
  select.value = currentGenre || '';
}

async function loadGenres() {
  try {
    const res = await fetch('/api/genres');
    const data = await res.json();
    genresByCategory = {
      movie: Array.isArray(data.movie) ? data.movie : [],
      tv: Array.isArray(data.tv) ? data.tv : [],
      anime: Array.isArray(data.anime) ? data.anime : []
    };
    populateGenreSelect(currentCategoryType);
  } catch (e) {}
}

function renderFavoritesPage() {
  const grid = document.getElementById('categoryGrid');
  grid.innerHTML = '';
  const favs = getStorage('enigma_favorites_v2');

  if (favs.length === 0) {
    grid.innerHTML = `
      <div style="grid-column: 1/-1; text-align: center; padding: 80px 20px;">
        <h3 style="color: #ffffff; margin-bottom: 8px;">Daftar Saya Masih Kosong</h3>
        <p style="color: #737373;">Klik ikon (+) pada tayangan mana pun untuk menyimpannya di sini.</p>
      </div>
    `;
    return;
  }

  favs.forEach(item => {
    grid.appendChild(createNetflixCard(item));
  });
}

function renderHistoryPage() {
  const grid = document.getElementById('categoryGrid');
  grid.innerHTML = '';
  const history = getStorage('enigma_history_v2');

  if (history.length === 0) {
    grid.innerHTML = `
      <div style="grid-column: 1/-1; text-align: center; padding: 80px 20px;">
        <h3 style="color: #ffffff; margin-bottom: 8px;">Belum Ada Riwayat Tontonan</h3>
        <p style="color: #737373;">Tayangan yang Anda tonton akan otomatis tercatat di sini.</p>
      </div>
    `;
    return;
  }

  history.forEach(item => {
    const isSeries = item.type === 'tv' || item.type === 'anime' || item.type === 'drakor' || item.type === 'series';
    if (!isSeries || item.type === 'movie') {
      item.type = 'movie';
      item.episode = null;
      item.season = null;
    }
    const pct = typeof item.progress === 'number' ? item.progress : 10;
    grid.appendChild(createNetflixCard(item, null, pct));
  });
}

// =========================================================
// NETFLIX "MORE INFO" DETAIL MODAL
// =========================================================
async function openDetailModal(item) {
  savedScrollY = window.scrollY || window.pageYOffset || document.documentElement.scrollTop || 0;
  const isScheduleItem = typeof item.isAired !== 'undefined';
  const isReady = item.isStreamReady !== false && item.isAired !== false;
  if (!isSameMedia(activeMedia, item)) {
    currentEpisodesData = [];
    currentSeason = item.season || 1;
    currentEpisode = item.targetEpisode || (isScheduleItem && !isReady ? Math.max(1, (item.episode || 1) - 1) : (item.episode || 1));
  } else {
    currentSeason = item.season || currentSeason || 1;
    currentEpisode = item.targetEpisode || (isScheduleItem && !isReady ? Math.max(1, (item.episode || 1) - 1) : (item.episode || currentEpisode || 1));
  }
  activeMedia = item;

  const modal = document.getElementById('netflixDetailModal');
  modal.style.display = 'block';
  modal.scrollTop = 0;
  document.body.style.overflow = 'hidden';

  // Fill Header Banner
  const heroBg = document.getElementById('modalHeroBg');
  const heroCssUrl = safeCssUrl(item.backdrop || item.poster || '');
  heroBg.style.backgroundImage = heroCssUrl ? `url('${heroCssUrl}')` : 'none';

  document.getElementById('modalTitle').textContent = item.title;

  const playText = item.type === 'movie' 
    ? 'Putar' 
    : (isScheduleItem && !isReady 
      ? (item.episode > 1 ? `Putar Ep ${currentEpisode} (Tersedia)` : `Tayang ${item.airingTime || 'Segera'}`)
      : `Putar Ep ${currentEpisode}`);
  document.getElementById('modalPlayBtnText').textContent = playText;

  // Specs
  const modalRatingEl = document.getElementById('modalRating');
  if (modalRatingEl) {
    if (item.rating) {
      modalRatingEl.textContent = `★ ${item.rating}`;
      modalRatingEl.style.display = 'inline-block';
    } else {
      modalRatingEl.style.display = 'none';
    }
  }

  const modalYearEl = document.getElementById('modalYear');
  if (modalYearEl) {
    if (item.year) {
      modalYearEl.textContent = item.year;
      modalYearEl.style.display = 'inline-block';
    } else {
      modalYearEl.style.display = 'none';
    }
  }

  const modalAgeBadge = document.getElementById('modalAgeBadge');
  if (modalAgeBadge) {
    if (item.adult) {
      modalAgeBadge.textContent = '18+';
      modalAgeBadge.style.display = 'inline-block';
    } else if (item.age_rating) {
      modalAgeBadge.textContent = item.age_rating;
      modalAgeBadge.style.display = 'inline-block';
    } else {
      modalAgeBadge.style.display = 'none';
    }
  }

  const modalDurEl = document.getElementById('modalDuration');
  if (modalDurEl) {
    const durVal = item.duration || (item.episodes ? `${item.episodes} Episode` : (item.type === 'movie' ? 'Film' : ''));
    if (durVal) {
      modalDurEl.textContent = durVal;
      modalDurEl.style.display = 'inline-block';
    } else {
      modalDurEl.style.display = 'none';
    }
  }

  document.getElementById('modalOverview').textContent = item.overview || 'Sinopsis belum tersedia.';

  // Favorite button
  updateModalFavIcon();

  // Start stream prewarm immediately at modal open instead of waiting for /api/details
  if (typeof prewarmMediaStreams === 'function') {
    prewarmMediaStreams(item, currentSeason, currentEpisode);
  }

  // Load Full Metadata (Cast, Episodes, Recommendations)
  loadModalFullDetails(item);
}

function closeDetailModal() {
  const modal = document.getElementById('netflixDetailModal');
  modal.style.display = 'none';
  document.body.style.overflow = '';
  if (savedScrollY > 0) {
    window.scrollTo({ top: savedScrollY, behavior: 'instant' });
  }
}

function startModalPlay() {
  closeDetailModal();
  openPlayer(activeMedia, currentSeason, currentEpisode);
}

async function loadModalFullDetails(item) {
  const epSec = document.getElementById('modalEpisodesSection');
  const epList = document.getElementById('modalEpisodesList');
  const simSec = document.getElementById('modalSimilarSection');
  const simGrid = document.getElementById('modalSimilarGrid');
  const seasonWrapper = document.getElementById('modalSeasonWrapper');
  const seasonSelect = document.getElementById('modalSeasonSelect');

  // Reset
  document.getElementById('modalCast').textContent = 'Memuat pemeran...';
  document.getElementById('modalGenres').textContent = (item.genres && item.genres.length) ? item.genres.join(', ') : 'Memuat...';
  const tagResetEl = document.getElementById('modalTagline');
  if (tagResetEl) { tagResetEl.textContent = ''; tagResetEl.style.display = 'none'; }
  const imdbResetEl = document.getElementById('modalImdbBadge');
  if (imdbResetEl) { imdbResetEl.style.display = 'none'; imdbResetEl.onclick = null; }
  const schedResetEl = document.getElementById('modalScheduleNotice');
  if (schedResetEl) schedResetEl.style.display = 'none';
  if (simSec) simSec.style.display = 'none';
  if (simGrid) simGrid.innerHTML = '';
  if (epSec) epSec.style.display = (item.type === 'tv' || item.type === 'anime') ? 'block' : 'none';
  const batchPillsEl = document.getElementById('modalBatchPills');
  if (batchPillsEl) {
    batchPillsEl.innerHTML = '';
    batchPillsEl.style.display = 'none';
  }
  epList.innerHTML = `
    <div class="loading-state-container" style="padding: 36px 0;">
      <div class="netflix-spinner"></div>
      <span class="loading-label">Memuat daftar episode...</span>
    </div>
  `;

  if (modalDetailsCtrl) {
    try { modalDetailsCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  modalDetailsCtrl = ctrl;

  try {
    const res = await fetch(buildDetailsUrl(item, currentSeason), { signal: ctrl.signal });
    const details = await res.json();
    if (ctrl.signal.aborted) return;

    if (isSameMedia(activeMedia, item)) {
      if (details.imdb_id) activeMedia.imdb_id = details.imdb_id;
      if (details.tmdb_id) activeMedia.tmdb_id = details.tmdb_id;
      if (details.idMal) activeMedia.idMal = details.idMal;
      if (Array.isArray(details.seasons)) activeMedia.seasons = details.seasons;
      if (details.current_season && (!item.season || item.type === 'anime')) {
        currentSeason = details.current_season;
      }
      activeMedia.current_season = currentSeason;
      currentModalItem = { ...item, ...details, current_season: currentSeason };
      if (typeof prewarmMediaStreams === 'function') {
        prewarmMediaStreams(activeMedia, currentSeason, currentEpisode);
      }
    }

    // Cast
    const detBgUrl = safeCssUrl(details.backdrop || details.poster || '');
    if (detBgUrl) {
      document.getElementById('modalHeroBg').style.backgroundImage = `url('${detBgUrl}')`;
    }
    if (details.tagline) {
      const tagEl = document.getElementById('modalTagline');
      tagEl.textContent = `"${details.tagline}"`;
      tagEl.style.display = 'block';
    } else {
      document.getElementById('modalTagline').style.display = 'none';
    }
    if (details.overview) {
      document.getElementById('modalOverview').textContent = details.overview;
    }

    const castLine = document.getElementById('modalCastLine');
    if (details.cast && details.cast.length > 0) {
      document.getElementById('modalCast').textContent = details.cast.slice(0, 5).map(c => c.name).join(', ');
      if (castLine) castLine.style.display = 'flex';
    } else {
      if (castLine) castLine.style.display = 'none';
    }

    const genreLine = document.getElementById('modalGenresLine');
    if (details.genres && details.genres.length > 0) {
      document.getElementById('modalGenres').textContent = details.genres.join(', ');
      if (genreLine) genreLine.style.display = 'flex';
    } else {
      if (genreLine) genreLine.style.display = 'none';
    }

    if (details.duration) {
      document.getElementById('modalDuration').textContent = details.duration;
    }

    // IMDb Badge Integration (imdb.com)
    const imdbBadge = document.getElementById('modalImdbBadge');
    if (imdbBadge) {
      if (details.imdb_id) {
        imdbBadge.style.display = 'inline-flex';
        imdbBadge.title = `ID IMDb: ${details.imdb_id}`;
        imdbBadge.onclick = (e) => {
          e.stopPropagation();
          window.open(`https://www.imdb.com/title/${details.imdb_id}/`, '_blank');
        };
      } else {
        imdbBadge.style.display = 'none';
      }
    }

    // AnimeSchedule & LiveChart.me Live Schedule Notice
    const schedNotice = document.getElementById('modalScheduleNotice');
    const schedText = document.getElementById('modalScheduleText');
    if (schedNotice && schedText) {
      if (details.airing_schedule) {
        schedNotice.style.display = 'flex';
        schedText.textContent = `Jadwal: Episode ${details.airing_schedule.next_episode} rilis ${details.airing_schedule.air_date_str} (${details.airing_schedule.countdown_text}) — LiveChart & AnimeSchedule`;
      } else {
        schedNotice.style.display = 'none';
      }
    }

    // Episodes (for Series & Anime)
    if (item.type === 'tv' || item.type === 'anime') {
      epSec.style.display = 'block';

      // Seasons dropdown
      if (details.seasons && details.seasons.length > 1) {
        seasonWrapper.style.display = 'block';
        seasonSelect.innerHTML = '';
        details.seasons.forEach(s => {
          const opt = document.createElement('option');
          opt.value = s.season_number;
          opt.textContent = `Season ${s.season_number} (${s.episode_count || ''} Ep)`;
          opt.selected = s.season_number === currentSeason;
          seasonSelect.appendChild(opt);
        });
      } else {
        seasonWrapper.style.display = 'none';
      }

      const episodes = (Array.isArray(details.episodes) && details.episodes.length > 0)
        ? details.episodes
        : [];

      if (episodes.length > 0) {
        totalEpisodes = episodes.length;
        renderModalEpisodes(episodes, item);
      } else {
        document.getElementById('modalEpisodesList').innerHTML = '<div style="padding: 20px; color: #888; font-size: 0.9rem;">Daftar episode belum tersedia atau belum dirilis.</div>';
      }
    } else {
      epSec.style.display = 'none';
    }

    // Recommendations (More Like This)
    if (details.recommendations && details.recommendations.length > 0) {
      simSec.style.display = 'block';
      simGrid.innerHTML = '';
      details.recommendations.slice(0, 6).forEach(r => {
        const simCard = document.createElement('div');
        simCard.className = 'modal-similar-card';
        simCard.onclick = () => {
          closeDetailModal();
          openDetailModal(r);
        };
        simCard.innerHTML = `
          <img class="similar-card-thumb" src="${escapeHtml(r.backdrop || r.poster || CLEAN_POSTER_SVG)}" alt="${escapeHtml(r.title)}" loading="lazy" decoding="async" onerror="this.src='${CLEAN_POSTER_SVG}'">
          <div class="similar-card-info">
            <h4 class="similar-card-title">${escapeHtml(r.title)}</h4>
            <div class="similar-card-meta">
              ${r.rating ? `<span style="color: #ffc107; font-weight: 700;">★ ${escapeHtml(r.rating)}</span>` : ''}
              ${r.year ? `<span>${escapeHtml(r.year)}</span>` : ''}
            </div>
          </div>
        `;
        simGrid.appendChild(simCard);
      });
    } else {
      simSec.style.display = 'none';
    }
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    console.error('Error loadModalFullDetails:', e);
    if (item.type === 'tv' || item.type === 'anime') {
      epSec.style.display = 'block';
      document.getElementById('modalEpisodesList').innerHTML = '<div style="padding: 20px; color: #888; font-size: 0.9rem;">Daftar episode belum tersedia atau belum dirilis.</div>';
    }
  }
}

let currentEpisodesData = [];

function createEpisodeCardElement(ep, item) {
  const card = document.createElement('div');
  const isActive = ep.episode_number === currentEpisode;
  card.className = `modal-ep-card ${isActive ? 'active' : ''}`;
  let hoverWarmTimer = null;
  card.onmouseenter = () => {
    if (ep.released === false || typeof prewarmMediaStreams !== 'function') return;
    clearTimeout(hoverWarmTimer);
    hoverWarmTimer = setTimeout(() => {
      prewarmMediaStreams(item, currentSeason, ep.episode_number);
    }, 120);
  };
  card.onmouseleave = () => {
    clearTimeout(hoverWarmTimer);
  };
  card.onclick = () => {
    clearTimeout(hoverWarmTimer);
    currentEpisode = ep.episode_number;
    closeDetailModal();
    openPlayer(item, currentSeason, ep.episode_number);
  };

  const thumb = ep.still_path || ep.thumbnail || item.backdrop || item.poster;
  const dur = ep.duration || '';
  const epTitle = (ep.name && ep.name !== `Episode ${ep.episode_number}`)
    ? ep.name
    : `Episode ${ep.episode_number}`;
  const safeThumb = escapeHtml(thumb || CLEAN_POSTER_SVG);
  const safePosterFallback = escapeHtml(CLEAN_POSTER_SVG);
  const safeEpTitle = escapeHtml(epTitle);
  const safeDur = escapeHtml(dur);
  const safeEpNum = escapeHtml(ep.episode_number);
  const safeOverview = ep.overview ? escapeHtml(ep.overview) : '';

  card.innerHTML = `
    <div class="ep-card-thumb-wrap">
      <img class="ep-card-thumb-img" src="${safeThumb}" alt="${safeEpTitle}" loading="lazy" decoding="async" onerror="this.src='${safePosterFallback}'">
      ${safeDur ? `<span class="ep-card-duration-badge">${safeDur}</span>` : ''}
    </div>
    <div class="ep-card-info">
      <div class="ep-card-title-row">
        <h4 class="ep-card-title"><span class="ep-num-prefix">${safeEpNum}.</span> ${safeEpTitle}</h4>
      </div>
      ${safeOverview ? `<p class="ep-card-overview">${safeOverview}</p>` : ''}
    </div>
  `;
  return card;
}

function renderModalEpisodes(episodes, item) {
  // Only display real released episodes, removing placeholder unreleased entries
  const validEps = (episodes || []).filter(e => e && e.released !== false);
  currentEpisodesData = validEps;
  totalEpisodes = currentEpisodesData.length;
  const epList = document.getElementById('modalEpisodesList');
  const batchContainer = document.getElementById('modalBatchPills');
  epList.innerHTML = '';
  if (batchContainer) batchContainer.innerHTML = '';

  if (!validEps || !validEps.length) return;

  const BATCH_SIZE = 40;
  if (validEps.length > BATCH_SIZE) {
    if (batchContainer) {
      batchContainer.style.display = 'flex';
      const numBatches = Math.ceil(validEps.length / BATCH_SIZE);
      for (let b = 0; b < numBatches; b++) {
        const start = b * BATCH_SIZE + 1;
        const end = Math.min((b + 1) * BATCH_SIZE, validEps.length);
        const btn = document.createElement('button');
        btn.className = `batch-pill-btn ${b === 0 ? 'active' : ''}`;
        btn.textContent = `${start} - ${end}`;
        btn.onclick = () => {
          document.querySelectorAll('.batch-pill-btn').forEach(p => p.classList.remove('active'));
          btn.classList.add('active');
          displayEpisodeBatch(validEps.slice(start - 1, end), item);
        };
        batchContainer.appendChild(btn);
      }
    }
    displayEpisodeBatch(validEps.slice(0, BATCH_SIZE), item);
  } else {
    if (batchContainer) batchContainer.style.display = 'none';
    displayEpisodeBatch(validEps, item);
  }
}

function displayEpisodeBatch(batchList, item) {
  const epList = document.getElementById('modalEpisodesList');
  epList.innerHTML = '';
  const fragment = document.createDocumentFragment();
  batchList.forEach(ep => {
    fragment.appendChild(createEpisodeCardElement(ep, item));
  });
  epList.appendChild(fragment);
}

function onModalSeasonChange(sVal) {
  currentSeason = parseInt(sVal, 10) || 1;
  loadModalFullDetails(activeMedia);
}

let playerSessionStart = 0;
let watchTimeTracker = null;

// =========================================================
// NETFLIX FULLSCREEN CINEMA PLAYER
// =========================================================
async function openPlayer(item, season = 1, episode = 1) {
  // Preserve scroll position only when entering player from catalog (not when switching episodes inside player)
  if (!isPlayerOpen) {
    savedScrollY = window.scrollY || window.pageYOffset || document.documentElement.scrollTop || 0;
  }

  // Can be called directly or via click
  if (item && item.currentTarget) {
    item = season;
    season = 1;
    episode = 1;
  }

  // Tear down previous stream BEFORE switching activeMedia/currentEpisode so sync pause events never write Ep 1 time under Ep 2
  const prevMediaSig = typeof lastPlayerMediaSig !== 'undefined' ? lastPlayerMediaSig : '';
  const nextMediaSig = item ? `${item.type || 'media'}:${item.id}` : '';
  if (prevMediaSig !== nextMediaSig && typeof speedIdx !== 'undefined') {
    speedIdx = 0;
    const speedBtn = document.getElementById('btnPlaybackSpeed');
    if (speedBtn) speedBtn.textContent = '1x';
  }
  if (typeof lastPlayerMediaSig !== 'undefined') lastPlayerMediaSig = nextMediaSig;
  if (typeof pendingSourceSwitchResumeSec !== 'undefined') pendingSourceSwitchResumeSec = 0;
  if (typeof teardownVideoElement === 'function') teardownVideoElement();

  activeMedia = item;
  currentSeason = season;
  currentEpisode = episode;
  isPlayerOpen = true;
  const pFill = document.getElementById('playerProgressFill');
  const pBuf = document.getElementById('playerBufferFill');
  const pTime = document.getElementById('playerTimeDisplay');
  if (pFill) pFill.style.width = '0%';
  if (pBuf) pBuf.style.width = '0%';
  if (pTime) pTime.textContent = '0:00 / 0:00';

  // Reset Subtitles & movie completion state cleanly before mounting matched subtitle track
  currentSubtitleCues = [];
  currentSubtitleRawCues = [];
  currentSubtitleUrl = '';
  subtitleEnabled = true;
  userManualSubSync = false;
  if (typeof subtitleReqSeq !== 'undefined') subtitleReqSeq++;
  if (typeof currentSubIsManual !== 'undefined') currentSubIsManual = false;
  if (typeof resetPlayerPlaybackSessionFlags === 'function') resetPlayerPlaybackSessionFlags();
  if (typeof resetSubtitleRenderCache === 'function') resetSubtitleRenderCache();
  loadSubtitleSyncForMedia('');
  const savedSubSize = getEnigmaPref('subSize') || 'md';
  if (typeof setSubFontSize === 'function') setSubFontSize(savedSubSize, true);
  if (typeof applySubtitleAppearance === 'function') applySubtitleAppearance();
  if (typeof applyVideoPictureSettings === 'function') applyVideoPictureSettings();
  if (typeof resetPlayerAspectMode === 'function') resetPlayerAspectMode();
  if (typeof initPlayerUpscaler === 'function') initPlayerUpscaler(item);
  if (typeof updatePlayerStatsHud === 'function') updatePlayerStatsHud();
  if (typeof syncFullscreenIconState === 'function') syncFullscreenIconState();
  const subOverlay = document.getElementById('playerSubtitleOverlay');
  const subBox = document.getElementById('subtitleTextBox');
  if (subOverlay) subOverlay.style.display = 'none';
  if (subBox) { subBox.textContent = ''; subBox.style.display = ''; }
  const activeSubName = document.getElementById('playerActiveSubName');
  if (activeSubName) activeSubName.textContent = 'Cari Sub';
  if (typeof currentSubtitleSource !== 'undefined') currentSubtitleSource = 'off';
  if (typeof syncSubtitleMenuState === 'function') syncSubtitleMenuState('off');
  if (typeof renderProviderSubtitlesMenu === 'function') renderProviderSubtitlesMenu();

  // Track session watch time
  playerSessionStart = Date.now();
  clearInterval(watchTimeTracker);

  const playerView = document.getElementById('netflixPlayerView');
  playerView.style.display = 'flex';
  document.documentElement.classList.add('player-open');
  document.body.style.overflow = 'hidden';

  // Set titles and controls
  document.getElementById('playerMediaTitle').textContent = item.title;
  const epInd = document.getElementById('playerEpIndicator');
  const epPill = document.getElementById('playerCurrentEpText');
  const epControls = document.getElementById('playerEpControls');

  hidePlayerRecoveryCard();

  const drawerSeason = document.getElementById('drawerSeasonSelect');
  if (drawerSeason) {
    drawerSeason.innerHTML = '';
    drawerSeason.style.display = 'none';
  }

  if (item.type === 'movie') {
    epInd.textContent = 'Film Lengkap';
    if (epControls) epControls.style.display = 'none';
  } else {
    epInd.textContent = `S${season}:E${episode}`;
    if (epPill) epPill.textContent = `Ep ${episode}`;
    if (epControls) epControls.style.display = 'flex';
    totalEpisodes = Number(item.episodes_count || item.totalEpisodes || Math.max(12, episode || 1)) || 12;

    // Synchronize full episodes & seasons data for series
    const curId = String(item.id);
    const sameModalLoaded = isSameMedia(currentModalItem, item);
    const needsEpFetch = !sameModalLoaded
      || Number(currentModalItem?.current_season || season) !== Number(season)
      || !Array.isArray(currentEpisodesData)
      || currentEpisodesData.length === 0;
    if (needsEpFetch) {
      if (!sameModalLoaded) currentEpisodesData = [];
      if (playerDetailsCtrl) {
        try { playerDetailsCtrl.abort(); } catch {}
      }
      const pCtrl = new AbortController();
      playerDetailsCtrl = pCtrl;
      fetch(buildDetailsUrl(item, season), { signal: pCtrl.signal })
        .then(r => r.json())
        .then(data => {
          if (pCtrl.signal.aborted) return;
          if (data && isSameMedia(activeMedia, item)) {
            if (data.tmdb_id) activeMedia.tmdb_id = data.tmdb_id;
            if (data.imdb_id) activeMedia.imdb_id = data.imdb_id;
            if (data.idMal) activeMedia.idMal = data.idMal;
            currentModalItem = { ...item, ...data, current_season: season };
            if (Array.isArray(data.episodes) && data.episodes.length > 0) {
              currentEpisodesData = data.episodes;
              totalEpisodes = data.episodes.length;
              renderDrawerEpisodesTrack();
              const nextBottomBtn = document.getElementById('btnBottomNextEp');
              if (nextBottomBtn && typeof hasNextEpisode === 'function') {
                nextBottomBtn.style.display = hasNextEpisode() ? 'inline-flex' : 'none';
              }
            }
            if (Array.isArray(data.seasons) && data.seasons.length > 1) {
              populateDrawerSeasons(data.seasons);
            } else {
              populateDrawerSeasons([]);
            }
          }
        })
        .catch(() => {});
    } else {
      totalEpisodes = currentEpisodesData.length;
      if (sameModalLoaded && Array.isArray(currentModalItem.seasons) && currentModalItem.seasons.length > 1) {
        populateDrawerSeasons(currentModalItem.seasons);
      } else {
        populateDrawerSeasons([]);
      }
    }
  }

  // Auto-hide controls during playback (Pure Cinema Mode)
  initPlayerAutoHide();

  // Load stream servers
  await refreshStreamServers();
}

// Native player controls, auto-hide, server switcher & stream failover live in public/player.js

function prevEpisode() {
  if (currentEpisode > 1) {
    if (typeof syncProgressToHistory === 'function') syncProgressToHistory();
    currentEpisode--;
    openPlayer(activeMedia, currentSeason, currentEpisode);
  } else {
    showToast('Ini adalah episode pertama.');
  }
}

function nextEpisode() {
  const nextEpNum = currentEpisode + 1;
  const targetEp = Array.isArray(currentEpisodesData) ? currentEpisodesData.find(e => e.episode_number === nextEpNum) : null;
  if (targetEp && targetEp.released === false) {
    showToast(`Episode ${nextEpNum} belum dirilis resmi.`);
    return;
  }
  if (nextEpNum <= totalEpisodes) {
    if (typeof syncProgressToHistory === 'function') syncProgressToHistory();
    currentEpisode = nextEpNum;
    openPlayer(activeMedia, currentSeason, currentEpisode);
  } else {
    showToast('Sudah mencapai episode terakhir.');
  }
}



function renderDrawerEpisodesTrack() {
  const track = document.getElementById('drawerEpisodesTrack');
  if (!track) return;
  track.innerHTML = '';
  const validEps = (currentEpisodesData && currentEpisodesData.length > 0)
    ? currentEpisodesData.filter(e => e.released !== false)
    : [];
  if (validEps.length === 0) {
    track.innerHTML = '<span style="color: #888; font-size: 0.8rem; padding: 10px;">Episode belum tersedia</span>';
    return;
  }
  const eps = validEps;

  eps.forEach(ep => {
    const epNum = ep.episode_number;
    const isReleased = ep.released !== false;
    const isActive = epNum === currentEpisode;

    const btn = document.createElement('div');
    const safeEpNum = escapeHtml(epNum);
    const epTitleText = ep.name && !/^episode\s+\d+$/i.test(ep.name.trim()) ? ep.name.trim() : `Episode ${epNum}`;
    btn.innerHTML = `<span class="drawer-ep-num">Ep ${safeEpNum}</span><span class="drawer-ep-title">${escapeHtml(epTitleText)}</span>`;

    if (!isReleased) {
      btn.className = 'drawer-ep-btn unreleased';
      btn.title = `Episode ${epNum} (Belum Rilis)`;
      btn.onclick = () => showToast(`Episode ${epNum} belum dirilis resmi.`);
    } else {
      btn.className = `drawer-ep-btn ${isActive ? 'active' : ''}`;
      btn.title = `Episode ${epNum}${ep.name ? ': ' + ep.name : ''}`;
      btn.onclick = () => {
        if (typeof syncProgressToHistory === 'function') syncProgressToHistory();
        currentEpisode = epNum;
        togglePlayerEpisodeDrawer();
        openPlayer(activeMedia, currentSeason, epNum);
      };
      if (isActive) {
        setTimeout(() => btn.scrollIntoView({ block: 'nearest', behavior: 'smooth' }), 60);
      }
    }
    track.appendChild(btn);
  });
}

function togglePlayerEpisodeDrawer() {
  const drawer = document.getElementById('playerEpisodeDrawer');
  const isHidden = drawer.style.display === 'none';
  drawer.style.display = isHidden ? 'flex' : 'none';

  if (isHidden) {
    renderDrawerEpisodesTrack();
  }
}

function populateDrawerSeasons(seasons) {
  const select = document.getElementById('drawerSeasonSelect');
  if (!select) return;
  if (!seasons || !Array.isArray(seasons) || seasons.length <= 1) {
    select.innerHTML = '';
    select.style.display = 'none';
    return;
  }
  select.innerHTML = '';
  seasons.forEach(s => {
    const opt = document.createElement('option');
    opt.value = s.season_number;
    opt.textContent = `Season ${s.season_number}`;
    if (s.season_number === currentSeason) opt.selected = true;
    select.appendChild(opt);
  });
  select.style.display = 'block';
  select.onchange = (e) => {
    const newSeason = parseInt(e.target.value, 10);
    if (newSeason !== currentSeason) {
      currentSeason = newSeason;
      currentEpisode = 1;
      const reqMedia = activeMedia;
      if (playerDetailsCtrl) {
        try { playerDetailsCtrl.abort(); } catch {}
      }
      const sCtrl = new AbortController();
      playerDetailsCtrl = sCtrl;
      fetch(buildDetailsUrl(reqMedia, newSeason), { signal: sCtrl.signal })
        .then(r => r.json())
        .then(data => {
          if (sCtrl.signal.aborted || !isSameMedia(activeMedia, reqMedia)) return;
          if (data && Array.isArray(data.episodes) && data.episodes.length > 0) {
            currentEpisodesData = data.episodes;
            totalEpisodes = data.episodes.length;
            renderDrawerEpisodesTrack();
          }
          openPlayer(reqMedia, newSeason, 1);
        })
        .catch((err) => {
          if (err && err.name === 'AbortError') return;
          openPlayer(reqMedia, newSeason, 1);
        });
    }
  };
}

function updateFullscreenIconUI(isFs) {
  const enterIcon = document.getElementById('iconFsEnter');
  const exitIcon = document.getElementById('iconFsExit');
  const btn = document.getElementById('btnPlayerFullscreen');
  const active = Boolean(isFs || document.fullscreenElement);
  if (enterIcon) enterIcon.style.display = active ? 'none' : 'block';
  if (exitIcon) exitIcon.style.display = active ? 'block' : 'none';
  if (btn) btn.title = active ? 'Keluar Layar Penuh (F / F11)' : 'Layar Penuh (F / F11)';
}

function syncFullscreenIconState() {
  if (document.fullscreenElement) {
    updateFullscreenIconUI(true);
    return;
  }
  if (window.electronAPI && typeof window.electronAPI.isFullScreen === 'function') {
    window.electronAPI.isFullScreen().then(isFs => updateFullscreenIconUI(isFs)).catch(() => updateFullscreenIconUI(false));
    return;
  }
  updateFullscreenIconUI(false);
}

if (typeof document !== 'undefined') {
  document.addEventListener('fullscreenchange', () => syncFullscreenIconState());
}
if (typeof window !== 'undefined' && window.electronAPI && typeof window.electronAPI.onFullScreenChange === 'function') {
  window.electronAPI.onFullScreenChange((isFs) => updateFullscreenIconUI(isFs));
}

async function toggleFullscreenPlayer() {
  if (window.electronAPI && typeof window.electronAPI.toggleFullScreen === 'function') {
    if (document.fullscreenElement) {
      await document.exitFullscreen().catch(() => {});
    }
    const nextFs = await window.electronAPI.toggleFullScreen().catch(() => false);
    updateFullscreenIconUI(nextFs);
    return;
  }
  if (!document.fullscreenElement) {
    document.documentElement.requestFullscreen().catch(() => {});
  } else {
    document.exitFullscreen().catch(() => {});
  }
}

// =========================================================
// SEARCH ENGINE
// =========================================================
let searchDebounceTimer = null;

function setupSearch() {
  const input = document.getElementById('searchInput');
  const clearBtn = document.getElementById('clearSearchBtn');
  const dropdown = document.getElementById('searchDropdown');

  input.addEventListener('input', () => {
    const q = input.value.trim();
    clearBtn.style.display = q ? 'block' : 'none';
    clearTimeout(searchDebounceTimer);

    if (q.length < 2) {
      dropdown.style.display = 'none';
      return;
    }

    searchDebounceTimer = setTimeout(() => {
      fetchLiveSearchDropdown(q);
    }, 280);
  });

  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      clearTimeout(searchDebounceTimer);
      if (liveSearchCtrl) {
        try { liveSearchCtrl.abort(); } catch {}
      }
      dropdown.style.display = 'none';
      performSearch(input.value.trim());
    }
  });

  document.addEventListener('click', (e) => {
    if (!e.target.closest('#searchBoxContainer') && !e.target.closest('#searchDropdown')) {
      dropdown.style.display = 'none';
    }
  });
}

function focusSearch() {
  const input = document.getElementById('searchInput');
  input.focus();
}

function clearSearch() {
  const input = document.getElementById('searchInput');
  input.value = '';
  document.getElementById('clearSearchBtn').style.display = 'none';
  document.getElementById('searchDropdown').style.display = 'none';
  navigateTo('all');
}

async function fetchLiveSearchDropdown(q) {
  const dropdown = document.getElementById('searchDropdown');
  if (liveSearchCtrl) {
    try { liveSearchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  liveSearchCtrl = ctrl;
  try {
    const res = await fetch(`/api/search?q=${encodeURIComponent(q)}`, { signal: ctrl.signal });
    const data = await res.json();
    if (ctrl.signal.aborted) return;
    const buckets = [data.anime || [], data.movies || [], data.drakor || [], data.series || []];
    const items = [];
    for (let i = 0; i < 4 && items.length < 8; i++) {
      for (const b of buckets) {
        if (b[i] && items.length < 8) items.push(b[i]);
      }
    }

    if (items.length === 0) {
      dropdown.style.display = 'none';
      return;
    }

    dropdown.innerHTML = '';
    items.forEach(item => {
      const row = document.createElement('div');
      row.className = 'search-drop-item';
      row.onclick = () => {
        dropdown.style.display = 'none';
        openDetailModal(item);
      };
      row.innerHTML = `
        <img class="search-drop-thumb" src="${escapeHtml(item.poster || CLEAN_POSTER_SVG)}" alt="${escapeHtml(item.title)}" onerror="this.src='${CLEAN_POSTER_SVG}'">
        <div class="search-drop-info">
          <h4>${escapeHtml(item.title)}</h4>
          <div class="search-drop-meta">
            <span style="color: var(--color-primary); font-weight: 700;">${escapeHtml(item.type?.toUpperCase() || '')}</span>
            <span>${escapeHtml(item.year || '')}</span>
            ${item.rating ? `<span>&#9733; ${escapeHtml(item.rating)}</span>` : ''}
          </div>
        </div>
      `;
      dropdown.appendChild(row);
    });
    dropdown.style.display = 'block';
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    dropdown.style.display = 'none';
  }
}

async function performSearch(q) {
  if (!q) return;

  const catalog = document.getElementById('catalogViews');
  const catPage = document.getElementById('categoryPageView');
  const settingsPage = document.getElementById('settingsPageView');
  const searchSec = document.getElementById('searchResultsSection');
  const grid = document.getElementById('searchResultsGrid');
  const title = document.getElementById('searchQueryTitle');
  const count = document.getElementById('searchResultCount');

  currentActiveTab = 'search';
  document.querySelectorAll('.nav-link-btn').forEach(btn => btn.classList.remove('active'));

  catalog.style.display = 'none';
  catPage.style.display = 'none';
  if (settingsPage) settingsPage.style.display = 'none';
  searchSec.style.display = 'block';

  title.textContent = `Hasil Pencarian: "${q}"`;
  grid.innerHTML = `
    <div class="loading-state-container" style="grid-column: 1 / -1; padding: 70px 0;">
      <div class="netflix-spinner"></div>
      <span class="loading-label">Mencari tayangan...</span>
    </div>
  `;

  if (catalogSearchCtrl) {
    try { catalogSearchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  catalogSearchCtrl = ctrl;

  try {
    const res = await fetch(`/api/search?q=${encodeURIComponent(q)}`, { signal: ctrl.signal });
    const data = await res.json();
    if (ctrl.signal.aborted) return;
    const rawMap = {
      anime: { key: 'anime', label: 'Anime', items: data.anime || [] },
      movies: { key: 'movies', label: 'Film Bioskop', items: data.movies || [] },
      drakor: { key: 'drakor', label: 'Drama Korea & Asia', items: data.drakor || [] },
      series: { key: 'series', label: 'Series Barat', items: data.series || [] }
    };
    const orderKeys = Array.isArray(data.recommendedOrder) && data.recommendedOrder.length === 4
      ? data.recommendedOrder
      : ['anime', 'movies', 'drakor', 'series'];
    const groups = orderKeys.map(k => rawMap[k]).filter(g => g && g.items.length > 0);
    const totalFound = groups.reduce((n, g) => n + g.items.length, 0);

    grid.innerHTML = '';
    count.textContent = `${totalFound} Ditemukan`;
    count.style.display = 'inline-block';

    if (totalFound === 0) {
      grid.innerHTML = `<p style="grid-column: 1/-1; text-align: center; color: #888888; padding: 60px;">Tidak ada judul yang cocok dengan pencarian Anda.</p>`;
      return;
    }

    const filterRow = document.createElement('div');
    filterRow.className = 'netflix-row-tabs';
    filterRow.style.cssText = 'grid-column: 1 / -1; margin: 4px 0 8px; flex-wrap: wrap;';
    let activeSearchCat = 'all';

    const renderSearchGroups = () => {
      grid.querySelectorAll('.search-group-hdr, .search-group-card').forEach(el => el.remove());
      const toRender = activeSearchCat === 'all' ? groups : groups.filter(g => g.key === activeSearchCat);
      toRender.forEach(grp => {
        const hdr = document.createElement('h3');
        hdr.className = 'search-group-hdr';
        hdr.style.cssText = 'grid-column: 1 / -1; margin: 18px 0 6px; font-size: 1.05rem; font-weight: 700; color: #ffffff;';
        hdr.textContent = `${grp.label} (${grp.items.length})`;
        grid.appendChild(hdr);
        grp.items.forEach(item => {
          const card = createNetflixCard(item);
          card.classList.add('search-group-card');
          grid.appendChild(card);
        });
      });
    };

    const addFilterBtn = (key, label) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `row-tab-pill ${key === 'all' ? 'active' : ''}`;
      btn.textContent = label;
      btn.onclick = () => {
        activeSearchCat = key;
        filterRow.querySelectorAll('.row-tab-pill').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        renderSearchGroups();
      };
      filterRow.appendChild(btn);
    };
    addFilterBtn('all', `Semua (${totalFound})`);
    groups.forEach(g => addFilterBtn(g.key, `${g.label} (${g.items.length})`));
    grid.appendChild(filterRow);
    renderSearchGroups();
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    grid.innerHTML = `<p style="grid-column: 1/-1; text-align: center; color: var(--color-primary); padding: 60px;">Gagal mengambil hasil pencarian.</p>`;
  }
}

// =========================================================
// FAVORITES & HISTORY PERSISTENCE
// =========================================================
function toggleCardFavorite(btn, item) {
  let favs = getStorage('enigma_favorites_v2');
  const idx = favs.findIndex(f => isSameMedia(f, item));
  if (idx !== -1) {
    favs.splice(idx, 1);
    btn.classList.remove('active');
    btn.innerHTML = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" width="14" height="14"><line x1="12" y1="5" x2="12" y2="19"></line><line x1="5" y1="12" x2="19" y2="12"></line></svg>`;
    showToast('Dihapus dari Daftar Saya.');
  } else {
    favs.unshift(item);
    btn.classList.add('active');
    btn.innerHTML = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" width="14" height="14"><polyline points="20 6 9 17 4 12"></polyline></svg>`;
    showToast('Ditambahkan ke Daftar Saya.');
  }
  setStorage('enigma_favorites_v2', favs);
  renderFavoritesRow();
}


function toggleModalFavorite() {
  if (!activeMedia) return;
  let favs = getStorage('enigma_favorites_v2');
  const idx = favs.findIndex(f => String(f.id) === String(activeMedia.id) && (!f.type || !activeMedia.type || f.type === activeMedia.type));
  if (idx !== -1) {
    favs.splice(idx, 1);
    showToast('Dihapus dari Daftar Saya.');
  } else {
    favs.unshift(activeMedia);
    showToast('Ditambahkan ke Daftar Saya.');
  }
  setStorage('enigma_favorites_v2', favs);
  updateModalFavIcon();
  renderFavoritesRow();
  if (currentActiveTab === 'favorites') renderFavoritesPage();
}

function updateModalFavIcon() {
  if (!activeMedia) return;
  const favs = getStorage('enigma_favorites_v2');
  const isFav = favs.some(f => String(f.id) === String(activeMedia.id) && (!f.type || !activeMedia.type || f.type === activeMedia.type));
  const icon = document.getElementById('modalFavIcon');
  const btn = document.getElementById('modalFavBtn');

  if (isFav) {
    btn.classList.add('active');
    icon.innerHTML = `<polyline points="20 6 9 17 4 12"></polyline>`;
  } else {
    btn.classList.remove('active');
    icon.innerHTML = `<line x1="12" y1="5" x2="12" y2="19"></line><line x1="5" y1="12" x2="19" y2="12"></line>`;
  }
}


function isMovieCompletedForHistory(type, watchedSeconds, durationSeconds) {
  const isSeries = type === 'tv' || type === 'anime' || type === 'drakor' || type === 'series';
  const isMovie = type === 'movie' || !isSeries;
  return Boolean(
    isMovie &&
    Number.isFinite(durationSeconds) &&
    durationSeconds > 60 &&
    Number.isFinite(watchedSeconds) &&
    watchedSeconds >= 0 &&
    (watchedSeconds / durationSeconds) >= 0.99
  );
}

function removeFromHistory(item) {
  if (!item) return;
  try {
    const prev = getStorage('enigma_history_v2');
    if (!Array.isArray(prev) || prev.length === 0) return;
    const next = prev.filter(h => !isSameMedia(h, item));
    if (next.length !== prev.length) {
      setStorage('enigma_history_v2', next);
      renderHistoryRow();
      if (typeof currentActiveTab !== 'undefined' && currentActiveTab === 'history') {
        renderHistoryPage();
      }
    }
  } catch (e) {
    console.warn('removeFromHistory error:', e);
  }
}

function saveToHistory(item, season, episode, watchedSeconds = 2, durationSeconds = 0) {
  try {
    if (!item) return;
    let hist = getStorage('enigma_history_v2');
    const isSeries = item.type === 'tv' || item.type === 'anime' || item.type === 'drakor' || item.type === 'series';
    const isMovie = item.type === 'movie' || !isSeries;
    const validDur = Number.isFinite(durationSeconds) && durationSeconds > 60
      ? Math.round(durationSeconds)
      : (Number.isFinite(item.durationSeconds) && item.durationSeconds > 60 ? Math.round(item.durationSeconds) : 0);

    if (isMovie && validDur > 60 && isMovieCompletedForHistory('movie', watchedSeconds, validDur)) {
      removeFromHistory(item);
      return;
    }

    // Calculate actual realistic progress based on real duration when available
    const totalEstSec = validDur > 60 ? validDur : (isMovie ? 7200 : (24 * 60));
    let calculatedProgress = Math.round((watchedSeconds / totalEstSec) * 100);
    // Visual minimal sliver: 1% if watched 2-5 seconds, up to 98%
    calculatedProgress = Math.max(1, Math.min(98, calculatedProgress));

    const modalMatch = isSameMedia(currentModalItem, item) ? currentModalItem : null;
    hist = hist.filter(h => !isSameMedia(h, item));
    const fullItem = {
      ...item,
      type: isMovie ? 'movie' : item.type,
      poster: item.poster || modalMatch?.poster || '',
      backdrop: item.backdrop || modalMatch?.backdrop || '',
      imdb_id: item.imdb_id || modalMatch?.imdb_id || '',
      tmdb_id: item.tmdb_id || modalMatch?.tmdb_id || '',
      original_title: item.original_title || modalMatch?.original_title || '',
      original_name: item.original_name || modalMatch?.original_name || '',
      year: item.year || modalMatch?.year || '',
      idMal: item.idMal || modalMatch?.idMal || null,
      source: item.source || modalMatch?.source || '',
      durationSeconds: validDur > 60 ? validDur : 0,
      season: isMovie ? null : season,
      episode: isMovie ? null : episode,
      timestamp: Date.now(),
      progress: calculatedProgress,
      watchedSeconds: watchedSeconds
    };
    hist.unshift(fullItem);
    if (hist.length > 30) hist = hist.slice(0, 30);
    setStorage('enigma_history_v2', hist);
  } catch (e) {
    console.warn('saveToHistory error:', e);
  }
}

function sanitizeHistoryStorage() {
  try {
    let hist = getStorage('enigma_history_v2');
    if (Array.isArray(hist) && hist.length > 0) {
      let changed = false;
      hist = hist.filter(h => {
        if (!h) {
          changed = true;
          return false;
        }
        const isSeries = h.type === 'tv' || h.type === 'anime' || h.type === 'drakor' || h.type === 'series';
        if (!isSeries || h.type === 'movie') {
          h.type = 'movie';
          if (h.episode || h.season) {
            h.episode = null;
            h.season = null;
            changed = true;
          }
          if ((typeof h.progress === 'number' && h.progress >= 99) || isMovieCompletedForHistory('movie', h.watchedSeconds, h.durationSeconds)) {
            changed = true;
            return false;
          }
        }
        // Reset legacy fake progress that was uniformly ~47% to realistic slivers
        if (h.progress && h.progress >= 40 && h.progress <= 55 && !h.watchedSeconds) {
          h.progress = 2;
          changed = true;
        }
        return true;
      });
      if (changed) setStorage('enigma_history_v2', hist);
    }
  } catch(e) {}
}

function clearAllHistory() {
  setStorage('enigma_history_v2', []);
  renderHistoryRow();
  const catPage = document.getElementById('categoryPageView');
  if (catPage.style.display !== 'none') {
    renderHistoryPage();
  }
  showToast('Riwayat tontonan telah dibersihkan.');
}

// =========================================================
// KEYBOARD CONTROLS & TOAST
// =========================================================
// Keyboard shortcuts live in public/player.js

// =========================================================
// SETTINGS & SYSTEM PREFERENCES ENGINE (DEDICATED PAGE)
// =========================================================


function updateSettingsPageUI() {
  Object.entries(ENIGMA_PREF_DEFS).forEach(([key, spec]) => {
    const el = document.getElementById(spec.el);
    if (!el) return;
    const val = getEnigmaPref(key);
    if (spec.type === 'toggle') {
      el.checked = val === '1';
    } else {
      el.value = val;
      if (el.tagName === 'SELECT' && !Array.from(el.options).some(o => o.value === val)) {
        el.value = spec.def;
      }
    }
  });

  const hist = getStorage('enigma_history_v2');
  const favs = getStorage('enigma_favorites_v2');
  const statHist = document.getElementById('statHistoryCount');
  if (statHist) statHist.textContent = `${hist.length} Riwayat / ${favs.length} Favorit`;

  const syncCount = Object.keys(loadSavedSubSyncMap()).length;
  const statSync = document.getElementById('statSubSyncCount');
  if (statSync) statSync.textContent = `${syncCount} Judul`;
}

function savePlayerSetting(key, val) {
  const spec = ENIGMA_PREF_DEFS[key];
  if (!spec) return;
  try { localStorage.setItem(spec.storageKey, String(val)); } catch {}

  if (key === 'qualityPref' && typeof isPlayerOpen !== 'undefined' && isPlayerOpen && typeof hlsInstance !== 'undefined' && hlsInstance && typeof pickPreferredHlsLevel === 'function') {
    const nxtIdx = pickPreferredHlsLevel(hlsInstance.levels, val, false);
    if (typeof manualHlsLevelIdx !== 'undefined') manualHlsLevelIdx = nxtIdx;
    hlsInstance.nextLevel = nxtIdx;
    hlsInstance.loadLevel = nxtIdx;
    if (typeof renderHlsQualityMenu === 'function') renderHlsQualityMenu();
    if (typeof updateActiveResLabel === 'function') updateActiveResLabel();
  } else if (key === 'pictureMode' && typeof applyVideoPictureSettings === 'function') {
    applyVideoPictureSettings();
  } else if (key === 'statsHud' && typeof updatePlayerStatsHud === 'function') {
    updatePlayerStatsHud();
  } else if (key === 'audioProfile' || key === 'audioNorm' || key === 'audioBoost') {
    if (typeof applyAudioSettings === 'function') applyAudioSettings();
    if (typeof renderAudioDspMenu === 'function') renderAudioDspMenu();
    if (typeof updatePlayerStatsHud === 'function') updatePlayerStatsHud();
  } else if (key === 'subSize') {
    if (typeof setSubFontSize === 'function') setSubFontSize(val, true);
  } else if (key === 'subStyle' || key === 'subPosition') {
    if (typeof applySubtitleAppearance === 'function') applySubtitleAppearance();
  } else if (key === 'autoHideDuration') {
    if (typeof window.refreshPlayerAutoHidePref === 'function') window.refreshPlayerAutoHidePref();
  }

  const label = spec.label || key;
  const valStr = spec.type === 'toggle' ? (String(val) === '1' ? 'Aktif' : 'Nonaktif') : String(val);
  showToast(`${label}: ${valStr}`);
}

async function clearEnigmaCache(mode = 'all') {
  try {
    showToast('Membersihkan berkas cache & memori sementara...');
    await fetch('/api/clear-cache').catch(() => {});

    if (window.electronAPI && typeof window.electronAPI.clearCache === 'function') {
      await Promise.resolve(window.electronAPI.clearCache()).catch(() => {});
    }

    if ('caches' in window) {
      const keys = await caches.keys();
      for (const k of keys) {
        await caches.delete(k);
      }
    }

    if (mode === 'all') {
      const keepPrefixes = ['enigma_pref_', 'enigma_resume_', 'enigma_sub_sync_'];
      const keepExact = new Set(['enigma_favorites_v2', 'enigma_history_v2']);
      Object.keys(localStorage).forEach(k => {
        if (!keepExact.has(k) && !keepPrefixes.some(p => k.startsWith(p))) {
          localStorage.removeItem(k);
        }
      });
    }

    showToast('Cache berhasil dibersihkan! Memuat ulang sistem...');
    setTimeout(() => {
      window.location.reload();
    }, 800);
  } catch (err) {
    showToast('Pembersihan cache selesai. Memuat ulang...');
    setTimeout(() => {
      window.location.reload();
    }, 600);
  }
}

function resetAllSettingsToDefault() {
  Object.values(ENIGMA_PREF_DEFS).forEach(spec => {
    try { localStorage.removeItem(spec.storageKey); } catch {}
  });
  updateSettingsPageUI();
  if (typeof setSubFontSize === 'function') setSubFontSize('md', true);
  if (typeof applySubtitleAppearance === 'function') applySubtitleAppearance();
  if (typeof applyVideoPictureSettings === 'function') applyVideoPictureSettings();
  if (typeof applyAudioSettings === 'function') applyAudioSettings();
  if (typeof renderAudioDspMenu === 'function') renderAudioDspMenu();
  if (typeof updatePlayerStatsHud === 'function') updatePlayerStatsHud();
  showToast('Seluruh preferensi berhasil dikembalikan ke standar pabrik.');
}

function clearSavedSubSyncOffsets() {
  try { localStorage.removeItem('enigma_sub_sync_v1'); } catch {}
  subtitleSyncOffset = 0.0;
  subtitleSyncRate = 1.0;
  syncSubTimingUI();
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  updateSettingsPageUI();
  showToast('Seluruh offset sinkronisasi subtitle direset.');
}

function clearEnigmaHistoryOnly() {
  setStorage('enigma_history_v2', []);
  renderHistoryRow();
  updateSettingsPageUI();
  showToast('Riwayat tontonan berhasil dikosongkan.');
}

function triggerPatcherExe() {
  if (window.electronAPI && typeof window.electronAPI.openPatcher === 'function') {
    window.electronAPI.openPatcher();
    showToast('Menjalankan ENIGMA-Patcher.exe...');
  } else {
    showToast('Buka file ENIGMA-Patcher.exe di folder installers untuk memperbarui patch.');
  }
}

let toastTimer = null;
function showToast(msg) {
  const toast = document.getElementById('toast');
  toast.textContent = msg;
  toast.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    toast.classList.remove('show');
  }, 2600);
}

// =========================================================
// INTERACTIVE SERVER CONTROLS
// =========================================================
// Player menus, quick toggle & subtitle parser are in public/player.js

async function selectQuickSubtitle(choice) {
  closeAllPlayerMenus();
  const subLabel = document.getElementById('playerActiveSubName');
  const overlay = document.getElementById('playerSubtitleOverlay');
  const curSrv = streamServers[currentServerIndex];

  if (choice === 'off') {
    subtitleEnabled = false;
    if (overlay) overlay.style.display = 'none';
    if (subLabel) {
      if (subLabel.textContent && subLabel.textContent !== 'Sub: Off') lastActiveSubLabel = subLabel.textContent;
      subLabel.textContent = 'Sub: Off';
    }
    if (typeof updateSubtitleDisplay === 'function') updateSubtitleDisplay(0);
    if (typeof syncSubtitleMenuState === 'function') syncSubtitleMenuState('off');
    if (typeof renderProviderSubtitlesMenu === 'function') renderProviderSubtitlesMenu();
    showToast('Subtitle dinonaktifkan');
    return;
  }

  subtitleEnabled = true;

  if (choice === 'id') {
    if (curSrv && curSrv.audioBadge === 'Sub Indo Hardsub') {
      if (subLabel) subLabel.textContent = 'Hardsub Indo';
      if (overlay) overlay.style.display = 'none';
      if (typeof syncSubtitleMenuState === 'function') syncSubtitleMenuState('id');
      if (typeof renderProviderSubtitlesMenu === 'function') renderProviderSubtitlesMenu();
      showToast('Hardsub Indonesia aktif');
      return;
    }
    userManualSubSync = false;
    showToast('Memuat subtitle Bahasa Indonesia...');
    await autoLoadIndonesianSubtitle();
  } else if (choice === 'id-translate') {
    const mySeq = typeof subtitleReqSeq !== 'undefined' ? ++subtitleReqSeq : 0;
    if (typeof currentSubIsManual !== 'undefined') currentSubIsManual = true;
    showToast('Menerjemahkan subtitle WEB English ke Indonesia...');
    try {
      const searchUrl = typeof buildSubSearchUrl === 'function'
        ? buildSubSearchUrl('en')
        : `/api/subtitles/search?type=${activeMedia.type || 'movie'}&id=${activeMedia.id}&query=${encodeURIComponent(activeMedia.title || '')}&lang=en`;
      const res = await fetch(searchUrl);
      const data = await res.json();
      if ((typeof subtitleReqSeq !== 'undefined' && mySeq !== subtitleReqSeq) || !isPlayerOpen) return;
      const cands = (data?.subtitles || []).filter(s => !s.isCamSync && !s.durationMismatch);
      let topEn = cands[0] || (data?.subtitles || [])[0];
      let trOpts = { reqSeq: mySeq, menuMode: 'id-auto' };

      // Pick & pre-sync best English source acoustically when HLS audio is available
      if (cands.length > 0 && typeof canUseTier1HlsAudio === 'function' && canUseTier1HlsAudio(curSrv) && typeof solveAcousticAlignment === 'function') {
        const pool = cands.slice(0, 3);
        const [extracted] = await Promise.all([
          typeof extractHlsAcousticWindows === 'function'
            ? extractHlsAcousticWindows(curSrv.url, currentSubtitleRawCues || [], null).catch(() => null)
            : Promise.resolve(null),
          ...pool.map(async (s) => {
            if (!s?.url) return;
            try {
              const jUrl = s.url.startsWith('/api/subtitles/')
                ? `${s.url}${s.url.includes('?') ? '&' : '?'}format=json`
                : `/api/subtitles/vtt?url=${encodeURIComponent(s.url)}&format=json`;
              const jr = await fetch(jUrl, { signal: AbortSignal.timeout(3500) });
              if (!jr.ok) return;
              const j = await jr.json();
              if (Array.isArray(j?.cues) && j.cues.length >= 20) s._prefetchedCues = j.cues;
            } catch {}
          })
        ]);
        if ((typeof subtitleReqSeq !== 'undefined' && mySeq !== subtitleReqSeq) || !isPlayerOpen) return;
        const wins = extracted?.wins || acousticWindowCache?.wins;
        if (Array.isArray(wins) && wins.length >= 3) {
          const effDur = extracted?.totalDur || acousticWindowCache?.totalDur || (getVideoEl()?.duration || 0);
          let bestCand = null;
          let bestAc = null;
          for (const s of pool) {
            if (!Array.isArray(s._prefetchedCues)) continue;
            const ac = solveAcousticAlignment(s._prefetchedCues, wins, effDur);
            if (ac && ac.ok && (!bestAc || ac.bestR > bestAc.bestR)) {
              bestAc = ac;
              bestCand = s;
            }
          }
          if (bestCand && bestAc) {
            topEn = bestCand;
            if (bestAc.locked && typeof acousticToBakeTransform === 'function' && typeof formatAcousticLabel === 'function') {
              const tf = acousticToBakeTransform(bestAc.bestScale, bestAc.bestOffset);
              const lbl = formatAcousticLabel(bestAc.bestOffset, bestAc.bestScale, bestAc.bestR, Boolean(bestAc.isPiecewise));
              const nearZero = !bestAc.isPiecewise && Math.abs(bestAc.bestOffset) < 0.20 && Math.abs(bestAc.bestScale - 1.0) < 0.0006;
              trOpts.autoOffset = tf.bakeOffset;
              trOpts.autoScale = tf.bakeScale;
              trOpts.piecewiseSegments = bestAc.piecewiseSegments || null;
              trOpts.acousticStreamSig = typeof getActiveStreamSig === 'function' ? getActiveStreamSig() : '';
              trOpts.acousticLockState = {
                status: nearZero ? 'verified' : 'locked',
                text: lbl, r: bestAc.bestR, margin: bestAc.margin, offset: bestAc.bestOffset, scale: bestAc.bestScale
              };
            }
          }
        }
      }

      if (topEn && topEn.url) {
        if (typeof resetSubOffset === 'function') resetSubOffset(true);
        await translateAndApplySubtitle(topEn.url, topEn.name, trOpts);
      } else {
        showToast('Subtitle sumber English tidak ditemukan');
      }
    } catch {
      showToast('Gagal menerjemahkan subtitle');
    }
  } else if (choice === 'en') {
    const mySeq = typeof subtitleReqSeq !== 'undefined' ? ++subtitleReqSeq : 0;
    if (typeof currentSubIsManual !== 'undefined') currentSubIsManual = true;
    showToast('Memuat subtitle English...');
    const curProv = String(streamServers[currentServerIndex]?.provider || '').toLowerCase();
    const provEn = typeof pickBestProviderEnSub === 'function'
      ? pickBestProviderEnSub(curProv)
      : ((curProv && Array.isArray(providerSubtitles))
          ? providerSubtitles.find(s => s && s.provider && s.provider.toLowerCase() === curProv && /eng|\ben\b/i.test(`${s.lang} ${s.label}`))
          : null);
    try {
      const searchUrl = typeof buildSubSearchUrl === 'function'
        ? buildSubSearchUrl('en')
        : `/api/subtitles/search?type=${activeMedia.type || 'movie'}&id=${activeMedia.id}&query=${encodeURIComponent(activeMedia.title || '')}&lang=en`;
      const res = await fetch(searchUrl);
      const data = await res.json();
      if ((typeof subtitleReqSeq !== 'undefined' && mySeq !== subtitleReqSeq) || !isPlayerOpen) return;
      const cands = (data?.subtitles || []).filter(s => !s.isCamSync && !s.durationMismatch);
      const topEngSub = cands[0] || (data?.subtitles || [])[0];
      if (topEngSub?.url) {
        if (typeof resetSubOffset === 'function') resetSubOffset(true);
        const ok = await applySubtitle(topEngSub.url, topEngSub.name || 'Sub: English', false, true, mySeq, 'en', { menuMode: 'en' });
        if (ok) {
          showToast(`Subtitle English aktif (${topEngSub.sourceLabel || 'OpenSubtitles'})`);
          return;
        }
      }
    } catch {}
    if ((typeof subtitleReqSeq !== 'undefined' && mySeq !== subtitleReqSeq) || !isPlayerOpen) return;
    if (provEn) {
      if (typeof resetSubOffset === 'function') resetSubOffset(true);
      await applySubtitle(provEn.url, provEn.label || 'English', false, true, mySeq, 'en', { menuMode: 'en' });
      return;
    }
    showToast('Subtitle English tidak ditemukan');
  }
}

// =========================================================
// ACTIVE SUBTITLE ENGINE, UPLOAD & SEARCH (NUVIO CINEMA SYSTEM)
// =========================================================

function triggerLocalSubUpload() {
  const fileInput = document.getElementById('localSubFileInput');
  if (fileInput) {
    fileInput.value = '';
    fileInput.click();
  }
}

function handleLocalSubUpload(event) {
  const file = event.target.files?.[0];
  if (!file) return;

  const reader = new FileReader();
  reader.onload = function(e) {
    let content = '';
    try {
      const buf = new Uint8Array(e.target.result);
      content = new TextDecoder('utf-8', { fatal: false }).decode(buf);
      if ((content.match(/\uFFFD/g) || []).length > 3) {
        content = new TextDecoder('windows-1252').decode(buf);
      }
    } catch {
      content = String(e.target.result || '');
    }
    const cues = parseSubtitlesClient(content);
    if (!cues || cues.length === 0) {
      showToast('Gagal membaca format subtitle. Pastikan file berformat .srt, .vtt, atau .ass valid.');
      return;
    }

    if (typeof setActiveSubtitleCues === 'function') {
      setActiveSubtitleCues(cues, cues);
    } else {
      currentSubtitleRawCues = cues.map(c => ({ start: c.start, end: c.end, text: c.text }));
      currentSubtitleCues = cues;
    }
    currentSubtitleUrl = 'local://' + file.name;
    subtitleEnabled = true;
    userManualSubSync = false;
    if (typeof subtitleReqSeq !== 'undefined') subtitleReqSeq++;
    if (typeof currentSubIsManual !== 'undefined') currentSubIsManual = true;

    const subLabel = document.getElementById('playerActiveSubName');
    if (subLabel) {
      subLabel.textContent = `Sub: ${file.name.slice(0, 14)}`;
    }

    if (typeof syncSubtitleMenuState === 'function') syncSubtitleMenuState('file');
    if (typeof renderProviderSubtitlesMenu === 'function') renderProviderSubtitlesMenu();
    if (typeof resetLocalAcousticState === 'function') resetLocalAcousticState(true);
    updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
    closeAllPlayerMenus();
    closeSubtitleModal();
    showToast(`Subtitle lokal aktif: ${file.name} (${cues.length} dialog)`);
    if (typeof scheduleAcousticSync === 'function') scheduleAcousticSync({ force: true });
  };
  reader.onerror = function() {
    showToast('Gagal membuka file subtitle dari komputer.');
  };
  reader.readAsArrayBuffer(file);
}

async function openSubtitleModal() {
  const modal = document.getElementById('subtitleSearchModal');
  if (!modal) return;
  modal.style.display = 'flex';

  const infoP = document.getElementById('subModalMediaInfo');
  const searchInput = document.getElementById('subSearchInput');

  if (activeMedia) {
    const epStr = activeMedia.type === 'movie' ? 'Film Lengkap' : `Season ${currentSeason} - Episode ${currentEpisode}`;
    if (infoP) infoP.textContent = `${activeMedia.title} • ${epStr}`;
    if (searchInput) searchInput.value = activeMedia.title || '';
  }

  // Auto trigger search on modal open
  await executeSubtitleSearch();
}

function closeSubtitleModal() {
  const modal = document.getElementById('subtitleSearchModal');
  if (modal) modal.style.display = 'none';
}

function handleSubtitleModalBackdrop(event) {
  if (event && event.target && event.target.id === 'subtitleSearchModal') {
    closeSubtitleModal();
  }
}

async function executeSubtitleSearch() {
  const container = document.getElementById('subResultsContainer');
  const searchInput = document.getElementById('subSearchInput');
  if (!container) return;

  container.innerHTML = `
    <div class="sub-loading-state">
      <div class="cinema-spinner" style="width: 26px; height: 26px;"></div>
      <p>Mencari subtitle terverifikasi (WEB-DL Stream &amp; OpenSubtitles)...</p>
    </div>
  `;

  const queryVal = searchInput ? searchInput.value.trim() : (activeMedia?.title || '');
  const mediaType = activeMedia?.type || 'movie';
  const mediaId = activeMedia?.id || '';
  const season = activeMedia?.resolvedSeason || currentSeason || 1;
  const episode = currentEpisode || 1;

  if (subSearchCtrl) {
    try { subSearchCtrl.abort(); } catch {}
  }
  const ctrl = new AbortController();
  subSearchCtrl = ctrl;

  try {
    const tmdbVal = activeMedia?.tmdb_id || (mediaType !== 'anime' ? mediaId : '');
    const tmdbParam = tmdbVal ? `&tmdb_id=${encodeURIComponent(tmdbVal)}` : '';
    const imdbParam = activeMedia?.imdb_id ? `&imdb_id=${encodeURIComponent(activeMedia.imdb_id)}` : '';
    const malParam = activeMedia?.idMal ? `&mal_id=${encodeURIComponent(activeMedia.idMal)}` : '';
    const durSec = Math.round(getVideoEl()?.duration || 0);
    const durParam = durSec > 60 ? `&dur=${durSec}` : '';
    const curSrv = streamServers[currentServerIndex];
    const srcParam = activeMedia?.source ? `&source=${encodeURIComponent(activeMedia.source)}` : '';
    const streamHint = curSrv ? `&stream=${encodeURIComponent(`${curSrv.name || ''} ${curSrv.quality || ''}`.trim())}` : '';
    const res = await fetch(`/api/subtitles/search?type=${encodeURIComponent(mediaType)}&id=${encodeURIComponent(mediaId)}${srcParam}${tmdbParam}${imdbParam}${malParam}&season=${season}&episode=${episode}&query=${encodeURIComponent(queryVal)}${streamHint}${durParam}`, { signal: ctrl.signal });
    const data = await res.json();
    if (ctrl.signal.aborted) return;
    allFetchedSubtitles = data.subtitles || [];
    filterSubtitleLang(activeSubFilterLang || '');
  } catch(e) {
    if (e && e.name === 'AbortError') return;
    container.innerHTML = `
      <div class="sub-empty-state">
        <p>Gagal mencari subtitle. Periksa koneksi internet Anda.</p>
        <button class="btn-sync-reset" onclick="executeSubtitleSearch()">Coba Lagi</button>
      </div>
    `;
  }
}

function filterSubtitleLang(lang) {
  activeSubFilterLang = lang;
  document.querySelectorAll('.sub-filter-tab').forEach(tab => {
    const isCurrent = (lang === '' && tab.id === 'subTabAll') ||
                      (lang === 'id' && tab.id === 'subTabId') ||
                      (lang === 'en' && tab.id === 'subTabEn');
    tab.classList.toggle('active', isCurrent);
  });

  if (!lang) {
    renderSubtitleResults(allFetchedSubtitles);
  } else if (lang === 'id') {
    renderSubtitleResults(allFetchedSubtitles.filter(s => s.isIndonesian));
  } else if (lang === 'en') {
    renderSubtitleResults(allFetchedSubtitles.filter(s => s.isEnglish));
  }
}

function renderSubtitleResults(subs) {
  const container = document.getElementById('subResultsContainer');
  if (!container) return;
  container.innerHTML = '';

  if (!subs || subs.length === 0) {
    container.innerHTML = `
      <div class="sub-empty-state">
        <p>Tidak ada subtitle ditemukan untuk kategori ini.</p>
        <p style="font-size: 0.8rem; color: #666666;">Coba ubah kata kunci pencarian atau pilih tab "Semua Subtitle".</p>
      </div>
    `;
    return;
  }

  subs.forEach((sub, idx) => {
    const card = document.createElement('div');
    const isSelected = currentSubtitleUrl === sub.url;
    card.className = `sub-result-card ${isSelected ? 'active-selected' : ''}`;
    card.dataset.subUrl = sub.url;
    card.id = `subCard_${idx}`;

    const info = document.createElement('div');
    info.className = 'sub-card-info';

    const title = document.createElement('div');
    title.className = 'sub-card-title';
    title.textContent = sub.name;
    title.title = sub.name;

    const meta = document.createElement('div');
    meta.className = 'sub-card-meta';

    const langPill = document.createElement('span');
    langPill.className = `sub-lang-pill ${sub.isIndonesian ? 'id' : (sub.isEnglish ? 'en' : 'other')}`;
    langPill.textContent = sub.isIndonesian ? 'INDONESIA' : (sub.isEnglish ? 'ENGLISH' : sub.langName.toUpperCase());

    const fmtTag = document.createElement('span');
    fmtTag.className = 'sub-format-tag';
    const releaseBadge = sub.isCamSync ? 'CAM/TS (Kamera)' : (sub.autoTranslateRecommended ? 'Auto-Translate (Sinkron)' : (sub.sourceLabel || sub.releaseType || ''));
    const cueStr = sub.cueCount ? `${sub.cueCount} dialog` : '';
    const endMin = sub.lastCueSec > 60 ? `~${Math.round(sub.lastCueSec / 60)}m` : '';
    const mismatchStr = sub.durationMismatch ? 'Durasi Berbeda' : '';
    const tagParts = [releaseBadge, endMin, cueStr, mismatchStr, sub.releaseGroup && sub.releaseGroup !== 'Streaming WEB-DL' ? `Rel: ${sub.releaseGroup}` : ''].filter(Boolean);
    fmtTag.textContent = tagParts.length ? tagParts.join(' · ') : 'UTF-8 SRT';
    if (sub.durationMismatch) fmtTag.style.color = '#fbbf24';

    meta.appendChild(langPill);
    meta.appendChild(fmtTag);

    info.appendChild(title);
    info.appendChild(meta);

    const actions = document.createElement('div');
    actions.className = 'sub-card-actions';

    const btnApply = document.createElement('button');
    btnApply.type = 'button';
    btnApply.className = `btn-sub-apply ${isSelected ? 'selected' : ''}`;
    btnApply.textContent = isSelected ? 'Terpasang' : 'Gunakan Subtitle';
    btnApply.onclick = () => {
      if (typeof resetSubOffset === 'function') resetSubOffset(true);
      const modalSource = sub.isIndonesian ? 'id' : (sub.isEnglish ? 'en' : 'custom');
      applySubtitle(sub.url, sub.name, sub.isIndonesian, false, null, modalSource);
    };
    actions.appendChild(btnApply);

    // If English subtitle, offer auto-translation to Indonesian option
    if (sub.isEnglish) {
      const btnTrans = document.createElement('button');
      btnTrans.type = 'button';
      btnTrans.className = 'btn-sub-trans';
      btnTrans.textContent = 'Terjemahkan ke Indo';
      btnTrans.title = 'Terjemahkan subtitle bahasa Inggris ini ke Bahasa Indonesia otomatis';
      btnTrans.onclick = () => {
        if (typeof resetSubOffset === 'function') resetSubOffset(true);
        translateAndApplySubtitle(sub.url, sub.name);
      };
      actions.appendChild(btnTrans);
    }

    card.appendChild(info);
    card.appendChild(actions);
    container.appendChild(card);
  });
}

function highlightActiveSubtitleCard(url) {
  document.querySelectorAll('.sub-result-card').forEach(card => {
    const isMatch = Boolean(url) && card.dataset.subUrl === url;
    card.classList.toggle('active-selected', isMatch);
    const btn = card.querySelector('.btn-sub-apply');
    if (btn) {
      btn.classList.toggle('selected', isMatch);
      btn.textContent = isMatch ? 'Terpasang' : 'Gunakan Subtitle';
    }
  });
}

// applySubtitle, updateSubtitleDisplay & autoLoadIndonesianSubtitle live in public/player.js

async function translateAndApplySubtitle(subUrl, subName, opts = null) {
  const mySeq = (opts && opts.reqSeq != null)
    ? opts.reqSeq
    : (typeof subtitleReqSeq !== 'undefined' ? ++subtitleReqSeq : 0);
  if (typeof currentSubIsManual !== 'undefined') currentSubIsManual = true;
  try {
    if (!opts?.reqSeq) showToast('Menerjemahkan subtitle ke Bahasa Indonesia...');
    let targetUrl = subUrl;
    let extraParam = '';
    if (String(subUrl || '').startsWith('/api/subtitles/vtt?')) {
      const qs = new URLSearchParams(subUrl.split('?')[1] || '');
      if (qs.get('url')) targetUrl = qs.get('url');
      if (qs.get('hid')) extraParam += `&hid=${encodeURIComponent(qs.get('hid'))}`;
      if (qs.get('season')) extraParam += `&season=${encodeURIComponent(qs.get('season'))}`;
      if (qs.get('ep')) extraParam += `&ep=${encodeURIComponent(qs.get('ep'))}`;
    } else if (typeof activeMedia !== 'undefined' && activeMedia && activeMedia.type !== 'movie') {
      const effSeason = activeMedia.resolvedSeason || currentSeason || 1;
      if (currentEpisode > 0) extraParam += `&season=${encodeURIComponent(effSeason)}&ep=${encodeURIComponent(currentEpisode)}`;
    }
    const res = await fetch(`/api/subtitles/translate?url=${encodeURIComponent(targetUrl)}${extraParam}`);
    const data = await res.json();
    if ((typeof subtitleReqSeq !== 'undefined' && mySeq !== subtitleReqSeq) || !isPlayerOpen) return;
    if (!data || !Array.isArray(data.cues)) {
      showToast('Gagal menerjemahkan subtitle');
      return;
    }

    const rawCues = data.cues;
    const hasSavedManual = typeof hasSavedSubSyncEntry === 'function' && hasSavedSubSyncEntry(subUrl);
    const bakedCues = (!hasSavedManual && typeof bakeCueAlignment === 'function')
      ? bakeCueAlignment(rawCues, opts?.autoScale || 1.0, opts?.autoOffset || 0.0, opts?.piecewiseSegments || null)
      : rawCues.map(c => ({ start: c.start, end: c.end, text: c.text }));
    if (typeof setActiveSubtitleCues === 'function') {
      setActiveSubtitleCues(bakedCues, rawCues);
    } else {
      currentSubtitleRawCues = rawCues.map(c => ({ start: c.start, end: c.end, text: c.text }));
      currentSubtitleCues = bakedCues;
    }
    currentSubtitleUrl = subUrl;
    subtitleEnabled = true;
    loadSubtitleSyncForMedia(subUrl);

    const subLabel = document.getElementById('playerActiveSubName');
    if (subLabel) subLabel.textContent = 'Sub: Indo (Auto)';

    if (typeof syncSubtitleMenuState === 'function') syncSubtitleMenuState(opts?.menuMode || 'id-auto');
    if (typeof renderProviderSubtitlesMenu === 'function') renderProviderSubtitlesMenu();
    highlightActiveSubtitleCard(subUrl);
    updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
    closeSubtitleModal();
    if (opts?.acousticLockState) {
      if (typeof resetLocalAcousticState === 'function') resetLocalAcousticState(false);
      if (typeof setAcousticSyncState === 'function') {
        setAcousticSyncState(opts.acousticLockState.status, opts.acousticLockState.text, opts.acousticLockState);
      }
      if (typeof acousticLockedStreamSig !== 'undefined') acousticLockedStreamSig = opts.acousticStreamSig || (typeof getActiveStreamSig === 'function' ? getActiveStreamSig() : '');
      if (typeof acousticLockedSubKey !== 'undefined' && typeof getActiveSubSyncKey === 'function') acousticLockedSubKey = getActiveSubSyncKey();
    } else if (!userManualSubSync && typeof scheduleAcousticSync === 'function') {
      if (typeof resetLocalAcousticState === 'function') resetLocalAcousticState(true);
      scheduleAcousticSync({ force: true });
    }
    if (data.translated === false) {
      showToast('Terjemahan dibatasi layanan; subtitle asli dipasang — jalankan Sync Audio bila perlu.');
    } else if (opts?.acousticLockState) {
      showToast(opts.acousticLockState.text || 'Subtitle terjemahan & Acoustic Sync aktif!');
    } else {
      showToast('Subtitle berhasil diterjemahkan & dipasang!');
    }
  } catch (e) {
    showToast('Gagal menerjemahkan subtitle');
  }
}

function adjustSubOffset(delta) {
  userManualSubSync = true;
  subtitleSyncOffset = Math.round((subtitleSyncOffset + delta) * 10) / 10;
  syncSubTimingUI();
  persistCurrentSubSync();
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  const formatted = (subtitleSyncOffset >= 0 ? '+' : '') + subtitleSyncOffset.toFixed(1) + 's';
  showToast(`Sinkronisasi subtitle: ${formatted}`);
}

function setSubRate(rate) {
  userManualSubSync = true;
  const num = parseFloat(rate);
  subtitleSyncRate = (Number.isFinite(num) && num > 0.8 && num < 1.2) ? num : 1.0;
  syncSubTimingUI();
  persistCurrentSubSync();
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  const tag = Math.abs(subtitleSyncRate - 1) < 0.005 ? '1.0x Normal' : (subtitleSyncRate < 1 ? '-4% (25→24fps)' : '+4% (24→25fps)');
  showToast(`Drift FPS subtitle: ${tag}`);
}

function resetSubOffset(isSilent = false) {
  userManualSubSync = false;
  if (typeof acousticLocalAutoApplied !== 'undefined') acousticLocalAutoApplied = 0;
  subtitleSyncOffset = 0.0;
  subtitleSyncRate = 1.0;
  syncSubTimingUI();
  if (!isSilent) persistCurrentSubSync();
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  if (!isSilent) showToast('Sinkronisasi subtitle direset ke 0.0s');
}

function setSubFontSize(size, silent = false) {
  if (!['sm', 'md', 'lg', 'xl'].includes(size)) size = 'md';
  subtitleFontSize = size;
  try { localStorage.setItem('enigma_pref_sub_size', size); } catch {}
  const box = document.getElementById('subtitleTextBox');
  if (box) {
    box.classList.remove('font-sm', 'font-md', 'font-lg', 'font-xl');
    box.classList.add(`font-${size}`);
  }
  const sizes = ['Sm', 'Md', 'Lg', 'Xl'];
  sizes.forEach(s => {
    const k = s.toLowerCase();
    const b1 = document.getElementById(`btnSubFont${s}`);
    const b2 = document.getElementById(`quickSubFont${s}`);
    if (b1) b1.classList.toggle('active', size === k);
    if (b2) b2.classList.toggle('active', size === k);
  });
  const sel = document.getElementById('settingSubSize');
  if (sel) sel.value = size;
  if (!silent) showToast(`Ukuran subtitle: ${size.toUpperCase()}`);
}

let lastActiveSubLabel = '';
function toggleSubtitleDisplay() {
  subtitleEnabled = !subtitleEnabled;
  const subLabel = document.getElementById('playerActiveSubName');
  if (subLabel) {
    if (!subtitleEnabled) {
      if (subLabel.textContent && subLabel.textContent !== 'Sub: Off') lastActiveSubLabel = subLabel.textContent;
      subLabel.textContent = 'Sub: Off';
    } else if (lastActiveSubLabel && lastActiveSubLabel !== 'Sub: Off') {
      subLabel.textContent = lastActiveSubLabel;
    }
  }
  if (typeof syncSubtitleMenuState === 'function') {
    syncSubtitleMenuState(subtitleEnabled ? '' : 'off');
  } else {
    const btn = document.getElementById('btnSubToggle');
    if (btn) btn.textContent = subtitleEnabled ? 'Matikan Subtitle' : 'Nyalakan Subtitle';
  }
  if (typeof renderProviderSubtitlesMenu === 'function') {
    renderProviderSubtitlesMenu();
  }
  updateSubtitleDisplay(getVideoEl()?.currentTime || 0);
  showToast(subtitleEnabled ? 'Subtitle diaktifkan' : 'Subtitle dinonaktifkan');
}
