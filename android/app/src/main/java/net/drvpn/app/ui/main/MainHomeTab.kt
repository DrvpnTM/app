package net.drvpn.app.ui.main

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import net.drvpn.app.ui.compose.ExtraHopBand
import net.drvpn.app.ui.compose.ExtraHopSheet
import net.drvpn.app.ui.compose.HopIcon
import net.drvpn.app.ui.compose.hopStyle
import net.drvpn.app.core.ExtraHopKind
import net.drvpn.app.core.ExtraHopMode
import net.drvpn.app.handler.MmkvManager
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import net.drvpn.app.extension.toSpeedString
import net.drvpn.app.extension.toTrafficString
import net.drvpn.app.ui.compose.IosGreen
import kotlinx.coroutines.delay
import java.util.Locale
import net.drvpn.app.dto.entities.SubscriptionItem
import net.drvpn.app.ui.compose.IosRed
import net.drvpn.app.ui.compose.IosOrange
import net.drvpn.app.ui.compose.LocalThemeStyle
import androidx.compose.material3.LinearProgressIndicator
import net.drvpn.app.handler.AnnouncementManager
import androidx.compose.ui.platform.LocalUriHandler
import net.drvpn.app.AppConfig
import net.drvpn.app.R
import net.drvpn.app.ui.compose.DrVpnFont
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import net.drvpn.app.util.DeviceUtil
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.coerceIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import net.drvpn.app.ui.compose.focusHighlight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import net.drvpn.app.ui.compose.themeSurface

private val ConnectedColor = Color(0xFF34C759)

/**
 * Hacker-style home (design B / blackdey): radar fanning behind the power ring, a protection-time
 * row, the current location, a recent + smart pair, an exit-IP map card and a traffic + engine pair.
 * Switches to two columns in landscape.
 */
@Composable
internal fun MainHomeTab(
    profileName: String,
    subscription: SubscriptionItem?,
    announcement: AnnouncementManager.Announcement?,
    selectedServerName: String,
    onFreeServer: Boolean,
    selectedGuid: String?,
    isRunning: Boolean,
    statusText: String,
    connectedSince: Long?,
    speedUp: Long,
    speedDown: Long,
    totalUp: Long,
    totalDown: Long,
    isTesting: Boolean,
    gamingMode: Boolean = false,
    exitIp: String? = null,
    onAction: (MainAction) -> Unit,
    onOpenProxies: () -> Unit,
    serverRows: List<ServerRowUiModel> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val themeStyle = LocalThemeStyle.current
    val compactStyle = themeStyle == "forest" || themeStyle == "midnight"
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var showChain by rememberSaveable { mutableStateOf(false) }
    var chainVersion by remember { mutableStateOf(0) }
    if (showChain) {
        ExtraHopSheet { changed ->
            showChain = false
            chainVersion++
            if (changed) onAction(MainAction.ApplyChain)
        }
    }
    val selectedRow = serverRows.firstOrNull { it.guid == selectedGuid }
    // Smart = the fastest server that actually answered a ping (otherwise just the fastest row).
    val smartRow = serverRows.filter { it.guid != selectedGuid }
        .minWithOrNull(serverPingOrder)
    // Recent = the server that was selected before the current one (kept for this process).
    var prevSelected by remember { mutableStateOf(selectedGuid) }
    var recentGuid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedGuid) {
        if (selectedGuid != prevSelected) {
            recentGuid = prevSelected
            prevSelected = selectedGuid
        }
    }
    val recentRow = serverRows.firstOrNull { it.guid == recentGuid && it.guid != selectedGuid }
        ?: serverRows.filter { it.guid != selectedGuid && it.guid != smartRow?.guid }
            .minWithOrNull(serverPingOrder)

    val openPicker: () -> Unit = { if (serverRows.isNotEmpty()) showPicker = true else onOpenProxies() }
    val latestOpen by rememberUpdatedState(openPicker)
    val pullUp = remember {
        object : NestedScrollConnection {
            private var pulled = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y < 0f) {
                    pulled -= available.y
                    if (pulled > 140f) {
                        pulled = 0f
                        latestOpen()
                    }
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                pulled = 0f
                return Velocity.Zero
            }
        }
    }
    if (showPicker) {
        ServerPickerSheet(
            rows = serverRows,
            selectedGuid = selectedGuid,
            onSelect = { onAction(MainAction.SelectServer(it)) },
            onSelectFastest = { onAction(MainAction.SelectFastest) },
            testing = isTesting,
            onDismiss = { showPicker = false }
        )
    }
    val isTv = DeviceUtil.isTv(LocalContext.current)
    val connectFocus = remember { FocusRequester() }
    var initialFocusDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isTv) {
        if (isTv && !initialFocusDone) {
            runCatching { connectFocus.requestFocus() }
            initialFocusDone = true
        }
    }

    // Live rolling buffer of download speed, drawn as the traffic bar graph (design B).
    val speedSamples = remember { mutableStateListOf<Long>() }
    LaunchedEffect(speedDown, isRunning) {
        if (isRunning) {
            speedSamples.add(speedDown)
            while (speedSamples.size > 28) speedSamples.removeAt(0)
        } else {
            speedSamples.clear()
        }
    }

    Column(modifier.fillMaxSize()) {
    BoxWithConstraints(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .nestedScroll(pullUp)
    ) {
        val landscape = maxWidth > maxHeight
        val availableHeight = maxHeight
        val connectBlock: @Composable () -> Unit = {
            val connectSize = if (landscape) (availableHeight * 0.42f).coerceIn(110.dp, 170.dp)
                else 160.dp
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (gamingMode) {
                    GamingChip(true) { onAction(MainAction.ToggleGaming) }
                    Spacer(Modifier.height(10.dp))
                }
                Box(contentAlignment = Alignment.TopCenter) {
                    // The signature radar fanning out behind (and above) the power ring.
                    RadarRings(isRunning = isRunning, size = connectSize * 2.4f)
                    Box(
                        Modifier.padding(top = connectSize * 0.55f),
                        contentAlignment = Alignment.Center
                    ) {
                        ConnectButton(
                            isRunning = isRunning,
                            onToggle = { onAction(MainAction.ToggleService) },
                            themeStyle = themeStyle,
                            focusRequester = connectFocus,
                            size = connectSize,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                ProtectRow(isRunning = isRunning, since = connectedSince)
                if (isRunning && statusText.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = { onAction(MainAction.TestCurrentServer) })
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
        val cards: @Composable () -> Unit = {
            CurrentLocationCard(
                row = selectedRow,
                fallbackName = selectedServerName,
                isRunning = isRunning,
                chainVersion = chainVersion,
                onChainClick = { showChain = true },
                onClick = openPicker,
                onShowQr = selectedGuid?.let { guid -> { onAction(MainAction.ShareQRCode(guid)) } }
            )
            Spacer(Modifier.height(11.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                MiniLocationCard(
                    label = stringResource(R.string.home_recent_location),
                    icon = "🕐",
                    row = recentRow,
                    onClick = { recentRow?.let { onAction(MainAction.SelectServer(it.guid)) } },
                    modifier = Modifier.weight(1f),
                )
                MiniLocationCard(
                    label = stringResource(R.string.home_smart_location),
                    icon = "⚡",
                    row = smartRow,
                    onClick = { onAction(MainAction.SelectFastest) },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(11.dp))
            MapCard(
                row = selectedRow,
                fallbackName = selectedServerName,
                exitIp = exitIp,
                isRunning = isRunning,
                chainVersion = chainVersion,
                onChainClick = { showChain = true },
            )
            Spacer(Modifier.height(11.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                TrafficCard(
                    samples = speedSamples,
                    down = speedDown,
                    totalDown = totalDown,
                    modifier = Modifier.weight(1f),
                )
                EngineCard(
                    row = selectedRow,
                    isRunning = isRunning,
                    onClick = openPicker,
                    modifier = Modifier.weight(1f),
                )
            }
            if (onFreeServer) {
                Spacer(Modifier.height(11.dp))
                FreeServerPromo()
            }
        }

        if (landscape) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                val columnHeight = availableHeight - 24.dp
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = columnHeight),
                        contentAlignment = Alignment.Center
                    ) { connectBlock() }
                }
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (announcement != null) {
                        AnnouncementCard(announcement, onDismiss = { onAction(MainAction.DismissAnnouncement(announcement.id)) })
                        Spacer(Modifier.height(12.dp))
                    }
                    ProfileCard(
                        profileName = profileName,
                        subscription = subscription,
                        onUpdate = { onAction(MainAction.UpdateSubscriptions) },
                    )
                    Spacer(Modifier.height(12.dp))
                    cards()
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (compactStyle) 14.dp else 16.dp, vertical = if (compactStyle) 8.dp else 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (announcement != null) {
                    AnnouncementCard(announcement, onDismiss = { onAction(MainAction.DismissAnnouncement(announcement.id)) })
                    Spacer(Modifier.height(12.dp))
                }
                ProfileCard(
                    profileName = profileName,
                    subscription = subscription,
                    onUpdate = { onAction(MainAction.UpdateSubscriptions) },
                )
                Spacer(Modifier.height(if (compactStyle) 10.dp else 14.dp))
                connectBlock()
                Spacer(Modifier.height(if (compactStyle) 14.dp else 20.dp))
                cards()
            }
        }
    }
    PullUpHandle(onOpen = openPicker)
    }
}

@Composable
private fun PullUpHandle(onOpen: () -> Unit) {
    val latest by rememberUpdatedState(onOpen)
    Column(
        Modifier
            .fillMaxWidth()
            .focusHighlight(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClick = onOpen)
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount -> if (dragAmount < -6f) latest() }
            }
            .padding(top = 6.dp, bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .width(40.dp)
                .height(5.dp)
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.server_picker_title),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

/** The protection line under the ring: timer · lock · "Protected", or a tap-to-connect hint. */
@Composable
private fun ProtectRow(isRunning: Boolean, since: Long?) {
    if (!isRunning) {
        Text(
            text = stringResource(R.string.home_tap_to_connect),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ConnectionTimer(since)
        Box(
            Modifier
                .width(1.dp)
                .height(18.dp)
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("🔒", fontSize = 13.sp)
            Text(
                stringResource(R.string.home_protected),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = ConnectedColor,
            )
        }
    }
}

/** Elapsed connection time, ticking every second (HH:MM:SS). */
@Composable
private fun ConnectionTimer(since: Long?) {
    if (since == null) return
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val total = ((now - since) / 1000).coerceAtLeast(0)
    val text = String.format(Locale.US, "%02d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    Text(
        text = text,
        fontSize = 22.sp,
        fontWeight = FontWeight.ExtraBold,
        fontFamily = DrVpnFont,
        style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun FastestButton(busy: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusHighlight(RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
            .clickable(enabled = !busy, onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "⚡ " + stringResource(if (busy) R.string.home_fastest_testing else R.string.home_fastest),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * Compact subscription card: icon, name, usage and days left on one line, a slim usage bar, and a
 * clear "Update" pill.
 */
@Composable
private fun ProfileCard(profileName: String, subscription: SubscriptionItem?, onUpdate: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val shape = MaterialTheme.shapes.large
    val sub = subscription?.takeIf { it.usedBytes > 0 || it.totalBytes > 0 || it.expireAt > 0 }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .themeSurface(shape)
            .padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_subscriptions_24dp),
                contentDescription = null,
                tint = primary,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = profileName.ifBlank { stringResource(R.string.app_name) },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (sub != null) SubscriptionUsage(sub)
        }
        Spacer(Modifier.width(10.dp))
        val pill = RoundedCornerShape(50)
        Text(
            text = stringResource(R.string.home_sub_update),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = primary,
            maxLines = 1,
            modifier = Modifier
                .focusHighlight(pill)
                .clip(pill)
                .background(primary.copy(alpha = 0.12f))
                .clickable(role = Role.Button, onClick = onUpdate)
                .padding(horizontal = 14.dp, vertical = 7.dp)
        )
    }
}

@Composable
private fun SubscriptionUsage(sub: SubscriptionItem) {
    val total = sub.totalBytes
    val used = sub.usedBytes.coerceAtLeast(0)
    val fraction = if (total > 0) (used.toFloat() / total).coerceIn(0f, 1f) else 0f
    val barColor = when {
        fraction >= 0.9f -> IosRed
        fraction >= 0.7f -> IosOrange
        else -> IosGreen
    }
    val usageText = if (total > 0) {
        stringResource(R.string.home_sub_usage, used.toTrafficString(), total.toTrafficString())
    } else {
        stringResource(R.string.home_sub_usage_unlimited, used.toTrafficString())
    }
    val expired = sub.expireAt in 1 until System.currentTimeMillis()
    val expiryText = when {
        sub.expireAt <= 0 -> null
        expired -> stringResource(R.string.home_sub_expired)
        else -> stringResource(R.string.home_sub_days_left, ((sub.expireAt - System.currentTimeMillis()) / 86_400_000L).toInt())
    }
    Text(
        text = listOfNotNull(usageText, expiryText).joinToString("  ·  "),
        style = MaterialTheme.typography.bodySmall,
        color = if (expired) IosRed else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 1.dp)
    )
    if (total > 0) {
        LinearProgressIndicator(
            progress = { fraction },
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            drawStopIndicator = {},
            gapSize = 0.dp,
            modifier = Modifier
                .padding(top = 6.dp)
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp)),
        )
    }
}

@Composable
private fun ConnectButton(
    isRunning: Boolean,
    onToggle: () -> Unit,
    themeStyle: String,
    size: Dp = 170.dp,
    focusRequester: FocusRequester? = null
) {
    val coreShape = when (themeStyle) {
        "midnight" -> RoundedCornerShape(size * 0.14f)
        "forest" -> RoundedCornerShape(size * 0.28f)
        else -> CircleShape
    }
    val animatedStyle = themeStyle == "glass" || themeStyle == "ocean" || themeStyle == "sunset"
    val baseColor = if (isRunning) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    val shade = if (isRunning) 0.52f else 0.68f
    val top by animateColorAsState(baseColor.copy(
        red = baseColor.red * (shade + 0.12f),
        green = baseColor.green * (shade + 0.12f),
        blue = baseColor.blue * (shade + 0.12f),
    ), tween(600), label = "connectTop")
    val bottom by animateColorAsState(baseColor.copy(
        red = baseColor.red * shade,
        green = baseColor.green * shade,
        blue = baseColor.blue * shade,
    ), tween(600), label = "connectBottom")
    val glow by animateColorAsState(baseColor, tween(600), label = "connectGlow")
    val motion = rememberInfiniteTransition(label = "connect")
    val breath by motion.animateFloat(0.85f, 1f, infiniteRepeatable(tween(1800), RepeatMode.Reverse), label = "breath")
    val spin by motion.animateFloat(0f, 360f, infiniteRepeatable(tween(6000, easing = LinearEasing)), label = "spin")
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val squeeze by animateFloatAsState(if (pressed) 0.94f else 1f, spring(dampingRatio = 0.5f), label = "squeeze")
    val actionLabel = stringResource(if (isRunning) R.string.acc_stop else R.string.acc_start)
    val stateLabel = stringResource(if (isRunning) R.string.home_connected else R.string.connection_not_connected)

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = actionLabel
                stateDescription = stateLabel
                onClick(label = actionLabel) { onToggle(); true }
            },
    ) {
        Canvas(Modifier.size(size)) {
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(glow.copy(alpha = 0.30f * if (animatedStyle) breath else 0.85f), glow.copy(alpha = 0.10f), Color.Transparent),
                ),
                radius = this.size.minDimension / 2 * if (animatedStyle) breath else 0.88f,
            )
        }
        Canvas(Modifier.size(size * 0.86f).rotate(if (isRunning && animatedStyle) spin else 0f)) {
            val stroke = 3.dp.toPx()
            if (isRunning) {
                drawArc(
                    brush = Brush.sweepGradient(listOf(Color.Transparent, glow.copy(alpha = 0.25f), glow, Color.Transparent)),
                    startAngle = 0f, sweepAngle = 300f, useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            } else {
                drawCircle(
                    color = glow.copy(alpha = 0.22f),
                    radius = this.size.minDimension / 2 - stroke,
                    style = Stroke(width = stroke * 0.8f),
                )
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(size * 0.68f)
                .scale(squeeze)
                .shadow(
                    elevation = if (themeStyle == "midnight") 4.dp else 18.dp,
                    shape = coreShape,
                    ambientColor = glow,
                    spotColor = glow
                )
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .focusHighlight(coreShape)
                .clip(coreShape)
                .background(Brush.linearGradient(listOf(top, bottom), start = Offset(0f, 0f), end = Offset(0f, Float.POSITIVE_INFINITY)))
                .border(1.dp, glow.copy(alpha = 0.35f), coreShape)
                .clickable(interactionSource = press, indication = null, onClick = onToggle),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_power_24dp),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(size * 0.30f),
            )
        }
    }
}

/**
 * Concentric radar rings behind the power button: faint translucent discs, brightest at the centre,
 * each with a thin edge ring, breathing slowly. Green follows the theme (tertiary while connected).
 */
@Composable
private fun RadarRings(isRunning: Boolean, size: Dp, modifier: Modifier = Modifier) {
    val color = if (isRunning) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    val motion = rememberInfiniteTransition(label = "radar")
    val pulse by motion.animateFloat(
        0.9f, 1.06f,
        infiniteRepeatable(tween(2600), RepeatMode.Reverse),
        label = "radarPulse"
    )
    Canvas(modifier.size(size)) {
        val maxR = this.size.minDimension / 2f * pulse
        val rings = 4
        for (i in rings downTo 1) {
            val r = maxR * (i / rings.toFloat())
            drawCircle(color = color.copy(alpha = 0.05f + 0.045f * (rings - i)), radius = r)
            drawCircle(color = color.copy(alpha = 0.18f), radius = r, style = Stroke(width = 1.2.dp.toPx()))
        }
    }
}

/** Section label used on the small cards: tiny coloured icon + muted title. */
@Composable
private fun CardLabel(icon: String, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(icon, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The current location as design B draws it: round flag, country, protocol and signal bars; the
 * extra hop (when on) is the card's top band. Tapping it opens the server picker.
 */
@Composable
private fun CurrentLocationCard(
    row: ServerRowUiModel?,
    fallbackName: String,
    isRunning: Boolean,
    chainVersion: Int,
    onChainClick: () -> Unit,
    onClick: () -> Unit,
    onShowQr: (() -> Unit)?,
) {
    val shape = MaterialTheme.shapes.large
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .themeSurface(shape, MaterialTheme.colorScheme.surface)
    ) {
    ExtraHopBand(isRunning, refresh = chainVersion, onClick = onChainClick)
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp)) {
        CardLabel("📍", stringResource(R.string.home_current_location))
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusHighlight(shape)
                .clickable(role = Role.Button, onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (row != null) {
                FlagCircle(row.flag, row.country.length == 2, size = 42.dp)
            } else {
                FlagCircle("", false, size = 42.dp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = row?.let { serverRowTitle(it) } ?: fallbackName.ifBlank { stringResource(R.string.home_no_server) },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (row != null) {
                    Text(
                        text = row.typeDescription.replace(" / ", " · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (row != null && row.testDelayMillis != 0L) {
                SignalBars(row.testDelayMillis, Modifier.padding(horizontal = 6.dp))
            }
            if (onShowQr != null && row != null) {
                IconButton(onClick = onShowQr, modifier = Modifier.focusHighlight(CircleShape)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_qr_code_24dp),
                        contentDescription = stringResource(R.string.qr_transfer_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
    }
}

/** A small location tile (recent / smart): label, flag + country, protocol or ping. */
@Composable
private fun MiniLocationCard(
    label: String,
    icon: String,
    row: ServerRowUiModel?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.large
    Column(
        modifier = modifier
            .themeSurface(shape, MaterialTheme.colorScheme.surface)
            .focusHighlight(shape)
            .clickable(enabled = row != null, role = Role.Button, onClick = onClick)
            .padding(13.dp)
    ) {
        CardLabel(icon, label)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FlagCircle(row?.flag ?: "", (row?.country?.length ?: 0) == 2, size = 30.dp)
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = row?.let { serverRowTitle(it) } ?: "—",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        row == null -> stringResource(R.string.home_no_server)
                        row.testDelayMillis > 0L -> "${row.testDelayMillis} ms"
                        else -> row.protocol
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Stylised world-map card with the exit location, the public IP seen through the tunnel, and a
 * chain (extra hop) row so the user can change the hop right from the IP section. */
@Composable
private fun MapCard(
    row: ServerRowUiModel?,
    fallbackName: String,
    exitIp: String?,
    isRunning: Boolean,
    chainVersion: Int,
    onChainClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    val line = MaterialTheme.colorScheme.primary
    val node = MaterialTheme.colorScheme.tertiary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .themeSurface(shape, MaterialTheme.colorScheme.surface),
    ) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(150.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(150.dp)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = Stroke(width = 1.2.dp.toPx())
            // A couple of abstract latitude sweeps, like the mockup's faint world map.
            val p1 = androidx.compose.ui.graphics.Path().apply {
                moveTo(w * 0.05f, h * 0.62f)
                quadraticBezierTo(w * 0.30f, h * 0.45f, w * 0.55f, h * 0.55f)
                quadraticBezierTo(w * 0.80f, h * 0.64f, w * 0.97f, h * 0.48f)
            }
            val p2 = androidx.compose.ui.graphics.Path().apply {
                moveTo(w * 0.05f, h * 0.35f)
                quadraticBezierTo(w * 0.35f, h * 0.45f, w * 0.65f, h * 0.38f)
                quadraticBezierTo(w * 0.85f, h * 0.33f, w * 0.97f, h * 0.42f)
            }
            drawPath(p1, color = line.copy(alpha = 0.30f), style = stroke)
            drawPath(p2, color = line.copy(alpha = 0.22f), style = stroke)
            // Exit node.
            drawCircle(color = node.copy(alpha = 0.25f), radius = 10.dp.toPx(), center = Offset(w * 0.6f, h * 0.46f))
            drawCircle(color = node, radius = 4.dp.toPx(), center = Offset(w * 0.6f, h * 0.46f))
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(horizontal = 16.dp, vertical = 9.dp)
        ) {
            Text(
                text = row?.let { serverRowTitle(it) } ?: fallbackName.ifBlank { stringResource(R.string.home_no_server) },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                stringResource(R.string.home_your_ip),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (isRunning) (exitIp ?: "…") else "—",
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    textDirection = TextDirection.Ltr,
                ),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
    ChainRow(chainVersion = chainVersion, onClick = onChainClick)
    }
}

/** A tappable chain row inside the IP card: the current extra hop (or "off") with a chevron; tapping
 * it opens the chain sheet so the user can switch or turn the hop off. */
@Composable
private fun ChainRow(chainVersion: Int, onClick: () -> Unit) {
    val mode = remember(chainVersion) { ExtraHopMode.from(MmkvManager.decodeSettingsString(AppConfig.PREF_EXTRA_HOP_MODE)) }
    val kind = remember(chainVersion) { ExtraHopKind.from(MmkvManager.decodeSettingsString(AppConfig.PREF_EXTRA_HOP_KIND)) }
    val on = mode != ExtraHopMode.OFF
    val label = if (on) stringResource(hopStyle(kind).name) else stringResource(R.string.extra_hop_off_row)
    Row(
        Modifier
            .fillMaxWidth()
            .focusHighlight(RoundedCornerShape(0.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HopIcon(if (on) kind else null, 24.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.title_extra_hop),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right_24dp),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** Live download-traffic bar graph with the current speed and session total. */
@Composable
private fun TrafficCard(samples: List<Long>, down: Long, totalDown: Long, modifier: Modifier = Modifier) {
    val shape = MaterialTheme.shapes.large
    val bar = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = modifier
            .themeSurface(shape, MaterialTheme.colorScheme.surface)
            .padding(13.dp)
    ) {
        CardLabel("📊", stringResource(R.string.home_traffic_title))
        Spacer(Modifier.height(10.dp))
        val peak = (samples.maxOrNull() ?: 1L).coerceAtLeast(1L)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
        ) {
            val count = 14
            val gap = 3.dp.toPx()
            val barW = (this.size.width - gap * (count - 1)) / count
            val shown = samples.takeLast(count)
            for (i in 0 until count) {
                val v = shown.getOrNull(shown.size - count + i) ?: 0L
                val frac = (v.toFloat() / peak).coerceIn(0.04f, 1f)
                val barH = this.size.height * frac
                val x = i * (barW + gap)
                val on = v > 0L
                drawRoundRect(
                    color = if (on) bar else track,
                    topLeft = Offset(x, this.size.height - barH),
                    size = Size(barW, barH),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "↓ " + down.toSpeedString(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = totalDown.toTrafficString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** The connection engine (protocol) card with the live state. */
@Composable
private fun EngineCard(row: ServerRowUiModel?, isRunning: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = MaterialTheme.shapes.large
    Column(
        modifier = modifier
            .themeSurface(shape, MaterialTheme.colorScheme.surface)
            .focusHighlight(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(13.dp)
    ) {
        CardLabel("⚙️", stringResource(R.string.home_engine_title))
        Spacer(Modifier.height(10.dp))
        Text(
            text = row?.typeDescription?.replace(" / ", " · ") ?: "—",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (isRunning) ConnectedColor else MaterialTheme.colorScheme.onSurfaceVariant)
            )
            Text(
                text = stringResource(if (isRunning) R.string.home_engine_connected else R.string.home_engine_idle),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

/** Shown while a free server is selected: points to drvpn.net for a high-speed subscription. */
@Composable
private fun FreeServerPromo() {
    val uriHandler = LocalUriHandler.current
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusHighlight(shape)
            .themeSurface(shape, MaterialTheme.colorScheme.primaryContainer)
            .clickable { runCatching { uriHandler.openUri(AppConfig.APP_URL) } }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("🚀", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.free_sub_promo),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AnnouncementCard(notice: AnnouncementManager.Announcement, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusHighlight(shape)
            .themeSurface(shape, MaterialTheme.colorScheme.primaryContainer)
            .clickable(enabled = notice.link != null) { notice.link?.let { runCatching { uriHandler.openUri(it) } } }
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text("📢", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            if (notice.title.isNotBlank()) {
                Text(notice.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            if (notice.message.isNotBlank()) {
                Text(notice.message, style = MaterialTheme.typography.bodyMedium)
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
            Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 🎮 Gaming mode switch: purple and lit when on. */
@Composable
private fun GamingChip(on: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (on) Color(0xFF7C3AED) else MaterialTheme.colorScheme.surfaceVariant, label = "gamingBg")
    val fg = if (on) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(role = Role.Switch, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("🎮", fontSize = 14.sp)
        Spacer(Modifier.width(6.dp))
        Text(
            stringResource(R.string.gaming_mode),
            color = fg,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
