package com.wjljh.andbna.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.BotStore.logLevel
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelDropdown
import com.wjljh.andbna.ui.component.PanelTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference

/**
 * 日志类别（Python 侧统一成 `[时间] [bot] 类别 · 内容`）。
 *
 * 第 0 项「全部」只是界面上的筛选项，不是 token —— [logCategoryOf] 只认后六个。
 */
private val LOG_CATEGORIES = listOf("全部", "消息", "判定", "回复", "系统", "更新", "错误")
private val LOG_CATEGORY_TOKENS = listOf("消息", "判定", "回复", "系统", "更新", "错误")

/** 详细程度：下标 0 = 简洁（默认）/ 1 = 详细；落盘就是 simple / detail。 */
private val LOG_LEVEL_LABELS = listOf("简洁", "详细")
private val LOG_LEVEL_VALUES = listOf("simple", "detail")

/**
 * 从一行日志里取两字类别：`[时间] [bot] 类别 · 内容` → 「类别」。
 *
 * 「] 」用最后一次出现的位置（时间与 bot 各有一个方括号），「 · 」用第一个：
 * 取不到 / 长度不是 2 / 不在六类里 —— 一律返回 null（旧格式、Kotlin 侧写的行都走这条）。
 */
internal fun logCategoryOf(line: String): String? {
    val head = line.substringAfterLast("] ", "").substringBefore(" · ").trim()
    return head.takeIf { it in LOG_CATEGORY_TOKENS }
}

/**
 * 客户端筛选：0 = 全部原样返回；否则只留该类别。
 *
 * 解析不出类别的行在「全部」时照常显示，被筛时归入「系统」——
 * 这样「系统」不会因为旧行没类别就整段消失。
 */
internal fun filterLogs(raw: String, categoryIndex: Int): String {
    val want = LOG_CATEGORIES.getOrNull(categoryIndex) ?: "全部"
    if (want == "全部") return raw
    return raw.lineSequence()
        .filter { (logCategoryOf(it) ?: "系统") == want }
        .joinToString("\n")
}

/**
 * 日志二级页。
 *
 * 布局照 SukiSU「发送日志」那个弹窗来的：顶部两个下拉（详细程度 / 类别筛选），
 * 中间三行带图标的动作（保存 / 分享 / 刷新），底部一条整宽的返回按钮，再下面是日志正文。
 *
 * Python 侧同时写两份文件（local_bot.log 简洁 / local_bot.detail.log 详细）：
 * 详细程度决定**显示与导出哪一档**（切换立刻重读对应文件，无需重启）；
 * 类别筛选在**客户端**做：读到的原始日志按类别 token 过滤后再显示。
 */
@Composable
fun LogScreen(metrics: Metrics, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    // 落盘值现读一次，界面上跟着它走（下拉的选中项）
    var level by remember { mutableStateOf(ctx.logLevel) }
    var category by remember { mutableIntStateOf(0) }

    LaunchedEffect(tick, level) {
        text = withContext(Dispatchers.IO) { BotHost.logTail(400, level, ctx) }
    }

    val shown = remember(text, category) { filterLogs(text, category) }
    val levelIndex = LOG_LEVEL_VALUES.indexOf(level).coerceAtLeast(0)

    // 导出：走系统文件选择器，不申请存储权限；按当前档位读对应文件，再套当前类别筛选
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val curLevel = level
        val curLevelLabel = LOG_LEVEL_LABELS.getOrNull(LOG_LEVEL_VALUES.indexOf(curLevel)) ?: "简洁"
        val curCat = category
        val fallback = shown
        scope.launch {
            AppToast.show(try {
                val exportedLen = withContext(Dispatchers.IO) {
                    val raw = BotHost.readLogForExport(ctx, curLevel)
                    val content = if (raw != null) filterLogs(raw, curCat) else fallback
                    ctx.contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(content.toByteArray(Charsets.UTF_8))
                    }
                    content.length
                }
                "已导出${curLevelLabel}日志：${exportedLen} 字"
            } catch (e: Exception) {
                "导出没成：${e.message}，换个位置再存一次"
            })
        }
    }

    fun saveLog() {
        val prefix = if (level == "detail") "andbna_log_detail" else "andbna_log"
        exportLauncher.launch("${prefix}_${System.currentTimeMillis()}.txt")
    }

    fun shareLog() {
        // 分享走 Binder EXTRA_TEXT，按当前档位 + 类别筛好的内容发送，超出安全上限取末尾防 TransactionTooLargeException
        val body = shown.ifBlank { "日志还没内容" }.let { s ->
            if (s.length > 80_000) s.takeLast(80_000) else s
        }
        val it = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "AndbnA ${LOG_LEVEL_LABELS[levelIndex]}日志")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        val ok = runCatching { ctx.startActivity(Intent.createChooser(it, "分享日志")) }.isSuccess
        if (!ok) AppToast.show("没有可用的分享应用")
    }

    fun refresh() {
        tick++
    }

    /**
     * 切显示档位：简洁 → 读 local_bot.log；详细 → 读 local_bot.detail.log。
     * 改完 state 由 LaunchedEffect(tick, level) 立刻重读文件，无需重启。
     */
    fun pickLevel(index: Int) {
        val v = LOG_LEVEL_VALUES.getOrNull(index) ?: LOG_LEVEL_VALUES[0]
        level = v
        ctx.logLevel = v
        AppToast.show(
            if (v == "detail") "已切到详细日志" else "已切到简洁日志"
        )
        scope.launch(Dispatchers.IO) {
            runCatching { BotStore.writeLlmJson(ctx) }
        }
    }

    fun pickCategory(index: Int) {
        category = index.coerceIn(0, LOG_CATEGORIES.lastIndex)
        AppToast.show("只看 " + LOG_CATEGORIES[category])
    }

    Scaffold(
        containerColor = PanelColors.surface,
        topBar = {
            SmallTopAppBar(
                title = "日志",
                subtitle = "最近 400 行 · " + LOG_LEVEL_LABELS[levelIndex] + " · " + LOG_CATEGORIES[category],
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text(
                            "\u2039",
                            fontSize = 30.sp,
                            color = PanelColors.onBackground,
                        )
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()),
        ) {
            PageColumn(metrics) {
                LogBodyMiuix(
                    metrics = metrics,
                    levelIndex = levelIndex,
                    categoryIndex = category,
                    shown = shown,
                    onPickLevel = { pickLevel(it) },
                    onPickCategory = { pickCategory(it) },
                    onSave = { saveLog() },
                    onShare = { shareLog() },
                    onRefresh = { refresh() },
                )

                // 底部整宽按钮，和 SukiSU 弹窗里的「取消」一个形态
                TextButton(
                    text = "返回",
                    onClick = onBack,
                    colors = ButtonDefaults.textButtonColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** miuix 那一套 body：preference 行，两个下拉都是 PanelDropdown。 */
@Composable
private fun LogBodyMiuix(
    metrics: Metrics,
    levelIndex: Int,
    categoryIndex: Int,
    shown: String,
    onPickLevel: (Int) -> Unit,
    onPickCategory: (Int) -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onRefresh: () -> Unit,
) {
    val iconTint = PanelColors.onSurfaceVariantSummary

    // 筛选 + 动作原来是两张卡（每张只装几行 preference），并成一张：组与组之间一条细线。
    SectionCard(metrics, gap = 2.dp) {
        PanelDropdown(
            insideMargin = prefInside,
            title = "详细程度",
            summary = "双轨同时记录；简洁看白话，详细看完整技术信息",
            startAction = { RowIcon(Icons.Rounded.Speed, iconTint) },
            items = LOG_LEVEL_LABELS,
            selectedIndex = levelIndex,
            onSelectedIndexChange = onPickLevel,
        )
        PanelDropdown(
            insideMargin = prefInside,
            title = "类别筛选",
            summary = "只留一类，认不出的算「系统」",
            startAction = { RowIcon(Icons.Rounded.FilterList, iconTint) },
            items = LOG_CATEGORIES,
            selectedIndex = categoryIndex,
            onSelectedIndexChange = onPickCategory,
        )
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 2.dp),
            thickness = PanelTokens.Divider,
            color = PanelColors.dividerLine,
        )
        ArrowPreference(
            insideMargin = prefInside,
            title = "保存日志",
            summary = "存到指定位置",
            startAction = { RowIcon(Icons.Rounded.CheckCircle, iconTint) },
            onClick = onSave,
        )
        ArrowPreference(
            insideMargin = prefInside,
            title = "分享日志",
            summary = "转发给别的 App",
            startAction = { RowIcon(Icons.Rounded.Share, iconTint) },
            onClick = onShare,
        )
        ArrowPreference(
            insideMargin = prefInside,
            title = "刷新",
            summary = "重新读最新日志",
            startAction = { RowIcon(Icons.Rounded.Refresh, iconTint) },
            onClick = onRefresh,
        )
    }

    SectionCard(metrics, title = "内容") {
        LogText(shown)
    }
}

/** 日志正文：等宽小字；两套 body 共用同一份排版。 */
@Composable
private fun LogText(shown: String) {
    if (shown.isBlank()) {
        Text(
            "当前无日志",
            fontSize = 14.sp,
            color = PanelColors.onSurfaceVariantSummary,
        )
    } else {
        Text(
            shown,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = PanelColors.onSurfaceVariantSummary,
        )
    }
}
