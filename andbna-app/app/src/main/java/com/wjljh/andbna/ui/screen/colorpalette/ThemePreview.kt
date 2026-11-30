package com.wjljh.andbna.ui.screen.colorpalette

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.wjljh.andbna.ui.PanelColors
import com.wjljh.andbna.ui.StatusHeroCard
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.bottombar.BottomBarContent
import com.wjljh.andbna.ui.component.cardOutline
import com.wjljh.andbna.ui.design.StatusTone
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/*
 * 主题设置页顶部的「界面缩略图」——主界面的**骨架**（这一版只留轮廓，不写字）。
 *
 * 画法：整张卡就是主界面本体按屏宽的等比缩小版。缩小不是靠 graphicsLayer（那层在本机
 * 会把内容裁进左上角一小块，实测过），而是把 LocalDensity 乘上「卡片宽 / 屏宽」：
 * 里面所有 dp/sp 仍按真机 1:1 排（394dp 宽的窗口），换算成像素时自动落到 0.4 屏宽。
 *
 * 留下的三样字：顶栏大标题「AndbnA-状态」、hero 卡里的状态标题「运行中」、hero 的 ✔。
 * 其余全是形状，不写一个字：
 *   · hero 卡 = 真 StatusHeroCard（大圆角 + 状态色底 + 右下 ✔ + 左侧那颗没字的模式胶囊）
 *   · 数字卡 ×2 = 真 Card 的空卡壳（同一套 cardOutline / CardRadius / StatCardHeight）
 *   · 按钮行 = 真 Button 的空壳（同一套 ButtonCornerRadius / ButtonHeight / secondaryContainer）
 *   · 底栏 = 真 BottomBarContent（悬浮玻璃胶囊 / 贴边普通栏两条支路）
 *
 * 不触网、不碰 ViewModel / pager / suspend：回调全是空 lambda，backdrop 传 null
 * （不建真毛玻璃，AGSL 一次都不走）。颜色全部来自活色板，没有写死的色值。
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
            val base = LocalDensity.current
            val scale = (maxWidth.value / screenW.toFloat()).coerceIn(0.1f, 1f)
            CompositionLocalProvider(
                LocalDensity provides Density(base.density * scale, base.fontScale),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        // inset 是像素量，缩小后会放大 2.7 倍：缩略图里把系统栏吃掉
                        .consumeWindowInsets(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout),
                        ),
                ) {
                    MainPageSkeleton(floatingBottomBar = enableFloatingBottomBar)
                }
            }
        }
    }
}

/** 主界面骨架：顶栏 + hero + 两块空卡 + 一条按钮条 + 底栏（细节一律不写）。 */
@Composable
private fun MainPageSkeleton(floatingBottomBar: Boolean) {
    val appBarScroll = MiuixScrollBehavior()
    Column(modifier = Modifier.fillMaxSize()) {
        // 顶栏只留标题：不传 actions，右上角就没有那颗「三个点」
        TopAppBar(
            title = "AndbnA-状态",
            color = PanelColors.pageBackground,
            largeTitle = "AndbnA-状态",
            subtitle = "",
            scrollBehavior = appBarScroll,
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
            // hero：真卡片，只留「没字的空间胶囊 + 状态标题 + ✔」，副标题与用量行都不传。
            // modeLabel 给零宽空格：PanelModePill 对空白串会整颗不画，给零宽字符就只留胶囊外形。
            StatusHeroCard(
                title = "运行中",
                subtitle = "",
                modeLabel = "\u200B",
                costCandidates = emptyList(),
                tone = StatusTone.Ok,
                onClick = {},
            )
            // 两张数字卡：真卡的卡壳，不写数字也不写标签
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PanelTokens.StatGap),
            ) {
                repeat(2) {
                    Card(
                        modifier = Modifier
                            .weight(1f)
                            .height(PanelTokens.StatCardHeight)
                            .cardOutline(PanelTokens.CardRadius),
                        cornerRadius = PanelTokens.CardRadius,
                        insideMargin = PaddingValues(0.dp),
                        pressFeedbackType = PressFeedbackType.None,
                        showIndication = false,
                        onClick = null,
                    ) {}
                }
            }
            // 按钮行：真 Button 的空壳，形状/高度/底色与主界面的胶囊按钮同一套
            Button(
                onClick = {},
                // 浅色下 secondaryContainer 和页面底几乎同色（实测 240 / 239），补一圈卡描边
                // 才看得见这条按钮条；深色下 cardOutline 本身是透明，观感不变
                modifier = Modifier
                    .fillMaxWidth()
                    .cardOutline(PanelTokens.ButtonCornerRadius),
                cornerRadius = PanelTokens.ButtonCornerRadius,
                minHeight = PanelTokens.ButtonHeight,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                colors = ButtonDefaults.buttonColors(
                    color = PanelColors.secondaryContainer,
                    contentColor = PanelColors.secondaryContainer,
                ),
            ) {}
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
