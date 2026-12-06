package net.drvpn.app.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import net.drvpn.app.AppConfig
import net.drvpn.app.contracts.IDialerService
import net.drvpn.app.contracts.ServiceControl
import net.drvpn.app.dto.ConnectionTestResult
import net.drvpn.app.dto.OutboundTrafficStat
import net.drvpn.app.dto.entities.ProfileItem
import net.drvpn.app.enums.BrowserDialerMode
import net.drvpn.app.enums.EConfigType
import net.drvpn.app.extension.delay
import net.drvpn.app.extension.isNotNullEmpty
import net.drvpn.app.handler.MmkvManager
import net.drvpn.app.handler.NotificationManager
import net.drvpn.app.handler.SettingsManager
import net.drvpn.app.handler.SpeedtestManager
import net.drvpn.app.helper.MessageHelper
import net.drvpn.app.service.DialerNativeService
import net.drvpn.app.service.DialerWebviewService
import net.drvpn.app.service.NetworkMonitor
import net.drvpn.app.util.LogUtil
import net.drvpn.app.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress

object CoreServiceManager {
    private const val WATCHDOG_INTERVAL_MS = 60_000L

    /** Emergency extra hop: how long each option gets to connect (Aether may scan first, Tor is slow). */
    private const val EMERGENCY_TRY_MS = 90_000L

    /**
     * Tor gets longer: where it is blocked it starts from bridges (Snowflake, meek), which take a
     * few minutes to come up. It is tried last, so the others are not slowed down.
     */
    private const val EMERGENCY_TOR_TRY_MS = 240_000L
    private const val EMERGENCY_CHECK_MS = 5_000L


    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isReloading = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    /** Dr Open VPN: OpenVPN (OpenVpnSession) runs instead of Xray. Set by CoreVpnService. */
    @Volatile
    var isOpenVpnRunning = false
        private set

    /** The selected server is Dr Open VPN. */
    fun isOpenVpnSelected(): Boolean =
        MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }?.configType == EConfigType.OPENVPN

    /** Dr Open VPN is starting: the service listens for stop requests and shows its notification. */
    fun startOpenVpnLoop(service: Service) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())
        currentConfig = MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }
        isOpenVpnRunning = true
        MmkvManager.encodeSettings(AppConfig.PREF_EXTRA_HOP_ACTIVE, "")
        NotificationManager.showNotification(currentConfig)
    }

    fun onOpenVpnConnected(service: Service) {
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        net.drvpn.app.handler.StatsManager.countConnect()
    }

    fun onOpenVpnFailed(service: Service, message: String) {
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
        net.drvpn.app.handler.StatsManager.countOutcome(false, "openvpn")
    }

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        try {
            doStartCoreLoop(service, vpnInterface)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            net.drvpn.app.handler.StatsManager.countOutcome(false, classifyStartFailure(message))
            watchdogScope.launch { runCatching { net.drvpn.app.handler.DiagnosticsReporter.report("start_failure") } }
            return false
        }
    }

    /**
     * Maps a start-failure message to a small, non-identifying bucket for the anonymous success-rate
     * stats. The raw message is never sent anywhere; only this coarse code is.
     */
    private fun classifyStartFailure(message: String): String {
        val m = message.lowercase()
        return when {
            "timeout" in m || "timed out" in m -> "timeout"
            "permission" in m || "revoked" in m || "vpnservice" in m || "prepare" in m -> "permission"
            "unknownhost" in m || "resolve" in m || "dns" in m -> "dns"
            "refused" in m || "reset" in m -> "refused"
            "unreachable" in m || "network" in m -> "network"
            "config" in m || "parse" in m || "json" in m || "outbound" in m -> "config"
            "address already in use" in m || "bind" in m || "eaddrinuse" in m -> "port"
            else -> "other"
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())

        currentVpnInterface = vpnInterface
        ExtraHopManager.emergencyKind = null
        // Before the UI hears "connected", so it never reads the last search's result.
        if (ExtraHopManager.isEmergency()) MmkvManager.encodeSettings(AppConfig.PREF_EMERGENCY_STATE, "searching")
        launchCore(service, vpnInterface)
        startNetworkMonitor(service)
        startWatchdog()
        startEmergencySearch(service)
        startFirefoxPassKeeper()
    }

    // ---------- Firefox VPN: keep the proxy pass fresh and reload when it rotates ----------
    private var firefoxPassJob: Job? = null

    /**
     * While a Firefox VPN server is connected, renews the proxy pass shortly before it expires and
     * reloads the core so the new CONNECT carries it. Does nothing for any other server.
     */
    private fun startFirefoxPassKeeper() {
        firefoxPassJob?.cancel()
        val fx = net.drvpn.app.handler.FirefoxVpnManager
        if (!fx.isFirefox(currentConfig)) return
        firefoxPassJob = watchdogScope.launch {
            // If the pass the core just started with is missing or past its rotation point, mint one
            // now (off this thread) and reload so the tunnel authenticates. The initial CONNECT may
            // fail until this lands; the reload fixes it within a few seconds.
            if (fx.cachedPass() == null || System.currentTimeMillis() >= fx.passRotationAt()) {
                renewFirefoxPass(fx)
            }
            while (isActive) {
                val rotateAt = fx.passRotationAt()
                val wait = (rotateAt - System.currentTimeMillis()).coerceIn(30_000L, 60 * 60_000L)
                delay(wait)
                if (!isActive || !isRunning() || isReloading) continue
                if (!fx.isFirefox(currentConfig)) return@launch
                renewFirefoxPass(fx)
            }
        }
    }

    private suspend fun renewFirefoxPass(fx: net.drvpn.app.handler.FirefoxVpnManager) {
        if (!isRunning() || isReloading) return
        val renewed = runCatching { fx.ensurePass() }
            .onFailure {
                LogUtil.w(AppConfig.TAG, "FirefoxVpn: pass renewal failed: ${it.message}")
                runCatching { net.drvpn.app.handler.DiagnosticsReporter.report("firefox_pass") }
            }
            .isSuccess
        if (renewed && isRunning() && !isReloading) withContext(Dispatchers.Main) { reloadCore() }
    }

    // ---------- Dr VPN: emergency extra hop ----------
    private var emergencyJob: Job? = null

    /**
     * Emergency extra hop: the first option was started with the core; when it does not connect in
     * time the next one is put in its place, until one works. When none does, the first one stays.
     */
    private fun startEmergencySearch(service: Service) {
        emergencyJob?.cancel()
        emergencyJob = null
        val config = currentConfig ?: return
        if (!ExtraHopManager.isEmergency() || ExtraHopManager.hopProfile(service, config) == null) return
        MmkvManager.encodeSettings(AppConfig.PREF_EMERGENCY_STATE, "searching")
        emergencyJob = watchdogScope.launch {
            val candidates = ExtraHopManager.emergencyCandidates()
            for ((index, kind) in candidates.withIndex()) {
                if (index > 0) {
                    LogUtil.i(AppConfig.TAG, "Emergency: trying ${kind.value}")
                    ExtraHopManager.emergencyKind = kind
                    val reloaded = withContext(Dispatchers.Main) { reloadCore() }
                    if (!reloaded) return@launch
                }
                val tryMs = if (kind == ExtraHopKind.TOR) EMERGENCY_TOR_TRY_MS else EMERGENCY_TRY_MS
                if (waitForConnection(tryMs)) {
                    LogUtil.i(AppConfig.TAG, "Emergency: connected with ${kind.value}")
                    MmkvManager.encodeSettings(AppConfig.PREF_EMERGENCY_STATE, "ok")
                    return@launch
                }
                if (!isRunning()) return@launch
            }
            LogUtil.w(AppConfig.TAG, "Emergency: no option connected, going back to ${candidates.first().value}")
            MmkvManager.encodeSettings(AppConfig.PREF_EMERGENCY_STATE, "failed")
            ExtraHopManager.emergencyKind = candidates.first()
            withContext(Dispatchers.Main) { reloadCore() }
        }
    }

    /** Whether the connection answers within [timeoutMs]. */
    private suspend fun waitForConnection(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(EMERGENCY_CHECK_MS)
            if (!isRunning()) return false
            if (isReloading) continue
            val ok = runCatching { coreController.measureDelay(SettingsManager.getDelayTestUrl()) >= 0 }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    // ---------- Dr VPN: background auto-reconnect ----------
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null

    /**
     * Runs in the VPN process, so it works with the app closed. Every minute the link is tested;
     * after two failures in a row the fastest other pinged server of the same subscription is
     * selected and the core is reloaded in place (the VPN interface stays up, nothing leaks).
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = watchdogScope.launch {
            var failures = 0
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                if (!isRunning() || isReloading) continue
                // The emergency search tests the connection itself while it runs.
                if (emergencyJob?.isActive == true) {
                    failures = 0
                    continue
                }
                // Aether finds and keeps a working WARP endpoint itself, and its first scan can take a while.
                if (AetherManager.isAether(currentConfig)) {
                    failures = 0
                    continue
                }
                // The extra hop's Aether may still be scanning: switching servers would not help.
                if ((AetherManager.isRunning() && !AetherManager.isListening()) ||
                    (LanternManager.isRunning() && !LanternManager.isListening())
                ) {
                    failures = 0
                    continue
                }
                if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_DRVPN_AUTO_RECONNECT, true)) {
                    failures = 0
                    continue
                }
                val ok = runCatching { coreController.measureDelay(SettingsManager.getDelayTestUrl()) >= 0 }.getOrDefault(false) ||
                        runCatching { coreController.measureDelay(SettingsManager.getDelayTestUrl(true)) >= 0 }.getOrDefault(false)
                if (ok) {
                    failures = 0
                    continue
                }
                failures++
                LogUtil.w(AppConfig.TAG, "Watchdog: connection check failed ($failures)")
                if (failures < 2) continue
                failures = 0
                val next = nextBestServer() ?: continue
                LogUtil.i(AppConfig.TAG, "Watchdog: switching to $next")
                MmkvManager.setSelectServer(next)
                withContext(Dispatchers.Main) {
                    if (reloadCore()) {
                        getService()?.let { MessageHelper.sendMsg2UI(it, AppConfig.MSG_AUTO_SWITCHED, next) }
                        NotificationManager.showNotification(MmkvManager.decodeServerConfig(next))
                    }
                }
            }
        }
    }

    /** Fastest server with a successful saved ping in the current subscription, other than the current one. */
    private fun nextBestServer(): String? {
        val current = MmkvManager.getSelectServer() ?: return null
        val subId = MmkvManager.decodeServerConfig(current)?.subscriptionId.orEmpty()
        return MmkvManager.decodeServerList(subId)
            .asSequence()
            .filter { it != current && !net.drvpn.app.handler.BuiltinServers.isBuiltin(it) }
            .mapNotNull { guid -> MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis?.takeIf { it > 0L }?.let { guid to it } }
            .minByOrNull { it.second }
            ?.first
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        // Firefox VPN uses whatever pass is already cached here; minting is never done on this path,
        // because it blocks and startForeground() runs just below. startFirefoxPassKeeper() mints and
        // reloads off-thread when the cached pass is missing or stale.
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        LogUtil.d(AppConfig.TAG, result.content)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        // Aether runs as a program next to Xray; another server ends the one a reload leaves.
        val hop = ExtraHopManager.hopProfile(service, config)
        MmkvManager.encodeSettings(AppConfig.PREF_EXTRA_HOP_ACTIVE, hop?.let { ExtraHopManager.activeLabel(it) }.orEmpty())
        val aetherHop = hop?.takeIf { it.configType == EConfigType.AETHER }
        if (!LanternManager.isHop(hop)) LanternManager.stop()
        // ByeDPI starts before Xray, so the first connections to the server already find it.
        if (ByeDpiManager.isHop(hop)) ByeDpiManager.start(service) else ByeDpiManager.stop()
        if (!AetherManager.isAether(config) && aetherHop == null) AetherManager.stop(service)
        coreController.startLoop(result.content, tunFd)
        // The hop programs start after Xray: Aether sends its traffic (and Psiphon's) through
        // Xray's upstream inbound, and Psiphon doesn't recover when that port isn't there yet.
        if (LanternManager.isHop(hop)) LanternManager.start(service)
        if (AetherManager.isAether(config)) {
            AetherManager.start(service, config)
        } else if (aetherHop != null) {
            AetherManager.start(service, aetherHop)
        }

        if (!isRunning()) {
            error("Core failed to start")
        }

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (!isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
            net.drvpn.app.handler.StatsManager.countConnect()
            RiseupManager.prefetchThroughProxy(SettingsManager.getHttpPort(), SettingsManager.getSocksUsername(), SettingsManager.getSocksPassword())
        }
        NotificationManager.startSpeedNotification()
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        connectionTestScope.coroutineContext.cancelChildren()
        watchdogJob?.cancel()
        watchdogJob = null
        emergencyJob?.cancel()
        emergencyJob = null
        firefoxPassJob?.cancel()
        firefoxPassJob = null
        val service = getService() ?: return false

        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null
        isOpenVpnRunning = false

        if (isRunning()) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    coreController.stopLoop()
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
                }
            }
        }

        AetherManager.stopInBackground()
        LanternManager.stopInBackground()
        ByeDpiManager.stopInBackground()
        MmkvManager.encodeSettings(AppConfig.PREF_EXTRA_HOP_ACTIVE, "")

        // Close existing browser dialer
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = { reloadCore() },
        ).also { it.register() }
    }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        return try {
            val tunFd = currentVpnInterface

            isReloading = true
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            coreController.stopLoop()
            launchCore(service, tunFd, isReload = true)

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return emptyList()

        val payload = coreController.queryAllOutboundTrafficStats()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                ensureActive()
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            ensureActive()
            val endpoint = if (time >= 0) SpeedtestManager.getRemoteIPInfo() else null
            val result = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = endpoint?.country,
                ipAddress = endpoint?.ipAddress,
            )
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, result, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning() || isOpenVpnRunning) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
