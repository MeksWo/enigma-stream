const fs = require('fs');
const os = require('os');
const path = require('path');
const { smartRequest } = require('./doh');

const TRACKERS = [
  'udp://open.demonii.com:1337/announce',
  'udp://tracker.torrent.eu.org:451/announce',
  'udp://open.stealth.si:80/announce',
  'udp://tracker.bittor.pw:1337/announce',
  'udp://explodie.org:6969/announce',
  'udp://tracker.opentrackr.org:1337/announce',
  'udp://tracker.cyberia.is:6969/announce',
  'udp://tracker-udp.gbitt.info:80/announce',
  'udp://open.tracker.cl:1337/announce',
  'wss://tracker.openwebtorrent.com',
  'wss://tracker.webtorrent.dev'
];

const DOH_HTTPS_TRACKERS = [
  'https://tracker.pmman.tech:443/announce',
  'https://tracker.zhuqiy.com:443/announce',
  'https://ht.therarbg.to:443/announce',
  'https://tracker.nekomi.cn:443/announce',
  'https://004430.xyz:443/announce',
  'https://tr.nyacat.pw:443/announce',
  'https://tracker.7471.top:443/announce',
  'https://open.ftorrent.com:443/announce'
];

const DEAD_TRACKER_HOST_RE = /(?:^|\.)(?:9\.rarbg\.me|openbittorrent\.com|theoks\.net|exodus\.desync\.com|p4p\.arenabg\.com|retracker\.lanta-net\.ru|retracker\.lanta\.me|tracker\.tiny-vps\.com|leechers-paradise\.org|harry\.lu|publictracker\.xyz|public-tracker\.cf|fuuuuuck\.com|dstud\.io|t-rb\.org|artixlinux\.org|cmp-gaming\.com|boysbitte\.be|concen\.org|tracker4\.piratux\.com|pirateparty\.gr|xku\.tv|btorrent\.xyz|tracker\.gbitt\.info|tracker\.tamersunion\.org)$/i;

const WT_DIR = path.join(os.tmpdir(), 'enigma-webtorrent');
const READ_AHEAD_BYTES = 10 * 1024 * 1024;
const RAM_STORE_BUDGET_BYTES = 72 * 1024 * 1024;
const METADATA_TIMEOUT_MS = 18000;
const IDLE_STOP_MS = 180000;
let wtClientPromise = null;
let wtIdleTimer = null;
let wtBootCleaned = false;
let activeReadStreams = 0;
let lastStreamActivity = 0;
const torrentEntries = new Map(); // infoHash -> { promise, lastUsed }
const sourceTrackerMap = new Map(); // infoHash -> string[] (from Torrentio sources)

/**
 * High-speed hybrid RAM-LRU + per-piece chunk store avoiding Windows NTFS multi-GB zero-fill stalls
 * when Chromium / MP4 seeks straight to tail `moov` / `Cues` pieces (e.g. offset 2.4 GB on a 0 MB file).
 */
class StreamingChunkStore {
  constructor(chunkLength, opts = {}) {
    this.chunkLength = Number(chunkLength);
    if (!this.chunkLength) throw new Error('Chunk length required');
    this.length = Number(opts.length) || Infinity;
    this.lastChunkLength = this.length !== Infinity ? ((this.length % this.chunkLength) || this.chunkLength) : this.chunkLength;
    this.lastChunkIndex = this.length !== Infinity ? (Math.ceil(this.length / this.chunkLength) - 1) : Infinity;
    this.storeDir = opts.path ? path.join(opts.path, '_chunks') : path.join(WT_DIR, `chunks_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`);
    this.mem = new Map(); // index -> Buffer (LRU via delete+set)
    this.memBytes = 0;
    this.diskIndices = new Set();
    this.closed = false;
    this._dirReady = false;
  }

  _ensureDir() {
    if (this._dirReady) return;
    fs.mkdirSync(this.storeDir, { recursive: true });
    this._dirReady = true;
  }

  _chunkFile(index) {
    return path.join(this.storeDir, `${index}.chk`);
  }

  _evictIfNeeded(protectedIdx = -1) {
    while (this.memBytes > RAM_STORE_BUDGET_BYTES && this.mem.size > 4) {
      let evictKey = null;
      for (const k of this.mem.keys()) {
        if (k !== protectedIdx && k > 2) { evictKey = k; break; }
      }
      if (evictKey === null) {
        evictKey = this.mem.keys().next().value;
      }
      if (evictKey === null || evictKey === protectedIdx) break;
      const evBuf = this.mem.get(evictKey);
      this.mem.delete(evictKey);
      this.memBytes -= evBuf.length;
      try {
        this._ensureDir();
        fs.writeFile(this._chunkFile(evictKey), evBuf, () => {});
        this.diskIndices.add(evictKey);
      } catch {}
    }
  }

  put(index, buf, cb = () => {}) {
    if (this.closed) return queueMicrotask(() => cb(new Error('Storage is closed')));
    const expected = (index === this.lastChunkIndex) ? this.lastChunkLength : this.chunkLength;
    if (this.length !== Infinity && buf.length !== expected) {
      return queueMicrotask(() => cb(new Error(`Chunk length mismatch: got ${buf.length}, expected ${expected}`)));
    }
    const copy = Buffer.from(buf);
    const old = this.mem.get(index);
    if (old) {
      this.memBytes -= old.length;
      this.mem.delete(index);
    }
    this.mem.set(index, copy);
    this.memBytes += copy.length;
    this._evictIfNeeded(index);
    queueMicrotask(() => cb(null));
  }

  get(index, opts, cb = () => {}) {
    if (typeof opts === 'function') return this.get(index, null, opts);
    if (this.closed) return queueMicrotask(() => cb(new Error('Storage is closed')));
    const expectedLen = (index === this.lastChunkIndex) ? this.lastChunkLength : this.chunkLength;
    const offset = (opts && opts.offset) || 0;
    const len = (opts && opts.length) ? opts.length : (expectedLen - offset);

    const cached = this.mem.get(index);
    if (cached) {
      this.mem.delete(index);
      this.mem.set(index, cached);
      const sliced = (offset !== 0 || len !== cached.length) ? cached.subarray(offset, offset + len) : cached;
      return queueMicrotask(() => cb(null, sliced));
    }

    if (!this.diskIndices.has(index)) {
      return queueMicrotask(() => cb(new Error(`Chunk ${index} not in store`)));
    }
    fs.readFile(this._chunkFile(index), (err, data) => {
      if (err) return cb(err);
      const sliced = (offset !== 0 || len !== data.length) ? data.subarray(offset, offset + len) : data;
      cb(null, sliced);
    });
  }

  close(cb = () => {}) {
    this.closed = true;
    this.mem.clear();
    this.memBytes = 0;
    this.diskIndices.clear();
    queueMicrotask(() => cb(null));
  }

  destroy(cb = () => {}) {
    this.closed = true;
    this.mem.clear();
    this.memBytes = 0;
    this.diskIndices.clear();
    fs.rm(this.storeDir, { recursive: true, force: true }, () => cb(null));
  }
}

function isLiveTrackerUrl(raw) {
  const u = String(raw || '').replace(/^tracker:/i, '').trim();
  if (!/^(?:https?|udp|wss?):\/\//i.test(u)) return false;
  try {
    const parsed = new URL(u);
    if (DEAD_TRACKER_HOST_RE.test(parsed.hostname)) return false;
    return true;
  } catch {
    return false;
  }
}

function registerTorrentTrackers(infoHash, trackers = []) {
  const hash = String(infoHash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{40}$/i.test(hash) || !Array.isArray(trackers) || trackers.length === 0) return;
  const clean = [];
  for (const t of trackers) {
    const u = String(t || '').replace(/^tracker:/i, '').trim();
    if (isLiveTrackerUrl(u) && !clean.includes(u)) clean.push(u);
    if (clean.length >= 20) break;
  }
  if (clean.length === 0) return;
  if (sourceTrackerMap.size >= 200) {
    const oldest = sourceTrackerMap.keys().next().value;
    if (oldest) sourceTrackerMap.delete(oldest);
  }
  sourceTrackerMap.set(hash, clean);
}

function getMergedTrackers(hash) {
  const extra = sourceTrackerMap.get(String(hash || '').trim().toLowerCase()) || [];
  return Array.from(new Set([...TRACKERS, ...extra]));
}

function purgeTorrentTempDir(preserveHashes = null) {
  try {
    if (!fs.existsSync(WT_DIR)) return;
    if (!preserveHashes || preserveHashes.size === 0) {
      fs.rmSync(WT_DIR, { recursive: true, force: true });
      return;
    }
    for (const entry of fs.readdirSync(WT_DIR)) {
      if (!preserveHashes.has(entry.toLowerCase())) {
        try { fs.rmSync(path.join(WT_DIR, entry), { recursive: true, force: true }); } catch {}
      }
    }
  } catch {}
}

async function getClient() {
  if (!wtBootCleaned) {
    wtBootCleaned = true;
    purgeTorrentTempDir();
  }
  if (!wtClientPromise) {
    wtClientPromise = (async () => {
      try { fs.mkdirSync(WT_DIR, { recursive: true }); } catch {}
      const { default: WebTorrent } = await import('webtorrent');
      const client = new WebTorrent({ maxConns: 120, utp: false, dht: true });
      client.on('error', () => {});
      if (!wtIdleTimer) {
        wtIdleTimer = setInterval(() => {
          if (torrentEntries.size > 0 && activeReadStreams === 0 && lastStreamActivity > 0 && (Date.now() - lastStreamActivity > IDLE_STOP_MS)) {
            stopAllTorrents().catch(() => {});
          }
        }, 30000);
        if (typeof wtIdleTimer.unref === 'function') wtIdleTimer.unref();
      }
      return client;
    })();
  }
  return wtClientPromise;
}

function buildMagnet(infoHash, name = '', extraTrackers = null) {
  const hash = String(infoHash || '').trim().toLowerCase();
  let m = `magnet:?xt=urn:btih:${hash}`;
  if (name) m += `&dn=${encodeURIComponent(name)}`;
  const trackers = Array.isArray(extraTrackers) && extraTrackers.length
    ? Array.from(new Set([...extraTrackers, ...getMergedTrackers(hash)]))
    : getMergedTrackers(hash);
  for (const tr of trackers) m += `&tr=${encodeURIComponent(tr)}`;
  return m;
}

function parseCompactPeersFromBencode(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 12) return [];
  const peers = [];
  const pushIp4 = (p) => {
    const a = buf[p], b = buf[p + 1], c = buf[p + 2], d = buf[p + 3];
    const port = (buf[p + 4] << 8) | buf[p + 5];
    if (port > 0 && port < 65536 && a !== 0 && a !== 127 && !(a === 10) && !(a === 192 && b === 168)) {
      peers.push(`${a}.${b}.${c}.${d}:${port}`);
    }
  };
  const key = Buffer.from('5:peers');
  const idx = buf.indexOf(key);
  if (idx !== -1) {
    const pos = idx + key.length;
    if (buf[pos] >= 0x31 && buf[pos] <= 0x39) {
      const col = buf.indexOf(0x3a, pos);
      if (col !== -1 && col - pos <= 6) {
        const len = parseInt(buf.slice(pos, col).toString('ascii'), 10);
        const start = col + 1;
        if (Number.isFinite(len) && start + len <= buf.length) {
          for (let i = 0; i + 6 <= len; i += 6) pushIp4(start + i);
        }
      }
    }
  }
  return peers;
}

async function announceViaHttpsDoH(torrent, infoHash) {
  try {
    if (!torrent || torrent.destroyed || !/^[a-f0-9]{40}$/i.test(infoHash)) return;
    const hashBuf = Buffer.from(infoHash, 'hex');
    const encodedHash = Array.from(hashBuf, b => `%${b.toString(16).padStart(2, '0')}`).join('');
    const qs = `?info_hash=${encodedHash}&peer_id=-EN0100-${Math.random().toString().slice(2, 14).padEnd(12, '0')}&port=6881&uploaded=0&downloaded=0&left=104857600&compact=1&numwant=50`;
    const seen = new Set();
    await Promise.allSettled(DOH_HTTPS_TRACKERS.map(async (tr) => {
      try {
        const resp = await smartRequest(`${tr}${qs}`, {
          timeoutMs: 2500,
          maxBytes: 256 * 1024,
          maxTries: 1,
          headers: { 'User-Agent': 'qBittorrent/4.6.5' }
        });
        if (!resp || resp.status !== 200 || !Buffer.isBuffer(resp.body) || torrent.destroyed) return;
        for (const addr of parseCompactPeersFromBencode(resp.body)) {
          if (seen.has(addr)) continue;
          seen.add(addr);
          try { torrent.addPeer(addr); } catch {}
        }
      } catch {}
    }));
  } catch {}
}

async function fetchCachedTorrentInput(hash, mergedTrackers) {
  const cleanHash = String(hash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{40}$/i.test(cleanHash)) return null;
  const upper = cleanHash.toUpperCase();
  const cacheUrls = [
    `https://itorrents.org/torrent/${upper}.torrent`
  ];
  for (const url of cacheUrls) {
    try {
      const resp = await smartRequest(url, { timeoutMs: 1100, maxBytes: 4 * 1024 * 1024, maxTries: 1 });
      const buf = resp?.body;
      if (resp?.status >= 200 && resp.status < 300 && Buffer.isBuffer(buf) && buf.length > 64 && buf[0] === 0x64) {
        const { default: parseTorrent } = await import('parse-torrent');
        const parsed = await parseTorrent(buf);
        if (parsed && parsed.infoHash && parsed.infoHash.toLowerCase() === cleanHash) {
          const origLive = Array.isArray(parsed.announce)
            ? parsed.announce.filter(isLiveTrackerUrl).slice(0, 6)
            : [];
          parsed.announce = Array.from(new Set([...mergedTrackers, ...origLive]));
          return parsed;
        }
      }
    } catch {}
  }
  return null;
}

function pickVideoFile(files, fileIdx, episodeHint) {
  const videoRe = /\.(mp4|mkv|webm|m4v|mov)$/i;
  if (Number.isInteger(fileIdx) && files[fileIdx] && videoRe.test(files[fileIdx].name)) {
    return { idx: fileIdx, file: files[fileIdx] };
  }
  const videos = files.map((file, idx) => ({ idx, file })).filter(x => videoRe.test(x.file.name));
  if (videos.length === 0) return files[0] ? { idx: 0, file: files[0] } : null;

  if (episodeHint) {
    const epPad = String(episodeHint).padStart(2, '0');
    const epMatch = videos.find(v => new RegExp(`(?:E|EP|Episode|\\s|-)${epPad}\\b|(?:^|\\D)${episodeHint}(?:\\D|$)`, 'i').test(v.file.name));
    if (epMatch) return epMatch;
  }
  // Prefer .mp4/.webm first among similarly sized files so HTML5 audio codecs work reliably
  videos.sort((a, b) => {
    const aMp4 = /\.mp4$/i.test(a.file.name) ? 1 : 0;
    const bMp4 = /\.mp4$/i.test(b.file.name) ? 1 : 0;
    if (aMp4 !== bMp4 && Math.abs(a.file.length - b.file.length) < a.file.length * 0.5) {
      return bMp4 - aMp4;
    }
    return b.file.length - a.file.length;
  });
  return videos[0];
}

function attachPoisonPeerGuard(torrent) {
  if (!torrent || torrent._enigmaPoisonGuard) return;
  torrent._enigmaPoisonGuard = true;
  torrent._enigmaBannedPeers = new Set();
  const pieceContributors = new Map();
  const prevSuspects = new Map();
  const pieceFailCounts = new Map();

  const wireKey = (w) => {
    if (!w) return '';
    return w.remoteAddress ? `${w.remoteAddress}:${w.remotePort || 0}` : (w.peerId || '');
  };

  torrent.on('wire', (wire) => {
    const k = wireKey(wire);
    if (k && torrent._enigmaBannedPeers.has(k)) {
      try { wire.destroy(); } catch {}
      return;
    }
    if (!wire || wire._enigmaWrapped || typeof wire.request !== 'function') return;
    wire._enigmaWrapped = true;
    const origReq = wire.request.bind(wire);
    wire.request = function wrappedReq(pieceIndex, offset, length, cb) {
      return origReq(pieceIndex, offset, length, (err, chunk) => {
        if (!err && chunk) {
          let set = pieceContributors.get(pieceIndex);
          if (!set) {
            set = new Set();
            pieceContributors.set(pieceIndex, set);
          }
          set.add(wire);
        }
        if (typeof cb === 'function') cb(err, chunk);
      });
    };
  });

  torrent.on('verified', (idx) => {
    pieceContributors.delete(idx);
    prevSuspects.delete(idx);
    pieceFailCounts.delete(idx);
  });

  torrent.on('warning', (err) => {
    const msg = String(err?.message || err || '');
    const m = msg.match(/Piece (\d+) failed verification/i);
    if (!m) return;
    const idx = parseInt(m[1], 10);
    const cur = pieceContributors.get(idx) || new Set();
    const prev = prevSuspects.get(idx);
    const count = (pieceFailCounts.get(idx) || 0) + 1;
    pieceFailCounts.set(idx, count);

    if (prev && cur.size > 0) {
      const suspects = [...cur].filter(w => prev.has(w));
      const toBan = suspects.length > 0 && suspects.length <= 3
        ? suspects
        : (count >= 3 && cur.size <= 2 ? [...cur] : []);
      for (const w of toBan) {
        const k = wireKey(w);
        if (k) torrent._enigmaBannedPeers.add(k);
        try { w.destroy(); } catch {}
      }
    }
    prevSuspects.set(idx, cur);
    pieceContributors.delete(idx);
    try {
      if (typeof torrent.critical === 'function') torrent.critical(idx, idx);
    } catch {}
  });
}

function updateRollingPieceWindow(torrent, pickedFile, byteOffset = 0) {
  try {
    const pieces = torrent && torrent.pieces;
    if (!pieces || pieces.length === 0 || !pickedFile || !pickedFile.length) return;
    const len = torrent.pieceLength || (1024 * 1024);
    const fileStartPiece = Math.floor(pickedFile.offset / len);
    const fileEndPiece = Math.min(pieces.length - 1, Math.floor((pickedFile.offset + pickedFile.length - 1) / len));
    const curPiece = Math.max(fileStartPiece, Math.min(fileEndPiece, Math.floor((pickedFile.offset + Math.max(0, byteOffset)) / len)));
    const isTailProbe = byteOffset > pickedFile.length * 0.65;
    const isCold = byteOffset === 0 || curPiece <= fileStartPiece + 1;
    // Keep initial cold window tight (3-4 pieces) so pieces 0..2 + moov tail finish in seconds rather than diluting across 14 pieces;
    // expand to 5 pieces once playback starts rolling.
    const rawCount = Math.ceil(READ_AHEAD_BYTES / len);
    const winPieces = isCold ? Math.min(4, Math.max(2, rawCount)) : Math.min(6, Math.max(3, rawCount));
    const winEnd = Math.min(fileEndPiece, curPiece + winPieces);

    if (!torrent._enigmaInitDone) {
      torrent._enigmaInitDone = true;
      torrent._enigmaSelections = [];
      try { torrent.deselect(0, pieces.length - 1, false); } catch {}
    }

    const prev = torrent._enigmaWindow;
    // Concurrent moov/Cues tail probe must not clobber the active head playback window.
    if (isTailProbe && prev && prev.anchor <= fileStartPiece + 6) {
      const tailEnd = Math.min(fileEndPiece, curPiece + 1);
      try {
        if (typeof torrent._select === 'function') {
          torrent._select(curPiece, tailEnd, 45, null, true);
          torrent._enigmaSelections = torrent._enigmaSelections || [];
          torrent._enigmaSelections.push({ from: curPiece, to: tailEnd, isStream: true });
        } else {
          torrent.select(curPiece, tailEnd, 45);
        }
      } catch {}
      return;
    }

    if (prev && prev.anchor === curPiece && prev.end >= winEnd) {
      return;
    }

    if (Array.isArray(torrent._enigmaSelections)) {
      for (const sel of torrent._enigmaSelections) {
        try {
          if (sel.isStream && typeof torrent._deselect === 'function') {
            torrent._deselect(sel.from, sel.to, true);
          } else {
            torrent.deselect(sel.from, sel.to, false);
          }
        } catch {}
      }
    }

    const nextSels = [];
    const addBand = (from, to, priority) => {
      const a = Math.max(fileStartPiece, from);
      const b = Math.min(fileEndPiece, to);
      if (a > b) return;
      try {
        if (typeof torrent._select === 'function') {
          torrent._select(a, b, priority, null, true);
          nextSels.push({ from: a, to: b, priority, isStream: true });
        } else {
          torrent.select(a, b, priority);
          nextSels.push({ from: a, to: b, priority, isStream: false });
        }
      } catch {}
    };

    // With priority > 0 on curPiece ONLY and priority 0 on read-ahead window + tail moov piece, WebTorrent's shufflePriority
    // can never demote curPiece behind curPiece+1..winEnd, while extra peers complete moov tail early without starving curPiece.
    addBand(curPiece, curPiece, 10);
    try { if (typeof torrent.critical === 'function') torrent.critical(curPiece, curPiece); } catch {}
    if (curPiece <= fileStartPiece + 2 && fileEndPiece > winEnd && !torrent.bitfield?.get(fileEndPiece)) {
      addBand(fileEndPiece, fileEndPiece, 0);
    }
    if (curPiece + 1 <= winEnd) {
      addBand(curPiece + 1, winEnd, 0);
    }

    torrent._enigmaSelections = nextSels;
    torrent._enigmaWindow = { anchor: curPiece, start: curPiece, end: winEnd };
  } catch {}
}

async function cleanupOtherTorrents(keepHash) {
  const client = await getClient();
  const removals = [];
  for (const [h, entry] of Array.from(torrentEntries.entries())) {
    if (h === keepHash) continue;
    torrentEntries.delete(h);
    removals.push(
      entry.promise.then(t => new Promise(res => {
        const done = setTimeout(res, 800);
        try {
          Promise.resolve(client.remove(t?.infoHash || t, { destroyStore: true }, () => { clearTimeout(done); res(); })).catch(() => { clearTimeout(done); res(); });
        } catch {
          clearTimeout(done);
          res();
        }
      })).catch(() => {})
    );
  }
  await Promise.allSettled(removals);
  purgeTorrentTempDir(keepHash ? new Set([keepHash]) : null);
}

async function ensureTorrentReady(infoHash, magnetOrName = '') {
  const hash = String(infoHash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{40}$/i.test(hash)) throw new Error('Invalid torrent infoHash');
  lastStreamActivity = Date.now();

  const existing = torrentEntries.get(hash);
  if (existing) {
    existing.lastUsed = Date.now();
    return existing.promise;
  }

  // Keep disk & connections focused on current playback
  cleanupOtherTorrents(hash).catch(() => {});

  const client = await getClient();
  const mergedTrackers = getMergedTrackers(hash);
  const magnet = String(magnetOrName).startsWith('magnet:') ? magnetOrName : buildMagnet(hash, magnetOrName, mergedTrackers);
  const torrentDir = path.join(WT_DIR, hash);

  const readyPromise = (async () => {
    const existingTor = client.torrents.find(t => t.infoHash && t.infoHash.toLowerCase() === hash);
    if (existingTor && !existingTor.destroyed && existingTor.metadata) return existingTor;

    const cachedParsed = existingTor ? null : await fetchCachedTorrentInput(hash, mergedTrackers);
    const input = cachedParsed || magnet;

    return new Promise((resolve, reject) => {
      const already = client.torrents.find(t => t.infoHash && t.infoHash.toLowerCase() === hash && !t.destroyed);
      if (already && already.metadata) return resolve(already);

      const t = already || client.add(input, {
        path: torrentDir,
        announce: mergedTrackers,
        deselect: true,
        destroyStoreOnDestroy: true,
        store: StreamingChunkStore,
        storeCacheSlots: 0
      });
      attachPoisonPeerGuard(t);
      announceViaHttpsDoH(t, hash).catch(() => {});
      let settled = false;
      const cleanupFailed = () => {
        try { Promise.resolve(client.remove(t?.infoHash || hash, { destroyStore: true }, () => {})).catch(() => {}); } catch {}
        try { fs.rmSync(torrentDir, { recursive: true, force: true }); } catch {}
      };
      const timeout = setTimeout(() => {
        if (settled) return;
        settled = true;
        cleanupFailed();
        reject(new Error('Torrent peer metadata timeout'));
      }, METADATA_TIMEOUT_MS);

      const onReady = () => {
        if (settled) return;
        settled = true;
        clearTimeout(timeout);
        try {
          if (t.pieces && t.pieces.length > 0) t.deselect(0, t.pieces.length - 1, false);
        } catch {}
        resolve(t);
      };
      if (t.metadata) return onReady();
      t.once('metadata', onReady);
      t.once('error', (err) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeout);
        cleanupFailed();
        reject(err);
      });
    });
  })();

  readyPromise.catch(() => {
    torrentEntries.delete(hash);
  });

  torrentEntries.set(hash, { promise: readyPromise, lastUsed: Date.now() });
  return readyPromise;
}

async function handleTorrentStream(req, res, queryObj) {
  const hash = String(queryObj.hash || '').trim().toLowerCase();
  const fileIdx = queryObj.idx !== undefined && queryObj.idx !== '' ? parseInt(queryObj.idx, 10) : NaN;
  const epHint = queryObj.ep ? parseInt(queryObj.ep, 10) : null;

  if (!hash) {
    res.writeHead(400, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' });
    return res.end('Missing hash');
  }

  lastStreamActivity = Date.now();
  try {
    const torrent = await ensureTorrentReady(hash, queryObj.magnet || queryObj.dn || '');
    const picked = pickVideoFile(torrent.files, fileIdx, epHint);
    if (!picked) {
      res.writeHead(404, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' });
      return res.end('No playable video file in torrent');
    }

    const total = picked.file.length;
    const ext = path.extname(picked.file.name).toLowerCase();
    const contentType = ext === '.mp4' || ext === '.m4v'
      ? 'video/mp4'
      : ext === '.webm'
        ? 'video/webm'
        : ext === '.mkv'
          ? 'video/x-matroska'
          : 'application/octet-stream';

    if (req.method === 'HEAD') {
      updateRollingPieceWindow(torrent, picked.file, 0);
      res.writeHead(200, {
        'Content-Length': total,
        'Accept-Ranges': 'bytes',
        'Content-Type': contentType,
        'Access-Control-Allow-Origin': '*'
      });
      return res.end();
    }

    const trackReadStream = (rs, pickedFile, initialOffset = 0) => {
      activeReadStreams++;
      let closed = false;
      let cursor = initialOffset;
      let lastAdvance = initialOffset;
      rs.on('data', (chunk) => {
        cursor += chunk.length;
        if (cursor - lastAdvance >= 512 * 1024) {
          lastAdvance = cursor;
          lastStreamActivity = Date.now();
          updateRollingPieceWindow(torrent, pickedFile, cursor);
        }
      });
      const done = () => {
        if (closed) return;
        closed = true;
        activeReadStreams = Math.max(0, activeReadStreams - 1);
        lastStreamActivity = Date.now();
        try { rs.destroy(); } catch {}
      };
      rs.on('error', done);
      rs.on('close', done);
      rs.on('end', done);
      req.on('close', done);
      res.on('close', done);
    };

    const range = req.headers.range;
    if (range) {
      const m = range.match(/bytes=(\d+)-(\d*)/);
      const start = m ? parseInt(m[1], 10) : 0;
      const pieceAlign = Math.max(4 * 1024 * 1024, Math.min(8 * 1024 * 1024, torrent.pieceLength || 4 * 1024 * 1024));
      const end = m && m[2] ? Math.min(parseInt(m[2], 10), total - 1) : Math.min(start + pieceAlign - 1, total - 1);
      if (start >= total || start > end) {
        res.writeHead(416, { 'Content-Range': `bytes */${total}`, 'Access-Control-Allow-Origin': '*' });
        return res.end();
      }
      updateRollingPieceWindow(torrent, picked.file, start);
      res.writeHead(206, {
        'Content-Range': `bytes ${start}-${end}/${total}`,
        'Accept-Ranges': 'bytes',
        'Content-Length': (end - start) + 1,
        'Content-Type': contentType,
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges'
      });
      const rs = picked.file.createReadStream({ start, end });
      trackReadStream(rs, picked.file, start);
      rs.pipe(res);
    } else {
      updateRollingPieceWindow(torrent, picked.file, 0);
      res.writeHead(200, {
        'Content-Length': total,
        'Accept-Ranges': 'bytes',
        'Content-Type': contentType,
        'Access-Control-Allow-Origin': '*'
      });
      const rs = picked.file.createReadStream();
      trackReadStream(rs, picked.file, 0);
      rs.pipe(res);
    }
  } catch (e) {
    if (!res.headersSent) {
      res.writeHead(502, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      res.end(JSON.stringify({ error: e.message }));
    }
  }
}

async function stopAllTorrents() {
  if (wtIdleTimer) {
    clearInterval(wtIdleTimer);
    wtIdleTimer = null;
  }
  const p = wtClientPromise;
  wtClientPromise = null;
  torrentEntries.clear();
  activeReadStreams = 0;
  lastStreamActivity = 0;
  if (p) {
    try {
      const client = await p;
      const removals = (client.torrents || []).map(t => new Promise(resolve => {
        const done = setTimeout(resolve, 700);
        try {
          Promise.resolve(t.destroy({ destroyStore: true }, () => { clearTimeout(done); resolve(); })).catch(() => { clearTimeout(done); resolve(); });
        } catch {
          clearTimeout(done);
          resolve();
        }
      }));
      await Promise.allSettled(removals);
      await new Promise(resolve => {
        const done = setTimeout(resolve, 1000);
        try {
          client.destroy(() => { clearTimeout(done); resolve(); });
        } catch {
          clearTimeout(done);
          resolve();
        }
      });
    } catch {}
  }
  purgeTorrentTempDir();
}

async function getTorrentStatus(infoHash) {
  const hash = String(infoHash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{40}$/i.test(hash)) {
    return { found: false, ready: false, peers: 0, downloadSpeed: 0, downloaded: 0, progress: 0 };
  }
  try {
    const client = await wtClientPromise;
    const t = client?.torrents?.find(x => x.infoHash && x.infoHash.toLowerCase() === hash && !x.destroyed);
    if (!t) return { found: torrentEntries.has(hash), ready: false, peers: 0, downloadSpeed: 0, downloaded: 0, progress: 0 };
    return {
      found: true,
      ready: Boolean(t.metadata),
      peers: Number(t.numPeers || 0),
      downloadSpeed: Math.round(Number(t.downloadSpeed || 0)),
      downloaded: Number(t.downloaded || 0),
      progress: Number((t.progress || 0).toFixed(4))
    };
  } catch {
    return { found: torrentEntries.has(hash), ready: false, peers: 0, downloadSpeed: 0, downloaded: 0, progress: 0 };
  }
}

module.exports = {
  ensureTorrentReady,
  handleTorrentStream,
  stopAllTorrents,
  purgeTorrentTempDir,
  buildMagnet,
  registerTorrentTrackers,
  getTorrentStatus
};
