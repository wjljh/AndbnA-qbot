package com.wjljh.andbna.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * material3 那一支的兜底主题。
 *
 * 注意这里**不负责** miuix 那一套：外层 [com.wjljh.andbna.ui.AndbnATheme] 永远挂 [com.wjljh.andbna.ui.theme.AppMaterialTheme]
 * 当兜底壳，色板由它传入（从 Miuix 色板推导的桥接色板）—— 页面里零散的 material3
 * Text/Icon 读的就是这里的 colorScheme，没有这层会退回 material3 默认浅色基板。
 */
private val AppTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.sp),
)

/** material3 兜底色板的根包裹：MaterialTheme（色板 + 字号）。 */
@Composable
fun AppMaterialTheme(
    colorScheme: ColorScheme,
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = colorScheme, typography = AppTypography, content = content)
}
