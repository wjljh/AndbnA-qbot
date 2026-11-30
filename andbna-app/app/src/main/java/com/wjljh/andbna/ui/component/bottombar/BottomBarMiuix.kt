package com.wjljh.andbna.ui.component.bottombar

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wjljh.andbna.R
import com.wjljh.andbna.ui.LocalMainPagerState
import com.wjljh.andbna.ui.theme.LocalEnableFloatingBottomBar
import com.wjljh.andbna.ui.theme.LocalEnableFloatingBottomBarBlur
import com.wjljh.andbna.ui.util.BlurredBar
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BottomBarMiuix(
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop?,
    modifier: Modifier,
) {
    val mainState = LocalMainPagerState.current
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    // 毛玻璃是重效果：只在系统支持（API 33+）且用户自己开着时才用
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    BottomBarContent(
        floating = enableFloatingBottomBar,
        blurBackdrop = blurBackdrop,
        // backdrop 只在这一支下有意义：关模糊 / 不支持就传 null，绝不自己建 backdrop
        backdrop = backdrop.takeIf { enableFloatingBottomBarBlur },
        selectedIndex = mainState.selectedPage,
        onSelect = { mainState.animateToPage(it) },
        modifier = modifier,
    )
}

/**
 * 底栏本体（两条支路）：贴边普通栏 / 悬浮玻璃胶囊。
 *
 * 抽出来是为了给「主题设置 → 界面缩略图」复用同一份排版（缩略图里传假 selectedIndex
 * 与空 onSelect，不碰 pager、不碰 backdrop），页面调用方行为一字未改。
 */
@Composable
internal fun BottomBarContent(
    floating: Boolean,
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop?,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!floating) {
        val items = BottomBarDestination.entries.map { destination ->
            NavigationItem(
                label = stringResource(destination.label),
                icon = destination.icon,
            )
        }
        BlurredBar(blurBackdrop) {
            NavigationBar(
                modifier = modifier,
                color = if (blurBackdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface,
                content = {
                    items.forEachIndexed { index, item ->
                        NavigationBarItem(
                            modifier = Modifier.weight(1f),
                            icon = item.icon,
                            label = item.label,
                            selected = selectedIndex == index,
                            onClick = { onSelect(index) }
                        )
                    }
                }
            )
        }
    } else {
        // 库 0.9.5-rc02 的 GlassNavigationBar（docs/components/glass/glassnavigationbar.md）。
        // 点按与拖拽能共存的原因在库的结构里：四个 tab 只有 semantics(onClick) + focusable，
        // 没有任何 clickable/pointerInput 子节点去消费 down/move；整条胶囊在 glassPanel 那一层
        // 挂一个 pointerInput（awaitFirstDown(requireUnconsumed = false) → 跟手拖动 → 抬手
        // onSelect(indexAt)）。同一个手势循环既负责点按也负责拖拽，不存在两套手势抢事件。
        // backdrop == null（用户关了模糊 / 设备无 runtime shader / 缩略图里就是 null）时库自己回落成
        // surfaceContainer 不透明胶囊，不空白也不崩；渐显隐与描边仍由库默认值负责。
        GlassNavigationBar(
            items = BottomBarDestination.entries.map { destination ->
                GlassNavigationItem(
                    icon = destination.icon,
                    label = stringResource(destination.label),
                )
            },
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            // 已经在外层判过「模糊开关 + API33」，这里直接给结果
            backdrop = backdrop,
            // 底下的导航条 inset 交给库的 defaultWindowInsetsPadding（默认 true）处理。
            // 左右各 24dp 对齐 HyperExtreme（MaskSwapScreen.kt:427-430 同一支库、同一组默认
            // 高度 54dp / 圆角，只有这一处横向边距不同）：原来 12dp 时胶囊贴着屏幕两侧，
            // 用户反馈「偏宽」。高度仍由 App.kt 的 onSizeChanged 实测，页面底部留白不受影响。
            modifier = modifier.padding(horizontal = 24.dp),
        )
    }
}

enum class BottomBarDestination(
    @get:StringRes val label: Int,
    val icon: ImageVector,
) {
    Status(R.string.nav_status, Icons.Rounded.Dashboard),
    Memory(R.string.nav_memory, Icons.Rounded.Psychology),
    Bot(R.string.nav_bot, Icons.Rounded.SmartToy),
    Setting(R.string.nav_settings, Icons.Rounded.Settings)
}
