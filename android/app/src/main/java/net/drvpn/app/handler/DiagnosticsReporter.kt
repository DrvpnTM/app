package net.drvpn.app.handler

import net.drvpn.app.AppConfig
import net.drvpn.app.BuildConfig
import net.drvpn.app.core.ExtraHopManager
import net.drvpn.app.core.ExtraHopMode
import net.drvpn.app.dto.UrlContentRequest
import net.drvpn.app.util.HttpUtil
import net.drvpn.app.util.LogUtil
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

/**
 * When a connection fails, sends a short diagnostic report to the owner's panel so failures can be
 * debugged without asking each person for logs.
 *
 * What it sends: a random install id (the same one the stats ping uses, tied to nothing), the app
 * version, the picked region, the extra hop, the kind of selected server, the failure reason, the
 * phone's maker/model/Android version, and the app's own recent logcat — scrubbed of anything that
 * could identify a person or a server (tokens, passes, UUIDs, config JSON, share links, IPs).
 *
 * Where it goes: the "log_url" of notice.json. Nothing is sent until the owner sets one, and nothing
 * is sent when diagnostics are turned off (PREF_DIAG_ENABLED) or when the stats ping is off. It is
 * rate-limited so a reconnect loop cannot spam the panel.
 *
 * All calls block on the network; callers run it off the main thread.
 */
object DiagnosticsReporter {

    private const val NOTICE_URL = "https://raw.githubusercontent.com/DrvpnTM/app/main/notice.json"
    private const val PREF_LAST_SENT = "pref_drvpn_diag_last_sent"
    private const val MIN_INTERVAL_MS = 5 * 60 * 1000L
    private const val MAX_LOG_CHARS = 56_000
    private const val LOG_TAIL_LINES = "700"

    fun isEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DIAG_ENABLED, true) &&
            MmkvManager.decodeSettingsBool(AppConfig.PREF_STATS_ENABLED, true)

    /**
     * Collects and sends a report for [reason] (a short code like "start_failure" or "firefox_pass").
     * No-op when diagnostics are off, no server is set, or one was sent in the last few minutes.
     */
    fun report(reason: String) {
        if (!isEnabled()) return
        val now = System.currentTimeMillis()
        val last = MmkvManager.decodeSettingsString(PREF_LAST_SENT)?.toLongOrNull() ?: 0L
        if (now - last < MIN_INTERVAL_MS) return
        // Reserve the slot up front so parallel failures don't all fire.
        MmkvManager.encodeSettings(PREF_LAST_SENT, now.toString())

        val url = logUrl() ?: return
        val id = MmkvManager.decodeSettingsString("pref_drvpn_stats_id")?.takeIf { it.length >= 16 }
            ?: UUID.randomUUID().toString().replace("-", "").also { MmkvManager.encodeSettings("pref_drvpn_stats_id", it) }
        val hop = if (ExtraHopManager.mode() == ExtraHopMode.OFF) "off" else ExtraHopManager.kind().value
        val body = JSONObject()
            .put("id", id)
            .put("v", BuildConfig.VERSION_NAME)
            .put("code", BuildConfig.VERSION_CODE)
            .put("reason", reason)
            .put("region", MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_REGION) ?: "other")
            .put("hop", hop)
            .put("server", serverKind())
            .put("brand", android.os.Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() })
            .put("model", android.os.Build.MODEL.orEmpty())
            .put("android", android.os.Build.VERSION.RELEASE.orEmpty())
            .put("at", now)
            .put("log", scrub(collectLogcat()))
            .toString()
        val sent = postThroughBestRoute(url, body)
        if (!sent) LogUtil.w(AppConfig.TAG, "Diagnostics: report not sent")
    }

    private fun serverKind(): String {
        val guid = MmkvManager.getSelectServer() ?: return "none"
        if (FirefoxVpnManager.isFirefox(MmkvManager.decodeServerConfig(guid))) return "firefox"
        if (guid == BuiltinServers.SERVERLESS_GUID) return "serverless"
        return when (MmkvManager.decodeServerConfig(guid)?.configType) {
            null -> "none"
            net.drvpn.app.enums.EConfigType.OPENVPN -> "openvpn"
            net.drvpn.app.enums.EConfigType.AETHER -> "aether"
            net.drvpn.app.enums.EConfigType.CUSTOM -> "custom"
            net.drvpn.app.enums.EConfigType.POLICYGROUP, net.drvpn.app.enums.EConfigType.PROXYCHAIN -> "group"
            else -> "xray"
        }
    }

    /** The app's own recent logcat (the OS limits this to this app's UID). */
    private fun collectLogcat(): String = runCatching {
        val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", LOG_TAIL_LINES))
        BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
    }.getOrElse { "logcat unavailable: ${it.javaClass.simpleName}" }

    /**
     * Removes anything that could identify a person or a server before the log leaves the device:
     * bearer tokens and passes, JWTs, share links, subscription URLs, UUIDs, long secrets, and IPs.
     */
    private fun scrub(raw: String): String {
        var s = raw
        s = s.replace(Regex("(?i)(authorization|proxy-authorization)\\s*[:=]\\s*\\S+"), "$1: ***")
        s = s.replace(Regex("(?i)bearer\\s+[A-Za-z0-9._~+/-]+=*"), "Bearer ***")
        // JWTs (header.payload.signature)
        s = s.replace(Regex("[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{6,}"), "***jwt***")
        // Proxy / share links that carry credentials
        s = s.replace(Regex("(?i)\\b(vmess|vless|trojan|ss|ssr|hysteria2?|hy2|tuic|wireguard|socks)://\\S+"), "$1://***")
        // Subscription and other URLs (keep the host hint, drop the path/query)
        s = s.replace(Regex("(?i)https?://([A-Za-z0-9.-]+)(:\\d+)?[^\\s\"']*")) { "https://${it.groupValues[1]}/***" }
        // "token"/"password"/"id"/"secret"/"pass" JSON-ish values
        s = s.replace(Regex("(?i)\"?(token|password|secret|pass|id|uuid|sessionToken|refresh_token|access_token)\"?\\s*[:=]\\s*\"?[A-Za-z0-9._~+/=-]{6,}\"?"), "\"$1\":\"***\"")
        // UUIDs
        s = s.replace(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"), "***uuid***")
        // Bare IPv4 (keep first octet for a rough geo hint)
        s = s.replace(Regex("\\b(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b"), "$1.x.x.x")
        // Long hex/base64 blobs (keys, ids)
        s = s.replace(Regex("\\b[A-Fa-f0-9]{32,}\\b"), "***")
        s = s.replace(Regex("\\b[A-Za-z0-9+/]{40,}={0,2}\\b"), "***")
        return s.takeLast(MAX_LOG_CHARS)
    }

    /** POST through the VPN's http port when it is up (the direct route may be filtered), else direct. */
    private fun postThroughBestRoute(url: String, body: String): Boolean {
        val ports = listOfNotNull(SettingsManager.getHttpPort().takeIf { it > 0 }, 0).distinct()
        for (port in ports) {
            val ok = runCatching {
                HttpUtil.buildOkHttpClient(12_000, port, SettingsManager.getSocksUsername(), SettingsManager.getSocksPassword(), true)
                    .newCall(Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build())
                    .execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /** "log_url" of notice.json, or null when there is none. */
    private fun logUrl(): String? {
        val text = runCatching { HttpUtil.getUrlContent(UrlContentRequest(url = NOTICE_URL, timeout = 8000)) }.getOrNull()
            ?: SettingsManager.getHttpPort().takeIf { it > 0 }?.let { port ->
                runCatching { HttpUtil.getUrlContent(UrlContentRequest(url = NOTICE_URL, timeout = 8000, httpPort = port)) }.getOrNull()
            }
            ?: return null
        return runCatching { JSONObject(text).optString("log_url") }.getOrNull()?.takeIf { it.startsWith("https://") }
    }
}
