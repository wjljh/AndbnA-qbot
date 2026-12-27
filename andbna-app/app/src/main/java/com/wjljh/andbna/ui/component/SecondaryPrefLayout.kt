package com.wjljh.andbna.ui.component

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.ui.Metrics
import com.wjljh.andbna.ui.PanelColors
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.material.isRenderEffectSupported
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 二级设置页统一的 miuix 0.9.5-rc02 Preference 视觉令牌与共用骨架。
 *
 * 供「群管理」「群配置」「模型配置」以及后续迁移的二级页面共用，保证：
 *  · 页面骨架：miuix [Scaffold] + 可折叠 [TopAppBar]（细线 [MiuixIcons.Back]）+ 统一页边距与分区间距
 *  · 分组标题：miuix [SmallTitle]（统一字号 / 色 / 与卡片内容 16dp 左对齐）
 *  · 分组卡片：miuix [Card]（圆角 16dp、卡内边距归零、浅色描边走 [cardOutline]）
 *  · 行组件：全部基于 miuix Preference / [BasicComponent]（[PrefSwitchRow] / [PrefDropdownRow] /
 *    [PrefArrowRow] / [PrefBasicRow]），行高、主副标题基线与右侧控件（开关/下拉/箭头）完全对齐
 *  · 分割线：[PrefDivider] 统一 0.5dp + 左右 16dp 缩进，与行内容齐平
 */
object PrefTokens {
    /** 行与卡片内表单块的左右内边距：与 miuix [BasicComponentDefaults.InsideMargin] 一致。 */
    val RowPaddingH: Dp = 16.dp

    /** Preference 行上下内边距：紧凑且保证单行 ≥52dp 触控高。 */
    val RowPaddingV: Dp = 14.dp

    /** 所有 Preference 行共用的内边距（左/右 16dp、上/下 14dp）。 */
    val RowInside: PaddingValues = PaddingValues(horizontal = RowPaddingH, vertical = RowPaddingV)

    /** 卡片内非 Preference 表单区（输入框 / 胶囊按钮等）的内边距。 */
    val ContentPadding: PaddingValues = PaddingValues(horizontal = RowPaddingH, vertical = 12.dp)

    /** 表单区内部元素默认间距。 */
    val ContentGap: Dp = 10.dp

    /** 分组标题（[SmallTitle]）距上方卡片的呼吸距与距下方卡片的贴合距。 */
    val TitleTopGap: Dp = 4.dp
    val TitleBottomGap: Dp = 8.dp

    /** 行首图标尺寸与图标到文字的间距。 */
    val IconSize: Dp = 22.dp
    val IconEndGap: Dp = 10.dp

    /** 滚动列表底部安全留白。 */
    val PageBottomPadding: Dp = 24.dp
}

/**
 * 二级页共用外壳：miuix [Scaffold] + [TopAppBar]（带 [MiuixScrollBehavior] 折叠）+ 居中限宽滚动列。
 *
 * 底色与顶栏底色一律走 [PanelColors.pageBackground]：深色下仍是主题 surface，浅色下比白卡暗一档
 * 且顶栏与内容区零接缝。
 */
@Composable
fun SecondaryPrefScaffold(
    metrics: Metrics,
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    enableBlur: Boolean = false,
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val scrollState = rememberScrollState()
    val pageBg = PanelColors.pageBackground
    val backdrop = if (enableBlur && isRenderEffectSupported()) {
        rememberLayerBackdrop {
            drawRect(pageBg)
            drawContent()
        }
    } else {
        null
    }
    val barColor = if (backdrop != null) Color.Transparent else pageBg
    Scaffold(
        containerColor = pageBg,
        topBar = {
            Box(
                modifier = if (backdrop != null) {
                    Modifier.textureBlur(
                        backdrop = backdrop,
                        shape = RectangleShape,
                        blurRadius = 25f,
                        colors = BlurColors(
                            blendColors = listOf(
                                BlendColorEntry(color = pageBg.copy(alpha = 0.87f)),
                            ),
                        ),
                    )
                } else {
                    Modifier
                },
            ) {
                TopAppBar(
                    color = barColor,
                    title = title,
                    largeTitle = title,
                    subtitle = subtitle.orEmpty(),
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = MiuixIcons.Back,
                                contentDescription = "返回",
                                tint = PanelColors.onBackground,
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { pad ->
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (backdrop != null) Modifier.layerBackdrop(backdrop)
                        else Modifier.padding(pad)
                    )
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .verticalScroll(scrollState),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .then(
                            if (metrics.contentMax == Dp.Unspecified) Modifier
                            else Modifier.widthIn(max = metrics.contentMax)
                        )
                        .fillMaxWidth()
                        .padding(
                            start = PanelTokens.PageHorizontal,
                            end = PanelTokens.PageHorizontal,
                            top = PanelTokens.PageTop + if (backdrop != null) pad.calculateTopPadding() else 0.dp,
                            bottom = PrefTokens.PageBottomPadding + if (backdrop != null) pad.calculateBottomPadding() else 0.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(PanelTokens.CardSpacing),
                    content = content,
                )
            }
            if (overlay != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad),
                    content = overlay,
                )
            }
        }
    }
}

/**
 * 分组区块：可选 miuix [SmallTitle] + miuix [Card]（圆角 16dp、卡内边距 0dp）。
 *
 * 卡片自身不留内边距，由内部 [PrefSwitchRow] / [PrefDropdownRow] / [PrefArrowRow] /
 * [PrefCardContent] 统一提供 16dp 横向对齐，按下反馈因此可以通栏铺满圆角卡边。
 */
@Composable
fun PrefSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null) {
            SmallTitle(
                text = title,
                textColor = PanelColors.onSurfaceVariantSummary,
                insideMargin = PaddingValues(
                    start = PrefTokens.RowPaddingH,
                    end = PrefTokens.RowPaddingH,
                    top = PrefTokens.TitleTopGap,
                    bottom = PrefTokens.TitleBottomGap,
                ),
            )
        }
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .cardOutline(PanelTokens.CardRadius),
            cornerRadius = PanelTokens.CardRadius,
            insideMargin = PaddingValues(0.dp),
            content = content,
        )
    }
}

/** Preference 行首图标（统一 22dp + 右距 10dp + 次级语义色）。 */
@Composable
fun PrefRowIcon(
    icon: ImageVector,
    tint: Color = PanelColors.onSurfaceVariantSummary,
) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier
            .padding(end = PrefTokens.IconEndGap)
            .size(PrefTokens.IconSize),
    )
}

/** 开关行：miuix 原生 [SwitchPreference]，右对齐开关 + 整行可点。 */
@Composable
fun PrefSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    SwitchPreference(
        title = title,
        summary = summary,
        summaryColor = BasicComponentDefaults.summaryColor(color = PanelColors.onSurfaceVariantSummary),
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier,
        insideMargin = PrefTokens.RowInside,
        startAction = icon?.let { { PrefRowIcon(it) } },
    )
}

/** 箭头入口行：miuix 原生 [ArrowPreference]，右对齐箭头 + 通栏按压反馈。 */
@Composable
fun PrefArrowRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    endActions: @Composable RowScope.() -> Unit = {},
    holdDownState: Boolean = false,
    bottomAction: (@Composable () -> Unit)? = null,
) {
    ArrowPreference(
        title = title,
        summary = summary,
        summaryColor = BasicComponentDefaults.summaryColor(color = PanelColors.onSurfaceVariantSummary),
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        insideMargin = PrefTokens.RowInside,
        startAction = icon?.let { { PrefRowIcon(it) } },
        endActions = endActions,
        holdDownState = holdDownState,
        bottomAction = bottomAction,
    )
}

/** 下拉选择行：复用 [PanelDropdown]（miuix 玻璃下拉），与开关/箭头同内边距同右对齐；支持 [collapsedText] 覆盖折叠态文本。 */
@Composable
fun PrefDropdownRow(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    onSelectedIndexChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    collapsedText: String? = null,
    itemEnabled: List<Boolean>? = null,
    itemSummaries: List<String?>? = null,
) {
    PanelDropdown(
        title = title,
        summary = summary,
        items = items,
        selectedIndex = selectedIndex,
        onSelectedIndexChange = onSelectedIndexChange,
        enabled = enabled,
        modifier = modifier,
        insideMargin = PrefTokens.RowInside,
        startAction = icon?.let { { PrefRowIcon(it) } },
        collapsedText = collapsedText,
        itemEnabled = itemEnabled,
        itemSummaries = itemSummaries,
    )
}

/** 只读/通用信息行：miuix 原生 [BasicComponent]，与其它 Preference 行同高同基线。 */
@Composable
fun PrefBasicRow(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    endText: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    endActions: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val resolvedEnd: @Composable RowScope.() -> Unit = endActions ?: if (endText != null) {
        {
            Text(
                text = endText,
                fontSize = 14.sp,
                color = PanelColors.onSurfaceVariantSummary,
            )
        }
    } else {
        {}
    }
    BasicComponent(
        title = title,
        summary = summary,
        summaryColor = BasicComponentDefaults.summaryColor(color = PanelColors.onSurfaceVariantSummary),
        enabled = enabled,
        modifier = modifier,
        insideMargin = PrefTokens.RowInside,
        startAction = icon?.let { { PrefRowIcon(it) } },
        endActions = resolvedEnd,
        onClick = onClick,
    )
}

/** 单选行：基于 miuix 原生 [BasicComponent]，同高同内边距、右对齐单选圆点 + 选中态淡色底。 */
@Composable
fun PrefChoiceRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
) {
    val rowBg by animateColorAsState(
        targetValue = if (selected) PanelColors.secondaryContainer else Color.Transparent,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "prefChoiceRowBg",
    )
    val dotFill by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (selected) 10 else 150,
            easing = FastOutSlowInEasing,
        ),
        label = "prefChoiceRowDot",
    )
    BasicComponent(
        title = title,
        summary = summary,
        summaryColor = BasicComponentDefaults.summaryColor(color = PanelColors.onSurfaceVariantSummary),
        enabled = enabled,
        modifier = modifier.background(rowBg),
        insideMargin = PrefTokens.RowInside,
        endActions = {
            Box(Modifier.size(PanelTokens.RadioDotSize)) {
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = 1f - dotFill }
                        .border(PanelTokens.RadioDotStroke, PanelColors.outline, CircleShape),
                )
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = dotFill }
                        .clip(CircleShape)
                        .background(PanelColors.primary),
                )
            }
        },
        onClick = onClick,
    )
}

/** 卡片内子区分割线：统一 0.5dp + 左右 16dp 缩进（与行内容左右齐平）。 */
@Composable
fun PrefDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = PrefTokens.RowPaddingH,
    endIndent: Dp = PrefTokens.RowPaddingH,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = endIndent),
        thickness = PanelTokens.Divider,
        color = PanelColors.dividerLine,
    )
}

/** 卡片内表单/动作内容块：统一 16dp 横向边距、12dp 上下边距，与 Preference 行左/右齐平。 */
@Composable
fun PrefCardContent(
    modifier: Modifier = Modifier,
    gap: Dp = PrefTokens.ContentGap,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(PrefTokens.ContentPadding),
        verticalArrangement = Arrangement.spacedBy(gap),
        content = content,
    )
}

/** 卡片内补充说明：13sp，与行文字 16dp 左右对齐。 */
@Composable
fun PrefNote(
    text: String,
    color: Color = PanelColors.onSurfaceVariantSummary,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        fontSize = PanelTokens.SummarySize,
        color = color,
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = PrefTokens.RowPaddingH,
                end = PrefTokens.RowPaddingH,
                bottom = 12.dp,
            ),
    )
}

/** 卡片外的页脚说明：13sp，与卡片内文字 16dp 左对齐。 */
@Composable
fun PrefFooterHint(
    text: String,
    color: Color = PanelColors.onSurfaceVariantSummary,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        fontSize = PanelTokens.SummarySize,
        color = color,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PrefTokens.RowPaddingH),
    )
}
