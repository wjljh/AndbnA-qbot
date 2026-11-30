package com.wjljh.andbna.ui.screen.colorpalette

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.R
import com.wjljh.andbna.ui.component.cardOutline
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

/*
 * 主题设置页顶部的「迷你 App 预览」。
 *
 * 它是一张照着真页面画的示意图：迷你顶栏 → 主色横幅 + 两行列表 → 迷你底栏。
 * 三件事必须如实反映用户此刻的配置，否则这张卡就是骗人的：
 *   · 悬浮底栏  —— 开：内缩的胶囊，离屏幕底边留缝；关：满宽直角底栏，只圆上两角
 *   · 模糊      —— 开：半透明 + 斜向渐变模拟毛玻璃；关：纯色
 *   · 液态玻璃  —— 开：胶囊外沿一圈渐变高光描边；关：实心胶囊
 * 深浅色 / 莫奈 / 主题色 / 调色风格不在这里判断：颜色全部取活色板
 * MiuixTheme.colorScheme，主题一换这张卡跟着换。
 *
 * 刻意不起任何 AGSL / RenderEffect shader（Modifier.blur、graphicsLayer 的 renderEffect、
 * miuix 的 glass/blur 组件一个都不用）——本机 kVogel 编译 runtime shader 会失败闪退，
 * 「模糊」一律用半透明底色 + 渐变 + 一道高光近似，观感够用且不会崩。
 */

@Composable
internal fun ThemePreviewCardMiuix(
    enableFloatingBottomBar: Boolean,
    enableBlur: Boolean,
    enableLiquidGlass: Boolean,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .cardOutline(20.dp),
        cornerRadius = 20.dp,
        // 内容自己排到边：迷你底栏要贴屏幕底边，才能和「悬浮胶囊」拉开差别。
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(200.dp)
                .clip(RoundedCornerShape(20.dp))
                // 手机屏底色：深浅色一改，整张卡立刻换底
                .background(colorScheme.surface),
        ) {
            MiniTopBar(blurred = enableBlur)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Spacer(modifier = Modifier.height(4.dp))
                MiniBanner()
                MiniListRow(trailing = { MiniChevron() })
                MiniListRow(trailing = { MiniSwitch(on = enableBlur) })
            }

            MiniBottomBar(
                floating = enableFloatingBottomBar,
                blurred = enableBlur,
                glass = enableLiquidGlass,
            )
        }
    }
}

/* ------------------------------- 迷你顶栏 ------------------------------- */

@Composable
private fun MiniTopBar(blurred: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp)
            .background(barBrush(blurred = blurred, floating = false))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 标题条
        Bar(width = 46.dp, height = 6.dp, color = colorScheme.onSurface.copy(alpha = 0.6f))
        Spacer(modifier = Modifier.weight(1f))
        // 右侧圆点：一个是强调色（跟着主题色走），一个是普通前景
        Dot(diameter = 7.dp, color = colorScheme.primary)
        Dot(diameter = 7.dp, color = colorScheme.onSurface.copy(alpha = 0.25f))
    }
}

/* ------------------------------ 主色横幅 ------------------------------- */

@Composable
private fun MiniBanner() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colorScheme.primary)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(id = R.string.app_name),
            fontSize = 12.sp,
            color = colorScheme.onPrimary,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.weight(1f))
        Dot(diameter = 12.dp, color = colorScheme.onPrimary.copy(alpha = 0.9f))
    }
}

/* ------------------------------ 列表行 -------------------------------- */

@Composable
private fun MiniListRow(trailing: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colorScheme.surfaceContainerHigh)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(colorScheme.primary.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Dot(diameter = 7.dp, color = colorScheme.primary)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Bar(width = 44.dp, height = 5.dp, color = colorScheme.onSurfaceContainerHigh.copy(alpha = 0.75f))
            Bar(width = 26.dp, height = 4.dp, color = colorScheme.onSurfaceContainerHigh.copy(alpha = 0.35f))
        }
        trailing()
    }
}

/* ------------------------------ 迷你底栏 ------------------------------- */

@Composable
private fun MiniBottomBar(floating: Boolean, blurred: Boolean, glass: Boolean) {
    // 悬浮：内缩 + 四面圆角的胶囊，离屏幕底边还有一段距离；
    // 贴边：满宽、只圆上两角，直接坐在屏幕底边上。
    val shape = if (floating) RoundedCornerShape(50) else RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (floating) 14.dp else 0.dp,
                end = if (floating) 14.dp else 0.dp,
                top = if (floating) 8.dp else 0.dp,
                bottom = if (floating) 10.dp else 0.dp,
            )
            .height(if (floating) 34.dp else 30.dp)
            .clip(shape)
            .background(barBrush(blurred = blurred, floating = floating))
            .then(
                if (glass && floating) {
                    // 液态玻璃：外沿一圈上亮下暗的渐变描边当高光（纯画，不起 shader）
                    Modifier.border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            listOf(
                                colorScheme.onSurface.copy(alpha = 0.38f),
                                colorScheme.onSurface.copy(alpha = 0.04f),
                            )
                        ),
                        shape = shape,
                    )
                } else {
                    Modifier
                }
            )
            .padding(horizontal = if (floating) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(4) { index ->
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Dot(
                    diameter = if (index == 0) 14.dp else 12.dp,
                    color = if (index == 0) colorScheme.primary
                    else colorScheme.onSurface.copy(alpha = 0.35f),
                )
            }
        }
    }
}

/* ------------------------------- 小零件 -------------------------------- */

/**
 * 顶栏 / 底栏的底：模糊开 = 半透明 + 斜向渐变（近似毛玻璃），关 = 纯色。
 * 悬浮胶囊用抬一层的容器色，贴边底栏用屏幕容器色，和真机的层级关系一致。
 */
@Composable
private fun barBrush(blurred: Boolean, floating: Boolean): Brush {
    val base = if (floating) colorScheme.surfaceContainerHighest else colorScheme.surfaceContainer
    if (!blurred) return SolidColor(base)
    return Brush.linearGradient(
        listOf(
            base.copy(alpha = 0.78f),
            colorScheme.surfaceContainerHigh.copy(alpha = 0.62f),
        )
    )
}

/** 一小截圆角「文字条」。 */
@Composable
private fun Bar(width: Dp, height: Dp, color: Color) {
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(height / 2))
            .background(color)
    )
}

@Composable
private fun Dot(diameter: Dp, color: Color) {
    Box(
        modifier = Modifier
            .size(diameter)
            .clip(CircleShape)
            .background(color)
    )
}

/** 只画形状的开关（纯预览，不接交互），开合跟着「模糊」开关走。 */
@Composable
private fun MiniSwitch(on: Boolean) {
    Box(
        modifier = Modifier
            .size(width = 28.dp, height = 17.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(
                if (on) colorScheme.primary
                else colorScheme.onSurfaceContainerHigh.copy(alpha = 0.18f)
            )
            .padding(2.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .size(13.dp)
                .clip(CircleShape)
                .background(if (on) colorScheme.onPrimary else colorScheme.surfaceContainerHighest)
        )
    }
}

@Composable
private fun MiniChevron() {
    Box(
        modifier = Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(colorScheme.outline.copy(alpha = 0.6f))
    )
}
