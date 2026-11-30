package com.wjljh.andbna.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.wjljh.andbna.data.PrefsWatch
import com.wjljh.andbna.ui.theme.AppMaterialTheme
import com.wjljh.andbna.ui.theme.rememberAppMaterialScheme
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.utils.MiuixIndication

/**
 * 主题：两套设计语言共存，页面只写一份。
 *
 * · 外层永远挂一个 [MiuixTheme]：kit 的偏好行 / 图标 / 卡片都在内部读它，
 *   material 模式下也必须存在，否则那些组件会拿不到色板。为了不让两套色彩打架，
 *   material 模式下这个 MiuixTheme 的种子色**取 material3 动态主色**，
 *   于是 kit 组件也跟着 Material You 走。
 * · 内层始终是一个 [AppMaterialTheme]（= material3 MaterialTheme），只有色板参数二选一：
 *   material → Material You 动态色板；miuix → 由 Miuix 色板推导的桥接色板
 *   （给页面里零散的 material3 Text/Icon 兜底）。调用点保持唯一，切模式才不会重建子树。
 * · 模式来自 [UiModeStore]，是 Compose State：设置页下拉一改，整棵树立即重组。
 *
 * 尺寸令牌不在这里，统一放 PanelTokens / PanelMetrics。
 */
object Tokens {
    val Pink = Color(0xFFFF8FB1)
    val PinkDeep = Color(0xFFE5678F)

    val Ok = Color(0xFF3FBF7F)
    val Idle = Color(0xFFBFB5BB)
    val Bad = Color(0xFFE4574F)

    val OkSurfaceLight = Color(0xFFDFFAE4)
    val OkSurfaceDark = Color(0xFF1A3825)
    val OkIcon = Color(0xFF36D167)
}

/**
 * 平台动态色（壁纸取色）是否可用。
 *
 * miuix 的 Monet 模式在 keyColor == null 时直接调 platformDynamicColors()，后者读系统色板
 * （Settings.Secure 的 theme_customization_overlay_packages / android.R.color.system_accent1_*）。
 * 这些资源 API 31 才有，个别 ROM 还会裁掉；取不到时**库会静默退回固定色板**，
 * 用户看到的就是「开了莫奈但界面没变色」。所以这里先探一次：取不到就自己退回普通色板，
 * 并由主题页给一行说明（见 ColorPaletteScreenMiuix 的「莫奈取色」开关）。
 */
fun isPlatformDynamicColorSupported(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
    return runCatching { ctx.getColor(android.R.color.system_accent1_500) }.isSuccess
}

@Composable
fun AndbnATheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val uiMode = UiModeStore.current
    val systemDark = isSystemInDarkTheme()
    // 主题页（搬来的 kit ColorPaletteScreen）改值后 revision 会变，这里读一次即可跟着重组
    PrefsWatch.observed()

    // 值来自 "settings" 里的 kit 键（color_mode / key_color / color_style / color_spec / miuix_monet）；
    // ui/theme/Theme.kt 的 ThemeController.getAppSettings 就是读这一套的现成实现
    val settings = com.wjljh.andbna.ui.theme.ThemeController.getAppSettings(ctx)
    val dark = settings.colorMode.isDark || (settings.colorMode.isSystem && systemDark)

    val materialScheme = rememberAppMaterialScheme(dark)

    // miuix 那一支的偏好：色板 / 深浅 / 调色风格，都由「主题设置」页写入
    val keyColor = if (settings.keyColor == 0) null else Color(settings.keyColor)
    val style = runCatching { ThemePaletteStyle.valueOf(settings.paletteStyle) }
        .getOrDefault(ThemePaletteStyle.TonalSpot)

    // 「莫奈取色」开关落的是 color_mode 3/4/5（ui/theme/Theme.kt 的 ColorMode.isMonet）。
    // 旧版这一支根本没读这个位，永远发 Light/Dark ⇒ 开关打开后配色纹丝不动（＝「莫奈取色用不了」）。
    // monet 同时进 controller 的 remember key：否则开着莫奈时只翻转这个布尔，key 不变会复用旧控制器。
    val monet = settings.colorMode.isMonet && remember(ctx) { isPlatformDynamicColorSupported(ctx) }

    // 设置页「配色规范」下拉落的是 color_spec = SPEC_2025，之前压根没接进 ThemeController（选了不动）。
    // 库默认 Spec2021，与旧行为一致，所以只有真选了 SPEC_2025 才改观感。
    val colorSpec = if (settings.colorSpec2025) ThemeColorSpec.Spec2025 else ThemeColorSpec.Spec2021

    val controller = remember(uiMode, dark, keyColor, style, monet, colorSpec, materialScheme.primary) {
        if (uiMode == UiMode.Material) {
            // 种子色 = 系统动态主色 ⇒ kit 组件与 material3 同一调色板
            ThemeController(
                if (dark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight,
                keyColor = materialScheme.primary,
                isDark = dark,
                paletteStyle = ThemePaletteStyle.TonalSpot,
            )
        } else if (monet) {
            // keyColor == null（主题色选「默认」）⇒ 库调 platformDynamicColors() 直接吃壁纸种子；
            // 用户手选了主题色 ⇒ 用那个种子，仍然走莫奈模式（库内部按 Cmf 风格展开）。
            ThemeController(
                if (dark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight,
                keyColor = keyColor,
                isDark = dark,
                colorSpec = colorSpec,
                paletteStyle = style,
            )
        } else {
            ThemeController(
                if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light,
                keyColor = keyColor,
                isDark = dark,
                colorSpec = colorSpec,
                paletteStyle = style,
            )
        }
    }

    MiuixTheme(controller = controller) {
        val m = MiuixTheme.colorScheme
        // miuix 模式下给页面里零散的 material3 Text/Icon 兜底的桥接色板：
        // background 用 Miuix 的 surface（页面底色）、surface 用 surfaceContainer（卡片底色）。
        val bridge = if (dark) darkColorScheme(
            primary = Tokens.Pink,
            onPrimary = Color(0xFF3A2028),
            secondary = Tokens.PinkDeep,
            background = m.surface,
            onBackground = m.onSurface,
            surface = m.surfaceContainer,
            onSurface = m.onSurface,
            surfaceVariant = m.surfaceContainerHigh,
            onSurfaceVariant = m.onSurfaceVariantSummary,
            error = Color(0xFFFF8A80),
            onError = Color(0xFF3B0A06),
            errorContainer = Color(0xFF5A1F1A),
            onErrorContainer = Color(0xFFFFD9D4),
        ) else lightColorScheme(
            primary = Tokens.PinkDeep,
            onPrimary = Color.White,
            secondary = Tokens.Pink,
            background = m.surface,
            onBackground = m.onSurface,
            surface = m.surfaceContainer,
            onSurface = m.onSurface,
            surfaceVariant = m.surfaceContainerHigh,
            onSurfaceVariant = m.onSurfaceVariantSummary,
            error = Color(0xFFC6443C),
            onError = Color.White,
            errorContainer = Color(0xFFFFE1DE),
            onErrorContainer = Color(0xFF6B1C17),
        )

        // 行/入口卡的按下反馈来自 LocalIndication。库默认 MiuixIndication 的 pressAlpha 只有
        // 亮色 20/255（≈7.8%）、暗色 36/255，压在卡片底上几乎看不出来（用户实测「点了没反应」）。
        // 这里只调透明度、不动几何 —— 不影响 navTransitionSource 捕获的 bounds，
        // 因此不会破坏卡片展开（Expansion）动效。
        val pressIndication = MiuixIndication(
            color = m.onBackground,
            pressAlpha = if (dark) 0.20f else 0.14f,
        )
        CompositionLocalProvider(
            LocalUiMode provides uiMode,
            LocalContentColor provides m.onBackground,
            LocalIndication provides pressIndication,
        ) {
            // 两套模式只换参数、不换调用点：content 永远落在同一个组合位置。
            // 若写成 if (material) AppMaterialTheme{content} else MaterialTheme{content}，
            // 切模式时 content 会被当成另一处的子树整体重建 —— PanelAppContent 里的
            // rememberSaveable(pagerState) 随之丢失，表现就是「切完主题自动跳回第一个 tab」。
            AppMaterialTheme(
                colorScheme = if (uiMode == UiMode.Material) materialScheme else bridge,
            ) {
                // MaterialTheme 自己会把 LocalIndication 换成 material 的 ripple（在 MiuixTheme 之后），
                // 所以 miuix 模式的按压层必须在它**里面**再盖一次才会生效 —— 否则上面那个
                // pressIndication 会被 MaterialTheme 覆盖，改多少 pressAlpha 都看不出变化。
                if (uiMode == UiMode.Miuix) {
                    CompositionLocalProvider(LocalIndication provides pressIndication) { content() }
                } else {
                    content()
                }
            }
        }
    }
}
