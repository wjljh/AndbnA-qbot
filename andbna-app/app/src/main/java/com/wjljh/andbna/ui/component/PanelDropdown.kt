package com.wjljh.andbna.ui.component

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils

/**
 * 当前页面的**录制层**（miuix blur 的 Backdrop）：玻璃下拉要在展开时采样它，才透出身后的内容。
 *
 * 由 [com.wjljh.andbna.ui.App] 在内容树上提供（就是液态顶栏消费的那张 layerBackdrop）。
 * 拿不到时是 null —— 组件自己退回不透明底，不会崩，也不会漏白。
 */
val LocalPageBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/** 仅用于在组合内缓存右侧值区的坐标，滚动时不触发重组。 */
private class DropdownCoordsHolder {
    var coords: LayoutCoordinates? = null
}

/**
 * 设置行的下拉选择（玻璃面板 + 展开动画 + 选中打勾）。
 *
 * 直接组合 miuix 的 [BasicComponent] + [MiuixPopupUtils.PopupLayout] + [GlassDropdownPopup]
 * + [GlassPopupItem]（与 GlassDropdownPreference 同一套外观和动效），同时支持 [collapsedText]：
 * - [collapsedText] 为 null（默认）时，折叠态右侧仍显示 `items.getOrNull(selectedIndex)`，
 *   与既有调用完全一致；
 * - [collapsedText] 非 null 时，折叠态右侧显示 [collapsedText]，展开后的选项列表仍按 [items] 显示。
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
    collapsedText: String? = null,
    itemEnabled: List<Boolean>? = null,
    itemSummaries: List<String?>? = null,
) {
    val isEnabled = enabled && items.isNotEmpty()
    var isExpanded by remember { mutableStateOf(false) }
    val showPopup = remember { mutableStateOf(false) }
    val anchor = rememberGlassPopupAnchor()
    val coordsHolder = remember { DropdownCoordsHolder() }
    var anchorBounds by remember { mutableStateOf<Rect?>(null) }

    LaunchedEffect(isEnabled) {
        if (!isEnabled) {
            isExpanded = false
        }
    }

    LaunchedEffect(isExpanded) {
        if (!isExpanded && showPopup.value) {
            delay(450L)
            showPopup.value = false
        }
    }

    val haptic = LocalHapticFeedback.current
    val actionColor = if (isEnabled) {
        MiuixTheme.colorScheme.onSurfaceVariantActions
    } else {
        MiuixTheme.colorScheme.disabledOnSecondaryVariant
    }
    val displayValue = collapsedText ?: items.getOrNull(selectedIndex)

    BasicComponent(
        modifier = modifier,
        title = title,
        summary = summary,
        startAction = startAction,
        endActions = {
            Row(
                modifier = Modifier
                    .glassPopupAnchorValue(anchor)
                    .onGloballyPositioned { coordsHolder.coords = it },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!displayValue.isNullOrEmpty()) {
                    Text(
                        text = displayValue,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .weight(1f, fill = false),
                        color = actionColor,
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        textAlign = TextAlign.End,
                    )
                }
                DropdownArrowEndAction(actionColor = actionColor)
            }
        },
        insideMargin = insideMargin,
        onClick = {
            if (!isExpanded) {
                val bounds = coordsHolder.coords?.takeIf { it.isAttached }?.boundsInWindow()
                if (bounds != null) {
                    anchorBounds = bounds
                    isExpanded = true
                    showPopup.value = true
                    haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                }
            } else {
                isExpanded = false
            }
        },
        role = Role.DropdownList,
        holdDownState = isExpanded,
        enabled = isEnabled,
    )

    if (!showPopup.value) return

    val backdrop = LocalPageBackdrop.current
    MiuixPopupUtils.PopupLayout(
        visible = showPopup,
        enterTransition = EnterTransition.None,
        exitTransition = ExitTransition.None,
        enableWindowDim = false,
        enableBackHandler = false,
        renderInRootScaffold = true,
    ) {
        val show = isExpanded && isEnabled
        val bounds = anchorBounds ?: coordsHolder.coords?.takeIf { it.isAttached }?.boundsInWindow()
        if (show && bounds == null) return@PopupLayout
        Box(modifier = Modifier.fillMaxSize()) {
            GlassDropdownPopup(
                show = show,
                onDismissRequest = { isExpanded = false },
                anchorBounds = bounds ?: Rect.Zero,
                backdrop = backdrop,
                anchor = anchor,
            ) {
                items.forEachIndexed { index, text ->
                    val enabledItem = itemEnabled?.getOrNull(index) ?: true
                    val summaryItem = itemSummaries?.getOrNull(index)
                    GlassPopupItem(
                        text = text,
                        summary = summaryItem,
                        enabled = enabledItem,
                        selected = index == selectedIndex,
                        onClick = {
                            if (!enabledItem) return@GlassPopupItem
                            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                            isExpanded = false
                            onSelectedIndexChange(index)
                        },
                    )
                }
            }
        }
    }
}
