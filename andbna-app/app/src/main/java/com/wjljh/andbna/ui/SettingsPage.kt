package com.wjljh.andbna.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Notes
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.data.OnboardStore
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotRestarts
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.BotStore.actionEnabled
import com.wjljh.andbna.local.BotStore.botGateEnabled
import com.wjljh.andbna.local.BotStore.botMaxTurns
import com.wjljh.andbna.local.BotStore.botSilenceMinutes
import com.wjljh.andbna.local.BotStore.dailyLimit
import com.wjljh.andbna.local.BotStore.humanHourlyLimit
import com.wjljh.andbna.local.BotStore.llmJudgeLevel
import com.wjljh.andbna.local.BotStore.llmProvider
import com.wjljh.andbna.local.BotStore.localModel
import com.wjljh.andbna.local.BotStore.masterWordGuard
import com.wjljh.andbna.local.BotStore.multiReplyEnabled
import com.wjljh.andbna.local.BotStore.nameHitAsCall
import com.wjljh.andbna.local.BotStore.replyDelayMaxMs
import com.wjljh.andbna.local.BotStore.replyDelayMinMs
import com.wjljh.andbna.local.BiliAuth
import com.wjljh.andbna.local.BotStore.stickerCooldownMin
import com.wjljh.andbna.local.BotStore.stickerEveryN
import com.wjljh.andbna.local.BotStore.videoWatch
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.ModeStore
import com.wjljh.andbna.local.PullBack
import com.wjljh.andbna.local.RunMode
import com.wjljh.andbna.local.RunNotification
import com.wjljh.andbna.local.SecureStore
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelConfirmDialog
import com.wjljh.andbna.ui.component.PanelIcons
import com.wjljh.andbna.ui.component.PanelScreen
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDropdownRow
import com.wjljh.andbna.ui.component.PrefNote
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.PrefTokens
import com.wjljh.andbna.ui.component.StickerCoolDialog
import com.wjljh.andbna.ui.component.miuix.EditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 设置页 —— 结构照 SukiSU SettingsMiuix.kt：
 *
 *  · LazyColumn（页边距 horizontal 12dp）+ 每组一张
 *    Card(Modifier.fillMaxWidth().padding(top = 12.dp))，卡内**没有**自定义 padding，
 *    行一律是 kit 原生 preference：ArrowPreference / SwitchPreference / PanelDropdown
 *    （数值项用 kit 的 TextField 行 EditText，与 preference 同一套 16dp 内边距与图标列）。
 *
 * 业务读写仍走 SettingsPrefs 与 BotStore，一行没改。
 */
@Composable
fun SettingsPage(
    metrics: Metrics,
    visible: Boolean,
    bottomInset: Dp = 0.dp,
    onReselectMode: () -> Unit = {},
    onOpenLog: () -> Unit = {},
    onOpenTheme: () -> Unit = {},
    onOpenTexts: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onOpenModelConfig: () -> Unit = {},
    onOpenModelExtensions: () -> Unit = {},
    onReplayOnboarding: () -> Unit = {},
    /** B 站扫码页是 NavDisplay 的二级页（Route.BiliLogin），由 App 推栈 */
    onOpenBili: () -> Unit = {},
    /** 从扫码页回来 +1：设置页据此重读登录态与昵称（不用整页重进） */
    biliRev: Int = 0,
    /** 当前运行模式由 App 统一持有：切换后立即重组，「自动拉回」那行该显示/隐藏不用重启 */
    mode: RunMode? = null,
    /** 备份恢复成功回调：通知上层同步刷新 Bot 列表与运行模式 */
    onBackupRestored: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm = remember { SettingsVm(ctx, scope) }
    // 不传就退回 ModeStore 的非阻塞落盘值（避免主线程探 root）
    val curMode = mode ?: ModeStore.get(ctx) ?: ModeStore.initialFast(ctx)
    // onReselectMode 仍由 App 传进来（模式选择页 Route.ModePick 的入口已挪到「状态」页，见 StatusPage），
    // 这里留着不动 App 的调用点。
    // 「回复延迟 → 自定义…」：就地弹一格两行秒数的小面板（与「消息存档」同一个 WindowDialog 宿主）
    var showCustomDelay by remember { mutableStateOf(false) }
    // 「同一张图的冷却 → 自定义…」：就地弹一格分钟数的小面板
    var showCustomCool by remember { mutableStateOf(false) }
    val actions = SettingsActions(
        onReselectMode, onOpenLog, onOpenTheme, onOpenTexts, onOpenAbout, onOpenModelConfig,
        onOpenModelExtensions,
        onReplayOnboarding,
        onCustomDelay = { showCustomDelay = true },
        onCustomCool = { showCustomCool = true },
        onOpenBili = onOpenBili,
    )

    // 「备份与恢复」小面板：就地弹，不新开二级页（导出 / 导入都在面板里完成）
    var showBackup by remember { mutableStateOf(false) }

    // 「消息存档」：同一套就地弹面板（占用 + 导出 + 清空），清空再走一层二次确认
    var showArchive by remember { mutableStateOf(false) }
    var confirmClearArchive by remember { mutableStateOf(false) }

    // 导出走系统文件选择器（SAF CreateDocument）：不申请存储权限，存哪儿由用户挑
    val archiveExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val line = withContext(Dispatchers.IO) {
                try {
                    val text = BotHost.archiveExportText(ctx)
                    if (text.isBlank()) {
                        "存档里还没有消息，先聊几句再导出"
                    } else {
                        ctx.contentResolver.openOutputStream(uri)?.use { os ->
                            os.write(text.toByteArray(Charsets.UTF_8))
                        }
                        "已导出 " + text.lineSequence().count() + " 行"
                    }
                } catch (e: Exception) {
                    "导出没成：" + (e.message ?: e.javaClass.simpleName) + "。换个位置再存一次"
                }
            }
            AppToast.show(line)
        }
    }

    // 进设置页（含从子页返回）重算存档、B 站登录态与模型摘要（全放 IO，不在组合期做 TEE 解密）
    LaunchedEffect(visible) {
        if (visible) {
            vm.refreshArchive()
            vm.refreshBili()
            vm.refreshModelSummary()
        }
    }

    // 从扫码页回来（biliRev 变了）：登录态和昵称都可能变了，重读一次文件
    LaunchedEffect(biliRev) { vm.refreshBili() }

    Box(Modifier.fillMaxSize()) {
        MiuixSettingsBody(
            vm, actions, bottomInset, curMode,
            onOpenBackup = { showBackup = true },
            onOpenArchive = { showArchive = true },
        )
    }

    BackupPanel(
        show = showBackup,
        onDismiss = { showBackup = false },
        onRestored = {
            vm.refreshAfterRestore()
            onBackupRestored()
        },
    )

    // 全局回复延迟「自定义…」：填「多少秒之内随机等一会儿」，落盘仍是 _ms 两个整数键
    DelayCustomDialog(
        show = showCustomDelay,
        initialMinSec = (vm.delayMin / 1000).toString(),
        initialMaxSec = (vm.delayMax / 1000).toString(),
        onConfirm = { lo, hi ->
            showCustomDelay = false
            vm.applyCustomDelay(lo, hi)
        },
        onDismiss = { showCustomDelay = false },
    )

    // 冷却「自定义…」：填分钟数，落盘还是同一个 sticker_cooldown_min
    StickerCoolDialog(
        show = showCustomCool,
        initial = vm.stickerCool,
        onConfirm = { min ->
            showCustomCool = false
            vm.putStickerCool(min)
        },
        onDismiss = { showCustomCool = false },
    )

    ArchiveDialog(
        show = showArchive,
        summary = vm.archiveSummary,
        onExport = {
            showArchive = false
            archiveExportLauncher.launch("andbna-messages.txt")
        },
        onClear = {
            showArchive = false
            confirmClearArchive = true
        },
        onDismiss = { showArchive = false },
    )
    PanelConfirmDialog(
        show = confirmClearArchive,
        title = "清空消息存档",
        body = "清空本机的聊天存档？清完没法恢复，记忆和配置不动。",
        confirmLabel = "清空",
        onConfirm = {
            confirmClearArchive = false
            vm.clearArchive()
        },
        onDismiss = { confirmClearArchive = false },
    )
}

/** 页面回调集合（两种结构共用，不重复拆参数）。 */
private class SettingsActions(
    val onReselectMode: () -> Unit,
    val onOpenLog: () -> Unit,
    val onOpenTheme: () -> Unit,
    val onOpenTexts: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onOpenModelConfig: () -> Unit,
    val onOpenModelExtensions: () -> Unit,
    val onReplayOnboarding: () -> Unit,
    /** 「回复延迟」里选「自定义…」：由页面弹输入面板（数值回写走 SettingsVm.applyCustomDelay） */
    val onCustomDelay: () -> Unit = {},
    /** 「同一张图的冷却」里选「自定义…」：由页面弹分钟数面板（数值回写走 SettingsVm.putStickerCool） */
    val onCustomCool: () -> Unit = {},
    /** 「B 站登录」：推 NavDisplay 的 Route.BiliLogin（转场 / 预测性返回由 App 那层给） */
    val onOpenBili: () -> Unit = {},
)

/** 设置项的可变状态 + 落盘动作（两种结构共用同一份，切模式不会丢已填内容）。 */
private class SettingsVm(val ctx: Context, val scope: CoroutineScope) {
    var judge by mutableStateOf(if (ReplyJudgeMode.read(ctx) == ReplyJudgeMode.RANDOM) 1 else 0)
    // 群里自动接话：默认关（群里只有 @ 才回）。与 BotStore.groupAutochat 同一个落盘键
    var autochat by mutableStateOf(SettingsPrefs.ui(ctx, "group_autochat").trim() == "1")
    var chatProb by mutableStateOf(SettingsPrefs.ui(ctx, "chat_prob").ifBlank { "0.3" })
    // 每日上限（弹出列表）：落盘键 daily_limit，"0" = 无上限（与 BotStore.dailyLimit 同一口径）。
    // 改完顺手写 llm.json —— 群配置里选「跟随全局」的群读的就是这一档。
    var dailyLimit by mutableStateOf(ctx.dailyLimit)
    var dailyCustom by mutableStateOf(false)
    var autoStart by mutableStateOf(SettingsPrefs.ui(ctx, "auto_start").ifBlank { "1" } == "1")
    // 运行中的通知栏提醒：默认开（与 RunNotification / BotService 同一份落盘值）
    var runNotif by mutableStateOf(RunNotification.enabled(ctx))
    // 自动拉回：默认开，落盘键 auto_pull（与 PullBack.autoEnabled 同一份值）
    var autoPull by mutableStateOf(PullBack.autoEnabled(ctx))

    val judgeOptions = listOf("模型判断", "随机")
    val numberKeys = KeyboardOptions(keyboardType = KeyboardType.Number)
    val decimalKeys = KeyboardOptions(keyboardType = KeyboardType.Decimal)
    // 不在组合期直接读 llm.json 或触发 Keystore/TEE 解密，改由 refreshModelSummary 在 IO 线程刷新有效配置
    var curProvider by mutableStateOf(BotStore.DEFAULT_LLM_PROVIDER)
    var curLocalModel by mutableStateOf("")
    var curHttpName by mutableStateOf("")
    var curModel by mutableStateOf(SettingsPrefs.ui(ctx, "llm_model").ifBlank { "deepseek-chat" })
    var curHttpCount by mutableStateOf(0)
    var keyConfigured by mutableStateOf(false)
    var keyBroken by mutableStateOf(false)
    var providerMissing by mutableStateOf(false)
    private var chatProbJob: Job? = null
    private var dailyLimitJob: Job? = null

    fun refreshModelSummary() {
        scope.launch {
            val snap = withContext(Dispatchers.IO) {
                val localCfg = BotStore.readEffectiveLocalConfig(ctx)
                val isHttpMissing = BotStore.httpIdOf(localCfg.provider) != null &&
                    BotStore.findHttpApi(localCfg.httpApis, localCfg.provider) == null
                val activeHttp = BotStore.findHttpApi(localCfg.httpApis, localCfg.provider)
                    ?: if (BotStore.httpIdOf(localCfg.provider) == null) localCfg.httpApis.firstOrNull() else null
                val (hasKey, isBroken) = when {
                    activeHttp != null -> {
                        val ks = BotStore.readHttpApiKeyState(ctx, activeHttp.id, activeHttp.api)
                        ks.plain.isNotBlank() to ks.broken
                    }
                    !localCfg.hasExplicitHttpApis -> {
                        val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
                        val ks = SecureStore.readPrefState(sp, "llm_key")
                        ks.plain.isNotBlank() to ks.broken
                    }
                    else -> false to false
                }
                arrayOf(
                    localCfg.provider,
                    localCfg.effectiveLocalModelFor(localCfg.provider),
                    activeHttp?.name.orEmpty(),
                    activeHttp?.model?.ifBlank { "deepseek-chat" }
                        ?: SettingsPrefs.ui(ctx, "llm_model").ifBlank { "deepseek-chat" },
                    localCfg.httpApis.size.toString(),
                    if (hasKey) "1" else "0",
                    if (isBroken) "1" else "0",
                    if (isHttpMissing) "1" else "0",
                )
            }
            curProvider = snap[0]
            curLocalModel = snap[1]
            curHttpName = snap[2]
            curModel = snap[3]
            curHttpCount = snap[4].toIntOrNull() ?: 0
            keyConfigured = snap[5] == "1"
            keyBroken = snap[6] == "1"
            providerMissing = snap[7] == "1"
        }
    }

    /** 备份导入成功后同步刷新本页所有由备份覆盖的设置项，避免界面残留恢复前旧值。 */
    fun refreshAfterRestore() {
        runNotif = RunNotification.enabled(ctx)
        autoPull = PullBack.autoEnabled(ctx)
        judgeLevel = ctx.llmJudgeLevel
        nameHit = ctx.nameHitAsCall
        refreshModelSummary()
        refreshArchive()
    }

    /** 改闲聊概率：防抖落盘并推送到 Python 内存（_judge.prob），避免修改对运行中 bot 不生效。 */
    fun updateChatProb(v: String) {
        chatProb = v
        chatProbJob?.cancel()
        chatProbJob = scope.launch {
            delay(350L)
            withContext(Dispatchers.IO) {
                SettingsPrefs.put(ctx, "chat_prob", v)
                BotHost.pushRuntimeConfig(ctx)
            }
        }
    }

    /** 入口行的小字：本地 CLI 显示对应来源；HTTP 显示当前 HTTP API 名字 + 模型（密钥损坏或来源失效显式提示） */
    val llmSummary: String
        get() = when (curProvider) {
            LocalCliRunner.PROVIDER_CODEX ->
                "本地 CLI · Codex" + if (curLocalModel.isNotBlank()) " · $curLocalModel" else ""
            LocalCliRunner.PROVIDER_AGY ->
                "本地 CLI · Antigravity" + if (curLocalModel.isNotBlank()) " · $curLocalModel" else ""
            else -> when {
                providerMissing ->
                    "${BotStore.sourceDisplayName(curProvider, emptyList())} · 来源失效，请重选"
                keyBroken ->
                    (if (curHttpName.isNotBlank()) "$curHttpName · " else "") + "密钥损坏，需重填"
                curHttpCount == 0 && !keyConfigured -> "未配置 HTTP API：只跑连通测试"
                !keyConfigured -> (if (curHttpName.isNotBlank()) "$curHttpName · " else "") + "未填 Key"
                curHttpName.isNotBlank() -> "在用 $curHttpName · $curModel"
                else -> "在用 $curModel"
            }
        }

    /**
     * 切「群里自动接话」：落盘 + 立刻推给 Python（_autochat 是每条消息现读的，不用重启 bot）。
     * 关着时群里只有 @ 才回 —— 状态页那行小字也读这个落盘键。
     */
    fun switchAutochat(on: Boolean) {
        autochat = on
        SettingsPrefs.put(ctx, "group_autochat", if (on) "1" else "0")
        scope.launch {
            withContext(Dispatchers.IO) { BotHost.setGroupAutochat(on) }
            AppToast.show(if (on) "自动接话已开启：模型会自己判断要不要插话" else "自动接话已关闭：只有 @ 才回")
        }
    }

    /**
     * 切「回复判定」：落盘 + 重推给 Python + 重启所有启用中的 bot。
     *
     * 判定模式只在进程内存里（bot_runner._judge），光改 prefs 运行中的 bot 不会变，
     * 所以走和模型配置保存同一条路：推配置 + 重启（1.5 秒内连点只重启一次）。
     */
    fun pickJudge(index: Int) {
        val changed = judge != index
        judge = index
        // 落盘同一个 reply_judge 键，并通知「模型配置 / Bot 编辑」两页立刻重组（不用重启）
        ReplyJudgeMode.set(ctx, if (index == 1) ReplyJudgeMode.RANDOM else ReplyJudgeMode.LLM)
        val n = if (changed) BotRestarts.requestAllEnabled(ctx, "设置保存") else 0
        AppToast.show(
            "已切到「" + judgeOptions.getOrElse(index) { "" } + "」" +
                if (n > 0) "，重启 " + n + " 个 bot 中…" else ""
        )
    }

    // ── 回复判定-模型判断配置（1.0.8 从模型配置页最底下搬进「回复节奏」组）──
    // 两个键与 Python 侧同名：llm_judge_level / name_hit_as_call。判定走 _llm_conf 每次重读
    // llm.json，所以改完写文件即可，不用重启 bot（也不必重启 App）。
    var judgeLevel by mutableStateOf(ctx.llmJudgeLevel)
    var nameHit by mutableStateOf(ctx.nameHitAsCall)

    val judgeLevelLabels = JudgeLabels.labelsWithDefault
    val judgeLevelIndex: Int get() = JudgeLabels.indexOf(judgeLevel)

    fun pickJudgeLevel(index: Int) {
        val wire = JudgeLabels.values.getOrElse(index) { JudgeLabels.NORMAL }
        judgeLevel = wire
        persistBotChat({ ctx.llmJudgeLevel = wire }, "主动程度改成「" + JudgeLabels.labelOf(wire) + "」了")
    }

    fun switchNameHit(on: Boolean) {
        nameHit = on
        persistBotChat({ ctx.nameHitAsCall = on }, "名字命中就当被叫：" + if (on) "开了" else "已关闭")
    }

    // ── 表情 / 图片库节奏（全局一档，所有 bot 共用 prefs 一份 + llm.json 一份）──
    // 两个键与 Python 侧同名：sticker_every_n（-1 = 模型判断）/ sticker_cooldown_min（分钟）。
    // Python 侧 _sticker_conf 按 mtime 现读，所以改完写文件即可，不用重启 bot。
    var stickerEvery by mutableStateOf(ctx.stickerEveryN)
    var stickerCool by mutableStateOf(ctx.stickerCooldownMin)

    val stickerEveryLabels: List<String>
        get() = BotStore.stickerEveryOptions.map { BotStore.stickerEveryLabel(it) }

    /** 落盘值不在候选里（老配置）就落到默认那档 10，别让下拉显示错位。 */
    val stickerEveryIndex: Int
        get() = BotStore.stickerEveryOptions.indexOf(stickerEvery).takeIf { it >= 0 }
            ?: BotStore.stickerEveryOptions.indexOf(10)

    /** 「自定义…」在冷却列表里的下标：5 个预设之后。 */
    val stickerCoolCustomIndex: Int get() = BotStore.stickerCooldownOptions.size

    /** 冷却列表：5 个预设 + 「自定义…」（正在用自定义就把真实分钟数写进那一项）。 */
    val stickerCoolLabels: List<String>
        get() = BotStore.stickerCooldownOptions.map { BotStore.stickerCooldownLabel(it) } +
            if (stickerCool in BotStore.stickerCooldownOptions) {
                "自定义…"
            } else {
                "自定义 " + BotStore.stickerCooldownLabel(stickerCool)
            }

    val stickerCoolIndex: Int
        get() = BotStore.stickerCooldownOptions.indexOf(stickerCool).takeIf { it >= 0 }
            ?: stickerCoolCustomIndex

    fun pickStickerEvery(index: Int) {
        val v = BotStore.stickerEveryOptions.getOrNull(index) ?: return
        stickerEvery = v
        persistBotChat({ ctx.stickerEveryN = v }, "发图频率：" + BotStore.stickerEveryLabel(v))
    }

    fun pickStickerCool(index: Int) {
        BotStore.stickerCooldownOptions.getOrNull(index)?.let { putStickerCool(it) }
    }

    /** 自定义分钟数落地（夹到 1~10080）：prefs + llm.json，下一次回复就按新节奏。 */
    fun putStickerCool(minutes: Int) {
        val v = minutes.coerceIn(1, BotStore.STICKER_COOLDOWN_MAX)
        stickerCool = v
        persistBotChat({ ctx.stickerCooldownMin = v }, "同一张图冷却：" + BotStore.stickerCooldownLabel(v))
    }

    // ── 允许 bot 观看视频（全局一档：prefs + llm.json 各一份）──
    // 键与 Python 侧同名：video_watch（默认 false）。默认关，所以缺键读出来就是 false。
    var videoWatch by mutableStateOf(ctx.videoWatch)
    // B 站登录状态（只读文件在不在，页面里不显示 cookie）；进出扫码页各刷一次
    var biliLogged by mutableStateOf(false)
    // 昵称：只读 bili_user.txt（扫码页登录时写的），设置页不打接口
    var biliName by mutableStateOf<String?>(null)

    fun refreshBili() {
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                BiliAuth.isLoggedIn(ctx) to BiliAuth.cachedName(ctx)
            }
            biliLogged = snapshot.first
            biliName = if (snapshot.first) snapshot.second else null
        }
    }

    fun switchVideoWatch(on: Boolean) {
        videoWatch = on
        persistBotChat(
            { ctx.videoWatch = on },
            if (on) "观看视频已开启：会去搜字幕和标签" else "观看视频已关闭：只看标题",
        )
    }

    // ── 每日上限：5 个预设 +「无上限」+「自定义…」（选自定义就地输入数字）──
    private val dailyLimitPresets = listOf(50, 80, 120, 180, 200)

    /** 「自定义…」在列表里的下标：5 个预设 + 1 个「无上限」之后。 */
    private val dailyLimitCustomIndex: Int get() = dailyLimitPresets.size + 1

    /** 值是预设之外的数字（含选过自定义后手输的值）。 */
    private val dailyLimitIsCustom: Boolean
        get() = dailyLimit > 0 && dailyLimit !in dailyLimitPresets

    /** 自定义那一行（输入框）是否摊开。 */
    val dailyLimitCustomShown: Boolean get() = dailyCustom || dailyLimitIsCustom

    fun dailyLimitText(v: Int = dailyLimit): String = if (v <= 0) "无上限" else "$v 条/天"

    val dailyLimitItems: List<String>
        get() = dailyLimitPresets.map { "$it 条/天" } +
            listOf("无上限") +
            listOf(
                when {
                    !dailyLimitCustomShown -> "自定义…"
                    dailyLimit > 0 -> "自定义 " + dailyLimitText()
                    else -> "自定义，留空就是无上限"
                },
            )

    val dailyLimitIndex: Int
        get() = when {
            dailyLimitCustomShown -> dailyLimitCustomIndex
            dailyLimit <= 0 -> dailyLimitPresets.size
            else -> dailyLimitPresets.indexOf(dailyLimit).takeIf { it >= 0 } ?: dailyLimitCustomIndex
        }

    fun pickDailyLimit(index: Int) {
        if (index == dailyLimitCustomIndex) {
            dailyCustom = true          // 就地输入：下面立刻摊开输入框，数字沿用当前值
            return
        }
        dailyCustom = false
        putDailyLimit(dailyLimitPresets.getOrNull(index) ?: 0)
    }

    /** 落盘 prefs + llm.json（异步写盘，自定义输入防抖，避免每次按键主线程 fsync）。 */
    fun putDailyLimit(v: Int, debounce: Boolean = false) {
        val clean = v.coerceAtLeast(0)
        dailyLimit = clean
        dailyLimitJob?.cancel()
        dailyLimitJob = scope.launch {
            if (debounce) delay(350L)
            val ok = withContext(Dispatchers.IO) {
                ctx.dailyLimit = clean
                BotStore.writeLlmJson(ctx)
            }
            AppToast.show(
                if (ok) {
                    "每日上限：" + if (clean <= 0) "无上限" else clean.toString() + " 条/天"
                } else {
                    "保存失败：写入 llm.json 失败，请重试"
                }
            )
        }
    }

    // 消息存档：占用字节 + 条数（-1 = 还没读到 / 条数未知）
    var archiveBytes by mutableStateOf(-1L)
    var archiveRows by mutableStateOf(-1)

    /** 一行里写清「占用 3.2 MB · 12,345 条」（条数要问 Python，没起来就写未知） */
    val archiveSummary: String
        get() = if (archiveBytes < 0L) {
            "统计中…"
        } else {
            "占用 " + fmtSize(archiveBytes) + " · " + (
                if (archiveRows < 0) "条数未知"
                else String.format(java.util.Locale.US, "%,d", archiveRows) + " 条"
                )
        }

    fun refreshArchive() {
        scope.launch {
            val st = withContext(Dispatchers.IO) { BotHost.archiveStats(ctx) }
            archiveBytes = st.first
            archiveRows = st.second
        }
    }

    /** 清空之后重算一遍占用，界面上的数立刻跟着掉下去 */
    fun clearArchive() {
        scope.launch {
            val res = withContext(Dispatchers.IO) { BotHost.archiveClear(ctx) }
            val st = withContext(Dispatchers.IO) { BotHost.archiveStats(ctx) }
            archiveBytes = st.first
            archiveRows = st.second
            AppToast.show(if (res.first <= 0) "存档本来就是空的" else "已清空 " + res.first + " 条")
        }
    }

    fun switchAutoStart(on: Boolean) {
        autoStart = on
        SettingsPrefs.put(ctx, "auto_start", if (on) "1" else "0")
        AppToast.show(if (on) "开机自启启用" else "禁用开机自启")
    }

    /**
     * 切「自动拉回」：落盘 + 立刻生效（开=看门狗马上上岗，关=脚本写 off 退出），不用重启 App。
     * 关的时候要过 su / Shizuku 通道去 kill，放 IO 线程，别卡 UI。
     */
    fun switchAutoPull(on: Boolean) {
        autoPull = on
        scope.launch {
            withContext(Dispatchers.IO) { PullBack.setAutoEnabled(ctx, on) }
            AppToast.show(if (on) "自动拉回已开启" else "自动拉回已关闭")
        }
    }

    // ── Bot 互聊（1.0.8）：多 bot 谁回 / 连续发言上限 / 静默分钟 / 真人每小时上限 / 回复延迟 ──
    //
    // 六个键与 Python 侧同名（prefs 与 llm.json 各一份）：
    // gate_enabled / bot_max_turns / bot_silence_minutes / human_hourly_limit /
    // reply_delay_min_ms / reply_delay_max_ms。判定的活口在 Python：_llm_conf 每次重读 llm.json，
    // 所以改完写文件即可，不用重启 bot（也不用重启 App）。
    var gate by mutableStateOf(ctx.botGateEnabled)
    var maxTurns by mutableStateOf(ctx.botMaxTurns)
    var silenceMin by mutableStateOf(ctx.botSilenceMinutes)
    var humanLimit by mutableStateOf(ctx.humanHourlyLimit)
    var delayMin by mutableStateOf(ctx.replyDelayMinMs)
    var delayMax by mutableStateOf(ctx.replyDelayMaxMs)

    /** 非主人不称呼主人（默认开）：false = 只注入规则，不把「主人」换成配置的称呼 */
    var masterGuard by mutableStateOf(ctx.masterWordGuard)

    /** 允许多条连发（默认开）：一次回复可拆成最多 3 条发送，间隔 1~2 秒 */
    var multiReply by mutableStateOf(ctx.multiReplyEnabled)

    /** 允许 bot 发动作与表情（默认关）：回复里能不能用（动作）和 emoji */
    var actionEnabled by mutableStateOf(ctx.actionEnabled)

    val turnValues = listOf(3, 6, 10, 20)
    val turnLabels = listOf("3", "6", "10", "20")
    val silenceValues = listOf(5, 10, 30, 60)
    val silenceLabels = listOf("5 分钟", "10 分钟", "30 分钟", "60 分钟")
    val humanValues = listOf(20, 40, 60, 120)
    val humanLabels = listOf("20", "40", "60", "120")
    private val delayPresets = listOf(
        DelayPreset("不延迟", 0, 0),
        DelayPreset("1~3 秒", 1000, 3000),
        DelayPreset("3~7 秒（默认）", 3000, 7000),
        DelayPreset("6~10 秒", 6000, 10000),
    )

    val turnIndex: Int get() = turnValues.indexOf(maxTurns).takeIf { it >= 0 } ?: 1
    val silenceIndex: Int get() = silenceValues.indexOf(silenceMin).takeIf { it >= 0 } ?: 1
    val humanIndex: Int get() = humanValues.indexOf(humanLimit).takeIf { it >= 0 } ?: 1

    /** 落盘里那个值（不一定是预设）→ 下拉下标；对不上任何预设就是最后一项「自定义…」 */
    val delayIndex: Int
        get() = delayPresets.indexOfFirst { it.min == delayMin && it.max == delayMax }
            .let { if (it >= 0) it else delayPresets.size }

    /** 自定义生效时把真实秒数写进那一项的文案，别让这一行看不出自己填了什么 */
    val delayLabels: List<String>
        get() = delayPresets.map { it.label } + if (delayIndex == delayPresets.size) {
            "自定义 " + delayText(delayMin, delayMax)
        } else {
            "自定义…"
        }

    /** 落盘 + 重写 llm.json（Python 侧每条消息重读文件，所以这就等于立刻生效） */
    private fun persistBotChat(block: () -> Unit, note: String) {
        block()
        scope.launch {
            val ok = withContext(Dispatchers.IO) { BotStore.writeLlmJson(ctx) }
            AppToast.show(if (ok) note else "保存失败：写入 llm.json 失败，请重试")
        }
    }

    fun switchGate(on: Boolean) {
        gate = on
        persistBotChat(
            { ctx.botGateEnabled = on },
            if (on) "Bot 互聊：一句话只让一个 bot 回"
            else "Bot 互聊：总模型不再接管，各 bot 自己判断",
        )
    }

    /**
     * 切「非主人不称呼主人」：prefs + llm.json 各一份，Python 侧每条消息重读文件 —— 不用重启 bot。
     * 判定与替换都在 Python（master_word_guard），界面只负责把这个布尔给它。
     */
    fun switchMasterGuard(on: Boolean) {
        masterGuard = on
        persistBotChat(
            { ctx.masterWordGuard = on },
            if (on) "非主人不称呼主人：开启，「主人」换成你配的称呼"
            else "非主人不称呼主人：关闭，只提示不改字",
        )
    }

    /**
     * 切「允许多条连发」：prefs + llm.json 各一份，Python 侧每条消息重读文件 —— 不用重启 bot。
     */
    fun switchMultiReply(on: Boolean) {
        multiReply = on
        persistBotChat(
            { ctx.multiReplyEnabled = on },
            if (on) "已开启多条连发" else "已关闭多条连发",
        )
    }

    /**
     * 切「允许 bot 发动作与表情」：prefs + llm.json 各一份，Python 侧每条消息重读文件 —— 不用重启 bot。
     * 这只是全局那一档；单个 bot 还能用编辑页的「跟随全局 / 开 / 关」覆盖。
     */
    fun switchAction(on: Boolean) {
        actionEnabled = on
        persistBotChat(
            { ctx.actionEnabled = on },
            if (on) "允许 bot 发动作与表情：已开启" else "允许 bot 发动作与表情：已关闭，只用文字",
        )
    }

    fun pickTurns(index: Int) {
        val v = turnValues.getOrNull(index) ?: return
        maxTurns = v
        persistBotChat({ ctx.botMaxTurns = v }, "每个 bot 连续发言上限：" + v + " 条")
    }

    fun pickSilence(index: Int) {
        val v = silenceValues.getOrNull(index) ?: return
        silenceMin = v
        persistBotChat({ ctx.botSilenceMinutes = v }, "到上限后静默 " + v + " 分钟")
    }

    fun pickHumanLimit(index: Int) {
        val v = humanValues.getOrNull(index) ?: return
        humanLimit = v
        persistBotChat({ ctx.humanHourlyLimit = v }, "真人每小时上限：" + v + " 条")
    }

    fun pickDelay(index: Int) {
        val p = delayPresets.getOrNull(index) ?: return
        delayMin = p.min
        delayMax = p.max
        persistBotChat(
            {
                ctx.replyDelayMinMs = p.min
                ctx.replyDelayMaxMs = p.max
            },
            "回复延迟：" + p.label,
        )
    }

    /** 自定义延迟：界面填「秒」，落盘毫秒；两个都填 0 = 不延迟，大小写反了自动调换 */
    fun applyCustomDelay(minSec: Int, maxSec: Int) {
        val lo = minOf(minSec, maxSec).coerceAtLeast(0) * 1000
        val hi = maxOf(minSec, maxSec).coerceAtLeast(0) * 1000
        delayMin = lo
        delayMax = hi
        persistBotChat(
            {
                ctx.replyDelayMinMs = lo
                ctx.replyDelayMaxMs = hi
            },
            "回复延迟：" + delayText(lo, hi),
        )
    }

    /** 切通知开关：立刻改渠道重要性（开 LOW / 关 NONE）+ 撤通知，服务不用重启 */
    fun switchRunNotif(on: Boolean) {
        runNotif = on
        RunNotification.set(ctx, on)
        AppToast.show(if (on) "运行通知：开" else "运行通知：关")
    }

}

// ── miuix 结构（SukiSU SettingsMiuix.kt）─────────────────────────────────

@Composable
private fun MiuixSettingsBody(
    vm: SettingsVm,
    actions: SettingsActions,
    bottomInset: Dp,
    curMode: RunMode,
    onOpenBackup: () -> Unit,
    onOpenArchive: () -> Unit,
) {
    PanelScreen(bottomInset) {
        // ① 外观：只剩「主题设置」（外观/语种两行已按需求删掉，不提供切换）
        item(key = "look") {
            PrefSection {
                PrefArrowRow(
                    title = "主题设置",
                    modifier = Modifier.navTransitionSource(route = Route.ThemePalette),
                    icon = Icons.Filled.Tune,
                    onClick = actions.onOpenTheme,
                )
            }
        }

        // ② 模型配置与模型拓展：入口行（当前模型名挂在 summary），点进独立的二级页
        item(key = "llm") {
            PrefSection {
                PrefArrowRow(
                    title = "模型配置",
                    modifier = Modifier.navTransitionSource(route = Route.ModelConfig),
                    summary = vm.llmSummary,
                    icon = Icons.Filled.Key,
                    onClick = actions.onOpenModelConfig,
                )
                PrefArrowRow(
                    title = "模型拓展",
                    modifier = Modifier.navTransitionSource(route = Route.ModelExtensions),
                    summary = "管理本地 CLI 登录与测试",
                    icon = PanelIcons.Layers,
                    onClick = actions.onOpenModelExtensions,
                )
            }
        }

        // Bot 互聊（1.0.8）：紧跟「模型配置」之后。五行一律弹出列表（不自绘），
        // 键名与 Python 侧一字不改：gate_enabled / bot_max_turns / bot_silence_minutes /
        // human_hourly_limit / reply_delay_min_ms+max_ms。
        item(key = "botchat") {
            PrefSection(title = "Bot 互聊") {
                PrefSwitchRow(
                    title = "多 bot 由总模型决定谁回",
                    summary = "一句话只让一个 bot 回，总模型挑选",
                    icon = Icons.Filled.Forum,
                    checked = vm.gate,
                    onCheckedChange = { vm.switchGate(it) },
                )
                PrefDropdownRow(
                    title = "每个 bot 连续发言上限",
                    summary = "连续发言到上限后停止话题",
                    icon = Icons.Filled.Notes,
                    items = vm.turnLabels,
                    selectedIndex = vm.turnIndex,
                    onSelectedIndexChange = { vm.pickTurns(it) },
                )
                PrefDropdownRow(
                    title = "到上限后静默",
                    summary = "静默期间不接话，到点自动回来",
                    icon = Icons.Filled.Notifications,
                    items = vm.silenceLabels,
                    selectedIndex = vm.silenceIndex,
                    onSelectedIndexChange = { vm.pickSilence(it) },
                )
                PrefDropdownRow(
                    title = "真人每小时上限",
                    summary = "真人说得比这多，bot 就只围观",
                    icon = Icons.Filled.Person,
                    items = vm.humanLabels,
                    selectedIndex = vm.humanIndex,
                    onSelectedIndexChange = { vm.pickHumanLimit(it) },
                )
                // 试点：换成玻璃下拉（miuix-glass 的 GlassDropdownPreference，见 PanelDropdown）
                PrefDropdownRow(
                    title = "回复延迟",
                    summary = "让 bot 更具真人感",
                    icon = Icons.Filled.Speed,
                    items = vm.delayLabels,
                    selectedIndex = vm.delayIndex,
                    onSelectedIndexChange = { i ->
                        // 最后一项是「自定义…」：不落盘，先弹两行秒数面板
                        if (i >= 4) actions.onCustomDelay() else vm.pickDelay(i)
                    },
                )
            }
        }

        // ③ 回复节奏（分组标题要对用户可见）：回复判定（模型判断/随机）→ 回复判定-模型判断配置
        //   → 群里自动接话。子卡原是模型配置页最底下那一段，1.0.8 搬到这儿，只留一处维护。
        item(key = "reply") {
            PrefSection(title = "回复节奏") {
                // 多条连发属于「怎么回」，放到回复节奏里，和回复判定/上限排在一起更好找
                PrefSwitchRow(
                    title = "允许多条连发",
                    summary = "一次回复可拆成几条发送，由 bot 自行决定",
                    icon = Icons.Filled.Forum,
                    checked = vm.multiReply,
                    onCheckedChange = { vm.switchMultiReply(it) },
                )
                // 动作 / 表情（全局那一档，llm.json 的 action_enabled，默认关）：
                // 单个 bot 还能在编辑页三态覆盖（<botdir>/action.json）
                PrefSwitchRow(
                    title = ACTION_CARD_TITLE,
                    summary = ACTION_CARD_SUMMARY,
                    icon = Icons.Filled.Face,
                    checked = vm.actionEnabled,
                    onCheckedChange = { vm.switchAction(it) },
                )
                PrefDropdownRow(
                    title = "回复判定",
                    summary = "非 @ 消息是否插话",
                    icon = Icons.Filled.Notes,
                    items = vm.judgeOptions,
                    selectedIndex = vm.judge,
                    onSelectedIndexChange = { vm.pickJudge(it) },
                )
                EditText(
                    title = "闲聊概率",
                    value = vm.chatProb,
                    enabled = vm.judge == 1,
                    keyboardOptions = vm.decimalKeys,
                    leadingIcon = Icons.Filled.Forum,
                    insideMargin = PrefTokens.RowInside,
                    onValueChange = { vm.updateChatProb(it) },
                )
                PrefDropdownRow(
                    title = "每日上限",
                    summary = "每天最多回多少条，可根据不同 bot 配置",
                    icon = Icons.Filled.Speed,
                    items = vm.dailyLimitItems,
                    selectedIndex = vm.dailyLimitIndex,
                    onSelectedIndexChange = { vm.pickDailyLimit(it) },
                )
                // 「自定义…」：就地摊开数字输入框（与群配置那一条同一个交互）
                if (vm.dailyLimitCustomShown) {
                    EditText(
                        title = "自定义上限（条/天）",
                        value = if (vm.dailyLimit > 0) vm.dailyLimit.toString() else "",
                        keyboardOptions = vm.numberKeys,
                        leadingIcon = Icons.Filled.Notes,
                        insideMargin = PrefTokens.RowInside,
                        onValueChange = { v ->
                            vm.putDailyLimit(
                                v.filter { c -> c.isDigit() }.take(4).toIntOrNull() ?: 0,
                                debounce = true,
                            )
                        },
                    )
                }
            }
        }

        item(key = "judge") {
            JudgeConfigCardMiuix(vm)
        }

        // 表情 / 图片库的全局节奏：频率（含「模型判断」）+ 同一张图冷却（分钟制，可自定义）
        item(key = "sticker") {
            PrefSection(title = STICKER_CARD_TITLE) {
                PrefDropdownRow(
                    title = "自己发图的频率",
                    summary = "隔几条回一张，模型可自己判断",
                    icon = Icons.Rounded.Image,
                    items = vm.stickerEveryLabels,
                    selectedIndex = vm.stickerEveryIndex,
                    onSelectedIndexChange = { vm.pickStickerEvery(it) },
                )
                PrefDropdownRow(
                    title = "同一张图的冷却",
                    summary = "同一张图多久内不重复发",
                    icon = Icons.Filled.Speed,
                    items = vm.stickerCoolLabels,
                    selectedIndex = vm.stickerCoolIndex,
                    onSelectedIndexChange = { i ->
                        // 最后一项是「自定义…」：不落盘，先弹分钟数面板
                        if (i == vm.stickerCoolCustomIndex) actions.onCustomCool() else vm.pickStickerCool(i)
                    },
                )
                // 观看视频：全局一档（llm.json 的 video_watch，默认关）
                PrefSwitchRow(
                    title = VIDEO_CARD_TITLE,
                    summary = VIDEO_CARD_SUMMARY,
                    icon = Icons.Filled.PlayArrow,
                    checked = vm.videoWatch,
                    onCheckedChange = { vm.switchVideoWatch(it) },
                )
                // B 站登录：右侧写登录状态，点开是扫码页
                PrefArrowRow(
                    title = "B 站登录",
                    modifier = Modifier.navTransitionSource(route = Route.BiliLogin),
                    summary = BILI_SUMMARY,
                    icon = Icons.Filled.Key,
                    endActions = {
                        Text(
                            text = biliStateText(vm.biliLogged, vm.biliName),
                            fontSize = 15.sp,
                            color = if (vm.biliLogged) PanelColors.primary else PanelColors.onSurfaceVariantSummary,
                        )
                    },
                    onClick = actions.onOpenBili,
                )
            }
        }

        item(key = "chat_guard") {
            PrefSection {
                PrefSwitchRow(
                    title = "非主人不称呼主人",
                    summary = "对方不是主人时，「主人」换成你配的称呼",
                    icon = Icons.Filled.Person,
                    checked = vm.masterGuard,
                    onCheckedChange = { vm.switchMasterGuard(it) },
                )
                PrefSwitchRow(
                    title = "群里自动接话",
                    summary = "关着群里只有 @ 才回",
                    icon = Icons.Filled.Forum,
                    checked = vm.autochat,
                    onCheckedChange = { vm.switchAutochat(it) },
                )
            }
        }

        // ④ 启动
        item(key = "boot") {
            PrefSection {
                PrefSwitchRow(
                    title = "开机自动启动",
                    summary = if (vm.autoStart) "开启" else "关闭",
                    icon = Icons.Filled.PlayArrow,
                    checked = vm.autoStart,
                    onCheckedChange = { vm.switchAutoStart(it) },
                )
                PrefSwitchRow(
                    title = "运行中的通知栏提醒",
                    summary = "通知栏挂一条，点击可回 App",
                    icon = Icons.Filled.Notifications,
                    checked = vm.runNotif,
                    onCheckedChange = { vm.switchRunNotif(it) },
                )
                // 自动拉回只在真有保活通道的模式下有意义（普通模式没有任何拉回手段），所以那两档之外整行不出现
                if (curMode != RunMode.NORMAL) {
                    PrefSwitchRow(
                        title = "自动拉回",
                        summary = if (vm.autoPull) "开启 · 被杀后自动拉回" else "关闭 · 被杀后不拉",
                        icon = Icons.Filled.Refresh,
                        checked = vm.autoPull,
                        onCheckedChange = { vm.switchAutoPull(it) },
                    )
                }
            }
        }

        // ⑤ 二级页入口
        item(key = "pages") {
            PrefSection {
                PrefArrowRow(
                    title = "人格 / 文案",
                    modifier = Modifier.navTransitionSource(route = Route.Texts),
                    summary = "换角色预设，直接改文本文件",
                    icon = Icons.Filled.Person,
                    onClick = actions.onOpenTexts,
                )
                PrefArrowRow(
                    title = "日志",
                    modifier = Modifier.navTransitionSource(route = Route.Log),
                    summary = "看日志，导出成文件",
                    icon = Icons.Filled.Notes,
                    onClick = actions.onOpenLog,
                )
                PrefArrowRow(
                    title = "备份与恢复",
                    summary = "导出导入配置，换机用",
                    icon = Icons.Rounded.Backup,
                    onClick = onOpenBackup,
                )
            }
        }

        // ⑥ 关于（原来的「版本」只读行改成二级页入口）
        item(key = "about") {
            PrefSection {
                PrefArrowRow(
                    title = "关于",
                    modifier = Modifier.navTransitionSource(route = Route.About),
                    summary = "版本和开源致谢",
                    icon = Icons.Filled.Info,
                    onClick = actions.onOpenAbout,
                )
            }
        }

        // ⑦ 重看使用引导：引导只有 debug 包有，所以这一行也只在 debug 出现（release 设置页一行不变）
        if (OnboardStore.available) {
            item(key = "onboard") {
                PrefSection {
                    PrefArrowRow(
                        title = "重看使用引导",
                        summary = "可重看引导",
                        icon = Icons.Filled.Refresh,
                        onClick = actions.onReplayOnboarding,
                    )
                }
            }
        }

        // ⑧ 消息存档：整页最底下一行（占用 + 条数挂 summary，导出/清空在面板里）
        item(key = "archive") {
            PrefSection {
                PrefArrowRow(
                    title = "消息存档",
                    summary = vm.archiveSummary,
                    icon = Icons.Filled.Forum,
                    onClick = onOpenArchive,
                )
            }
        }
    }
}

// ── 回复判定-模型判断配置（设置页「回复节奏」组的子卡）────────────────────

/** 子卡标题：两套结构共用同一份文案（原来是模型配置页那张卡的标题）。 */
private const val JUDGE_CARD_TITLE = "回复判定-模型判断配置"

/** 随机模式下卡里唯一的一行灰字。 */
private const val JUDGE_CARD_RANDOM = "随机模式：模型判定配置不生效"

/** 表情 / 图片库节奏那张卡的标题（两套结构共用一份文案，属于全局设置）。 */
private const val STICKER_CARD_TITLE = "回复节奏 - 表情 / 图片库管理"

/** 「允许 bot 观看视频」那一行：开关名 + 副标题（两套结构同一份文案）。 */
private const val VIDEO_CARD_TITLE = "允许 bot 观看视频"
private const val VIDEO_CARD_SUMMARY = "是否允许 bot 搜索 B 站字幕＆标签和抖音标签"

/** 「允许 bot 发动作与表情」那一行：全局档（llm.json 的 action_enabled），编辑页同名行是三态覆盖。 */
private const val ACTION_CARD_TITLE = "允许 bot 发动作与表情"
private const val ACTION_CARD_SUMMARY = "开启后可以在回复里用（动作）和 emoji；关闭则只用文字表达"

/** B 站登录那行右侧的状态字（cookie 内容绝不显示；昵称没有就只写已登录）。 */
private fun biliStateText(logged: Boolean, name: String?): String = when {
    !logged -> "未登录"
    name.isNullOrBlank() -> "已登录"
    else -> "已登录 · " + name
}

/** B 站登录那行的副标题（两套结构共用）：提醒用小号，别把大号拿去跑自动化。 */
private const val BILI_SUMMARY = "建议用小号登录"

/** 卡片底部的说明（原模型配置页那段，只把档位名换成 [JudgeLabels] 的叫法）。 */
private const val JUDGE_CARD_NOTE =
    "保守要叫明确，标准拿不准就接，积极都接。" +
        "判定答不出就算接，只有保守档不算。"

/**
 * 子卡（miuix）：模型判断模式下是「主动程度 + 名字命中就当被叫 + 说明」三块。
 *
 * 随机模式下整卡收起，只留一格灰字 —— 那时真正生效的是上面的「闲聊概率」，
 * 主动程度与名字命中都不参与判定（与搬过来之前的模型配置页同一行为）。
 */
@Composable
private fun JudgeConfigCardMiuix(vm: SettingsVm) {
    PrefSection(title = JUDGE_CARD_TITLE) {
        if (vm.judge == 1) {
            PrefCardContent {
                Text(
                    text = JUDGE_CARD_RANDOM,
                    fontSize = PanelTokens.SummarySize,
                    color = PanelColors.onSurfaceVariantSummary,
                )
            }
        } else {
            PrefDropdownRow(
                title = "主动程度",
                summary = "没 @ 本 bot 时多主动才插话",
                icon = Icons.Filled.Tune,
                items = vm.judgeLevelLabels,
                selectedIndex = vm.judgeLevelIndex,
                onSelectedIndexChange = { vm.pickJudgeLevel(it) },
            )
            PrefSwitchRow(
                title = "名字命中就当被叫",
                summary = "打开后正文里的人名或称呼也算叫它",
                icon = Icons.Filled.Person,
                checked = vm.nameHit,
                onCheckedChange = { vm.switchNameHit(it) },
            )
            PrefNote(text = JUDGE_CARD_NOTE)
        }
    }
}

private fun fmtSize(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes >= 1048576L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
}

/** 从 OpenAI 兼容接口读模型列表；失败返回空 */
/** 设置项读写：密钥类键（llm_key 等）走 SecureStore，读时是明文、落盘是密文 */
private object SettingsPrefs {
    private fun sp(ctx: Context) =
        ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    fun ui(ctx: Context, k: String): String = SecureStore.get(sp(ctx), k)

    fun put(ctx: Context, k: String, v: String) {
        SecureStore.put(sp(ctx), k, v)
    }
}

/** 全局回复延迟的四个预设：label 是弹出列表上的文案，(min,max) 毫秒是落盘值。 */
private data class DelayPreset(val label: String, val min: Int, val max: Int)

/** 毫秒 → 给人看的秒数（整秒不带小数点，非整秒留一位）。 */
private fun secText(ms: Int): String =
    if (ms % 1000 == 0) (ms / 1000).toString()
    else String.format(java.util.Locale.US, "%.1f", ms / 1000.0)

/** 落盘的两个毫秒值 → "3~7 秒" / "不延迟"（自定义那一项的文案也用它）。 */
private fun delayText(minMs: Int, maxMs: Int): String = when {
    minMs <= 0 && maxMs <= 0 -> "不延迟"
    minMs == maxMs -> secText(minMs) + " 秒"
    else -> secText(minMs) + "~" + secText(maxMs) + " 秒"
}

/**
 * 「回复延迟 → 自定义…」面板：两行秒数 + 保存 / 取消。
 *
 * 界面按秒填（3、7），落盘按毫秒（3000、7000）—— Python 侧只认 _ms 两个整数键。
 * 与「消息存档」同一个 WindowDialog 宿主，不引 material3。
 */
@Composable
private fun DelayCustomDialog(
    show: Boolean,
    initialMinSec: String,
    initialMaxSec: String,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    // 每次打开都按当前落盘值重新填（用 show 做 key，关掉再开不会留着上次没保存的草稿）
    var minSec by remember(show) { mutableStateOf(initialMinSec) }
    var maxSec by remember(show) { mutableStateOf(initialMaxSec) }
    val numberKeys = KeyboardOptions(keyboardType = KeyboardType.Number)
    WindowDialog(
        show = show,
        title = "自定义回复延迟",
        onDismissRequest = onDismiss,
        motion = DialogMotion.Glass,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PanelTokens.RowSpacing),
            ) {
                Text(
                    text = "两个秒数之间随机等一下，都填 0 则不延迟。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onBackground,
                )
                EditText(
                    title = "最短（秒）",
                    value = minSec,
                    keyboardOptions = numberKeys,
                    onValueChange = { v -> minSec = v.filter { c -> c.isDigit() }.take(4) },
                )
                EditText(
                    title = "最长（秒）",
                    value = maxSec,
                    keyboardOptions = numberKeys,
                    onValueChange = { v -> maxSec = v.filter { c -> c.isDigit() }.take(4) },
                )
                TextButton(
                    text = "保存",
                    onClick = {
                        onConfirm(minSec.toIntOrNull() ?: 0, maxSec.toIntOrNull() ?: 0)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

/**
 * 「消息存档」小面板：一行占用 + 导出 / 清空 / 取消。
 *
 * 用 kit 的 WindowDialog（与 PanelConfirmDialog 同一个宿主），不引 material3；
 * 清空不在这里直接干 —— 交给下一层 PanelConfirmDialog 做二次确认，免得手滑清掉。
 */
@Composable
private fun ArchiveDialog(
    show: Boolean,
    summary: String,
    onExport: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    WindowDialog(
        show = show,
        title = "消息存档",
        onDismissRequest = onDismiss,
        motion = DialogMotion.Glass,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PanelTokens.RowSpacing),
            ) {
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onBackground,
                )
                Text(
                    text = "每 20 条或 5 秒写一次盘。留 30 天，每个会话最多 5000 条，"
                        + "多的删最旧。导出的是纯文本。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onBackground,
                )
                TextButton(
                    text = "导出为文本",
                    onClick = onExport,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = "清空",
                    onClick = onClear,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(PanelTokens.ErrorColor),
                )
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}