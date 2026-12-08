package com.wjljh.andbna.ui.screen.colorpalette

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.CallToAction
import androidx.compose.material.icons.rounded.Colorize
import androidx.compose.material.icons.rounded.DesignServices
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import com.wjljh.andbna.R
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefDropdownRow
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import com.wjljh.andbna.ui.component.miuix.ScaleDialog
import com.wjljh.andbna.ui.isPlatformDynamicColorSupported
import com.wjljh.andbna.ui.rememberMetrics
import com.wjljh.andbna.ui.theme.LocalEnableBlur
import com.wjljh.andbna.ui.theme.keyColorOptions
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

@Composable
fun ColorPaletteScreenMiuix(
    state: ColorPaletteUiState,
    actions: ColorPaletteScreenActions,
) {
    val enableBlurState = LocalEnableBlur.current
    val uiState = state.uiState
    val ctx = LocalContext.current
    val metrics = rememberMetrics()
    val showScaleDialog = rememberSaveable { mutableStateOf(false) }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = stringResource(R.string.settings_theme),
        onBack = actions.onBack,
        enableBlur = enableBlurState,
    ) {
        Spacer(modifier = Modifier.height(10.dp))
        // 预览读的是这份 uiState 的活值：拨一下悬浮底栏，主题页根层重组，
        // 卡里的迷你底栏当场换形态（不用重进页面）。模糊 / 液态玻璃不参与缩略图：
        // 那两档要靠真 backdrop 才看得见，缩略图里一律不建（AGSL 一次都不走）。
        ThemePreviewCardMiuix(
            enableFloatingBottomBar = uiState.enableFloatingBottomBar,
        )
        Spacer(modifier = Modifier.height(52.dp))

        val themeItems = listOf(
            stringResource(id = R.string.settings_theme_mode_system),
            stringResource(id = R.string.settings_theme_mode_light),
            stringResource(id = R.string.settings_theme_mode_dark),
        )
        TabRow(
            tabs = themeItems,
            selectedTabIndex = (if (uiState.themeMode >= 3) uiState.themeMode - 3 else uiState.themeMode).coerceIn(0, 2),
            onTabSelected = { index ->
                actions.onSetThemeMode(index)
            },
            height = 48.dp,
        )

        PrefSection {
            val monetSupported = remember(ctx) { isPlatformDynamicColorSupported(ctx) }
            PrefSwitchRow(
                title = stringResource(id = R.string.settings_monet),
                summary = if (uiState.miuixMonet && !monetSupported) {
                    stringResource(id = R.string.settings_monet_unavailable)
                } else {
                    null
                },
                icon = Icons.Rounded.Wallpaper,
                checked = uiState.miuixMonet,
                onCheckedChange = {
                    actions.onSetMiuixMonet(it)
                },
            )

            AnimatedVisibility(
                visible = uiState.miuixMonet
            ) {
                Column {
                    val colorItems = listOf(
                        stringResource(id = R.string.settings_key_color_default),
                        stringResource(id = R.string.color_red),
                        stringResource(id = R.string.color_pink),
                        stringResource(id = R.string.color_purple),
                        stringResource(id = R.string.color_deep_purple),
                        stringResource(id = R.string.color_indigo),
                        stringResource(id = R.string.color_blue),
                        stringResource(id = R.string.color_cyan),
                        stringResource(id = R.string.color_teal),
                        stringResource(id = R.string.color_green),
                        stringResource(id = R.string.color_yellow),
                        stringResource(id = R.string.color_amber),
                        stringResource(id = R.string.color_orange),
                        stringResource(id = R.string.color_brown),
                        stringResource(id = R.string.color_blue_grey),
                        stringResource(id = R.string.color_sakura),
                    )
                    val colorValues = listOf(0) + keyColorOptions
                    PrefDropdownRow(
                        title = stringResource(id = R.string.settings_key_color),
                        items = colorItems,
                        icon = Icons.Rounded.Colorize,
                        selectedIndex = colorValues.indexOf(uiState.keyColor).takeIf { it >= 0 } ?: 0,
                        onSelectedIndexChange = { index ->
                            actions.onSetKeyColor(colorValues[index])
                        },
                    )

                    AnimatedVisibility(
                        visible = uiState.keyColor != 0
                    ) {
                        Column {
                            val styles = PaletteStyle.entries
                            PrefDropdownRow(
                                title = stringResource(R.string.settings_color_style),
                                icon = Icons.Rounded.Style,
                                items = styles.map { it.name },
                                selectedIndex = styles.indexOfFirst { it.name == uiState.colorStyle }.coerceAtLeast(0),
                                onSelectedIndexChange = { index ->
                                    actions.onSetColorStyle(styles[index].name)
                                },
                            )

                            val specs = ColorSpec.SpecVersion.entries
                            PrefDropdownRow(
                                title = stringResource(R.string.settings_color_spec),
                                icon = Icons.Rounded.DesignServices,
                                items = specs.map { it.name },
                                selectedIndex = specs.indexOfFirst { it.name == uiState.colorSpec }.coerceAtLeast(0),
                                onSelectedIndexChange = { index ->
                                    actions.onSetColorSpec(specs[index].name)
                                },
                            )
                        }
                    }
                }
            }
        }

        PrefSection {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PrefSwitchRow(
                    title = stringResource(id = R.string.settings_enable_blur),
                    summary = stringResource(id = R.string.settings_enable_blur_summary),
                    icon = Icons.Rounded.BlurOn,
                    checked = uiState.enableBlur,
                    onCheckedChange = {
                        actions.onSetEnableBlur(it)
                    },
                )
            }
            PrefSwitchRow(
                title = stringResource(id = R.string.settings_floating_bottom_bar),
                summary = stringResource(id = R.string.settings_floating_bottom_bar_summary),
                icon = Icons.Rounded.CallToAction,
                checked = uiState.enableFloatingBottomBar,
                onCheckedChange = {
                    actions.onSetEnableFloatingBottomBar(it)
                },
            )
            AnimatedVisibility(visible = uiState.enableFloatingBottomBar && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PrefSwitchRow(
                    title = stringResource(id = R.string.settings_enable_glass),
                    summary = stringResource(id = R.string.settings_enable_glass_summary),
                    icon = Icons.Rounded.WaterDrop,
                    checked = uiState.enableFloatingBottomBarBlur,
                    onCheckedChange = {
                        actions.onSetEnableFloatingBottomBarBlur(it)
                    },
                )
            }
        }

        PrefSection {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                PrefSwitchRow(
                    title = stringResource(id = R.string.settings_enable_predictive_back),
                    summary = stringResource(id = R.string.settings_enable_predictive_back_summary),
                    icon = Icons.AutoMirrored.Rounded.MenuOpen,
                    checked = uiState.enablePredictiveBack,
                    onCheckedChange = {
                        actions.onSetEnablePredictiveBack(it)
                    },
                )
            }

            var sliderValue by remember(uiState.pageScale) { mutableFloatStateOf(uiState.pageScale) }
            PrefArrowRow(
                title = stringResource(id = R.string.settings_page_scale),
                summary = stringResource(id = R.string.settings_page_scale_summary),
                icon = Icons.Rounded.AspectRatio,
                endActions = {
                    Text(
                        text = "${(sliderValue * 100).toInt()}%",
                        color = colorScheme.onSurfaceVariantActions,
                    )
                },
                onClick = { showScaleDialog.value = !showScaleDialog.value },
                holdDownState = showScaleDialog.value,
                bottomAction = {
                    Slider(
                        value = sliderValue,
                        onValueChange = {
                            sliderValue = it
                        },
                        onValueChangeFinished = {
                            actions.onSetPageScale(sliderValue)
                        },
                        valueRange = 0.8f..1.1f,
                        showKeyPoints = true,
                        keyPoints = listOf(0.8f, 0.9f, 1f, 1.1f),
                        magnetThreshold = 0.01f,
                        hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                    )
                },
            )
            ScaleDialog(
                show = showScaleDialog.value,
                onDismissRequest = { showScaleDialog.value = false },
                volumeState = { uiState.pageScale },
                onVolumeChange = {
                    actions.onSetPageScale(it)
                }
            )
        }
    }
}
