package com.wjljh.andbna.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.nav.transition.NavTransition
import top.yukonga.miuix.kmp.nav.transition.NavTransitions

/**
 * 二级页统一转场：miuix 0.9.5-rc02 的 Expansion（从被点的源卡片处展开）。
 *
 * 圆角走库默认 28dp，不自己调；颜色必须显式给 —— 库把 Unspecified 当成「拿不到源」，
 * 会静默退回旧的滑入转场，所以取当前模式的页面底色（与目标页背景同色，展开时不出色差）。
 *
 * 源卡片一侧用库自带的 navTransitionSource(route = 目标 key) 由库自己记 bounds，
 * 这里不重复记（它的默认 16dp 圆角 = PanelTokens.CardRadius）。
 */
@Composable
fun navExpansion(): NavTransition {
    val surface = PanelColors.pageBackground
    return remember(surface) { NavTransitions.expansion(containerColor = surface) }
}
