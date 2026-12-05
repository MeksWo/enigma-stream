const dns = require('dns');
const http = require('http');
const https = require('https');
const net = require('net');
const zlib = require('zlib');
const crypto = require('crypto');

const DEFAULT_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36';
const BLOCKED_SINKHOLE_IPS = new Set([
  '36.86.63.185',
  '195.35.23.222',
  '162.4.84.239',
  '114.125.0.0',
  '202.3.218.140',
  '127.0.0.1',
  '0.0.0.0'
]);

const dohCache = new Map();
const dohInFlight = new Map();

async function resolveDoH(hostname) {
  if (!hostname || /^\d+\.\d+\.\d+\.\d+$/.test(hostname) || hostname === 'localhost' || hostname === '127.0.0.1') {
    return null;
  }
  const cached = dohCache.get(hostname);
  if (cached && (Date.now() - cached.ts < 30 * 60 * 1000)) return cached.ip;
  if (dohInFlight.has(hostname)) return dohInFlight.get(hostname);

  const task = (async () => {
    for (const ep of [
      `https://dns.google/resolve?name=${encodeURIComponent(hostname)}&type=A`,
      `https://cloudflare-dns.com/dns-query?name=${encodeURIComponent(hostname)}&type=A`
    ]) {
      try {
        const res = await global.fetch(ep, {
          headers: { Accept: 'application/dns-json' },
          signal: AbortSignal.timeout(3000)
        });
        if (!res.ok) continue;
        const json = await res.json();
        const ip = (json.Answer || []).find(a => a.type === 1 && a.data && !BLOCKED_SINKHOLE_IPS.has(a.data) && !isBlockedProxyHost(a.data))?.data;
        if (ip) {
          dohCache.set(hostname, { ip, ts: Date.now() });
          if (dohCache.size > 500) {
            const oldestHost = dohCache.keys().next().value;
            if (oldestHost !== undefined) dohCache.delete(oldestHost);
          }
          return ip;
        }
      } catch {}
    }
    return null;
  })().finally(() => dohInFlight.delete(hostname));

  dohInFlight.set(hostname, task);
  return task;
}

function smartLookup(hostname, options, callback) {
  if (typeof options === 'function') {
    callback = options;
    options = {};
  }
  if (!hostname || net.isIP(hostname) || hostname === 'localhost') {
    return dns.lookup(hostname, options, callback);
  }
  const finishOsLookup = () => dns.lookup(hostname, options, (err, addr, family) => {
    if (err) return callback(err);
    if (options && options.all && Array.isArray(addr)) {
      const safe = addr.filter(item => item?.address && !isBlockedProxyHost(item.address));
      if (!safe.length) return callback(new Error('Blocked private DNS resolution: ' + hostname));
      return callback(null, safe);
    }
    if (addr && isBlockedProxyHost(addr)) {
      return callback(new Error('Blocked private DNS resolution: ' + hostname));
    }
    return callback(null, addr, family);
  });
  // Always prefer clean DoH over ISP-poisoned OS DNS (instant from 30m cache after first hit)
  resolveDoH(hostname).then((cleanIp) => {
    if (cleanIp && !isBlockedProxyHost(cleanIp)) {
      if (options && options.all) return callback(null, [{ address: cleanIp, family: 4 }]);
      return callback(null, cleanIp, 4);
    }
    finishOsLookup();
  }).catch(() => finishOsLookup());
}

const httpAgent = new http.Agent({ keepAlive: true, keepAliveMsecs: 3000, maxSockets: 64, maxFreeSockets: 32, scheduling: 'lifo', lookup: smartLookup });
const httpsAgent = new https.Agent({ keepAlive: true, keepAliveMsecs: 3000, maxSockets: 64, maxFreeSockets: 32, scheduling: 'lifo', lookup: smartLookup });

function isBlockedProxyHost(hostname) {
  const h = String(hostname || '').trim().toLowerCase().replace(/^\[|\]$/g, '');
  if (!h || h === 'localhost' || h === '0.0.0.0' || h.endsWith('.localhost') || h.endsWith('.local') || h.endsWith('.internal')) return true;
  if (h === '::1' || h === '::') return true;
  let v4 = '';
  if (h.startsWith('::ffff:')) {
    const rest = h.slice(7);
    if (net.isIPv4(rest)) {
      v4 = rest;
    } else if (/^[0-9a-f]{1,4}:[0-9a-f]{1,4}$/i.test(rest)) {
      const parts = rest.split(':');
      const hi = parseInt(parts[0], 16);
      const lo = parseInt(parts[1], 16);
      v4 = `${(hi >> 8) & 0xFF}.${hi & 0xFF}.${(lo >> 8) & 0xFF}.${lo & 0xFF}`;
    }
  }
  const checkV4 = v4 || h;
  if (net.isIPv4(checkV4)) {
    const [a, b] = checkV4.split('.').map(Number);
    if (a === 0 || a === 10 || a === 127) return true;
    if (a === 169 && b === 254) return true;
    if (a === 172 && b >= 16 && b <= 31) return true;
    if (a === 192 && b === 168) return true;
    if (a === 100 && b >= 64 && b <= 127) return true;
    return false;
  }
  if (net.isIPv6(h)) {
    return h.startsWith('::') || /^(?:fe[89ab]|fc|fd|ff|0+:)/i.test(h);
  }
  return false;
}

function smartRequest(urlStr, opts = {}, redirects = 6) {
  return new Promise((resolve, reject) => {
    let u;
    try {
      u = new URL(urlStr);
    } catch (e) {
      return reject(e);
    }
    if (u.protocol !== 'http:' && u.protocol !== 'https:') {
      return reject(new Error('Unsupported protocol: ' + u.protocol));
    }
    if (!opts.allowLocal && isBlockedProxyHost(u.hostname)) {
      return reject(new Error('Blocked proxy host: ' + u.hostname));
    }

    const method = (opts.method || 'GET').toUpperCase();
    const headers = Object.assign({
      'User-Agent': DEFAULT_UA,
      'Accept-Encoding': opts.identity ? 'identity' : 'gzip, deflate, br'
    }, opts.headers || {});

    let timedOut = false;
    let aborted = false;
    let settled = false;

    const lib = u.protocol === 'http:' ? http : https;
    const req = lib.request(u, {
      method,
      agent: u.protocol === 'http:' ? httpAgent : httpsAgent,
      headers,
      rejectUnauthorized: opts.insecure ? false : true
    }, (res) => {
      if (!opts.noRedirect && [301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location && redirects > 0) {
        res.resume();
        let nextUrl;
        try {
          nextUrl = new URL(res.headers.location, urlStr).toString();
        } catch (err) {
          settled = true;
          return reject(err);
        }
        const nextOpts = (res.statusCode === 303 || ((res.statusCode === 301 || res.statusCode === 302) && method === 'POST'))
          ? { ...opts, method: 'GET', body: undefined }
          : opts;
        settled = true;
        return smartRequest(nextUrl, nextOpts, redirects - 1).then(resolve, reject);
      }

      const enc = (res.headers['content-encoding'] || '').toLowerCase();
      let stream = res;
      if (enc === 'gzip') stream = res.pipe(zlib.createGunzip());
      else if (enc === 'deflate') stream = res.pipe(zlib.createInflate());
      else if (enc === 'br') stream = res.pipe(zlib.createBrotliDecompress());
      if (stream !== res) {
        res.on('error', e => { try { stream.destroy(e); } catch {} });
      }

      const chunks = [];
      let total = 0;
      let hitCap = false;
      const maxBytes = opts.maxBytes || 4 * 1024 * 1024;
      const finish = (fromClose = false) => {
        if (settled) return;
        if (timedOut || aborted || (fromClose && !res.complete && !hitCap)) {
          settled = true;
          return reject(new Error(timedOut ? 'HTTP timeout' : (aborted ? 'Aborted' : 'Upstream truncated')));
        }
        settled = true;
        resolve({ status: res.statusCode, headers: res.headers, url: urlStr, body: Buffer.concat(chunks) });
      };

      stream.on('data', c => {
        chunks.push(c);
        total += c.length;
        if (total > maxBytes) {
          hitCap = true;
          res.destroy();
          try { stream.destroy(); } catch {}
          finish();
        }
      });
      stream.on('end', () => finish(false));
      stream.on('close', () => finish(true));
      stream.on('error', e => {
        if (!settled) {
          settled = true;
          reject(e);
        }
      });
    });

    const abortHandler = () => {
      aborted = true;
      req.destroy(new Error('Aborted'));
    };
    if (opts.signal) {
      if (opts.signal.aborted) return abortHandler();
      opts.signal.addEventListener('abort', abortHandler, { once: true });
    }

    req.on('error', e => {
      if (opts.signal) opts.signal.removeEventListener('abort', abortHandler);
      if (!settled) {
        settled = true;
        reject(e);
      }
    });
    req.on('close', () => {
      if (opts.signal) opts.signal.removeEventListener('abort', abortHandler);
    });

    req.setTimeout(opts.timeoutMs || 10000, () => {
      timedOut = true;
      req.destroy(new Error('HTTP timeout'));
    });
    if (opts.body !== undefined && opts.body !== null) {
      req.write(typeof opts.body === 'string' || Buffer.isBuffer(opts.body) ? opts.body : String(opts.body));
    }
    req.end();
  });
}

async function smartFetch(input, init = {}) {
  const urlStr = typeof input === 'string' ? input : input.url;
  const hdrs = {};
  if (init.headers) {
    if (typeof init.headers.forEach === 'function') init.headers.forEach((v, k) => { hdrs[k] = v; });
    else Object.assign(hdrs, init.headers);
  }
  const r = await smartRequest(urlStr, {
    method: init.method,
    headers: hdrs,
    body: init.body,
    signal: init.signal,
    timeoutMs: init.timeoutMs || 10000
  });
  const respHeaders = new Headers();
  for (const [k, v] of Object.entries(r.headers)) {
    if (Array.isArray(v)) v.forEach(vv => respHeaders.append(k, vv));
    else if (v !== undefined) respHeaders.set(k, String(v));
  }
  return {
    ok: r.status >= 200 && r.status < 300,
    status: r.status,
    statusText: '',
    url: r.url || urlStr,
    headers: respHeaders,
    text: async () => r.body.toString('utf8'),
    json: async () => JSON.parse(r.body.toString('utf8')),
    arrayBuffer: async () => r.body.buffer.slice(r.body.byteOffset, r.body.byteOffset + r.body.byteLength)
  };
}

// Header token registry for clean /api/proxy URLs (keeps query strings compact)
const proxyHeaderStore = new Map();
function registerProxyHeaders(headersObj) {
  if (!headersObj || typeof headersObj !== 'object' || Object.keys(headersObj).length === 0) return '';
  const clean = {};
  for (const [k, v] of Object.entries(headersObj)) {
    if (v !== undefined && v !== null && String(v).trim() !== '') {
      clean[k] = String(v);
    }
  }
  if (Object.keys(clean).length === 0) return '';
  const canonical = JSON.stringify(clean);
  const hid = crypto.createHash('sha1').update(canonical).digest('hex').slice(0, 12);
  proxyHeaderStore.set(hid, clean);
  if (proxyHeaderStore.size > 800) {
    const firstKey = proxyHeaderStore.keys().next().value;
    if (firstKey) proxyHeaderStore.delete(firstKey);
  }
  return hid;
}

function getProxyHeaders(hid, fallbackB64) {
  if (hid && proxyHeaderStore.has(hid)) {
    const val = proxyHeaderStore.get(hid);
    proxyHeaderStore.delete(hid);
    proxyHeaderStore.set(hid, val);
    return { ...val };
  }
  if (fallbackB64) {
    try {
      return JSON.parse(Buffer.from(fallbackB64, 'base64url').toString('utf8'));
    } catch {}
  }
  return {};
}

const TS_AUDIO_STREAM_TYPES = new Set([0x03, 0x04, 0x0F, 0x11, 0x81, 0x87]);
const TS_VIDEO_STREAM_TYPES = new Set([0x01, 0x02, 0x1B, 0x24]);

function mpegPsiCrc32(buf) {
  let crc = 0xFFFFFFFF;
  for (let i = 0; i < buf.length; i++) {
    crc ^= buf[i] << 24;
    for (let b = 0; b < 8; b++) crc = (crc & 0x80000000) ? ((crc << 1) ^ 0x04C11DB7) : (crc << 1);
  }
  return crc >>> 0;
}

function decodeH264SpsSize(rbsp) {
  let bitPos = 0;
  const readBits = (n) => {
    let v = 0;
    for (let i = 0; i < n; i++) {
      const byteIdx = bitPos >> 3, bitIdx = 7 - (bitPos & 7);
      if (byteIdx >= rbsp.length) return 0;
      v = (v << 1) | ((rbsp[byteIdx] >> bitIdx) & 1);
      bitPos++;
    }
    return v;
  };
  const readUE = () => {
    let zeros = 0;
    while (zeros < 32 && readBits(1) === 0) zeros++;
    return zeros === 0 ? 0 : ((1 << zeros) - 1) + readBits(zeros);
  };
  const readSE = () => { const u = readUE(); return (u & 1) ? (u + 1) >> 1 : -(u >> 1); };
  try {
    const profile_idc = readBits(8);
    readBits(16);
    readUE();
    if ([100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135].includes(profile_idc)) {
      const chroma = readUE();
      if (chroma === 3) readBits(1);
      readUE(); readUE(); readBits(1);
      if (readBits(1)) {
        const cnt = chroma !== 3 ? 8 : 12;
        for (let i = 0; i < cnt; i++) {
          if (readBits(1)) {
            const sz = i < 6 ? 16 : 64;
            let last = 8, next = 8;
            for (let j = 0; j < sz; j++) { if (next !== 0) next = (last + readSE() + 256) % 256; last = next === 0 ? last : next; }
          }
        }
      }
    }
    readUE();
    const poc = readUE();
    if (poc === 0) readUE();
    else if (poc === 1) { readBits(1); readSE(); readSE(); const n = readUE(); for (let i = 0; i < n; i++) readSE(); }
    readUE(); readBits(1);
    const picW = readUE(), picH = readUE(), frameMbsOnly = readBits(1);
    if (!frameMbsOnly) readBits(1);
    readBits(1);
    let cl = 0, cr = 0, ct = 0, cb = 0;
    if (readBits(1)) { cl = readUE(); cr = readUE(); ct = readUE(); cb = readUE(); }
    const width = (picW + 1) * 16 - (cl + cr) * 2;
    const height = (2 - frameMbsOnly) * (picH + 1) * 16 - (ct + cb) * 2;
    if (width >= 160 && width <= 8192 && height >= 90 && height <= 4320) return { width, height };
    return null;
  } catch {
    return null;
  }
}

function parseH264SpsSizeFromAnnexB(buf) {
  for (let i = 0; i + 8 < buf.length; i++) {
    let scLen = 0;
    if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 1) scLen = 3;
    else if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 0 && buf[i + 3] === 1) scLen = 4;
    if (!scLen) continue;
    if ((buf[i + scLen] & 0x1F) === 7) {
      const raw = [];
      for (let j = i + scLen + 1; j < Math.min(buf.length, i + scLen + 96); j++) {
        if (j + 2 < buf.length && buf[j] === 0 && buf[j + 1] === 0 && buf[j + 2] === 3) {
          raw.push(0, 0); j += 2;
        } else if (j + 2 < buf.length && buf[j] === 0 && buf[j + 1] === 0 && (buf[j + 2] === 1 || buf[j + 2] === 0)) {
          break;
        } else {
          raw.push(buf[j]);
        }
      }
      const dims = decodeH264SpsSize(Buffer.from(raw));
      if (dims) return dims;
    }
  }
  return null;
}

function inspectMpegTsInfo(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 376) return { isTs: false, audioStreams: [], videoStreams: [], dims: null };
  let start = -1;
  for (let i = 0; i + 376 < buf.length; i++) {
    if (buf[i] === 0x47 && buf[i + 188] === 0x47 && buf[i + 376] === 0x47) { start = i; break; }
  }
  if (start < 0) return { isTs: false, audioStreams: [], videoStreams: [], dims: null };
  let pmtPid = null, h264Pid = null;
  const audioStreams = [], videoStreams = [], videoChunks = [];
  for (let off = start; off + 188 <= buf.length; off += 188) {
    if (buf[off] !== 0x47) continue;
    const pusi = (buf[off + 1] & 0x40) !== 0;
    const pid = ((buf[off + 1] & 0x1F) << 8) | buf[off + 2];
    const afc = (buf[off + 3] >> 4) & 0x03;
    if (afc === 0 || afc === 2) continue;
    const p = off + 4 + (afc === 3 ? 1 + buf[off + 4] : 0);
    if (p >= off + 188) continue;
    if (pid === 0 && pusi && !pmtPid) {
      const tbl = p + 1 + buf[p];
      if (tbl + 12 < off + 188 && buf[tbl] === 0x00) {
        const end = Math.min(off + 188, tbl + 3 + (((buf[tbl + 1] & 0x0F) << 8) | buf[tbl + 2]) - 4);
        for (let k = tbl + 8; k + 4 <= end; k += 4) {
          if (buf.readUInt16BE(k) !== 0) { pmtPid = ((buf[k + 2] & 0x1F) << 8) | buf[k + 3]; break; }
        }
      }
    } else if (pmtPid && pid === pmtPid && pusi && audioStreams.length === 0 && videoStreams.length === 0) {
      const tbl = p + 1 + buf[p];
      if (tbl + 12 < off + 188 && buf[tbl] === 0x02) {
        const pil = ((buf[tbl + 10] & 0x0F) << 8) | buf[tbl + 11];
        const end = Math.min(off + 188, tbl + 3 + (((buf[tbl + 1] & 0x0F) << 8) | buf[tbl + 2]) - 4);
        let k = tbl + 12 + pil;
        while (k + 5 <= end) {
          const stype = buf[k], epid = ((buf[k + 1] & 0x1F) << 8) | buf[k + 2], eil = ((buf[k + 3] & 0x0F) << 8) | buf[k + 4];
          let lang = '', d = k + 5;
          const dend = Math.min(end, d + eil);
          while (d + 2 <= dend) {
            if (buf[d] === 0x0A && buf[d + 1] >= 3 && d + 5 <= dend) lang = buf.slice(d + 2, d + 5).toString('ascii').toLowerCase();
            d += 2 + buf[d + 1];
          }
          if (TS_AUDIO_STREAM_TYPES.has(stype)) audioStreams.push({ pid: epid, stype, lang });
          else if (TS_VIDEO_STREAM_TYPES.has(stype)) {
            videoStreams.push({ pid: epid, stype, lang });
            if (stype === 0x1B && !h264Pid) h264Pid = epid;
          }
          k += 5 + eil;
        }
      }
    } else if (h264Pid && pid === h264Pid && videoChunks.length < 32) {
      videoChunks.push(buf.slice(p, off + 188));
    }
  }
  const dims = videoChunks.length > 0 ? parseH264SpsSizeFromAnnexB(Buffer.concat(videoChunks)) : null;
  return { isTs: true, audioStreams, videoStreams, dims };
}

function filterMpegTsAudioPids(buf, targetPid, dropPidSet) {
  if (!Buffer.isBuffer(buf) || buf.length < 188) return buf;
  let start = -1;
  for (let i = 0; i + 376 < buf.length; i++) {
    if (buf[i] === 0x47 && buf[i + 188] === 0x47 && buf[i + 376] === 0x47) { start = i; break; }
  }
  if (start < 0) return buf;
  let pmtPid = null;
  const esEntries = [];
  for (let off = start; off + 188 <= buf.length; off += 188) {
    if (buf[off] !== 0x47) continue;
    const pusi = (buf[off + 1] & 0x40) !== 0;
    const pid = ((buf[off + 1] & 0x1F) << 8) | buf[off + 2];
    const afc = (buf[off + 3] >> 4) & 0x03;
    if (afc === 0 || afc === 2) continue;
    const p = off + 4 + (afc === 3 ? 1 + buf[off + 4] : 0);
    if (p >= off + 188) continue;
    if (pid === 0 && pusi && !pmtPid) {
      const tbl = p + 1 + buf[p];
      if (tbl + 12 < off + 188 && buf[tbl] === 0x00) {
        const end = Math.min(off + 188, tbl + 3 + (((buf[tbl + 1] & 0x0F) << 8) | buf[tbl + 2]) - 4);
        for (let k = tbl + 8; k + 4 <= end; k += 4) {
          if (buf.readUInt16BE(k) !== 0) { pmtPid = ((buf[k + 2] & 0x1F) << 8) | buf[k + 3]; break; }
        }
      }
    } else if (pmtPid && pid === pmtPid && pusi) {
      const tbl = p + 1 + buf[p];
      if (tbl + 12 < off + 188 && buf[tbl] === 0x02) {
        const pil = ((buf[tbl + 10] & 0x0F) << 8) | buf[tbl + 11];
        const end = Math.min(off + 188, tbl + 3 + (((buf[tbl + 1] & 0x0F) << 8) | buf[tbl + 2]) - 4);
        let k = tbl + 12 + pil;
        while (k + 5 <= end) {
          const stype = buf[k], epid = ((buf[k + 1] & 0x1F) << 8) | buf[k + 2], eil = ((buf[k + 3] & 0x0F) << 8) | buf[k + 4];
          esEntries.push({ pid: epid, isAudio: TS_AUDIO_STREAM_TYPES.has(stype), absStart: k, absEnd: k + 5 + eil });
          k += 5 + eil;
        }
        break;
      }
    }
  }
  const dropSet = new Set(dropPidSet || []);
  const auds = esEntries.filter(e => e.isAudio);
  if (auds.length > 0 && auds.some(a => a.pid === targetPid)) {
    for (const a of auds) if (a.pid !== targetPid) dropSet.add(a.pid);
  }
  if (dropSet.size === 0) return buf;
  const keepEs = esEntries.filter(e => !dropSet.has(e.pid));
  const outChunks = [];
  for (let off = start; off + 188 <= buf.length; off += 188) {
    if (buf[off] !== 0x47) continue;
    const pid = ((buf[off + 1] & 0x1F) << 8) | buf[off + 2];
    if (dropSet.has(pid)) continue;
    const pkt = Buffer.from(buf.slice(off, off + 188));
    const pusi = (pkt[1] & 0x40) !== 0;
    if (pmtPid && pid === pmtPid && pusi && keepEs.length > 0) {
      const afc = (pkt[3] >> 4) & 0x03;
      const p = 4 + (afc === 3 ? 1 + pkt[4] : 0);
      const tbl = p + 1 + pkt[p];
      if (tbl + 12 < 188 && pkt[tbl] === 0x02) {
        const pil = ((pkt[tbl + 10] & 0x0F) << 8) | pkt[tbl + 11];
        const hdr = pkt.slice(tbl, tbl + 12 + pil);
        const newBody = Buffer.concat([hdr, ...keepEs.map(e => buf.slice(e.absStart, e.absEnd))]);
        const newSecLen = newBody.length - 3 + 4;
        newBody[1] = (newBody[1] & 0xF0) | ((newSecLen >> 8) & 0x0F);
        newBody[2] = newSecLen & 0xFF;
        const maxLen = 188 - tbl;
        if (newBody.length + 4 <= maxLen) {
          const fullSec = Buffer.alloc(maxLen, 0xFF);
          newBody.copy(fullSec, 0);
          fullSec.writeUInt32BE(mpegPsiCrc32(newBody), newBody.length);
          fullSec.copy(pkt, tbl);
        }
      }
    }
    outChunks.push(pkt);
  }
  return outChunks.length > 0 ? Buffer.concat(outChunks) : buf;
}

function makeProxyUrl(targetUrl, headersOrHid, extra = {}) {
  const hid = typeof headersOrHid === 'string' ? headersOrHid : registerProxyHeaders(headersOrHid);
  let out = `/api/proxy?url=${encodeURIComponent(targetUrl)}`;
  if (hid) out += `&hid=${encodeURIComponent(hid)}`;
  if (extra.seg) out += '&seg=1';
  if (extra.forceHls) out += '&hls=1';
  if (extra.orig) out += `&orig=${encodeURIComponent(extra.orig)}`;
  if (extra.tspid) out += `&tspid=${encodeURIComponent(extra.tspid)}`;
  if (extra.tsdrop) out += `&tsdrop=${encodeURIComponent(extra.tsdrop)}`;
  return out;
}

const ORIG_AUDIO_ALIASES = {
  ja: ['japanese', 'jpn', 'ja', 'jap', 'japonais', 'japonaise', '日本語'],
  ko: ['korean', 'kor', 'ko', 'coreen', 'coreenne', '한국어'],
  zh: ['chinese', 'mandarin', 'cantonese', 'zho', 'chi', 'zh', 'chinois', 'chinoise', '中文', '普通话'],
  en: ['english', 'eng', 'en', 'anglais', 'anglaise'],
  id: ['indonesian', 'indo', 'ind', 'id', 'indonesien', 'indonesienne'],
  th: ['thai', 'tha', 'th', 'thailandais', 'thailandaise'],
  hi: ['hindi', 'hin', 'hi'],
  fr: ['french', 'fra', 'fre', 'fr', 'francais', 'francaise'],
  es: ['spanish', 'spa', 'es', 'espagnol', 'espagnole', 'castellano', 'latino'],
  de: ['german', 'deu', 'ger', 'de', 'allemand', 'allemande', 'deutsch'],
  it: ['italian', 'ita', 'it', 'italien', 'italienne', 'italiano'],
  pt: ['portuguese', 'por', 'pt', 'portugais', 'portugaise', 'portugues'],
  ru: ['russian', 'rus', 'ru', 'russe', 'russkiy'],
  tr: ['turkish', 'tur', 'tr', 'turc', 'turque', 'turkce'],
  ar: ['arabic', 'ara', 'ar', 'arabe'],
  pl: ['polish', 'pol', 'pl', 'polonais'],
  nl: ['dutch', 'nld', 'dut', 'nl', 'neerlandais', 'hollandais'],
  sv: ['swedish', 'swe', 'sv', 'suedois'],
  vi: ['vietnamese', 'vie', 'vi', 'vietnamien'],
  tl: ['tagalog', 'filipino', 'tgl', 'fil', 'tl']
};

function normAudioLabel(label) {
  return String(label || '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();
}

function matchesAudioLang(label, targetIso, allowVoFallback = false) {
  if (!label || !targetIso) return false;
  const iso = String(targetIso).trim().toLowerCase();
  const norm = normAudioLabel(label);
  const aliases = ORIG_AUDIO_ALIASES[iso] || [iso];
  const directHit = aliases.some((a) => {
    const na = normAudioLabel(a);
    if (!na) return false;
    if (/[^\x00-\x7f]/.test(na)) return String(label).includes(a) || norm.includes(na);
    const escNa = na.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    return new RegExp(`\\b${escNa}\\b`, 'i').test(norm);
  });
  if (directHit) return true;
  if (allowVoFallback && iso !== 'fr') {
    const looksDub = /\b(vf|vff|vfq|french|francais|fra|fre|dub|dubbed|hindi|hin|tamil|tam|telugu|tel)\b/i.test(norm);
    if (!looksDub && /\b(vo|v\.o\.|original|vost|vostfr|ost)\b/i.test(norm)) return true;
  }
  return false;
}

function setHlsAttr(line, key, val) {
  const re = new RegExp(`(^|,)${key}=[^,]*`, 'i');
  if (re.test(line)) return line.replace(re, `$1${key}=${val}`);
  return `${line},${key}=${val}`;
}

function rewriteHlsPlaylist(text, baseUrl, hid, origLang = '', tsOpts = {}) {
  const isMediaPlaylist = text.includes('#EXTINF') || text.includes('#EXT-X-BYTERANGE');
  let lines = text.split('\n').map(raw => raw.replace(/\r$/, ''));

  if (!isMediaPlaylist && text.includes('#EXT-X-MEDIA:')) {
    // Strip embedded master subtitle playlists whose URIs point directly to .vtt (causes HLS.js levelParsingError)
    lines = lines.filter(line => !(line.startsWith('#EXT-X-MEDIA:') && /TYPE=SUBTITLES/i.test(line)));
    lines = lines.map(line => (
      line.startsWith('#EXT-X-STREAM-INF:')
        ? line.replace(/,?SUBTITLES="[^"]*"/gi, '').replace(/^#EXT-X-STREAM-INF:,/, '#EXT-X-STREAM-INF:')
        : line
    ));
  }

  if (origLang && !isMediaPlaylist && text.includes('#EXT-X-MEDIA:')) {
    const groupBestOrigIdx = new Map();
    const audioLineIndices = [];
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (!line.startsWith('#EXT-X-MEDIA:') || !/TYPE=AUDIO/i.test(line)) continue;
      audioLineIndices.push(i);
      const g = (line.match(/GROUP-ID="([^"]+)"/i) || [])[1] || 'default';
      const label = `${(line.match(/NAME="([^"]+)"/i) || [])[1] || ''} ${(line.match(/LANGUAGE="([^"]+)"/i) || [])[1] || ''}`;
      if (!groupBestOrigIdx.has(g) && matchesAudioLang(label, origLang, false)) {
        groupBestOrigIdx.set(g, i);
      }
    }
    for (const i of audioLineIndices) {
      const line = lines[i];
      const g = (line.match(/GROUP-ID="([^"]+)"/i) || [])[1] || 'default';
      if (groupBestOrigIdx.has(g)) continue;
      const label = `${(line.match(/NAME="([^"]+)"/i) || [])[1] || ''} ${(line.match(/LANGUAGE="([^"]+)"/i) || [])[1] || ''}`;
      if (matchesAudioLang(label, origLang, true)) {
        groupBestOrigIdx.set(g, i);
      }
    }
    if (groupBestOrigIdx.size > 0) {
      const updated = lines.map((line, i) => {
        if (!line.startsWith('#EXT-X-MEDIA:') || !/TYPE=AUDIO/i.test(line)) return line;
        const g = (line.match(/GROUP-ID="([^"]+)"/i) || [])[1] || 'default';
        if (!groupBestOrigIdx.has(g)) return line;
        if (groupBestOrigIdx.get(g) === i) {
          return setHlsAttr(setHlsAttr(line, 'DEFAULT', 'YES'), 'AUTOSELECT', 'YES');
        }
        return setHlsAttr(setHlsAttr(line, 'DEFAULT', 'NO'), 'AUTOSELECT', 'NO');
      });
      // Place each group's Original Audio track first in manifest order so index 0 is always Original Audio
      const reordered = [];
      const emittedAudioGroups = new Set();
      for (let i = 0; i < updated.length; i++) {
        const line = updated[i];
        if (!line.startsWith('#EXT-X-MEDIA:') || !/TYPE=AUDIO/i.test(line)) {
          reordered.push(line);
          continue;
        }
        const g = (line.match(/GROUP-ID="([^"]+)"/i) || [])[1] || 'default';
        if (!groupBestOrigIdx.has(g)) {
          reordered.push(line);
          continue;
        }
        if (emittedAudioGroups.has(g)) continue;
        emittedAudioGroups.add(g);
        const origIdx = groupBestOrigIdx.get(g);
        reordered.push(updated[origIdx]);
        for (let j = 0; j < updated.length; j++) {
          if (j === origIdx) continue;
          const l2 = updated[j];
          if (l2.startsWith('#EXT-X-MEDIA:') && /TYPE=AUDIO/i.test(l2) && ((l2.match(/GROUP-ID="([^"]+)"/i) || [])[1] || 'default') === g) {
            reordered.push(l2);
          }
        }
      }
      lines = reordered;
    }
  }

  const segTsOpts = {
    tspid: tsOpts?.tspid || '',
    tsdrop: tsOpts?.tsdrop || ''
  };
  return lines.map((line) => {
    const trimmed = line.trim();
    if (!trimmed) return line;
    if (trimmed.startsWith('#')) {
      return line.replace(/URI="([^"]+)"/g, (_, uri) => {
        if (!/^https?:/i.test(uri) && /^[a-z][a-z0-9+.-]*:/i.test(uri)) {
          return `URI="${uri}"`;
        }
        try {
          const abs = new URL(uri, baseUrl).toString();
          return `URI="${makeProxyUrl(abs, hid, { orig: origLang, ...segTsOpts })}"`;
        } catch {
          return `URI="${uri}"`;
        }
      });
    }
    try {
      const abs = new URL(trimmed, baseUrl).toString();
      return makeProxyUrl(abs, hid, { seg: isMediaPlaylist, orig: isMediaPlaylist ? '' : origLang, ...segTsOpts });
    } catch {
      return line;
    }
  }).join('\n');
}

const hlsPlaylistCache = new Map();
const rawPlaylistCache = new Map();
const rawPlaylistInFlight = new Map();
const warmSegCache = new Map();
const warmSegInFlight = new Map();
const MAX_WARM_SEG_BYTES = 4 * 1024 * 1024;

function makePlaylistCacheKey(urlStr, resolvedHid, origLang = '', tsPidParam = 0, tsDropParam = '') {
  return `${urlStr}|${resolvedHid}|${origLang}|${tsPidParam || 0}|${tsDropParam || ''}`;
}

function setHlsPlaylistCache(pCacheKey, body) {
  if (!pCacheKey || !body) return;
  hlsPlaylistCache.set(pCacheKey, { ts: Date.now(), body });
  if (hlsPlaylistCache.size > 40) {
    const oldest = hlsPlaylistCache.keys().next().value;
    if (oldest) hlsPlaylistCache.delete(oldest);
  }
}

function cacheRawPlaylist(urlStr, text, finalUrl = urlStr) {
  if (!urlStr || !text || text.length > 512 * 1024 || !text.includes('#EXTM3U')) return;
  rawPlaylistCache.set(urlStr, { ts: Date.now(), text, finalUrl: finalUrl || urlStr });
  if (rawPlaylistCache.size > 48) {
    const oldest = rawPlaylistCache.keys().next().value;
    if (oldest) rawPlaylistCache.delete(oldest);
  }
}

function clearDohCaches() {
  hlsPlaylistCache.clear();
  rawPlaylistCache.clear();
  rawPlaylistInFlight.clear();
  warmSegCache.clear();
  warmSegInFlight.clear();
}

function serveRewrittenPlaylist(res, text, target, resolvedHid, origLang, pCacheKey, tsOpts = {}) {
  cacheRawPlaylist(target, text, target);
  const rewritten = rewriteHlsPlaylist(text, target, resolvedHid, origLang, tsOpts);
  setHlsPlaylistCache(pCacheKey, rewritten);
  res.writeHead(200, {
    'Content-Type': 'application/vnd.apple.mpegurl; charset=utf-8',
    'Access-Control-Allow-Origin': '*',
    'Cache-Control': 'no-cache'
  });
  res.end(rewritten);
}

function stripDecoyTsPrefix(payload) {
  const startsFake = payload.length >= 4 && payload[0] !== 0x47 && (
    (payload[0] === 0x89 && payload[1] === 0x50 && payload[2] === 0x4E && payload[3] === 0x47) ||
    (payload[0] === 0x47 && payload[1] === 0x49 && payload[2] === 0x46) ||
    (payload[0] === 0xFF && payload[1] === 0xD8 && payload[2] === 0xFF) ||
    (payload[0] === 0x52 && payload[1] === 0x49 && payload[2] === 0x46 && payload[3] === 0x46) ||
    (payload[0] === 0x42 && payload[1] === 0x4D)
  );
  if (!startsFake) return { buf: payload, stripped: false };
  const limit = Math.min(payload.length - 377, 1536);
  for (let i = 1; i < limit; i++) {
    if (payload[i] === 0x47 && payload[i + 188] === 0x47 && payload[i + 376] === 0x47) {
      return { buf: payload.slice(i), stripped: true };
    }
  }
  return { buf: payload, stripped: false };
}

function setSingleWarmSeg(urlStr, buf, contentType) {
  if (!urlStr || !buf || buf.length < 188 || buf.length > MAX_WARM_SEG_BYTES) return;
  warmSegCache.clear();
  warmSegCache.set(urlStr, { ts: Date.now(), buf, contentType });
}

function startRawPlaylistFetch(urlStr, headers, timeoutMs = 11500) {
  const cached = rawPlaylistCache.get(urlStr);
  if (cached && (Date.now() - cached.ts < 60000)) {
    return Promise.resolve({ status: 200, text: cached.text, finalUrl: cached.finalUrl || urlStr });
  }
  const existing = rawPlaylistInFlight.get(urlStr);
  if (existing) return existing;

  const p = (async () => {
    try {
      const r = await smartRequest(urlStr, { headers, maxBytes: 512 * 1024, timeoutMs });
      if (r.status >= 200 && r.status < 300 && r.body && r.body.length < 500 * 1024) {
        const txt = r.body.toString('utf8');
        if (txt.includes('#EXTM3U')) {
          const finalUrl = r.url || urlStr;
          cacheRawPlaylist(urlStr, txt, finalUrl);
          return { status: r.status, text: txt, finalUrl };
        }
      }
      return { status: r.status || 0, text: '', finalUrl: urlStr };
    } catch {
      return { status: 0, text: '', finalUrl: urlStr };
    } finally {
      if (rawPlaylistInFlight.get(urlStr) === p) {
        rawPlaylistInFlight.delete(urlStr);
      }
    }
  })();

  rawPlaylistInFlight.set(urlStr, p);
  return p;
}

async function fetchRawPlaylistCached(urlStr, headers, timeoutMs = 4500) {
  const cached = rawPlaylistCache.get(urlStr);
  if (cached && (Date.now() - cached.ts < 60000)) return { text: cached.text, finalUrl: cached.finalUrl || urlStr };
  let timer;
  const res = await Promise.race([
    startRawPlaylistFetch(urlStr, headers, Math.max(timeoutMs, 11500)),
    new Promise(r => { timer = setTimeout(() => r(null), timeoutMs); })
  ]);
  clearTimeout(timer);
  return res?.text ? { text: res.text, finalUrl: res.finalUrl || urlStr } : null;
}

async function warmStreamFirstSegment(localProxyUrl) {
  try {
    if (!localProxyUrl || !localProxyUrl.includes('/api/proxy')) return false;
    const u = new URL(localProxyUrl, 'http://127.0.0.1');
    const urlStr = u.searchParams.get('url');
    const hid = u.searchParams.get('hid') || '';
    const hParam = u.searchParams.get('h') || '';
    const origLang = u.searchParams.get('orig') || '';
    if (!urlStr || !urlStr.startsWith('http')) return false;

    const customHeaders = getProxyHeaders(hid, hParam);
    const resolvedHid = hid || registerProxyHeaders(customHeaders);
    const masterRes = await fetchRawPlaylistCached(urlStr, customHeaders, 4000);
    if (!masterRes?.text) return false;
    const masterTxt = masterRes.text;
    const masterBase = masterRes.finalUrl || urlStr;

    setHlsPlaylistCache(
      makePlaylistCacheKey(urlStr, resolvedHid, origLang),
      rewriteHlsPlaylist(masterTxt, masterBase, resolvedHid, origLang)
    );

    let childUrl = masterBase;
    let childTxt = masterTxt;
    const warmPromises = [];
    if (masterTxt.includes('#EXT-X-STREAM-INF')) {
      // Pick highest sub-playlist matching preferred quality <= 1080p
      let bestUri = '';
      let bestH = -1;
      let fallbackUri = '';
      const lines = masterTxt.split(/\r?\n/);
      for (let i = 0; i < lines.length; i++) {
        const line = lines[i].trim();
        if (line.startsWith('#EXT-X-MEDIA:') && line.includes('TYPE=AUDIO')) {
          const uriM = line.match(/URI="([^"]+)"/);
          const langM = line.match(/LANGUAGE="([^"]+)"/);
          const nameM = line.match(/NAME="([^"]+)"/);
          const langStr = `${langM?.[1] || ''} ${nameM?.[1] || ''}`;
          if (uriM?.[1] && origLang && matchesAudioLang(langStr, origLang)) {
            try {
              const absAud = new URL(uriM[1], masterBase).toString();
              warmPromises.push(
                fetchRawPlaylistCached(absAud, customHeaders, 3500).then((aRes) => {
                  if (aRes?.text) {
                    setHlsPlaylistCache(
                      makePlaylistCacheKey(absAud, resolvedHid, origLang),
                      rewriteHlsPlaylist(aRes.text, aRes.finalUrl || absAud, resolvedHid, origLang)
                    );
                  }
                }).catch(() => {})
              );
            } catch {}
          }
        } else if (line.startsWith('#EXT-X-STREAM-INF:')) {
          const nextLine = (lines[i + 1] || '').trim();
          if (nextLine && !nextLine.startsWith('#')) {
            if (!fallbackUri) fallbackUri = nextLine;
            const rm = line.match(/RESOLUTION=(\d+)x(\d+)/i);
            const h = rm ? parseInt(rm[2], 10) : 0;
            if (h <= 1080 && h > bestH) {
              bestH = h;
              bestUri = nextLine;
            }
          }
        }
      }
      const pick = bestUri || fallbackUri;
      if (pick) {
        childUrl = new URL(pick, masterBase).toString();
        const childRes = await fetchRawPlaylistCached(childUrl, customHeaders, 11500);
        childTxt = childRes?.text || '';
        const childBase = childRes?.finalUrl || childUrl;
        if (childTxt) {
          setHlsPlaylistCache(
            makePlaylistCacheKey(childUrl, resolvedHid, origLang),
            rewriteHlsPlaylist(childTxt, childBase, resolvedHid, origLang)
          );
          childUrl = childBase;
        }
      }
    }
    if (warmPromises.length) await Promise.allSettled(warmPromises);

    if (!childTxt) return false;
    const firstSegLine = childTxt.split(/\r?\n/).map(l => l.trim()).find(l => l && !l.startsWith('#'));
    if (!firstSegLine) return false;
    const segUrl = new URL(firstSegLine, childUrl).toString();
    const existingSeg = warmSegCache.get(segUrl);
    if (existingSeg && (Date.now() - existingSeg.ts < 25000)) return true;
    if (warmSegInFlight.has(segUrl)) return await warmSegInFlight.get(segUrl);

    const segPromise = (async () => {
      try {
        const segRes = await smartRequest(segUrl, { headers: { ...customHeaders, 'Accept-Encoding': 'identity' }, maxBytes: MAX_WARM_SEG_BYTES + 1024, timeoutMs: 3500 });
        if (segRes.status >= 200 && segRes.status < 300 && segRes.body && segRes.body.length >= 188 && segRes.body.length <= MAX_WARM_SEG_BYTES) {
          const ct = String(segRes.headers['content-type'] || '').toLowerCase();
          const isInit = /\.(m4s|mp4|aac|vtt|webvtt)(\?|$)/i.test(segUrl) || ct.includes('mp4');
          const finalBuf = isInit ? segRes.body : stripDecoyTsPrefix(segRes.body).buf;
          setSingleWarmSeg(segUrl, finalBuf, isInit ? (ct || 'video/mp4') : 'video/mp2t');
          return true;
        }
        return false;
      } catch {
        return false;
      } finally {
        if (warmSegInFlight.get(segUrl) === segPromise) warmSegInFlight.delete(segUrl);
      }
    })();
    warmSegInFlight.set(segUrl, segPromise);
    return await segPromise;
  } catch {
    return false;
  }
}

function handleProxyRequest(req, res, queryObj) {
  const urlStr = queryObj.url;
  const hid = queryObj.hid || '';
  const hParam = queryObj.h || '';
  const isSeg = queryObj.seg === '1';
  const origLang = queryObj.orig || '';
  const tsPidParam = Number(queryObj.tspid || 0) || 0;
  const tsDropParam = String(queryObj.tsdrop || '').trim();
  const tsDropListTop = tsDropParam.split(',').map(x => Number(x)).filter(n => Number.isFinite(n) && n > 0);
  const tsOpts = (tsPidParam > 0 || tsDropParam) ? { tspid: tsPidParam || '', tsdrop: tsDropParam } : {};
  const customHeaders = getProxyHeaders(hid, hParam);
  const resolvedHid = hid || registerProxyHeaders(customHeaders);

  let initialParsedUrl;
  try {
    initialParsedUrl = new URL(String(urlStr || ''));
  } catch {
    initialParsedUrl = null;
  }
  const badProto = !initialParsedUrl || (initialParsedUrl.protocol !== 'http:' && initialParsedUrl.protocol !== 'https:');
  if (badProto || isBlockedProxyHost(initialParsedUrl.hostname)) {
    res.writeHead(badProto ? 400 : 403, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' });
    return res.end('Blocked or invalid proxy URL');
  }

  const tryServeWarmSeg = () => {
    const warmSeg = warmSegCache.get(urlStr);
    if (!warmSeg) return false;
    warmSegCache.delete(urlStr);
    if (Date.now() - warmSeg.ts >= 25000 || req.destroyed || res.writableEnded) return false;
    const outBuf = (tsPidParam > 0 || tsDropListTop.length > 0)
      ? filterMpegTsAudioPids(warmSeg.buf, tsPidParam, tsDropListTop)
      : warmSeg.buf;
    res.writeHead(200, {
      'Content-Type': warmSeg.contentType || 'video/mp2t',
      'Content-Length': outBuf.length,
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges'
    });
    res.end(outBuf);
    return true;
  };

  if (isSeg && req.method === 'GET' && !req.headers.range) {
    if (tryServeWarmSeg()) return;
    const inflightWarm = warmSegInFlight.get(urlStr);
    if (inflightWarm) {
      let timer;
      Promise.race([inflightWarm, new Promise(r => { timer = setTimeout(r, 1500); })])
        .finally(() => {
          clearTimeout(timer);
          if (req.destroyed || res.writableEnded) return;
          if (!tryServeWarmSeg()) pipeUpstream(urlStr);
        });
      return;
    }
  }

  const pCacheKey = (!isSeg && req.method !== 'HEAD') ? makePlaylistCacheKey(urlStr, resolvedHid, origLang, tsPidParam, tsDropParam) : '';
  if (pCacheKey) {
    let cachedPl = hlsPlaylistCache.get(pCacheKey);
    if (cachedPl && (Date.now() - cachedPl.ts < 30000)) {
      res.writeHead(200, {
        'Content-Type': 'application/vnd.apple.mpegurl; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'no-cache'
      });
      return res.end(cachedPl.body);
    }
    const serveRawCached = () => {
      const rc = rawPlaylistCache.get(urlStr);
      if (!rc || (Date.now() - rc.ts >= 60000)) return false;
      const rewritten = rewriteHlsPlaylist(rc.text, rc.finalUrl || urlStr, resolvedHid, origLang, tsOpts);
      setHlsPlaylistCache(pCacheKey, rewritten);
      res.writeHead(200, {
        'Content-Type': 'application/vnd.apple.mpegurl; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'no-cache'
      });
      res.end(rewritten);
      return true;
    };
    if (serveRawCached()) return;
    const inflightRaw = rawPlaylistInFlight.get(urlStr);
    if (inflightRaw) {
      let rawTimer;
      Promise.race([inflightRaw, new Promise(r => { rawTimer = setTimeout(r, 11500); })])
        .finally(() => {
          clearTimeout(rawTimer);
          if (req.destroyed || res.writableEnded) return;
          if (!serveRawCached()) pipeUpstream(urlStr);
        });
      return;
    }
  }

  function pipeUpstream(target, redirectsLeft = 6, forceFreshSocket = false) {
    let u;
    try { u = new URL(target); } catch {
      if (!res.headersSent) { res.writeHead(400); res.end('Malformed URL'); }
      return;
    }
    if ((u.protocol !== 'http:' && u.protocol !== 'https:') || isBlockedProxyHost(u.hostname)) {
      if (!res.headersSent) { res.writeHead(403, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('Blocked upstream host'); }
      return;
    }
    const baseHeaders = Object.assign({
      'User-Agent': DEFAULT_UA,
      'Accept': '*/*',
      'Accept-Encoding': 'identity'
    }, customHeaders);

    if (req.headers.range) baseHeaders.Range = req.headers.range;
    if (req.headers['if-range']) baseHeaders['If-Range'] = req.headers['if-range'];
    // Clean headers that shouldn't leak from Electron's localhost page
    delete baseHeaders.host;
    delete baseHeaders.Host;

    let raceSettled = false;
    let wonReq = null;
    let attemptsLaunched = 0;
    let lastErr = null;
    const maxAttempts = (req.method === 'HEAD' || req.method === 'GET') ? 2 : 1;
    const activeReqs = new Set();
    const timers = [];

    const clearAllTimers = () => {
      while (timers.length) clearTimeout(timers.pop());
    };
    const abortLosers = (keepReq = null) => {
      clearAllTimers();
      for (const r of activeReqs) {
        if (r !== keepReq) {
          try { r.destroy(); } catch {}
        }
      }
    };
    const failAll = (e) => {
      if (raceSettled || req.destroyed) return;
      raceSettled = true;
      abortLosers(null);
      if (!res.headersSent) {
        res.writeHead(502, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' });
        res.end('Proxy error: ' + (e?.message || 'upstream stall'));
      }
    };

    req.once('close', () => {
      if (!raceSettled) {
        raceSettled = true;
        abortLosers(null);
      }
    });

    const lib = u.protocol === 'http:' ? http : https;
    const looksM3u8Url = /\.m3u8(\?|$)/i.test(target) || queryObj.hls === '1';
    const upstreamTimeoutMs = (isSeg || req.headers.range) ? 15000 : (looksM3u8Url ? 13000 : 9000);

    const launchAttempt = (fresh = forceFreshSocket) => {
      if (raceSettled || req.destroyed || attemptsLaunched >= maxAttempts) return;
      attemptsLaunched++;
      const headers = fresh ? { ...baseHeaders, Connection: 'close' } : { ...baseHeaders };
      const upReq = lib.request(u, {
        method: req.method === 'HEAD' ? 'HEAD' : 'GET',
        agent: fresh ? false : (u.protocol === 'http:' ? httpAgent : httpsAgent),
        lookup: fresh ? smartLookup : undefined,
        headers
      }, (upRes) => {
        upReq.setTimeout(0);
        if (raceSettled || req.destroyed) { upRes.resume(); return; }
        raceSettled = true;
        wonReq = upReq;
        abortLosers(upReq);
        if ([301, 302, 303, 307, 308].includes(upRes.statusCode) && upRes.headers.location && redirectsLeft > 0) {
          upRes.resume();
          let redirUrl;
          try {
            const redirU = new URL(upRes.headers.location, target);
            if ((redirU.protocol !== 'http:' && redirU.protocol !== 'https:') || isBlockedProxyHost(redirU.hostname)) {
              if (!res.headersSent) { res.writeHead(403, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('Blocked redirect host'); }
              return;
            }
            redirUrl = redirU.toString();
          } catch {
            if (!res.headersSent) { res.writeHead(502, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('Invalid redirect URL'); }
            return;
          }
          return pipeUpstream(redirUrl, redirectsLeft - 1, forceFreshSocket);
        }

      const ct = String(upRes.headers['content-type'] || '').toLowerCase();
      const looksPlaylist = !isSeg && (
        ct.includes('mpegurl') ||
        /\.m3u8(\?|$)/i.test(target) ||
        queryObj.hls === '1'
      );

      if (looksPlaylist && upRes.statusCode >= 200 && upRes.statusCode < 300) {
        const enc = (upRes.headers['content-encoding'] || '').toLowerCase();
        let s = upRes;
        if (enc === 'gzip') s = upRes.pipe(zlib.createGunzip());
        else if (enc === 'deflate') s = upRes.pipe(zlib.createInflate());
        else if (enc === 'br') s = upRes.pipe(zlib.createBrotliDecompress());
        if (s !== upRes) {
          upRes.on('error', e => { try { s.destroy(e); } catch {} });
        }

        const chunks = [];
        let total = 0;
        let overflowed = false;
        s.on('data', c => {
          if (overflowed) return;
          total += c.length;
          if (total > 8 * 1024 * 1024) {
            overflowed = true;
            try { upRes.destroy(); } catch {}
            try { s.destroy(); } catch {}
            if (!res.headersSent) { res.writeHead(413, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('Playlist too large'); }
            return;
          }
          chunks.push(c);
        });
        s.on('end', () => {
          if (overflowed || res.writableEnded) return;
          const text = Buffer.concat(chunks).toString('utf8');
          if (text.trimStart().startsWith('#EXTM3U')) {
            serveRewrittenPlaylist(res, text, target, resolvedHid, origLang, pCacheKey, tsOpts);
          } else {
            res.writeHead(upRes.statusCode, {
              'Content-Type': ct || 'application/octet-stream',
              'Access-Control-Allow-Origin': '*'
            });
            res.end(Buffer.concat(chunks));
          }
        });
        s.on('error', e => {
          if (!res.headersSent) { res.writeHead(502); res.end(e.message); }
          else if (!res.destroyed) { try { res.destroy(); } catch {} }
        });
        return;
      }

      // Sniff first chunk if Content-Type was ambiguous (e.g. Castle /hls_mps/.../720 without .m3u8 suffix)
      if (!isSeg && req.method !== 'HEAD' && upRes.statusCode >= 200 && upRes.statusCode < 300 && !ct.startsWith('video/') && !ct.includes('octet-stream')) {
        const enc = (upRes.headers['content-encoding'] || '').toLowerCase();
        let firstRead = false;
        const onFirstChunk = (chunk) => {
          if (firstRead) return;
          firstRead = true;
          const headStr = chunk.slice(0, 16).toString('utf8').trimStart();
          if (headStr.startsWith('#EXTM3U') && !enc) {
            let sniffBytes = chunk.length;
            let sniffOverflow = false;
            const rest = [chunk];
            upRes.on('data', c => {
              if (sniffOverflow) return;
              sniffBytes += c.length;
              if (sniffBytes > 8 * 1024 * 1024) {
                sniffOverflow = true;
                try { upRes.destroy(); } catch {}
                if (!res.headersSent) { res.writeHead(413, { 'Content-Type': 'text/plain', 'Access-Control-Allow-Origin': '*' }); res.end('Playlist too large'); }
                return;
              }
              rest.push(c);
            });
            upRes.on('end', () => {
              if (!sniffOverflow && !res.writableEnded) {
                const txt = Buffer.concat(rest).toString('utf8');
                serveRewrittenPlaylist(res, txt, target, resolvedHid, origLang, pCacheKey, tsOpts);
              }
            });
            return;
          }
          sendStreamHeaders();
          res.write(chunk);
          res.on('close', () => { try { upRes.unpipe(res); upReq.destroy(); } catch {} });
          upRes.pipe(res);
        };
        const sendStreamHeaders = () => {
          const outHeaders = {
            'Access-Control-Allow-Origin': '*',
            'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges'
          };
          for (const k of ['content-type', 'content-length', 'content-range', 'accept-ranges', 'cache-control']) {
            if (upRes.headers[k]) outHeaders[k] = upRes.headers[k];
          }
          if (!outHeaders['content-type']) outHeaders['content-type'] = 'application/octet-stream';
          res.writeHead(upRes.statusCode, outHeaders);
        };
        upRes.once('error', () => {
          try {
            if (!res.headersSent) { res.writeHead(502); res.end('Upstream error'); }
            else if (!res.destroyed) res.destroy();
          } catch {}
        });
        upRes.once('data', onFirstChunk);
        upRes.once('end', () => {
          if (!firstRead && !res.headersSent) {
            sendStreamHeaders();
            res.end();
          }
        });
        req.on('close', () => { try { upReq.destroy(); } catch {} });
        return;
      }

      // Direct binary stream pipe (MP4, MKV, .ts, disguised .jpg/.png/.html HLS segments)
      const outHeaders = {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges'
      };
      for (const k of ['content-type', 'content-length', 'content-range', 'accept-ranges']) {
        if (upRes.headers[k]) outHeaders[k] = upRes.headers[k];
      }
      const isInitSeg = /\.(m4s|mp4|aac|vtt|webvtt)(\?|$)/i.test(target) || ct.includes('mp4') || ct.includes('vtt');
      if (isSeg && !isInitSeg) {
        outHeaders['content-type'] = 'video/mp2t';
      } else if (!outHeaders['content-type']) {
        if (/\.mp4(\?|$)/i.test(target)) outHeaders['content-type'] = 'video/mp4';
        else if (/\.mkv(\?|$)/i.test(target)) outHeaders['content-type'] = 'video/x-matroska';
        else outHeaders['content-type'] = 'application/octet-stream';
      }

      if (isSeg && !isInitSeg && req.method !== 'HEAD' && upRes.statusCode >= 200 && upRes.statusCode < 300) {
        const tsPidFilter = Number(queryObj?.tspid || 0) || 0;
        const tsDropList = String(queryObj?.tsdrop || '').split(',').map(x => Number(x)).filter(n => Number.isFinite(n) && n > 0);
        if (tsPidFilter > 0 || tsDropList.length > 0) {
          const tsChunks = [];
          let tsBytes = 0;
          let tsOverflow = false;
          upRes.on('data', c => {
            if (tsOverflow) return;
            tsBytes += c.length;
            if (tsBytes > 32 * 1024 * 1024) {
              tsOverflow = true;
              try { upReq.destroy(); } catch {}
              if (!res.headersSent) { res.writeHead(502); res.end('Segment too large'); }
              return;
            }
            tsChunks.push(c);
          });
          upRes.once('end', () => {
            if (tsOverflow || res.writableEnded) return;
            const rawSeg = Buffer.concat(tsChunks);
            const { buf: unmasked } = stripDecoyTsPrefix(rawSeg);
            const filtered = filterMpegTsAudioPids(unmasked, tsPidFilter, tsDropList);
            delete outHeaders['content-length'];
            delete outHeaders['content-range'];
            if (!res.headersSent) res.writeHead(upRes.statusCode, outHeaders);
            res.end(filtered);
          });
          upRes.on('error', () => { try { if (!res.writableEnded) res.end(); } catch {} });
          req.on('close', () => { try { upReq.destroy(); } catch {} });
          return;
        }
        // Strip fake image/decoy header (e.g. 64-byte PNG wrapper) before MPEG-TS 0x47 sync byte
        let sniffed = false;
        let headBuf = Buffer.alloc(0);
        const flushSniff = () => {
          if (sniffed) return;
          sniffed = true;
          upRes.off('data', onData);
          const { buf: payload, stripped } = stripDecoyTsPrefix(headBuf);
          let outStatus = upRes.statusCode;
          if (stripped) {
            delete outHeaders['content-length'];
            delete outHeaders['content-range'];
            if (outStatus === 206) outStatus = 200;
          }
          res.writeHead(outStatus, outHeaders);
          if (payload.length) res.write(payload);
          upRes.on('error', () => { try { if (!res.destroyed) res.destroy(); } catch {} });
          res.on('close', () => { try { upRes.unpipe(res); upReq.destroy(); } catch {} });
          if (!upRes.readableEnded) {
            upRes.pipe(res);
          } else if (!res.writableEnded) {
            res.end();
          }
        };
        const onData = (chunk) => {
          if (sniffed) return;
          headBuf = headBuf.length ? Buffer.concat([headBuf, chunk]) : chunk;
          if (headBuf[0] === 0x47 || headBuf.length >= 1536) {
            upRes.off('data', onData);
            flushSniff();
          }
        };
        upRes.on('data', onData);
        upRes.once('end', () => {
          if (!sniffed) {
            flushSniff();
            res.end();
          }
        });
        upRes.on('error', () => {
          try {
            if (!res.headersSent) { res.writeHead(502); res.end(); }
            else if (!res.destroyed) res.destroy();
          } catch {}
        });
        req.on('close', () => { try { upReq.destroy(); } catch {} });
        return;
      }

      res.writeHead(upRes.statusCode, outHeaders);
      if (req.method === 'HEAD') {
        upRes.resume();
        return res.end();
      }
      upRes.on('error', () => { try { if (!res.destroyed) res.destroy(); } catch {} });
      res.on('close', () => { try { upRes.unpipe(res); upReq.destroy(); } catch {} });
      upRes.pipe(res);
      req.on('close', () => { try { upRes.unpipe(res); upReq.destroy(); } catch {} });
      });

      activeReqs.add(upReq);
      upReq.on('error', (e) => {
        activeReqs.delete(upReq);
        lastErr = e;
        if (raceSettled) {
          if (wonReq === upReq && res.headersSent && !res.writableEnded) {
            try { res.end(); } catch {}
          }
          return;
        }
        if (req.destroyed) return;
        if (attemptsLaunched < maxAttempts) {
          launchAttempt(true);
        } else if (activeReqs.size === 0) {
          failAll(lastErr);
        }
      });
      upReq.setTimeout(upstreamTimeoutMs, () => upReq.destroy(new Error('Upstream proxy timeout')));
      upReq.end();
    };

    launchAttempt(forceFreshSocket);
    if (maxAttempts > 1) {
      const hedgeMs = (isSeg || req.headers.range) ? [3200] : [2200];
      hedgeMs.forEach((ms) => {
        timers.push(setTimeout(() => {
          if (!raceSettled && !req.destroyed && attemptsLaunched < maxAttempts) {
            launchAttempt(forceFreshSocket);
          }
        }, ms));
      });
    }
    timers.push(setTimeout(() => {
      if (!raceSettled) failAll(lastErr || new Error('Upstream header stall'));
    }, (isSeg || req.headers.range) ? 13500 : (looksM3u8Url ? 12000 : 7600)));
  }

  pipeUpstream(urlStr);
}

module.exports = {
  DEFAULT_UA,
  ORIG_AUDIO_ALIASES,
  matchesAudioLang,
  inspectMpegTsInfo,
  filterMpegTsAudioPids,
  resolveDoH,
  smartRequest,
  smartFetch,
  registerProxyHeaders,
  getProxyHeaders,
  makeProxyUrl,
  cacheRawPlaylist,
  startRawPlaylistFetch,
  warmStreamFirstSegment,
  clearDohCaches,
  handleProxyRequest
};
