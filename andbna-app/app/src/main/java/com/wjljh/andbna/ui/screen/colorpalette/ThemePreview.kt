package com.wjljh.andbna.ui.screen.colorpalette

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import com.wjljh.andbna.ui.PanelColors
import com.wjljh.andbna.ui.StatusHeroCard
import com.wjljh.andbna.ui.component.PanelGroupCard
import com.wjljh.andbna.ui.component.PanelInfoRow
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelStatCard
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.bottombar.BottomBarContent
import com.wjljh.andbna.ui.design.StatusTone
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.More
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

/*
 * 主题设置页顶部的「界面缩略图」。
 *
 * 不是手绘示意块：整张卡就是**主界面本体**的等比缩小版 —— 真组件、真排版、真色板。
 *   · 外层：0.4 屏宽 + 屏比 + 20dp 圆角 + 1dp 描边，负责「缩略图」这个壳
 *   · 内层：把 LocalDensity 乘上「卡片宽 / 屏宽」这个比值。里面的 dp/sp 仍按真机
 *     1:1 排（394dp 宽的窗口），换算成像素时自动缩到卡片大小 —— 于是排出来的就是
 *     主界面本身，而不是照着它画的方块图。（不用 graphicsLayer：那层的裁剪在本机
 *     会把内容锁进左上角一小块，实测过；改密度没有 transform，也没有超大离屏层。）
 *
 * 复用的真实组件（同一份代码，不是重画）：
 *   · TopAppBar（App.kt 那一支：大标题 + More 按钮）
 *   · StatusHeroCard（ui/StatusPage.kt 的 hero 卡，传假数据 + 空 onClick）
 *   · PanelStatCard ×2（数字 5 / 13）
 *   · PanelGroupCard + PanelPillRow + 启动 / 停止按钮（主界面紧跟数字卡的那张卡）
 *   · BottomBarContent（ui/component/bottombar/BottomBarMiuix.kt 的两条支路：
 *     悬浮玻璃胶囊 / 贴边普通栏，靠 enableFloatingBottomBar 切换）
 *
 * 不触网、不碰 ViewModel / 真实 pager / suspend：所有回调都是空 lambda，
 * backdrop 传 null（关掉真毛玻璃，库自己回落成不透明胶囊；本机 AGSL 路径一次都不走）。
 * 颜色全部来自活色板（MiuixTheme / PanelColors），不给任何一个写死的色值。
 * 缩小后的 dp 会让 inset 放大 2.7 倍，所以缩略图里把系统栏 inset 吃掉（见 consumeWindowInsets）。
 */

@Composable
internal fun ThemePreviewCardMiuix(enableFloatingBottomBar: Boolean) {
    val configuration = LocalConfiguration.current
    val screenW = configuration.screenWidthDp.takeIf { it > 0 } ?: 412
    val screenH = configuration.screenHeightDp.takeIf { it > 0 } ?: 900
    // 屏比异常时兜底成常见竖屏比例，保证永远是竖屏缩略图而不是横条。
    val screenRatio = (screenW.toFloat() / screenH.toFloat()).coerceIn(0.3f, 0.75f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth(0.4f)
                .aspectRatio(screenRatio)
                .clip(RoundedCornerShape(20.dp))
                .background(PanelColors.pageBackground)
                .border(1.dp, colorScheme.outline, RoundedCornerShape(20.dp)),
        ) {
            // 卡片宽 / 屏宽 = 缩放比：density 乘它，里面的 dp 尺寸就整体缩到卡片上。
            val base = LocalDensity.current
            val scale = (maxWidth.value / screenW.toFloat()).coerceIn(0.1f, 1f)
            CompositionLocalProvider(
                LocalDensity provides Density(base.density * scale, base.fontScale),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .consumeWindowInsets(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout),
                        ),
                ) {
                    MainPageBody(floatingBottomBar = enableFloatingBottomBar)
                }
            }
        }
    }
}

/** 主界面本体：顶栏 + 页面内容 + 底栏，全部按真机 1:1 排（外层密度负责缩小）。 */
@Composable
private fun MainPageBody(floatingBottomBar: Boolean) {
    val appBarScroll = MiuixScrollBehavior()
    Column(modifier = Modifier.fillMaxSize()) {
        // 顶栏与主界面同一支（App.kt 的普通 TopAppBar 支路）：大标题 = 当前页名
        TopAppBar(
            title = "AndbnA-状态",
            color = PanelColors.pageBackground,
            largeTitle = "AndbnA-状态",
            subtitle = "",
            scrollBehavior = appBarScroll,
            actions = {
                IconButton(onClick = {}) {
                    Icon(imageVector = MiuixIcons.More, contentDescription = null)
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(
                    start = PanelTokens.PageHorizontal,
                    end = PanelTokens.PageHorizontal,
                    top = PanelTokens.PageTop,
                ),
            verticalArrangement = Arrangement.spacedBy(PanelTokens.CardSpacing),
        ) {
            // hero：真实卡片，假数据（运行中 / 已运行 xx / 内置 / 一行用量）
            StatusHeroCard(
                title = "运行中",
                subtitle = "已运行 2 小时 13 分",
                modeLabel = "内置",
                costCandidates = listOf("今日 128 次 · 26.4 万 tokens · ¥1.86"),
                tone = StatusTone.Ok,
                onClick = {},
            )
            // 双数字卡：真实卡片，数字固定 5 / 13，不可点
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PanelTokens.StatGap),
            ) {
                PanelStatCard(
                    number = "5",
                    label = "启用 bot",
                    modifier = Modifier.weight(1f),
                    onClick = null,
                )
                PanelStatCard(
                    number = "13",
                    label = "条记忆",
                    modifier = Modifier.weight(1f),
                    onClick = null,
                )
            }
            // 控制卡：主界面紧跟数字卡的那张「启动 / 停止」（运行中 = 启动灰、停止可用）
            PanelGroupCard {
                PanelPillRow {
                    PanelPrimaryButton(
                        text = "启动",
                        modifier = Modifier.weight(1f),
                        enabled = false,
                        onClick = {},
                    )
                    PanelSecondaryButton(
                        text = "停止",
                        modifier = Modifier.weight(1f),
                        enabled = true,
                        onClick = {},
                    )
                }
            }
            // 再往下两行主界面真有的信息卡（资源占用那张会去读 /proc，缩略图不碰，
            // 所以从「自动拉回」接上）：同一个 PanelGroupCard + PanelInfoRow，字是真页面上的字
            PanelGroupCard {
                PanelInfoRow(
                    icon = Icons.Filled.Refresh,
                    title = "自动拉回",
                    value = "已启用 · 上次 21:33:47",
                    last = true,
                )
            }
            PanelGroupCard {
                PanelInfoRow(
                    icon = Icons.Filled.Folder,
                    title = "数据目录",
                    value = "/data/user/0/com.wjljh.andbna.qbot/files/localbot",
                    last = true,
                )
            }
        }
        // 底栏：BottomBarMiuix 本体的两条支路，悬浮开关一拨就换形态
        BottomBarContent(
            floating = floatingBottomBar,
            blurBackdrop = null,
            backdrop = null,
            selectedIndex = 0,
            onSelect = {},
        )
    }
}
