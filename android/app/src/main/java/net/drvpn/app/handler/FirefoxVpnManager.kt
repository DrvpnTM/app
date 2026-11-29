package net.drvpn.app.handler

import android.util.Base64
import com.tencent.mmkv.MMKV
import net.drvpn.app.AppConfig
import net.drvpn.app.dto.entities.ProfileItem
import net.drvpn.app.dto.entities.SubscriptionItem
import net.drvpn.app.enums.EConfigType
import net.drvpn.app.util.HttpUtil
import net.drvpn.app.util.LogUtil
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Firefox VPN: the free VPN built into Firefox (Mozilla's "IP Protection"), used with the person's
 * own Mozilla account.
 *
 * - Sign-in happens on Mozilla's own page (FirefoxLoginActivity), which reports the session over
 *   its WebChannel. The session waits for the account's confirmation code, is exchanged for OAuth
 *   tokens (grant fxa-credentials, HAWK-signed), and is then destroyed. Only the refresh token is kept.
 * - An OAuth access token mints a proxy pass (a JWT) at Guardian, /api/v1/fpn/token. The pass is
 *   the Bearer token of the CONNECT request; its response headers carry the monthly quota.
 * - The servers are Fastly HTTPS proxies listed in the public Remote Settings collection
 *   "vpn-serverlist". Each becomes an HTTP-over-TLS profile in the "Firefox VPN" group; the pass is
 *   put into the outbound's headers when the config is built (CoreOutboundBuilder).
 *
 * Protocol details follow Firefox's toolkit/components/ipprotection and the GPL-3.0 Arman VPN client
 * (github.com/armanlife/arman-vpn-client).
 *
 * Storage is a multi-process, encrypted MMKV: the pass is minted in the UI or the :daemon process
 * and read by both. Network calls block; callers run them off the main thread.
 */
object FirefoxVpnManager {
    const val SUBSCRIPTION_ID = "__drvpn_firefox_vpn__"
    const val SUBSCRIPTION_NAME = "Firefox VPN"

    const val LOGIN_URL = "https://accounts.firefox.com/?context=fx_desktop_v3&service=sync&action=email"
    const val USER_AGENT = "Mozilla/5.0 (Android 14; Mobile; rv:145.0) Gecko/145.0 Firefox/145.0"

    private const val FXA_AUTH = "https://api.accounts.firefox.com/v1"
    private const val FXA_OAUTH_FALLBACK = "https://oauth.accounts.firefox.com/v1/token"
    /** Firefox desktop's OAuth client: Guardian accepts only Firefox's tokens for the free VPN. */
    private const val FXA_CLIENT_ID = "5882386c6d801776"
    private const val FXA_SCOPE = "profile https://identity.mozilla.com/apps/vpn"
    private const val GUARDIAN = "https://vpn.mozilla.org"
    private const val SERVER_LIST =
        "https://firefox.settings.services.mozilla.com/v1/buckets/main/collections/vpn-serverlist/records"

    /** Like Firefox: a pass is replaced two minutes before it runs out. */
    private const val ROTATION_MS = 2 * 60 * 1000L
    private const val TIMEOUT_MS = 15_000

    private const val KEY_EMAIL = "email"
    private const val KEY_REFRESH = "refresh_token"
    private const val KEY_ACCESS = "access_token"
    private const val KEY_ACCESS_EXP = "access_exp"
    private const val KEY_PASS = "pass"
    private const val KEY_PASS_EXP = "pass_exp"

    private val store by lazy { MMKV.mmkvWithID("firefox_vpn", MMKV.MULTI_PROCESS_MODE, MmkvCrypto.cryptKey) }
    private val lock = Any()

    class FirefoxException(message: String, val status: Int = 0) : IOException(message)

    data class Quota(val limit: Long, val remaining: Long, val resetAt: Long, val unlimited: Boolean)

    // ---------- State ----------

    fun isSignedIn(): Boolean = !store.decodeString(KEY_REFRESH).isNullOrEmpty()

    fun email(): String = store.decodeString(KEY_EMAIL).orEmpty()

    fun isFirefox(profile: ProfileItem?): Boolean =
        profile != null && profile.configType == EConfigType.HTTP && profile.subscriptionId == SUBSCRIPTION_ID

    /** The pass for the CONNECT header, or null when there is none that is still valid. */
    fun cachedPass(): String? {
        val pass = store.decodeString(KEY_PASS)
        val exp = store.decodeLong(KEY_PASS_EXP, 0L)
        return pass?.takeIf { it.isNotEmpty() && System.currentTimeMillis() < exp }
    }

    /** When the current pass should be replaced (ms since epoch); 0 without one. */
    fun passRotationAt(): Long = store.decodeLong(KEY_PASS_EXP, 0L).let { if (it == 0L) 0L else it - ROTATION_MS }

    fun signOut() {
        synchronized(lock) {
            store.clearAll()
        }
        MmkvManager.removeServerViaSubid(SUBSCRIPTION_ID)
        MmkvManager.removeSubscription(SUBSCRIPTION_ID)
    }

    // ---------- Sign-in ----------

    /** True once the session's account and sign-in are confirmed (the code the page asks for was entered). */
    fun isSessionVerified(sessionToken: String): Boolean {
        val url = "$FXA_AUTH/recovery_email/status"
        val r = request("GET", url, hawk = hawkHeader("GET", url, sessionToken, ""))
        if (r.status != 200) throw FirefoxException("FxA status HTTP ${r.status}", r.status)
        return JSONObject(r.body).optBoolean("verified", false)
    }

    /** Exchanges a confirmed session for OAuth tokens, saves them, and ends the session. */
    fun completeSignIn(email: String, sessionToken: String) {
        // The payload hash covers the exact bytes sent, so the body is written by hand.
        val body = "{\"access_type\":\"offline\",\"client_id\":\"$FXA_CLIENT_ID\"," +
            "\"grant_type\":\"fxa-credentials\",\"scope\":\"$FXA_SCOPE\"}"
        val url = "$FXA_AUTH/oauth/token"
        val r = request("POST", url, body, hawk = hawkHeader("POST", url, sessionToken, body))
        if (r.status != 200) throw FirefoxException("FxA OAuth HTTP ${r.status}: ${errorMessage(r.body)}", r.status)
        val j = JSONObject(r.body)
        val refresh = j.optString("refresh_token")
        if (refresh.isEmpty()) throw FirefoxException("FxA OAuth: no refresh token")
        synchronized(lock) {
            store.clearAll()
            store.encode(KEY_EMAIL, email)
            store.encode(KEY_REFRESH, refresh)
            saveAccess(j)
        }
        runCatching {
            val destroy = "$FXA_AUTH/session/destroy"
            request("POST", destroy, "{}", hawk = hawkHeader("POST", destroy, sessionToken, "{}"))
        }
    }

    // ---------- Tokens ----------

    private fun saveAccess(j: JSONObject) {
        store.encode(KEY_ACCESS, j.optString("access_token"))
        val expiresIn = j.optLong("expires_in", 3600L)
        store.encode(KEY_ACCESS_EXP, System.currentTimeMillis() + (expiresIn - 60).coerceAtLeast(60) * 1000)
    }

    private fun accessToken(forceRefresh: Boolean): String {
        if (!forceRefresh) {
            val token = store.decodeString(KEY_ACCESS)
            if (!token.isNullOrEmpty() && System.currentTimeMillis() < store.decodeLong(KEY_ACCESS_EXP, 0L)) return token
        }
        val refresh = store.decodeString(KEY_REFRESH)
        if (refresh.isNullOrEmpty()) throw FirefoxException("Not signed in to Firefox VPN", 401)
        val body = JSONObject()
            .put("client_id", FXA_CLIENT_ID)
            .put("grant_type", "refresh_token")
            .put("refresh_token", refresh)
            .put("scope", FXA_SCOPE)
            .toString()
        var r = request("POST", "$FXA_AUTH/oauth/token", body)
        if (r.status == 406) r = request("POST", FXA_OAUTH_FALLBACK, body)
        if (r.status == 400 || r.status == 401) {
            // The refresh token was revoked (password change, sign-out elsewhere): sign in again.
            store.removeValueForKey(KEY_REFRESH)
            throw FirefoxException("Firefox sign-in expired, sign in again", 401)
        }
        if (r.status != 200) throw FirefoxException("FxA refresh HTTP ${r.status}", r.status)
        val j = JSONObject(r.body)
        saveAccess(j)
        return j.optString("access_token")
    }

    /**
     * Returns a pass that is valid for at least the rotation margin, minting a new one when needed.
     * Blocks on the network; never call it on the main thread.
     */
    fun ensurePass(): String {
        synchronized(lock) {
            val cached = cachedPass()
            if (cached != null && System.currentTimeMillis() < passRotationAt()) return cached
            return mintPass()
        }
    }

    private fun mintPass(): String {
        var access = accessToken(false)
        var r = guardian("GET", "/api/v1/fpn/token", access)
        LogUtil.i(AppConfig.TAG, "FirefoxVpn: token GET -> HTTP ${r.status}${if (r.status >= 400) " body=${r.body.take(160)}" else ""}")
        if (r.status == 401) {
            access = accessToken(true)
            r = guardian("GET", "/api/v1/fpn/token", access)
            LogUtil.i(AppConfig.TAG, "FirefoxVpn: token GET (after refresh) -> HTTP ${r.status}")
        }
        if (r.status == 403) {
            // Signed in, but the free VPN is not on for this account yet.
            val act = guardian("POST", "/api/v1/fpn/activate", access, "{}")
            LogUtil.i(AppConfig.TAG, "FirefoxVpn: activate -> HTTP ${act.status}${if (act.status >= 400) " body=${act.body.take(160)}" else ""}")
            r = guardian("GET", "/api/v1/fpn/token", access)
            LogUtil.i(AppConfig.TAG, "FirefoxVpn: token GET (after activate) -> HTTP ${r.status}")
        }
        quotaFrom(r)?.let(::saveQuota)
        when (r.status) {
            200 -> Unit
            429 -> throw FirefoxException("Firefox VPN monthly data is used up", 429)
            451 -> throw FirefoxException("Firefox VPN is not available in this region", 451)
            else -> throw FirefoxException("Firefox VPN token HTTP ${r.status}", r.status)
        }
        val pass = JSONObject(r.body).optString("token")
        if (pass.isEmpty()) throw FirefoxException("Firefox VPN: empty pass")
        val expiresAt = System.currentTimeMillis() + passLifetimeMs(pass)
        store.encode(KEY_PASS, pass)
        store.encode(KEY_PASS_EXP, expiresAt)
        LogUtil.i(AppConfig.TAG, "FirefoxVpn: new pass, valid ${(expiresAt - System.currentTimeMillis()) / 60000} min")
        return pass
    }

    /** A Guardian request, always direct (the pass is issued to the real client IP; see [request]). */
    private fun guardian(method: String, path: String, access: String, body: String? = null): Resp =
        request(method, GUARDIAN + path, body, bearer = access, directOnly = true)

    /** Lifetime claimed by the JWT (exp - nbf, or exp - iat), applied from the moment it was received. */
    private fun passLifetimeMs(jwt: String): Long = runCatching {
        val payload = jwt.split(".")[1]
        val json = JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)))
        val exp = json.optLong("exp")
        val start = json.optLong("nbf").takeIf { it > 0 } ?: json.optLong("iat")
        if (exp > 0 && start in 1 until exp) (exp - start) * 1000 else 3600_000L
    }.getOrDefault(3600_000L)

    // ---------- Quota ----------

    private fun quotaFrom(r: Resp): Quota? {
        if (r.headers["x-quota-unlimited"] == "true") return Quota(-1, -1, -1, true)
        val limit = r.headers["x-quota-limit"]?.toLongOrNull() ?: return null
        val remaining = r.headers["x-quota-remaining"]?.toLongOrNull() ?: return null
        return Quota(limit, remaining, parseInstant(r.headers["x-quota-reset"]), false)
    }

    /** Shows the quota on the group the way a panel's subscription-userinfo would. */
    private fun saveQuota(q: Quota) {
        val sub = MmkvManager.decodeSubscription(SUBSCRIPTION_ID) ?: return
        if (q.unlimited) {
            sub.usedBytes = -1; sub.totalBytes = -1; sub.expireAt = -1
        } else {
            sub.totalBytes = q.limit
            sub.usedBytes = (q.limit - q.remaining).coerceAtLeast(0)
            sub.expireAt = q.resetAt
        }
        MmkvManager.encodeSubscription(SUBSCRIPTION_ID, sub)
    }

    private fun parseInstant(value: String?): Long {
        if (value.isNullOrBlank()) return -1
        value.toLongOrNull()?.let { return if (it < 10_000_000_000L) it * 1000 else it }
        val plain = value.trim().replace(Regex("\\.\\d+"), "").replace("Z", "+0000").replace(Regex("([+-]\\d\\d):(\\d\\d)$"), "$1$2")
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                .parse(plain)?.time ?: -1L
        }.getOrDefault(-1L)
    }

    // ---------- Servers ----------

    /** Replaces the "Firefox VPN" group with Mozilla's current server list. Returns the number of servers. */
    fun syncServers(): Int {
        val r = request("GET", SERVER_LIST)
        if (r.status != 200) throw FirefoxException("Server list HTTP ${r.status}", r.status)
        val records = JSONObject(r.body).optJSONArray("data") ?: throw FirefoxException("Server list: no data")

        data class Entry(val order: Int, val profile: ProfileItem)
        val entries = mutableListOf<Entry>()
        for (i in 0 until records.length()) {
            val country = records.getJSONObject(i)
            val code = country.optString("code")
            val recommended = code == "REC"
            val locked = country.optBoolean("locked", false)
            val name = if (recommended) "Recommended" else country.optString("name", code)
            val flag = if (recommended) "⚡" else ServerCountryManager.flagOf(code).orEmpty()
            val cities = country.optJSONArray("cities") ?: continue
            for (c in 0 until cities.length()) {
                val city = cities.getJSONObject(c)
                val cityName = city.optString("name")
                val servers = city.optJSONArray("servers") ?: continue
                for (s in 0 until servers.length()) {
                    val server = servers.getJSONObject(s)
                    if (server.optBoolean("quarantined", false)) continue
                    val host = server.optString("hostname").ifEmpty { continue }
                    // A "connect" protocol entry may name its own host and port.
                    var connectHost = host
                    var port = server.optInt("port", 443)
                    server.optJSONArray("protocols")?.let { protocols ->
                        for (p in 0 until protocols.length()) {
                            val proto = protocols.getJSONObject(p)
                            if (proto.optString("name") == "connect") {
                                connectHost = proto.optString("host").ifEmpty { connectHost }
                                port = proto.optInt("port", port).takeIf { it > 0 } ?: port
                            }
                        }
                    }
                    val place = if (cities.length() > 1 && cityName.isNotEmpty() && cityName != name) "$name · $cityName" else name
                    val remarks = buildString {
                        if (flag.isNotEmpty()) append(flag).append(' ')
                        append("Firefox ").append(place)
                        if (locked) append(" 🔒")
                        if (servers.length() > 1) append(" ").append(s + 1)
                    }
                    val profile = ProfileItem.create(EConfigType.HTTP).apply {
                        subscriptionId = SUBSCRIPTION_ID
                        this.remarks = remarks
                        this.server = connectHost
                        serverPort = port.toString()
                        security = AppConfig.TLS
                        sni = host
                        fingerPrint = "firefox"
                        alpn = "http/1.1"
                    }
                    entries += Entry(if (recommended) 0 else if (locked) 2 else 1, profile)
                }
            }
        }
        if (entries.isEmpty()) throw FirefoxException("Server list is empty")

        val sub = MmkvManager.decodeSubscription(SUBSCRIPTION_ID) ?: SubscriptionItem()
        sub.remarks = SUBSCRIPTION_NAME
        sub.url = ""
        sub.autoUpdate = false
        sub.enabled = true
        sub.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(SUBSCRIPTION_ID, sub)

        val selected = MmkvManager.getSelectServer()
        val selectedRemarks = MmkvManager.decodeServerConfig(selected.orEmpty())
            ?.takeIf { it.subscriptionId == SUBSCRIPTION_ID }?.remarks
        MmkvManager.removeServerViaSubid(SUBSCRIPTION_ID)
        var reselect: String? = null
        entries.sortedBy { it.order }.forEach { entry ->
            val guid = MmkvManager.encodeServerConfig("", entry.profile)
            if (entry.profile.remarks == selectedRemarks) reselect = guid
        }
        reselect?.let { MmkvManager.setSelectServer(it) }
        return entries.size
    }

    // ---------- HAWK (FxA's request signing; key derived from the session token) ----------

    private fun hawkHeader(method: String, rawUrl: String, sessionTokenHex: String, payload: String): String {
        val derived = hkdfSha256(hexToBytes(sessionTokenHex), "identity.mozilla.com/picl/v1/sessionToken".toByteArray(), 96)
        val id = bytesToHex(derived.copyOfRange(0, 32))
        val key = derived.copyOfRange(32, 64)
        val url = URL(rawUrl)
        val port = if (url.port != -1) url.port else url.defaultPort
        val resource = url.path.ifEmpty { "/" } + (url.query?.let { "?$it" } ?: "")
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = bytesToHex(ByteArray(6).also { SecureRandom().nextBytes(it) })
        // FxA's Hawk uses hex (not base64) for both the payload hash and the MAC — verified against
        // the armanlife/arman-vpn-client (Go) and ProxyArc/ArcVeePN (Java) clients.
        val hash = if (payload.isEmpty()) "" else bytesToHex(
            MessageDigest.getInstance("SHA-256").digest("hawk.1.payload\napplication/json\n$payload\n".toByteArray())
        )
        val normalized = listOf("hawk.1.header", ts, nonce, method.uppercase(), resource, url.host.lowercase(), port.toString(), hash, "", "")
            .joinToString("\n")
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val macHex = bytesToHex(mac.doFinal(normalized.toByteArray()))
        return buildString {
            append("Hawk id=\"").append(id).append("\", ts=\"").append(ts).append("\", nonce=\"").append(nonce)
            if (hash.isNotEmpty()) append("\", hash=\"").append(hash)
            append("\", mac=\"").append(macHex).append('"')
        }
    }

    /** HKDF-SHA256 (RFC 5869) with an empty salt, as FxA uses for token derivation. */
    private fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val extract = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32), "HmacSHA256")) }
        val prk = extract.doFinal(ikm)
        val expand = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            expand.update(t)
            expand.update(info)
            expand.update(counter.toByte())
            t = expand.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "bad hex" }
        return ByteArray(hex.length / 2) { ((Character.digit(hex[it * 2], 16) shl 4) + Character.digit(hex[it * 2 + 1], 16)).toByte() }
    }

    private fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    // ---------- HTTP ----------

    private class Resp(val status: Int, val body: String, val headers: Map<String, String>)

    /**
     * One HTTPS call to Mozilla.
     *
     * The app excludes itself from its own VPN, so a "direct" request goes out on the real network.
     * Guardian ([directOnly]) MUST be reached that way: it issues the proxy pass only to an eligible
     * residential IP and rejects a datacenter/VPN exit with 451, so routing the mint through the
     * tunnel breaks it. The sign-in and server-list hosts are a CDN that works from anywhere, so they
     * try direct first and fall back to the local proxy (useful where those hosts are blocked directly;
     * the mint still can't succeed there, which is an inherent limit of a censored network).
     */
    private fun request(method: String, url: String, body: String? = null, bearer: String? = null, hawk: String? = null, directOnly: Boolean = false): Resp {
        val port = SettingsManager.getHttpPort().takeIf { it > 0 } ?: 0
        val routes = if (port > 0 && !directOnly) listOf(0, port) else listOf(0)
        var lastError: Exception? = null
        for (route in routes) {
            try {
                return requestVia(route, method, url, body, bearer, hawk)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: FirefoxException("Firefox VPN: request failed")
    }

    private fun requestVia(httpPort: Int, method: String, url: String, body: String?, bearer: String?, hawk: String?): Resp {
        val client = HttpUtil.buildOkHttpClient(
            TIMEOUT_MS, httpPort, SettingsManager.getSocksUsername(), SettingsManager.getSocksPassword(), false
        )
        val requestBody = body?.toRequestBody("application/json".toMediaType())
        val builder = Request.Builder()
            .url(url)
            .method(method, requestBody)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        hawk?.let { builder.header("Authorization", it) }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val headers = response.headers.names().associate { it.lowercase(Locale.US) to (response.header(it).orEmpty()) }
            return Resp(response.code, text, headers)
        }
    }

    private fun errorMessage(body: String): String = runCatching { JSONObject(body).optString("message") }.getOrDefault("").ifEmpty { body.take(120) }
}
