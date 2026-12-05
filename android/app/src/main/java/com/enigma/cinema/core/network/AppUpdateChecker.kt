package com.enigma.cinema.core.network

import com.enigma.cinema.BuildConfig
import com.enigma.cinema.core.model.AppUpdateInfo
import org.json.JSONObject

class AppUpdateChecker(private val http: EnigmaHttpClient) {

    suspend fun checkForUpdates(): AppUpdateInfo {
        val cur = BuildConfig.VERSION_NAME
        return try {
            val resp = http.smartRequest(
                url = "https://enigmastream.my.id/version.json",
                timeoutMs = 6000L,
                maxBytes = 64 * 1024
            )
            if (resp.status in 200..299) {
                val obj = JSONObject(resp.text())
                val androidObj = obj.optJSONObject("android")
                val latest = obj.optString("androidVersion").takeIf { !obj.isNull("androidVersion") && it.isNotBlank() }
                    ?: androidObj?.optString("version")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("version").takeIf { !obj.isNull("version") && it.isNotBlank() }
                    ?: cur
                val rawUrl = obj.optString("androidUrl").takeIf { !obj.isNull("androidUrl") && it.isNotBlank() }
                    ?: androidObj?.optString("url")?.takeIf { it.isNotBlank() }
                    ?: androidObj?.optString("directUrl")?.takeIf { it.isNotBlank() }
                    ?: "https://enigmastream.my.id/downloads/EnigmaApp.apk"
                val apkUrl = if (rawUrl.startsWith("https://", ignoreCase = true)) {
                    rawUrl
                } else {
                    "https://enigmastream.my.id"
                }
                val hasNew = compareVersions(latest, cur) > 0
                AppUpdateInfo(
                    hasUpdate = hasNew,
                    currentVersion = cur,
                    latestVersion = latest,
                    downloadUrl = if (hasNew) apkUrl else "https://enigmastream.my.id",
                    message = if (hasNew) "Versi baru v$latest tersedia!" else "Anda sudah menggunakan versi terbaru (v$cur)."
                )
            } else {
                AppUpdateInfo(
                    hasUpdate = false,
                    currentVersion = cur,
                    latestVersion = cur,
                    downloadUrl = "https://enigmastream.my.id",
                    message = "Versi terpasang v$cur. Kunjungi enigmastream.my.id untuk rilis terbaru."
                )
            }
        } catch (_: Exception) {
            AppUpdateInfo(
                hasUpdate = false,
                currentVersion = cur,
                latestVersion = cur,
                downloadUrl = "https://enigmastream.my.id",
                message = "Versi terpasang v$cur. Gagal memeriksa pembaruan sekarang."
            )
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
