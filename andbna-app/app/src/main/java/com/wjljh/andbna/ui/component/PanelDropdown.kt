package com.wjljh.andbna.ui.component

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference

/**
 * 当前页面的**录制层**（miuix blur 的 Backdrop）：玻璃下拉要在展开时采样它，才透出身后的内容。
 *
 * 由 [com.wjljh.andbna.ui.App] 在内容树上提供（就是液态顶栏消费的那张 layerBackdrop）。
 * 拿不到时是 null —— 组件自己退回不透明底，不会崩，也不会漏白。
 */
val LocalPageBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 设置行的下拉选择（玻璃面板 + 展开动画 + 选中打勾）。
 *
 * 0.9.5 的 [GlassDropdownPreference]（miuix-glass）替代原来的 OverlayDropdownPreference：
 * 参数语义一一对应，调用点只换函数名，尤其「最后一项是自定义…」那种靠 index 分支的逻辑
 * 仍在 onSelectedIndexChange 里，组件本身不管。
 *
 * 两个硬前提（缺一个就「点了没反应」）：
 * 1. 必须存在一个带 MiuixPopupHost 的 Scaffold —— miuix 的 Scaffold 默认就带
 *    （`popupHost = { MiuixPopupHost() }`）；本工程 App.kt 的 Scaffold 没传 popupHost，
 *    即用的是这个默认值，所以宿主是现成的。
 * 2. backdrop 传 null 只是退回不透明底，不是关闭开关。
 */
@Composable
fun PanelDropdown(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    onSelectedIndexChange: (Int) -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    insideMargin: PaddingValues = BasicComponentDefaults.InsideMargin,
    startAction: (@Composable () -> Unit)? = null,
) {
    GlassDropdownPreference(
        title = title,
        summary = summary,
        items = items,
        selectedIndex = selectedIndex,
        onSelectedIndexChange = onSelectedIndexChange,
        enabled = enabled,
        modifier = modifier,
        insideMargin = insideMargin,
        startAction = startAction,
        backdrop = LocalPageBackdrop.current,
    )
}
