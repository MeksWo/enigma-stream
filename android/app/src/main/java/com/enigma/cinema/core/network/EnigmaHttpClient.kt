package com.enigma.cinema.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class HttpResponseData(
    val status: Int,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

/**
 * Core HTTP engine matching desktop ENIGMA `lib/doh.js`:
 * - DNS-over-HTTPS (Google + Cloudflare) to bypass ISP Kominfo/operator sinkholes.
 * - Filters known Indonesian ISP sinkhole IPs (`BLOCKED_SINKHOLE_IPS`).
 * - Supports custom header injection (Referer / Origin / User-Agent) and bounded reads.
 */
class EnigmaHttpClient(cacheDir: File) {

    companion object {
        const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val DNS_CACHE_TTL_MS = 1_800_000L

        val BLOCKED_SINKHOLE_IPS = setOf(
            "36.86.63.185",
            "195.35.23.222",
            "162.4.84.239",
            "114.125.0.0",
            "202.3.218.140",
            "127.0.0.1",
            "0.0.0.0"
        )
    }

    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(1800, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .cache(Cache(File(cacheDir, "doh_dns_cache"), 8L * 1024 * 1024))
        .build()

    private val googleJsonDns = Dns { hostname ->
        when (hostname) {
            "dns.google" -> listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4"))
            "cloudflare-dns.com" -> listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
            else -> Dns.SYSTEM.lookup(hostname)
        }
    }

    private val jsonDohClient = bootstrapClient.newBuilder()
        .dns(googleJsonDns)
        .build()

    private val googleDoh = DnsOverHttps.Builder()
        .client(bootstrapClient)
        .url("https://dns.google/dns-query".toHttpUrl())
        .bootstrapDnsHosts(
            InetAddress.getByName("8.8.8.8"),
            InetAddress.getByName("8.8.4.4")
        )
        .includeIPv6(false)
        .build()

    private val cloudflareDoh = DnsOverHttps.Builder()
        .client(bootstrapClient)
        .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
        .bootstrapDnsHosts(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("1.0.0.1")
        )
        .includeIPv6(false)
        .build()

    private val dnsCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private val failedDnsCache = ConcurrentHashMap<String, Long>()
    private val dnsHostLocks = object : LinkedHashMap<String, Any>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean = size > 512
    }

    val enigmaDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname == "localhost" || hostname == "127.0.0.1" || hostname == "::1") {
                return listOf(InetAddress.getByName(hostname))
            }
            if (hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))) {
                return listOf(InetAddress.getByName(hostname))
            }

            val now = System.currentTimeMillis()
            val cached = dnsCache[hostname]
            if (cached != null && now - cached.first < DNS_CACHE_TTL_MS) {
                return cached.second
            }
            val failedAt = failedDnsCache[hostname]
            if (failedAt != null && now - failedAt < 45_000L) {
                throw UnknownHostException("Cached negative DNS for $hostname")
            }

            val hostLock = synchronized(dnsHostLocks) {
                dnsHostLocks.getOrPut(hostname) { Any() }
            }
            synchronized(hostLock) {
                val nowLocked = System.currentTimeMillis()
                val rechecked = dnsCache[hostname]
                if (rechecked != null && nowLocked - rechecked.first < DNS_CACHE_TTL_MS) {
                    return rechecked.second
                }
                val recheckedFail = failedDnsCache[hostname]
                if (recheckedFail != null && nowLocked - recheckedFail < 45_000L) {
                    throw UnknownHostException("Cached negative DNS for $hostname")
                }

                val candidates = mutableListOf<InetAddress>()
                for (resolver in listOf(googleDoh, cloudflareDoh)) {
                    try {
                        val resolved: List<InetAddress> = resolver.lookup(hostname)
                        val ips = resolved
                            .filterIsInstance<Inet4Address>()
                            .filter { addr -> addr.hostAddress !in BLOCKED_SINKHOLE_IPS }
                        if (ips.isNotEmpty()) {
                            candidates.addAll(ips)
                            break
                        }
                    } catch (_: Exception) {
                    }
                }

                if (candidates.isEmpty()) {
                    val jsonIps = resolveJsonDoh(hostname)
                    if (jsonIps.isNotEmpty()) candidates.addAll(jsonIps)
                }

                if (candidates.isEmpty()) {
                    try {
                        val sys: List<InetAddress> = Dns.SYSTEM.lookup(hostname)
                        val filtered = sys.filter { addr -> addr.hostAddress !in BLOCKED_SINKHOLE_IPS }
                        candidates.addAll(filtered)
                    } catch (_: Exception) {
                    }
                }

                if (candidates.isEmpty()) {
                    failedDnsCache[hostname] = nowLocked
                    throw UnknownHostException("Unable to resolve non-sinkholed IP for $hostname")
                }

                failedDnsCache.remove(hostname)
                if (dnsCache.size > 512) {
                    dnsCache.entries.removeIf { nowLocked - it.value.first >= DNS_CACHE_TTL_MS }
                    if (dnsCache.size > 512) dnsCache.clear()
                }
                if (failedDnsCache.size > 256) {
                    failedDnsCache.entries.removeIf { nowLocked - it.value >= 45_000L }
                    if (failedDnsCache.size > 256) failedDnsCache.clear()
                }
                dnsCache[hostname] = nowLocked to candidates
                return candidates
            }
        }
    }

    private fun resolveJsonDoh(hostname: String): List<InetAddress> {
        val encHost = java.net.URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://dns.google/resolve?name=$encHost&type=A",
            "https://cloudflare-dns.com/dns-query?name=$encHost&type=A"
        )
        for (ep in endpoints) {
            try {
                val req = Request.Builder()
                    .url(ep)
                    .header("Accept", "application/dns-json")
                    .build()
                jsonDohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) continue
                    val body = resp.body?.string().orEmpty()
                    val ans = org.json.JSONObject(body).optJSONArray("Answer") ?: continue
                    val out = mutableListOf<InetAddress>()
                    for (i in 0 until ans.length()) {
                        val row = ans.optJSONObject(i) ?: continue
                        if (row.optInt("type") != 1) continue
                        val ip = row.optString("data").trim()
                        if (ip.isNotBlank() && ip !in BLOCKED_SINKHOLE_IPS) {
                            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { out.add(it) }
                        }
                    }
                    if (out.isNotEmpty()) return out
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(enigmaDns)
        .connectionPool(ConnectionPool(24, 90, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    val playerOkHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val timeoutClients = ConcurrentHashMap<Long, OkHttpClient>()

    fun clientForTimeout(timeoutMs: Long): OkHttpClient {
        if (timeoutMs == 10_000L) return okHttpClient
        val bucketMs = ((timeoutMs.coerceIn(1_500L, 60_000L) + 499L) / 500L) * 500L
        return timeoutClients.getOrPut(bucketMs) {
            if (timeoutClients.size > 24) timeoutClients.clear()
            okHttpClient.newBuilder()
                .connectTimeout(bucketMs, TimeUnit.MILLISECONDS)
                .readTimeout(bucketMs, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    suspend fun smartRequest(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json",
        timeoutMs: Long = 10_000L,
        maxBytes: Int = 4 * 1024 * 1024,
        maxTries: Int = 1
    ): HttpResponseData = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        val client = clientForTimeout(timeoutMs)

        for (attempt in 0 until maxTries.coerceAtLeast(1)) {
            try {
                val reqBuilder = Request.Builder().url(url)
                val mergedHeaders = linkedMapOf<String, String>()
                mergedHeaders["User-Agent"] = DEFAULT_UA
                headers.forEach { (k, v) -> mergedHeaders[k] = v }
                if (attempt > 0) mergedHeaders["Connection"] = "close"

                val headerContentType = mergedHeaders.entries
                    .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                    ?.value?.takeIf { it.isNotBlank() }
                val effContentType = headerContentType ?: contentType

                mergedHeaders.forEach { (k, v) ->
                    val low = k.lowercase()
                    if (k.isNotBlank() && v.isNotBlank() && low != "host" && low != "accept-encoding" && low != "content-length") {
                        runCatching { reqBuilder.header(k, v) }
                    }
                }

                when (val upperMethod = method.uppercase()) {
                    "POST", "PUT", "PATCH", "DELETE" -> {
                        val rb = if (body != null || upperMethod == "POST" || upperMethod == "PUT" || upperMethod == "PATCH") {
                            (body ?: "").toRequestBody(effContentType.toMediaType())
                        } else null
                        reqBuilder.method(upperMethod, rb)
                    }
                    "HEAD" -> reqBuilder.head()
                    else -> reqBuilder.get()
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val respHeaders = linkedMapOf<String, String>()
                    resp.headers.forEach { pair ->
                        respHeaders[pair.first.lowercase()] = pair.second
                    }
                    val stream = resp.body?.byteStream()
                    val bytes = if (stream == null) {
                        ByteArray(0)
                    } else {
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(16384)
                        var total = 0
                        while (true) {
                            val n = stream.read(chunk)
                            if (n <= 0) break
                            val take = minOf(n, maxBytes - total)
                            if (take > 0) {
                                buffer.write(chunk, 0, take)
                                total += take
                            }
                            if (total >= maxBytes) break
                        }
                        buffer.toByteArray()
                    }
                    return@withContext HttpResponseData(
                        status = resp.code,
                        url = resp.request.url.toString(),
                        headers = respHeaders,
                        body = bytes
                    )
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("HTTP request failed: $url")
    }

    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10_000L,
        maxBytes: Int = 2 * 1024 * 1024
    ): String {
        val resp = smartRequest(url, headers = headers, timeoutMs = timeoutMs, maxBytes = maxBytes)
        if (resp.status !in 200..399) error("HTTP ${resp.status} for $url")
        return resp.text()
    }

    suspend fun warmUpHosts(hosts: List<String>) = withContext(Dispatchers.IO) {
        hosts.forEach { h ->
            runCatching { enigmaDns.lookup(h) }
        }
    }

    fun clearDnsCache() {
        dnsCache.clear()
        dnsHostLocks.clear()
        runCatching { bootstrapClient.cache?.evictAll() }
    }
}
