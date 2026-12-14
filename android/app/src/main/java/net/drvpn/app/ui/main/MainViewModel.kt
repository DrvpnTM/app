package net.drvpn.app.ui.main

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import net.drvpn.app.AppConfig
import net.drvpn.app.R
import net.drvpn.app.dto.ConnectionTestResult
import net.drvpn.app.enums.EConfigType
import net.drvpn.app.dto.GroupMapItem
import net.drvpn.app.dto.LocateTarget
import net.drvpn.app.dto.RealPingResult
import net.drvpn.app.dto.TestServiceMessage
import net.drvpn.app.dto.entities.ProfileItem
import net.drvpn.app.dto.entities.ServersCache
import net.drvpn.app.dto.entities.SubscriptionCache
import net.drvpn.app.extension.delay
import net.drvpn.app.extension.isComplexType
import net.drvpn.app.extension.matchesPattern
import net.drvpn.app.extension.moveItem
import net.drvpn.app.core.ExtraHopKind
import net.drvpn.app.core.ExtraHopManager
import net.drvpn.app.core.ExtraHopMode
import net.drvpn.app.core.LauncherManager
import net.drvpn.app.handler.SpeedtestManager
import net.drvpn.app.handler.AnnouncementManager
import net.drvpn.app.handler.AppUpdater
import net.drvpn.app.handler.AppLog
import net.drvpn.app.handler.MmkvManager
import net.drvpn.app.handler.ServerCountryManager
import net.drvpn.app.handler.SettingsManager
import net.drvpn.app.ui.base.BaseViewModel
import net.drvpn.app.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.PatternSyntaxException

private fun applyTestDelayResults(
    servers: List<ServersCache>,
    updates: Map<String, Long>,
): List<ServersCache> = servers.map { server ->
    val delayMillis = updates[server.guid]
    if (delayMillis == null || delayMillis == server.testDelayMillis) {
        server
    } else {
        server.copy(testDelayMillis = delayMillis)
    }
}

private fun applyTestDelayResultsToRows(
    rows: List<ServerRowUiModel>,
    updates: Map<String, Long>,
): List<ServerRowUiModel> = rows.map { row ->
    val delayMillis = updates[row.guid]
    if (delayMillis == null || delayMillis == row.testDelayMillis) {
        row
    } else {
        row.copy(testDelayMillis = delayMillis)
    }
}

class MainViewModel(
    application: Application,
    private val dataSource: MainDataSource
) : BaseViewModel(application) {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
    private val preloadDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    // ---------- UI state ----------
    private val _uiState = MutableStateFlow(
        MainUiState(
            selectedGroupId = dataSource.getSelectedSubscriptionId(),
            selectedGuid = dataSource.getSelectServer(),
            confirmRemove = dataSource.getConfirmRemove(),
            doubleColumnDisplay = dataSource.getDoubleColumnDisplay(),
            showServersWithoutPing = dataSource.getShowServersWithoutPing(),
            gamingMode = MmkvManager.decodeSettingsBool(AppConfig.PREF_GAMING_MODE, false)
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // ---------- Keyword filtering ----------
    @Volatile
    private var keywordFilter: String = ""
    private var filterJob: Job? = null

    // ---------- Groups & cache ----------
    private val cacheMutex = Mutex()
    private val groupDataCache = mutableMapOf<String, List<ServersCache>>()
    private val groupUiFlows = ConcurrentHashMap<String, MutableStateFlow<ServerGroupUiState>>()
    private val groupServerFlows = ConcurrentHashMap<String, StateFlow<List<ServersCache>>>()
    private val groupLoadMutexes = ConcurrentHashMap<String, Mutex>()
    private val serverOrderPersistenceJobs = mutableMapOf<String, Job>()

    private var setupGroupJob: Job? = null
    private var preloadJob: Job? = null
    private var selectedGroupLoadJob: Job? = null
    private var reloadJob: Job? = null
    private var testResultFlushJob: Job? = null
    private val pendingTestResults = linkedMapOf<String, Long>()

    private val testRequests = MainTestRequests()
    private var bulkTestJob: Job? = null

    private val initialPageReady = CompletableDeferred<Unit>()

    /** Groups already auto-pinged; cleared when servers are imported or refreshed so new servers get tested. */
    private val autoPingedGroups: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var autoPingWatchJob: Job? = null

    private val countryLookupJobs = ConcurrentHashMap<String, Job>()

    // ---------- Service events ----------
    init {
        // Update check first, so a new version is offered as soon as the app opens.
        checkForUpdate()
        collectServiceEvents()
        collectSelectedServerName()
        watchAutoPing()
        setupGroupTab()
        loadAnnouncement()
        autoFetchFreeServersIfEmpty()
    }

    // So a fresh install does not show an empty server list and look broken, fetch the built-in
    // free subscription immediately on open when it has no servers yet (the periodic updater may
    // not have run). Runs once per process; retries on the next launch if it is still empty.
    private var triedAutoFetchFreeServers = false
    private fun autoFetchFreeServersIfEmpty() {
        if (triedAutoFetchFreeServers) return
        if (MmkvManager.decodeServerList(AppConfig.FREE_SUBSCRIPTION_ID).isNotEmpty()) return
        triedAutoFetchFreeServers = true
        launchLoading {
            val result = withContext(ioDispatcher) {
                runCatching { dataSource.updateConfigViaSubAll() }.getOrNull()
            }
            if ((result?.configCount ?: 0) > 0) {
                autoPingedGroups.clear()
                setupGroupTab(forceRefresh = true)
                refreshSelectedGuid()
            }
        }
    }

    // ---------- App update (Dr VPN) ----------
    private fun checkForUpdate() {
        viewModelScope.launch(ioDispatcher) {
            val update = AppUpdater.checkOnOpen() ?: return@launch
            _uiState.update { it.copy(update = update, updateProgress = null, updateFailed = false) }
        }
    }

    private var updateJob: Job? = null

    /** Settings was opened to allow installing the update; it continues on its own when the user comes back. */
    private var awaitingInstallPermission = false

    /** Called when the home screen shows again (e.g. back from Settings). */
    fun onScreenResumed() {
        if (awaitingInstallPermission && uiState.value.update != null && AppUpdater.canInstall(app)) {
            awaitingInstallPermission = false
            startUpdate()
        }
    }

    /** Downloads the update (or reuses the downloaded file) and opens Android's installer. */
    private fun startUpdate() {
        val update = uiState.value.update ?: return
        val url = update.downloadUrl ?: return
        val version = update.latestVersion ?: return
        if (updateJob?.isActive == true) return
        if (!AppUpdater.canInstall(app)) {
            // Android asks once whether this app may install updates; the update goes on when the user comes back.
            awaitingInstallPermission = true
            AppUpdater.openInstallPermission(app)
            return
        }
        updateJob = viewModelScope.launch {
            _uiState.update { it.copy(updateProgress = 0, updateFailed = false) }
            val apk = AppUpdater.download(app, url, version) { percent ->
                _uiState.update { it.copy(updateProgress = percent) }
            }
            if (apk == null) {
                _uiState.update { it.copy(updateProgress = null, updateFailed = true) }
            } else {
                _uiState.update { it.copy(updateProgress = null) }
                runCatching { AppUpdater.install(app, apk) }
                    .onFailure {
                        LogUtil.e(AppConfig.TAG, "Failed to open the installer", it)
                        _uiState.update { s -> s.copy(updateFailed = true) }
                    }
            }
        }
    }

    private fun loadAnnouncement() {
        viewModelScope.launch(ioDispatcher) {
            val lang = runCatching { localizedContext.resources.configuration.locales[0].language }.getOrDefault("fa")
            val notice = runCatching { AnnouncementManager.fetch(lang) }.getOrNull() ?: return@launch
            _uiState.update { it.copy(announcement = notice) }
        }
    }

    // ---------- Auto ping (Dr VPN) ----------
    /**
     * While servers without ping are hidden, an untested group would look empty, so ping it once automatically.
     */
    private fun watchAutoPing() {
        viewModelScope.launch {
            _uiState
                .map { it.selectedGroupId }
                .distinctUntilChanged()
                .collect { groupId ->
                    autoPingWatchJob?.cancel()
                    autoPingWatchJob = launch {
                        mutableServerGroupState(groupId).collect { state -> maybeAutoPing(groupId, state) }
                    }
                }
        }
    }

    private fun maybeAutoPing(groupId: String, state: ServerGroupUiState) {
        val ui = uiState.value
        if (ui.showServersWithoutPing || ui.isTesting || groupId != ui.selectedGroupId) return
        if (state.allRows.isEmpty() || state.rows.isNotEmpty()) return
        if (!autoPingedGroups.add(groupId)) return
        testAllRealPing()
    }

    /** Resolves the selected server's display name for the home tab; re-resolved after group reloads so edits show up. */
    private fun collectSelectedServerName() {
        viewModelScope.launch {
            _uiState
                .map { it.selectedGuid to it.groups }
                .distinctUntilChanged()
                .collect { (guid, _) ->
                    val profile = if (guid.isNullOrEmpty()) {
                        null
                    } else {
                        withContext(ioDispatcher) {
                            runCatching { dataSource.decodeServerConfig(guid) }
                                .onFailure { LogUtil.e(AppConfig.TAG, "Failed to resolve selected server name", it) }
                                .getOrNull()
                        }
                    }
                    val name = profile?.let {
                        val flag = serverFlag(it)
                        val display = if (it.configType == EConfigType.AETHER) it.remarks
                        else serverDisplayName(serverCountry(it), appLocale())
                        if (flag.isEmpty()) display else "$flag $display"
                    }.orEmpty()
                    val onFree = profile?.subscriptionId == AppConfig.FREE_SUBSCRIPTION_ID
                    _uiState.update {
                        if (it.selectedGuid == guid) it.copy(selectedServerName = name, onFreeServer = onFree) else it
                    }
                }
        }
    }

    private fun collectServiceEvents() {
        viewModelScope.launch {
            dataSource.mainServiceEvent.collect { event ->
                handleServiceEvent(event)
            }
        }
    }

    private fun handleServiceEvent(event: MainServiceEvent) {
        when (event) {
            MainServiceEvent.StateRunning -> {
                updateRunningState(true, clearTestingText = false)
                markConnected(resume = true)
            }
            MainServiceEvent.StateNotRunning -> {
                updateRunningState(false, clearTestingText = false)
                markDisconnected()
            }
            MainServiceEvent.StateStartSuccess -> {
                toastSuccess(R.string.toast_services_success)
                updateRunningState(true)
                markConnected(resume = false)
            }
            MainServiceEvent.AutoSwitched -> {
                refreshSelectedGuid()
                toast(R.string.home_auto_switched)
                AppLog.add(dataSource.getString(R.string.home_auto_switched))
            }
            is MainServiceEvent.SpeedUpdate -> {
                if (uiState.value.isRunning) {
                    _uiState.update { it.copy(speedUp = event.up, speedDown = event.down, totalUp = event.totalUp, totalDown = event.totalDown) }
                }
            }

            is MainServiceEvent.StateStartFailure -> {
                // Plain-language message for users; the technical reason goes to the in-app log.
                toastError(R.string.home_connect_failed)
                AppLog.add(dataSource.getString(R.string.home_connect_failed) +
                        (event.message?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
                updateRunningState(false)
                markDisconnected()
                if (!retryOnAnotherServer()) offerRescue()
            }

            MainServiceEvent.StateStopSuccess -> {
                updateRunningState(false)
                markDisconnected()
            }
            is MainServiceEvent.MeasureDelayResult -> {
                if (!uiState.value.isRunning || !testRequests.completeCurrent(event.requestId)) return
                _uiState.update { it.copy(isTesting = testRequests.isTesting, status = MainStatus.ConnectionTest(event.result)) }
                onHealthResult(event.result.delayMillis >= 0)
            }

            is MainServiceEvent.MeasureConfigSuccess -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                queueTestResult(event.result, request)
            }

            is MainServiceEvent.MeasureConfigNotify -> {
                if (event.requestId == testRequests.bulk?.id) {
                    _uiState.update { it.copy(status = MainStatus.TestProgress(event.progress)) }
                }
            }

            is MainServiceEvent.MeasureConfigFinish -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                val scheduledFlush = testResultFlushJob
                testResultFlushJob = viewModelScope.launch {
                    scheduledFlush?.cancelAndJoin()
                    if (testRequests.bulk?.id != request.id) return@launch
                    flushPendingTestResults(request)
                    onTestsFinished(request.id)
                }
            }

            is MainServiceEvent.MeasureDelayCancelled -> {
                if (testRequests.completeCurrent(event.requestId)) resetTestStatus()
            }

            is MainServiceEvent.MeasureConfigCancelled -> {
                if (testRequests.completeBulk(event.requestId) != null) {
                    cancelPendingTestResults()
                    clearPingPending()
                    resetTestStatus()
                }
            }
        }
    }

    private fun queueTestResult(result: RealPingResult, request: MainTestRequests.Bulk) {
        pendingTestResults[result.guid] = result.delayMillis
        if (testResultFlushJob?.isActive == true) return

        testResultFlushJob = viewModelScope.launch {
            while (pendingTestResults.isNotEmpty()) {
                delay(TEST_RESULT_FLUSH_INTERVAL_MS)
                flushPendingTestResults(request)
            }
        }
    }

    private suspend fun flushPendingTestResults(request: MainTestRequests.Bulk) {
        if (pendingTestResults.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return

        val updates = cacheMutex.withLock {
            val drained = pendingTestResults.toMap()
            pendingTestResults.clear()
            groupDataCache[request.groupId]?.let { cached ->
                groupDataCache[request.groupId] = applyTestDelayResults(cached, drained)
            }
            drained
        }
        if (updates.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return
        mutableServerGroupState(request.groupId).update { current ->
            val allRows = applyTestDelayResultsToRows(current.allRows, updates)
            current.copy(
                servers = applyTestDelayResults(current.servers, updates),
                rows = visibleRows(allRows),
                allRows = allRows,
            )
        }
    }

    internal fun formatStatus(status: MainStatus): String = when (status) {
        MainStatus.Disconnected -> dataSource.getString(R.string.connection_not_connected)
        MainStatus.Connected -> dataSource.getString(R.string.connection_connected)
        MainStatus.Testing -> dataSource.getString(R.string.connection_test_testing)
        is MainStatus.TestProgress -> dataSource.getString(
            R.string.connection_running_task_left,
            status.progress
        )

        is MainStatus.ConnectionTest -> formatConnectionTestResult(status.result)
    }

    private fun formatConnectionTestResult(result: ConnectionTestResult): String {
        val status = if (result.delayMillis >= 0) {
            val delay = dataSource.getString(R.string.server_test_delay_value, result.delayMillis)
            dataSource.getString(R.string.connection_test_available, delay)
        } else {
            val detail = result.errorMessage.ifBlank {
                dataSource.getString(R.string.connection_test_empty_message)
            }
            dataSource.getString(R.string.connection_test_error, detail)
        }

        if (result.delayMillis < 0 || (result.country == null && result.ipAddress == null)) {
            return status
        }

        val unknown = dataSource.getString(R.string.value_unknown)
        return "$status\n(${result.country ?: unknown}) ${result.ipAddress ?: unknown}"
    }

    // ---------- Public state accessors ----------
    fun serversForGroup(groupId: String): StateFlow<List<ServersCache>> =
        groupServerFlows.computeIfAbsent(groupId) {
            val groupState = mutableServerGroupState(groupId)
            groupState
                .map { it.servers }
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                    initialValue = groupState.value.servers,
                )
        }

    internal fun serverGroupState(groupId: String): StateFlow<ServerGroupUiState> =
        mutableServerGroupState(groupId).asStateFlow()

    private fun mutableServerGroupState(groupId: String): MutableStateFlow<ServerGroupUiState> =
        groupUiFlows.computeIfAbsent(groupId) { MutableStateFlow(ServerGroupUiState()) }

    private fun currentServers(): List<ServersCache> =
        mutableServerGroupState(uiState.value.selectedGroupId).value.servers

    // ---------- Action handler ----------
    fun onAction(action: MainAction) {
        when (action) {
            MainAction.Initialize -> initialize()
            MainAction.RefreshGroups -> {
                autoPingedGroups.clear()
                setupGroupTab(forceRefresh = true)
            }
            MainAction.TestAllServers -> testAllRealPing(true)
            MainAction.TestRealAllServers -> testAllRealPing()
            is MainAction.SmartUnlock -> smartUnlock(action.probeUrl)
            MainAction.CancelTesting -> cancelAllPing()
            MainAction.RemoveAllServers -> removeAllServerAsync()
            MainAction.RemoveDuplicateServers -> removeDuplicateServerAsync()
            MainAction.RemoveInvalidServers -> removeInvalidServerAsync()
            MainAction.SortByTestResults -> sortByTestResultsAsync()
            MainAction.UpdateSubscriptions -> importConfigViaSub()
            MainAction.ExportAll -> exportAllAsync()
            is MainAction.SelectGroup -> {
                subscriptionIdChanged(action.groupId)
                loadSubscriptionInfo(action.groupId)
            }
            is MainAction.SelectServer -> updateSelectedGuid(action.guid)
            is MainAction.RemoveServer -> removeServerAndRefresh(action.guid)
            is MainAction.Search -> filterConfig(action.query)
            is MainAction.SetShowServersWithoutPing -> setShowServersWithoutPing(action.show)
            MainAction.SelectFastest -> selectFastest()
            MainAction.RescueAccept -> acceptRescue()
            MainAction.ToggleGaming -> toggleGaming()
            MainAction.ApplyChain -> if (uiState.value.isRunning) dataSource.sendMsg2Service(AppConfig.MSG_STATE_RESTART, "")
            MainAction.RescueDismiss -> {
                if (uiState.value.rescue == RescueState.Offer) rescueDeclined = true
                _uiState.update { it.copy(rescue = null) }
            }
            MainAction.StartUpdate -> startUpdate()
            MainAction.CheckUpdate -> checkForUpdate()
            MainAction.UpdateLater -> {
                updateJob?.cancel()
                AppUpdater.later(uiState.value.update?.latestVersion)
                _uiState.update { it.copy(update = null, updateProgress = null, updateFailed = false) }
            }
            is MainAction.DismissAnnouncement -> {
                AnnouncementManager.dismiss(action.id)
                _uiState.update { it.copy(announcement = null) }
            }
            is MainAction.ImportBatchConfig -> importBatchConfig(action.configText)
            MainAction.LocateHandled -> consumeLocateTarget()
            is MainAction.ShareQRCode -> {
                val bitmap = dataSource.share2QRCode(action.guid)
                if (bitmap == null) {
                    toastError(R.string.qr_transfer_unavailable)
                } else {
                    val name = MmkvManager.decodeServerConfig(action.guid)?.remarks.orEmpty()
                    _uiState.update { it.copy(shareQRCodeBitmap = bitmap, shareQRCodeName = name) }
                }
            }

            MainAction.DismissQRCodeDialog -> {
                _uiState.update { it.copy(shareQRCodeBitmap = null) }
            }

            MainAction.ToggleService,
            MainAction.TestCurrentServer,
            MainAction.ImportQRcode,
            MainAction.ImportClipboard,
            MainAction.ImportConfigLocal,
            MainAction.FirefoxVpn,
            is MainAction.ImportManually,
            MainAction.RestartService,
            MainAction.LocateSelectedServer,
            is MainAction.EditServer,
            is MainAction.ShareClipboard,
            is MainAction.ShareFullContent -> {
                // Handled by Activity via its onAction lambda
            }
        }
    }

    // ---------- Initialization ----------
    fun initialize() {
        viewModelScope.launch(preloadDispatcher) {
            try {
                initialPageReady.await()
                delay(32)
                dataSource.initAssets()
                dataSource.syncSubscriptions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Main background initialization failed", error)
            }
        }
    }

    fun refreshUiSettings() {
        _uiState.update {
            it.copy(
                confirmRemove = dataSource.getConfirmRemove(),
                doubleColumnDisplay = dataSource.getDoubleColumnDisplay()
            )
        }
    }

    // ---------- Group & server loading ----------
    private suspend fun buildServersCache(guids: List<String>): List<ServersCache> =
        guids.mapNotNull { guid ->
            currentCoroutineContext().ensureActive()
            val profile = dataSource.decodeServerConfig(guid) ?: return@mapNotNull null
            val affiliation = dataSource.decodeAffiliationInfo(guid)
            ServersCache(
                guid = guid,
                profile = profile.copy(),
                testDelayMillis = affiliation?.testDelayMillis ?: 0L
            )
        }

    private suspend fun loadGroup(
        groupId: String,
        forceRefresh: Boolean = false
    ): List<ServersCache> {
        val loadMutex = groupLoadMutexes.computeIfAbsent(groupId) { Mutex() }
        return loadMutex.withLock {
            if (!forceRefresh) {
                cacheMutex.withLock { groupDataCache[groupId]?.let { return@withLock it } }
            }
            val servers = buildServersCache(dataSource.getServerGuidList(groupId))
            currentCoroutineContext().ensureActive()
            cacheMutex.withLock { groupDataCache[groupId] = servers }
            servers
        }
    }

    private fun applyKeywordFilter(servers: List<ServersCache>): List<ServersCache> {
        val keyword = keywordFilter.trim()
        if (keyword.isEmpty()) return servers
        val regex = try {
            Regex(keyword, RegexOption.IGNORE_CASE)
        } catch (_: PatternSyntaxException) {
            return servers
        }
        return servers.filter { cache ->
            val profile = cache.profile
            profile.remarks.matchesPattern(regex, keyword) ||
                    profile.description.orEmpty().matchesPattern(regex, keyword) ||
                    profile.server.orEmpty().matchesPattern(regex, keyword) ||
                    profile.configType.name.matchesPattern(regex, keyword)
        }
    }

    private fun updateGroupUi(groupId: String, servers: List<ServersCache>) {
        val filteredServers = applyKeywordFilter(servers)
        val allRows = buildServerRows(groupId, filteredServers)
        mutableServerGroupState(groupId).value = ServerGroupUiState(
            servers = filteredServers,
            rows = visibleRows(allRows),
            allRows = allRows
        )
        resolveServerCountries(groupId, filteredServers)
    }

    /** Looks up server countries in the background and adds flags to the rows once known. */
    private fun resolveServerCountries(groupId: String, servers: List<ServersCache>) {
        val hosts = servers.mapNotNull { it.profile.server?.takeIf { host -> host.isNotBlank() } }
            .filter { ServerCountryManager.countryCode(it) == null }
        if (hosts.isEmpty() || countryLookupJobs[groupId]?.isActive == true) return
        countryLookupJobs[groupId] = viewModelScope.launch(ioDispatcher) {
            val port = if (uiState.value.isRunning) SettingsManager.getHttpPort() else 0
            if (!ServerCountryManager.resolveMissing(hosts, port)) return@launch
            mutableServerGroupState(groupId).update { current ->
                val allRows = current.allRows.map {
                    it.copy(flag = serverFlag(it.profile), country = serverCountry(it.profile).orEmpty())
                }
                current.copy(rows = visibleRows(allRows), allRows = allRows)
            }
        }
    }

    /**
     * Servers that were visible when a ping test started. They stay listed while their new result is
     * pending, so the list (and the TV remote's focus) does not empty out at the start of every test.
     */
    @Volatile
    private var pingPendingGuids: Set<String> = emptySet()

    /** Hides servers without a successful ping unless the user ticked "show servers without ping". */
    private fun visibleRows(allRows: List<ServerRowUiModel>): List<ServerRowUiModel> {
        val ui = uiState.value
        val pending = pingPendingGuids
        val rows = allRows.filter { row ->
            !ui.gamingMode || ExtraHopManager.isGamingServer(row.profile)
        }.filter { row ->
            ui.showServersWithoutPing || row.testDelayMillis > 0L ||
                (row.testDelayMillis == 0L && row.guid in pending) ||
                // Aether only answers a ping while it runs, so its servers always stay listed.
                row.profile.configType == EConfigType.AETHER
        }
        // Fastest first. Not while a test runs: rows would jump under the user's finger / TV focus.
        return if (ui.isTesting) rows else rows.sortedWith(serverPingOrder)
    }

    private fun clearPingPending() {
        if (pingPendingGuids.isEmpty()) return
        pingPendingGuids = emptySet()
        groupUiFlows.values.forEach { flow ->
            flow.update { current -> current.copy(rows = visibleRows(current.allRows)) }
        }
    }

    /**
     * Gaming mode on: only WireGuard servers are listed and the lowest ping is picked (pinging
     * first when none has a result); a running connection restarts without its extra hop.
     */
    private fun toggleGaming() {
        val on = !uiState.value.gamingMode
        MmkvManager.encodeSettings(AppConfig.PREF_GAMING_MODE, on)
        _uiState.update { it.copy(gamingMode = on) }
        groupUiFlows.values.forEach { flow ->
            flow.update { current -> current.copy(rows = visibleRows(current.allRows)) }
        }
        if (!on) {
            toast(R.string.gaming_off)
            if (uiState.value.isRunning) dataSource.sendMsg2Service(AppConfig.MSG_STATE_RESTART, "")
            return
        }
        val hasWireGuard = mutableServerGroupState(uiState.value.selectedGroupId).value.allRows
            .any { ExtraHopManager.isGamingServer(it.profile) }
        if (!hasWireGuard) {
            toast(R.string.gaming_no_servers)
            return
        }
        toast(R.string.gaming_on)
        val gamingRows = mutableServerGroupState(uiState.value.selectedGroupId).value.allRows
            .filter { ExtraHopManager.isGamingServer(it.profile) }
        // Only WARP (Aether) ones: they can't be pinged, so take the first.
        if (gamingRows.all { it.profile.configType == EConfigType.AETHER }) {
            selectAndApply(gamingRows.first().guid, announce = false)
            return
        }
        val current = uiState.value.selectedGuid
        val currentOk = mutableServerGroupState(uiState.value.selectedGroupId).value.allRows
            .any { it.guid == current && ExtraHopManager.isGamingServer(it.profile) }
        if (!currentOk || fastestServerGuid() != null) selectFastest()
        else if (uiState.value.isRunning) dataSource.sendMsg2Service(AppConfig.MSG_STATE_RESTART, "")
    }

    private fun setShowServersWithoutPing(show: Boolean) {
        if (show == uiState.value.showServersWithoutPing) return
        _uiState.update { it.copy(showServersWithoutPing = show) }
        viewModelScope.launch(ioDispatcher) { dataSource.setShowServersWithoutPing(show) }
        groupUiFlows.values.forEach { flow ->
            flow.update { current -> current.copy(rows = visibleRows(current.allRows)) }
        }
        val groupId = uiState.value.selectedGroupId
        maybeAutoPing(groupId, mutableServerGroupState(groupId).value)
    }

    private fun buildServerRows(groupId: String, servers: List<ServersCache>): List<ServerRowUiModel> {
        val subscriptionRemarks = if (groupId.isEmpty()) {
            servers.asSequence()
                .map { it.profile.subscriptionId }
                .filter { it.isNotEmpty() }
                .distinct()
                .associateWith { subscriptionId ->
                    dataSource.getSubscriptionItem(subscriptionId)?.remarks.orEmpty()
                }
        } else {
            emptyMap()
        }
        return servers.map { server ->
            buildServerRowUiModel(
                server = server,
                subscriptionRemarks = subscriptionRemarks[server.profile.subscriptionId].orEmpty()
            )
        }
    }

    fun getSubscriptions(): List<SubscriptionCache> = dataSource.getSubscriptions()

    private fun resolveSelectedGroup(groups: List<GroupMapItem>): String {
        val current = uiState.value.selectedGroupId
        val resolved = when {
            groups.isEmpty() -> ""
            groups.any { it.id == current } -> current
            else -> groups.first().id
        }
        if (resolved != current) {
            dataSource.setSelectedSubscriptionId(resolved)
        }
        return resolved
    }

    private fun radialPreloadOrder(groups: List<GroupMapItem>, selectedIndex: Int): List<String> {
        if (groups.isEmpty()) return emptyList()
        val result = ArrayList<String>((groups.size - 1).coerceAtLeast(0))
        for (distance in 1 until groups.size) {
            val right = selectedIndex + distance
            val left = selectedIndex - distance
            if (right in groups.indices) result += groups[right].id
            if (left in groups.indices) result += groups[left].id
        }
        return result
    }

    fun setupGroupTab(forceRefresh: Boolean = false): Job {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()

        return viewModelScope.launch(ioDispatcher) {
            try {
                if (forceRefresh) {
                    cacheMutex.withLock { groupDataCache.clear() }
                }
                val groups = dataSource.getSubscriptions().map {
                    GroupMapItem(id = it.guid, remarks = it.subscription.remarks)
                }
                val selectedGroup = resolveSelectedGroup(groups)
                val validIds = groups.mapTo(HashSet()) { it.id }
                groupUiFlows.keys.removeAll { it !in validIds }
                groupServerFlows.keys.removeAll { it !in validIds }
                groupLoadMutexes.keys.removeAll { it !in validIds }

                _uiState.update {
                    it.copy(
                        groups = groups,
                        selectedGroupId = selectedGroup,
                        subscription = runCatching { dataSource.getSubscriptionItem(selectedGroup) }.getOrNull(),
                        selectedGuid = dataSource.getSelectServer(),
                    )
                }
                groups.forEach { mutableServerGroupState(it.id) }

                if (groups.isEmpty()) {
                    cacheMutex.withLock { groupDataCache.clear() }
                    return@launch
                }

                val selectedServers = loadGroup(selectedGroup, forceRefresh)
                updateGroupUi(selectedGroup, selectedServers)

                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }

                val selectedIndex =
                    groups.indexOfFirst { it.id == selectedGroup }.coerceAtLeast(0)
                val preloadOrder = radialPreloadOrder(groups, selectedIndex)
                preloadJob = viewModelScope.launch(preloadDispatcher) {
                    preloadOrder.forEach { groupId ->
                        ensureActive()
                        delay(32)
                        val servers = loadGroup(groupId, forceRefresh)
                        updateGroupUi(groupId, servers)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to set up group tabs", error)
            } finally {
                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }
            }
        }.also { setupGroupJob = it }
    }

    // ---------- Business actions (coroutine-based) ----------
    private fun importBatchConfig(configText: String) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val (count, countSub) = dataSource.importBatchConfig(
                        configText, uiState.value.selectedGroupId, true
                    )
                    if (count > 0 || countSub > 0) autoPingedGroups.clear()
                    when {
                        count > 0 -> {
                            toast(dataSource.getString(R.string.title_import_config_count, count))
                            setupGroupTab(forceRefresh = true)
                        }

                        countSub > 0 -> setupGroupTab(forceRefresh = true)
                        else -> toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to import batch config", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun importConfigViaSub() {
        val subId = uiState.value.selectedGroupId
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val result = if (subId.isEmpty()) {
                        dataSource.updateConfigViaSubAll()
                    } else {
                        val item = dataSource.getSubscriptionItem(subId) ?: return@withContext
                        dataSource.updateConfigViaSub(SubscriptionCache(subId, item))
                    }
                    when {
                        result.successCount + result.failureCount + result.skipCount == 0 ->
                            toast(R.string.title_update_subscription_no_subscription)

                        result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                            toast(
                                getQuantityString(
                                    R.plurals.title_update_config_count,
                                    result.configCount,
                                    result.configCount,
                                )
                            )

                        else ->
                            toast(dataSource.getString(R.string.title_update_subscription_result, result.configCount, result.successCount, result.failureCount, result.skipCount))
                    }
                    if (result.configCount > 0) {
                        autoPingedGroups.clear()
                        setupGroupTab(forceRefresh = true)
                        refreshSelectedGuid()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun exportAllAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val groupId = uiState.value.selectedGroupId
                    val list = if (groupId.isEmpty() && keywordFilter.isEmpty()) {
                        dataSource.getServerGuidList("")
                    } else {
                        currentServers().map { it.guid }
                    }
                    val ret = dataSource.shareNonCustomConfigsToClipboard(list)
                    if (ret > 0) {
                        toast(dataSource.getString(R.string.title_export_config_count, ret))
                    } else {
                        toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Export failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeAllServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count =
                        if (uiState.value.selectedGroupId.isEmpty() && keywordFilter.isEmpty()) {
                            dataSource.removeAllServer()
                        } else {
                            val guids = currentServers().map { it.guid }
                            guids.forEach { dataSource.removeServer(it) }
                            guids.size
                        }
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                    }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete all failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeDuplicateServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val seen = HashSet<ProfileItem>()
                    val duplicates = ArrayList<String>()
                    currentServers().forEach { server ->
                        val profile = server.profile
                        if (!profile.configType.isComplexType()) {
                            val identity = profile.duplicateIdentity()
                            if (!seen.add(identity)) duplicates += server.guid
                        }
                    }
                    duplicates.forEach { dataSource.removeServer(it) }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_duplicate_config_count, duplicates.size))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete duplicate failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count = removeInvalidServerInternal()
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                        setupGroupTab(forceRefresh = true)
                    }
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete invalid failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerInternal(): Int {
        val visibleServersOnly =
            uiState.value.selectedGroupId.isNotEmpty() || keywordFilter.isNotBlank()
        return if (visibleServersOnly) {
            currentServers().sumOf { server ->
                dataSource.removeInvalidServerByGuid(server.guid)
            }
        } else {
            dataSource.removeInvalidServersInGroup("")
        }
    }

    private fun sortByTestResultsAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    sortByTestResultsInternal()
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Sort by test results failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun sortByTestResultsInternal() {
        val subs = if (uiState.value.selectedGroupId.isEmpty()) {
            dataSource.getSubsList()
        } else {
            listOf(uiState.value.selectedGroupId)
        }
        subs.forEach { dataSource.sortByTestResultsForSub(it) }
    }

    fun subscriptionIdChanged(id: String) {
        if (_uiState.value.groups.none { it.id == id }) return
        mutableServerGroupState(id)
        if (uiState.value.selectedGroupId != id) {
            dataSource.setSelectedSubscriptionId(id)
            _uiState.update { it.copy(selectedGroupId = id) }
        }
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            try {
                updateGroupUi(id, loadGroup(id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load selected group: $id", error)
            }
        }
    }

    fun reloadServerList() {
        val groupId = uiState.value.selectedGroupId
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
        }
    }

    fun reloadAllGroups(groupIds: List<String>) {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch(preloadDispatcher) {
            val selected = uiState.value.selectedGroupId
            val order = buildList {
                if (selected in groupIds) add(selected)
                addAll(groupIds.filter { it != selected })
            }
            order.forEachIndexed { index, groupId ->
                ensureActive()
                if (index > 0) delay(32)
                updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
            }
        }
    }

    fun filterConfig(keyword: String) {
        if (keyword == keywordFilter) return
        keywordFilter = keyword
        filterJob?.cancel()
        filterJob = viewModelScope.launch(defaultDispatcher) {
            delay(300)
            val snapshot = cacheMutex.withLock { groupDataCache.toMap() }
            ensureActive()
            snapshot.forEach { (groupId, servers) ->
                ensureActive()
                updateGroupUi(groupId, servers)
            }
        }
    }

    fun updateSelectedGuid(guid: String) {
        dataSource.setSelectServer(guid)
        _uiState.update { it.copy(selectedGuid = guid) }
    }

    fun refreshSelectedGuid() {
        _uiState.update { it.copy(selectedGuid = dataSource.getSelectServer()) }
    }

    fun removeServerAndRefresh(guid: String) {
        if (guid == uiState.value.selectedGuid) {
            toast(R.string.toast_action_not_allowed)
            return
        }
        viewModelScope.launch(ioDispatcher) {
            dataSource.removeServer(guid)
            cacheMutex.withLock { groupDataCache.clear() }
            setupGroupTab(forceRefresh = true).join()
        }
    }

    fun moveServer(groupId: String, fromPosition: Int, toPosition: Int) {
        val groupState = mutableServerGroupState(groupId).value
        val servers = groupState.servers.toMutableList()
        if (!servers.moveItem(fromPosition, toPosition)) return
        val rows = groupState.rows.toMutableList()
        rows.moveItem(fromPosition, toPosition)
        val guids = servers.map { it.guid }
        mutableServerGroupState(groupId).value = ServerGroupUiState(servers, rows, rows)
        // A drag emits several moves; serialize writes so an older order cannot overwrite a newer one.
        val previousPersistenceJob = serverOrderPersistenceJobs[groupId]
        serverOrderPersistenceJobs[groupId] = viewModelScope.launch(ioDispatcher) {
            previousPersistenceJob?.join()
            dataSource.encodeServerList(guids, groupId)
            cacheMutex.withLock { groupDataCache[groupId] = servers }
        }
    }

    // ---------- Testing ----------
    fun cancelAllPing() {
        bulkTestJob?.cancel()
        bulkTestJob = null
        testRequests.cancelBulk()
        testRequests.invalidateCurrent()
        cancelPendingTestResults()
        clearPingPending()
        resetTestStatus()
        dataSource.cancelAllPing()
    }

    private fun resetTestStatus() {
        _uiState.update {
            it.copy(
                isTesting = testRequests.isTesting,
                status = if (testRequests.isTesting) MainStatus.Testing
                else if (it.isRunning) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    fun testAllRealPing(onlyTcp: Boolean = false, probeUrl: String? = null) {
        cancelAllPing()
        val groupId = uiState.value.selectedGroupId
        val servers = currentServers()
        if (servers.isEmpty()) {
            return
        }
        val serverGuids = servers.map { it.guid }
        pingPendingGuids = mutableServerGroupState(groupId).value.rows.map { it.guid }.toSet()
        mutableServerGroupState(groupId).update { current ->
            current.copy(
                servers = current.servers.map { server ->
                    if (server.testDelayMillis == 0L) server
                    else server.copy(testDelayMillis = 0L)
                },
                allRows = current.allRows.map { row ->
                    if (row.testDelayMillis == 0L) row
                    else row.copy(testDelayMillis = 0L)
                }
            ).let { it.copy(rows = visibleRows(it.allRows)) }
        }
        val request = testRequests.beginBulk(groupId)
        val message = TestServiceMessage(
            key = AppConfig.MSG_MEASURE_CONFIG_START,
            subscriptionId = groupId,
            serverGuids = if (keywordFilter.isNotEmpty()) serverGuids else emptyList(),
            onlyTcp = onlyTcp,
            probeUrl = probeUrl
        )
        _uiState.update {
            it.copy(
                isTesting = true,
                status = MainStatus.Testing
            )
        }
        bulkTestJob = viewModelScope.launch {
            withContext(ioDispatcher) {
                dataSource.clearAllTestDelayResults(serverGuids)
                val resetGuids = serverGuids.toHashSet()
                cacheMutex.withLock {
                    groupDataCache[groupId]?.let { cached ->
                        groupDataCache[groupId] = cached.map { server ->
                            if (server.guid !in resetGuids || server.testDelayMillis == 0L) server
                            else server.copy(testDelayMillis = 0L)
                        }
                    }
                }
            }
            dataSource.sendMsg2TestService(message, request.id)
        }
    }

    private fun cancelPendingTestResults() {
        testResultFlushJob?.cancel()
        testResultFlushJob = null
        pendingTestResults.clear()
    }

    fun testCurrentServerRealPing() {
        if (!uiState.value.isRunning) return
        val requestId = testRequests.beginCurrent()
        _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
        dataSource.testCurrentServerRealPing(requestId)
    }

    private fun onTestsFinished(requestId: String) {
        if (testRequests.completeBulk(requestId) == null) return
        clearPingPending()
        resetTestStatus()
        if (pendingSelectFastest) {
            pendingSelectFastest = false
            fastestServerGuid()?.let { selectAndApply(it) } ?: toastError(R.string.home_fastest_none)
        }
        // A new user has no server yet: take the fastest one the first ping found, so the big button works at once.
        else if (uiState.value.selectedGuid.isNullOrEmpty() || dataSource.decodeServerConfig(uiState.value.selectedGuid.orEmpty()) == null) {
            fastestServerGuid()?.let { selectAndApply(it, announce = false) }
        }
        viewModelScope.launch(ioDispatcher) {
            cacheMutex.withLock { groupDataCache.clear() }
            reloadAllGroups(_uiState.value.groups.map { it.id })
        }
    }

    fun triggerLocateSelectedServer() {
        val selected = dataSource.getSelectServer() ?: return
        val profile = dataSource.decodeServerConfig(selected) ?: return
        val groupId = profile.subscriptionId
        if (_uiState.value.groups.none { it.id == groupId }) return
        viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId))
            if (_uiState.value.selectedGroupId != groupId) {
                dataSource.setSelectedSubscriptionId(groupId)
            }
            val target = LocateTarget(groupId, selected)
            _uiState.update {
                it.copy(selectedGroupId = groupId, locateTarget = target)
            }
        }
    }

    private fun consumeLocateTarget() {
        _uiState.update { it.copy(locateTarget = null) }
    }

    // ---------- Running state ----------
    private fun loadSubscriptionInfo(groupId: String) {
        viewModelScope.launch(ioDispatcher) {
            val sub = runCatching { dataSource.getSubscriptionItem(groupId) }.getOrNull()
            _uiState.update { if (it.selectedGroupId == groupId) it.copy(subscription = sub) else it }
        }
    }

    // ---------- Connection timer & fastest server (Dr VPN) ----------
    private var pendingSelectFastest = false

    // ---------- Auto-reconnect (Dr VPN) ----------
    private var healthJob: Job? = null
    private var healthFailures = 0
    private var exitIpJob: Job? = null
    private var startRetries = 0

    private fun autoReconnectEnabled() = MmkvManager.decodeSettingsBool(AppConfig.PREF_DRVPN_AUTO_RECONNECT, true)

    /**
     * The periodic link check runs in the VPN service (CoreServiceManager watchdog). Here, once
     * after connecting: when the link doesn't work, offer emergency mode (the rescue flow). While
     * emergency mode runs, follow its search instead.
     */
    private fun startHealthChecks() {
        healthJob?.cancel()
        healthFailures = 0
        // Dr Open VPN has no Xray proxy to test through; OpenVPN checks the link itself
        // (keepalive) and reconnects, and the service reports when it gives up.
        if (MmkvManager.decodeServerConfig(uiState.value.selectedGuid.orEmpty())?.configType == EConfigType.OPENVPN) return
        if (ExtraHopManager.isEmergency()) {
            followEmergency()
            return
        }
        healthJob = viewModelScope.launch {
            // A hop (Aether scans first, Tor is slow) needs longer before it can carry traffic.
            delay(if (ExtraHopManager.mode() != ExtraHopMode.OFF) 45_000 else 6_000)
            repeat(2) { attempt ->
                if (!uiState.value.isRunning) return@launch
                if (linkWorks()) return@launch
                if (attempt == 0) delay(5_000)
            }
            if (uiState.value.isRunning) offerRescue()
        }
    }

    /** Whether a page loads through the running connection (its local HTTP proxy). */
    private suspend fun linkWorks(): Boolean = withContext(Dispatchers.IO) {
        runCatching { SpeedtestManager.getRemoteIPInfo() != null }.getOrDefault(false)
    }

    // ---------- Rescue (emergency mode offer) ----------
    /** "Not now" was tapped: don't ask again until the app restarts. */
    private var rescueDeclined = false

    private fun offerRescue() {
        if (uiState.value.rescue != null) return
        when {
            // Emergency mode already tried everything.
            ExtraHopManager.isEmergency() -> _uiState.update { it.copy(rescue = RescueState.Premium) }
            !rescueDeclined -> _uiState.update { it.copy(rescue = RescueState.Offer) }
        }
    }

    /** Turns emergency mode on (before the server unless the user chose after) and reconnects. */
    private fun acceptRescue() {
        if (ExtraHopManager.mode() == ExtraHopMode.OFF) {
            MmkvManager.encodeSettings(AppConfig.PREF_EXTRA_HOP_MODE, ExtraHopMode.BEFORE.value)
        }
        MmkvManager.encodeSettings(AppConfig.PREF_EXTRA_HOP_KIND, ExtraHopKind.EMERGENCY.value)
        MmkvManager.encodeSettings(AppConfig.PREF_EMERGENCY_STATE, "")
        val total = ExtraHopManager.emergencyCandidates().size
        _uiState.update { it.copy(rescue = RescueState.Searching(null, 0, total)) }
        if (uiState.value.isRunning) {
            dataSource.sendMsg2Service(AppConfig.MSG_STATE_RESTART, "")
        } else {
            viewModelScope.launch {
                runCatching { LauncherManager.startService(app) }
                    .onFailure { LogUtil.e(AppConfig.TAG, "Emergency start failed", it) }
            }
        }
        followEmergency()
    }

    /**
     * Follows the VPN process's emergency search (PREF_EMERGENCY_STATE and the active hop) and
     * shows it in the rescue dialog, then the result. Without the dialog open (emergency chosen in
     * settings), only a failure is shown.
     */
    private fun followEmergency() {
        healthJob?.cancel()
        healthJob = viewModelScope.launch {
            val candidates = ExtraHopManager.emergencyCandidates()
            // Each method gets about 90 s in the service, Tor 240 s (it starts from bridges); a
            // little more for starting up.
            val torExtra = if (ExtraHopKind.TOR in candidates) 150_000L else 0L
            val deadline = System.currentTimeMillis() + candidates.size * 95_000L + torExtra + 60_000L
            while (System.currentTimeMillis() < deadline) {
                val (state, active) = withContext(Dispatchers.IO) {
                    MmkvManager.decodeSettingsString(AppConfig.PREF_EMERGENCY_STATE).orEmpty() to
                            MmkvManager.decodeSettingsString(AppConfig.PREF_EXTRA_HOP_ACTIVE).orEmpty()
                }
                val kind = ExtraHopKind.entries.find { it.value == active.substringBefore('|') }
                when (state) {
                    "ok" -> {
                        if (uiState.value.rescue != null) _uiState.update { it.copy(rescue = RescueState.Success(kind)) }
                        return@launch
                    }
                    "failed" -> {
                        _uiState.update { it.copy(rescue = RescueState.Premium) }
                        return@launch
                    }
                }
                if (uiState.value.rescue is RescueState.Searching) {
                    val tried = candidates.indexOf(kind).coerceAtLeast(0)
                    _uiState.update { it.copy(rescue = RescueState.Searching(kind, tried, candidates.size)) }
                }
                delay(1_000)
            }
            _uiState.update { it.copy(rescue = RescueState.Premium) }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun onHealthResult(ok: Boolean) = Unit

    /** A failed start tries the next best pinged server, at most twice in a row; false when it doesn't. */
    private fun retryOnAnotherServer(): Boolean {
        if (!autoReconnectEnabled() || startRetries >= 2) return false
        val next = nextBestServerGuid() ?: return false
        startRetries++
        updateSelectedGuid(next)
        toast(R.string.home_auto_switched)
        viewModelScope.launch {
            delay(800)
            runCatching { LauncherManager.startService(app) }
                .onFailure { LogUtil.e(AppConfig.TAG, "Auto-reconnect start failed", it) }
        }
        return true
    }

    /** Fastest pinged server other than the current one. */
    private fun nextBestServerGuid(): String? {
        val current = uiState.value.selectedGuid
        return mutableServerGroupState(uiState.value.selectedGroupId).value.allRows
            .filter { it.testDelayMillis > 0L && it.guid != current && !net.drvpn.app.handler.BuiltinServers.isBuiltin(it.guid) }
            .minByOrNull { it.testDelayMillis }
            ?.guid
    }

    private fun markConnected(resume: Boolean) {
        startRetries = 0
        startHealthChecks()
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_CONNECTED_AT)?.toLongOrNull()
        val since = if (resume && stored != null && stored > 0L) stored else System.currentTimeMillis()
        if (since != stored) MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_CONNECTED_AT, since.toString())
        net.drvpn.app.handler.EngagementReminder.recordConnect()
        _uiState.update { it.copy(connectedSince = since) }
        refreshExitIp()
    }

    /** Fetches the public IP seen through the tunnel, retrying a few times while it comes up. */
    private fun refreshExitIp() {
        exitIpJob?.cancel()
        exitIpJob = viewModelScope.launch(ioDispatcher) {
            repeat(4) {
                kotlinx.coroutines.delay(1500)
                if (!uiState.value.isRunning) return@launch
                val info = runCatching { net.drvpn.app.handler.SpeedtestManager.getRemoteIPInfo() }.getOrNull()
                val ip = info?.ipAddress?.takeIf { it.isNotBlank() }
                if (ip != null) {
                    if (uiState.value.isRunning) _uiState.update { it.copy(exitIp = ip) }
                    return@launch
                }
            }
        }
    }

    private fun markDisconnected() {
        healthJob?.cancel()
        healthJob = null
        exitIpJob?.cancel()
        exitIpJob = null
        MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_CONNECTED_AT, "")
        _uiState.update { it.copy(connectedSince = null, speedUp = 0L, speedDown = 0L, totalUp = 0L, totalDown = 0L, exitIp = null) }
    }

    /** Lowest-latency server with a successful ping in the selected group, if any. */
    private fun fastestServerGuid(): String? =
        mutableServerGroupState(uiState.value.selectedGroupId).value.allRows
            .filter { !uiState.value.gamingMode || ExtraHopManager.isGamingServer(it.profile) }
            .filter { it.testDelayMillis > 0L && !net.drvpn.app.handler.BuiltinServers.isBuiltin(it.guid) }
            .minByOrNull { it.testDelayMillis }
            ?.guid

    private fun selectFastest() {
        if (uiState.value.isTesting) return
        val best = fastestServerGuid()
        if (best != null) {
            selectAndApply(best)
        } else {
            pendingSelectFastest = true
            toast(R.string.home_fastest_testing)
            testAllRealPing()
        }
    }

    /**
     * Service-unlock menu (Static IP / Google Flow / Gemini): from the free server
     * list, test every server against [probeUrl] and connect to the fastest one that
     * can actually reach it. A server that cannot reach the target scores -1 and is
     * skipped, so only "working" servers for that service are chosen.
     */
    private fun smartUnlock(probeUrl: String) {
        if (uiState.value.isTesting) return
        if (uiState.value.selectedGroupId != AppConfig.FREE_SUBSCRIPTION_ID) {
            subscriptionIdChanged(AppConfig.FREE_SUBSCRIPTION_ID)
        }
        pendingSelectFastest = true
        toast(R.string.home_fastest_testing)
        viewModelScope.launch {
            // The free group may still be loading right after the switch; wait briefly.
            var tries = 0
            while (currentServers().isEmpty() && tries < 30) {
                delay(100)
                tries++
            }
            if (currentServers().isEmpty()) {
                pendingSelectFastest = false
                toastError(R.string.home_fastest_none)
                return@launch
            }
            testAllRealPing(onlyTcp = false, probeUrl = probeUrl)
        }
    }

    private fun selectAndApply(guid: String, announce: Boolean = true) {
        if (guid != uiState.value.selectedGuid) {
            updateSelectedGuid(guid)
            if (uiState.value.isRunning) dataSource.sendMsg2Service(AppConfig.MSG_STATE_RESTART, "")
        }
        if (announce) toastSuccess(R.string.home_fastest_selected)
    }

    private fun updateRunningState(running: Boolean, clearTestingText: Boolean = true) {
        if (!running || clearTestingText) testRequests.invalidateCurrent()
        _uiState.update { state ->
            state.copy(
                isRunning = running,
                isTesting = testRequests.isTesting,
                status = if (!clearTestingText && state.isRunning == running) state.status
                else if (running) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    override fun onCleared() {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()
        reloadJob?.cancel()
        filterJob?.cancel()
        cancelAllPing()
        dataSource.close()
        super.onCleared()
    }

    // ---------- Factory ----------
    class Factory(private val application: Application, private val dataSource: MainDataSource) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(application, dataSource) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    private companion object {
        const val HEALTH_CHECK_INTERVAL_MS = 60_000L
        const val TEST_RESULT_FLUSH_INTERVAL_MS = 500L
    }
}
