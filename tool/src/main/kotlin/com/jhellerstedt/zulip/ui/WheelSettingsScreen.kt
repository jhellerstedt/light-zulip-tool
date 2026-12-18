package com.jhellerstedt.zulip.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.jhellerstedt.zulip.ZulipServices
import com.jhellerstedt.zulip.data.ZulipPreferences
import com.jhellerstedt.zulip.util.ScrollWheelMode
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class WheelSettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, WheelSettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<WheelSettingsViewModel>
        get() = WheelSettingsViewModel::class.java

    override fun createViewModel(): WheelSettingsViewModel =
        WheelSettingsViewModel(ZulipServices.preferences(lightContext))

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val mode by viewModel.mode.collectAsState()
        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { leaveWheelSettings() },
                    ),
                    center = LightTopBarCenter.Text("Settings"),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )
                LightScrollView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 1f.gridUnitsAsDp()),
                ) {
                    LightText(text = "Scroll wheel", variant = LightTextVariant.Detail, lighten = true)
                    WheelChoiceRow(
                        label = "Screen brightness",
                        selected = mode == ScrollWheelMode.Brightness,
                        onClick = { viewModel.select(ScrollWheelMode.Brightness) },
                    )
                    WheelChoiceRow(
                        label = "Scrolling through a thread",
                        selected = mode == ScrollWheelMode.Thread,
                        onClick = { viewModel.select(ScrollWheelMode.Thread) },
                    )
                }
                LightBottomBar(
                    items = listOf(
                        LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { leaveWheelSettings() },
                            contentDescription = "Back",
                        ),
                        LightBarButton.Text(
                            text = "HOME",
                            onClick = { leaveWheelSettings() },
                        ),
                        null,
                    ),
                )
            }
        }
    }
}

class WheelSettingsViewModel(
    private val preferences: ZulipPreferences,
) : ZulipViewModel<Unit>() {
    private val _mode = MutableStateFlow(ScrollWheelMode.Brightness)
    val mode: StateFlow<ScrollWheelMode> = _mode.asStateFlow()

    init {
        viewModelScope.launch {
            preferences.scrollWheelMode.collect { selected ->
                _mode.value = selected
                ScrollWheelController.mode = selected
            }
        }
    }

    fun select(mode: ScrollWheelMode) {
        _mode.value = mode
        ScrollWheelController.mode = mode
        viewModelScope.launch {
            preferences.setScrollWheelMode(mode)
        }
    }
}

@Composable
private fun WheelChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(text = label, variant = LightTextVariant.Heading)
        if (selected) {
            LightText(text = "On", variant = LightTextVariant.Detail, lighten = true)
        }
    }
}
