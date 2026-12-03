package net.drvpn.app.handler

import android.os.Build
import net.drvpn.app.AppConfig
import net.drvpn.app.BuildConfig
import net.drvpn.app.dto.CheckUpdateResult
import net.drvpn.app.dto.GitHubRelease
import net.drvpn.app.dto.UrlContentRequest
import net.drvpn.app.extension.concatUrl
import net.drvpn.app.util.HttpUtil
import net.drvpn.app.util.JsonUtil
import net.drvpn.app.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object UpdateCheckerManager {
    suspend fun checkForUpdate(includePreRelease: Boolean = false): CheckUpdateResult = withContext(Dispatchers.IO) {
        // Always read the release list: the repo also holds "countries-v*" releases for the
        // per-country editions, so "releases/latest" could point at the wrong channel.
        val url = AppConfig.APP_API_URL

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()

        var response = HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = 5000
            )
        )
        if (response.isNullOrEmpty()) {
            val httpPort = SettingsManager.getHttpPort()
            response = HttpUtil.getUrlContent(
                UrlContentRequest(
                    url = url,
                    timeout = 5000,
                    httpPort = httpPort,
                    proxyUsername = proxyUsername,
                    proxyPassword = proxyPassword
                )
            )
                ?: throw IllegalStateException("Failed to get response")
        }

        val tagPrefix = if (isCountryEdition()) COUNTRY_TAG_PREFIX else "v"
        val latestRelease = JsonUtil.fromJsonSafe(response, Array<GitHubRelease>::class.java)
            ?.firstOrNull { release ->
                release.tagName.startsWith(tagPrefix) &&
                    (isCountryEdition() || !release.tagName.startsWith(COUNTRY_TAG_PREFIX)) &&
                    (includePreRelease || !release.prerelease)
            }
            ?: return@withContext CheckUpdateResult(hasUpdate = false)

        val latestVersion = latestRelease.tagName.removePrefix(tagPrefix)
        LogUtil.i(
            AppConfig.TAG,
            "Found new version: $latestVersion (current: ${BuildConfig.VERSION_NAME})"
        )

        return@withContext if (compareVersions(latestVersion, BuildConfig.VERSION_NAME) > 0) {
            val downloadUrl = getDownloadUrl(latestRelease, Build.SUPPORTED_ABIS)
            CheckUpdateResult(
                hasUpdate = true,
                latestVersion = latestVersion,
                releaseNotes = latestRelease.body,
                downloadUrl = downloadUrl,
                isPreRelease = latestRelease.prerelease
            )
        } else {
            CheckUpdateResult(hasUpdate = false)
        }
    }

    internal fun compareVersions(version1: String, version2: String): Int {
        fun split(version: String): Pair<List<Int>, List<String>?> {
            val withoutBuild = version.substringBefore('+')
            val parts = withoutBuild.split("-", limit = 2)
            val numbers = parts.first().split(".").map { it.toIntOrNull() ?: 0 }
            val prerelease = parts.getOrNull(1)?.split(".")?.takeIf { it.isNotEmpty() }
            return numbers to prerelease
        }

        val (numbers1, prerelease1) = split(version1)
        val (numbers2, prerelease2) = split(version2)
        for (i in 0 until maxOf(numbers1.size, numbers2.size)) {
            val comparison = (numbers1.getOrNull(i) ?: 0).compareTo(numbers2.getOrNull(i) ?: 0)
            if (comparison != 0) return comparison
        }

        if (prerelease1 == null) return if (prerelease2 == null) 0 else 1
        if (prerelease2 == null) return -1
        for (i in 0 until maxOf(prerelease1.size, prerelease2.size)) {
            val part1 = prerelease1.getOrNull(i) ?: return -1
            val part2 = prerelease2.getOrNull(i) ?: return 1
            val number1 = part1.toLongOrNull()
            val number2 = part2.toLongOrNull()
            val comparison = when {
                number1 != null && number2 != null -> number1.compareTo(number2)
                number1 != null -> -1
                number2 != null -> 1
                else -> part1.compareTo(part2)
            }
            if (comparison != 0) return comparison
        }
        return 0
    }

    private const val COUNTRY_TAG_PREFIX = "countries-v"

    private fun isCountryEdition(): Boolean = BuildConfig.COUNTRY_CODE.isNotEmpty()

    /**
     * Picks the APK built for this device. [supportedAbis] is [Build.SUPPORTED_ABIS] in the device's
     * preference order (e.g. arm64-v8a, armeabi-v7a). It matches the exact per-ABI asset first (so the
     * download is smaller than the universal one), trying each ABI in turn, and falls back to the
     * universal APK when the release has no matching split — rather than failing the update outright.
     */
    private fun getDownloadUrl(release: GitHubRelease, supportedAbis: Array<String>): String {
        if (isCountryEdition()) {
            // Country editions only ship a universal APK named DrVPN_<code>_<version>_universal.apk,
            // so the update keeps the same app name, id and the user's chosen language.
            val prefix = "DrVPN_${BuildConfig.COUNTRY_CODE}_"
            return release.assets.firstOrNull { it.name.startsWith(prefix) }?.browserDownloadUrl
                ?: throw IllegalStateException("No APK found for this country edition")
        }

        val wantFdroid = BuildConfig.APPLICATION_ID.contains("fdroid", ignoreCase = true)
        // Keep only this build flavor's APK assets (f-droid build updates to f-droid APKs, and vice versa).
        val apks = release.assets.filter {
            it.name.endsWith(".apk", true) && it.name.contains("fdroid", true) == wantFdroid
        }

        // Exact per-ABI asset, e.g. "..._arm64-v8a.apk" — ".apk" boundary avoids x86 matching x86_64.
        for (abi in supportedAbis) {
            val match = apks.firstOrNull { it.name.endsWith("_$abi.apk", true) }
                ?: apks.firstOrNull { it.name.contains("_$abi.", true) || it.name.contains("-$abi.", true) }
            if (match != null) {
                LogUtil.i(AppConfig.TAG, "Update APK for abi $abi: ${match.name}")
                return match.browserDownloadUrl
            }
        }

        // No split for this device's ABIs: fall back to the universal APK, then any APK.
        val fallback = apks.firstOrNull { it.name.contains("universal", true) } ?: apks.firstOrNull()
        return fallback?.also { LogUtil.i(AppConfig.TAG, "Update APK fallback: ${it.name}") }?.browserDownloadUrl
            ?: throw IllegalStateException("No compatible APK found")
    }
}
