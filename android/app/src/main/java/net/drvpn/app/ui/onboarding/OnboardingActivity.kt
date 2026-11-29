package net.drvpn.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.drvpn.app.R
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import net.drvpn.app.ui.compose.focusHighlight
import net.drvpn.app.ui.compose.PhoneLinkDialog
import net.drvpn.app.util.DeviceUtil
import net.drvpn.app.ui.compose.IosGroupShape
import net.drvpn.app.ui.compose.iosFieldColors
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.material3.TextField
import net.drvpn.app.enums.Language
import net.drvpn.app.enums.Region
import net.drvpn.app.handler.AppLocaleManager
import net.drvpn.app.ui.base.BaseComponentActivity

/**
 * First-run setup: pick a country (routing preset), then the app language.
 * Also reachable later from the main drawer.
 */
class OnboardingActivity : BaseComponentActivity() {

    private val viewModel: OnboardingViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        val uiState by viewModel.uiState.collectAsStateWithLifecycle()

        LaunchedEffect(uiState.finishedLanguageCode) {
            val code = uiState.finishedLanguageCode ?: return@LaunchedEffect
            setResult(RESULT_OK)
            finish()
            // Applied after finish(): AppCompat recreates the activities below with the new locale.
            AppLocaleManager.setApplicationLanguage(code)
        }

        BackHandler(enabled = uiState.step != OnboardingStep.Intro) {
            viewModel.onAction(OnboardingAction.Back)
        }

        OnboardingScreen(state = uiState, onAction = viewModel::onAction)
    }
}

@Composable
private fun OnboardingScreen(state: OnboardingUiState, onAction: (OnboardingAction) -> Unit) {
    if (state.step == OnboardingStep.Intro) {
        IntroTour(onDone = { onAction(OnboardingAction.Next) })
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(32.dp))
        Image(
            painter = painterResource(R.drawable.drvpn_logo),
            contentDescription = null,
            modifier = Modifier.size(88.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(24.dp))
        Text(
            text = stringResource(
                when (state.step) {
                    OnboardingStep.Country -> R.string.onboarding_select_country
                    OnboardingStep.Language -> R.string.onboarding_select_language
                    OnboardingStep.Subscription -> R.string.onboarding_add_sub_title
                }
            ),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        if (state.step == OnboardingStep.Country) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.onboarding_country_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(16.dp))

        when (state.step) {
            OnboardingStep.Country -> CountryList(
                selected = state.region,
                onSelect = { onAction(OnboardingAction.SelectRegion(it)) },
                modifier = Modifier.weight(1f),
            )

            OnboardingStep.Language -> LanguageList(
                selectedCode = state.languageCode,
                onSelect = { onAction(OnboardingAction.SelectLanguage(it)) },
                modifier = Modifier.weight(1f),
            )

            OnboardingStep.Subscription -> SubscriptionStep(
                link = state.subLink,
                onLinkChange = { onAction(OnboardingAction.SetSubLink(it)) },
                modifier = Modifier.weight(1f),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.step != OnboardingStep.Country) {
                TextButton(onClick = { onAction(OnboardingAction.Back) }) {
                    Text(stringResource(R.string.onboarding_back))
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = {
                    onAction(
                        if (state.step == OnboardingStep.Subscription) OnboardingAction.Finish
                        else OnboardingAction.Next
                    )
                },
                enabled = !state.isSaving && when (state.step) {
                    OnboardingStep.Country -> state.region != null
                    OnboardingStep.Language -> state.languageCode != null
                    OnboardingStep.Subscription -> true
                },
                contentPadding = PaddingValues(horizontal = 32.dp, vertical = 12.dp),
            ) {
                Text(
                    stringResource(
                        when {
                            state.step != OnboardingStep.Subscription -> R.string.onboarding_next
                            state.subLink.isBlank() -> R.string.onboarding_skip
                            else -> R.string.onboarding_start
                        }
                    )
                )
            }
        }
    }
}

@Composable
private fun CountryList(selected: Region?, onSelect: (Region) -> Unit, modifier: Modifier = Modifier) {
    LazyColumn(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(Region.entries, key = { it.code }) { region ->
            OptionRow(
                leading = region.flag,
                label = stringResource(region.labelRes),
                selected = region == selected,
                onClick = { onSelect(region) },
            )
        }
    }
}

@Composable
private fun LanguageList(selectedCode: String?, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val names = stringArrayResource(R.array.language_select)
    val codes = stringArrayResource(R.array.language_select_value)
    val options = codes.zip(names).filter { (code, _) -> code != Language.AUTO.code }
    LazyColumn(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(options, key = { it.first }) { (code, name) ->
            OptionRow(
                leading = null,
                label = name,
                selected = code == selectedCode,
                onClick = { onSelect(code) },
            )
        }
    }
}

private data class IntroSlide(val icon: Int, val title: Int, val body: Int)

private val introSlides = listOf(
    IntroSlide(R.drawable.ic_power_24dp, R.string.intro_connect_title, R.string.intro_connect_body),
    IntroSlide(R.drawable.ic_proxies_24dp, R.string.intro_servers_title, R.string.intro_servers_body),
    IntroSlide(R.drawable.ic_add_24dp, R.string.intro_add_title, R.string.intro_add_body),
    IntroSlide(R.drawable.ic_more_vert_24dp, R.string.intro_more_title, R.string.intro_more_body),
    IntroSlide(R.drawable.ic_settings_24dp, R.string.intro_settings_title, R.string.intro_settings_body),
)

/**
 * First-run feature tour: a swipeable set of slides, one per main part of the app. "Skip" or finishing
 * the last slide hands control back to the setup steps ([onDone]).
 */
@Composable
private fun IntroTour(onDone: () -> Unit) {
    val pagerState = rememberPagerState(pageCount = { introSlides.size })
    val scope = rememberCoroutineScope()
    val isLast = pagerState.currentPage == introSlides.lastIndex

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDone) { Text(stringResource(R.string.onboarding_skip)) }
        }
        HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
            val slide = introSlides[page]
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Image(
                    painter = painterResource(slide.icon),
                    contentDescription = null,
                    colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.size(96.dp),
                )
                Spacer(Modifier.height(28.dp))
                Text(
                    text = stringResource(slide.title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(slide.body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        Row(
            modifier = Modifier.padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(introSlides.size) { index ->
                val active = index == pagerState.currentPage
                Box(
                    modifier = Modifier
                        .size(if (active) 10.dp else 7.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(
                            if (active) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                        )
                )
            }
        }
        Button(
            onClick = {
                if (isLast) onDone()
                else scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
            },
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 14.dp),
        ) {
            Text(stringResource(if (isLast) R.string.onboarding_start else R.string.onboarding_next))
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun OptionRow(leading: String?, label: String, selected: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .focusHighlight(RoundedCornerShape(16.dp))
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (leading != null) {
                Text(text = leading, fontSize = 26.sp)
            }
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            RadioButton(selected = selected, onClick = null)
        }
    }
}

@Composable
private fun SubscriptionStep(link: String, onLinkChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboardManager.current
    val isTv = DeviceUtil.isTv(LocalContext.current)
    var showPhoneLink by remember { mutableStateOf(false) }
    if (showPhoneLink) {
        PhoneLinkDialog(onLink = { onLinkChange(it.trim()) }, onDismiss = { showPhoneLink = false })
    }
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_add_sub_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))
        TextField(
            value = link,
            onValueChange = onLinkChange,
            placeholder = { Text("https://…  /  vless://…") },
            maxLines = 4,
            colors = iosFieldColors(),
            shape = IosGroupShape,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        if (isTv) {
            Button(
                onClick = { showPhoneLink = true },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 14.dp)
            ) {
                Text(stringResource(R.string.phone_link_title))
            }
        } else {
            Button(
                onClick = { clipboard.getText()?.text?.let { onLinkChange(it.trim()) } },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 14.dp)
            ) {
                Text(stringResource(R.string.onboarding_paste))
            }
        }
    }
}
