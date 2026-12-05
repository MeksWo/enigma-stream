const fs = require('fs');
const path = require('path');
const os = require('os');
const vm = require('vm');
const crypto = require('crypto');
const cheerio = require('cheerio');
const CryptoJS = require('crypto-js');
const { DEFAULT_UA, resolveDoH, smartRequest, smartFetch, registerProxyHeaders, makeProxyUrl, matchesAudioLang, inspectMpegTsInfo, cacheRawPlaylist, startRawPlaylistFetch, clearDohCaches } = require('./doh');
const { registerTorrentTrackers } = require('./torrent');

const TMDB_KEY = process.env.TMDB_API_KEY || '439c478a771f35c05022f9feabcca01c';
const NUVIO_CACHE_DIR = path.join(os.tmpdir(), 'enigma-nuvio-cache');
const MANIFESTS = {
  yoruix: 'https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/manifest.json',
  d3adly: 'https://raw.githubusercontent.com/D3adlyRocket/All-in-One-Nuvio/refs/heads/main/manifest.json'
};

const ctxCache = new Map();
const streamResultCache = new Map();
const webSubCache = new Map();
const manifestMemCache = new Map();
const scriptMemCache = new Map();
const nuvioStaticCache = new Map();
const inflightStreamReqs = new Map();
const deadProbeHostUntil = new Map();
const deadHostStrikes = new Map();
const kisskhDramaCache = new Map();
let providerCacheEpoch = 0;

function clearProviderCaches() {
  providerCacheEpoch++;
  ctxCache.clear();
  streamResultCache.clear();
  webSubCache.clear();
  manifestMemCache.clear();
  scriptMemCache.clear();
  nuvioStaticCache.clear();
  inflightStreamReqs.clear();
  deadProbeHostUntil.clear();
  deadHostStrikes.clear();
  kisskhDramaCache.clear();
  try { clearDohCaches(); } catch {}
}

function makeCachedFetchResponse(cached) {
  const respHeaders = new Headers();
  for (const [k, v] of cached.headersList) respHeaders.append(k, v);
  return {
    ok: cached.ok,
    status: cached.status,
    statusText: cached.statusText,
    url: cached.url,
    headers: respHeaders,
    text: async () => cached.bodyBuf.toString('utf8'),
    json: async () => JSON.parse(cached.bodyBuf.toString('utf8')),
    arrayBuffer: async () => cached.bodyBuf.buffer.slice(cached.bodyBuf.byteOffset, cached.bodyBuf.byteOffset + cached.bodyBuf.byteLength)
  };
}

function normalizeStaticCacheKey(urlStr) {
  if (/^https:\/\/api\.themoviedb\.org\/3\//i.test(urlStr)) {
    try {
      const u = new URL(urlStr);
      u.searchParams.delete('api_key');
      return `${u.origin}${u.pathname}?${u.searchParams.toString()}`;
    } catch {}
  }
  return urlStr;
}

function seedTmdbStaticCache(endpoint, tmdbId, dataObj) {
  if (!endpoint || !tmdbId || !dataObj) return;
  try {
    const bodyBuf = Buffer.from(JSON.stringify(dataObj), 'utf8');
    const payload = {
      ok: true,
      status: 200,
      statusText: 'OK',
      url: `https://api.themoviedb.org/3/${endpoint}/${tmdbId}`,
      headersList: [['content-type', 'application/json;charset=utf-8']],
      bodyBuf
    };
    const ts = Date.now();
    for (const qs of ['?', '?language=en-US', '?append_to_response=external_ids', '?language=en-US&append_to_response=external_ids']) {
      const k = normalizeStaticCacheKey(`https://api.themoviedb.org/3/${endpoint}/${tmdbId}${qs}`);
      if (!nuvioStaticCache.has(k)) {
        nuvioStaticCache.set(k, { ts, promise: Promise.resolve(payload) });
      }
    }
  } catch {}
}

async function cachedStaticFetch(urlStr, init, timeoutMs) {
  const method = String(init?.method || 'GET').toUpperCase();
  const isCacheable = method === 'GET' && /^https:\/\/(?:raw\.githubusercontent\.com|api\.themoviedb\.org\/3)\//i.test(urlStr);
  if (!isCacheable) return smartFetch(urlStr, { ...(init || {}), timeoutMs });

  const cacheKey = normalizeStaticCacheKey(urlStr);
  const existing = nuvioStaticCache.get(cacheKey);
  if (existing && (Date.now() - existing.ts < 10 * 60 * 1000)) {
    const data = await existing.promise;
    return makeCachedFetchResponse(data);
  }

  const p = (async () => {
    const res = await smartFetch(urlStr, { ...(init || {}), timeoutMs });
    const ab = await res.arrayBuffer();
    const bodyBuf = Buffer.from(ab);
    const headersList = [];
    if (res.headers && typeof res.headers.forEach === 'function') {
      res.headers.forEach((v, k) => headersList.push([k, v]));
    }
    const payload = {
      ok: res.ok,
      status: res.status,
      statusText: res.statusText || '',
      url: res.url || urlStr,
      headersList,
      bodyBuf
    };
    if (!res.ok && res.status !== 404) nuvioStaticCache.delete(cacheKey);
    return payload;
  })();

  nuvioStaticCache.set(cacheKey, { ts: Date.now(), promise: p });
  if (nuvioStaticCache.size > 80) {
    const oldest = nuvioStaticCache.keys().next().value;
    if (oldest) nuvioStaticCache.delete(oldest);
  }
  try {
    const data = await p;
    return makeCachedFetchResponse(data);
  } catch (err) {
    nuvioStaticCache.delete(cacheKey);
    throw err;
  }
}

const JUNK_URL_RE = /(?:hubcloud|hubdrive|gdflix|vcloud\.lol|ouo\.io|shrink|shorturl|linkvertise|\.html?(?:[?#]|$))/i;
const DUB_URL_RE = /(?:\/tran-audio\/|\/dub(?:bed)?\/|[._-]dubbed[._-])/i;
const HINDI_FIRST_RE = /\b(hindi|hin|tamil|tam|telugu|tel|malayalam|mal|kannada|kan|bengali|ben|punjabi|marathi|bhojpuri|desi)\b/i;
const DUAL_AUDIO_RE = /\b(dual[\s._-]*audio|multi[\s._-]*audio|multi[\s._-]*lang(?:uage)?)\b|\b(?:dual|multi)\b(?![\s._-]*(?:sub|subs|subtitle|subtitles))/i;
const ENG_DUB_RE = /\b(eng(?:lish)?[\s._-]*dub|dubbed[\s._-]*en(?:g)?|english[\s._-]*audio|\[dub(?:\s+en)?\]|\(dub\))\b/i;
const FOREIGN_LANG_MAP = [
  { code: 'es', re: /\b(dual[\s.-]*lat|latino|castellano|cinecalidad|spanish|espanol)\b|(?:\.|\[|\b)spa(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))/i },
  { code: 'fr', re: /\b(french|francais|truefrench|vff|vfq)\b|(?:\b|\[)vf(?:\]|\b)|(?:\.|\[|\b)fre(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))/i },
  { code: 'it', re: /\b(italian|italiano)\b|(?:\.|\[|\b)ita(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))/i },
  { code: 'de', re: /\b(german|deutsch)\b|(?:\.|\[|\b)ger(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))/i },
  { code: 'ru', re: /\b(russian|dvo|mvo|avo|softbox|dubljazh)\b|(?:\.|\[|\b)(?:rus|ukr)(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))|🇷🇺/i },
  { code: 'pt', re: /\b(portuguese|dublado)\b|(?:\.|\[|\b)por(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))/i },
  { code: 'pl', re: /\b(polish)\b/i },
  { code: 'tr', re: /\b(turkish)\b/i },
  { code: 'ar', re: /\b(arabic)\b/i },
  { code: 'tl', re: /\b(tagalog)\b/i }
];
const FOREIGN_TORRENT_RE = /\b(dual[\s.-]*lat|latino|castellano|cinecalidad|spanish|espanol|french|francais|vostfr|truefrench|vff|vfq|italian|german|deutsch|russian|polish|portuguese|dublado|turkish|arabic|tagalog|dvo|mvo|avo|softbox)\b|(?:\b|\[)vf(?:\]|\b)|(?:\.|\[|\b)(?:rus|ukr|ita|ger|spa|fre|por)(?:\.|\]|\b(?=[\s._-]*(?:eng|sub|dub|ac3|aac|dts)))|🇷🇺/i;

function qualityFromDims(w, h) {
  const nw = Number(w || 0), nh = Number(h || 0);
  if (!nw && !nh) return '';
  const pixels = nw * nh;
  if (nw >= 3800 || nh >= 2000 || pixels >= 5800000) return '2160p';
  if (nw >= 2480 || nh >= 1380 || pixels >= 2900000) return '1440p';
  if ((nw >= 1880 && nh >= 760) || nh >= 1000 || pixels >= 1420000) return '1080p';
  if ((nw >= 1240 && nh >= 520) || nh >= 680 || pixels >= 680000) return '720p';
  if ((nw >= 940 && nh >= 390) || nh >= 520 || pixels >= 460000) return '540p';
  if ((nw >= 800 && nh >= 340) || nh >= 440 || pixels >= 280000) return '480p';
  return '360p';
}

function hasForeignDubTag(text, origLang = '') {
  const s = String(text || '');
  if (!s) return false;
  const orig = String(origLang || '').toLowerCase();
  if (orig !== 'hi' && orig !== 'ta' && orig !== 'te' && orig !== 'ml' && orig !== 'kn' && orig !== 'bn' && HINDI_FIRST_RE.test(s)) {
    return true;
  }
  for (const entry of FOREIGN_LANG_MAP) {
    if (entry.code !== orig && entry.re.test(s)) return true;
  }
  if (orig && orig !== 'en') {
    if (ENG_DUB_RE.test(s)) return true;
    // Bare English audio tag in non-EN release titles (not English subs like EngSub / English Subtitles)
    const strippedSubs = s.replace(/\b(?:eng(?:lish)?[\s._-]*(?:sub|subs|subbed|subtitle|subtitles)|e[\s._-]*sub(?:s)?|multi[\s._-]*sub(?:s)?|sub[\s._-]*eng(?:lish)?)\b/gi, ' ');
    if (/\benglish\b/i.test(strippedSubs) && !/\b(?:kor|korean|jpn|japanese|original)\b/i.test(strippedSubs)) return true;
  }
  return false;
}
const AC3_CODEC_RE = /\b(ac-?3|e-?ac-?3|ddp\d|dd5\.?1|dts(?:-?hd)?|truehd|atmos)\b|dd\+/i;

const LANG_NAME_MAP = {
  ja: ['japanese', 'jpn', 'ja', 'jap'],
  ko: ['korean', 'kor', 'ko'],
  zh: ['chinese', 'mandarin', 'cantonese', 'zho', 'chi', 'zh'],
  en: ['english', 'eng', 'en'],
  id: ['indonesian', 'indo', 'ind', 'id'],
  th: ['thai', 'tha', 'th'],
  hi: ['hindi', 'hin', 'hi']
};

/** Ensure temp cache directory exists for Nuvio provider scripts. */
function ensureCacheDir() {
  try {
    if (!fs.existsSync(NUVIO_CACHE_DIR)) fs.mkdirSync(NUVIO_CACHE_DIR, { recursive: true });
  } catch {}
}

function langMatches(label, targetIso, allowVo = true) {
  if (!label || !targetIso) return false;
  return matchesAudioLang(label, targetIso, allowVo);
}

function parseQualityNum(q) {
  const s = String(q || '').toLowerCase();
  if (s.includes('2160') || s.includes('4k')) return 2160;
  if (s.includes('1440') || s.includes('2k')) return 1440;
  if (s.includes('1080') || s.includes('fhd')) return 1080;
  if (s.includes('720') || s.includes('hd')) return 720;
  if (s.includes('480') || s.includes('sd')) return 480;
  if (s.includes('360')) return 360;
  return 0;
}

async function fetchJsonSafe(url, opts = {}, timeoutMs = 6500) {
  try {
    const r = await smartRequest(url, { ...opts, timeoutMs, maxBytes: 2 * 1024 * 1024 });
    if (r.status < 200 || r.status >= 400) return null;
    return JSON.parse(r.body.toString('utf8'));
  } catch {
    return null;
  }
}

async function fetchTextSafe(url, opts = {}, timeoutMs = 6500) {
  try {
    const r = await smartRequest(url, { ...opts, timeoutMs, maxBytes: 2 * 1024 * 1024 });
    if (r.status < 200 || r.status >= 400) return '';
    return r.body.toString('utf8');
  } catch {
    return '';
  }
}

function isAnimeFranchise(str) {
  if (!str) return false;
  return /\b(gundam|naruto|one piece|bleach|dragon ball|jujutsu|kimetsu|demon slayer|chainsaw man|evangelion|shingeki|attack on titan|frieren|isekai|sword art online|doraemon|detective conan|boruto|inuyasha|haikyuu|boku no hero|my hero academia|sailor moon|yu-gi-oh|pokemon|digimon|slam dunk|death note|hunter x hunter|berserk|vinland saga|code geass|fullmetal alchemist|overlord|mushoku tensei|solo leveling|fate\/|danmachi|black clover|blue lock|tokyo ghoul|spy x family|dr\. stone|kaiju no\. 8|sousou no frieren|bocchi the rock|bungou stray dogs|steins;gate|cowboy bebop|monster|clannad|toradora|kaguya-sama|oshi no ko|dan da dan|wind breaker)\b/i.test(str);
}

function extractInstallmentTokens(str) {
  const clean = String(str || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  const matches = clean.match(/\b(?:[a-z]*\d+(?:st|nd|rd|th)?|ii|iii|iv|v)\b/g) || [];
  return matches.filter(tok => {
    const num = Number(tok);
    return Number.isNaN(num) || num < 1900 || num > 2050;
  }).sort().join(',');
}

function scoreTitleMatch(candidate, target) {
  const norm = s => String(s || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  const getToks = s => norm(s).split(/\s+/).filter(t => t.length > 1);
  const cNorm = norm(candidate);
  const tNorm = norm(target);
  if (!cNorm || !tNorm) return 0;
  if (cNorm === tNorm) return 100;
  const cInst = extractInstallmentTokens(cNorm);
  const tInst = extractInstallmentTokens(tNorm);
  if ((cInst || tInst) && cInst !== tInst) return 0;
  if (cNorm.startsWith(tNorm) || tNorm.startsWith(cNorm)) {
    const ratio = Math.min(cNorm.length, tNorm.length) / Math.max(cNorm.length, tNorm.length, 1);
    return ratio >= 0.72 ? 90 : 60;
  }
  const cToks = getToks(candidate);
  const tToks = getToks(target);
  if (!tToks.length) return 0;
  const hits = tToks.filter(t => cToks.includes(t)).length;
  const recall = hits / tToks.length;
  const precision = hits / (cToks.length || 1);
  if (tToks.length <= 2) {
    return (recall === 1.0 && precision >= 0.5) ? 95 : 0;
  }
  return (recall >= 0.75 && precision >= 0.4) ? Math.round(recall * 100) : 0;
}

/**
 * Resolve TMDB / AniList / MAL / IMDb IDs and authoritative original language (`origLang`).
 */
async function resolveMediaContext(input, opts = {}) {
  const rawType = String(input.type || 'movie').toLowerCase();
  const originalInputTitle = String(input.title || '').trim();
  const titleStr = `${input.title || ''} ${input.altTitle || ''}`;
  const isFranchiseAnime = isAnimeFranchise(titleStr);
  const isAnime = rawType === 'anime' || Boolean(input.malId && !input.tmdbId) || input.source === 'anilist' || Boolean(input.anilistId) || (isFranchiseAnime && rawType !== 'movie' && rawType !== 'tv');
  const isMovie = !isAnime && (rawType === 'movie' || rawType === 'film');
  const season = Math.max(1, parseInt(input.season, 10) || 1);
  const ep = Math.max(1, parseInt(input.ep || input.episode, 10) || 1);
  const isAnilistSource = input.source === 'anilist' || Boolean(input.anilistId) || (isAnime && input.source !== 'tmdb' && Boolean(input.id));

  const cacheKey = `${isAnime ? 'anime' : rawType}:${input.source || ''}:${input.id || ''}:${input.tmdbId || ''}:${input.malId || ''}:${input.imdbId || ''}:${originalInputTitle.toLowerCase()}:${season}:${ep}`;

  if (ctxCache.has(cacheKey)) {
    const c = ctxCache.get(cacheKey);
    if (Date.now() - c.ts < 60 * 60 * 1000) {
      return { ...c.val, allowHighRes: Boolean(input.allowHighRes) };
    }
  }

  const ctx = {
    rawType: isAnime ? 'anime' : rawType,
    isAnime,
    isMovie,
    mediaType: isMovie ? 'movie' : (isAnime ? 'anime' : 'tv'),
    id: input.id ? String(input.id) : '',
    tmdbId: input.tmdbId ? String(input.tmdbId) : ((!isAnime || input.source === 'tmdb') && !isAnilistSource && input.id ? String(input.id) : ''),
    malId: input.malId ? String(input.malId) : '',
    imdbId: input.imdbId ? String(input.imdbId) : '',
    title: originalInputTitle,
    altTitle: input.altTitle ? String(input.altTitle) : '',
    year: input.year ? String(input.year) : '',
    origLang: input.origLang || (isAnime ? 'ja' : ''),
    season,
    ep,
    allowHighRes: Boolean(input.allowHighRes)
  };

  // If this is Anime, resolve AniList & MAL with STRICT verification
  if (isAnime && (!ctx.malId || !ctx.tmdbId || !ctx.imdbId || !ctx.altTitle)) {
    let matchedMedia = null;

    if (isAnilistSource && ctx.id) {
      // Input ID is known to be an AniList ID
      const anilistResp = await fetchJsonSafe('https://graphql.anilist.co', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({
          query: `query($id:Int){Media(id:$id,type:ANIME){id idMal format countryOfOrigin seasonYear title{romaji english native}}}`,
          variables: { id: parseInt(ctx.id, 10) || 0 }
        })
      }, 5000);
      matchedMedia = anilistResp?.data?.Media || null;
    } else if (originalInputTitle) {
      // Input ID came from TMDB or search -> DO NOT pass TMDB ID into Media(id: $id)!
      // Search AniList by title and verify match >= 75%
      const searchResp = await fetchJsonSafe('https://graphql.anilist.co', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({
          query: `query($s:String){Page(page:1,perPage:6){media(search:$s,type:ANIME){id idMal format countryOfOrigin seasonYear title{romaji english native}}}}`,
          variables: { s: originalInputTitle }
        })
      }, 5000);
      const candidates = searchResp?.data?.Page?.media || [];
      let bestItem = null;
      let bestScore = 0;
      for (const item of candidates) {
        const sEng = scoreTitleMatch(item.title?.english, originalInputTitle);
        const sRom = scoreTitleMatch(item.title?.romaji, originalInputTitle);
        const maxS = Math.max(sEng, sRom);
        if (maxS > bestScore) {
          bestScore = maxS;
          bestItem = item;
        }
      }
      if (bestScore >= 75) {
        matchedMedia = bestItem;
      }
    }

    if (matchedMedia) {
      if (matchedMedia.idMal && !ctx.malId) ctx.malId = String(matchedMedia.idMal);
      if (matchedMedia.format === 'MOVIE') ctx.isAnimeMovie = true;
      if (!ctx.altTitle) ctx.altTitle = matchedMedia.title?.romaji || matchedMedia.title?.native || '';
      if (!ctx.year && matchedMedia.seasonYear) ctx.year = String(matchedMedia.seasonYear);
      const co = String(matchedMedia.countryOfOrigin || '').toUpperCase();
      if (co === 'KR') ctx.origLang = 'ko';
      else if (co === 'CN' || co === 'TW') ctx.origLang = 'zh';
      else if (!ctx.origLang) ctx.origLang = 'ja';

      // Query ARM mapping using the verified AniList ID
      if (matchedMedia.id && (!ctx.tmdbId || !ctx.imdbId || !ctx.malId)) {
        const armData = await fetchJsonSafe(`https://arm.haglund.dev/api/v2/ids?source=anilist&id=${encodeURIComponent(matchedMedia.id)}`, {}, 4500);
        if (armData) {
          if (!ctx.malId && armData.myanimelist) ctx.malId = String(armData.myanimelist);
          if (!ctx.tmdbId && armData.themoviedb) ctx.tmdbId = String(armData.themoviedb);
          if (!ctx.imdbId && armData.imdb) ctx.imdbId = String(armData.imdb);
        }
      }
    }
  }

  if (ctx.malId && (!ctx.imdbId || !ctx.tmdbId)) {
    const armMal = await fetchJsonSafe(`https://arm.haglund.dev/api/v2/ids?source=myanimelist&id=${encodeURIComponent(ctx.malId)}`, {}, 4500);
    if (armMal) {
      if (!ctx.tmdbId && armMal.themoviedb) ctx.tmdbId = String(armMal.themoviedb);
      if (!ctx.imdbId && armMal.imdb) ctx.imdbId = String(armMal.imdb);
    }
  }

  if (isAnime && !ctx.tmdbId && (ctx.title || ctx.altTitle)) {
    const q = ctx.title || ctx.altTitle;
    const tSearchType = ctx.isAnimeMovie ? 'movie' : 'tv';
    const sRes = await fetchJsonSafe(`${TMDB_BASE}/search/${tSearchType}?api_key=${TMDB_KEY}&query=${encodeURIComponent(q)}`, {}, 4000);
    if (sRes && sRes.results && sRes.results.length > 0) {
      const animeMatches = sRes.results.filter(r => r.original_language === 'ja' || (r.genre_ids && r.genre_ids.includes(16)));
      const pool = animeMatches.length > 0 ? animeMatches : sRes.results;
      const best = pool
        .map(r => ({
          r,
          score: Math.max(
            scoreTitleMatch(r.name || r.title, q),
            scoreTitleMatch(r.original_name || r.original_title, q),
            ctx.altTitle ? scoreTitleMatch(r.name || r.title, ctx.altTitle) : 0,
            ctx.altTitle ? scoreTitleMatch(r.original_name || r.original_title, ctx.altTitle) : 0
          )
        }))
        .sort((a, b) => b.score - a.score)
        .find(x => x.score >= 70)?.r || null;
      if (best) {
        ctx.tmdbId = String(best.id);
        if (!ctx.altTitle && (best.original_name || best.original_title)) ctx.altTitle = best.original_name || best.original_title;
        if (!ctx.year && (best.first_air_date || best.release_date)) ctx.year = String(best.first_air_date || best.release_date).slice(0, 4);
      }
    }
  }

  const needSyncTmdb = ctx.tmdbId && (
    !ctx.title || !ctx.year || !ctx.origLang ||
    (!ctx.imdbId && !opts.deferImdb) ||
    (isAnime && !isMovie && !ctx.isAnimeMovie && season === 1)
  );
  const fetchAndApplyTmdb = async () => {
    const endpoint = (isMovie || ctx.isAnimeMovie) ? 'movie' : 'tv';
    const tmdb = await fetchJsonSafe(
      `https://api.themoviedb.org/3/${endpoint}/${encodeURIComponent(ctx.tmdbId)}?api_key=${TMDB_KEY}&append_to_response=external_ids`,
      {},
      5000
    );
    if (tmdb && !tmdb.status_code) {
      const tmdbTitle = tmdb.title || tmdb.name || '';
      const tmdbOriginalTitle = tmdb.original_title || tmdb.original_name || '';
      const sT = ctx.title ? scoreTitleMatch(tmdbTitle, ctx.title) : 100;
      const sOrig = ctx.title ? scoreTitleMatch(tmdbOriginalTitle, ctx.title) : 100;

      // Anti-corruption guard: if TMDB result does not match our title, discard bad ID & re-search TMDB
      if (ctx.title && Math.max(sT, sOrig) < 70) {
        const searchType = (isMovie || ctx.isAnimeMovie) ? 'movie' : 'tv';
        const sRes = await fetchJsonSafe(`https://api.themoviedb.org/3/search/${searchType}?api_key=${TMDB_KEY}&query=${encodeURIComponent(ctx.title)}`, {}, 4500);
        const bestCandidate = sRes?.results?.find(r => Math.max(scoreTitleMatch(r.title || r.name, ctx.title), scoreTitleMatch(r.original_title || r.original_name, ctx.title)) >= 70);
        if (bestCandidate) {
          ctx.tmdbId = String(bestCandidate.id);
          return fetchAndApplyTmdb();
        }
      }

      seedTmdbStaticCache(endpoint, ctx.tmdbId, tmdb);
      if (!ctx.title) ctx.title = tmdbTitle;
      if (!ctx.altTitle) ctx.altTitle = tmdbOriginalTitle;
      ctx.year = ctx.year || String((tmdb.release_date || tmdb.first_air_date || '').slice(0, 4));
      if (!isAnime && tmdb.original_language) ctx.origLang = tmdb.original_language;
      if (!ctx.imdbId && tmdb.external_ids?.imdb_id) ctx.imdbId = tmdb.external_ids.imdb_id;

      // Map AniList standalone sequel season (e.g. "Jujutsu Kaisen Season 2") to TMDB & OpenSubtitles season number
      const tLower = `${ctx.title} ${ctx.altTitle}`.toLowerCase();
      if (isAnime && !isMovie && !ctx.isAnimeMovie && season === 1) {
        const numMatch = tLower.match(/(?:season|part|cour)\s*(\d+)|\b(\d+)(?:nd|rd|th)\s+season\b|\b(ii|iii|iv|v)\s*$/i);
        const romanMap = { ii: 2, iii: 3, iv: 4, v: 5 };
        const parsedSeq = numMatch ? (romanMap[String(numMatch[3] || '').toLowerCase()] || parseInt(numMatch[1] || numMatch[2], 10) || 1) : 1;
        if (parsedSeq > 1) ctx.subSeason = parsedSeq;
        if (Array.isArray(tmdb.seasons)) {
          const regularSeasons = tmdb.seasons.filter(s => Number(s.season_number) > 0);
          if (regularSeasons.length > 1) {
            let matchedSeason = ctx.year ? regularSeasons.find(s => String(s.air_date || '').startsWith(ctx.year)) : null;
            if (!matchedSeason && parsedSeq > 1) {
              matchedSeason = regularSeasons.find(s => Number(s.season_number) === parsedSeq);
            } else if (!matchedSeason && /\bfinal\s+season\b/i.test(tLower)) {
              matchedSeason = regularSeasons[regularSeasons.length - 1];
            }
            if (matchedSeason && Number(matchedSeason.season_number) > 1) {
              ctx.season = Number(matchedSeason.season_number);
              ctx.subSeason = ctx.season;
            }
          }
        }
      }
      ctxCache.set(cacheKey, { ts: Date.now(), val: ctx });
    }
  };

  if (needSyncTmdb) {
    await fetchAndApplyTmdb();
  } else if (ctx.tmdbId && !ctx.imdbId && opts.deferImdb) {
    ctx._imdbPromise = fetchAndApplyTmdb().catch(() => {});
  }

  if (!ctx.origLang) ctx.origLang = isAnime ? 'ja' : 'en';
  ctxCache.set(cacheKey, { ts: Date.now(), val: ctx });
  if (ctxCache.size > 200) {
    const oldestCtx = ctxCache.keys().next().value;
    if (oldestCtx !== undefined) ctxCache.delete(oldestCtx);
  }
  return ctx;
}

function normalizeMediaUrl(u) {
  const raw = String(u || '').trim();
  return raw.startsWith('//') ? `https:${raw}` : raw;
}

function normMatchTokens(str) {
  return String(str || '')
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s]+/gu, ' ')
    .split(/\s+/)
    .filter(w => w.length >= 2 && !['the', 'and', 'for', 'les', 'des', 'une', 'season', 'part'].includes(w));
}

function isValidPurstreamMatch(streamUrl, ctx, purCapture) {
  if (!streamUrl) return false;
  const origIso = String(ctx?.origLang || '').toLowerCase();
  if (!ctx?.isAnime && origIso !== 'ja' && /\/animes?\//i.test(streamUrl)) return false;

  if (purCapture?.sheetMeta) {
    const sm = purCapture.sheetMeta;
    if (sm.tmdbId && ctx?.tmdbId && String(sm.tmdbId) !== String(ctx.tmdbId)) return false;
    if (sm.type) {
      const expectMovie = Boolean(ctx?.isMovie || ctx?.isAnimeMovie);
      if (expectMovie && sm.type === 'tv') return false;
      if (!expectMovie && sm.type === 'movie') return false;
    }
  }

  const idMatch = streamUrl.match(/\/(?:tv|movies?)\/(\d+)(?:-|\/|$)/i);
  if (idMatch && ctx?.tmdbId) {
    return idMatch[1] === String(ctx.tmdbId);
  }

  const chosenId = purCapture?.selectedIds?.[0];
  const chosenItem = chosenId ? purCapture?.searchById?.get(String(chosenId)) : null;
  if (chosenItem) {
    const itemType = String(chosenItem.type || '').toLowerCase();
    if (ctx?.isMovie && itemType === 'tv') return false;
    if (!ctx?.isMovie && itemType === 'movie') return false;
    const itemTokens = normMatchTokens(chosenItem.title);
    if (itemTokens.length > 0) {
      const candidates = [ctx?.title, ctx?.altTitle, ...(purCapture?.expectedTitles || [])].filter(Boolean);
      let matchedAnyCandidate = false;
      for (const cand of candidates) {
        const cTokens = normMatchTokens(cand);
        if (!cTokens.length) continue;
        const hits = cTokens.filter(t => itemTokens.includes(t)).length;
        const recall = hits / cTokens.length;
        const precision = hits / itemTokens.length;
        if (cTokens.length <= 2) {
          if (recall === 1.0 && precision >= 0.4) {
            matchedAnyCandidate = true;
            break;
          }
        } else if (recall >= 0.75 && precision >= 0.35) {
          matchedAnyCandidate = true;
          break;
        }
      }
      if (!matchedAnyCandidate && candidates.length > 0) return false;
    }
  }
  return true;
}

function subTrackToObj(url, label, lang, headers, provider = '') {
  const normUrl = normalizeMediaUrl(url);
  let cleanUrl = normUrl;
  let hid = '';
  if (headers && Object.keys(headers).length) {
    hid = registerProxyHeaders(headers);
    cleanUrl = `/api/subtitles/vtt?url=${encodeURIComponent(normUrl)}&hid=${encodeURIComponent(hid)}`;
  } else if (/\.srt(?:[?#]|$)/i.test(normUrl) || normUrl.includes('kisskh') || normUrl.includes('castle')) {
    cleanUrl = `/api/subtitles/vtt?url=${encodeURIComponent(normUrl)}`;
  }
  return { url: cleanUrl, rawUrl: normUrl, hid, label: label || lang || 'Subtitle', lang: lang || 'und', provider };
}

/**
 * 1. Megaplay / HiAnime Extractor (Original Japanese Sub + optional English Dub).
 */
async function extractMegaplayAnime(ctx) {
  if (!ctx.malId) return { streams: [], subtitles: [] };
  const origIso = String(ctx.origLang || 'ja').toLowerCase();
  const modes = origIso === 'en'
    ? [{ kind: 'dub', isOriginalAudio: true, isDub: false, label: 'Megaplay Original (EN)', audioLang: 'en' }]
    : [{ kind: 'sub', isOriginalAudio: true, isDub: false, label: `Megaplay Original (${origIso.toUpperCase()})`, audioLang: origIso }];

  const outStreams = [];
  const outSubs = [];

  await Promise.all(modes.map(async (mode) => {
    try {
      const pageUrl = `https://megaplay.buzz/stream/mal/${encodeURIComponent(ctx.malId)}/${ctx.ep}/${mode.kind}`;
      const html = await fetchTextSafe(pageUrl, { headers: { Referer: pageUrl } }, 5500);
      const dataId = html.match(/data-id=["']([^"']+)["']/)?.[1];
      if (!dataId) return;

      const srcJson = await fetchJsonSafe(`https://megaplay.buzz/stream/getSources?id=${encodeURIComponent(dataId)}`, {
        headers: { Referer: pageUrl, Origin: 'https://megaplay.buzz', 'X-Requested-With': 'XMLHttpRequest' }
      }, 5500);
      if (!srcJson) return;

      let fileUrl = srcJson.sources?.file || (Array.isArray(srcJson.sources) ? srcJson.sources[0]?.file : '');
      let tracks = srcJson.tracks || [];
      let intro = srcJson.intro || null;
      let outro = srcJson.outro || null;

      if (!fileUrl && srcJson.enc) {
        const dec = await fetchJsonSafe('https://enc-dec.app/api/dec-megaplay', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ text: srcJson.enc, agent: DEFAULT_UA })
        }, 5500);
        if (dec?.result?.file) fileUrl = dec.result.file;
        if (Array.isArray(dec?.result?.tracks) && dec.result.tracks.length) tracks = dec.result.tracks;
        if (dec?.result?.intro) intro = dec.result.intro;
        if (dec?.result?.outro) outro = dec.result.outro;
      }

      if (!fileUrl) return;
      const playHeaders = { Referer: 'https://megaplay.buzz/', Origin: 'https://megaplay.buzz' };

      if (Array.isArray(tracks)) {
        const eligible = tracks.filter(t => t.kind !== 'thumbnails' && t.file);
        const probed = await Promise.all(eligible.map(async (t) => {
          let size = 0;
          try {
            const hRes = await smartRequest(t.file, { method: 'HEAD', headers: playHeaders, timeoutMs: 3200 });
            if (hRes.status === 200) {
              size = parseInt(hRes.headers['content-length'] || '0', 10);
            }
          } catch {}
          return { track: t, size };
        }));

        // Track size comparison MUST be grouped per language so Hindi never steals "(Full Dialogue)" from English
        const maxSizeByLang = new Map();
        const countByLang = new Map();
        const langKeyOf = (lbl) => String(lbl || 'en').replace(/\s*\d+$/, '').trim().toLowerCase() || 'en';
        for (const p of probed) {
          const k = langKeyOf(p.track.label);
          countByLang.set(k, (countByLang.get(k) || 0) + 1);
          if (p.size > (maxSizeByLang.get(k) || 0)) maxSizeByLang.set(k, p.size);
        }
        probed.sort((a, b) => b.size - a.size);

        for (const { track: t, size } of probed) {
          let baseLabel = t.label || 'English';
          const lk = langKeyOf(baseLabel);
          const langMax = maxSizeByLang.get(lk) || 0;
          const langCount = countByLang.get(lk) || 1;
          let isSigns = false;
          let isFull = false;
          if (size > 0 && langMax > 10000) {
            if (size < 7000) {
              baseLabel = `${baseLabel.replace(/\s*\d+$/, '')} (Signs & Songs)`;
              isSigns = true;
            } else if (size === langMax && (langCount > 1 || size >= 15000)) {
              baseLabel = `${baseLabel.replace(/\s*\d+$/, '')} (Full Dialogue)`;
              isFull = true;
            }
          }
          const lbl = mode.isDub ? `${baseLabel} (Dub)` : baseLabel;
          const trackObj = subTrackToObj(t.file, lbl, String(t.label || 'en').slice(0, 2).toLowerCase(), playHeaders, 'Megaplay');
          trackObj.isDubTrack = Boolean(mode.isDub);
          trackObj.isSignsSongs = isSigns;
          trackObj.isFullDialogue = isFull;
          trackObj.size = size;
          outSubs.push(trackObj);
        }
      }

      outStreams.push({
        provider: 'Megaplay',
        name: mode.label,
        url: fileUrl,
        quality: 'HD',
        audioLang: mode.audioLang,
        isOriginalAudio: mode.isOriginalAudio,
        isDub: mode.isDub,
        headers: playHeaders,
        intro: intro && typeof intro.end === 'number' && intro.end > intro.start ? intro : null,
        outro: outro && typeof outro.end === 'number' && outro.end > outro.start ? outro : null
      });
    } catch {}
  }));

  const subPrimary = outSubs.filter(s => !s.isDubTrack);
  const subLangs = new Set(subPrimary.map(s => `${s.lang}:${s.label}`.toLowerCase()));
  const filteredSubs = [
    ...subPrimary,
    ...outSubs.filter(s => s.isDubTrack && !subLangs.has(`${s.lang}:${s.label.replace(/\s*\(Dub\)$/i, '')}`.toLowerCase()))
  ];
  return { streams: outStreams, subtitles: filteredSubs };
}

/**
 * Score KissKH search results with strict title matching so dramas don't get mixed up with anime,
 * Season 1 doesn't match Season 3, and Sub excludes (Dub).
 */
function pickBestKissKHItem(items, ctx) {
  if (ctx.isAnime || isAnimeFranchise(ctx.title) || isAnimeFranchise(ctx.altTitle)) return null;
  const norm = s => String(s || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  const getTokens = s => norm(s).split(/\s+/).filter(t => t.length > 1 && !/^\d+$/.test(t));
  const target = norm(ctx.title);
  const alt = norm(ctx.altTitle);
  const targetTokens = getTokens(ctx.title);
  const altTokens = getTokens(ctx.altTitle);
  const wantDub = ctx.origLang === 'en';
  let best = null;
  let bestScore = 0;

  for (const item of items) {
    const rawTitle = String(item.title || '');
    const low = rawTitle.toLowerCase();
    const isDubItem = /\(dub\)|\bdubbed\b/.test(low);
    if (isDubItem && !wantDub) continue;

    const cleanRaw = rawTitle.replace(/\((?:dub|sub|season\s*\d+|[12]\d{3})\)/gi, '');
    const itemNorm = norm(cleanRaw);
    const itemTokens = getTokens(cleanRaw);

    // CRITICAL: Ensure at least one significant anchor token exists in item
    // If target has "gundam", and item does not have "gundam", REJECT!
    const keyAnchors = targetTokens.filter(t => t.length >= 4);
    if (keyAnchors.length > 0 && !keyAnchors.some(k => itemTokens.includes(k))) {
      continue;
    }

    let titleMatch = 0;
    if (itemNorm === target || (alt && itemNorm === alt)) {
      titleMatch = 150;
    } else if (target.length >= 6 && itemNorm.startsWith(target)) {
      titleMatch = 110;
    } else {
      const checkOverlap = (reqTokens) => {
        if (!reqTokens || reqTokens.length === 0) return 0;
        let hits = 0;
        for (const t of reqTokens) {
          if (itemTokens.includes(t)) hits++;
        }
        const recall = hits / reqTokens.length;
        const precision = hits / (itemTokens.length || 1);
        return (recall >= 0.75 && precision >= 0.45) ? (recall * 100) : 0;
      };
      const tScore = checkOverlap(targetTokens);
      const aScore = checkOverlap(altTokens);
      titleMatch = Math.max(tScore, aScore);
    }

    // STRICT REQUIREMENT: If title didn't match closely, reject completely!
    if (titleMatch <= 0) continue;

    let score = titleMatch;
    const sMatch = low.match(/season\s*(\d+)/i);
    if (ctx.season > 1) {
      if (sMatch && parseInt(sMatch[1], 10) === ctx.season) score += 40;
      else score -= 60;
    } else {
      if (sMatch && parseInt(sMatch[1], 10) > 1) score -= 80;
      else score += 20;
    }

    if (item.episodesCount && item.episodesCount >= ctx.ep) score += 10;
    if (score > bestScore) {
      bestScore = score;
      best = item;
    }
  }
  return bestScore >= 75 ? best : null;
}

/**
 * 2. KissKH Extractor (Drakor, Asian Drama, & Non-Dub Anime + native SRT/VTT subtitles).
 */
async function extractKissKH(ctx) {
  if (ctx.isAnime || ctx.isMovie || !ctx.title || (ctx.origLang === 'en' && !ctx.isDrakor) || isAnimeFranchise(ctx.title) || isAnimeFranchise(ctx.altTitle)) return { streams: [], subtitles: [] };
  const dramaKey = `${ctx.mediaType}:${ctx.tmdbId || ctx.id || ''}:${normMatchTokens(ctx.title).join(' ')}:${ctx.season}`;
  const cachedDrama = kisskhDramaCache.get(dramaKey);
  let drama = (cachedDrama && (Date.now() - cachedDrama.ts < 30 * 60 * 1000)) ? cachedDrama.drama : null;

  if (!drama) {
    const queries = Array.from(new Set([ctx.title, ctx.title.replace(/[:\-–—].*$/, '').trim(), ctx.altTitle].filter(Boolean)));
    let picked = null;
    for (const q of queries) {
      const list = await fetchJsonSafe(`https://kisskh.ovh/api/DramaList/Search?q=${encodeURIComponent(q)}&type=0`, {
        headers: { Referer: 'https://kisskh.ovh/' }
      }, 4500);
      if (Array.isArray(list) && list.length) {
        picked = pickBestKissKHItem(list, ctx);
        if (picked) break;
      }
    }
    if (!picked?.id) return { streams: [], subtitles: [] };

    drama = await fetchJsonSafe(`https://kisskh.ovh/api/DramaList/Drama/${picked.id}?isq=false`, {
      headers: { Referer: 'https://kisskh.ovh/' }
    }, 4500);
    if (drama?.episodes?.length) {
      kisskhDramaCache.set(dramaKey, { ts: Date.now(), drama });
      if (kisskhDramaCache.size > 24) {
        const oldest = kisskhDramaCache.keys().next().value;
        if (oldest) kisskhDramaCache.delete(oldest);
      }
    }
  }
  const episodes = drama?.episodes || [];
  const epObj = episodes.find(e => Number(e.number) === ctx.ep) || episodes.find(e => Math.floor(Number(e.number)) === ctx.ep);
  if (!epObj?.id) return { streams: [], subtitles: [] };

  const epId = String(epObj.id);
  const [vidEnc, subEnc] = await Promise.all([
    fetchJsonSafe(`https://enc-dec.app/api/enc-kisskh?text=${encodeURIComponent(epId)}&type=vid`, {}, 4500),
    fetchJsonSafe(`https://enc-dec.app/api/enc-kisskh?text=${encodeURIComponent(epId)}&type=sub`, {}, 4500)
  ]);

  const streams = [];
  const subtitles = [];
  const khHeaders = { Referer: 'https://kisskh.ovh/', Origin: 'https://kisskh.ovh' };

  const epFetch = vidEnc?.result
    ? fetchJsonSafe(`https://kisskh.ovh/api/DramaList/Episode/${epId}.png?err=false&ts=&time=&kkey=${encodeURIComponent(vidEnc.result)}`, { headers: khHeaders }, 4800)
        .then(d => d?.Video ? d : fetchJsonSafe(`https://kisskh.co/api/DramaList/Episode/${epId}.png?err=false&ts=&time=&kkey=${encodeURIComponent(vidEnc.result)}`, { headers: khHeaders }, 4500))
    : Promise.resolve(null);
  const subFetch = subEnc?.result
    ? fetchJsonSafe(`https://kisskh.ovh/api/Sub/${epId}?kkey=${encodeURIComponent(subEnc.result)}`, { headers: khHeaders }, 4200)
    : Promise.resolve(null);

  const [vidData, subList] = await Promise.all([epFetch, subFetch]);

  const videoUrl = normalizeMediaUrl(vidData?.Video);
  if (videoUrl) {
    streams.push({
      provider: 'KissKH',
      name: `KissKH (${ctx.origLang.toUpperCase()})`,
      url: videoUrl,
      quality: 'HD',
      audioLang: ctx.origLang || 'ko',
      isOriginalAudio: true,
      headers: khHeaders
    });
  }

  if (Array.isArray(subList)) {
    for (const s of subList) {
      if (s.src) subtitles.push(subTrackToObj(normalizeMediaUrl(s.src), s.label || s.land, s.land || 'en', khHeaders, 'KissKH'));
    }
  }

  return { streams, subtitles };
}

let cachedOtakuNonce = { val: '', ts: 0 };

async function getOtakudesuNonce(referer) {
  if (cachedOtakuNonce.val && Date.now() - cachedOtakuNonce.ts < 10 * 60 * 1000) {
    return cachedOtakuNonce.val;
  }
  const j = await fetchJsonSafe('https://otakudesu.blog/wp-admin/admin-ajax.php', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', Referer: referer || 'https://otakudesu.blog/' },
    body: 'action=aa1208d27f29ca340c92c66d1926f13f'
  }, 4500);
  if (j?.data) {
    cachedOtakuNonce = { val: String(j.data), ts: Date.now() };
    return cachedOtakuNonce.val;
  }
  return '';
}

/**
 * 3. Otakudesu Direct MP4 Extractor (Japanese Audio + Sub Indo Hardsub).
 */
async function extractOtakudesuDirect(ctx) {
  if (!ctx.isAnime || !ctx.title) return { streams: [], subtitles: [] };
  const queries = Array.from(new Set([ctx.title, ctx.altTitle].filter(Boolean)));
  let animeUrl = '';

  for (const q of queries) {
    const html = await fetchTextSafe(`https://otakudesu.blog/?s=${encodeURIComponent(q)}&post_type=anime`, {}, 5500);
    if (!html) continue;
    const $ = cheerio.load(html);
    const candidates = [];
    $('ul.chivsrc li h2 a').each((_, el) => {
      const href = $(el).attr('href') || '';
      const txt = $(el).text().trim();
      if (href.includes('/anime/') && !/batch/i.test(txt)) {
        candidates.push({ href, txt });
      }
    });
    const targetTokens = normMatchTokens(ctx.title);
    const altTokens = normMatchTokens(ctx.altTitle);
    const validCandidates = candidates.filter(c => {
      const cTokens = normMatchTokens(c.txt);
      if (cTokens.length === 0) return false;
      const tHits = targetTokens.filter(t => cTokens.includes(t)).length;
      const aHits = altTokens.filter(t => cTokens.includes(t)).length;
      const tRatio = targetTokens.length ? tHits / targetTokens.length : 0;
      const aRatio = altTokens.length ? aHits / altTokens.length : 0;
      const tPrec = cTokens.length ? tHits / cTokens.length : 0;
      const aPrec = cTokens.length ? aHits / cTokens.length : 0;

      // Strict matching: 1 or 2 word titles must have 100% token recall
      if (targetTokens.length <= 2 && tRatio < 1.0 && (!altTokens.length || aRatio < 1.0)) {
        return false;
      }
      return (tRatio >= 0.8 && tPrec >= 0.35) || (aRatio >= 0.8 && aPrec >= 0.35);
    });
    if (validCandidates.length) {
      const wantSeason = ctx.season > 1 || /\b(?:season\s*\d+|s\d+)\b/i.test(q);
      const targetSeasonNum = ctx.season || 1;
      validCandidates.sort((a, b) => {
        const aSeasonMatch = a.txt.match(/\b(?:season\s*(\d+)|s(\d+))\b/i);
        const bSeasonMatch = b.txt.match(/\b(?:season\s*(\d+)|s(\d+))\b/i);
        const aSNum = aSeasonMatch ? parseInt(aSeasonMatch[1] || aSeasonMatch[2], 10) : 1;
        const bSNum = bSeasonMatch ? parseInt(bSeasonMatch[1] || bSeasonMatch[2], 10) : 1;

        if (wantSeason) {
          const aExact = aSNum === targetSeasonNum ? 1 : 0;
          const bExact = bSNum === targetSeasonNum ? 1 : 0;
          return bExact - aExact || a.txt.length - b.txt.length;
        } else {
          const aIsBase = aSNum === 1 ? 1 : 0;
          const bIsBase = bSNum === 1 ? 1 : 0;
          return bIsBase - aIsBase || a.txt.length - b.txt.length;
        }
      });
      animeUrl = validCandidates[0].href;
      break;
    }
  }
  if (!animeUrl) return { streams: [], subtitles: [] };

  const animeHtml = await fetchTextSafe(animeUrl, {}, 5500);
  if (!animeHtml) return { streams: [], subtitles: [] };
  const $a = cheerio.load(animeHtml);
  let epUrl = '';
  $a('.episodelist a').each((_, el) => {
    const href = $a(el).attr('href') || '';
    const txt = $a(el).text().trim();
    if (!href.includes('/episode/') || href.includes('/lengkap/')) return;
    const m = txt.match(/episode\s+(\d+)/i);
    if (m && parseInt(m[1], 10) === ctx.ep) epUrl = href;
  });
  if (!epUrl) return { streams: [], subtitles: [] };

  const epHtml = await fetchTextSafe(epUrl, {}, 5500);
  if (!epHtml) return { streams: [], subtitles: [] };
  const $e = cheerio.load(epHtml);
  const streams = [];

  // Extract Pixeldrain MP4 links
  const pdrainTasks = [];
  $e('.download a').each((_, el) => {
    const txt = $e(el).text().trim().toLowerCase();
    const href = $e(el).attr('href') || '';
    if (txt.includes('pdrain') && href.startsWith('http')) {
      const qTxt = $e(el).closest('li').find('strong').text().trim() || '720p';
      pdrainTasks.push((async () => {
        const res = await smartRequest(href, { maxBytes: 4096, timeoutMs: 4500 }).catch(() => null);
        const match = res?.url?.match(/pixeldrain\.com\/u\/([a-zA-Z0-9]+)/);
        if (match) {
          streams.push({
            provider: 'Otakudesu',
            name: `Otakudesu Pdrain (${qTxt}, Sub Indo)`,
            url: `https://pixeldrain.com/api/file/${match[1]}`,
            quality: parseQualityNum(qTxt) ? `${parseQualityNum(qTxt)}p` : '720p',
            audioLang: 'ja',
            isOriginalAudio: true,
            hasHardsubId: true,
            headers: { Referer: 'https://pixeldrain.com/' }
          });
        }
      })());
    }
  });

  // Extract moedesuhd / moedesu GoogleVideo direct MP4 via 2-step WordPress AJAX nonce
  const desuMirrors = [];
  $e('.mirrorstream a[data-content]').each((_, el) => {
    const txt = $e(el).text().trim().toLowerCase();
    const cls = $e(el).closest('ul').attr('class') || '';
    if (txt.includes('desu') && !txt.includes('yourupload')) {
      desuMirrors.push({ dc: $e(el).attr('data-content'), qNum: parseQualityNum(cls) || 480 });
    }
  });
  desuMirrors.sort((a, b) => b.qNum - a.qNum);

  const mirrorTask = (async () => {
    if (!desuMirrors.length) return;
    const nonce = await getOtakudesuNonce(epUrl);
    if (!nonce) return;
    for (const mirror of desuMirrors.slice(0, 2)) {
      let decoded;
      try { decoded = JSON.parse(Buffer.from(mirror.dc, 'base64').toString('utf8')); } catch { continue; }
      const body = new URLSearchParams({
        id: String(decoded.id),
        i: String(decoded.i),
        q: String(decoded.q),
        nonce,
        action: '2a3505c93b0035d3f455df82bf976b84'
      }).toString();
      const aj = await fetchJsonSafe('https://otakudesu.blog/wp-admin/admin-ajax.php', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded', Referer: epUrl },
        body
      }, 5000);
      if (!aj?.data) continue;
      const iframeHtml = Buffer.from(aj.data, 'base64').toString('utf8');
      const iframeSrc = iframeHtml.match(/src=["']([^"']+)["']/)?.[1];
      if (!iframeSrc) continue;
      const embedHtml = await fetchTextSafe(iframeSrc, { headers: { Referer: 'https://otakudesu.blog/' } }, 5000);
      const mp4Url = embedHtml.match(/https:\/\/[^"'\s]+googlevideo\.com\/videoplayback[^"'\s]+/)?.[0]?.replace(/&amp;/g, '&');
      if (mp4Url) {
        streams.push({
          provider: 'Otakudesu',
          name: `Otakudesu Direct (${mirror.qNum}p, Sub Indo)`,
          url: mp4Url,
          quality: `${mirror.qNum}p`,
          audioLang: 'ja',
          isOriginalAudio: true,
          hasHardsubId: true,
          headers: { Referer: iframeSrc }
        });
        break;
      }
    }
  })().catch(() => {});

  await Promise.all([...pdrainTasks, mirrorTask]);
  return { streams, subtitles: [] };
}

/**
 * Load & disk-cache a Nuvio provider script from manifest.
 */
async function loadNuvioScript(repoKey, pluginKey) {
  const key = `${repoKey}:${pluginKey}`;
  const mem = scriptMemCache.get(key);
  if (mem && Date.now() - mem.ts < 24 * 60 * 60 * 1000) return mem.code;

  ensureCacheDir();
  const cacheFile = path.join(NUVIO_CACHE_DIR, `${repoKey}_${pluginKey}.js`);
  try {
    const st = fs.statSync(cacheFile);
    if (Date.now() - st.mtimeMs < 24 * 60 * 60 * 1000) {
      const code = fs.readFileSync(cacheFile, 'utf8');
      scriptMemCache.set(key, { ts: st.mtimeMs, code });
      return code;
    }
  } catch {}

  let manifest = manifestMemCache.get(repoKey);
  if (!manifest) {
    manifest = await fetchJsonSafe(MANIFESTS[repoKey], {}, 6000);
    if (manifest) manifestMemCache.set(repoKey, manifest);
  }
  const scrapers = manifest?.scrapers || [];
  const entry = scrapers.find(s => String(s.id || s.name || '').toLowerCase() === pluginKey.toLowerCase())
    || scrapers.find(s => String(s.id || s.name || '').toLowerCase().includes(pluginKey.toLowerCase()));
  if (!entry?.filename && !entry?.url) return null;

  const baseRaw = MANIFESTS[repoKey].replace(/\/manifest\.json$/i, '/');
  const scriptUrl = entry.url ? entry.url : new URL(entry.filename, baseRaw).toString();
  const code = await fetchTextSafe(scriptUrl, {}, 6500);
  if (!code || code.length < 200) return null;

  try { fs.writeFileSync(cacheFile, code, 'utf8'); } catch {}
  scriptMemCache.set(key, { ts: Date.now(), code });
  return code;
}

/**
 * Execute a Nuvio provider inside an isolated VM with DoH fetch + Castle track interceptor.
 */
async function runSingleNuvio(repoKey, pluginKey, ctx) {
  if (!ctx.tmdbId) return { streams: [], subtitles: [] };
  const code = await loadNuvioScript(repoKey, pluginKey);
  if (!code) return { streams: [], subtitles: [] };

  const castleCapture = { tracks: null, detail: null, tmdbTitles: [] };
  const purCapture = { expectedTitles: [], searchById: new Map(), selectedIds: [], sheetMeta: null };
  const wpCapture = { pages: [], tmdbTitles: [] };
  const origJsonParse = JSON.parse;
  const wrappedJsonParse = function (text, reviver) {
    const obj = origJsonParse(text, reviver);
    if (pluginKey === 'castle' && obj && typeof obj === 'object') {
      const data = obj.data && typeof obj.data === 'object' ? obj.data : obj;
      const eps = Array.isArray(data.episodes) ? data.episodes : null;
      if (eps) {
        const matchEp = eps.find(e => Number(e.number) === ctx.ep) || eps[0];
        if (matchEp?.tracks) castleCapture.tracks = matchEp.tracks;
      }
      if (Array.isArray(data.tracks)) castleCapture.tracks = data.tracks;
      if (data.title && (data.publishTime != null || data.movieType != null || data.briefIntroduction)) {
        const pubMs = Number(data.publishTime || 0);
        const yr = pubMs > 1000000000 ? new Date(pubMs).getUTCFullYear() : 0;
        castleCapture.detail = {
          title: String(data.title),
          year: yr,
          movieType: Number(data.movieType || 0)
        };
      }
    }
    return obj;
  };

  const vidrockMasterCache = new Map();
  const cheerioCompat = { ...cheerio, load: cheerio.load, default: cheerio };
  const moduleObj = { exports: {} };
  const sandbox = {
    module: moduleObj,
    exports: moduleObj.exports,
    require: (id) => {
      if (id === 'cheerio' || id === 'cheerio-without-node-native') return cheerioCompat;
      if (id === 'crypto-js') return CryptoJS;
      if (id === 'crypto') return crypto;
      throw new Error('Blocked require: ' + id);
    },
    fetch: async (url, init = {}) => {
      const urlStr = String(url || '');
      if (pluginKey === 'vidrock' && !/^https:\/\/(?:raw\.githubusercontent\.com|api\.themoviedb\.org\/3|vidrock\.net)\//i.test(urlStr)) {
        let host = '';
        let pathKey = '';
        try {
          const uObj = new URL(urlStr);
          host = uObj.hostname.toLowerCase();
          pathKey = `${host}:${uObj.pathname.split('/').slice(0, 3).join('/')}`;
        } catch {}
        const blockedUntil = (host && deadProbeHostUntil.get(host)) || (pathKey && deadProbeHostUntil.get(pathKey)) || 0;
        if (blockedUntil && Date.now() < blockedUntil) {
          throw new Error('fast-fail dead probe host: ' + host);
        }
        const tryMs = Math.min(init && Number.isFinite(init.timeoutMs) ? init.timeoutMs : 2650, 2650);
        try {
          const resp = await cachedStaticFetch(urlStr, init, tryMs);
          if (!resp.ok) {
            if (resp.status >= 502 && pathKey) {
              deadProbeHostUntil.set(pathKey, Date.now() + 60000);
            }
            return resp;
          }
          if (host) {
            deadProbeHostUntil.delete(host);
            if (pathKey) deadProbeHostUntil.delete(pathKey);
            deadHostStrikes.delete(host);
          }
          const txt = await resp.text();
          if (txt && txt.includes('#EXTM3U')) {
            cacheRawPlaylist(urlStr, txt);
            vidrockMasterCache.set(urlStr, txt);
            if (vidrockMasterCache.size > 32) {
              const oldestVr = vidrockMasterCache.keys().next().value;
              if (oldestVr !== undefined) vidrockMasterCache.delete(oldestVr);
            }
          }
          return {
            ok: resp.ok,
            status: resp.status,
            statusText: resp.statusText || '',
            url: resp.url || urlStr,
            headers: resp.headers,
            text: async () => txt,
            json: async () => JSON.parse(txt),
            arrayBuffer: async () => Buffer.from(txt, 'utf8')
          };
        } catch (err) {
          const errMsg = String(err && err.message || '');
          const isHardDead = /ENOTFOUND|ECONNREFUSED|EAI_AGAIN|certificate/i.test(errMsg);
          const strikes = host ? ((deadHostStrikes.get(host) || 0) + 1) : 0;
          if (host) {
            deadHostStrikes.set(host, strikes);
            if (deadHostStrikes.size > 80) {
              const oldestHost = deadHostStrikes.keys().next().value;
              if (oldestHost !== undefined) deadHostStrikes.delete(oldestHost);
            }
          }
          if (isHardDead && host) {
            deadProbeHostUntil.set(host, Date.now() + 90000);
          } else if (pathKey && strikes >= 2) {
            deadProbeHostUntil.set(pathKey, Date.now() + 60000);
          }
          if (deadProbeHostUntil.size > 40) {
            const oldest = deadProbeHostUntil.keys().next().value;
            if (oldest) deadProbeHostUntil.delete(oldest);
          }
          throw err;
        }
      }
      const capMs = pluginKey === 'purstream' ? 5200 : 5500;
      const reqTimeout = init && Number.isFinite(init.timeoutMs) ? Math.min(init.timeoutMs, capMs) : capMs;
      const resp = await cachedStaticFetch(urlStr, init, reqTimeout);
      if (resp?.ok) {
        try {
          if (/api\.themoviedb\.org\/3\/(?:tv|movie)\//i.test(urlStr)) {
            const tj = await resp.json();
            if (tj && typeof tj === 'object') {
              for (const t of [tj.title, tj.name, tj.original_title, tj.original_name]) {
                if (!t) continue;
                if (pluginKey === 'purstream') purCapture.expectedTitles.push(String(t));
                else if (pluginKey === 'castle') castleCapture.tmdbTitles.push(String(t));
                else wpCapture.tmdbTitles.push(String(t));
              }
            }
          } else if (pluginKey === 'purstream') {
            if (/\/api\/v1\/search-bar\/search\//i.test(urlStr)) {
              const sj = await resp.json();
              const allItems = [
                ...(Array.isArray(sj?.data?.items?.movies?.items) ? sj.data.items.movies.items : []),
                ...(Array.isArray(sj?.data?.items?.tv?.items) ? sj.data.items.tv.items : []),
                ...(Array.isArray(sj?.data?.items?.series?.items) ? sj.data.items.series.items : [])
              ];
              for (const it of allItems) {
                if (it && it.id != null) purCapture.searchById.set(String(it.id), { id: String(it.id), type: it.type || '', title: it.title || '' });
              }
            } else if (/\/api\/v1\/media\/(\d+)\/sheet/i.test(urlStr)) {
              const sh = await resp.json();
              const itemObj = sh?.data?.items;
              if (itemObj && typeof itemObj === 'object' && !Array.isArray(itemObj)) {
                purCapture.sheetMeta = {
                  id: itemObj.id != null ? String(itemObj.id) : '',
                  tmdbId: itemObj.tmdbId != null ? String(itemObj.tmdbId) : '',
                  type: String(itemObj.type || '').toLowerCase(),
                  title: String(itemObj.title || '')
                };
              }
            } else {
              const sm = String(urlStr).match(/\/api\/v1\/stream\/(\d+)\//i);
              if (sm) purCapture.selectedIds.push(sm[1]);
            }
          } else if ((pluginKey === '4khdhub' || pluginKey === 'uhdmovies' || pluginKey === 'moviesdrive') && !/(?:domains\.json|[?&]s=|search\.php\?|hubcloud|greenmotors|mdrive\.lol|naukriadda)/i.test(urlStr)) {
            const html = await resp.text();
            if (html && /<html|<title|<h1/i.test(html)) {
              const tMatch = html.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
              const h1Match = html.match(/<h1[^>]*>([\s\S]*?)<\/h1>/i);
              const cleanTxt = (rawHtml) => String(rawHtml || '').replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim();
              wpCapture.pages.push({
                url: urlStr,
                title: cleanTxt(h1Match?.[1] || tMatch?.[1] || '')
              });
            }
          }
        } catch {}
      }
      return resp;
    },
    URL,
    URLSearchParams,
    Buffer,
    TextEncoder,
    TextDecoder,
    atob: (s) => Buffer.from(String(s), 'base64').toString('binary'),
    btoa: (s) => Buffer.from(String(s), 'binary').toString('base64'),
    JSON: { parse: wrappedJsonParse, stringify: JSON.stringify },
    console: { log: () => {}, warn: () => {}, error: () => {} },
    setTimeout,
    clearTimeout
  };
  sandbox.global = sandbox;
  sandbox.window = sandbox;

  const mod = new vm.Script(code, { filename: `${repoKey}_${pluginKey}.js` });
  mod.runInContext(vm.createContext(sandbox), { timeout: 5000 });
  const exported = (typeof moduleObj.exports?.getStreams === 'function') ? moduleObj.exports : sandbox.exports;
  if (typeof exported?.getStreams !== 'function') return { streams: [], subtitles: [] };

  const rawPromise = Promise.resolve(exported.getStreams(
    ctx.tmdbId,
    (ctx.isMovie || ctx.isAnimeMovie) ? 'movie' : 'tv',
    (ctx.isMovie || ctx.isAnimeMovie) ? null : ctx.season,
    (ctx.isMovie || ctx.isAnimeMovie) ? null : ctx.ep
  ));
  let nuvioTimer;
  const raw = await Promise.race([
    rawPromise,
    new Promise((_, rej) => { nuvioTimer = setTimeout(() => rej(new Error('getStreams timeout')), 7500); })
  ]).finally(() => clearTimeout(nuvioTimer));
  if (!Array.isArray(raw)) return { streams: [], subtitles: [] };

  const targetYear = (ctx.year && /^\d{4}$/.test(String(ctx.year))) ? parseInt(ctx.year, 10) : 0;
  const expectTitles = [ctx.title, ctx.altTitle, ...(castleCapture.tmdbTitles || []), ...(wpCapture.tmdbTitles || []), ...(purCapture.expectedTitles || [])]
    .map(t => String(t || '').trim())
    .filter(Boolean);
  const stripReleaseNoise = (rawTxt) => String(rawTxt || '')
    .replace(/\b(?:2160|1080|720|540|480|360)p\b/gi, ' ')
    .replace(/\b(?:4k|uhd|fhd|hd|imax|bluray|blu-ray|bdrip|brrip|web-dl|webdl|webrip|hdrip|hdr10?\+?|dv|dovi|hevc|x264|x265|avc|h\.?264|h\.?265|10bit|esubs?|msubs?|dual\s*audio|multi\s*audio|hindi|english|korean|japanese|tamil|telugu|french|download|full\s*movie|watch\s*online)\b/gi, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  const matchesAnyExpectedTitle = (candTitle) => {
    const cleaned = stripReleaseNoise(candTitle);
    if (!cleaned || expectTitles.length === 0) return true;
    return expectTitles.some(et => {
      if (scoreTitleMatch(cleaned, et) >= 65) return true;
      const eToks = normMatchTokens(et);
      const cToks = normMatchTokens(cleaned);
      if (!eToks.length || !cToks.length) return false;
      const cInst = extractInstallmentTokens(cleaned);
      const eInst = extractInstallmentTokens(et);
      if ((cInst || eInst) && cInst !== eInst) return false;
      const hits = eToks.filter(t => cToks.includes(t)).length;
      return hits === eToks.length;
    });
  };

  if (pluginKey === 'castle' && castleCapture.detail) {
    const cd = castleCapture.detail;
    if (cd.title && !matchesAnyExpectedTitle(cd.title)) return { streams: [], subtitles: [] };
    if (ctx.isMovie && targetYear > 0 && cd.year >= 1920 && Math.abs(cd.year - targetYear) > 1) {
      return { streams: [], subtitles: [] };
    }
  }

  if ((pluginKey === '4khdhub' || pluginKey === 'uhdmovies' || pluginKey === 'moviesdrive') && wpCapture.pages.length > 0) {
    const detailPages = wpCapture.pages.filter(p => p && p.url);
    if (detailPages.length > 0) {
      const anyPageValid = detailPages.some(pg => {
        const slugPart = (() => {
          try { return decodeURIComponent(new URL(pg.url).pathname).replace(/[-_/]+/g, ' '); } catch { return ''; }
        })();
        const combined = `${pg.title || ''} ${slugPart}`;
        if (!matchesAnyExpectedTitle(combined)) return false;
        if ((ctx.isMovie || ctx.season === 1) && targetYear > 0) {
          const yrs = (combined.replace(/\b(?:2160|1080|720|540|480)p?\b/gi, '').match(/\b(19\d{2}|20\d{2})\b/g) || []).map(Number);
          if (yrs.length > 0 && !yrs.some(y => Math.abs(y - targetYear) <= 1)) return false;
        }
        if (!ctx.isMovie && !ctx.isAnimeMovie && ctx.season > 0) {
          const hasMultiRange = /\b(?:season|s)\s*0?1\s*[-–to]+\s*0?[2-9]|\ball\s*seasons?\b|\bcomplete\s*series\b/i.test(combined);
          if (!hasMultiRange) {
            const singleSeasons = Array.from(combined.matchAll(/\bseason[\s._-]*(\d+)\b/gi)).map(m => parseInt(m[1], 10));
            if (singleSeasons.length > 0 && !singleSeasons.includes(ctx.season)) return false;
          }
        }
        return true;
      });
      if (!anyPageValid) return { streams: [], subtitles: [] };
    }
  }

  const outStreams = [];
  const outSubs = [];

  for (const s of raw) {
    const streamUrl = normalizeMediaUrl(s?.url);
    if (!streamUrl || JUNK_URL_RE.test(streamUrl) || DUB_URL_RE.test(streamUrl)) continue;
    const labelStr = `${s.name || ''} ${s.title || ''}`;
    if (!ctx.isAnime && (ctx.isMovie || ctx.season === 1) && targetYear > 0) {
      const foundYears = (labelStr.replace(/\b(?:1080|2160|480|720)p?\b/gi, '').match(/\b(19\d{2}|20\d{2})\b/g) || []).map(Number);
      if (foundYears.length > 0 && !foundYears.some(y => Math.abs(y - targetYear) <= 1)) continue;
    }
    let isOriginalAudio = false;
    let wrongDefaultAudio = false;
    let isDub = false;
    let needsPmtAudioCheck = false;
    let audioLang = ctx.origLang || 'en';
    let cleanName = s.name || pluginKey;

    const origIso = String(ctx.origLang || 'en').toLowerCase();
    const stripEmoji = (txt) => String(txt || '').replace(/[\u{1F1E6}-\u{1F1FF}\u{1F300}-\u{1FAFF}\u2600-\u27BF]/gu, '').replace(/\s{2,}/g, ' ').trim();

    if (pluginKey === 'vidrock') {
      cleanName = stripEmoji(s.name) || 'VidRock';
      const hasBadDub = hasForeignDubTag(labelStr, origIso);
      const isProbeableServer = /\[\s*(?:orion|nova|atlas|astra)\s*\]/i.test(cleanName);
      if (hasBadDub) {
        isOriginalAudio = false;
        wrongDefaultAudio = true;
        isDub = true;
        audioLang = origIso === 'en' ? 'foreign' : 'en';
      } else if (!origIso || origIso === 'en') {
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = 'en';
      } else if (isProbeableServer) {
        // Orion/Nova often carry Original Audio inside TS PMT (e.g. kor/spa) on non-EN titles; prove via TS PMT in verifyStreamCandidate
        needsPmtAudioCheck = true;
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso;
      } else if (langMatches(labelStr, origIso, false) && !/\benglish\b/i.test(labelStr)) {
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso;
      } else {
        isOriginalAudio = false;
        wrongDefaultAudio = true;
        isDub = true;
        audioLang = 'en';
        cleanName = `${cleanName} [EN Dub]`;
      }
    } else if (pluginKey === 'purstream') {
      if (!isValidPurstreamMatch(streamUrl, ctx, purCapture)) continue;
      const isVfOnly = /\b(?:vf|vff|vfq)\b|french\s*only/i.test(labelStr) && origIso !== 'fr';
      const isEngDub = ENG_DUB_RE.test(labelStr) && origIso !== 'en';
      isOriginalAudio = !(isVfOnly || isEngDub);
      wrongDefaultAudio = isVfOnly || isEngDub;
      isDub = isVfOnly || isEngDub;
      audioLang = isVfOnly ? 'fr' : (isEngDub ? 'en' : (origIso || 'en'));
      cleanName = stripEmoji(s.name) || 'Purstream';
    } else if (pluginKey === 'reanime' || pluginKey === 'kurage') {
      const epPrefix = String(s.title || '').replace(/\s*-\s*Episode\s*\d+.*$/i, '').trim();
      if (epPrefix && !/^(?:reanime|kurage|sub|dub|hd)/i.test(epPrefix) && !matchesAnyExpectedTitle(epPrefix)) continue;
      if (pluginKey === 'reanime') {
        const isSubVo = /\[sub\]|\bsub\b|\bvo\b|\bvost|\boriginal\b/i.test(labelStr);
        const isDubTag = (/\[dub\]|\bdubbed\b|\bvf\b|english\s*dub|\ben\s*dub/i.test(labelStr) && !isSubVo && origIso !== 'en') || (HINDI_FIRST_RE.test(labelStr) && origIso !== 'hi');
        if (isDubTag) {
          isOriginalAudio = false;
          wrongDefaultAudio = true;
          isDub = true;
          audioLang = 'en';
        } else {
          isOriginalAudio = true;
          wrongDefaultAudio = false;
          isDub = false;
          audioLang = origIso || 'ja';
        }
        cleanName = stripEmoji(s.name) || 'Reanime';
      } else {
        const isDubTag = /\[dub\]|\bdubbed\b|english\s*dub|\ben\s*dub\b/i.test(labelStr) && origIso !== 'en';
        if (isDubTag) {
          isOriginalAudio = false;
          wrongDefaultAudio = true;
          isDub = true;
          audioLang = 'en';
          cleanName = `${stripEmoji(s.name) || pluginKey} [EN Dub]`;
        } else {
          isOriginalAudio = true;
          wrongDefaultAudio = false;
          isDub = false;
          audioLang = origIso || 'ja';
          cleanName = stripEmoji(s.name) || 'Kurage';
        }
      }
    } else if (pluginKey === '4khdhub' || pluginKey === 'moviesdrive') {
      const hasHindiTag = HINDI_FIRST_RE.test(labelStr);
      const hasDualTag = DUAL_AUDIO_RE.test(labelStr);
      const isBadAudio = hasForeignDubTag(labelStr, origIso) || (hasDualTag && origIso !== 'hi');
      const baseProvName = pluginKey === 'moviesdrive' ? 'MoviesDrive' : '4KHDHub';
      if (isBadAudio) {
        isOriginalAudio = false;
        wrongDefaultAudio = true;
        isDub = true;
        audioLang = hasHindiTag ? 'hi' : (origIso !== 'en' && /\benglish\b/i.test(labelStr) ? 'en' : 'multi/dub');
        cleanName = `${stripEmoji(s.name) || baseProvName} [${hasHindiTag || hasDualTag ? 'Hindi/Dual' : 'Dub'}]`;
      } else {
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso || 'en';
        cleanName = stripEmoji(s.name) || baseProvName;
      }
    } else if (pluginKey === 'castle') {
      const allTags = Array.from(String(s.name || '').matchAll(/\[([^\]]+)\]/g)).map(m => m[1].trim()).filter(Boolean);
      const langTag = allTags.find(t => !/^(?:2160p|4k|1080p|720p|480p|360p|hd|fhd|sd|auto|cam|ts|sub)$/i.test(t)) || '';
      const tag = langTag;
      if (tag && tag.toLowerCase() !== 'shared') {
        if (/^(?:ost|vo|vost|original)$/i.test(tag) || langMatches(tag, origIso, true)) {
          isOriginalAudio = true;
          wrongDefaultAudio = false;
          isDub = false;
          audioLang = origIso || 'en';
        } else {
          isOriginalAudio = false;
          wrongDefaultAudio = true;
          isDub = true;
          audioLang = tag;
        }
      } else if (tag.toLowerCase() === 'shared') {
        // Shared streams frequently bundle multiple in-band AAC PIDs (eng/hin/kor/etc.) without #EXT-X-MEDIA; verify TS PMT!
        needsPmtAudioCheck = true;
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso || 'en';
      } else if (Array.isArray(castleCapture.tracks) && castleCapture.tracks.length) {
        const defTrack = castleCapture.tracks.find(t => t.isDefault) || castleCapture.tracks[0];
        const defName = defTrack?.languageName || defTrack?.abbreviate || 'Hindi';
        if (langMatches(defName, origIso, true)) {
          isOriginalAudio = true;
          wrongDefaultAudio = false;
          isDub = false;
          audioLang = origIso || 'en';
        } else {
          isOriginalAudio = false;
          wrongDefaultAudio = true;
          isDub = true;
          audioLang = defName;
        }
      } else {
        needsPmtAudioCheck = true;
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso || 'en';
      }
    } else if (pluginKey === 'kurage' || pluginKey === 'anizone' || pluginKey === 'animepahe' || pluginKey === 'hianime' || pluginKey === 'allanime') {
      const isDubTag = /\[dub\]|\bdubbed\b|english\s*dub|\ben\s*dub\b/i.test(labelStr) && origIso !== 'en';
      if (isDubTag) {
        isOriginalAudio = false;
        wrongDefaultAudio = true;
        isDub = true;
        audioLang = 'en';
        cleanName = `${stripEmoji(s.name) || pluginKey} [EN Dub]`;
      } else {
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso || 'ja';
        cleanName = stripEmoji(s.name) || (pluginKey === 'kurage' ? 'Kurage' : pluginKey);
      }
    } else {
      // General scraper fallback: prefer original audio unless explicitly tagged foreign dub
      const isDubTag = hasForeignDubTag(labelStr, origIso);
      if (isDubTag) {
        isOriginalAudio = false;
        wrongDefaultAudio = true;
        isDub = true;
        audioLang = 'dub';
        cleanName = `${stripEmoji(s.name) || pluginKey} [Dub]`;
      } else {
        isOriginalAudio = true;
        wrongDefaultAudio = false;
        isDub = false;
        audioLang = origIso || 'en';
        cleanName = stripEmoji(s.name) || pluginKey;
      }
    }

    const provNameMap = {
      '4khdhub': '4KHDHub',
      'moviesdrive': 'MoviesDrive',
      'reanime': 'Reanime',
      'vidrock': 'VidRock',
      'purstream': 'Purstream',
      'vidlink': 'Vidlink',
      'vidsrc': 'VidSrc',
      'videasy': 'VidEasy',
      'kurage': 'Kurage',
      'anizone': 'AniZone',
      'animepahe': 'AnimePahe',
      'hianime': 'HiAnime',
      'allanime': 'AllAnime',
      'onlykdrama': 'OnlyKDrama',
      'castle': 'Castle',
      'streamflix': 'Streamflix',
      'uhdmovies': 'UHDMovies',
      'dahmermovies': 'DahmerMovies'
    };
    const provLabel = provNameMap[pluginKey] || (pluginKey.charAt(0).toUpperCase() + pluginKey.slice(1));
    if (Array.isArray(s.subtitles)) {
      for (const sub of s.subtitles) {
        if (sub?.url) outSubs.push(subTrackToObj(sub.url, sub.name || sub.language, sub.language || 'en', sub.headers || s.headers, provLabel));
      }
    }

    const fallbackQNum = parseQualityNum(`${s._rawQuality || ''} ${labelStr}`);
    outStreams.push({
      provider: provLabel,
      name: cleanName,
      url: streamUrl,
      quality: s.quality || (fallbackQNum ? `${fallbackQNum}p` : 'HD'),
      size: s.size || '',
      audioLang,
      isOriginalAudio,
      wrongDefaultAudio,
      isDub,
      needsPmtAudioCheck,
      prefetchedMaster: pluginKey === 'vidrock' ? (vidrockMasterCache.get(streamUrl) || '') : '',
      codecWarning: AC3_CODEC_RE.test(labelStr) && /\.mkv/i.test(streamUrl) ? 'mkv-ac3' : null,
      headers: s.headers || {}
    });
  }

  return { streams: outStreams, subtitles: outSubs };
}

/**
 * 5. Torrentio P2P Backup Extractor (routed through `/api/torrent/stream` WebTorrent engine).
 */
async function extractTorrentio(ctx) {
  if (ctx._imdbPromise) await ctx._imdbPromise.catch(() => {});
  if (!ctx.imdbId) return { streams: [], subtitles: [] };
  const treatAsMovie = ctx.isMovie || ctx.isAnimeMovie;
  const tType = treatAsMovie ? 'movie' : 'series';
  const epSlug = treatAsMovie ? ctx.imdbId : `${ctx.imdbId}:${ctx.season}:${ctx.ep}`;
  const data = await fetchJsonSafe(`https://torrentio.strem.fun/sort=seeders/stream/${tType}/${epSlug}.json`, {}, 5500);
  const raw = data?.streams;
  if (!Array.isArray(raw)) return { streams: [], subtitles: [] };

  const scored = [];
  for (const s of raw) {
    if (!s?.infoHash) continue;
    const title = String(s.title || '');
    if (/\.(?:avi|wmv|flv|ts|m2ts)\b/i.test(title)) continue;
    if (Array.isArray(s.sources) && s.sources.length) {
      registerTorrentTrackers(s.infoHash, s.sources);
    }
    const seeds = parseInt(title.match(/👤\s*(\d+)/)?.[1] || '0', 10);
    if (seeds < 20) continue; // Prune dead / low-seed P2P torrents
    const q = parseQualityNum(`${s.name || ''} ${title}`);
    if (q > 1080 || /\b(2160p|4k)\b/i.test(title)) continue; // Cap resolution at 1080p
    const isMp4 = /\.mp4\b/i.test(title);
    const sizeMatch = title.match(/💾\s*([\d.]+)\s*(GB|MB)/i);
    const sizeGb = sizeMatch ? (sizeMatch[2].toUpperCase() === 'GB' ? parseFloat(sizeMatch[1]) : parseFloat(sizeMatch[1]) / 1024) : 2;
    if (sizeGb > 12) continue; // Avoid massive remux stalls while allowing clean 1080p encodes
    const isDv = /\b(?:dv|dovi|dolby\.?vision|hdr10\+)\b/i.test(title);
    if (isDv) continue; // Dolby Vision fails/blacks out on Desktop Chromium
    const isUnsupportedDesktopAudio = AC3_CODEC_RE.test(title);
    if (isUnsupportedDesktopAudio && /\b(?:dts|truehd|atmos)\b/i.test(title)) continue; // Hard prune DTS/TrueHD/Atmos
    if (isUnsupportedDesktopAudio && !isMp4) continue; // Prune unplayable MKV+AC3/EAC3 on desktop chromium

    const origIso = String(ctx.origLang || '').toLowerCase();
    const isDualAudio = DUAL_AUDIO_RE.test(title) && origIso !== 'hi';
    const isForeignDub = hasForeignDubTag(title, origIso) ||
      isDualAudio ||
      (FOREIGN_TORRENT_RE.test(title) && origIso && (!['es', 'fr', 'it', 'de', 'ru', 'pl', 'pt', 'tr'].includes(origIso) || !langMatches(title, origIso, false)));
    const isH264 = /\b(x264|h\.?264|avc|yts|yify)\b/i.test(title);
    const isHevc = /\b(x265|h\.?265|hevc|10bit|hi10p)\b/i.test(title);
    const isAv1 = /\bav1\b/i.test(title);
    if (isAv1) continue; // AV1 10-bit/container playback is unreliable over HTTP range in Electron
    const isDesktopNativeVideo = !isHevc && !isUnsupportedDesktopAudio;
    const mp4Bonus = (isMp4 && seeds >= 10) ? 750 : (isMp4 ? 320 : 0);
    const h264Bonus = isH264 ? 420 : 0;
    const hevcPenalty = isHevc ? -750 : 0;
    const audioPenalty = isUnsupportedDesktopAudio ? -1100 : 0;
    const packPenalty = (typeof s.fileIdx === 'number' && s.fileIdx > 60) ? -180 : 0;
    const lowSeedPenalty = seeds < 15 ? -380 : 0;
    const sizePenalty = sizeGb > 8 ? -220 : 0;
    const score = lowSeedPenalty + mp4Bonus + h264Bonus + hevcPenalty + audioPenalty + packPenalty + sizePenalty + (isForeignDub ? -550 : 200) + Math.min(q, 1080) + Math.min(seeds, 500);
    const dn = `${ctx.title || 'video'}.${ctx.season || 1}x${ctx.ep || 1}`;
    const qParams = new URLSearchParams({
      hash: s.infoHash,
      ep: String(ctx.ep || 1),
      dn
    });
    if (typeof s.fileIdx === 'number') qParams.set('idx', String(s.fileIdx));

    scored.push({
      score,
      compatDesktop: isDesktopNativeVideo,
      compatAudio: !isUnsupportedDesktopAudio,
      stream: {
        provider: 'Torrentio P2P',
        name: `WebTorrent ${q ? q + 'p' : 'HD'} (${seeds} seeds${isMp4 ? ', MP4' : ''}${isForeignDub ? ', Multi/Dub' : ''})`,
        url: `/api/torrent/stream?${qParams.toString()}`,
        quality: q ? `${q}p` : '1080p',
        size: sizeMatch ? `${sizeMatch[1]} ${sizeMatch[2]}` : '',
        kind: 'p2p',
        isP2P: true,
        seeds,
        audioLang: isForeignDub ? 'multi' : (ctx.origLang || 'en'),
        isOriginalAudio: !isForeignDub,
        wrongDefaultAudio: isForeignDub,
        isDub: isForeignDub,
        verified: true
      }
    });
  }

  const cleanOrigCompat = scored.filter(x => x.stream && !x.stream.wrongDefaultAudio && !x.stream.isDub && x.compatDesktop);
  const cleanOrigAudioOk = cleanOrigCompat.length ? cleanOrigCompat : scored.filter(x => x.stream && !x.stream.wrongDefaultAudio && !x.stream.isDub && x.compatAudio);
  const cleanOrig = cleanOrigAudioOk.length ? cleanOrigAudioOk : scored.filter(x => x.stream && !x.stream.wrongDefaultAudio && !x.stream.isDub);
  const poolToSort = cleanOrig.length ? cleanOrig : scored;
  poolToSort.sort((a, b) => b.score - a.score);
  return { streams: poolToSort.slice(0, 5).map(x => x.stream), subtitles: [] };
}

const ISO_639_2_TO_1 = {
  eng: 'en', jpn: 'ja', kor: 'ko', hin: 'hi', fre: 'fr', fra: 'fr',
  spa: 'es', ger: 'de', deu: 'de', ita: 'it', por: 'pt', rus: 'ru',
  chi: 'zh', zho: 'zh', tha: 'th', vie: 'vi', ind: 'id', may: 'ms',
  msa: 'ms', tur: 'tr', ara: 'ar', pol: 'pl', ukr: 'uk', dut: 'nl', nld: 'nl'
};

function readEbmlVint(buf, offset, keepMarker = false) {
  if (!buf || offset >= buf.length) return null;
  const first = buf[offset];
  if (first === 0) return null;
  let len = 1;
  let mask = 0x80;
  while (len <= 8 && (first & mask) === 0) {
    mask >>= 1;
    len++;
  }
  if (len > 8 || offset + len > buf.length) return null;
  let val = keepMarker ? first : (first & (mask - 1));
  for (let i = 1; i < len; i++) {
    val = (val * 256) + buf[offset + i];
  }
  return { val, len };
}

/**
 * Inspect the Matroska EBML Tracks header inside the initial byte chunk to detect
 * Chromium-incompatible audio codecs (AC3/EAC3/DTS) and Track 1 language.
 */
function inspectMkvAudio(buf) {
  if (!buf || buf.length < 32) return null;
  const tracksSig = Buffer.from([0x16, 0x54, 0xAE, 0x6B]);
  const tracksIdx = buf.indexOf(tracksSig);
  if (tracksIdx < 0) return null;
  const tracksSize = readEbmlVint(buf, tracksIdx + 4, false);
  if (!tracksSize) return null;

  let pos = tracksIdx + 4 + tracksSize.len;
  const tracksEnd = Math.min(buf.length, pos + (tracksSize.val > 0 && tracksSize.val < 0x1000000 ? tracksSize.val : 16384));
  const audioTracks = [];

  while (pos < tracksEnd) {
    const id = readEbmlVint(buf, pos, true);
    if (!id) break;
    pos += id.len;
    const sz = readEbmlVint(buf, pos, false);
    if (!sz) break;
    pos += sz.len;
    const entryEnd = Math.min(tracksEnd, pos + sz.val);

    if (id.val === 0xAE) {
      let cPos = pos;
      let trackType = 0;
      let flagDefault = true;
      let codec = '';
      let lang = '';
      let bcp47 = '';
      let name = '';

      while (cPos < entryEnd) {
        const cId = readEbmlVint(buf, cPos, true);
        if (!cId) break;
        cPos += cId.len;
        const cSz = readEbmlVint(buf, cPos, false);
        if (!cSz) break;
        cPos += cSz.len;
        const cEnd = Math.min(entryEnd, cPos + cSz.val);

        if (cId.val === 0x83 && cPos < cEnd) trackType = buf[cPos];
        else if (cId.val === 0x88 && cPos < cEnd) flagDefault = buf[cPos] !== 0;
        else if (cId.val === 0x86) codec = buf.toString('ascii', cPos, cEnd).replace(/\0+$/g, '').trim();
        else if (cId.val === 0x22B59C) lang = buf.toString('ascii', cPos, cEnd).replace(/\0+$/g, '').trim().toLowerCase();
        else if (cId.val === 0x22B59D) bcp47 = buf.toString('ascii', cPos, cEnd).replace(/\0+$/g, '').trim().toLowerCase();
        else if (cId.val === 0x536E) name = buf.toString('utf8', cPos, cEnd).replace(/\0+$/g, '').trim();

        cPos += cSz.val;
      }

      if (trackType === 2) {
        const iso1 = bcp47.split('-')[0] || ISO_639_2_TO_1[lang] || lang;
        audioTracks.push({ flagDefault, codec, lang, bcp47, iso1, name });
      }
    }
    pos += sz.val;
  }

  return audioTracks.length ? audioTracks : null;
}

/**
 * Inspect ISO BMFF (MP4/MOV) moov -> trak -> mdia boxes inside the initial chunk
 * to read audio track language tags (mdhd) and fourcc codecs (stsd).
 */
function inspectMp4Audio(buf) {
  if (!buf || buf.length < 32) return null;
  const audioTracks = [];

  const readBoxes = (start, end, fn) => {
    let p = start;
    while (p + 8 <= end) {
      let sz = buf.readUInt32BE(p);
      const typ = buf.toString('ascii', p + 4, p + 8);
      let hdr = 8;
      if (sz === 1 && p + 16 <= end) {
        sz = Number(buf.readBigUInt64BE(p + 8));
        hdr = 16;
      } else if (sz === 0) {
        sz = end - p;
      }
      if (!sz || sz < hdr) break;
      const boxEnd = Math.min(end, p + sz);
      fn(typ, p + hdr, boxEnd);
      if (p + sz <= p || p + sz > end) break;
      p += sz;
    }
  };

  readBoxes(0, buf.length, (topTyp, topStart, topEnd) => {
    if (topTyp !== 'moov') return;
    readBoxes(topStart, topEnd, (mTyp, mStart, mEnd) => {
      if (mTyp !== 'trak') return;
      let isSoun = false;
      let lang = '';
      let codec = '';
      readBoxes(mStart, mEnd, (tTyp, tStart, tEnd) => {
        if (tTyp !== 'mdia') return;
        readBoxes(tStart, tEnd, (mdTyp, mdStart, mdEnd) => {
          if (mdTyp === 'mdhd' && mdStart + 22 <= mdEnd) {
            const ver = buf[mdStart];
            const langOff = mdStart + (ver === 1 ? 32 : 20);
            if (langOff + 2 <= mdEnd) {
              const packed = buf.readUInt16BE(langOff);
              const c1 = ((packed >> 10) & 0x1f) + 0x60;
              const c2 = ((packed >> 5) & 0x1f) + 0x60;
              const c3 = (packed & 0x1f) + 0x60;
              if (c1 >= 0x61 && c1 <= 0x7a && c2 >= 0x61 && c2 <= 0x7a && c3 >= 0x61 && c3 <= 0x7a) {
                lang = String.fromCharCode(c1, c2, c3).toLowerCase();
              }
            }
          } else if (mdTyp === 'hdlr' && mdStart + 12 <= mdEnd) {
            if (buf.toString('ascii', mdStart + 8, mdStart + 12) === 'soun') isSoun = true;
          } else if (mdTyp === 'minf') {
            readBoxes(mdStart, mdEnd, (miTyp, miStart, miEnd) => {
              if (miTyp !== 'stbl') return;
              readBoxes(miStart, miEnd, (stTyp, stStart, stEnd) => {
                if (stTyp === 'stsd' && stStart + 16 <= stEnd) {
                  codec = buf.toString('ascii', stStart + 12, stStart + 16).trim();
                }
              });
            });
          }
        });
      });
      if (isSoun) {
        const iso1 = ISO_639_2_TO_1[lang] || lang;
        audioTracks.push({ flagDefault: audioTracks.length === 0, codec, lang, bcp47: '', iso1, name: '' });
      }
    });
  });

  return audioTracks.length ? audioTracks : null;
}

/**
 * Retry smartRequest with fresh Connection: close sockets when origin drops/stalls TCP sockets.
 */
async function smartRequestRetry(urlStr, opts = {}, maxTries = 2) {
  let lastErr = null;
  for (let i = 0; i < maxTries; i++) {
    try {
      const hdrs = i === 0 ? (opts.headers || {}) : { ...(opts.headers || {}), Connection: 'close' };
      return await smartRequest(urlStr, { ...opts, headers: hdrs });
    } catch (e) {
      lastErr = e;
    }
  }
  throw lastErr || new Error('smartRequestRetry failed');
}

/**
 * Probe an HTTP/HLS/MP4/MKV stream candidate to verify live playability, true resolution, and first audio track.
 */
function isCompletePlaylistResp(r) {
  if (!r || !r.body || r.body.length >= 250000) return false;
  if (r.status === 200) return true;
  const cr = String(r.headers?.['content-range'] || '');
  const m = cr.match(/bytes\s+0-(\d+)\/(\d+)/i);
  if (m) return (parseInt(m[1], 10) + 1) >= parseInt(m[2], 10);
  return false;
}

async function verifyStreamCandidate(cand, origLang = '') {
  const candUrl = normalizeMediaUrl(cand?.url);
  if (!candUrl || JUNK_URL_RE.test(candUrl) || DUB_URL_RE.test(candUrl)) return null;
  try {
    const mightBeHls = cand.kind === 'hls' || (!cand.kind && !/\.(?:mp4|mkv|avi|webm)(?:[?#]|$)/i.test(candUrl));
    let r = null;
    let rawHead = '';
    if (cand.prefetchedMaster && cand.prefetchedMaster.includes('#EXTM3U')) {
      r = { status: 200, headers: { 'content-type': 'application/vnd.apple.mpegurl' }, body: Buffer.from(cand.prefetchedMaster, 'utf8') };
      rawHead = cand.prefetchedMaster.slice(0, 4096);
    } else {
      const hdrs = { ...(cand.headers || {}), Range: mightBeHls ? 'bytes=0-262143' : 'bytes=0-131071' };
      const initTries = cand.kind === 'hls' ? 2 : 1;
      const reqMs = cand.provider === 'VidRock' ? 1900 : 2200;
      r = await smartRequestRetry(candUrl, { headers: hdrs, maxBytes: mightBeHls ? 262144 : 131072, timeoutMs: reqMs }, initTries);
      if (r.status < 200 || r.status >= 400 || !r.body || r.body.length < 32) return null;
      const ctCheck = String(r.headers['content-type'] || '').toLowerCase();
      rawHead = r.body.toString('utf8', 0, Math.min(r.body.length, 4096));
      const trimCheck = rawHead.trimStart().toLowerCase();
      if (trimCheck.startsWith('<!doctype') || trimCheck.startsWith('<html') || ctCheck.includes('text/html')) return null;
    }

    const ct = String(r.headers['content-type'] || '').toLowerCase();
    const origIso = String(origLang || '').toLowerCase();
    const resolvedCandUrl = r.url || candUrl;

    if (rawHead.includes('#EXTM3U')) {
      const headTxt = r.body.toString('utf8');
      if (isCompletePlaylistResp(r)) cacheRawPlaylist(candUrl, headTxt, resolvedCandUrl);
      let disguisedSeg = false;
      let hasCleanTs = false;
      let audioTracks = [];
      let checkPlaylistText = headTxt;
      let playlistBaseUrl = resolvedCandUrl;

      // Parse master audio & subtitle renditions + max video resolution, then probe best child playlist
      let maxResTier = '';
      let best1080Tier = '';
      let best1080ChildUrl = '';
      let best1080Pixels = 0;
      let best1080Bw = 0;
      let maxBandwidth = 0;
      const embeddedSubs = [];
      let bestChildUrl = '';
      let streamInfCount = 0;
      if (headTxt.includes('#EXT-X-STREAM-INF') || headTxt.includes('#EXT-X-MEDIA:')) {
        let bestPixels = 0;
        const lines = headTxt.split(/\r?\n/);
        for (let li = 0; li < lines.length; li++) {
          const line = lines[li];
          if (line.startsWith('#EXT-X-MEDIA:') && line.includes('TYPE=AUDIO')) {
            const nameM = line.match(/NAME="([^"]+)"/);
            const langM = line.match(/LANGUAGE="([^"]+)"/);
            const defM = /DEFAULT=YES/i.test(line);
            if (nameM || langM) audioTracks.push({ name: nameM?.[1] || langM?.[1], lang: langM?.[1] || '', isDefault: defM });
          } else if (line.startsWith('#EXT-X-MEDIA:') && line.includes('TYPE=SUBTITLES')) {
            const uriM = line.match(/URI="([^"]+)"/);
            const nameM = line.match(/NAME="([^"]+)"/);
            const langM = line.match(/LANGUAGE="([^"]+)"/);
            const forced = /FORCED=YES/i.test(line);
            if (uriM && uriM[1] && !forced) {
              try {
                const absSub = new URL(uriM[1], resolvedCandUrl).toString();
                const sLabel = nameM?.[1] || langM?.[1] || 'Subtitle';
                const sLang = langM?.[1] || 'und';
                embeddedSubs.push(subTrackToObj(absSub, sLabel, sLang, cand.headers || {}, cand.provider || 'Stream'));
              } catch {}
            }
          } else if (line.startsWith('#EXT-X-STREAM-INF:')) {
            streamInfCount++;
            const rm = line.match(/RESOLUTION=(\d+)x(\d+)/i);
            const bwM = line.match(/BANDWIDTH=(\d+)/i);
            const bw = bwM ? parseInt(bwM[1], 10) : 0;
            if (rm) {
              const w = parseInt(rm[1], 10);
              const h = parseInt(rm[2], 10);
              const pixels = w * h;
              let variantUrl = '';
              for (let nj = li + 1; nj < lines.length; nj++) {
                const nl = lines[nj].trim();
                if (nl && !nl.startsWith('#')) { variantUrl = nl; break; }
              }
              if (pixels <= (1920 * 1088) && (pixels > best1080Pixels || (pixels === best1080Pixels && bw > best1080Bw))) {
                best1080Pixels = pixels;
                best1080Bw = bw;
                best1080Tier = qualityFromDims(w, h);
                if (variantUrl) best1080ChildUrl = variantUrl;
              }
              if (pixels > bestPixels || (pixels === bestPixels && bw > maxBandwidth)) {
                bestPixels = pixels;
                maxResTier = qualityFromDims(w, h);
                if (bw > 0) maxBandwidth = bw;
                if (variantUrl) bestChildUrl = variantUrl;
              }
            } else if (!bestPixels && bw > maxBandwidth) {
              maxBandwidth = bw;
            }
          }
        }
        const effectiveResTier = maxResTier || best1080Tier;
        const firstChild = best1080ChildUrl || bestChildUrl || lines.map(l => l.trim()).find(l => l && !l.startsWith('#'));
        if (firstChild) {
          playlistBaseUrl = new URL(firstChild, resolvedCandUrl).toString();
          const fastPrefetchedMaster = Boolean(cand.prefetchedMaster && effectiveResTier && !cand.needsPmtAudioCheck);
          if (fastPrefetchedMaster) {
            const childHeaders = { ...(cand.headers || {}) };
            const cr = await startRawPlaylistFetch(playlistBaseUrl, childHeaders, 3800);
            if (!cr || cr.status === 0 || cr.status >= 400 || !cr.text.includes('#EXTM3U')) {
              return null;
            }
            checkPlaylistText = cr.text;
            playlistBaseUrl = cr.finalUrl || playlistBaseUrl;
          } else {
            const cr = await smartRequestRetry(playlistBaseUrl, { headers: { Connection: 'close', ...(cand.headers || {}) }, maxBytes: 524288, timeoutMs: 3600 }, 2).catch(() => null);
            if (!cr || cr.status >= 400 || !cr.body.toString('utf8').includes('#EXTM3U')) return null;
            checkPlaylistText = cr.body.toString('utf8');
            playlistBaseUrl = cr.url || playlistBaseUrl;
            if (isCompletePlaylistResp(cr)) cacheRawPlaylist(playlistBaseUrl, checkPlaylistText, playlistBaseUrl);
          }
        }
        maxResTier = effectiveResTier;
      }

      if (/\.(?:jpe?g|png|webp|gif|html)(?:[?#\s]|$)/i.test(checkPlaylistText)) {
        disguisedSeg = true;
      }

      // Probe first media segment for live CDN check, TS PMT audio PIDs/languages, and true SPS resolution.
      let tsInfo = null;
      const skipSegProbe = false;
      const firstSeg = checkPlaylistText.split(/\r?\n/).map(l => l.trim()).find(l => l && !l.startsWith('#'));
      if (firstSeg) {
        try {
          const segUrl = new URL(firstSeg, playlistBaseUrl).toString();
          const segMs = cand.needsPmtAudioCheck ? 2500 : (cand.provider === 'VidRock' ? 1900 : 1400);
          const segEndByte = cand.needsPmtAudioCheck ? 49152 : 98303;
          const sr = await smartRequestRetry(segUrl, { headers: { Connection: 'close', ...(cand.headers || {}), Range: `bytes=0-${segEndByte}` }, maxBytes: 114688, timeoutMs: segMs }, cand.provider === 'VidRock' ? 2 : 1);
          if (sr.status >= 400 || !sr.body || sr.body.length < 188) return null;
          const b = sr.body;
          if (b[0] === 0x47) { hasCleanTs = true; disguisedSeg = false; }
          else if ((b[0] === 0x89 && b[1] === 0x50) || (b[0] === 0xFF && b[1] === 0xD8)) disguisedSeg = true;
          let tsBuf = b;
          if (b[0] !== 0x47) {
            const lim = Math.min(2048, b.length - 377);
            for (let off = 1; off <= lim; off++) {
              if (b[off] === 0x47 && b[off + 188] === 0x47 && b[off + 376] === 0x47) { tsBuf = b.subarray(off); break; }
            }
          }
          if (tsBuf.length >= 188 && tsBuf[0] === 0x47) {
            tsInfo = inspectMpegTsInfo(tsBuf);
          }
        } catch {
          return null;
        }
      }

      const spsTier = tsInfo?.dims ? qualityFromDims(tsInfo.dims.width, tsInfo.dims.height) : '';
      const urlTier = /\/360p?(?:\/|_|index)/i.test(candUrl)
        ? '360p'
        : (/\/480p?(?:\/|_|index)/i.test(candUrl)
          ? '480p'
          : (/\/720p?(?:\/|_|index)/i.test(candUrl) ? '720p' : ''));
      const verifiedQ = (streamInfCount > 1 && maxResTier)
        ? maxResTier
        : (spsTier || maxResTier || urlTier || cand.quality || 'HD');
      const fixedName = (verifiedQ && verifiedQ !== 'HD' && cand.name)
        ? String(cand.name).replace(/\b(?:2160p|4k|1440p|1080p|720p|540p|480p|360p)\b/gi, verifiedQ)
        : cand.name;
      const verifiedCand = {
        ...cand,
        url: candUrl,
        name: fixedName,
        quality: verifiedQ,
        playable1080Tier: best1080Tier || '',
        bitrateBps: (best1080Bw > 0 && best1080Tier === verifiedQ ? best1080Bw : maxBandwidth) || cand.bitrateBps || 0,
        kind: 'hls',
        disguisedSeg,
        hasCleanTs,
        audioTracks,
        embeddedSubs,
        verified: true
      };

      if (origIso) {
        if (audioTracks.length > 0) {
          const hasOrig = audioTracks.some(t => langMatches(`${t.name} ${t.lang}`, origIso, true));
          if (hasOrig) {
            verifiedCand.isOriginalAudio = true;
            verifiedCand.wrongDefaultAudio = false;
            verifiedCand.isDub = false;
            verifiedCand.audioLang = origIso;
            verifiedCand.audioVerified = true;
          } else {
            verifiedCand.isOriginalAudio = false;
            verifiedCand.wrongDefaultAudio = true;
            verifiedCand.isDub = true;
            verifiedCand.audioLang = audioTracks[0]?.lang || audioTracks[0]?.name || 'alt';
          }
        } else if (tsInfo?.audioStreams?.length >= 2) {
          const origPid = tsInfo.audioStreams.find(a => a.lang && langMatches(a.lang, origIso, false));
          if (origPid) {
            verifiedCand.tsPid = origPid.pid;
            verifiedCand.tsDrop = tsInfo.audioStreams.filter(a => a.pid !== origPid.pid).map(a => a.pid).join(',');
            verifiedCand.isOriginalAudio = true;
            verifiedCand.wrongDefaultAudio = false;
            verifiedCand.isDub = false;
            verifiedCand.audioLang = origIso;
            verifiedCand.audioVerified = true;
            verifiedCand.name = String(verifiedCand.name || verifiedCand.provider).replace(/\[(?:Shared|Original|Multi)\]/i, `[${origIso.toUpperCase()}]`);
          } else {
            verifiedCand.isOriginalAudio = false;
            verifiedCand.wrongDefaultAudio = true;
            verifiedCand.isDub = true;
            verifiedCand.audioLang = tsInfo.audioStreams[0]?.lang || 'multi';
          }
        } else if (tsInfo?.audioStreams?.length === 1) {
          const aLang = String(tsInfo.audioStreams[0].lang || '').toLowerCase();
          if (aLang && aLang !== 'und') {
            const hasExplicitMismatchTag = cand.wrongDefaultAudio && cand.audioLang && !/^(?:multi|shared|unverified|alt)$/i.test(cand.audioLang) && !langMatches(cand.audioLang, origIso, false);
            if (langMatches(aLang, origIso, false) && !hasExplicitMismatchTag) {
              verifiedCand.isOriginalAudio = true;
              verifiedCand.wrongDefaultAudio = false;
              verifiedCand.isDub = false;
              verifiedCand.audioLang = origIso;
              verifiedCand.audioVerified = true;
              verifiedCand.name = String(verifiedCand.name || verifiedCand.provider).replace(/\[(?:Shared|Multi)\]/i, `[${origIso.toUpperCase()}]`);
            } else {
              verifiedCand.isOriginalAudio = false;
              verifiedCand.wrongDefaultAudio = true;
              verifiedCand.isDub = true;
              verifiedCand.audioLang = aLang;
              verifiedCand.name = `${verifiedCand.name || verifiedCand.provider} [${aLang.toUpperCase()} Dub]`;
            }
          } else if ((cand.needsPmtAudioCheck && origIso !== 'en') || (cand.provider === 'Purstream' && origIso !== 'fr' && !langMatches(cand.name, origIso, false) && !(origIso === 'en' && /\b(vo|voa|vost|orig|original|eng|english)\b/i.test(cand.name || '')))) {
            verifiedCand.isOriginalAudio = false;
            verifiedCand.wrongDefaultAudio = true;
            verifiedCand.isDub = true;
            verifiedCand.audioLang = cand.provider === 'Purstream' ? 'fr' : 'unverified';
          }
        } else if (cand.needsPmtAudioCheck) {
          verifiedCand.isOriginalAudio = false;
          verifiedCand.wrongDefaultAudio = true;
          verifiedCand.isDub = true;
          verifiedCand.audioLang = 'unverified';
        } else if (cand.provider === 'Purstream' && origIso !== 'fr' && !langMatches(cand.name, origIso, false) && !(origIso === 'en' && /\b(vo|voa|vost|orig|original|eng|english)\b/i.test(cand.name || ''))) {
          verifiedCand.isOriginalAudio = false;
          verifiedCand.wrongDefaultAudio = true;
          verifiedCand.isDub = true;
          verifiedCand.audioLang = 'fr';
        }
      }
      return verifiedCand;
    }

    // Binary MP4 / MKV / WebM / TS verification
    const b = r.body;
    const isMp4 = b.length > 8 && b.slice(4, 8).toString('ascii') === 'ftyp';
    const isMkv = b.length > 4 && b[0] === 0x1A && b[1] === 0x45 && b[2] === 0xDF && b[3] === 0xA3;
    const isVideoCt = ct.startsWith('video/') || ct.includes('octet-stream');
    const crHeader = String(r.headers['content-range'] || '');
    const totalBytes = parseInt(crHeader.split('/')[1] || r.headers['content-length'] || '0', 10) || b.length;

    if ((isMp4 || isMkv || isVideoCt) && totalBytes > 500000) {
      const kind = isMkv || /\.mkv(?:[?#]|$)/i.test(candUrl) ? 'mkv' : 'mp4';
      const verifiedBin = { ...cand, url: candUrl, kind, disguisedSeg: false, verified: true };
      const binTracks = isMkv ? inspectMkvAudio(b) : (isMp4 ? inspectMp4Audio(b) : null);
      if (binTracks && binTracks.length > 0) {
        const defAudio = binTracks.find(t => t.flagDefault) || binTracks[0];
        const firstCodec = String(defAudio.codec || '');
        if (/^(?:A_)?(?:AC3|EAC3|AC-3|EC-3|DTS|TRUEHD|MLP)/i.test(firstCodec)) {
          verifiedBin.codecWarning = `${firstCodec} audio not supported cleanly in browser`;
        }
        const trackIso = String(defAudio.iso1 || defAudio.lang || '').toLowerCase();
        if (origIso && trackIso && trackIso !== 'und') {
          if (trackIso === origIso || langMatches(`${defAudio.lang} ${defAudio.bcp47} ${defAudio.name}`, origIso, false)) {
            verifiedBin.isOriginalAudio = true;
            verifiedBin.wrongDefaultAudio = false;
            verifiedBin.isDub = false;
            verifiedBin.audioLang = origIso;
            verifiedBin.audioVerified = true;
          } else {
            verifiedBin.isOriginalAudio = false;
            verifiedBin.wrongDefaultAudio = true;
            verifiedBin.isDub = true;
            verifiedBin.audioLang = trackIso;
            verifiedBin.name = `${verifiedBin.name || verifiedBin.provider} [${trackIso.toUpperCase()} Track 1]`;
          }
        } else if (origIso && origIso !== 'en' && binTracks.length >= 2) {
          verifiedBin.isOriginalAudio = false;
          verifiedBin.wrongDefaultAudio = true;
          verifiedBin.isDub = true;
          verifiedBin.audioLang = 'multi';
        }
      }
      return verifiedBin;
    }
    return null;
  } catch {
    return null;
  }
}

async function runPool(items, concurrency, fn) {
  const results = new Array(items.length);
  let idx = 0;
  async function worker() {
    while (idx < items.length) {
      const i = idx++;
      results[i] = await fn(items[i]);
    }
  }
  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, worker));
  return results;
}

function rankAndProxifyStreams(verifiedStreams, ctx) {
  const cleanOrigStreams = verifiedStreams.filter(s => !s.wrongDefaultAudio && !s.isDub && s.isOriginalAudio === true);
  const strictFallback = verifiedStreams.filter(s => !s.wrongDefaultAudio && !s.isDub && s.isOriginalAudio !== false);
  let activeStreams = cleanOrigStreams.length > 0 ? cleanOrigStreams : (strictFallback.length > 0 ? strictFallback : verifiedStreams);

  // If Korean or Japanese, strictly reject wrong foreign dubs (e.g. Hindi/Bengali dubs on K-drama)
  if ((ctx.origLang === 'ko' || ctx.origLang === 'ja') && activeStreams.length > 0) {
    const noBadDub = activeStreams.filter(s => !s.wrongDefaultAudio && !s.isDub);
    if (noBadDub.length > 0) activeStreams = noBadDub;
  }

  // Cap resolution at 1080p unless allowHighRes is requested or stream also offers <= 1080p or no <= 1080p HTTP stream exists
  if (!ctx.allowHighRes) {
    const has1080OrLower = activeStreams.some(s => {
      if (s.isP2P) return false;
      const qNum = parseQualityNum(s.quality);
      return (qNum > 0 && qNum <= 1080) || Boolean(s.playable1080Tier);
    });
    if (has1080OrLower) {
      activeStreams = activeStreams.filter(s => {
        const qNum = parseQualityNum(s.quality);
        return qNum <= 1080 || Boolean(s.playable1080Tier);
      });
    }
  }

  const has720PlusHttp = activeStreams.some(s => !s.isP2P && !s.codecWarning && parseQualityNum(s.quality) >= 720);
  if (has720PlusHttp) {
    const filteredHd = activeStreams.filter(s => s.isP2P || s.codecWarning || parseQualityNum(s.quality) === 0 || parseQualityNum(s.quality) >= 720);
    if (filteredHd.length > 0) activeStreams = filteredHd;
  }

  const scored = activeStreams.map((s) => {
    const q = parseQualityNum(s.quality) || 720;
    const qTierBonus = q >= 2160 ? 2200 : (q >= 1440 ? 2000 : (q >= 1080 ? 1800 : (q >= 720 ? 700 : 0)));
    let tierScore = 0;

    if (s.isP2P) {
      const seeds = s.seeds || 0;
      if (s.isOriginalAudio && seeds >= 15) {
        tierScore = 6400 + Math.min(qTierBonus, 1400) + Math.min(seeds, 220) + (/\bmp4\b/i.test(s.name) ? 400 : 0);
      } else if (s.isOriginalAudio) {
        tierScore = 2400 + Math.round(qTierBonus * 0.3) + Math.min(seeds * 10, 140);
      } else {
        tierScore = 1200 + Math.min(seeds, 100);
      }
    } else if (s.wrongDefaultAudio || s.isDub) {
      tierScore = 2800 + Math.round(qTierBonus * 0.2);
    } else if (s.kind === 'hls' && s.isOriginalAudio) {
      const provBonus = s.provider === 'Megaplay'
        ? (ctx.isAnime ? 550 : 350)
        : (s.provider === 'VidRock' ? 320 : (s.provider === 'Purstream' ? 260 : (s.provider === 'KissKH' ? (ctx.isAnime ? 180 : 280) : 80)));
      const hlsResBase = q >= 1080
        ? 13000 + (q >= 2160 ? 600 : (q >= 1440 ? 400 : 0))
        : (q >= 720 ? 9600 : (5200 + q));
      const bw = Number(s.bitrateBps || 0);
      const bitrateBonus = q >= 1080
        ? (bw >= 4000000 ? 450 : (bw >= 2500000 ? 180 : (bw > 0 && bw < 2200000 ? -480 : 0)))
        : (q >= 720 ? (bw >= 2000000 ? 220 : (bw > 0 && bw < 1200000 ? -350 : 0)) : 0);
      tierScore = hlsResBase + provBonus + bitrateBonus + (s.hasCleanTs ? 120 : 0) - (s.disguisedSeg ? 500 : 0);
    } else if (s.kind === 'mp4' && s.isOriginalAudio) {
      const mp4ResBase = q >= 1080 ? (11800 + (q >= 2160 ? 400 : 0)) : (q >= 720 ? 8800 : 4800);
      tierScore = mp4ResBase - (s.hasHardsubId ? 350 : 0);
    } else if (s.kind === 'mkv' && s.isOriginalAudio) {
      const mkvBase = (!s.codecWarning && s.audioVerified)
        ? (q >= 1080 ? 11400 : 8600)
        : (q >= 1080 ? 7800 : 6200);
      tierScore = mkvBase - (s.codecWarning ? 1800 : 0);
    } else {
      tierScore = 6000 + qTierBonus;
    }

    const finalScore = tierScore + Math.round(Math.min(q, 2160) * 0.1);
    const playUrl = s.isP2P
      ? s.url
      : makeProxyUrl(s.url, s.headers || {}, s.kind === 'hls'
        ? {
            forceHls: 1,
            orig: ctx.origLang || '',
            ...(s.tsPid ? { tspid: s.tsPid } : {}),
            ...(s.tsDrop ? { tsdrop: s.tsDrop } : {})
          }
        : {});

    let badge = s.isOriginalAudio ? `Original (${(s.audioLang || ctx.origLang || 'OR').toUpperCase()})` : `Dub/Multi (${s.audioLang || 'ALT'})`;
    if (s.hasHardsubId) badge = 'Sub Indo Hardsub';
    if (s.isP2P) badge = 'WebTorrent P2P';

    return {
      score: finalScore,
      item: {
        provider: s.provider,
        name: s.name,
        url: playUrl,
        quality: s.quality || 'HD',
        bitrateBps: Number(s.bitrateBps || 0),
        kind: s.kind,
        size: s.size || '',
        audioLang: s.audioLang,
        audioBadge: badge,
        isOriginalAudio: Boolean(s.isOriginalAudio),
        wrongDefaultAudio: Boolean(s.wrongDefaultAudio),
        isP2P: Boolean(s.isP2P),
        codecWarning: s.codecWarning || null,
        intro: s.intro || null,
        outro: s.outro || null,
        score: finalScore
      }
    };
  });

  scored.sort((a, b) => b.score - a.score);
  return scored.map(x => x.item);
}

async function extractAndVerifyProvider(promise, timeoutMs = 7200, origLang = '') {
  const partial = { streams: [], subtitles: [] };
  const verifiedHttp = [];
  let p2p = [];

  const candSort = (a, b) => {
    const ao = (!a.wrongDefaultAudio && !a.isDub && a.isOriginalAudio !== false) ? 1 : 0;
    const bo = (!b.wrongDefaultAudio && !b.isDub && b.isOriginalAudio !== false) ? 1 : 0;
    if (bo !== ao) return bo - ao;
    return (parseQualityNum(b.quality) || 0) - (parseQualityNum(a.quality) || 0);
  };

  const work = (async () => {
    const res = await promise;
    if (!res) return { streams: [], subtitles: [] };
    const raw = Array.isArray(res.streams) ? res.streams : [];
    p2p = raw.filter(s => s?.isP2P);
    partial.subtitles = res.subtitles || [];
    partial.streams = [...p2p];

    const rawHttp = raw.filter(s => s && !s.isP2P && s.url && !JUNK_URL_RE.test(s.url));
    const nonDubHttp = rawHttp.filter(s => !s.wrongDefaultAudio && !s.isDub && s.isOriginalAudio !== false);
    const orderedHttp = (nonDubHttp.length ? nonDubHttp : rawHttp).slice().sort(candSort);

    const seenCandUrl = new Set();
    const httpCands = [];
    for (const s of orderedHttp) {
      const cleanUrl = String(s.url).replace(/#.*$/, '');
      if (seenCandUrl.has(cleanUrl)) continue;
      seenCandUrl.add(cleanUrl);
      httpCands.push(s);
      if (httpCands.length >= 6) break;
    }

    if (httpCands.length) {
      await runPool(httpCands, 6, async (cand) => {
        const v = await verifyStreamCandidate(cand, origLang);
        if (v) {
          if (Array.isArray(v.embeddedSubs) && v.embeddedSubs.length) {
            partial.subtitles = [...partial.subtitles, ...v.embeddedSubs];
          }
          verifiedHttp.push(v);
          verifiedHttp.sort(candSort);
          partial.streams = [...verifiedHttp, ...p2p];
        }
        return v;
      });
    }
    return { streams: [...verifiedHttp, ...p2p], subtitles: partial.subtitles };
  })().catch(() => ({ streams: [...verifiedHttp, ...p2p], subtitles: partial.subtitles }));

  return Promise.race([
    work,
    new Promise(resolve => setTimeout(() => resolve({ streams: [...verifiedHttp, ...p2p], subtitles: partial.subtitles }), timeoutMs))
  ]);
}

function warmUpProviders() {
  Promise.allSettled([
    loadNuvioScript('d3adly', 'vidrock'),
    loadNuvioScript('d3adly', 'purstream'),
    loadNuvioScript('d3adly', 'reanime'),
    loadNuvioScript('d3adly', 'kurage'),
    loadNuvioScript('yoruix', 'vidlink'),
    loadNuvioScript('yoruix', 'castle'),
    loadNuvioScript('yoruix', '4khdhub'),
    loadNuvioScript('yoruix', 'streamflix'),
    loadNuvioScript('d3adly', 'uhdmovies'),
    loadNuvioScript('d3adly', 'dahmermovies'),
    loadNuvioScript('yoruix', 'moviesdrive'),
    smartRequest(`https://api.themoviedb.org/3/configuration?api_key=${TMDB_KEY}`, { maxBytes: 8192, timeoutMs: 3000 }),
    resolveDoH('api.purstream.club'),
    resolveDoH('kisskh.ovh'),
    resolveDoH('vidrock.net'),
    resolveDoH('4khdhub.one')
  ]).catch(() => {});
}

/**
 * Fetch clean WEB-DL native subtitles (Indonesian/English/Malay) from Vidlink CDN
 * without exposing rate-limited H.265 video URLs in the stream server list.
 */
async function extractExternalWebSubs(queryInput, timeoutMs = 4200) {
  try {
    const ctx = await resolveMediaContext(queryInput);
    if (!ctx?.tmdbId) return [];
    const effectiveMovie = ctx.isMovie || ctx.isAnimeMovie;
    const subCtx = effectiveMovie ? { ...ctx, isMovie: true } : ctx;
    const cKey = `${subCtx.isMovie ? 'movie' : 'tv'}:${subCtx.tmdbId}:${subCtx.season}:${subCtx.ep}`;
    const cached = webSubCache.get(cKey);
    if (cached && (Date.now() - cached.ts < 15 * 60 * 1000)) return cached.subs;

    const work = runSingleNuvio('yoruix', 'vidlink', subCtx).catch(() => ({ subtitles: [] }));
    const res = await Promise.race([
      work,
      new Promise(resolve => setTimeout(() => resolve({ subtitles: [] }), timeoutMs))
    ]);

    const seen = new Set();
    const subs = [];
    for (const s of (res?.subtitles || [])) {
      if (!s?.rawUrl || seen.has(s.rawUrl)) continue;
      const key = `${s.lang || ''} ${s.label || ''}`.toLowerCase();
      if (/\b(malay|melayu|malaysia|may|ms|bm)\b/i.test(key)) continue;
      if (!/\b(indo|ind|id|indonesian|eng|en|english)\b/i.test(key)) continue;
      seen.add(s.rawUrl);
      subs.push(s);
    }

    if (subs.length > 0) {
      webSubCache.set(cKey, { ts: Date.now(), subs });
      if (webSubCache.size > 100) {
        const oldest = webSubCache.keys().next().value;
        if (oldest) webSubCache.delete(oldest);
      }
    }
    return subs;
  } catch {
    return [];
  }
}

function finalizeVerifiedPayload(ctx, rawResults) {
  const flatStreams = [];
  const rawSubs = [];

  for (const val of rawResults) {
    if (!val) continue;
    for (const st of (val.streams || [])) {
      if (!st?.url) continue;
      // Absolute structural isolation:
      const prov = String(st.provider || '').toLowerCase();
      if (ctx.isAnime) {
        if (['kisskh', 'castle', '4khdhub', 'vidrock', 'moviesdrive', 'streamflix', 'uhdmovies', 'dahmermovies'].includes(prov)) continue;
      } else {
        if (['megaplay', 'reanime', 'kurage', 'otakudesu'].includes(prov)) continue;
        if (ctx.isMovie && prov === 'kisskh') continue;
        if (ctx.origLang === 'en' && prov === 'kisskh') continue;
      }
      flatStreams.push(st);
    }
    for (const sb of (val.subtitles || [])) {
      if (!sb?.url) continue;
      const prov = String(sb.provider || '').toLowerCase();
      if (ctx.isAnime && prov === 'kisskh') continue;
      if (ctx.isMovie && prov === 'kisskh') continue;
      rawSubs.push(sb);
    }
  }

  flatStreams.sort((a, b) => {
    const ao = (!a.wrongDefaultAudio && !a.isDub && a.isOriginalAudio !== false) ? 1 : 0;
    const bo = (!b.wrongDefaultAudio && !b.isDub && b.isOriginalAudio !== false) ? 1 : 0;
    if (bo !== ao) return bo - ao;
    return (parseQualityNum(b.quality) || 0) - (parseQualityNum(a.quality) || 0);
  });

  const allVerified = [];
  const seenUrl = new Set();
  for (const st of flatStreams) {
    const cleanUrl = String(st.url).replace(/#.*$/, '');
    if (seenUrl.has(cleanUrl)) continue;
    seenUrl.add(cleanUrl);
    allVerified.push(st);
  }

  const streams = rankAndProxifyStreams(allVerified, ctx);

  const seenSub = new Set();
  const subtitles = [];
  for (const sb of rawSubs) {
    if (!sb.rawUrl || seenSub.has(sb.rawUrl)) continue;
    seenSub.add(sb.rawUrl);
    subtitles.push({
      url: sb.url,
      rawUrl: sb.rawUrl,
      label: sb.label,
      lang: sb.lang,
      provider: sb.provider || '',
      isFullDialogue: Boolean(sb.isFullDialogue),
      isSignsSongs: Boolean(sb.isSignsSongs),
      size: sb.size || 0
    });
  }

  const firstIntro = streams.find(s => s.intro)?.intro || null;
  const firstOutro = streams.find(s => s.outro)?.outro || null;

  return {
    meta: {
      title: ctx.title,
      origLang: ctx.origLang,
      imdbId: ctx.imdbId,
      tmdbId: ctx.tmdbId,
      malId: ctx.malId,
      isAnime: ctx.isAnime,
      isAnimeMovie: Boolean(ctx.isAnimeMovie),
      isMovie: ctx.isMovie,
      season: ctx.subSeason || ctx.season,
      ep: ctx.ep
    },
    intro: firstIntro,
    outro: firstOutro,
    subtitles,
    streams
  };
}

/**
 * Aggregate, verify live playback, rank strictly by Original Audio first, and bundle subtitles.
 */
async function getVerifiedStreams(queryInput) {
  const epoch = providerCacheEpoch;
  const ctx = await resolveMediaContext(queryInput, { deferImdb: true });
  const resCacheKey = `${ctx.isAnime ? 'anime' : (ctx.isMovie ? 'movie' : 'tv')}:${ctx.tmdbId || ctx.malId || ctx.title}:${ctx.season}:${ctx.ep}`;
  const cachedRes = streamResultCache.get(resCacheKey);
  if (cachedRes && (Date.now() - cachedRes.ts < 3 * 60 * 1000)) {
    return cachedRes.data;
  }
  if (inflightStreamReqs.has(resCacheKey)) {
    return inflightStreamReqs.get(resCacheKey);
  }

  const runPromise = (async () => {
    const origLang = ctx.origLang || '';
    const tasks = [
      extractAndVerifyProvider(extractTorrentio(ctx), 4800, origLang)
    ];
    let vidrockTaskIdx = -1;

    if (ctx.isAnime) {
      tasks.push(
        extractAndVerifyProvider(extractMegaplayAnime(ctx), 4800, origLang),
        extractAndVerifyProvider(runSingleNuvio('d3adly', 'reanime', ctx), 5200, origLang),
        extractAndVerifyProvider(runSingleNuvio('d3adly', 'kurage', ctx), 5000, origLang),
        ...(ctx.tmdbId && (!origLang || origLang === 'ja' || origLang === 'en')
          ? [extractAndVerifyProvider(runSingleNuvio('d3adly', 'purstream', ctx), 4400, origLang)]
          : []),
        extractAndVerifyProvider(extractOtakudesuDirect(ctx), 4200, origLang)
      );
    } else {
      const isAsian = origLang === 'ko' || origLang === 'ja' || origLang === 'zh' || origLang === 'th';
      tasks.push(
        extractAndVerifyProvider(runSingleNuvio('d3adly', 'purstream', ctx), 4400, origLang),
        extractAndVerifyProvider(runSingleNuvio('yoruix', 'castle', ctx), 4200, origLang),
        extractAndVerifyProvider(runSingleNuvio('yoruix', '4khdhub', ctx), 4200, origLang),
        extractAndVerifyProvider(runSingleNuvio('yoruix', 'streamflix', ctx), 4200, origLang),
        extractAndVerifyProvider(runSingleNuvio('d3adly', 'uhdmovies', ctx), 4600, origLang),
        extractAndVerifyProvider(runSingleNuvio('d3adly', 'dahmermovies', ctx), 4400, origLang),
        extractAndVerifyProvider(extractKissKH(ctx), isAsian ? 4500 : 3200, origLang)
      );
      vidrockTaskIdx = tasks.length;
      tasks.push(extractAndVerifyProvider(runSingleNuvio('d3adly', 'vidrock', ctx), 7000, origLang));
    }

    const collected = [];
    let hasVerifiedOrigHls = false;
    let hasVerifiedOrig1080Hls = false;
    let hasAnyVerifiedHttp = false;
    let hasProviderSubtitles = false;
    let vidrockSettled = vidrockTaskIdx === -1;
    let softElapsed = false;
    let maxElapsed = false;
    let settledCount = 0;

    const isOrigHls = (s) => !s.isP2P && s.kind === 'hls' && s.isOriginalAudio && !s.wrongDefaultAudio;
    const is1080Plus = (s) => parseQualityNum(`${s.quality || ''} ${s.name || ''}`) >= 1080;

    const resultPayload = await new Promise((resolve) => {
      let resolved = false;
      let softTimer = null;
      let maxSoftTimer = null;
      let hardTimer = null;

      const finishNow = () => {
        if (resolved) return;
        resolved = true;
        clearTimeout(softTimer);
        clearTimeout(maxSoftTimer);
        clearTimeout(hardTimer);
        resolve(finalizeVerifiedPayload(ctx, collected));
      };

      const canFinishEarly = () => {
        if (settledCount >= tasks.length) return true;
        const subRichWaitDone = hasProviderSubtitles || settledCount >= tasks.length - 1;
        if (hasVerifiedOrig1080Hls && subRichWaitDone && softElapsed && (!ctx.isAnime || settledCount >= tasks.length - 1)) return true;
        if (softElapsed && hasVerifiedOrigHls && vidrockSettled && settledCount >= tasks.length - 1 && subRichWaitDone) return true;
        if (maxElapsed && (hasVerifiedOrig1080Hls || vidrockSettled) && (hasVerifiedOrigHls || hasAnyVerifiedHttp)) return true;
        return false;
      };

      softTimer = setTimeout(() => {
        softElapsed = true;
        if (canFinishEarly()) finishNow();
      }, 1500);

      maxSoftTimer = setTimeout(() => {
        maxElapsed = true;
        if (canFinishEarly()) finishNow();
      }, 4800);

      hardTimer = setTimeout(() => {
        finishNow();
      }, 7400);

      tasks.forEach((p, idx) => {
        p.then((val) => {
          if (val) {
            collected.push(val);
            if (Array.isArray(val.subtitles) && val.subtitles.length > 0) {
              hasProviderSubtitles = true;
            }
            for (const s of (val.streams || [])) {
              if (!s.isP2P) hasAnyVerifiedHttp = true;
              if (isOrigHls(s)) {
                hasVerifiedOrigHls = true;
                if (is1080Plus(s)) hasVerifiedOrig1080Hls = true;
              }
            }
          }
        }).catch(() => {}).finally(() => {
          settledCount++;
          if (idx === vidrockTaskIdx) vidrockSettled = true;
          if (canFinishEarly()) {
            finishNow();
          }
        });
      });
    });

    if (epoch === providerCacheEpoch && resultPayload.streams.length > 0) {
      streamResultCache.set(resCacheKey, { ts: Date.now(), data: resultPayload });
      if (streamResultCache.size > 80) {
        const oldestKey = streamResultCache.keys().next().value;
        if (oldestKey) streamResultCache.delete(oldestKey);
      }
    }

    // Let slower tasks update cache in background without delaying playback startup
    if (settledCount < tasks.length) {
      Promise.allSettled(tasks).then(() => {
        if (epoch !== providerCacheEpoch) return;
        const fullPayload = finalizeVerifiedPayload(ctx, collected);
        if (fullPayload.streams.length > 0) {
          streamResultCache.set(resCacheKey, { ts: Date.now(), data: fullPayload });
        }
      }).catch(() => {});
    }

    return resultPayload;
  })();

  inflightStreamReqs.set(resCacheKey, runPromise);
  try {
    return await runPromise;
  } finally {
    if (inflightStreamReqs.get(resCacheKey) === runPromise) {
      inflightStreamReqs.delete(resCacheKey);
    }
  }
}

module.exports = {
  resolveMediaContext,
  getVerifiedStreams,
  extractExternalWebSubs,
  warmUpProviders,
  clearProviderCaches,
  parseQualityNum
};
