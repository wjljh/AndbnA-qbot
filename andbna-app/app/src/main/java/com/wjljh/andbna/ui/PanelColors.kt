package com.wjljh.andbna.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 语义色的唯一出口：页面与基础组件只写 [PanelColors.xxx]，不写具体主题的色板。
 *
 * 只有一套设计语言（miuix）：这里把所有语义名映射到 MiuixTheme.colorScheme。
 */
object PanelColors {

    /**
     * 浅色判据：看**真实卡片底色**的亮度，不看系统设置。
     * 用户可以在主题页把 App 强制成深色而系统仍是浅色，那种情况下必须走深色那一支。
     * （口径与 design/Tokens.kt 的 StatusColors.surface 一致。）
     */
    private val isLightScheme: Boolean
        @Composable @ReadOnlyComposable get() =
            MiuixTheme.colorScheme.surfaceContainer.luminance() >= 0.5f

    // 浅色专用色值：深色一律不读这几个常量，深色色值因此一个都没动。
    /** 页面底色：比白卡暗一档，卡片才不会「糊」在页面上。 */
    private val LightPage = Color(0xFFEFEFF4)
    /** 卡片 1dp 描边：与页面底 3.2:1、与白卡 3.7:1（WCAG 非文本元素 3:1 线）。 */
    private val LightCardBorder = Color(0xFF85858A)
    /** 分隔线：原来的 #E8E8E8 在白卡上只有 1.2:1，几乎看不见。 */
    private val LightDivider = Color(0xFFD5D5DC)
    /** 次要文字：#626262 在白卡上 6.3:1 但观感偏浅，加深一档到 8:1。 */
    private val LightSecondaryText = Color(0xFF4E4E55)

    /** 页面底色（Scaffold / 顶栏下的大面）。深色原样返回主题值。 */
    val pageBackground: Color
        @Composable @ReadOnlyComposable get() =
            if (isLightScheme) LightPage else MiuixTheme.colorScheme.surface

    /** 卡片 1dp 描边色。深色返回透明 = 不描边，观感与改动前完全一致。 */
    val cardBorder: Color
        @Composable @ReadOnlyComposable get() = if (isLightScheme) LightCardBorder else Color.Transparent

    val onSurface: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onSurface

    val onSurfaceContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onSurfaceContainer

    val onSurfaceVariantSummary: Color
        @Composable @ReadOnlyComposable get() =
            if (isLightScheme) LightSecondaryText else MiuixTheme.colorScheme.onSurfaceVariantSummary

    val onSurfaceVariantActions: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onSurfaceVariantActions

    val disabledOnSecondaryVariant: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.disabledOnSecondaryVariant

    val onBackground: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onBackground

    val surface: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.surface

    val surfaceContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.surfaceContainer

    val surfaceContainerHigh: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.surfaceContainerHigh

    val dividerLine: Color
        @Composable @ReadOnlyComposable get() =
            if (isLightScheme) LightDivider else MiuixTheme.colorScheme.dividerLine

    val outline: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.outline

    val primary: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.primary

    val onPrimary: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onPrimary

    val secondaryContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.secondaryContainer

    val tertiaryContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.tertiaryContainer

    val onTertiaryContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onTertiaryContainer

    val error: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.error

    val errorContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.errorContainer

    val onErrorContainer: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onErrorContainer

    val onError: Color
        @Composable @ReadOnlyComposable get() = MiuixTheme.colorScheme.onError
}
