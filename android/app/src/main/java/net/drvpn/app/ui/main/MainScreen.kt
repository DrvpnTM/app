package net.drvpn.app.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import net.drvpn.app.R
import net.drvpn.app.ui.compose.cell
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import net.drvpn.app.ui.compose.focusHighlight
import net.drvpn.app.dto.entities.ProfileItem
import net.drvpn.app.ui.compose.QRCodeDialog
import net.drvpn.app.ui.compose.LocalThemeStyle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Composable
fun MainScreen(
    mainViewModel: MainViewModel,
    onAction: (MainAction) -> Unit,
    onNavigate: (MainDestination) -> Unit,
) {
    val themeStyle = LocalThemeStyle.current
    val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()
    val groups = uiState.groups
    val isLoading by mainViewModel.isLoading.collectAsStateWithLifecycle()
    val isRunning = uiState.isRunning
    val displayText = mainViewModel.formatStatus(uiState.status)
    val selectedGuid = uiState.selectedGuid
    val doubleColumnDisplay = uiState.doubleColumnDisplay
    val confirmRemove = uiState.confirmRemove
    val shareQRCodeBitmap = uiState.shareQRCodeBitmap

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var showSearch by remember { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableStateOf(MainTab.Home) }
    val profileName = groups.firstOrNull { it.id == uiState.selectedGroupId }?.remarks.orEmpty()
    var searchQuery by remember { mutableStateOf("") }
    var showDelAllConfirm by remember { mutableStateOf(false) }
    var showDelDuplicateConfirm by remember { mutableStateOf(false) }
    var showDelInvalidConfirm by remember { mutableStateOf(false) }
    var showRemoveConfirm by rememberSaveable(stateSaver = ServerDeleteTarget.Saver) {
        mutableStateOf<ServerDeleteTarget?>(null)
    }

    var shareTarget by remember { mutableStateOf<Triple<String, ProfileItem, Boolean>?>(null) }
    val removeServer: (String, String) -> Unit = { guid, profileName ->
        if (confirmRemove) {
            showRemoveConfirm = ServerDeleteTarget(guid, profileName)
        } else {
            onAction(MainAction.RemoveServer(guid))
        }
    }

    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { groups.size.coerceAtLeast(1) }
    )

    val lazyListStates = remember { mutableStateMapOf<String, LazyListState>() }
    val lazyGridStates = remember { mutableStateMapOf<String, LazyGridState>() }

    LaunchedEffect(groups) {
        val validGroupIds = groups.map { it.id }.toSet()
        lazyListStates.keys.retainAll(validGroupIds)
        lazyGridStates.keys.retainAll(validGroupIds)
    }

    LaunchedEffect(groups, uiState.selectedGroupId) {
        if (groups.isEmpty()) return@LaunchedEffect
        val selectedIndex = groups.indexOfFirst { it.id == uiState.selectedGroupId }
            .takeIf { it >= 0 } ?: 0
        if (!pagerState.isScrollInProgress && pagerState.settledPage != selectedIndex) {
            pagerState.scrollToPage(selectedIndex)
        }
    }

    val latestGroups by rememberUpdatedState(groups)

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { page ->
                val currentGroups = latestGroups
                if (page in currentGroups.indices) {
                    onAction(MainAction.SelectGroup(currentGroups[page].id))
                }
            }
    }

    MainDialogs(
        showDelAllConfirm = showDelAllConfirm,
        onDismissDelAll = { showDelAllConfirm = false },
        onConfirmDelAll = { showDelAllConfirm = false; onAction(MainAction.RemoveAllServers) },
        showDelDuplicateConfirm = showDelDuplicateConfirm,
        onDismissDelDuplicate = { showDelDuplicateConfirm = false },
        onConfirmDelDuplicate = { showDelDuplicateConfirm = false; onAction(MainAction.RemoveDuplicateServers) },
        showDelInvalidConfirm = showDelInvalidConfirm,
        onDismissDelInvalid = { showDelInvalidConfirm = false },
        onConfirmDelInvalid = { showDelInvalidConfirm = false; onAction(MainAction.RemoveInvalidServers) },
        showRemoveConfirm = showRemoveConfirm,
        onDismissRemove = { showRemoveConfirm = null },
        onConfirmRemove = { guid -> showRemoveConfirm = null; onAction(MainAction.RemoveServer(guid)) }
    )

    if (shareTarget != null) {
        val (guid, profile, more) = shareTarget!!
        ShareMethodDialog(
            guid = guid,
            profile = profile,
            more = more,
            onDismiss = { shareTarget = null },
            onAction = onAction,
            onRemove = removeServer,
        )
    }
    if (shareQRCodeBitmap != null) {
        QRCodeDialog(
            bitmap = shareQRCodeBitmap,
            onDismiss = { onAction(MainAction.DismissQRCodeDialog) },
            title = uiState.shareQRCodeName.ifBlank { null },
            hint = stringResource(R.string.qr_transfer_hint)
        )
    }

    uiState.rescue?.let { rescue ->
        RescueDialog(
            state = rescue,
            onAccept = { onAction(MainAction.RescueAccept) },
            onDismiss = { onAction(MainAction.RescueDismiss) },
        )
    }

    uiState.update?.let { update ->
        UpdateDialog(
            version = update.latestVersion.orEmpty(),
            progress = uiState.updateProgress,
            failed = uiState.updateFailed,
            onUpdate = { onAction(MainAction.StartUpdate) },
            onLater = { onAction(MainAction.UpdateLater) },
        )
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            MainDrawerContent(
                drawerState = drawerState,
                onNavigate = { route ->
                    scope.launch { drawerState.close() }
                    onNavigate(route)
                },
                gamingMode = uiState.gamingMode,
                onToggleGaming = { onAction(MainAction.ToggleGaming) },
            )
        }
    ) {
        Scaffold(
            contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
            topBar = {
                MainTopBar(
                    title = stringResource(if (selectedTab == MainTab.Home) R.string.app_name else R.string.title_server),
                    showListActions = selectedTab == MainTab.Proxies,
                    isLoading = isLoading,
                    showSearch = showSearch,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { query: String ->
                        searchQuery = query
                        onAction(MainAction.Search(query))
                    },
                    onSearchClose = {
                        searchQuery = ""
                        onAction(MainAction.Search(""))
                        showSearch = false
                    },
                    onSearchToggle = { show: Boolean -> showSearch = show },
                    onMenuClick = { scope.launch { drawerState.open() } },
                    onAction = onAction,
                    onMoreMenuAction = { action ->
                        when (action) {
                            MainMoreMenuAction.StaticIp ->
                                onAction(MainAction.SmartUnlock("https://www.gstatic.com/generate_204"))
                            MainMoreMenuAction.GoogleFlowUnlocker ->
                                onAction(MainAction.SmartUnlock("https://labs.google/fx/tools/flow"))
                            MainMoreMenuAction.GeminiUnlocker ->
                                onAction(MainAction.SmartUnlock("https://gemini.google.com"))
                            MainMoreMenuAction.RestartService -> onAction(MainAction.RestartService)
                            MainMoreMenuAction.DeleteAll -> showDelAllConfirm = true
                            MainMoreMenuAction.DeleteDuplicate -> showDelDuplicateConfirm = true
                            MainMoreMenuAction.DeleteInvalid -> showDelInvalidConfirm = true
                            MainMoreMenuAction.ExportAll -> onAction(MainAction.ExportAll)
                            MainMoreMenuAction.LocateSelected -> onAction(MainAction.LocateSelectedServer)
                            MainMoreMenuAction.SortByTestResults -> onAction(MainAction.SortByTestResults)
                            MainMoreMenuAction.TestAll -> onAction(MainAction.TestAllServers)
                            MainMoreMenuAction.TestAllRealPing -> onAction(MainAction.TestRealAllServers)
                            MainMoreMenuAction.UpdateSubscriptions -> onAction(MainAction.UpdateSubscriptions)
                        }
                    }
                )
            },
            bottomBar = {
                Column {
                if (themeStyle !in setOf("ocean", "glass", "sunset")) {
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
                NavigationBar(
                    modifier = if (themeStyle in setOf("ocean", "glass", "sunset")) {
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            .clip(MaterialTheme.shapes.extraLarge)
                    } else Modifier,
                    containerColor = if (themeStyle in setOf("ocean", "glass", "sunset")) {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    } else MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
                    tonalElevation = if (themeStyle == "midnight") 0.dp else 3.dp
                ) {
                    MainTab.entries.forEach { tab ->
                        NavigationBarItem(
                            modifier = Modifier.focusHighlight(RoundedCornerShape(16.dp)),
                            selected = selectedTab == tab,
                            onClick = {
                                if (tab == MainTab.Home && showSearch) {
                                    searchQuery = ""
                                    onAction(MainAction.Search(""))
                                    showSearch = false
                                }
                                selectedTab = tab
                            },
                            icon = { Icon(painterResource(tab.iconRes), contentDescription = null, modifier = Modifier.size(26.dp)) },
                            label = { Text(stringResource(tab.labelRes), style = MaterialTheme.typography.labelSmall) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                indicatorColor = if (themeStyle in setOf("ocean", "forest", "sunset", "glass")) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else Color.Transparent
                            )
                        )
                    }
                }
                }
            },
            floatingActionButton = {},
        ) { innerPadding ->
            val layoutDirection = LocalLayoutDirection.current

            if (selectedTab == MainTab.Home) {
                val homeGroupId = uiState.selectedGroupId
                val homeGroupState by remember(homeGroupId) {
                    mainViewModel.serverGroupState(homeGroupId)
                }.collectAsStateWithLifecycle()
                MainHomeTab(
                    profileName = profileName,
                    subscription = uiState.subscription,
                    announcement = uiState.announcement,
                    selectedServerName = uiState.selectedServerName,
                    onFreeServer = uiState.onFreeServer,
                    selectedGuid = uiState.selectedGuid,
                    isRunning = isRunning,
                    statusText = displayText,
                    connectedSince = uiState.connectedSince,
                    speedUp = uiState.speedUp,
                    speedDown = uiState.speedDown,
                    totalUp = uiState.totalUp,
                    totalDown = uiState.totalDown,
                    isTesting = uiState.isTesting,
                    gamingMode = uiState.gamingMode,
                    exitIp = uiState.exitIp,
                    onAction = onAction,
                    onOpenProxies = { selectedTab = MainTab.Proxies },
                    serverRows = homeGroupState.rows.ifEmpty { homeGroupState.allRows },
                    modifier = Modifier.padding(innerPadding)
                )
            } else if (groups.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .background(MaterialTheme.colorScheme.surface)
                ) {
                    PingFilterBar(
                        showServersWithoutPing = uiState.showServersWithoutPing,
                        isTesting = uiState.isTesting,
                        onShowChange = { onAction(MainAction.SetShowServersWithoutPing(it)) },
                        onTestAll = { onAction(MainAction.TestRealAllServers) }
                    )
                    // Subscription switcher: one chip per subscription profile.
                    GroupTabBar(
                        groups = groups,
                        selectedTabIndex = pagerState.currentPage.coerceIn(0, groups.lastIndex),
                        mainViewModel = mainViewModel,
                        onTabClick = { targetIndex ->
                            scope.launch {
                                pagerState.navigateToPageOptimized(
                                    targetPage = targetIndex,
                                    animateAdjacentPage = true
                                )
                            }
                        }
                    )

                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        userScrollEnabled = true,
                        beyondViewportPageCount = 1,
                        key = { page -> groups.getOrNull(page)?.id ?: "group-page-$page" }
                    ) { page ->
                        val group = groups.getOrNull(page) ?: return@HorizontalPager

                        GroupPagerPage(
                            groupId = group.id,
                            mainViewModel = mainViewModel,
                            selectedGuid = selectedGuid,
                            locateTarget = uiState.locateTarget,
                            doubleColumnDisplay = doubleColumnDisplay,
                            searchQuery = searchQuery,
                            pingFilterActive = !uiState.showServersWithoutPing,
                            lazyListStates = lazyListStates,
                            lazyGridStates = lazyGridStates,
                            onSelectServer = { guid -> onAction(MainAction.SelectServer(guid)) },
                            onEditServer = { guid, profile -> onAction(MainAction.EditServer(guid, profile)) },
                            onShareServer = { guid, profile ->
                                shareTarget = Triple(guid, profile, false)
                            },
                            onMoreServer = { guid, profile ->
                                shareTarget = Triple(guid, profile, true)
                            },
                            onRemoveServer = removeServer,
                            contentPadding = PaddingValues(
                                start = 0.dp,
                                top = 0.dp,
                                end = 0.dp,
                                bottom = 80.dp
                            )
                        )
                    }
                }
            }
        }
    }
}

enum class MainTab(val iconRes: Int, val labelRes: Int) {
    Home(R.drawable.ic_home_24dp, R.string.home_tab_home),
    Proxies(R.drawable.ic_proxies_24dp, R.string.home_tab_proxies)
}
