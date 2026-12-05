const http = require('http');
const fs = require('fs');
const path = require('path');
const url = require('url');
const crypto = require('crypto');
const zlib = require('zlib');
const cheerio = require('cheerio');
const { smartRequest, smartFetch, getProxyHeaders, handleProxyRequest, warmStreamFirstSegment, clearDohCaches } = require('./lib/doh');
const { handleTorrentStream, stopAllTorrents, getTorrentStatus } = require('./lib/torrent');
const { getVerifiedStreams, resolveMediaContext, extractExternalWebSubs, warmUpProviders, clearProviderCaches } = require('./lib/providers');

const PORT = process.env.PORT || 4444;
let APP_VERSION = '1.0.3';
try { APP_VERSION = require('./package.json').version || APP_VERSION; } catch {}
const TMDB_KEY = process.env.TMDB_API_KEY || '4e44d9029b1270a757cddc766a1bcb63';
const TMDB_BASE = 'https://api.themoviedb.org/3';
const ANILIST_API = 'https://graphql.anilist.co';
const CLEAN_POSTER = "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='300' height='450' viewBox='0 0 300 450'%3E%3Crect width='300' height='450' fill='%2311161f'/%3E%3Ctext x='50%25' y='50%25' dominant-baseline='middle' text-anchor='middle' fill='%23475569' font-family='sans-serif' font-size='18'%3ENO POSTER%3C/text%3E%3C/svg%3E";

let currentActiveMedia = { type: 'movie', id: '569094', season: '1', episode: '1' };

// Dynamic current date YYYY-MM-DD in WIB (UTC+7)
function getTodayDate() {
  const wib = new Date(Date.now() + 7 * 3600000);
  return wib.toISOString().split('T')[0];
}

function getSafeReleaseDate() {
  return getTodayDate();
}

function isMovieReleased(m, todayStr = getTodayDate()) {
  if (!m || !m.release_date) return false;
  if (m.release_date > todayStr) return false;
  if (m.release_date < '1920-01-01') return false;
  if (typeof m.vote_count === 'number' && m.vote_count < 3) return false;
  return true;
}

function isSeriesReleased(t, todayStr = getTodayDate()) {
  if (!t || !t.first_air_date) return false;
  if (t.first_air_date > todayStr) return false;
  if (t.first_air_date < '1920-01-01') return false;
  if (typeof t.vote_count === 'number' && t.vote_count < 3) return false;
  return true;
}

function isAnimeReleased(m) {
  if (!m) return false;
  if (m.isAdult) return false;
  const genres = m.genres || [];
  if (genres.some(g => /hentai|erotica/i.test(g))) return false;
  if (m.status === 'NOT_YET_RELEASED' || m.status === 'CANCELLED') return false;
  
  if (m.startDate && m.startDate.year) {
    const wibNow = new Date(Date.now() + 7 * 3600000);
    const curY = wibNow.getUTCFullYear();
    const curM = wibNow.getUTCMonth() + 1;
    const curD = wibNow.getUTCDate();
    if (m.startDate.year > curY) return false;
    if (m.startDate.year === curY) {
      if (m.startDate.month && m.startDate.month > curM) return false;
      if (m.startDate.month === curM && m.startDate.day && m.startDate.day > curD) return false;
    }
  }

  // If ongoing/releasing, check next airing episode
  if (m.status === 'RELEASING' && m.nextAiringEpisode) {
    if (m.nextAiringEpisode.episode === 1) {
      const nowSec = Math.floor(Date.now() / 1000);
      if (m.nextAiringEpisode.airingAt && m.nextAiringEpisode.airingAt > nowSec) {
        return false; // Episode 1 has not aired yet
      }
    }
  }

  if (m.status === 'FINISHED' && (!m.episodes || m.episodes <= 0)) return false;

  return true;
}

// In-memory cache with caller-configurable TTL (default 1 hour)
const cache = new Map();
function getCached(key, ttlMs = null) {
  const item = cache.get(key);
  const effectiveTtl = ttlMs ?? item?.ttl ?? (1000 * 60 * 60);
  if (item && (Date.now() - item.time < effectiveTtl)) {
    return item.data;
  }
  return null;
}
function setCache(key, data, ttlMs = 1000 * 60 * 60) {
  cache.set(key, {
    time: Date.now(),
    ttl: Number.isFinite(ttlMs) && ttlMs > 0 ? ttlMs : (1000 * 60 * 60),
    data
  });
  if (cache.size > 160) {
    const oldest = cache.keys().next().value;
    if (oldest !== undefined) cache.delete(oldest);
  }
}

async function fetchJson(endpoint, options = {}) {
  try {
    const fetchOpts = {
      ...options,
      headers: {
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36',
        'Accept': 'application/json',
        ...options.headers
      }
    };
    if (!fetchOpts.signal && typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function') {
      fetchOpts.signal = AbortSignal.timeout(12000);
    }
    const res = await fetch(endpoint, fetchOpts);
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${res.statusText}`);
    return await res.json();
  } catch (err) {
    console.error(`[Fetch Error] ${endpoint}:`, err.message);
    return null;
  }
}

const subRawCache = new Map();
const translatedSubCache = new Map();
const subtitleSearchCache = new Map();
const SUBTITLE_SEARCH_CACHE_TTL_MS = 5 * 60 * 1000;

function withDeadline(promise, ms, fallback = []) {
  let timer = null;
  return Promise.race([
    Promise.resolve(promise).finally(() => clearTimeout(timer)),
    new Promise((resolve) => {
      timer = setTimeout(() => resolve(fallback), ms);
    })
  ]);
}

const KISSKH_SUB_KEYS = [
  { ext: '.txt1', key: Buffer.from('AmSmZVcH93UQUezi', 'utf8'), iv: Buffer.from('ReBKWW8cqdjPEnF6', 'utf8') },
  { ext: '.txt',  key: Buffer.from('8056483646328763', 'utf8'), iv: Buffer.from('6852612370185273', 'utf8') },
];

function decodeSubtitleBuffer(buf) {
  if (!Buffer.isBuffer(buf) || !buf.length) return '';
  if (buf.length >= 2 && buf[0] === 0xFF && buf[1] === 0xFE) {
    return buf.subarray(2).toString('utf16le');
  }
  if (buf.length >= 2 && buf[0] === 0xFE && buf[1] === 0xFF) {
    const evenLen = (buf.length - 2) & ~1;
    if (evenLen < 2) return '';
    const swapped = Buffer.from(buf.subarray(2, 2 + evenLen));
    swapped.swap16();
    return swapped.toString('utf16le');
  }
  if (buf.length >= 3 && buf[0] === 0xEF && buf[1] === 0xBB && buf[2] === 0xBF) {
    return buf.subarray(3).toString('utf8');
  }
  if (buf.length >= 32 && buf.length % 2 === 0) {
    const sampleBytes = Math.min(buf.length, 200);
    let oddNul = 0, evenNul = 0;
    for (let i = 0; i < sampleBytes; i++) {
      if (buf[i] === 0) { if (i % 2 === 1) oddNul++; else evenNul++; }
    }
    if (oddNul > sampleBytes / 4 && evenNul < 3) return buf.toString('utf16le');
    if (evenNul > sampleBytes / 4 && oddNul < 3) {
      const swapped = Buffer.from(buf);
      swapped.swap16();
      return swapped.toString('utf16le');
    }
  }
  const utf8 = buf.toString('utf8');
  if (utf8.includes('\uFFFD')) {
    try { return new TextDecoder('windows-1252').decode(buf); } catch { return buf.toString('latin1'); }
  }
  return utf8;
}

function tryDecryptAesCbcBase64(b64Str, keyBuf, ivBuf) {
  try {
    const clean = String(b64Str || '').replace(/\s+/g, '');
    if (!clean || clean.length < 16 || clean.length % 4 !== 0 || !/^[A-Za-z0-9+/]+={0,2}$/.test(clean)) return null;
    const raw = Buffer.from(clean, 'base64');
    if (raw.length < 16 || raw.length % 16 !== 0) return null;
    const dec = crypto.createDecipheriv('aes-128-cbc', keyBuf, ivBuf);
    const out = Buffer.concat([dec.update(raw), dec.final()]).toString('utf8');
    if (!out || out.includes('\uFFFD') || /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/.test(out)) return null;
    return out;
  } catch {
    return null;
  }
}

function decryptKisskhSubtitleIfNeeded(rawText, urlHint = '') {
  if (!rawText) return '';
  const trimmed = String(rawText).replace(/^\uFEFF/, '').trim();
  if (!trimmed) return '';
  const preferTxt1 = /\.txt1(?:$|[?#])/i.test(String(urlHint || ''));
  const pairs = preferTxt1 ? KISSKH_SUB_KEYS : [KISSKH_SUB_KEYS[1], KISSKH_SUB_KEYS[0]];

  if (!trimmed.includes('-->') && /^[A-Za-z0-9+/=\r\n\s]{32,}$/.test(trimmed)) {
    for (const p of pairs) {
      const whole = tryDecryptAesCbcBase64(trimmed, p.key, p.iv);
      if (whole && (whole.includes('-->') || /^Dialogue:\s/im.test(whole))) return whole;
    }
  }

  const lines = String(rawText).split(/\r?\n/);
  const b64LineRe = /^[A-Za-z0-9+/]{16,}={0,2}$/;
  const isEncExt = /\.txt\d*(?:$|[?#])/i.test(String(urlHint || ''));
  let b64Count = 0;
  for (const l of lines) {
    const t = l.trim();
    if (b64LineRe.test(t) && t.length % 4 === 0) b64Count++;
  }
  if (!b64Count || (!isEncExt && b64Count < 2)) return rawText;

  let activePair = null;
  const out = lines.map((line) => {
    const t = line.trim();
    if (!b64LineRe.test(t) || t.length % 4 !== 0) return line;
    const tryOrder = activePair ? [activePair, ...pairs.filter(p => p !== activePair)] : pairs;
    for (const p of tryOrder) {
      const dec = tryDecryptAesCbcBase64(t, p.key, p.iv);
      if (dec !== null) {
        activePair = p;
        return dec;
      }
    }
    return line;
  });
  return out.join('\n');
}

function getImplicitSubtitleHeaders(url) {
  const s = String(url || '').toLowerCase();
  if (s.includes('mysubsplay.com') || s.includes('megaplay.buzz')) {
    return { 'Referer': 'https://megaplay.buzz/', 'Origin': 'https://megaplay.buzz' };
  }
  if (s.includes('kisskh.ovh') || s.includes('kisskh.co') || s.includes('kisskh.')) {
    return { 'Referer': 'https://kisskh.ovh/', 'Origin': 'https://kisskh.ovh' };
  }
  if (s.includes('hakunaymatata.com') || s.includes('vidlink.pro')) {
    return { 'Referer': 'https://vidlink.pro/' };
  }
  if (s.includes('yifysubtitles.ch') || s.includes('yts-subs')) {
    return { 'Referer': 'https://yifysubtitles.ch/' };
  }
  if (s.includes('hianime.to')) {
    return { 'Referer': 'https://hianime.to/' };
  }
  if (s.includes('subf2m.co')) {
    return { 'Referer': String(url || '').split('#')[0].split('?')[0].replace(/\/download$/i, '') };
  }
  return {};
}

function listZipEntries(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 22) return [];
  const cdEntries = [];
  const minEocd = Math.max(0, buf.length - 65558);
  for (let i = buf.length - 22; i >= minEocd; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      const cdOffset = buf.readUInt32LE(i + 16);
      const total = buf.readUInt16LE(i + 10);
      let p = cdOffset;
      for (let k = 0; k < total && p <= buf.length - 46; k++) {
        if (buf.readUInt32LE(p) !== 0x02014b50) break;
        const compMethod = buf.readUInt16LE(p + 10);
        const compSize = buf.readUInt32LE(p + 20);
        const fnLen = buf.readUInt16LE(p + 28);
        const extraLen = buf.readUInt16LE(p + 30);
        const commentLen = buf.readUInt16LE(p + 32);
        const localHdrOff = buf.readUInt32LE(p + 42);
        if (localHdrOff + 30 <= buf.length && buf.readUInt32LE(localHdrOff) === 0x04034b50) {
          const filename = buf.toString('utf8', p + 46, Math.min(buf.length, p + 46 + fnLen));
          const lFnLen = buf.readUInt16LE(localHdrOff + 26);
          const lExtraLen = buf.readUInt16LE(localHdrOff + 28);
          const dataStart = localHdrOff + 30 + lFnLen + lExtraLen;
          cdEntries.push({ filename, compMethod, compSize, dataStart });
        }
        p += 46 + fnLen + extraLen + commentLen;
      }
      if (cdEntries.length) return cdEntries;
      break;
    }
  }
  const localEntries = [];
  let offset = 0;
  while (offset < buf.length - 30) {
    if (buf.readUInt32LE(offset) !== 0x04034b50) break;
    const flags = buf.readUInt16LE(offset + 6);
    const compMethod = buf.readUInt16LE(offset + 8);
    const compSize = buf.readUInt32LE(offset + 18);
    const fnLen = buf.readUInt16LE(offset + 26);
    const extraLen = buf.readUInt16LE(offset + 28);
    const filename = buf.toString('utf8', offset + 30, Math.min(buf.length, offset + 30 + fnLen));
    const dataStart = offset + 30 + fnLen + extraLen;
    localEntries.push({ filename, compMethod, compSize, dataStart });
    if (compSize === 0 && (flags & 0x08)) break;
    offset = dataStart + compSize;
  }
  return localEntries;
}

function extractEpisodeNumFromZipEntry(filename) {
  const base = String(filename || '').split('/').pop().replace(/\.(srt|vtt|ass|ssa)$/i, '');
  const mSe = base.match(/(?:s0*(\d{1,2})[\s._-]*e0*(\d{1,3})|(?<![a-z0-9])(\d{1,2})x0*(\d{1,3})(?![a-z0-9]))/i);
  if (mSe) return { season: parseInt(mSe[1] || mSe[3], 10), ep: parseInt(mSe[2] || mSe[4], 10), strong: true };
  const stripped = base
    .replace(/(?:aac|ac3|eac3|ddp?|dts)?[\s._-]*(?:2\.0|5\.1|7\.1)\b/gi, ' ')
    .replace(/\b(?:19\d{2}|20\d{2}|2160p?|1080p?|720p?|480p?|360p?|x26[45]|h\.?26[45]|hevc|10bit|8bit|aac\d*|eac3|ac3|atmos|truehd|dts|avc|nf|amzn|dsnp|hmax|web[-_.]?(?:dl|rip)|bdrip|hdrip|hdtv|bluray|remux|proper|repack|track\d*)\b/gi, ' ');
  const mEp = stripped.match(/(?:^|[\s._\-\[\(])(?:ep?|episode)?[\s._-]*0*([1-9]\d{0,2})(?:v\d+)?(?=[\s._\-\]\)]|$)/gi);
  if (mEp && mEp.length) {
    const last = mEp[mEp.length - 1];
    const numM = last.match(/(\d+)/);
    if (numM) return { season: 0, ep: parseInt(numM[1], 10), strong: false };
  }
  return null;
}

function extractSubtitleFromZip(buf, season = 1, ep = 0) {
  if (!Buffer.isBuffer(buf) || buf.length < 30) return null;
  const subEntries = listZipEntries(buf).filter(e =>
    e.filename && !e.filename.startsWith('__MACOSX') && !/\/\./.test(e.filename) && /\.(srt|vtt|ass|ssa)$/i.test(e.filename)
  );
  if (!subEntries.length) return null;

  let chosen = null;
  if (ep > 0) {
    const scored = subEntries.map((e) => {
      const info = extractEpisodeNumFromZipEntry(e.filename);
      let s = 0;
      if (info) {
        if (info.strong && info.season === season && info.ep === ep) s = 1000;
        else if (info.ep === ep && (info.season === 0 || info.season === season)) s = 600;
        else if (info.ep !== ep || (info.season > 0 && info.season !== season)) s = -500;
      }
      if (/\.srt$/i.test(e.filename)) s += 20;
      else if (/\.ass$/i.test(e.filename)) s += 15;
      if (/forced|comment|signs/i.test(e.filename)) s -= 120;
      return { e, s };
    }).sort((a, b) => b.s - a.s);
    if (scored[0] && scored[0].s >= 0) chosen = scored[0].e;
    else if (scored[0] && scored[0].s < 0) return null;
  }
  if (!chosen) {
    subEntries.sort((a, b) => {
      const extRank = (n) => (/\.srt$/i.test(n) ? 3 : (/\.ass$/i.test(n) ? 2 : 1));
      return extRank(b.filename) - extRank(a.filename) || a.filename.localeCompare(b.filename);
    });
    chosen = subEntries[0];
  }

  for (const cand of (chosen ? [chosen, ...subEntries.filter(x => x !== chosen)] : subEntries)) {
    if (cand.dataStart < 0 || cand.compSize <= 0 || cand.dataStart + cand.compSize > buf.length) continue;
    const compData = buf.subarray(cand.dataStart, cand.dataStart + cand.compSize);
    try {
      const rawBytes = cand.compMethod === 0
        ? compData
        : (cand.compMethod === 8 ? zlib.inflateRawSync(compData) : null);
      if (rawBytes && rawBytes.length) return decodeSubtitleBuffer(rawBytes);
    } catch {}
  }
  return null;
}

function extractFirstSrtFromZip(buf) {
  return extractSubtitleFromZip(buf, 1, 0);
}

async function fetchText(endpoint, timeoutMs = 5000, customHeaders = {}, opts = {}) {
  const implicit = getImplicitSubtitleHeaders(endpoint);
  const effectiveHdrs = { ...implicit, ...(customHeaders || {}) };
  const hdrKey = effectiveHdrs && Object.keys(effectiveHdrs).length ? JSON.stringify(effectiveHdrs) : '';
  const epSeason = parseInt(opts.season, 10) || 1;
  const epNum = parseInt(opts.ep, 10) || 0;
  const epKey = epNum > 0 ? `|s${epSeason}e${epNum}` : '';
  const cKey = `${endpoint}|${hdrKey}${epKey}`;
  const cached = subRawCache.get(cKey);
  if (cached && (Date.now() - cached.ts < 15 * 60 * 1000)) return cached.text;
  try {
    const r = await smartRequest(endpoint, { headers: effectiveHdrs, timeoutMs, maxBytes: 12 * 1024 * 1024 });
    if (r.status < 200 || r.status >= 400) return null;
    let rawBuf = r.body;
    let text = '';
    if (Buffer.isBuffer(rawBuf) && rawBuf.length >= 4 && rawBuf[0] === 0x50 && rawBuf[1] === 0x4B && rawBuf[2] === 0x03 && rawBuf[3] === 0x04) {
      text = extractSubtitleFromZip(rawBuf, epSeason, epNum) || '';
      if (!text) return null;
    } else {
      if (Buffer.isBuffer(rawBuf) && rawBuf.length >= 2 && rawBuf[0] === 0x1F && rawBuf[1] === 0x8B) {
        try { rawBuf = zlib.gunzipSync(rawBuf); } catch {}
      }
      const decoded = decodeSubtitleBuffer(rawBuf);
      text = decryptKisskhSubtitleIfNeeded(decoded, endpoint);
    }
    if (text) {
      subRawCache.set(cKey, { ts: Date.now(), text });
      if (subRawCache.size > 80) {
        const oldest = subRawCache.keys().next().value;
        if (oldest) subRawCache.delete(oldest);
      }
    }
    return text;
  } catch (err) {
    return null;
  }
}

// Subtitle Time Converter & Parser Engine
function timeToSeconds(tStr) {
  if (!tStr) return 0;
  const clean = tStr.replace(',', '.');
  const parts = clean.split(':');
  if (parts.length === 3) {
    const h = parseFloat(parts[0]) || 0;
    const m = parseFloat(parts[1]) || 0;
    const s = parseFloat(parts[2]) || 0;
    return h * 3600 + m * 60 + s;
  } else if (parts.length === 2) {
    const m = parseFloat(parts[0]) || 0;
    const s = parseFloat(parts[1]) || 0;
    return m * 60 + s;
  }
  return parseFloat(clean) || 0;
}

function secondsToVttTime(sec) {
  const totalMs = Math.max(0, Math.round((Number(sec) || 0) * 1000));
  const ms = totalMs % 1000;
  const totalSec = Math.floor(totalMs / 1000);
  const h = Math.floor(totalSec / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  const pad = (n, w = 2) => String(n).padStart(w, '0');
  return `${pad(h)}:${pad(m)}:${pad(s)}.${pad(ms, 3)}`;
}

const CP1252_REVERSE = new Map([
  [0x20AC, 0x80], [0x201A, 0x82], [0x0192, 0x83], [0x201E, 0x84], [0x2026, 0x85],
  [0x2020, 0x86], [0x2021, 0x87], [0x02C6, 0x88], [0x2030, 0x89], [0x0160, 0x8A],
  [0x2039, 0x8B], [0x0152, 0x8C], [0x017D, 0x8E], [0x2018, 0x91], [0x2019, 0x92],
  [0x201C, 0x93], [0x201D, 0x94], [0x2022, 0x95], [0x2013, 0x96], [0x2014, 0x97],
  [0x02DC, 0x98], [0x2122, 0x99], [0x0161, 0x9A], [0x203A, 0x9B], [0x0153, 0x9C],
  [0x017E, 0x9E], [0x0178, 0x9F]
]);

function fixSubtitleMojibake(text) {
  if (!text || !/(?:Ã[^\x00-\x7F]|Â[\xA0-\xBF]|â[^\x00-\x7F]|ï¸|ðŸ)/.test(text)) {
    return text;
  }
  const decoder = new TextDecoder('utf-8', { fatal: true });
  return text.replace(/[^\x00-\x7F]+/g, (segment) => {
    const bytes = [];
    for (const ch of segment) {
      const code = ch.codePointAt(0);
      if (code <= 0xFF) { bytes.push(code); continue; }
      const mapped = CP1252_REVERSE.get(code);
      if (mapped === undefined) return segment;
      bytes.push(mapped);
    }
    try {
      return decoder.decode(Uint8Array.from(bytes));
    } catch {
      return segment;
    }
  });
}

const SUB_PROMO_SITE_RE = /(?:\*?\s*open[*_.\s-]*sub(?:titles)?|\*?\s*sub[*_.\s-]*dl\b|opensubtitles\.(org|com)|osdb\.link|subscene\.com|yifysubtitles|subdl\.com|addic7ed\.com|podnapisi\.net|tvsubtitles\.net|moviesubtitles\.org|teksfilm|lebahganteng|islandsub|pecintasub|(?:https?:\/\/|www\.)\S+|freepalestina|\brawe\b|advertise your product|become vip member|remove all ads|please rate this subtitle|support us and become|downloaded from)/i;
const SUB_CREDIT_LINE_RE = /^\s*(?:sync(?:ed)?\s*(?:&|and)?\s*correct(?:ed|ions)?|resync(?:ed)?|encoded|ripped|subtitles?|terjemahan(?:\s+subtitle)?|teks\s*(?:bahasa\s*)?(?:indonesia|indo)?|sub\s*(?:indo(?:nesia)?|id)|alih\s*bahasa|penerjemah|penyelaras(?:an)?|diterjemahkan)\s*(?:by|oleh|:)\s*.{1,90}$/i;

function decodeHtmlEntities(str) {
  return String(str || '')
    .replace(/&amp;/gi, '&')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&nbsp;/gi, ' ');
}

function cleanSubtitleCueText(textLines) {
  const cleaned = textLines
    .flatMap(l => decodeHtmlEntities(l.replace(/\{[^}]*\}/g, '').replace(/<[^>]+>/g, '').replace(/\\h/gi, ' ').replace(/\\[Nn]/g, '\n')).split('\n'))
    .map(l => l.trim())
    .filter(l => l && !SUB_PROMO_SITE_RE.test(l) && !SUB_CREDIT_LINE_RE.test(l));
  const distinct = [];
  for (const line of cleaned) {
    if (!distinct.some(d => d.toLowerCase() === line.toLowerCase())) {
      distinct.push(line);
    }
  }
  return distinct.join('\n').trim();
}

function unwrapSubRequest(rawUrl, fallbackHid = '', fallbackSeason = 1, fallbackEp = 0) {
  const s = String(rawUrl || '');
  if (s.startsWith('/api/subtitles/vtt')) {
    try {
      const parsed = new URL('http://127.0.0.1' + s);
      const innerUrl = parsed.searchParams.get('url');
      const innerHid = parsed.searchParams.get('hid') || fallbackHid;
      const innerSeason = parseInt(parsed.searchParams.get('season'), 10) || fallbackSeason;
      const innerEp = parseInt(parsed.searchParams.get('ep'), 10) || fallbackEp;
      if (innerUrl) return { targetUrl: innerUrl, hid: innerHid || '', season: innerSeason, ep: innerEp };
    } catch {}
  }
  return { targetUrl: s, hid: fallbackHid || '', season: fallbackSeason, ep: fallbackEp };
}

function parseEpisodeTagInfo(name, reqSeason, reqEp, isSeries) {
  if (!isSeries) return { isWrongEp: false, exactMatch: false };
  const s = String(name || '');
  const m = s.match(/(?:s0?(\d{1,2})[\s._-]*e0?(\d{1,3})|(?<![a-z0-9])(\d{1,2})x0?(\d{1,3})(?![a-z0-9]))/i);
  if (!m) return { isWrongEp: false, exactMatch: false };
  const ps = parseInt(m[1] || m[3], 10);
  const pe = parseInt(m[2] || m[4], 10);
  if (ps === reqSeason && pe === reqEp) return { isWrongEp: false, exactMatch: true };
  return { isWrongEp: true, exactMatch: false };
}

function parseRuntimeTagSec(name) {
  const s = String(name || '');
  let m = s.match(/(?<![a-z0-9])(\d{1,3})m(\d{2})s?(?![a-z0-9])/i);
  if (m) return parseInt(m[1], 10) * 60 + parseInt(m[2], 10);
  m = s.match(/(?<![a-z0-9])(\d)h(\d{2})m(?![a-z0-9])/i);
  if (m) return parseInt(m[1], 10) * 3600 + parseInt(m[2], 10) * 60;
  return 0;
}

function scoreSubtitleRelease(name, isCamStream, meta = {}) {
  const n = String(name || '');
  const tok = (body) => new RegExp(`(?<![a-z0-9])(?:${body})(?![a-z0-9])`, 'i');
  const isCamSub = tok('(hd)?cam([-_. ]?rip)?|telesync|(hd)?ts([-_. ]?rip)?|telecine|tc([-_. ]?rip)?|hq[-_. ]?pre|pre[-_. ]?dvd|(dvd)?scr(eener)?|workprint|r[56]|hc[-_. ]?sub').test(n);
  const isWebDl = tok('web[-_.]?dl|webdl|amzn|amazon|nf|netflix|dsnp|disney\\+?|atvp|hmax|max|hulu|pcok|itunes|movies\\.?anywhere').test(n);
  const isBluRay = tok('blu[-_.]?ray|bdrip|brrip|remux|uhd|2160p|4k').test(n);
  const isWebRip = tok('webrip|web[-_.]?rip|web').test(n);
  const isHdRip = tok('hdrip').test(n);
  const isHdtv = tok('hdtv|pdtv|dsr|tvrip').test(n);
  const isDvdRip = tok('dvdrip|hqdvdrip|xvid').test(n) && !isBluRay && !isWebDl && !isWebRip;
  const isHighBit = tok('1080p|720p|ddp?5\\.1|atmos|x264|x265|h\\.?264|h\\.?265|hevc').test(n);
  const isHiSdh = /[\[(_.\s-](hi|sdh|cc)[\])_.\s-]?/i.test(n) || (/\bnon\s*hi\b/i.test(n) === false && /\.hi\./i.test(n));

  let score = 0;
  if (meta.isStreamWebSync) score += 150;
  if (!isCamStream) {
    if (isWebDl) score += 135;
    else if (isWebRip) score += 105;
    else if (isBluRay) score += 98;
    else if (isHdRip) score += 65;
    else if (isHdtv) score += meta.isHdtvStream ? 125 : 18;
    else if (isDvdRip) score += 10;
    else if (!isCamSub && !meta.isStreamWebSync) score += 48;
    if (isHighBit && !isCamSub) score += 12;
    if (isCamSub) score -= 300;
  } else {
    if (isCamSub) score += 110;
    else if (isWebDl || isBluRay || isWebRip) score -= 50;
  }

  const tagDur = parseRuntimeTagSec(n);
  const videoDur = Number(meta.videoDur) || 0;
  if (tagDur > 300 && videoDur > 300) {
    const diff = Math.abs(tagDur - videoDur);
    if (diff <= 35) score += 45;
    else if (diff > 90) score -= 90;
  }

  const dl = parseInt(meta.dlCount || 0, 10) || 0;
  if (dl > 0) score += Math.min(14, Math.floor(Math.log10(dl + 1) * 3.5));
  if (meta.exactEpMatch) score += 10;
  if (meta.epTitleMatch) score += 14;
  if (meta.isWrongEp) score -= 600;
  if (isHiSdh) score -= 6;
  if (/\.srt$/i.test(n)) score += 2;

  const releaseType = isCamSub
    ? 'CAM/TS'
    : (meta.isStreamWebSync ? 'WEB-DL Stream' : (isWebDl ? 'WEB-DL' : (isWebRip ? 'WEBRip' : (isBluRay ? 'BluRay' : (isHdRip ? 'HDRip' : (isHdtv ? 'HDTV' : (isDvdRip ? 'DVDRip' : '')))))));
  return { releaseScore: score, isCamSync: isCamSub, releaseType };
}

async function fetchOpenSubRest(imdbNum, isMovie, season, episode, subLang) {
  if (!imdbNum) return [];
  const basePath = isMovie
    ? `https://rest.opensubtitles.org/search/imdbid-${imdbNum}/sublanguageid-${subLang}`
    : `https://rest.opensubtitles.org/search/episode-${episode}/imdbid-${imdbNum}/season-${season}/sublanguageid-${subLang}`;
  try {
    const r = await smartRequest(basePath, {
      timeoutMs: 4500,
      headers: { 'X-User-Agent': 'TemporaryUserAgent', Accept: 'application/json' },
      insecure: true
    });
    if (r.status < 200 || r.status >= 400) return [];
    const parsed = JSON.parse(r.body.toString('utf8'));
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

async function fetchOpenSubRestByQuery(queryStr, isMovie, season, episode, subLang) {
  if (!queryStr || queryStr.trim().length < 2) return [];
  const cleanQ = encodeURIComponent(queryStr.trim().replace(/[^\w\s-]/g, ' '));
  const basePath = isMovie
    ? `https://rest.opensubtitles.org/search/query-${cleanQ}/sublanguageid-${subLang}`
    : `https://rest.opensubtitles.org/search/episode-${episode}/query-${cleanQ}/season-${season}/sublanguageid-${subLang}`;
  try {
    const r = await smartRequest(basePath, {
      timeoutMs: 5000,
      headers: { 'X-User-Agent': 'TemporaryUserAgent', Accept: 'application/json' },
      insecure: true
    });
    if (r.status < 200 || r.status >= 400) return [];
    const parsed = JSON.parse(r.body.toString('utf8'));
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

async function fetchYifySubtitles(imdbId) {
  if (!imdbId || !String(imdbId).startsWith('tt')) return [];
  try {
    const pageUrl = `https://yifysubtitles.ch/movie-imdb/${imdbId}`;
    const r = await smartRequest(pageUrl, { timeoutMs: 4500 });
    if (r.status < 200 || r.status >= 400) return [];
    const html = r.body.toString('utf8');
    const $ = cheerio.load(html);
    const results = [];
    $('tr').each((_, el) => {
      const lang = $(el).find('.sub-lang').text().trim().toLowerCase();
      const a = $(el).find('td:nth-child(3) a');
      const href = a.attr('href');
      const releaseName = a.text().trim().replace(/subtitle\s+/i, '');
      const rating = parseInt($(el).find('.rating-cell').text().trim(), 10) || 0;
      if (!href) return;
      const isIndo = lang === 'indonesian';
      const isEng = lang === 'english';
      if (!isIndo && !isEng) return;
      const zipPath = href.replace(/^\/subtitles\//, '/subtitle/') + '.zip';
      const zipUrl = `https://yifysubtitles.ch${zipPath}`;
      results.push({
        id: `yify_${href.replace(/[^a-zA-Z0-9_-]/g, '_')}`,
        url: `/api/subtitles/vtt?url=${encodeURIComponent(zipUrl)}`,
        rawFetchUrl: zipUrl,
        hid: '',
        lang: isIndo ? 'id' : 'en',
        langCode: isIndo ? 'id' : 'en',
        langName: isIndo ? 'Bahasa Indonesia' : 'English',
        name: releaseName || `Yify Subtitle (${lang})`,
        releaseGroup: 'YIFY',
        sourceTag: 'YIFY Subtitles',
        isStreamWebSync: false,
        dlCount: Math.max(1000, rating * 1000),
        fps: 23.976,
        isIndonesian: isIndo,
        isEnglish: isEng,
        format: 'srt'
      });
    });
    return results;
  } catch {
    return [];
  }
}

async function fetchSubf2mSubtitles(title, altTitle, year, treatAsMovie, season = 1, ep = 1) {
  const qList = [...new Set([title, altTitle].map(s => String(s || '').trim()).filter(Boolean))].slice(0, 2);
  if (!qList.length) return [];
  const norm = s => String(s || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  const toks = s => norm(s).split(/\s+/).filter(Boolean);
  const targetYear = parseInt(String(year || '').slice(0, 4), 10) || 0;

  try {
    let bestShowHref = '';
    let bestScore = -999;

    for (const q of qList) {
      const searchUrl = `https://subf2m.co/subtitles/searchbytitle?query=${encodeURIComponent(q)}`;
      const r = await smartRequest(searchUrl, { timeoutMs: 3000 });
      if (r.status < 200 || r.status >= 400) continue;
      const $ = cheerio.load(r.body.toString('utf8'));
      const qToks = toks(q);

      $('.title a').each((_, el) => {
        const href = String($(el).attr('href') || '').trim();
        const label = $(el).text().trim();
        if (!href.startsWith('/subtitles/') || !label) return;
        if (/\b(xxx|porn|parody|hentai)\b/i.test(label)) return;

        const yMatch = label.match(/\((\d{4})\)\s*$/);
        const candYear = yMatch ? parseInt(yMatch[1], 10) : 0;
        const cleanCand = label.replace(/\(\d{4}\)\s*$/, '').trim();
        const cToks = toks(cleanCand);
        const hits = qToks.filter(t => cToks.includes(t)).length;
        const recall = qToks.length ? (hits / qToks.length) : 0;
        if (recall < 0.6) return;

        let sc = Math.round(recall * 100);
        if (cToks.length === qToks.length && recall === 1.0) sc += 30;
        if (targetYear && candYear) {
          const diff = Math.abs(candYear - targetYear);
          if (diff === 0) sc += 80;
          else if (diff === 1) sc += 35;
          else if (diff >= 2) sc -= 120;
        }
        if (!treatAsMovie) {
          if (season === 1 && /\bfirst\s*season|\bseason\s*1\b/i.test(label)) sc += 30;
          else if (season === 2 && /\bsecond\s*season|\bseason\s*2\b/i.test(label)) sc += 35;
          else if (season === 1 && /\bsecond\s*season|\bseason\s*[2-9]\b/i.test(label)) sc -= 90;
        }
        if (sc > bestScore) {
          bestScore = sc;
          bestShowHref = href;
        }
      });
      if (bestScore >= 110) break;
    }

    if (!bestShowHref || bestScore < 45) return [];

    const langs = [
      { slug: 'indonesian', isIndo: true, isEng: false, code: 'id', name: 'Bahasa Indonesia' },
      { slug: 'english', isIndo: false, isEng: true, code: 'en', name: 'English' }
    ];
    const pages = await Promise.all(langs.map(async (lg) => {
      try {
        const res = await smartRequest(`https://subf2m.co${bestShowHref}/${lg.slug}`, { timeoutMs: 3000 });
        if (res.status < 200 || res.status >= 400) return { lg, items: [] };
        const $ = cheerio.load(res.body.toString('utf8'));
        const seenHref = new Set();
        const items = [];
        $('a').each((_, a) => {
          const href = String($(a).attr('href') || '').trim();
          const re = new RegExp(`^/subtitles/[^/]+/${lg.slug}/\\d+$`, 'i');
          if (!re.test(href) || seenHref.has(href)) return;
          seenHref.add(href);

          const rawText = $(a).closest('li.item, li, tr').text().replace(/\s+/g, ' ').trim();
          const cleanDesc = rawText.replace(/^(Indonesian|English)\s+/i, '').slice(0, 140).trim();
          if (!treatAsMovie) {
            const sMatch = cleanDesc.match(/\bseason\s*(\d+)\b/i);
            if (sMatch && parseInt(sMatch[1], 10) !== season) return;
            const rangeMatch = cleanDesc.match(/\b(?:episode|ep|eps)\.?\s*0*(\d+)\s*(?:-|s\/d|to)\s*0*(\d+)\b/i);
            if (rangeMatch) {
              const rFrom = parseInt(rangeMatch[1], 10);
              const rTo = parseInt(rangeMatch[2], 10);
              if (ep < rFrom || ep > rTo) return;
            }
          }
          const dlUrl = `https://subf2m.co${href}/download`;
          const vttQuery = `/api/subtitles/vtt?url=${encodeURIComponent(dlUrl)}${!treatAsMovie ? `&season=${season}&ep=${ep}` : ''}`;
          const idPart = href.split('/').pop();
          items.push({
            id: `subf2m_${lg.code}_${idPart}`,
            url: vttQuery,
            rawFetchUrl: dlUrl,
            hid: '',
            lang: lg.code,
            langCode: lg.code,
            langName: lg.name,
            name: cleanDesc || `Subf2m (${lg.name})`,
            releaseGroup: 'Subf2m',
            sourceTag: 'Subf2m',
            isStreamWebSync: false,
            dlCount: 3500,
            fps: 23.976,
            isIndonesian: lg.isIndo,
            isEnglish: lg.isEng,
            format: 'srt',
            isZipPack: !treatAsMovie
          });
        });
        return { lg, items: items.slice(0, 8) };
      } catch {
        return { lg, items: [] };
      }
    }));

    return pages.flatMap(p => p.items);
  } catch {
    return [];
  }
}

function hasValidReadableCues(cues) {
  if (!Array.isArray(cues) || !cues.length) return false;
  const maxSample = Math.min(cues.length, 30);
  const step = Math.max(1, Math.floor(cues.length / maxSample));
  let sampled = 0;
  let bad = 0;
  for (let i = 0; i < cues.length && sampled < maxSample; i += step) {
    sampled++;
    const lines = String(cues[i]?.text || '').split('\n').map(x => x.trim()).filter(Boolean);
    const isCipherLine = lines.some(l => l.length >= 20 && l.length % 4 === 0 && !/\s/.test(l) && /^[A-Za-z0-9+/]+={0,2}$/.test(l) && (/[+/=]/.test(l) || (/[A-Z]/.test(l) && /[a-z]/.test(l) && /\d/.test(l))));
    const hasCorruptChar = lines.some(l => l.includes('\uFFFD') || /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/.test(l));
    if (isCipherLine || hasCorruptChar) bad++;
  }
  if (sampled <= 2) return bad === 0;
  return (bad / sampled) < 0.35;
}

function compactKaraokeAndOverlapCues(rawCues) {
  if (!Array.isArray(rawCues) || rawCues.length < 2) return rawCues;
  const sorted = rawCues.slice().sort((a, b) => a.start - b.start || a.end - b.end);
  if (sorted.length <= 1400) return sorted;
  // Drop sub-80ms karaoke syllable flashes & collapse near-identical simultaneous dialogue cues
  const compacted = [];
  for (const c of sorted) {
    if ((c.end - c.start) < 0.08 && c.text.length <= 24) continue;
    const prev = compacted[compacted.length - 1];
    if (prev && Math.abs(prev.start - c.start) < 0.12 && prev.text === c.text) {
      prev.end = Math.max(prev.end, c.end);
      continue;
    }
    compacted.push({ ...c });
  }
  return compacted.length ? compacted : sorted;
}

function parseSrt(srtText) {
  if (!srtText) return [];
  const decrypted = decryptKisskhSubtitleIfNeeded(srtText);
  const normalized = fixSubtitleMojibake(decrypted.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n'));

  if (/^\[Script Info\]/im.test(normalized) || /^Dialogue:\s/im.test(normalized)) {
    let formatCols = ['Layer', 'Start', 'End', 'Style', 'Name', 'MarginL', 'MarginR', 'MarginV', 'Effect', 'Text'];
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
      const startIdx = formatCols.indexOf('start') >= 0 ? formatCols.indexOf('start') : 1;
      const endIdx = formatCols.indexOf('end') >= 0 ? formatCols.indexOf('end') : 2;
      const textIdx = formatCols.indexOf('text') >= 0 ? formatCols.indexOf('text') : (colCount - 1);
      const startSec = timeToSeconds(parts[startIdx]?.trim());
      const endSec = timeToSeconds(parts[endIdx]?.trim());
      const rawTxt = String(parts[textIdx] || '').replace(/\\[Nn]/g, '\n');
      if (/\{[^}]*\\p[1-9][^}]*\}/.test(rawTxt) || SUB_PROMO_SITE_RE.test(rawTxt)) continue;
      const text = cleanSubtitleCueText(rawTxt.split('\n'));
      if (!isNaN(startSec) && !isNaN(endSec) && endSec > startSec && text) {
        assCues.push({ start: startSec, end: endSec, text });
      }
    }
    const cleanAss = compactKaraokeAndOverlapCues(assCues);
    if (cleanAss.length) return hasValidReadableCues(cleanAss) ? cleanAss : [];
  }

  const blocks = normalized.trim().split(/\n(?:[ \t]*\n)+/);
  const cues = [];

  for (const block of blocks) {
    const lines = block.trim().split('\n');
    const timeLineIdx = lines.findIndex(l => l.includes('-->'));
    if (timeLineIdx === -1) continue;

    const timeLine = lines[timeLineIdx];
    const parts = timeLine.split('-->');
    const startSec = timeToSeconds(parts[0].trim().split(/\s+/)[0]);
    const endSec = timeToSeconds(parts[1].trim().split(/\s+/)[0]);

    const textLines = lines.slice(timeLineIdx + 1);
    if (SUB_PROMO_SITE_RE.test(textLines.join('\n'))) continue;
    const text = cleanSubtitleCueText(textLines);

    if (!isNaN(startSec) && !isNaN(endSec) && startSec >= 0 && endSec > startSec && text) {
      cues.push({ start: startSec, end: endSec, text });
    }
  }
  const cleanCues = compactKaraokeAndOverlapCues(stripTypingPromoStreaks(cues));
  return hasValidReadableCues(cleanCues) ? cleanCues : [];
}

/**
 * Strip progressive letter-by-letter promo animations (e.g. "O" -> "Op" -> "Ope" -> "Open*Sub...").
 */
function stripTypingPromoStreaks(cues) {
  if (!Array.isArray(cues) || cues.length < 4) return cues;
  const drop = new Set();
  for (let i = 0; i < cues.length; i++) {
    const t0 = cues[i].text.trim();
    if (t0.length > 3) continue;
    let endIdx = i;
    while (endIdx + 1 < cues.length && endIdx - i < 28) {
      const prev = cues[endIdx].text.trim();
      const next = cues[endIdx + 1].text.trim();
      if (next.length >= prev.length && next.toLowerCase().startsWith(prev.toLowerCase())) {
        endIdx++;
      } else {
        break;
      }
    }
    if (endIdx - i >= 3) {
      const peak = cues[endIdx].text.trim();
      if (/(?:open[*_.\s-]*sub|sub[*_.\s-]*dl|osdb\.link|\.org\b|\.com\b)/i.test(peak)) {
        for (let k = i; k <= endIdx; k++) drop.add(k);
        i = endIdx;
      }
    }
  }
  return drop.size ? cues.filter((_, idx) => !drop.has(idx)) : cues;
}

const ID_STOP_RE = /\b(aku|kamu|kau|kita|kami|tidak|tak|nggak|gak|yang|itu|ini|ada|bisa|sudah|udah|akan|untuk|dengan|apa|saya|dia|jangan|kalau|tapi|karena|harus|jadi|mau|lagi|dari|adalah|bukan|sangat|semua|saja|cuma|seperti|kenapa|siapa)\b/gi;
const EN_STOP_RE = /\b(the|and|you|that|this|with|have|what|your|from|they|was|were|are|for|not|but|his|her|she|there|been|would|could|should)\b/gi;
const MALAY_EXCLUSIVE_RE = /\b(awak|encik|puan|cikgu|kerana|selepas|sahaja|bercakap|hendak|macam\s+mana|macam\s+tu|macam\s+ni|takde|takkan|korang|diorang|depa|kat\s+sini|kat\s+situ|kat\s+mana|kat\s+dalam|kat\s+luar|pasal\s+apa|bila\s+awak|boleh\s+tak|kenapa\s+awak|apa\s+hal|terima\s+kasih\s+kerana|kerajaan|polis|hospital|pejabat|bilik|kereta|lapangan\s+terbang|seronok|risau|pening|beritahu\s+awak|jumpa\s+awak|tengok\s+ni|jangan\s+risau|betul\s+ke|agaknya|sebenarnya\s+awak|khabar|perkataan|pelajar|kolej|universiti|semester\s+akhir|emak|bapa|datuk)\b/gi;
const INDO_EXCLUSIVE_RE = /\b(kamu|anda|kalian|karena|setelah|saja|bicara|ngomong|ingin|nggak|enggak|gak|udah|banget|gimana|kenapa\s+kamu|terima\s+kasih\s+karena|pemerintah|polisi|rumah\s+sakit|kantor|kamar|mobil|bandara|senang|khawatir|pusing|bilang|lihat\s+ini|jangan\s+khawatir|beneran|memangnya|sebenarnya\s+kamu|kabar|mahasiswa|kampus|universitas|semester\s+terakhir|ayah|ibu|kakek)\b/gi;

function isValidIndonesianSubtitle(cues) {
  if (!Array.isArray(cues) || cues.length < 5) return false;
  const maxSample = Math.min(180, cues.length);
  const step = Math.max(1, Math.floor(cues.length / maxSample));
  const sampleParts = [];
  for (let i = 0; i < cues.length && sampleParts.length < maxSample; i += step) {
    sampleParts.push(cues[i].text || '');
  }
  const sample = sampleParts.join(' ');
  const letters = (sample.match(/[a-zA-Z\u0400-\u04FF\u0600-\u06FF\u3040-\u9FFF\uAC00-\uD7AF]/g) || []).length;
  const nonLatin = (sample.match(/[\u0400-\u04FF\u0600-\u06FF\u3040-\u9FFF\uAC00-\uD7AF]/g) || []).length;
  if (letters > 20 && (nonLatin / letters) > 0.2) return false;

  const idHits = (sample.match(ID_STOP_RE) || []).length;
  const enHits = (sample.match(EN_STOP_RE) || []).length;
  if (enHits >= 8 && idHits <= 2) return false;
  if (cues.length >= 20 && idHits < 2) return false;

  const malayHits = (sample.match(MALAY_EXCLUSIVE_RE) || []).length;
  const indoExHits = (sample.match(INDO_EXCLUSIVE_RE) || []).length;
  if (
    (malayHits >= 3 && malayHits >= indoExHits) ||
    (malayHits >= 2 && indoExHits === 0) ||
    (malayHits >= 5 && malayHits > indoExHits * 0.75)
  ) {
    return false;
  }
  return true;
}

function srtToVtt(srtText) {
  const cues = parseSrt(srtText);
  let vtt = 'WEBVTT\n\n';
  cues.forEach((c, idx) => {
    const startStr = secondsToVttTime(c.start);
    const endStr = secondsToVttTime(c.end);
    vtt += `${idx + 1}\n${startStr} --> ${endStr}\n${c.text}\n\n`;
  });
  return { vtt, cues };
}

async function resolveImdbId(type, id, title = '') {
  if (!id && !title) return null;
  if (typeof id === 'string' && id.startsWith('tt')) return id;

  if (type === 'anime') {
    try {
      const ctx = await resolveMediaContext({ type: 'anime', id, title });
      if (ctx?.imdbId) return ctx.imdbId;
      if (ctx?.tmdbId) id = ctx.tmdbId;
    } catch {}
  }

  let tmdbId = id;
  if ((!tmdbId || isNaN(tmdbId)) && title) {
    const sType = type === 'movie' ? 'movie' : 'tv';
    const sData = await fetchJson(`${TMDB_BASE}/search/${sType}?api_key=${TMDB_KEY}&query=${encodeURIComponent(title)}`);
    if (sData && sData.results && sData.results.length > 0) {
      tmdbId = sData.results[0].id;
    }
  }

  if (!tmdbId) return null;

  const extEndpoint = type === 'movie'
    ? `${TMDB_BASE}/movie/${tmdbId}/external_ids?api_key=${TMDB_KEY}`
    : `${TMDB_BASE}/tv/${tmdbId}/external_ids?api_key=${TMDB_KEY}`;

  const extData = await fetchJson(extEndpoint);
  if (extData && extData.imdb_id) {
    return extData.imdb_id;
  }
  if (type === 'movie') {
    const mData = await fetchJson(`${TMDB_BASE}/movie/${tmdbId}?api_key=${TMDB_KEY}`);
    if (mData && mData.imdb_id) return mData.imdb_id;
  }
  return null;
}

let gtxSingleCooldownUntil = 0;
const inflightTranslateMap = new Map();

function parseIdxTranslatedText(translatedFull, batch) {
  const byIdx = new Map();
  for (const m of String(translatedFull || '').matchAll(/(?:<<<|<<)\s*(\d+)\s*(?:>>>|>>)\s*([\s\S]*?)(?=(?:<<<|<<)\s*\d+\s*(?:>>>|>>)|$)/g)) {
    const idx = parseInt(m[1], 10);
    const txt = String(m[2] || '').replace(/\s+/g, ' ').trim();
    if (txt) byIdx.set(idx, txt);
  }
  if (byIdx.size >= Math.min(batch.length, Math.max(1, Math.ceil(batch.length * 0.5)))) {
    return batch.map((c, bIdx) => ({
      start: c.start,
      end: c.end,
      text: byIdx.get(bIdx) || c.text
    }));
  }
  const translatedLines = String(translatedFull || '').split('\n').map(l => l.replace(/(?:<<<|<<)\s*\d+\s*(?:>>>|>>)\s*/g, '').trim()).filter(Boolean);
  if (translatedLines.length === batch.length) {
    return batch.map((c, bIdx) => ({
      start: c.start,
      end: c.end,
      text: translatedLines[bIdx] || c.text
    }));
  }
  return null;
}

async function translateBatchViaGoogleWeb(joined, batch) {
  try {
    const payload = JSON.stringify([[['MkEWBc', JSON.stringify([[joined, 'auto', 'id', true], [null]]), null, 'generic']]]);
    const res = await fetch('https://translate.google.com/_/TranslateWebserverUi/data/batchexecute', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8',
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36'
      },
      body: 'f.req=' + encodeURIComponent(payload),
      signal: AbortSignal.timeout(10000)
    });
    if (!res.ok) return null;
    const raw = await res.text();
    const line = raw.split('\n').find(l => l.startsWith('[["wrb.fr"'));
    if (!line) return null;
    const outer = JSON.parse(line);
    const innerStr = outer?.[0]?.[2];
    if (!innerStr) return null;
    const inner = JSON.parse(innerStr);
    const segs = inner?.[1]?.[0]?.[0]?.[5] || [];
    const translatedFull = segs.map(s => s?.[0] || '').join('\n');
    if (!translatedFull) return null;
    return parseIdxTranslatedText(translatedFull, batch);
  } catch {
    return null;
  }
}

async function translateBatchViaGtxSingle(joined, batch) {
  if (Date.now() < gtxSingleCooldownUntil) return null;
  try {
    const body = new URLSearchParams({
      client: 'gtx',
      sl: 'auto',
      tl: 'id',
      dt: 't',
      q: joined
    });
    const res = await fetch('https://translate.googleapis.com/translate_a/single', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: body.toString(),
      signal: AbortSignal.timeout(6000)
    });
    if (res.status === 429 || res.status === 403) {
      gtxSingleCooldownUntil = Date.now() + 10 * 60 * 1000;
      return null;
    }
    if (!res.ok) return null;
    const raw = await res.text();
    if (!raw.trimStart().startsWith('[')) {
      gtxSingleCooldownUntil = Date.now() + 10 * 60 * 1000;
      return null;
    }
    const data = JSON.parse(raw);
    const translatedFull = (data?.[0] || []).map(item => item[0]).join('');
    return parseIdxTranslatedText(translatedFull, batch);
  } catch {
    return null;
  }
}

async function translateCues(cues, batchSize = 35) {
  const batches = [];
  for (let i = 0; i < cues.length; i += batchSize) {
    batches.push(cues.slice(i, i + batchSize));
  }

  const hasChanges = (batch, result) => {
    if (!Array.isArray(result)) return false;
    let changed = 0;
    for (let bIdx = 0; bIdx < result.length; bIdx++) {
      const prev = (batch[bIdx]?.text || '').replace(/\s+/g, ' ').trim();
      const next = (result[bIdx]?.text || '').replace(/\s+/g, ' ').trim();
      if (prev && next && prev.toLowerCase() !== next.toLowerCase()) changed++;
    }
    return changed >= Math.min(batch.length, batch.length >= 6 ? 2 : 1);
  };

  const translateOneBatchWithRetry = async (batch) => {
    const joined = batch.map((c, idx) => `<<<${idx}>>> ${c.text.replace(/\s*\n\s*/g, ' ').trim()}`).join('\n');
    for (let attempt = 0; attempt < 2; attempt++) {
      const webRes = await translateBatchViaGoogleWeb(joined, batch);
      if (hasChanges(batch, webRes)) return webRes;
      const gtxRes = await translateBatchViaGtxSingle(joined, batch);
      if (hasChanges(batch, gtxRes)) return gtxRes;
      if (attempt === 0) await new Promise((r) => setTimeout(r, 320));
    }
    return batch;
  };

  // Cap concurrency to 3 with gentle pacing so large subtitles translate fast without 429 limits
  const translatedBatches = new Array(batches.length);
  let cursor = 0;
  const worker = async () => {
    while (cursor < batches.length) {
      const idx = cursor++;
      translatedBatches[idx] = await translateOneBatchWithRetry(batches[idx]);
      if (cursor < batches.length) await new Promise((r) => setTimeout(r, 60));
    }
  };
  await Promise.all(Array.from({ length: Math.min(3, batches.length) }, worker));
  return translatedBatches.flat();
}

async function queryAniList(query, variables = {}) {
  const cacheKey = 'anilist_' + JSON.stringify({ query, variables });
  const cached = getCached(cacheKey);
  if (cached) return cached;

  const data = await fetchJson(ANILIST_API, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ query, variables })
  });

  if (data && data.data) {
    setCache(cacheKey, data.data);
    return data.data;
  }
  return null;
}

// Genres Mapping for TMDB
const TMDB_GENRES = {
  movie: [
    { id: '', name: 'Semua Genre' },
    { id: '28', name: 'Aksi' },
    { id: '12', name: 'Petualangan' },
    { id: '16', name: 'Animasi' },
    { id: '35', name: 'Komedi' },
    { id: '80', name: 'Kriminal' },
    { id: '18', name: 'Drama' },
    { id: '14', name: 'Fantasi' },
    { id: '27', name: 'Horor' },
    { id: '9648', name: 'Misteri' },
    { id: '10749', name: 'Romantis' },
    { id: '878', name: 'Fiksi Ilmiah' },
    { id: '53', name: 'Thriller' }
  ],
  tv: [
    { id: '', name: 'Semua Genre' },
    { id: '10759', name: 'Aksi & Petualangan' },
    { id: '16', name: 'Animasi' },
    { id: '35', name: 'Komedi' },
    { id: '80', name: 'Kriminal' },
    { id: '18', name: 'Drama' },
    { id: '10765', name: 'Sci-Fi & Fantasi' },
    { id: '9648', name: 'Misteri' },
    { id: '10768', name: 'Perang & Politik' }
  ],
  anime: [
    { id: '', name: 'Semua Genre' },
    { id: 'Action', name: 'Action' },
    { id: 'Adventure', name: 'Adventure' },
    { id: 'Comedy', name: 'Comedy' },
    { id: 'Drama', name: 'Drama' },
    { id: 'Fantasy', name: 'Fantasy' },
    { id: 'Horror', name: 'Horror' },
    { id: 'Romance', name: 'Romance' },
    { id: 'Sci-Fi', name: 'Sci-Fi' },
    { id: 'Slice of Life', name: 'Slice of Life' },
    { id: 'Supernatural', name: 'Supernatural' }
  ]
};

const TMDB_GENRE_ID_MAP = {
  28: 'Aksi', 12: 'Petualangan', 16: 'Animasi', 35: 'Komedi', 80: 'Kriminal',
  99: 'Dokumenter', 18: 'Drama', 10751: 'Keluarga', 14: 'Fantasi', 36: 'Sejarah',
  27: 'Horor', 10402: 'Musik', 9648: 'Misteri', 10749: 'Romantis', 878: 'Fiksi Ilmiah',
  10770: 'TV Movie', 53: 'Thriller', 10752: 'Perang', 37: 'Western',
  10759: 'Aksi & Petualangan', 10762: 'Anak', 10765: 'Sci-Fi & Fantasi', 10768: 'Perang & Politik'
};

// API Handlers
async function handleApi(req, res, pathname, query) {
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Access-Control-Allow-Origin', '*');

  const today = getTodayDate();

  // Clear in-memory server cache & P2P temp downloads
  if (pathname === '/api/clear-cache') {
    cache.clear();
    subRawCache.clear();
    translatedSubCache.clear();
    try { clearProviderCaches(); } catch {}
    try { await stopAllTorrents(); } catch {}
    res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
    return res.end(JSON.stringify({ success: true, message: 'Server cache & temp P2P berhasil dibersihkan.' }));
  }

  // App Version (synced from package.json)
  if (pathname === '/api/version') {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
    return res.end(JSON.stringify({ version: APP_VERSION }));
  }

  // 1. Genres List
  if (pathname === '/api/genres') {
    return res.end(JSON.stringify(TMDB_GENRES));
  }

  // 2. Trending Billboard / Hero + Row (All Categories: Movies, Series Barat, Drakor, Anime)
  if (pathname === '/api/trending') {
    const cached = getCached('trending_v14');
    if (cached) return res.end(JSON.stringify(cached));

    try {
      const safeCutoff = getTodayDate();
      const [blockbusters, trendingMovies, westernSeries, drakor, anime] = await Promise.all([
        fetchJson(`${TMDB_BASE}/discover/movie?api_key=${TMDB_KEY}&sort_by=popularity.desc&primary_release_date.gte=2018-01-01&primary_release_date.lte=${safeCutoff}&vote_count.gte=250&include_adult=false`).catch(() => null),
        fetchJson(`${TMDB_BASE}/discover/movie?api_key=${TMDB_KEY}&sort_by=vote_average.desc&vote_count.gte=500&primary_release_date.lte=${safeCutoff}&include_adult=false`).catch(() => null),
        fetchJson(`${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&with_original_language=en&without_genres=10764,10767&sort_by=popularity.desc&vote_count.gte=80&first_air_date.lte=${safeCutoff}&page=1`).catch(() => null),
        fetchJson(`${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&with_original_language=ko&with_genres=18&without_genres=16,10764,10767&sort_by=popularity.desc&vote_count.gte=25&first_air_date.lte=${safeCutoff}&page=1`).catch(() => null),
        queryAniList(`
          query {
            Page(page: 1, perPage: 50) {
              media(type: ANIME, isAdult: false, sort: POPULARITY_DESC, status_in: [FINISHED, RELEASING]) {
                id
                idMal
                title { romaji english native }
                coverImage { extraLarge large }
                bannerImage
                description
                averageScore
                episodes
                genres
                status
                seasonYear
                startDate { year month day }
                nextAiringEpisode { episode airingAt }
              }
            }
          }
        `).catch(() => null)
      ]);

      // Verified released blockbusters
      const verifiedBlockbusters = (blockbusters && blockbusters.results)
        ? blockbusters.results.filter(m => isMovieReleased(m, safeCutoff) && m.vote_count >= 250 && m.backdrop_path)
        : [];
      
      const validTrending = (trendingMovies && trendingMovies.results) 
        ? trendingMovies.results.filter(m => isMovieReleased(m, safeCutoff) && m.vote_count >= 300 && m.backdrop_path)
        : [];

      const movieMap = new Map();
      verifiedBlockbusters.forEach(m => movieMap.set(m.id, m));
      validTrending.forEach(m => { if (!movieMap.has(m.id)) movieMap.set(m.id, m); });
      const allMovies = Array.from(movieMap.values());

      // Filter out unreleased anime
      const validAnime = (anime && anime.Page && anime.Page.media)
        ? anime.Page.media.filter(isAnimeReleased)
        : [];

      const fmtMovies = allMovies.slice(0, 24).map(formatTmdbMovie);
      const fmtSeries = (westernSeries && westernSeries.results) ? westernSeries.results.filter(t => isSeriesReleased(t, safeCutoff) && t.vote_count >= 50).map(formatTmdbTv) : [];
      const fmtDrakor = (drakor && drakor.results) ? drakor.results.filter(t => isSeriesReleased(t, safeCutoff) && t.vote_count >= 20).map(formatTmdbTv) : [];
      const fmtAnime = validAnime.slice(0, 24).map(formatAniListAnime);
      const top10Pool = [];
      const bucketsTop = [fmtMovies, fmtAnime, fmtDrakor, fmtSeries];
      for (let i = 0; top10Pool.length < 10 && i < 6; i++) {
        for (const b of bucketsTop) {
          if (b[i] && top10Pool.length < 10 && !top10Pool.some(x => String(x.id) === String(b[i].id) && x.type === b[i].type)) {
            top10Pool.push(b[i]);
          }
        }
      }

      const result = {
        spotlight: (verifiedBlockbusters.length >= 5 ? verifiedBlockbusters.slice(0, 5) : allMovies.slice(0, 5)).map(formatTmdbMovie),
        top10: top10Pool,
        movies: fmtMovies,
        series: fmtSeries,
        drakor: fmtDrakor,
        anime: fmtAnime
      };

      if (result.movies.length > 0 || result.anime.length > 0 || result.series.length > 0) {
        setCache('trending_v14', result);
      }
      return res.end(JSON.stringify(result));
    } catch (err) {
      console.error('Error /api/trending:', err);
      return res.end(JSON.stringify({ spotlight: [], movies: [], series: [], drakor: [], anime: [] }));
    }
  }

  // 2.5 Live Anime Airing Schedule (Simulcast Calendar: AniList + AniSchedule / Crunchyroll)
  if (pathname === '/api/anime/schedule') {
    try {
      const offsetParam = parseInt(query.offset || '0', 10);
      const targetOffset = isNaN(offsetParam) ? 0 : Math.max(-3, Math.min(7, offsetParam));

      function getScheduleDayBounds(dayOffset = 0) {
        const now = new Date();
        const wibMs = now.getTime() + (7 * 3600000);
        const wibDate = new Date(wibMs);
        const year = wibDate.getUTCFullYear();
        const month = wibDate.getUTCMonth();
        const date = wibDate.getUTCDate() + dayOffset;
        const startUtcMs = Date.UTC(year, month, date, 0, 0, 0) - (7 * 3600000);
        const startSec = Math.floor(startUtcMs / 1000);
        const endSec = startSec + 86400;
        const targetWibDate = new Date(startUtcMs + (7 * 3600000));
        const dayNames = ['Minggu', 'Senin', 'Selasa', 'Rabu', 'Kamis', 'Jumat', 'Sabtu'];
        const dayNamesShort = ['Min', 'Sen', 'Sel', 'Rab', 'Kam', 'Jum', 'Sab'];
        const dayIdx = targetWibDate.getUTCDay();
        const monthsId = ['Jan', 'Feb', 'Mar', 'Apr', 'Mei', 'Jun', 'Jul', 'Agu', 'Sep', 'Okt', 'Nov', 'Des'];
        return {
          offset: dayOffset,
          startSec,
          endSec,
          dayIndex: dayIdx,
          dayName: dayNames[dayIdx],
          shortDay: dayNamesShort[dayIdx],
          dateFormatted: `${targetWibDate.getUTCDate()} ${monthsId[targetWibDate.getUTCMonth()]}`,
          isToday: dayOffset === 0
        };
      }

      const currentDay = getScheduleDayBounds(targetOffset);

      const daysList = [0, 1, 2, 3, 4, 5, -1].map(off => {
        const b = getScheduleDayBounds(off);
        let label = `${b.dayName}, ${b.dateFormatted}`;
        if (off === 0) label = `Hari Ini (${b.shortDay})`;
        else if (off === -1) label = `Kemarin (${b.shortDay})`;
        else if (off === 1) label = `Besok (${b.shortDay})`;
        return {
          offset: off,
          dayName: b.dayName,
          shortDay: b.shortDay,
          dateFormatted: b.dateFormatted,
          label,
          isToday: off === 0,
          isActive: off === targetOffset
        };
      });

      const cacheKey = `anime_schedule_v3_${targetOffset}_${currentDay.startSec}`;
      const cached = getCached(cacheKey);
      if (cached) {
        const nowSec = Math.floor(Date.now() / 1000);
        const dynamicItems = (cached.items || []).map(item => {
          const diff = item.airingAt - nowSec;
          const isAired = diff <= 0;
          const isStreamReady = diff <= -2400;
          let statusLabel = '';
          if (isStreamReady) {
            statusLabel = `Sudah Tayang (${item.airingTime})`;
          } else if (isAired) {
            const minsAgo = Math.floor(Math.abs(diff) / 60);
            statusLabel = `Sedang Tayang / Proses Upload (${minsAgo}m lalu)`;
          } else {
            const hours = Math.floor(diff / 3600);
            const mins = Math.floor((diff % 3600) / 60);
            if (hours > 0) statusLabel = `Tayang dlm ${hours}j ${mins}m (${item.airingTime})`;
            else statusLabel = `Tayang dlm ${mins}m (${item.airingTime})`;
          }
          return { ...item, timeUntilAiring: diff, isAired, isStreamReady, statusLabel };
        });
        return res.end(JSON.stringify({
          ...cached,
          days: daysList,
          items: dynamicItems,
          totalCount: dynamicItems.length,
          airedCount: dynamicItems.filter(x => x.isAired).length,
          upcomingCount: dynamicItems.filter(x => !x.isAired).length
        }));
      }

      const gqlQuery = `
        query ($start: Int, $end: Int) {
          Page(page: 1, perPage: 50) {
            airingSchedules(airingAt_greater: $start, airingAt_lesser: $end, sort: TIME) {
              id
              airingAt
              timeUntilAiring
              episode
              media {
                id
                idMal
                title { romaji english native }
                coverImage { extraLarge large medium color }
                bannerImage
                format
                genres
                averageScore
                episodes
                status
                description
                studios(isMain: true) { nodes { name } }
              }
            }
          }
        }
      `;

      const data = await queryAniList(gqlQuery, { start: currentDay.startSec - 1, end: currentDay.endSec });
      const rawSchedules = (data && data.Page && data.Page.airingSchedules) || [];
      const nowSec = Math.floor(Date.now() / 1000);

      const items = rawSchedules.filter(s => {
        if (!s || !s.media || !s.airingAt) return false;
        if (s.media.isAdult) return false;
        const genres = s.media.genres || [];
        if (genres.some(g => /hentai|erotica/i.test(g))) return false;
        return true;
      }).map(s => {
        const m = s.media || {};
        const titleObj = m.title || {};
        const title = titleObj.english || titleObj.romaji || titleObj.native || 'Untitled';
        const romaji = titleObj.romaji || title;
        const airDate = new Date(s.airingAt * 1000);
        const airTime = airDate.toLocaleTimeString('id-ID', { timeZone: 'Asia/Jakarta', hour: '2-digit', minute: '2-digit' }) + ' WIB';
        const diff = s.airingAt - nowSec;
        const isAired = diff <= 0;
        // Broadcast in Japan takes ~25 mins, encoding & fansub uploads take ~15 mins.
        // Stream sources become ready ~2400s (40 mins) after broadcast start.
        const isStreamReady = diff <= -2400;
        let statusLabel = '';
        if (isStreamReady) {
          statusLabel = `Sudah Tayang (${airTime})`;
        } else if (isAired) {
          const minsAgo = Math.floor(Math.abs(diff) / 60);
          statusLabel = `Sedang Tayang / Proses Upload (${minsAgo}m lalu)`;
        } else {
          const hours = Math.floor(diff / 3600);
          const mins = Math.floor((diff % 3600) / 60);
          if (hours > 0) statusLabel = `Tayang dlm ${hours}j ${mins}m (${airTime})`;
          else statusLabel = `Tayang dlm ${mins}m (${airTime})`;
        }

        return {
          id: m.id,
          idMal: m.idMal,
          type: 'anime',
          title,
          original_title: romaji,
          poster: (m.coverImage && (m.coverImage.extraLarge || m.coverImage.large || m.coverImage.medium)) || CLEAN_POSTER,
          backdrop: m.bannerImage || (m.coverImage && m.coverImage.extraLarge) || null,
          episode: s.episode,
          airingAt: s.airingAt,
          airingTime: airTime,
          timeUntilAiring: diff,
          isAired,
          isStreamReady,
          statusLabel,
          rating: m.averageScore ? (m.averageScore / 10).toFixed(1) : 'N/A',
          genres: m.genres || [],
          format: (m.format === 'TV_SHORT' ? 'TV' : m.format) || 'TV',
          studio: (m.studios && m.studios.nodes && m.studios.nodes[0] && m.studios.nodes[0].name) || '',
          status: m.status === 'FINISHED' ? 'Tamat' : 'Ongoing',
          overview: m.description ? m.description.replace(/<[^>]*>?/gm, '') : 'Episode baru simulcast.'
        };
      });

      const responsePayload = {
        success: true,
        selectedOffset: targetOffset,
        dayInfo: currentDay,
        days: daysList,
        items,
        totalCount: items.length,
        airedCount: items.filter(x => x.isAired).length,
        upcomingCount: items.filter(x => !x.isAired).length
      };

      if (items.length > 0) {
        setCache(cacheKey, responsePayload);
      }
      return res.end(JSON.stringify(responsePayload));
    } catch (err) {
      console.error('Error /api/anime/schedule:', err);
      return res.end(JSON.stringify({ success: false, items: [], days: [], error: err.message }));
    }
  }

  // 2.6 Live Korean Drama Airing Schedule (Simulcast / On-Air Calendar)
  if (pathname === '/api/drakor/schedule') {
    try {
      const offsetParam = parseInt(query.offset || '0', 10);
      const targetOffset = isNaN(offsetParam) ? 0 : Math.max(-3, Math.min(7, offsetParam));

      function getDrakorDayBounds(dayOffset = 0) {
        const now = new Date();
        const wibMs = now.getTime() + (7 * 3600000);
        const wibDate = new Date(wibMs);
        const targetDate = new Date(wibDate.getTime() + (dayOffset * 86400000));
        const y = targetDate.getUTCFullYear();
        const m = targetDate.getUTCMonth();
        const d = targetDate.getUTCDate();
        const isoDate = `${y}-${String(m + 1).padStart(2, '0')}-${String(d).padStart(2, '0')}`;
        const dayNames = ['Minggu', 'Senin', 'Selasa', 'Rabu', 'Kamis', 'Jumat', 'Sabtu'];
        const dayNamesShort = ['Min', 'Sen', 'Sel', 'Rab', 'Kam', 'Jum', 'Sab'];
        const dayIdx = targetDate.getUTCDay();
        const monthsId = ['Jan', 'Feb', 'Mar', 'Apr', 'Mei', 'Jun', 'Jul', 'Agu', 'Sep', 'Okt', 'Nov', 'Des'];
        return {
          offset: dayOffset,
          isoDate,
          dayIndex: dayIdx,
          dayName: dayNames[dayIdx],
          shortDay: dayNamesShort[dayIdx],
          dateFormatted: `${d} ${monthsId[m]}`,
          isToday: dayOffset === 0
        };
      }

      const currentDay = getDrakorDayBounds(targetOffset);

      const daysList = [0, 1, 2, 3, 4, 5, -1].map(off => {
        const b = getDrakorDayBounds(off);
        let label = `${b.dayName}, ${b.dateFormatted}`;
        if (off === 0) label = `Hari Ini (${b.shortDay})`;
        else if (off === -1) label = `Kemarin (${b.shortDay})`;
        else if (off === 1) label = `Besok (${b.shortDay})`;
        return {
          offset: off,
          isoDate: b.isoDate,
          dayName: b.dayName,
          shortDay: b.shortDay,
          dateFormatted: b.dateFormatted,
          label,
          isToday: off === 0,
          isActive: off === targetOffset
        };
      });

      const cacheKey = `drakor_schedule_v2_${targetOffset}_${currentDay.isoDate}`;
      const cached = getCached(cacheKey);
      if (cached) {
        return res.end(JSON.stringify(cached));
      }

      const minDate = getDrakorDayBounds(-10).isoDate;
      const maxDate = getDrakorDayBounds(14).isoDate;
      const discUrl = `${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&with_original_language=ko&without_genres=16,10764,10767,10763&air_date.gte=${minDate}&air_date.lte=${maxDate}&sort_by=popularity.desc&page=1`;
      const discData = await fetchJson(discUrl);
      const candidates = (discData && discData.results) ? discData.results.slice(0, 18) : [];

      const discTitleMap = new Map(candidates.map(c => [c.id, c.name || '']));
      const detailedShows = await Promise.all(candidates.map(async c => {
        const show = await fetchJson(`${TMDB_BASE}/tv/${c.id}?api_key=${TMDB_KEY}&language=id-ID&append_to_response=next_episode_to_air,last_episode_to_air,networks`).catch(() => null);
        if (!show) return null;
        if (!show.name || /[\uAC00-\uD7AF]/.test(show.name)) {
          const enShow = await fetchJson(`${TMDB_BASE}/tv/${c.id}?api_key=${TMDB_KEY}&language=en-US`).catch(() => null);
          const fallbackName = discTitleMap.get(c.id) || '';
          if (enShow && enShow.name && !/[\uAC00-\uD7AF]/.test(enShow.name)) {
            show.name = enShow.name;
          } else if (fallbackName && !/[\uAC00-\uD7AF]/.test(fallbackName)) {
            show.name = fallbackName;
          }
        }
        return show;
      }));

      const items = [];
      const targetIso = currentDay.isoDate;
      const todayIso = getDrakorDayBounds(0).isoDate;
      const targetIsPast = targetIso < todayIso;
      const targetIsToday = targetIso === todayIso;

      for (const show of detailedShows) {
        if (!show || !show.id || show.adult) continue;
        const nextEp = show.next_episode_to_air;
        const lastEp = show.last_episode_to_air;

        let matchingEp = null;
        let isAired = false;

        if (nextEp && nextEp.air_date === targetIso) {
          matchingEp = nextEp;
          isAired = false;
        } else if (lastEp && lastEp.air_date === targetIso) {
          matchingEp = lastEp;
          isAired = true;
        } else if (!matchingEp) {
          const targetIsFuture = targetIso > todayIso;
          const isEnded = show.status === 'Ended' || show.status === 'Canceled';
          if (!(targetIsFuture && (!nextEp || isEnded))) {
            const refEp = targetIsFuture ? nextEp : (nextEp || lastEp);
            if (refEp && refEp.air_date) {
              const refDate = new Date(`${refEp.air_date}T12:00:00Z`);
              if (refDate.getUTCDay() === currentDay.dayIndex) {
                matchingEp = refEp;
                isAired = targetIsPast || (targetIsToday && lastEp?.air_date === targetIso);
              }
            }
          }
        }

        if (matchingEp) {
          const poster = show.poster_path ? `https://image.tmdb.org/t/p/w500${show.poster_path}` : CLEAN_POSTER;
          const backdrop = show.backdrop_path ? `https://image.tmdb.org/t/p/w1280${show.backdrop_path}` : poster;
          const network = (show.networks && show.networks[0] && show.networks[0].name) || 'tvN';
          const defaultSlot = network === 'JTBC' ? '20.30 WIB' : (network === 'SBS' ? '20.00 WIB' : '20.50 WIB');
          const airTime = defaultSlot;
          const epNum = matchingEp.episode_number || 1;

          let statusLabel = '';
          const airedFlag = Boolean(targetIsPast || isAired);
          const readyFlag = Boolean(targetIsPast || (targetIsToday && isAired));
          if (airedFlag) {
            statusLabel = `Sudah Tayang (${airTime})`;
          } else if (targetIsToday) {
            statusLabel = `Tayang Hari Ini (${airTime})`;
          } else {
            statusLabel = `Tayang ${currentDay.dayName} (${airTime})`;
          }

          items.push({
            id: show.id,
            tmdbId: show.id,
            type: 'tv',
            isDrakor: true,
            title: show.name || show.original_name,
            original_title: show.original_name || show.name,
            poster,
            backdrop,
            episode: epNum,
            season: matchingEp.season_number || 1,
            airingDate: targetIso,
            airingTime: airTime,
            network,
            statusLabel,
            isAired: airedFlag,
            isStreamReady: readyFlag,
            rating: show.vote_average ? show.vote_average.toFixed(1) : '8.5',
            genres: (show.genres || []).map(g => g.name).slice(0, 2),
            overview: show.overview || (matchingEp.overview || 'Drama Korea unggulan ongoing.'),
            status: 'Ongoing'
          });
        }
      }

      items.sort((a, b) => (parseFloat(b.rating) || 0) - (parseFloat(a.rating) || 0));

      const responsePayload = {
        success: true,
        selectedOffset: targetOffset,
        dayInfo: currentDay,
        days: daysList,
        items,
        totalCount: items.length,
        airedCount: items.filter(x => x.isAired).length,
        upcomingCount: items.filter(x => !x.isAired).length
      };

      if (items.length > 0) {
        setCache(cacheKey, responsePayload, 15 * 60 * 1000);
      }
      return res.end(JSON.stringify(responsePayload));
    } catch (err) {
      console.error('Error /api/drakor/schedule:', err);
      return res.end(JSON.stringify({ success: false, items: [], days: [], error: err.message }));
    }
  }

  // 3. Anime Catalog (With Pagination & Filters)
  if (pathname === '/api/anime') {
    const page = Math.max(1, parseInt(query.page || '1', 10) || 1);
    const ANIME_SORT_MAP = {
      popular: 'POPULARITY_DESC',
      latest: 'START_DATE_DESC',
      top_rated: 'SCORE_DESC',
      rating: 'SCORE_DESC',
      TRENDING_DESC: 'TRENDING_DESC',
      POPULARITY_DESC: 'POPULARITY_DESC',
      START_DATE_DESC: 'START_DATE_DESC',
      SCORE_DESC: 'SCORE_DESC'
    };
    const sort = ANIME_SORT_MAP[query.sort] || 'TRENDING_DESC';
    const genre = query.genre || null;
    const status = query.status || null;
    const cacheKey = `anime_v6_${page}_${sort}_${genre || 'all'}_${status || 'all'}`;

    const cached = getCached(cacheKey);
    if (cached) return res.end(JSON.stringify(cached));

    const gqlQuery = `
      query ($page: Int, $sort: [MediaSort], $genre: String, $status_in: [MediaStatus]) {
        Page(page: $page, perPage: 32) {
          pageInfo { hasNextPage currentPage lastPage }
          media(type: ANIME, isAdult: false, sort: $sort, genre: $genre, status_in: $status_in) {
            id
            idMal
            title { romaji english native }
            coverImage { extraLarge large }
            bannerImage
            description
            averageScore
            episodes
            genres
            status
            seasonYear
            startDate { year month day }
            nextAiringEpisode { episode airingAt }
          }
        }
      }
    `;

    const statusIn = status ? [status] : ['FINISHED', 'RELEASING'];
    const data = await queryAniList(gqlQuery, { page, sort: [sort], genre: genre || undefined, status_in: statusIn });
    if (!data || !data.Page) return res.end(JSON.stringify({ items: [], pageInfo: {} }));

    const rawList = data.Page.media || [];
    const filteredList = rawList.filter(isAnimeReleased);

    const result = {
      items: filteredList.slice(0, 24).map(formatAniListAnime),
      pageInfo: data.Page.pageInfo
    };

    setCache(cacheKey, result);
    return res.end(JSON.stringify(result));
  }

  // 4. Movies Catalog (Filter only released titles)
  if (pathname === '/api/movies') {
    const page = Math.max(1, parseInt(query.page || '1', 10) || 1);
    const sort = query.sort || 'popular';
    const genre = query.genre || '';
    const year = query.year || '';
    const today = getTodayDate();
    const cacheKey = `movies_v8_${page}_${sort}_${genre}_${year}`;

    const cached = getCached(cacheKey);
    if (cached) return res.end(JSON.stringify(cached));

    let sortBy = 'popularity.desc';
    let minVotes = 50;
    if (sort === 'rating' || sort === 'top_rated') {
      sortBy = 'vote_average.desc';
      minVotes = 250;
    } else if (sort === 'latest') {
      sortBy = 'primary_release_date.desc';
      minVotes = 20;
    }

    let urlStr = `${TMDB_BASE}/discover/movie?api_key=${TMDB_KEY}&page=${page}&sort_by=${sortBy}&vote_count.gte=${minVotes}&include_adult=false&primary_release_date.lte=${today}`;
    if (year) {
      urlStr += `&primary_release_year=${encodeURIComponent(year)}`;
    }
    if (genre) urlStr += `&with_genres=${encodeURIComponent(genre)}`;

    const data = await fetchJson(urlStr);
    if (!data || !data.results) return res.end(JSON.stringify({ items: [], total_pages: 1 }));

    const validMovies = data.results.filter(m => isMovieReleased(m, today));

    const result = {
      items: validMovies.map(formatTmdbMovie),
      total_pages: data.total_pages || 1,
      page
    };

    setCache(cacheKey, result);
    return res.end(JSON.stringify(result));
  }

  // 5. Drakor & TV Series Catalog (Filter only released titles)
  if (pathname === '/api/series') {
    const page = Math.max(1, parseInt(query.page || '1', 10) || 1);
    const type = query.type || 'drakor';
    const genre = query.genre || '';
    const sort = query.sort || 'popular';
    const today = getTodayDate();
    const cacheKey = `series_v8_${page}_${type}_${genre}_${sort}`;

    const cached = getCached(cacheKey);
    if (cached) return res.end(JSON.stringify(cached));

    let sortBy = 'popularity.desc';
    let minVotes = 20;
    if (sort === 'top_rated' || sort === 'rating') {
      sortBy = 'vote_average.desc';
      minVotes = 120;
    } else if (sort === 'latest') {
      sortBy = 'first_air_date.desc';
      minVotes = 10;
    }

    let urlStr;
    if (type === 'drakor') {
      const drakorGenres = genre && genre !== '18' ? `18,${encodeURIComponent(genre)}` : '18';
      urlStr = `${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&page=${page}&with_original_language=ko&with_genres=${drakorGenres}&without_genres=16,10764,10767&sort_by=${sortBy}&vote_count.gte=${minVotes}&first_air_date.lte=${today}`;
    } else if (type === 'drachin') {
      const drachinGenres = genre && genre !== '18' ? `18,${encodeURIComponent(genre)}` : '18';
      urlStr = `${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&page=${page}&with_original_language=zh&with_genres=${drachinGenres}&without_genres=16,10764,10767&sort_by=${sortBy}&vote_count.gte=${minVotes}&first_air_date.lte=${today}`;
    } else {
      urlStr = `${TMDB_BASE}/discover/tv?api_key=${TMDB_KEY}&page=${page}&with_original_language=en|es|fr|de|it&without_genres=16,10764,10767&sort_by=${sortBy}&vote_count.gte=${minVotes}&first_air_date.lte=${today}`;
      if (genre) urlStr += `&with_genres=${encodeURIComponent(genre)}`;
    }

    const data = await fetchJson(urlStr);
    if (!data || !data.results) return res.end(JSON.stringify({ items: [], total_pages: 1 }));

    const validSeries = data.results.filter(t => isSeriesReleased(t, today));

    const result = {
      items: validSeries.map(formatTmdbTv),
      total_pages: data.total_pages || 1,
      page
    };

    setCache(cacheKey, result);
    return res.end(JSON.stringify(result));
  }

  // 6. Unified Live Search (Released titles only)
  if (pathname === '/api/search') {
    const q = (query.q || '').trim();
    if (!q) return res.end(JSON.stringify({ anime: [], movies: [], series: [] }));

    const today = getTodayDate();
    const [tmdbSearch, anilistSearch] = await Promise.all([
      fetchJson(`${TMDB_BASE}/search/multi?api_key=${TMDB_KEY}&query=${encodeURIComponent(q)}&include_adult=false`),
      queryAniList(`
        query ($search: String) {
          Page(page: 1, perPage: 24) {
            media(type: ANIME, isAdult: false, search: $search, status_in: [FINISHED, RELEASING]) {
              id
              idMal
              title { romaji english native }
              coverImage { extraLarge large }
              bannerImage
              description
              averageScore
              episodes
              genres
              status
              seasonYear
              startDate { year month day }
              nextAiringEpisode { episode airingAt }
            }
          }
        }
      `, { search: q })
    ]);

    const movies = [];
    const series = [];
    const drakor = [];
    const animeFromTmdb = [];

    if (tmdbSearch && tmdbSearch.results) {
      for (const item of tmdbSearch.results) {
        if (!item.poster_path) continue;
        const genreIds = item.genre_ids || [];
        const isAnimGenre = Array.isArray(genreIds) && genreIds.includes(16);
        const origLang = item.original_language || '';
        const isJa = origLang === 'ja';
        const titleFull = `${item.title || ''} ${item.name || ''} ${item.original_title || ''} ${item.original_name || ''}`;
        const isAnimeKeyword = isAnimeFranchise(titleFull);
        const isAnime = isAnimGenre && (isJa || origLang === 'ko' || origLang === 'zh' || isAnimeKeyword);

        if (isAnime) {
          const releasedAnime = item.media_type === 'movie'
            ? isMovieReleased(item, today)
            : isSeriesReleased(item, today);
          if (releasedAnime) animeFromTmdb.push(formatTmdbAnime(item));
        } else if (item.media_type === 'movie' && isMovieReleased(item, today)) {
          movies.push(formatTmdbMovie(item));
        } else if (item.media_type === 'tv' && isSeriesReleased(item, today)) {
          if (origLang === 'ko' || origLang === 'zh' || origLang === 'th' || origLang === 'ja') {
            drakor.push(formatTmdbTv(item));
          } else {
            series.push(formatTmdbTv(item));
          }
        }
      }
    }

    const animeFromAniList = (anilistSearch && anilistSearch.Page && anilistSearch.Page.media)
      ? anilistSearch.Page.media.filter(isAnimeReleased).map(formatAniListAnime)
      : [];

    const normKey = (t) => String(t || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
    const seenTitles = new Set();
    const tmdbByKey = new Map();
    for (const ta of animeFromTmdb) {
      for (const k of [normKey(ta.title), normKey(ta.original_title)].filter(Boolean)) {
        if (!tmdbByKey.has(k)) tmdbByKey.set(k, ta);
      }
    }
    const anime = [];
    for (const a of animeFromAniList) {
      const k1 = normKey(a.title);
      const k2 = normKey(a.original_title);
      if ((!k1 || seenTitles.has(k1)) && (!k2 || seenTitles.has(k2))) continue;
      if (k1) seenTitles.add(k1);
      if (k2) seenTitles.add(k2);
      const tmdbHit = tmdbByKey.get(k1) || tmdbByKey.get(k2);
      if (tmdbHit && !a.tmdbId) a.tmdbId = tmdbHit.tmdbId || tmdbHit.id;
      anime.push(a);
    }
    for (const ta of animeFromTmdb) {
      const k1 = normKey(ta.title);
      const k2 = normKey(ta.original_title);
      if ((k1 && seenTitles.has(k1)) || (k2 && seenTitles.has(k2))) continue;
      if (k1) seenTitles.add(k1);
      if (k2) seenTitles.add(k2);
      anime.push(ta);
    }

    const qNorm = normKey(q);
    const qToks = qNorm.split(' ').filter(Boolean);
    const scoreSearchItem = (it) => {
      const tNorm = normKey(it.title);
      const oNorm = normKey(it.original_title);
      const ratingNum = parseFloat(it.rating) || 0;
      let sc = ratingNum * 2.5;
      if (tNorm === qNorm || oNorm === qNorm) sc += 120;
      else if (tNorm.startsWith(qNorm) || oNorm.startsWith(qNorm)) sc += 75;
      else if (tNorm.includes(qNorm) || oNorm.includes(qNorm)) sc += 45;
      else if (qToks.length) {
        const toks = new Set([...tNorm.split(' '), ...oNorm.split(' ')]);
        const hits = qToks.filter(tk => toks.has(tk)).length;
        sc += (hits / qToks.length) * 35;
      }
      if (String(it.title || '').includes(':') && !q.includes(':')) sc -= 6;
      return sc;
    };
    anime.sort((a, b) => scoreSearchItem(b) - scoreSearchItem(a));
    movies.sort((a, b) => scoreSearchItem(b) - scoreSearchItem(a));
    drakor.sort((a, b) => scoreSearchItem(b) - scoreSearchItem(a));
    series.sort((a, b) => scoreSearchItem(b) - scoreSearchItem(a));

    const bucketMap = { anime, movies, drakor, series };
    const recommendedOrder = ['anime', 'movies', 'drakor', 'series'].sort((kA, kB) => {
      const sA = bucketMap[kA][0] ? scoreSearchItem(bucketMap[kA][0]) : -1;
      const sB = bucketMap[kB][0] ? scoreSearchItem(bucketMap[kB][0]) : -1;
      return sB - sA;
    });

    return res.end(JSON.stringify({ anime, movies, series, drakor, recommendedOrder }));
  }

  // 7. Details & Episodes
  if (pathname === '/api/details') {
    const mediaType = query.type;
    const id = query.id;
    const curSeasonStr = query.season || '1';

    if (!id || !mediaType) return res.end(JSON.stringify({ error: 'Missing id or type' }));

    const isTmdbSource = query.source === 'tmdb' || (query.tmdb_id && String(query.tmdb_id) === String(id));
    const cacheKey = `details_v4_${mediaType}_${query.media_type || ''}_${id}_${curSeasonStr}${isTmdbSource ? '_tmdb' : ''}`;
    const cachedDetails = getCached(cacheKey);
    if (cachedDetails) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify(cachedDetails));
    }

    const safeId = encodeURIComponent(String(id));
    if (mediaType === 'movie') {
      const [data, dataId] = await Promise.all([
        fetchJson(`${TMDB_BASE}/movie/${safeId}?api_key=${TMDB_KEY}&append_to_response=credits,recommendations,external_ids`),
        fetchJson(`${TMDB_BASE}/movie/${safeId}?api_key=${TMDB_KEY}&language=id-ID`)
      ]);
      if (!data) return res.end(JSON.stringify({ error: 'Not found' }));

      const finalOverview = (dataId && dataId.overview && dataId.overview.trim()) ? dataId.overview : (data.overview || 'Sinopsis belum tersedia.');
      const finalTagline = (dataId && dataId.tagline && dataId.tagline.trim()) ? dataId.tagline : (data.tagline || '');
      const finalTitle = (dataId && dataId.title && dataId.title.trim()) ? dataId.title : (data.title || data.original_title);
      const imdbId = data.imdb_id || (data.external_ids && data.external_ids.imdb_id) || null;

      const result = {
        ...formatTmdbMovie(data),
        title: finalTitle,
        tagline: finalTagline,
        overview: finalOverview,
        imdb_id: imdbId,
        imdb_url: imdbId ? `https://www.imdb.com/title/${imdbId}/` : null,
        duration: data.runtime ? `${Math.floor(data.runtime / 60)}h ${data.runtime % 60}m` : '1h 45m',
        cast: (data.credits && data.credits.cast) ? data.credits.cast.slice(0, 12).map(c => ({
          name: c.name,
          character: c.character || '',
          profile: c.profile_path ? `https://image.tmdb.org/t/p/w185${c.profile_path}` : null
        })) : [],
        recommendations: (data.recommendations && data.recommendations.results) ? data.recommendations.results.slice(0, 12).map(formatTmdbMovie) : []
      };
      setCache(cacheKey, result, 86400000);
      return res.end(JSON.stringify(result));
    }

    if (mediaType === 'tv' || mediaType === 'drakor') {
      const safeTvId = encodeURIComponent(String(id));
      const [data, dataId] = await Promise.all([
        fetchJson(`${TMDB_BASE}/tv/${safeTvId}?api_key=${TMDB_KEY}&append_to_response=credits,recommendations,external_ids`),
        fetchJson(`${TMDB_BASE}/tv/${safeTvId}?api_key=${TMDB_KEY}&language=id-ID`)
      ]);
      if (!data) return res.end(JSON.stringify({ error: 'Not found' }));

      const finalOverview = (dataId && dataId.overview && dataId.overview.trim()) ? dataId.overview : (data.overview || 'Sinopsis belum tersedia.');
      const finalTagline = (dataId && dataId.tagline && dataId.tagline.trim()) ? dataId.tagline : (data.tagline || '');
      const finalTitle = (dataId && dataId.name && dataId.name.trim()) ? dataId.name : (data.name || data.original_name);
      const imdbId = data.imdb_id || (data.external_ids && data.external_ids.imdb_id) || null;

      const seasonNumber = Math.max(1, parseInt(query.season || '1', 10) || 1);
      let seasonDetails = [];
      const [sData, sDataId] = await Promise.all([
        fetchJson(`${TMDB_BASE}/tv/${safeTvId}/season/${seasonNumber}?api_key=${TMDB_KEY}`),
        fetchJson(`${TMDB_BASE}/tv/${safeTvId}/season/${seasonNumber}?api_key=${TMDB_KEY}&language=id-ID`)
      ]);
      const todayDate = getTodayDate();
      const nextAir = data.next_episode_to_air;
      const lastAir = data.last_episode_to_air;
      const isEndedSeries = data.status === 'Ended' || data.status === 'Canceled';
      if (sData && sData.episodes) {
        const idEpisodesMap = new Map();
        if (sDataId && sDataId.episodes) {
          sDataId.episodes.forEach(e => idEpisodesMap.set(e.episode_number, e));
        }
        seasonDetails = sData.episodes
          .filter(ep => {
            if (ep.air_date && ep.air_date > todayDate) return false;
            if (nextAir && (!nextAir.air_date || nextAir.air_date >= todayDate)) {
              if (seasonNumber > nextAir.season_number) return false;
              if (seasonNumber === nextAir.season_number && ep.episode_number >= nextAir.episode_number && (!ep.air_date || ep.air_date >= todayDate)) {
                return false;
              }
            }
            if (!ep.air_date && !isEndedSeries && lastAir &&
                (seasonNumber > lastAir.season_number || (seasonNumber === lastAir.season_number && ep.episode_number > lastAir.episode_number))) {
              return false;
            }
            return true;
          })
          .map(ep => {
            const epIdData = idEpisodesMap.get(ep.episode_number);
            const epName = (epIdData && epIdData.name && epIdData.name.trim()) ? epIdData.name : (ep.name || `Episode ${ep.episode_number}`);
            const epOverview = (epIdData && epIdData.overview && epIdData.overview.trim()) ? epIdData.overview : (ep.overview || '');
            return {
              episode_number: ep.episode_number,
              name: epName,
              overview: epOverview,
              still_path: ep.still_path ? `https://image.tmdb.org/t/p/w500${ep.still_path}` : null,
              air_date: ep.air_date ? ep.air_date : '',
              duration: ep.runtime ? `${ep.runtime}m` : '',
              vote_average: ep.vote_average ? ep.vote_average.toFixed(1) : '',
              released: true
            };
          });
      }

      const result = {
        ...formatTmdbTv(data),
        title: finalTitle,
        tagline: finalTagline,
        overview: finalOverview,
        imdb_id: imdbId,
        imdb_url: imdbId ? `https://www.imdb.com/title/${imdbId}/` : null,
        status: data.status || 'Ongoing',
        seasons: data.seasons ? data.seasons.filter(s => s.season_number > 0) : [{ season_number: 1, episode_count: data.number_of_episodes || 12 }],
        current_season: seasonNumber,
        episodes: seasonDetails,
        cast: (data.credits && data.credits.cast) ? data.credits.cast.slice(0, 12).map(c => ({
          name: c.name,
          character: c.character || '',
          profile: c.profile_path ? `https://image.tmdb.org/t/p/w185${c.profile_path}` : null
        })) : [],
        recommendations: (data.recommendations && data.recommendations.results) ? data.recommendations.results.slice(0, 12).map(formatTmdbTv) : []
      };
      setCache(cacheKey, result, 86400000);
      return res.end(JSON.stringify(result));
    }

    if (mediaType === 'anime') {
      // Support TMDB-originated anime items (e.g. Donghua / TMDB-only search results) without AniList numeric ID collision
      if (isTmdbSource) {
        const tKind = query.media_type === 'movie' ? 'movie' : 'tv';
        const data = await fetchJson(`${TMDB_BASE}/${tKind}/${encodeURIComponent(id)}?api_key=${TMDB_KEY}&append_to_response=credits,recommendations,external_ids`);
        if (!data || data.status_code) {
          return res.end(JSON.stringify({ error: 'Not found' }));
        }
        const baseItem = formatTmdbAnime({ ...data, media_type: tKind });
        const imdbId = data.imdb_id || data.external_ids?.imdb_id || null;
        let epList = [];
        const reqSeason = parseInt(query.season || '1', 10) || 1;
        if (tKind === 'tv') {
          const sData = await fetchJson(`${TMDB_BASE}/tv/${encodeURIComponent(id)}/season/${reqSeason}?api_key=${TMDB_KEY}`);
          if (sData?.episodes) {
            const todayDate = getTodayDate();
            epList = sData.episodes.filter(e => !e.air_date || e.air_date <= todayDate).map(e => ({
              episode_number: e.episode_number,
              name: e.name || `Episode ${e.episode_number}`,
              title: e.name || `Episode ${e.episode_number}`,
              overview: e.overview || '',
              thumbnail: e.still_path ? `https://image.tmdb.org/t/p/w300${e.still_path}` : null,
              still: e.still_path ? `https://image.tmdb.org/t/p/w300${e.still_path}` : null,
              released: true
            }));
          }
        } else {
          epList = [{ episode_number: 1, name: baseItem.title, title: baseItem.title, overview: baseItem.overview, thumbnail: baseItem.backdrop, still: baseItem.backdrop, released: true }];
        }
        const tmdbAnimeRes = {
          ...baseItem,
          tmdb_id: data.id,
          imdb_id: imdbId,
          imdb_url: imdbId ? `https://www.imdb.com/title/${imdbId}/` : null,
          seasons: tKind === 'tv' ? (data.seasons || []).filter(s => s.season_number > 0) : [],
          episodes: epList,
          recommendations: (data.recommendations?.results || []).slice(0, 12).map(r => formatTmdbAnime({ ...r, media_type: tKind }))
        };
        setCache(cacheKey, tmdbAnimeRes, 86400000);
        return res.end(JSON.stringify(tmdbAnimeRes));
      }

      const data = await queryAniList(`
        query ($id: Int) {
          Media(id: $id, type: ANIME) {
            id
            idMal
            format
            title { romaji english native }
            coverImage { extraLarge large }
            bannerImage
            description
            averageScore
            episodes
            genres
            status
            seasonYear
            nextAiringEpisode { episode airingAt timeUntilAiring }
            studios(isMain: true) { nodes { name } }
            streamingEpisodes { title thumbnail url site }
            recommendations {
              nodes {
                mediaRecommendation {
                  id
                  idMal
                  title { romaji english native }
                  coverImage { extraLarge large }
                  bannerImage
                  averageScore
                  episodes
                  genres
                  status
                  seasonYear
                }
              }
            }
          }
        }
      `, { id: parseInt(id, 10) });

      if (!data || !data.Media) return res.end(JSON.stringify({ error: 'Anime not found' }));
      const m = data.Media;

      let epCount = m.episodes;
      let seasonsList = null;

      // Smart TMDB lookup for ongoing or multi-season anime (e.g. One Piece, Bleach, etc.)
      const candidateTitle = (m.title?.romaji || m.title?.english || '')
        .replace(/(?:Season|S)\s*\d+/gi, '')
        .replace(/\d+(?:st|nd|rd|th)\s*Season/gi, '')
        .replace(/Part\s*\d+/gi, '')
        .trim();

      const episodes = [];
      const curSeason = parseInt(query.season || '1', 10);

      // AnimeSchedule & LiveChart.me Live Airing Tracking
      let airingScheduleInfo = null;
      if (m.nextAiringEpisode) {
        const timeUntil = m.nextAiringEpisode.timeUntilAiring;
        let countdownText = '';
        if (timeUntil <= 0) {
          countdownText = 'Baru saja tayang';
        } else if (timeUntil < 3600) {
          countdownText = `${Math.max(1, Math.floor(timeUntil / 60))} menit lagi`;
        } else if (timeUntil < 86400) {
          countdownText = `${Math.floor(timeUntil / 3600)} jam lagi`;
        } else {
          const days = Math.floor(timeUntil / 86400);
          countdownText = `${days} hari lagi`;
        }

        const airDateWib = new Date(m.nextAiringEpisode.airingAt * 1000 + 7 * 3600000);
        const dayNames = ['Minggu', 'Senin', 'Selasa', 'Rabu', 'Kamis', 'Jumat', 'Sabtu'];
        const dayName = dayNames[airDateWib.getUTCDay()];
        const monthNames = ['Jan', 'Feb', 'Mar', 'Apr', 'Mei', 'Jun', 'Jul', 'Agu', 'Sep', 'Okt', 'Nov', 'Des'];

        airingScheduleInfo = {
          next_episode: m.nextAiringEpisode.episode,
          airing_at: m.nextAiringEpisode.airingAt,
          countdown_text: countdownText,
          broadcast_day: dayName,
          air_date_str: `${dayName}, ${airDateWib.getUTCDate()} ${monthNames[airDateWib.getUTCMonth()]} ${airDateWib.getUTCFullYear()}`
        };
      }

      let bestTvId = null;
      let resolvedSeason = curSeason;
      if (m.format !== 'MOVIE' && (candidateTitle || m.title?.english)) {
        try {
          const cacheTvKey = `anime_tmdb_id_v2_${m.id}_${m.seasonYear || ''}`;
          bestTvId = getCached(cacheTvKey);
          if (!bestTvId) {
            const armData = await fetchJson(`https://arm.haglund.dev/api/v2/ids?source=anilist&id=${m.id}`, { timeoutMs: 3200 }).catch(() => null);
            if (armData && armData.themoviedb && m.format !== 'MOVIE') {
              bestTvId = Number(armData.themoviedb);
            }
          }
          if (!bestTvId) {
            const qTitle = (m.title?.english || candidateTitle || '')
              .replace(/(?:Season|S)\s*\d+/gi, '')
              .replace(/\d+(?:st|nd|rd|th)\s*Season/gi, '')
              .replace(/Second Season/gi, '')
              .replace(/Part\s*\d+/gi, '')
              .trim() || candidateTitle;
            const queries = [...new Set([qTitle, candidateTitle].filter(Boolean))];
            const searchResponses = await Promise.all(
              queries.map(q => fetchJson(`${TMDB_BASE}/search/tv?api_key=${TMDB_KEY}&query=${encodeURIComponent(q)}`).catch(() => null))
            );
            const poolMap = new Map();
            searchResponses.forEach(sr => {
              (sr?.results || []).forEach(r => { if (r && r.id && !poolMap.has(r.id)) poolMap.set(r.id, r); });
            });
            const allCand = [...poolMap.values()];
            const animeMatches = allCand.filter(r => r.original_language === 'ja' || (r.genre_ids && r.genre_ids.includes(16)));
            const candidates = animeMatches.length > 0 ? animeMatches : allCand;
            const normToks = (str) => String(str || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
            const extractInst = (str) => {
              const ms = normToks(str).match(/\b(?:[a-z]*\d+(?:st|nd|rd|th)?|ii|iii|iv)\b/g) || [];
              return ms.filter(t => { const n = Number(t); return Number.isNaN(n) || n < 1900 || n > 2050; }).sort().join(',');
            };
            const targetTitles = [m.title?.english, m.title?.romaji, qTitle, candidateTitle].filter(Boolean);
            const targetInst = extractInst(qTitle);
            const targetYr = Number(m.seasonYear) || 0;
            const scored = candidates.map(r => {
              const rTitles = [r.name, r.original_name].filter(Boolean);
              let score = 0;
              const bestTitleMatch = Math.max(0, ...rTitles.flatMap(rt => targetTitles.map(tt => {
                const rn = normToks(rt), tn = normToks(tt);
                if (!rn || !tn) return 0;
                if (rn === tn) return 5000;
                if (rn.startsWith(tn) || tn.startsWith(rn)) return 1500;
                const rtToks = rn.split(' ').filter(w => w.length > 1);
                const ttToks = tn.split(' ').filter(w => w.length > 1);
                const hits = ttToks.filter(w => rtToks.includes(w)).length;
                return Math.round((hits / Math.max(1, ttToks.length)) * 1200);
              })));
              score += bestTitleMatch;
              const candInst = extractInst(r.name || r.original_name || '');
              if ((candInst || targetInst) && candInst !== targetInst) score -= 8000;
              else if (targetInst && candInst === targetInst) score += 2500;
              const candYr = parseInt(String(r.first_air_date || '').slice(0, 4), 10) || 0;
              if (targetYr > 0 && candYr > 0) {
                const diff = Math.abs(candYr - targetYr);
                if (diff === 0) score += 4000;
                else if (diff === 1) score += 1500;
                else score -= 4500;
              }
              score += Math.min(800, Math.round((r.vote_count || 0) * 0.5 + (r.popularity || 0)));
              return { id: r.id, score };
            }).sort((a, b) => b.score - a.score);
            if (scored.length > 0 && scored[0].score >= 1200) bestTvId = scored[0].id;
          }
          if (bestTvId) setCache(cacheTvKey, bestTvId, 86400000 * 7);

          if (bestTvId) {
            const tvDetails = await fetchJson(`${TMDB_BASE}/tv/${bestTvId}?api_key=${TMDB_KEY}`);
            if (tvDetails && tvDetails.seasons && tvDetails.seasons.length > 1) {
              const validSeasons = tvDetails.seasons.filter(s => s.season_number > 0);
              if (validSeasons.length > 1) {
                seasonsList = validSeasons;
                if (!query.season && m.seasonYear) {
                  const byYearSeason = validSeasons.find(s => s.air_date && s.air_date.startsWith(String(m.seasonYear)));
                  if (byYearSeason && byYearSeason.season_number > 1) {
                    resolvedSeason = byYearSeason.season_number;
                  }
                }
                const foundSeason = seasonsList.find(s => s.season_number === resolvedSeason) || seasonsList[0];
                if (foundSeason && foundSeason.episode_count) {
                  epCount = foundSeason.episode_count;
                }
              }
            } else if (tvDetails && tvDetails.number_of_episodes && !epCount) {
              epCount = tvDetails.number_of_episodes;
            }

            // Fetch authentic episode stills & titles from TMDB for the resolved season
            const seasonData = await fetchJson(`${TMDB_BASE}/tv/${bestTvId}/season/${resolvedSeason}?api_key=${TMDB_KEY}`);
            const todayDate = getTodayDate();
            const nextAirEp = m.nextAiringEpisode ? m.nextAiringEpisode.episode : null;
            const isAnimeNotYet = m.status === 'NOT_YET_RELEASED';

            if (seasonData && Array.isArray(seasonData.episodes) && seasonData.episodes.length > 0) {
              seasonData.episodes.forEach(ep => {
                let isReleased = true;
                if (m.status === 'FINISHED') {
                  isReleased = true;
                } else if (isAnimeNotYet) {
                  isReleased = false;
                } else if (ep.air_date) {
                  isReleased = ep.air_date <= todayDate;
                } else if (nextAirEp) {
                  isReleased = ep.episode_number < nextAirEp;
                }

                // Strictly skip unreleased episodes
                if (!isReleased) return;

                episodes.push({
                  episode_number: ep.episode_number,
                  name: ep.name || `Episode ${ep.episode_number}`,
                  thumbnail: ep.still_path ? `https://image.tmdb.org/t/p/w500${ep.still_path}` : (m.bannerImage || (m.coverImage && m.coverImage.extraLarge)),
                  duration: ep.runtime ? `${ep.runtime}m` : (m.duration ? `${m.duration}m` : ''),
                  overview: ep.overview || '',
                  released: true,
                  air_date: ep.air_date || ''
                });
              });
            }
          }
        } catch (e) {}
      }

      if (episodes.length === 0) {
        const nextAirEp = m.nextAiringEpisode ? m.nextAiringEpisode.episode : null;
        let effectiveCount = epCount || 12;
        if (m.status === 'NOT_YET_RELEASED' || (m.status === 'RELEASING' && nextAirEp === 1)) {
          effectiveCount = 0;
        } else if (m.status === 'RELEASING' && nextAirEp && nextAirEp > 1) {
          effectiveCount = nextAirEp - 1;
        } else if (m.status === 'FINISHED') {
          effectiveCount = m.episodes || epCount || (m.format === 'MOVIE' ? 1 : 12);
        } else if (m.status === 'RELEASING' && !nextAirEp) {
          effectiveCount = m.episodes || (m.streamingEpisodes ? m.streamingEpisodes.length : 1);
        }

        for (let i = 1; i <= Math.min(effectiveCount, 2500); i++) {
          const streamEp = m.streamingEpisodes && m.streamingEpisodes[i - 1];
          episodes.push({
            episode_number: i,
            name: streamEp ? streamEp.title : `Episode ${i}`,
            thumbnail: streamEp ? streamEp.thumbnail : (m.bannerImage || (m.coverImage && m.coverImage.extraLarge)),
            duration: m.duration ? `${m.duration}m` : '',
            overview: '',
            released: true
          });
        }
      }

      const result = {
        ...formatAniListAnime(m),
        tmdb_id: bestTvId || null,
        current_season: resolvedSeason,
        seasons: seasonsList,
        episodes: episodes,
        episodes_list: episodes,
        episode_count: epCount,
        airing_schedule: airingScheduleInfo,
        status: m.status || 'FINISHED',
        studios: (m.studios && m.studios.nodes && m.studios.nodes.length) ? m.studios.nodes.map(s => s.name).join(', ') : '',
        recommendations: (m.recommendations && m.recommendations.nodes) ? m.recommendations.nodes.map(n => n.mediaRecommendation).filter(Boolean).map(formatAniListAnime).slice(0, 12) : []
      };
      setCache(cacheKey, result, 86400000);
      return res.end(JSON.stringify(result));
    }

    return res.end(JSON.stringify({ error: 'Invalid type' }));
  }

  // Verified Multi-Source Stream Aggregator & Auto-Ranker (Original Audio First)
  if (pathname === '/api/servers' || pathname === '/api/streams') {
    currentActiveMedia = {
      type: query.type || 'movie',
      id: query.id || '',
      season: query.season || '1',
      episode: query.episode || '1'
    };

    const result = await getVerifiedStreams({
      type: query.type || 'movie',
      id: query.id,
      source: query.source || '',
      anilistId: query.anilist_id || '',
      tmdbId: query.tmdb_id,
      malId: query.mal_id,
      imdbId: query.imdb_id,
      title: query.title || '',
      year: query.year || '',
      season: query.season || '1',
      episode: query.episode || '1',
      origLang: query.orig_lang || '',
      allowHighRes: query.max_res === '1' || query.quality === 'max'
    });

    res.writeHead(200, {
      'Content-Type': 'application/json; charset=utf-8',
      'Access-Control-Allow-Origin': '*'
    });
    return res.end(JSON.stringify({
      meta: result.meta,
      targetId: result.meta.tmdbId || result.meta.malId || query.id,
      mediaType: result.meta.isMovie ? 'movie' : 'tv',
      intro: result.intro,
      outro: result.outro,
      subtitles: result.subtitles,
      servers: result.streams,
      streams: result.streams
    }));
  }

  // Active Subtitle Search Engine (Multi-Source: Vidlink WEB-DL + OpenSubtitles REST + Stremio CDN)
  if (pathname === '/api/subtitles/search') {
    const type = query.type || 'movie';
    const id = query.id;
    const sourceParam = String(query.source || '');
    const tmdbIdParam = query.tmdb_id || ((/^\d+$/.test(String(id || '')) && (type !== 'anime' || sourceParam === 'tmdb')) ? id : '');
    const imdbIdParam = query.imdb_id;
    const malIdParam = query.mal_id;
    let season = parseInt(query.season, 10) || 1;
    let episode = parseInt(query.episode, 10) || 1;
    const qTitle = query.query || query.title || '';
    const epTitle = String(query.ep_title || '').trim().toLowerCase();
    const lang = (query.lang || '').toLowerCase();
    const streamHint = (query.stream || '').toLowerCase();
    const videoDur = Math.max(0, parseFloat(query.dur) || 0);
    const isCamStream = /\b(hd)?cam([-_. ]?rip)?\b|\btelesync\b|\b(hd)?ts([-_. ]?rip)?\b|\btelecine\b|\btc([-_. ]?rip)?\b|\bscreener\b|\bscr\b|\bpre[-_. ]?dvd\b|\bworkprint\b/i.test(streamHint);
    const isHdtvStream = /\bhdtv\b/i.test(streamHint);

    const subCacheKey = `${type}|${id || ''}|${imdbIdParam || ''}|${season}|${episode}|${lang}|${isCamStream ? 1 : 0}|${videoDur > 300 ? Math.round(videoDur / 300) : 0}|${qTitle.toLowerCase().trim()}`;
    const cachedSubEntry = subtitleSearchCache.get(subCacheKey);
    if (cachedSubEntry && (Date.now() - cachedSubEntry.ts) < SUBTITLE_SEARCH_CACHE_TTL_MS && Array.isArray(cachedSubEntry.payload?.subtitles) && cachedSubEntry.payload.subtitles.length > 0) {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify(cachedSubEntry.payload));
    }

    let imdbId = imdbIdParam;
    let resolvedTmdbId = tmdbIdParam || '';
    let subAltTitle = String(query.alt_title || '').trim();
    let subYear = String(query.year || '').trim().slice(0, 4);
    let isAnimeMovie = false;
    if (type === 'anime') {
      try {
        const ctx = await resolveMediaContext({ type: 'anime', id, source: sourceParam, tmdbId: tmdbIdParam, malId: malIdParam, imdbId: imdbIdParam, title: qTitle, season, ep: episode });
        if (ctx?.imdbId && !imdbId) imdbId = ctx.imdbId;
        if (ctx?.tmdbId && !resolvedTmdbId) resolvedTmdbId = ctx.tmdbId;
        if (ctx?.altTitle && !subAltTitle) subAltTitle = ctx.altTitle;
        if (ctx?.year && !subYear) subYear = String(ctx.year).slice(0, 4);
        const resolvedSubSeason = ctx?.subSeason || ctx?.season;
        if (resolvedSubSeason && season === 1 && resolvedSubSeason > 1) season = resolvedSubSeason;
        if (ctx?.isAnimeMovie) isAnimeMovie = true;
      } catch {}
    } else if (!subYear && resolvedTmdbId) {
      try {
        const ctx = await resolveMediaContext({ type: type === 'movie' ? 'movie' : 'tv', id: resolvedTmdbId, tmdbId: resolvedTmdbId, imdbId: imdbIdParam, title: qTitle, season, ep: episode, deferImdb: true });
        if (ctx?.altTitle && !subAltTitle) subAltTitle = ctx.altTitle;
        if (ctx?.year && !subYear) subYear = String(ctx.year).slice(0, 4);
      } catch {}
    }
    if (!imdbId) {
      imdbId = await resolveImdbId(type, id, qTitle);
    }

    const treatAsMovie = type === 'movie' || isAnimeMovie;
    const imdbNum = imdbId ? String(imdbId).replace(/^tt/i, '') : '';

    const webSubsTask = resolvedTmdbId
      ? extractExternalWebSubs({
          type: treatAsMovie ? 'movie' : 'tv',
          id: resolvedTmdbId,
          tmdbId: resolvedTmdbId,
          imdbId: imdbId || '',
          title: qTitle,
          season,
          ep: episode
        }, 4200)
      : Promise.resolve([]);

    const stremioUrl = imdbId
      ? (treatAsMovie
        ? `https://opensubtitles-v3.strem.io/subtitles/movie/${imdbId}.json`
        : `https://opensubtitles-v3.strem.io/subtitles/series/${imdbId}:${season}:${episode}.json`)
      : '';

    const stremioTask = stremioUrl
      ? fetchJson(stremioUrl, { signal: AbortSignal.timeout(4500) }).then(async (d) => {
          if ((!d?.subtitles || !d.subtitles.length) && type === 'anime' && season === 1 && episode === 1 && imdbId) {
            return await fetchJson(`https://opensubtitles-v3.strem.io/subtitles/movie/${imdbId}.json`, { signal: AbortSignal.timeout(4000) });
          }
          return d;
        }).catch(() => null)
      : Promise.resolve(null);

    const restIndTask = /^\d+$/.test(imdbNum) ? fetchOpenSubRest(imdbNum, treatAsMovie, season, episode, 'ind') : Promise.resolve([]);
    const restEngTask = /^\d+$/.test(imdbNum) ? fetchOpenSubRest(imdbNum, treatAsMovie, season, episode, 'eng') : Promise.resolve([]);
    const queryIndTask = qTitle ? fetchOpenSubRestByQuery(qTitle, treatAsMovie, season, episode, 'ind') : Promise.resolve([]);
    const queryEngTask = qTitle ? fetchOpenSubRestByQuery(qTitle, treatAsMovie, season, episode, 'eng') : Promise.resolve([]);
    const yifyTask = (treatAsMovie && imdbId)
      ? withDeadline(fetchYifySubtitles(imdbId).catch(() => []), 4500, [])
      : Promise.resolve([]);
    const subf2mTask = qTitle
      ? withDeadline(fetchSubf2mSubtitles(qTitle, subAltTitle, subYear, treatAsMovie, season, episode).catch(() => []), 4800, [])
      : Promise.resolve([]);

    const [webSettled, stremioSettled, restIndSettled, restEngSettled, qIndSettled, qEngSettled, yifySettled, subf2mSettled] = await Promise.allSettled([
      webSubsTask,
      stremioTask,
      restIndTask,
      restEngTask,
      queryIndTask,
      queryEngTask,
      yifyTask,
      subf2mTask
    ]);

    const webSubs = (webSettled.status === 'fulfilled' && Array.isArray(webSettled.value)) ? webSettled.value : [];
    const stremioSubs = stremioSettled.status === 'fulfilled' ? (stremioSettled.value?.subtitles || []) : [];
    const yifySubs = (yifySettled.status === 'fulfilled' && Array.isArray(yifySettled.value)) ? yifySettled.value : [];
    const subf2mSubs = (subf2mSettled.status === 'fulfilled' && Array.isArray(subf2mSettled.value)) ? subf2mSettled.value : [];
    const restSubs = [
      ...(restIndSettled.status === 'fulfilled' && Array.isArray(restIndSettled.value) ? restIndSettled.value : []),
      ...(restEngSettled.status === 'fulfilled' && Array.isArray(restEngSettled.value) ? restEngSettled.value : []),
      ...(qIndSettled.status === 'fulfilled' && Array.isArray(qIndSettled.value) ? qIndSettled.value : []),
      ...(qEngSettled.status === 'fulfilled' && Array.isArray(qEngSettled.value) ? qEngSettled.value : [])
    ];

    if (!imdbId && webSubs.length === 0 && restSubs.length === 0 && yifySubs.length === 0 && subf2mSubs.length === 0) {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify({ error: 'Subtitle tidak ditemukan untuk judul ini', subtitles: [] }));
    }

    const langMap = {
      ind: 'Bahasa Indonesia', id: 'Bahasa Indonesia',
      eng: 'English', en: 'English',
      zht: 'Chinese (Tradisional)', zh: 'Chinese',
      jpn: 'Japanese', kor: 'Korean', spa: 'Spanish', fre: 'French',
      ger: 'German', ita: 'Italian', por: 'Portuguese', rus: 'Russian',
      ara: 'Arabic', may: 'Malay', ms: 'Malay', tha: 'Thai', vie: 'Vietnamese'
    };

    const canonicalKey = (rawUrl) => {
      const m = String(rawUrl || '').match(/\/file(?:ad)?\/(\d+)/i);
      return m ? `os:${m[1]}` : String(rawUrl || '');
    };

    const mergedMap = new Map();
    const upsertCandidate = (cand) => {
      if (!cand?.url) return;
      const key = canonicalKey(cand.rawFetchUrl || cand.url);
      const prev = mergedMap.get(key);
      if (!prev) {
        mergedMap.set(key, cand);
      } else {
        if ((cand.dlCount || 0) > (prev.dlCount || 0)) prev.dlCount = cand.dlCount;
        if (cand.releaseGroup && !prev.releaseGroup) prev.releaseGroup = cand.releaseGroup;
        if (cand.fps && !prev.fps) prev.fps = cand.fps;
        if (cand.sourceTag === 'WEB-DL Stream') mergedMap.set(key, cand);
      }
    };

    const isMalayLabelOrName = (str) => /\b(malay|melayu|malaysia|bahasa\s*melayu|bahasa\s*malaysia|sub\s*melayu|bm)\b/i.test(String(str || ''));
    const hasIndoHint = (str) => !isMalayLabelOrName(str) && /\b(indonesian|bahasa\s+indonesia|sub\s*indo|indo|indonesia)\b/i.test(String(str || ''));

    webSubs.forEach((s, idx) => {
      const k = `${s.lang || ''} ${s.label || ''}`.toLowerCase();
      const isMalay = isMalayLabelOrName(k) || /\b(?:ms|may|msa|zsm)\b/i.test(String(s.lang || ''));
      const isIndo = !isMalay && (/\b(?:ind|id|indonesian)\b/i.test(String(s.lang || '')) || hasIndoHint(k));
      const isEng = !isMalay && !isIndo && /\b(?:eng|en|english)\b/i.test(k);
      if (isMalay || (!isIndo && !isEng)) return;
      const langLabel = isIndo ? 'Bahasa Indonesia' : 'English';
      const displayName = `${qTitle || 'Video'} ${treatAsMovie ? '' : `S${String(season).padStart(2, '0')}E${String(episode).padStart(2, '0')} `}(${langLabel} • WEB-DL Stream)`.replace(/\s+/g, ' ').trim();
      upsertCandidate({
        id: `vidlink_${idx}_${isIndo ? 'id' : 'en'}`,
        url: s.url,
        rawFetchUrl: s.rawUrl || s.url,
        hid: s.hid || '',
        lang: isIndo ? 'id' : 'en',
        langCode: isIndo ? 'id' : 'en',
        langName: langLabel,
        name: displayName,
        releaseGroup: 'Streaming WEB-DL',
        sourceTag: 'WEB-DL Stream',
        isStreamWebSync: true,
        dlCount: 50000,
        fps: 23.976,
        isIndonesian: isIndo,
        isEnglish: isEng,
        format: 'srt'
      });
    });

    restSubs.forEach((s, idx) => {
      if (!s?.IDSubtitleFile || s.SubBad === '1') return;
      const itemImdb = String(s.IDMovieImdb || '').replace(/^0+/, '');
      if (/^\d+$/.test(imdbNum) && itemImdb && itemImdb !== imdbNum.replace(/^0+/, '')) return;
      const fileName = String(s.SubFileName || s.MovieReleaseName || '').trim();
      if (/\.(txt|nfo|sub|idx)$/i.test(fileName)) return;
      if (treatAsMovie && (s.MovieKind === 'episode' || /\bS0*\d{1,2}[._\s-]*E0*\d{1,3}\b|\b0*\d{1,2}x0*\d{1,3}\b/i.test(fileName))) return;
      const code = String(s.ISO639 || '').toLowerCase();
      const langRaw = String(s.LanguageName || '');
      const isMalay = code === 'ms' || code === 'may' || code === 'msa' || code === 'zsm' || isMalayLabelOrName(`${fileName} ${langRaw}`);
      if (isMalay) return;
      const isIndo = code === 'id' || code === 'ind' || hasIndoHint(fileName) || hasIndoHint(langRaw);
      const isEng = code === 'en' || code === 'eng';
      const subUrl = `https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/${s.IDSubtitleFile}`;
      upsertCandidate({
        id: String(s.IDSubtitleFile || `osrest_${idx}`),
        url: subUrl,
        rawFetchUrl: subUrl,
        hid: '',
        lang: isIndo ? 'id' : (isEng ? 'en' : code),
        langCode: code,
        langName: isIndo ? 'Bahasa Indonesia' : (langMap[code] || 'English'),
        name: fileName || `Subtitle ${s.IDSubtitleFile}`,
        movieRelease: String(s.MovieReleaseName || ''),
        releaseGroup: s.UserNickName || '',
        sourceTag: 'OpenSubtitles',
        isStreamWebSync: false,
        dlCount: parseInt(s.SubDownloadsCnt || '0', 10) || 0,
        fps: parseFloat(s.MovieFPS || '0') || 0,
        isIndonesian: isIndo,
        isEnglish: isEng,
        format: 'srt'
      });
    });

    stremioSubs.forEach((s, idx) => {
      const code = (s.lang || '').toLowerCase();
      const fileName = s.subtitleFileName || s.movieReleaseName || '';
      const isMalay = code === 'ms' || code === 'may' || code === 'msa' || code === 'zsm' || isMalayLabelOrName(`${fileName} ${s.lang || ''} ${s.releaseGroup || ''}`);
      if (isMalay) return;
      const isIndo = code === 'ind' || code === 'id' || hasIndoHint(fileName) || hasIndoHint(String(s.lang || ''));
      const isEng = code === 'eng' || code === 'en';
      upsertCandidate({
        id: s.id || `sub_${idx}`,
        url: s.url,
        rawFetchUrl: s.url,
        hid: '',
        lang: isIndo ? 'id' : (isEng ? 'en' : code),
        langCode: code,
        langName: isIndo ? 'Bahasa Indonesia' : (langMap[code] || s.lang || 'Unknown'),
        name: fileName || `Subtitle ${code}`,
        movieRelease: String(s.movieReleaseName || ''),
        releaseGroup: s.releaseGroup || '',
        sourceTag: 'OpenSubtitles',
        isStreamWebSync: false,
        dlCount: 0,
        fps: s.fpsMilli ? Number(s.fpsMilli) / 1000 : 0,
        isIndonesian: isIndo,
        isEnglish: isEng,
        format: 'srt'
      });
    });

    yifySubs.forEach((s) => {
      if (isMalayLabelOrName(`${s.name || ''} ${s.langName || ''}`) || s.langCode === 'ms' || s.langCode === 'may') {
        s.isIndonesian = false;
      }
      upsertCandidate(s);
    });
    subf2mSubs.forEach((s) => {
      if (isMalayLabelOrName(`${s.name || ''} ${s.langName || ''}`) || s.langCode === 'ms' || s.langCode === 'may') {
        s.isIndonesian = false;
      }
      upsertCandidate(s);
    });

    const isSeries = !treatAsMovie;
    const results = [];
    for (const item of mergedMap.values()) {
      const checkStr = `${item.name} ${item.movieRelease || ''}`;
      const isBatchZip = Boolean(item.isZipPack && /(?:e0*\d+\s*-\s*e?0*\d+|\bcomplete\b|\bbatch\b|\bfull\b|\bpack\b|\bseason\s*\d+\b)/i.test(checkStr));
      const epTag = (item.isStreamWebSync || isBatchZip)
        ? { isWrongEp: false, exactMatch: true }
        : parseEpisodeTagInfo(checkStr, season, episode, isSeries);
      if (epTag.isWrongEp) continue;
      const epTitleMatch = Boolean(epTitle && epTitle.length >= 3 && checkStr.toLowerCase().includes(epTitle));
      const rank = scoreSubtitleRelease(checkStr, isCamStream, {
        isStreamWebSync: item.isStreamWebSync,
        isHdtvStream,
        videoDur,
        dlCount: item.dlCount,
        exactEpMatch: epTag.exactMatch,
        epTitleMatch,
        isWrongEp: epTag.isWrongEp
      });
      results.push({
        id: item.id,
        url: item.url,
        rawFetchUrl: item.rawFetchUrl,
        hid: item.hid,
        lang: item.lang,
        langCode: item.langCode,
        langName: item.langName,
        name: item.name,
        releaseGroup: item.releaseGroup,
        sourceLabel: rank.releaseType || item.sourceTag || 'OpenSubtitles',
        releaseType: rank.releaseType,
        releaseScore: rank.releaseScore,
        isCamSync: rank.isCamSync,
        isStreamWebSync: Boolean(item.isStreamWebSync),
        dlCount: item.dlCount || 0,
        fps: item.fps || 0,
        isIndonesian: item.isIndonesian,
        isEnglish: item.isEnglish,
        format: item.format || 'srt'
      });
    }

    const sortSubList = (arr) => arr.sort((a, b) => {
      if (a.isIndonesian && !b.isIndonesian) return -1;
      if (!a.isIndonesian && b.isIndonesian) return 1;
      if (a.isEnglish && !b.isEnglish) return -1;
      if (!a.isEnglish && b.isEnglish) return 1;
      if (b.releaseScore !== a.releaseScore) return b.releaseScore - a.releaseScore;
      return (b.dlCount || 0) - (a.dlCount || 0) || a.name.localeCompare(b.name);
    });
    sortSubList(results);

    // Verify top candidates (actual readable cues + runtime duration alignment vs video duration)
    const indoCands = results.filter(s => s.isIndonesian && (isCamStream || !s.isCamSync)).slice(0, 10);
    const engCands = results.filter(s => s.isEnglish && (isCamStream || !s.isCamSync)).slice(0, 4);
    const toVerify = [...indoCands, ...engCands];

    await withDeadline(Promise.allSettled(toVerify.map(async (sub) => {
      const hdrs = sub.hid ? getProxyHeaders(sub.hid) : {};
      const raw = await resolveSubtitleText(sub.rawFetchUrl || sub.url, hdrs, { season, ep: episode, maxSegs: 4, timeoutMs: 3600 });
      if (!raw) return;
      const parsed = parseSrt(raw);
      if (!parsed.length) {
        sub.fakeLang = true;
        if (sub.isIndonesian) sub.isIndonesian = false;
        return;
      }
      if (sub.isIndonesian && !isValidIndonesianSubtitle(parsed)) {
        sub.fakeLang = true;
        sub.isIndonesian = false;
        return;
      }
      // Detect and penalize glitched/duplicate/overlapping rolling lines (e.g. broken Vidlink/SSA conversions)
      let dupAdjacent = 0;
      for (let i = 1; i < parsed.length; i++) {
        const prevT = String(parsed[i - 1].text || '').trim();
        const curT = String(parsed[i].text || '').trim();
        if (!prevT || !curT) continue;
        if (curT === prevT) {
          dupAdjacent++;
        } else {
          const pLines = prevT.split('\n').map(l => l.trim()).filter(l => l.length >= 8);
          const cLines = curT.split('\n').map(l => l.trim()).filter(l => l.length >= 8);
          if (cLines.some(cl => pLines.some(pl => cl === pl || (pl.length >= 12 && (cl.includes(pl) || pl.includes(cl)))))) {
            dupAdjacent++;
          }
        }
      }
      if (dupAdjacent > 10 || (parsed.length > 25 && dupAdjacent / parsed.length > 0.12)) {
        sub.releaseScore -= 320;
        sub.durationMismatch = true;
        sub.isCorrupted = true;
      }
      const speechCues = parsed.filter(c => !/^[\[\(♪].*[\]\)♪]$/.test((c.text || '').trim()));
      let refList = speechCues.length >= 10 ? speechCues : parsed;
      if (refList.length >= 25 && refList[0].start < 15 && (refList[1].start - refList[0].end) >= 10) {
        refList = refList.slice(1);
      }
      if (refList.length >= 25 && (refList[refList.length - 1].start - refList[refList.length - 2].end) >= 15) {
        refList = refList.slice(0, -1);
      }
      const firstSec = refList[0]?.start || 0;
      const lastSec = refList[refList.length - 1]?.end || 0;
      sub.cueCount = parsed.length;
      sub.firstCueSec = Math.round(firstSec);
      sub.lastCueSec = Math.round(lastSec);
      const sampleN = Math.min(20, refList.length);
      sub.cueTimesSample = Array.from({ length: sampleN }, (_, idx) => {
        const p = sampleN === 1 ? 0 : Math.floor((idx * (refList.length - 1)) / (sampleN - 1));
        return Math.round(refList[p].start * 10) / 10;
      });
      if (!treatAsMovie && season === 1 && /(?:2nd|3rd|4th)\s*season|\bseason\s*[2-9]\b|\bcour\s*[2-9]\b/i.test(sub.name || '')) {
        sub.durationMismatch = true;
        sub.releaseScore -= 300;
      }
      if (videoDur > 300 && lastSec > 60) {
        const minRatio = videoDur < 3900 ? 0.82 : 0.80;
        if (lastSec > videoDur + 25 || lastSec < videoDur * minRatio) {
          sub.durationMismatch = true;
          sub.releaseScore -= 180;
        }
      }
      if (videoDur > 1800 && parsed.length < 80) {
        sub.durationMismatch = true;
        sub.releaseScore -= 220;
      }
      // Demote karaoke/fragment bloat on short episodes when cleaner dialogue tracks exist
      if (videoDur > 300 && videoDur < 2400 && parsed.length > 2600) {
        sub.releaseScore -= 120;
      }
    })), 4800, []);

    const hasVerifiedIndo = results.some(s => s.isIndonesian && s.cueCount > 0 && !s.fakeLang);
    const cleanResults = results
      .filter(s => !s.fakeLang && (!s.isIndonesian || !hasVerifiedIndo || s.cueCount > 0))
      .map(({ rawFetchUrl, hid, ...pub }) => pub);
    sortSubList(cleanResults);

    let filtered = cleanResults;
    if (lang === 'id' || lang === 'ind') {
      const validIndo = cleanResults.filter(s => s.isIndonesian);
      const syncedIndo = validIndo.filter(s => (isCamStream || !s.isCamSync) && !s.durationMismatch);
      const engPool = cleanResults.filter(s => s.isEnglish && (isCamStream || !s.isCamSync));
      const syncedEng = engPool.filter(s => !s.durationMismatch);
      const engFallback = (syncedEng.length ? syncedEng : engPool).slice(0, 6).map(s => ({
        ...s,
        langName: 'Indonesia (Auto-Translate)',
        needsTranslation: true,
        autoTranslateRecommended: syncedIndo.length === 0
      }));

      if (syncedIndo.length > 0) {
        filtered = [...validIndo, ...engFallback];
      } else if (validIndo.length > 0) {
        filtered = [...engFallback, ...validIndo];
      } else {
        filtered = engFallback;
      }
    } else if (lang === 'en' || lang === 'eng') {
      filtered = cleanResults.filter(s => s.isEnglish);
    }

    const payload = {
      imdb_id: imdbId || '',
      tmdb_id: resolvedTmdbId || '',
      type: type,
      season: season,
      episode: episode,
      total: cleanResults.length,
      subtitles: filtered
    };
    if (filtered.length > 0) {
      if (subtitleSearchCache.size >= 60) {
        const oldestKey = subtitleSearchCache.keys().next().value;
        if (oldestKey !== undefined) subtitleSearchCache.delete(oldestKey);
      }
      subtitleSearchCache.set(subCacheKey, { ts: Date.now(), payload });
    }
    res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
    return res.end(JSON.stringify(payload));
  }

async function resolveSubtitleText(targetUrl, customHdrs = {}, opts = {}) {
  const implicit = getImplicitSubtitleHeaders(targetUrl);
  const effectiveHdrs = { ...implicit, ...(customHdrs || {}) };
  const timeoutMs = opts.timeoutMs || 10000;
  let raw = await fetchText(targetUrl, timeoutMs, effectiveHdrs, opts);
  if (!raw) return '';
  if (raw.trimStart().startsWith('#EXTM3U') && /#EXTINF:/i.test(raw)) {
    const limit = opts.maxSegs || 1500;
    const segUrls = raw.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith('#')).slice(0, limit);
    if (segUrls.length) {
      const parts = new Array(segUrls.length).fill('');
      let cursor = 0;
      const concurrency = Math.min(8, segUrls.length);
      const worker = async () => {
        while (cursor < segUrls.length) {
          const idx = cursor++;
          try {
            const abs = new URL(segUrls[idx], targetUrl).toString();
            parts[idx] = await fetchText(abs, Math.min(timeoutMs, 5500), effectiveHdrs, opts);
          } catch {}
        }
      };
      await Promise.all(Array.from({ length: concurrency }, worker));
      raw = parts.filter(Boolean).join('\n\n');
    }
  }
  return raw;
}

  // Subtitle Convert & Relay (WebVTT)
  if (pathname === '/api/subtitles/vtt') {
    const rawSubUrl = query.url;
    if (!rawSubUrl) {
      res.writeHead(400, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify({ error: 'Missing subtitle URL parameter' }));
    }

    try {
      const { targetUrl, hid, season, ep } = unwrapSubRequest(rawSubUrl, query.hid, parseInt(query.season, 10) || 1, parseInt(query.ep, 10) || 0);
      const implicit = getImplicitSubtitleHeaders(targetUrl);
      const customHdrs = { ...implicit, ...(hid ? getProxyHeaders(hid) : {}) };
      const srtRaw = await resolveSubtitleText(targetUrl, customHdrs, { season, ep });
      if (!srtRaw) {
        res.writeHead(502, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
        return res.end(JSON.stringify({ error: 'Gagal mengunduh subtitle dari sumber eksternal' }));
      }

      const { vtt, cues } = srtToVtt(srtRaw);
      if (!cues.length) {
        res.writeHead(422, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
        return res.end(JSON.stringify({ error: 'Subtitle tidak valid atau masih terenkripsi' }));
      }

      if (query.format === 'json' || (req.headers.accept && req.headers.accept.includes('application/json'))) {
        res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
        return res.end(JSON.stringify({ vtt, cues }));
      }

      res.writeHead(200, {
        'Content-Type': 'text/vtt; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'public, max-age=86400'
      });
      return res.end(vtt);
    } catch(err) {
      res.writeHead(500, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify({ error: err.message }));
    }
  }

  // Subtitle Auto-Translation to Indonesian
  if (pathname === '/api/subtitles/translate') {
    const rawSubUrl = query.url;
    if (!rawSubUrl) {
      res.writeHead(400, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify({ error: 'Missing subtitle URL parameter' }));
    }

    try {
      const { targetUrl, hid, season, ep } = unwrapSubRequest(rawSubUrl, query.hid, parseInt(query.season, 10) || 1, parseInt(query.ep, 10) || 0);
      const implicit = getImplicitSubtitleHeaders(targetUrl);
      const customHdrs = { ...implicit, ...(hid ? getProxyHeaders(hid) : {}) };
      const tKey = `${targetUrl}|${hid}${ep > 0 ? `|s${season}e${ep}` : ''}`;
      const cachedTr = translatedSubCache.get(tKey);
      if (cachedTr && (Date.now() - cachedTr.ts < 30 * 60 * 1000)) {
        res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
        return res.end(cachedTr.jsonStr);
      }

      let job = inflightTranslateMap.get(tKey);
      if (!job) {
        job = (async () => {
          const srtRaw = await resolveSubtitleText(targetUrl, customHdrs, { season, ep });
          if (!srtRaw) return { status: 502, body: JSON.stringify({ error: 'Gagal mengunduh subtitle untuk diterjemahkan' }) };

          const cues = parseSrt(srtRaw);
          if (!cues.length) return { status: 422, body: JSON.stringify({ error: 'Subtitle sumber tidak valid atau masih terenkripsi' }) };
          const translatedCues = await translateCues(cues);

          let vtt = 'WEBVTT\n\n';
          translatedCues.forEach((c, idx) => {
            const startStr = secondsToVttTime(c.start);
            const endStr = secondsToVttTime(c.end);
            vtt += `${idx + 1}\n${startStr} --> ${endStr}\n${c.text}\n\n`;
          });

          const changedCount = translatedCues.reduce((acc, tc, i) => {
            const orig = (cues[i]?.text || '').replace(/\s+/g, ' ').trim();
            const next = (tc?.text || '').replace(/\s+/g, ' ').trim();
            return acc + (orig && next && orig.toLowerCase() !== next.toLowerCase() ? 1 : 0);
          }, 0);
          const minReqChanged = Math.min(cues.length, Math.max(3, Math.floor(cues.length * 0.25)));
          const isTranslated = changedCount >= minReqChanged;

          const payloadStr = JSON.stringify({
            translated: isTranslated,
            translatedCount: changedCount,
            totalCues: cues.length,
            vtt: vtt,
            cues: translatedCues
          });
          if (isTranslated) {
            translatedSubCache.set(tKey, { ts: Date.now(), jsonStr: payloadStr });
            if (translatedSubCache.size > 30) {
              const oldest = translatedSubCache.keys().next().value;
              if (oldest) translatedSubCache.delete(oldest);
            }
          }
          return { status: 200, body: payloadStr };
        })().finally(() => inflightTranslateMap.delete(tKey));
        inflightTranslateMap.set(tKey, job);
      }

      const out = await job;
      res.writeHead(out.status, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
      return res.end(out.body);
    } catch(err) {
      res.writeHead(500, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      return res.end(JSON.stringify({ error: err.message }));
    }
  }
  res.writeHead(404, { "Content-Type": "application/json" });
  return res.end(JSON.stringify({ error: "Endpoint not found" }));
}

function extractTmdbGenres(item) {
  if (Array.isArray(item.genres) && item.genres.length) return item.genres.map(g => g.name).filter(Boolean);
  if (Array.isArray(item.genre_ids) && item.genre_ids.length) {
    return item.genre_ids.map(gid => TMDB_GENRE_ID_MAP[gid]).filter(Boolean);
  }
  return [];
}

function formatTmdbMovie(m) {
  const posterUrl = m.poster_path ? `https://image.tmdb.org/t/p/w500${m.poster_path}` : CLEAN_POSTER;
  const backdropUrl = m.backdrop_path ? `https://image.tmdb.org/t/p/w1280${m.backdrop_path}` : posterUrl;
  return {
    id: m.id,
    type: 'movie',
    title: m.title || m.original_title,
    original_title: m.original_title,
    original_language: m.original_language || '',
    poster: posterUrl,
    backdrop: backdropUrl,
    rating: m.vote_average ? m.vote_average.toFixed(1) : null,
    year: m.release_date ? m.release_date.split('-')[0] : null,
    genres: extractTmdbGenres(m),
    overview: m.overview || 'Sinopsis belum tersedia.'
  };
}

function formatTmdbTv(t) {
  const posterUrl = t.poster_path ? `https://image.tmdb.org/t/p/w500${t.poster_path}` : CLEAN_POSTER;
  const backdropUrl = t.backdrop_path ? `https://image.tmdb.org/t/p/w1280${t.backdrop_path}` : posterUrl;
  return {
    id: t.id,
    type: 'tv',
    title: t.name || t.original_name,
    original_name: t.original_name,
    original_language: t.original_language || '',
    poster: posterUrl,
    backdrop: backdropUrl,
    rating: t.vote_average ? t.vote_average.toFixed(1) : null,
    year: t.first_air_date ? t.first_air_date.split('-')[0] : null,
    genres: extractTmdbGenres(t),
    overview: t.overview || 'Sinopsis belum tersedia.',
    seasons_count: t.number_of_seasons || 1
  };
}

function isAnimeFranchise(str) {
  if (!str) return false;
  return /\b(gundam|naruto|one piece|bleach|dragon ball|jujutsu|kimetsu|demon slayer|chainsaw man|evangelion|shingeki|attack on titan|frieren|isekai|sword art online|doraemon|detective conan|boruto|inuyasha|haikyuu|boku no hero|my hero academia|sailor moon|yu-gi-oh|pokemon|digimon|slam dunk|death note|hunter x hunter|berserk|vinland saga|code geass|fullmetal alchemist|overlord|mushoku tensei|solo leveling|fate\/|danmachi|black clover|blue lock|tokyo ghoul|spy x family|dr\. stone|kaiju no\. 8|sousou no frieren|bocchi the rock|bungou stray dogs)\b/i.test(str);
}

function formatTmdbAnime(t) {
  const posterUrl = t.poster_path ? `https://image.tmdb.org/t/p/w500${t.poster_path}` : CLEAN_POSTER;
  const backdropUrl = t.backdrop_path ? `https://image.tmdb.org/t/p/w1280${t.backdrop_path}` : posterUrl;
  return {
    id: t.id,
    tmdbId: t.id,
    source: 'tmdb',
    media_type: t.media_type || (t.first_air_date ? 'tv' : 'movie'),
    type: 'anime',
    title: t.name || t.title || t.original_name || t.original_title,
    original_title: t.original_name || t.original_title || t.name || t.title,
    poster: posterUrl,
    backdrop: backdropUrl,
    rating: t.vote_average ? t.vote_average.toFixed(1) : null,
    year: (t.first_air_date || t.release_date || '').split('-')[0] || null,
    genres: extractTmdbGenres(t),
    overview: t.overview || 'Sinopsis belum tersedia.',
    episodes: t.number_of_episodes || null,
    status: t.status === 'Ended' ? 'Tamat' : 'Ongoing'
  };
}

function formatAniListAnime(a) {
  let title = 'Untitled';
  let origTitle = '';
  if (typeof a.title === 'string') {
    title = a.title;
    origTitle = a.title;
  } else if (a.title && typeof a.title === 'object') {
    title = a.title.english || a.title.romaji || a.title.native || 'Untitled';
    origTitle = a.title.romaji || a.title.native || title;
  }
  return {
    id: a.id,
    idMal: a.idMal,
    type: 'anime',
    title: title,
    original_title: origTitle,
    poster: (a.coverImage && (a.coverImage.extraLarge || a.coverImage.large)) || CLEAN_POSTER,
    backdrop: a.bannerImage || ((a.coverImage && a.coverImage.extraLarge) || null),
    rating: a.averageScore ? (a.averageScore / 10).toFixed(1) : 'N/A',
    year: a.seasonYear || '',
    genres: a.genres || [],
    episodes: a.episodes || (a.status === 'RELEASING' ? 'Ongoing' : null),
    status: a.status === 'FINISHED' ? 'Tamat' : 'Ongoing',
    overview: a.description ? a.description.replace(/<[^>]*>?/gm, '') : 'Sinopsis belum tersedia.'
  };
}

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon'
};

process.on('unhandledRejection', (reason) => {
  console.error('[ENIGMA Server] Unhandled Rejection:', reason);
});
process.on('uncaughtException', (err) => {
  console.error('[ENIGMA Server] Uncaught Exception:', err);
});

const server = http.createServer((req, res) => {
  // Global CORS preflight handler for iframe / cross-origin subtitle requests
  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, Range, User-Agent, Accept, Origin, Referer',
      'Access-Control-Max-Age': '86400'
    });
    return res.end();
  }

  (async () => {
    try {
      const parsedUrl = url.parse(req.url, true);
      const pathname = parsedUrl.pathname;

      if (pathname === '/api/img') {
        const rawTarget = String(parsedUrl.query.url || '');
        try {
          const u = new URL(rawTarget);
          const allowedHost = u.protocol === 'https:' && /(?:^|\.)(anilist\.co|tmdb\.org|myanimelist\.net|mzstatic\.com)$/i.test(u.hostname);
          if (!allowedHost) {
            res.writeHead(403);
            return res.end();
          }
          const imgRes = await smartFetch(rawTarget, {
            headers: { 'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36' },
            timeoutMs: 6500
          });
          if (!imgRes.ok) {
            res.writeHead(404);
            return res.end();
          }
          const buf = Buffer.from(await imgRes.arrayBuffer());
          res.writeHead(200, {
            'Content-Type': imgRes.headers.get('content-type') || 'image/jpeg',
            'Cache-Control': 'public, max-age=86400',
            'Access-Control-Allow-Origin': '*'
          });
          return res.end(buf);
        } catch {
          res.writeHead(404);
          return res.end();
        }
      }
      if (pathname === '/api/proxy') {
        return handleProxyRequest(req, res, parsedUrl.query);
      }
      if (pathname === '/api/warm-stream') {
        const target = String(parsedUrl.query.url || '');
        warmStreamFirstSegment(target).catch(() => {});
        res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
        return res.end('{"warming":true}');
      }
      if (pathname === '/api/torrent/stream') {
        return await handleTorrentStream(req, res, parsedUrl.query);
      }
      if (pathname === '/api/torrent/status') {
        const st = await getTorrentStatus(parsedUrl.query.hash);
        res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
        return res.end(JSON.stringify(st));
      }
      if (pathname === '/api/torrent/stop') {
        await stopAllTorrents();
        res.writeHead(200, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
        return res.end(JSON.stringify({ stopped: true }));
      }

      if (pathname.startsWith('/api/')) {
        return await handleApi(req, res, pathname, parsedUrl.query);
      }

      const publicRoot = path.resolve(__dirname, 'public');
      let decodedPathname = pathname || '/';
      try {
        decodedPathname = decodeURIComponent(decodedPathname);
      } catch {
        res.writeHead(400, { 'Content-Type': 'text/plain' });
        return res.end('400 Bad Request');
      }
      const relReqPath = (decodedPathname === '/' ? 'index.html' : decodedPathname).replace(/^\/+/, '');
      const filePath = path.resolve(publicRoot, relReqPath);
      if (filePath !== publicRoot && !filePath.startsWith(publicRoot + path.sep)) {
        res.writeHead(403, { 'Content-Type': 'text/plain' });
        return res.end('403 Forbidden');
      }
      const ext = path.extname(filePath).toLowerCase();

      fs.readFile(filePath, (err, content) => {
        if (err) {
          if (err.code === 'ENOENT') {
            fs.readFile(path.join(__dirname, 'public', 'index.html'), (err2, indexContent) => {
              if (err2) {
                res.writeHead(404, { 'Content-Type': 'text/plain' });
                return res.end('404 Not Found');
              }
              res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
              res.end(indexContent);
            });
          } else {
            res.writeHead(500, { 'Content-Type': 'text/plain' });
            res.end(`Server Error: ${err.code}`);
          }
        } else {
          const isMutableStatic = ext === '.html' || ext === '.js' || ext === '.css';
          res.writeHead(200, {
            'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
            ...(isMutableStatic ? { 'Cache-Control': 'no-store' } : {})
          });
          res.end(content);
        }
      });
    } catch (err) {
      console.error('[ENIGMA Request Error]:', err);
      try {
        res.writeHead(500, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: err.message }));
      } catch (e) {}
    }
  })();
});

server.on('error', (err) => {
  if (err.code === 'EADDRINUSE') {
    console.log(`[ENIGMA] Port ${PORT} already active, reusing existing instance.`);
  } else {
    console.error('[ENIGMA Server Error]:', err);
  }
});

if (!server.listening) {
  server.listen(PORT, '127.0.0.1', () => {
    console.log(`[ENIGMA] Server running on http://127.0.0.1:${PORT}`);
    warmUpProviders();
  });
}

server.getCurrentActiveMedia = () => currentActiveMedia;
module.exports = server;