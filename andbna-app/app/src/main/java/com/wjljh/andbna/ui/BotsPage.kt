package com.wjljh.andbna.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotService
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.HttpApiConfig
import com.wjljh.andbna.local.LocalBot
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelDangerSolidButton
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import com.wjljh.andbna.ui.component.PanelIconPillButton
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelScreen
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Undo

/**
 * Bot 管理（第 3 页）。
 *
 * 卡片语言照 SukiSU ModuleMiuix.kt:783-1075（每 bot 一张 16dp 圆角卡、标题 17sp(550)、
 * 右上角 Switch、0.5dp 细线、底部 35dp 胶囊动作行，按压 Tilt 无水波）。
 *
 * 业务逻辑（BotStore / BotHost / BotService）一行没改。
 */
@Composable
fun BotsPage(
    metrics: Metrics,
    visible: Boolean,
    bottomInset: Dp = 0.dp,
    revision: Int = 0,
    onOpenTasks: (String) -> Unit = {},
    onOpenBotEdit: (String) -> Unit = {},
    onOpenBotAdd: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    // 首帧不读盘：bots 从空表起步，真读文件在下面的 LaunchedEffect 里走 IO 线程。
    // （原来是 remember { mutableStateOf(BotStore.load(ctx)) }：切页那一帧同步读 localbots.json
    //   + 解密 + 解析 JSON，全压在组合期，实测 p99 直接上百毫秒。）
    var bots by remember { mutableStateOf<List<LocalBot>>(emptyList()) }
    var httpApis by remember { mutableStateOf<List<HttpApiConfig>>(emptyList()) }
    // 第一次装完之前显示骨架行，别闪一下「还没有配置 bot」
    var loading by remember { mutableStateOf(true) }
    // 运行状态：Python 快照原文进 state，解析结果按原文缓存（原文没变就不解析、不重组）
    val snapshotRaw = remember { mutableStateOf("[]") }
    val runtime by remember { derivedStateOf { parseRuntime(snapshotRaw.value) } }
    // 两步确认：同一时刻只允许一张卡处于待确认态（点别的卡的「删除」会切过去）
    var confirmingId by remember { mutableStateOf("") }

    // snapshot() 是跨 Chaquopy 调用：在 Default 线程取原文，内容真变了才写 state
    suspend fun pullSnapshot() {
        val raw = withContext(Dispatchers.Default) { BotHost.snapshot() }
        if (raw != snapshotRaw.value) snapshotRaw.value = raw
    }

    // revision 由 App.kt 在「新建 bot」页创建成功后 +1：本页常驻，不重进也要重读清单
    // 挂 repeatOnLifecycle(STARTED)：切后台自动停轮询，回前台立即刷新一次
    LaunchedEffect(visible, revision, lifecycleOwner) {
        if (!visible) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val (loadedBots, loadedApis) = withContext(Dispatchers.IO) {
                BotStore.load(ctx) to BotStore.loadHttpApis(ctx)
            }
            bots = loadedBots
            httpApis = loadedApis
            loading = false
            // 进页面先拉一次：否则前 5 秒一直显示「已启用，待启动」（而 bot 其实早就上线了）
            delay(120)
            pullSnapshot()
            while (true) {
                // snapshot() 是跨 Chaquopy 调用：2 秒一次，够新又不至于压住主线程
                delay(2000)
                pullSnapshot()
            }
        }
    }

    // FAB 浮在内容之上、底栏之上（SukiSU ModuleMiuix.kt:399-401 的参数：
    // 56/60dp 圆、主色实心、icon 40dp onPrimary、end 20dp、bottom = 底栏高度 + 16dp；
    // bottomInset 已经是「底栏实测高度 + 12dp」，所以这里 +4dp 正好补到 +16dp）
    val fabBottom = bottomInset - PanelTokens.BottomBarSafetyGap + 16.dp
    Box(Modifier.fillMaxSize()) {
        // 底部再加 72dp：给右下角 56dp FAB + 16dp 边距留净空，否则最后一张卡会被 FAB 压住
        PanelScreen(bottomInset + 72.dp) {
            if (loading && bots.isEmpty()) {
                // 还没读完盘：先给一行骨架，别闪一下「还没有配置 bot」
                item(key = "loading") {
                    PrefSection {
                        PrefBasicRow(title = "在读清单…")
                    }
                }
            } else if (bots.isEmpty()) {
                item(key = "empty") {
                    PrefSection(modifier = Modifier.navTransitionSource(route = Route.BotAdd)) {
                        PrefBasicRow(
                            title = "还没有 bot",
                            summary = "填 AppID 和 AppSecret 就能加",
                        )
                        PrefDivider()
                        PrefCardContent {
                            PanelPillRow {
                                PanelPrimaryButton(
                                    text = "添加一个",
                                    onClick = { onOpenBotAdd() },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            bots.forEach { b ->
                item(key = "bot-" + b.appid) {
                    // 启停开关：不只落盘 —— 落盘之后**立刻**起停这一个 bot（不用重启 App）。
                    // 顺序很讲究：先写 localbots.json 的 enabled，再动进程。Python 侧按「启用中的
                    // bot 数」判断总模型要不要上岗，所以它必须在新状态落盘之后才收到 stop/start。
                    val onToggle: (Boolean) -> Unit = { on ->
                        AppToast.show(if (on) "启动「" + b.title + "」" else "停「" + b.title + "」")
                        scope.launch {
                            val note = withContext(Dispatchers.IO) {
                                BotStore.setEnabled(ctx, b.appid, on)
                                if (on) BotHost.startOne(ctx, b.appid, "手动启停")
                                else BotHost.stopOne(ctx, b.appid, "手动启停")
                            }
                            bots = withContext(Dispatchers.IO) { BotStore.load(ctx) }
                            // 立刻拉一次快照：状态从「已上线」变「未启动」不用等 2 秒轮询
                            pullSnapshot()
                            AppToast.show("手动启停 " + b.title + "：" + note)
                        }
                    }
                    // 「编辑」= 进二级页做这个 bot 的详细配置（Route.BotEdit），不再复用添加弹层
                    val onEdit: () -> Unit = { onOpenBotEdit(b.appid) }
                    // 第一步：只是把这张卡置为待确认；第二步「确认」才真删
                    val onDelete: () -> Unit = { confirmingId = b.appid }
                    val onCancelDelete: () -> Unit = { confirmingId = "" }
                    val onConfirmDelete: () -> Unit = {
                        confirmingId = ""
                        AppToast.show("已删除 " + b.appid)
                        scope.launch {
                            bots = withContext(Dispatchers.IO) {
                                // 删除前先停掉运行中的连接，避免已删 bot 仍留在后台回话与耗电
                                if (BotHost.pythonReady) {
                                    BotHost.stopOne(ctx, b.appid, "删除 bot")
                                }
                                BotStore.remove(ctx, b.appid)
                                BotStore.load(ctx)
                            }
                            pullSnapshot()
                        }
                    }

                    // Expansion 的源锚点：卡片自己报 bounds，点击后二级页从这张卡展开
                    val source = Modifier.navTransitionSource(route = Route.BotEdit(b.appid))
                    val hasSlotOverride = b.llmJudgeSource != BotStore.SLOT_PROVIDER_INHERIT ||
                        b.llmSummarySource != BotStore.SLOT_PROVIDER_INHERIT ||
                        b.llmSearchSource != BotStore.SLOT_PROVIDER_INHERIT ||
                        b.llmVisionSource != BotStore.SLOT_PROVIDER_INHERIT
                    val botModelLabel = when {
                        !b.hasCustomLlmConfig -> "跟随全局"
                        b.llmSource == BotStore.SLOT_PROVIDER_INHERIT -> "跟随全局（独立槽位）"
                        hasSlotOverride -> "${BotStore.sourceDisplayName(b.llmSource, httpApis)}（独立槽位）"
                        else -> BotStore.sourceDisplayName(b.llmSource, httpApis)
                    }
                    BotCard(
                        modifier = source,
                        bot = b,
                        modelLabel = botModelLabel,
                        status = runtime[b.appid].orEmpty(),
                        onToggle = onToggle,
                        onEdit = onEdit,
                        confirming = confirmingId == b.appid,
                        onDelete = onDelete,
                        onCancelDelete = onCancelDelete,
                        onConfirmDelete = onConfirmDelete,
                    )
                }
            }

            if (bots.isNotEmpty()) {
                item(key = "bulk") {
                    PrefSection {
                        PrefCardContent {
                            PanelPillRow {
                                PanelSecondaryButton(
                                    text = "启动全部",
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        // 用户想跑：清「停止全部」的停顿标记，自动拉回重新上岗
                                        BotService.clearUserStopped(ctx)
                                        scope.launch {
                                            AppToast.show(
                                                withContext(Dispatchers.Default) { BotHost.startAll(ctx) }
                                                    .ifBlank { "没有启用的 bot" }
                                            )
                                            pullSnapshot()
                                        }
                                    },
                                )
                                PanelSecondaryButton(
                                    text = "停止全部",
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        // 先写停顿标记再停服务，看门狗不会把刚停掉的 App 又拉起来；停 Python 放 IO 避免卡主线程
                                        AppToast.show("已停止")
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                BotService.stopByUser(ctx)
                                            }
                                            pullSnapshot()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

        }
        FloatingActionButton(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = fabBottom, end = 20.dp)
                .size(56.dp)
                .navTransitionSource(route = Route.BotAdd)
                .border(
                    width = 0.05.dp,
                    color = PanelColors.outline.copy(alpha = 0.5f),
                    shape = CircleShape,
                ),
            shape = CircleShape,
            containerColor = PanelColors.primary,
            shadowElevation = 4.dp,
            minWidth = 56.dp,
            minHeight = 56.dp,
            // 「+」= 进独立的新建页（Route.BotAdd），不再弹老对话框
            onClick = { onOpenBotAdd() },
        ) {
            Icon(
                imageVector = MiuixIcons.Add,
                contentDescription = "加一个 bot",
                modifier = Modifier.size(40.dp),
                tint = PanelColors.onPrimary,
            )
        }
    }


    // 删除走卡上两步确认（删除 → 撤销 | 确认），不再弹确认对话框
}

/**
 * 单个 bot 的卡（SukiSU 模块卡那张脸的等价物）：
 * 标题 17sp(550) + 三行小字 + 右上开关 + 0.5dp 细线 + 胶囊动作行。
 * 卡本身没有任何点击行为（人格/模型等配置只在编辑页收）。
 */
@Composable
private fun BotCard(
    modifier: Modifier = Modifier,
    bot: LocalBot,
    modelLabel: String,
    status: String,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    confirming: Boolean,
    onDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val running = status.contains("已上线") || status.contains("连接中") ||
        status.contains("正在启动")
    val statusText = when {
        running -> status
        bot.enabled -> "已启用，待启动"
        // 手动关掉 = 真的停了（不再是「重启 App 才生效」那套）
        else -> "未启动"
    }
    val summaryColor = PanelColors.onSurfaceVariantSummary

    PrefSection(modifier = modifier) {
        PrefCardContent {
            Row(
                horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 4.dp),
                ) {
                    Text(
                        text = bot.title,
                        fontSize = PanelTokens.EntityTitleSize,
                        fontWeight = FontWeight(550),
                        color = PanelColors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight(550),
                        color = if (running) PanelColors.primary else summaryColor,
                        modifier = Modifier.padding(top = 2.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "人格：" + bot.persona.ifBlank { "未设置" } +
                            " · 模型：" + modelLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight(550),
                        color = summaryColor,
                        modifier = Modifier.padding(bottom = 1.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val secretHint = when {
                        bot.secretBroken -> " · 密钥读取失败，请重填"
                        bot.secret.isBlank() -> " · 缺 AppSecret"
                        else -> ""
                    }
                    Text(
                        text = "AppID " + bot.appid + secretHint,
                        fontSize = 14.sp,
                        color = if (secretHint.isNotEmpty()) PanelTokens.ErrorColor else summaryColor,
                        modifier = Modifier.padding(top = 2.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = bot.enabled, onCheckedChange = onToggle)
            }
        }
        PrefDivider()
        PrefCardContent {
            BotActionRow(
                confirming = confirming,
                onEdit = onEdit,
                onDelete = onDelete,
                onCancelDelete = onCancelDelete,
                onConfirmDelete = onConfirmDelete,
            )
        }
    }
}

/**
 * Python 快照 [{"appid":…,"status":…}] → appid 到状态文案。
 *
 * 纯函数 + derivedStateOf：快照原文没变就不会重跑，组合期不再重复解析 JSON。
 */
private fun parseRuntime(raw: String): Map<String, String> {
    val map = HashMap<String, String>()
    try {
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            map[o.optString("appid")] = o.optString("status")
        }
    } catch (_: Exception) {
    }
    return map
}

/**
 * 动作行（两种模式共用）：平时「编辑 | 删除」；点删除后变成「撤销 | 确认」。
 *
 * 两步确认的状态机在调用方（BotsPage 的 confirmingId，同一时刻只允许一张卡待确认），
 * 这里只负责两态的渲染与回调。
 */
@Composable
private fun BotActionRow(
    confirming: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    PanelPillRow {
        if (confirming) {
            // 「撤销」= 灰底胶囊 + undo 图标（SukiSU 模块卡片那颗撤销）
            PanelIconPillButton(
                text = "撤销",
                icon = MiuixIcons.Undo,
                onClick = onCancelDelete,
                modifier = Modifier.weight(1f),
            )
            // 「确认」= 红色实心，比软底更显眼
            PanelDangerSolidButton(
                text = "确认",
                onClick = onConfirmDelete,
                modifier = Modifier.weight(1f),
            )
        } else {
            PanelSecondaryButton(
                text = "编辑",
                onClick = onEdit,
                modifier = Modifier.weight(1f),
            )
            PanelIconPillButton(
                text = "删除",
                icon = MiuixIcons.Delete,
                danger = true,
                onClick = onDelete,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
