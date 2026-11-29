package net.drvpn.app.ui.onboarding

import android.app.Application
import androidx.lifecycle.viewModelScope
import net.drvpn.app.AppConfig
import net.drvpn.app.enums.Language
import net.drvpn.app.enums.Region
import net.drvpn.app.handler.MmkvManager
import net.drvpn.app.R
import net.drvpn.app.handler.AngConfigManager
import net.drvpn.app.handler.SettingsChangeManager
import net.drvpn.app.handler.SettingsManager
import net.drvpn.app.ui.base.BaseViewModel
import net.drvpn.app.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

enum class OnboardingStep { Intro, Country, Language, Subscription }

data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.Intro,
    val region: Region? = null,
    /** Language code from [Language]; null until the user reaches or picks on the language step. */
    val languageCode: String? = null,
    val isSaving: Boolean = false,
    /** Subscription link typed or pasted on the last step; imported on finish if not blank. */
    val subLink: String = "",
    /** Set once settings are saved; the activity then applies [languageCode] and closes. */
    val finishedLanguageCode: String? = null,
)

sealed interface OnboardingAction {
    data class SelectRegion(val region: Region) : OnboardingAction
    data class SelectLanguage(val code: String) : OnboardingAction
    data class SetSubLink(val text: String) : OnboardingAction
    data object Next : OnboardingAction
    data object Back : OnboardingAction
    data object Finish : OnboardingAction
}

class OnboardingViewModel(application: Application) : BaseViewModel(application) {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val (savedRegion, savedLanguage) = withContext(Dispatchers.IO) {
                Region.fromCode(MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_REGION)) to
                        MmkvManager.decodeSettingsString(AppConfig.PREF_LANGUAGE)
            }
            val region = savedRegion ?: regionFromDeviceLocale()
            val language = savedLanguage?.takeIf { it != Language.AUTO.code }
            _uiState.update { it.copy(region = it.region ?: region, languageCode = it.languageCode ?: language) }
        }
    }

    fun onAction(action: OnboardingAction) {
        when (action) {
            is OnboardingAction.SelectRegion -> _uiState.update { it.copy(region = action.region) }
            is OnboardingAction.SelectLanguage -> _uiState.update { it.copy(languageCode = action.code) }
            is OnboardingAction.SetSubLink -> _uiState.update { it.copy(subLink = action.text) }
            OnboardingAction.Next -> _uiState.update { state ->
                when (state.step) {
                    OnboardingStep.Intro -> state.copy(step = OnboardingStep.Country)
                    OnboardingStep.Country -> {
                        val region = state.region ?: return@update state
                        state.copy(
                            step = OnboardingStep.Language,
                            languageCode = state.languageCode ?: region.suggestedLanguage.code,
                        )
                    }
                    OnboardingStep.Language -> state.copy(step = OnboardingStep.Subscription)
                    OnboardingStep.Subscription -> state
                }
            }

            OnboardingAction.Back -> _uiState.update {
                it.copy(
                    step = when (it.step) {
                        OnboardingStep.Subscription -> OnboardingStep.Language
                        OnboardingStep.Language -> OnboardingStep.Country
                        else -> OnboardingStep.Intro
                    }
                )
            }
            OnboardingAction.Finish -> finish()
        }
    }

    private fun finish() {
        val state = _uiState.value
        val region = state.region ?: return
        val languageCode = state.languageCode ?: region.suggestedLanguage.code
        if (state.isSaving) return
        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val previous = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_REGION)
                    if (previous != region.code) {
                        // Only replace routing when the country changes, so custom rules survive a re-visit.
                        SettingsManager.resetRoutingRulesetsFromPresets(app, region.routingType)
                        MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_REGION, region.code)
                        SettingsChangeManager.makeRestartService()
                    }
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Onboarding: failed to apply routing for region ${region.code}", e)
                }
                val link = state.subLink.trim()
                if (link.isNotEmpty()) {
                    try {
                        val (count, countSub) = AngConfigManager.importBatchConfig(link, "", true)
                        if (count + countSub == 0) toastError(R.string.toast_failure)
                        else if (countSub > 0) AngConfigManager.updateConfigViaSubAll()
                    } catch (e: Exception) {
                        LogUtil.e(AppConfig.TAG, "Onboarding: failed to import subscription", e)
                    }
                }
                MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_ONBOARDING_DONE, true)
            }
            _uiState.update { it.copy(isSaving = false, finishedLanguageCode = languageCode) }
        }
    }

    private fun regionFromDeviceLocale(): Region? = when (Locale.getDefault().country.uppercase(Locale.ROOT)) {
        "IR" -> Region.IRAN
        "CN" -> Region.CHINA
        "RU" -> Region.RUSSIA
        else -> null
    }
}
