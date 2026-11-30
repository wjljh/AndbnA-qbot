package com.wjljh.andbna.ui

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wjljh.andbna.BuildConfig
import com.wjljh.andbna.local.AdbHost
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotService
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.ModeStore
import com.wjljh.andbna.local.PullBack
import com.wjljh.andbna.local.RootHost
import com.wjljh.andbna.local.RunMode
import com.wjljh.andbna.local.ShizukuAuth
import com.wjljh.andbna.local.ShizukuShell
import com.wjljh.andbna.local.ShizukuState
import com.wjljh.andbna.local.UpdateDownloadService
import com.wjljh.andbna.local.Updater
import com.wjljh.andbna.ui.component.PanelAnimatedNotice
import com.wjljh.andbna.ui.component.PanelConfirmDialog
import com.wjljh.andbna.ui.component.PanelGroupCard
import com.wjljh.andbna.ui.component.PanelInfoRow
import com.wjljh.andbna.ui.component.PanelModePill
import com.wjljh.andbna.ui.component.PanelNotice
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelScreen
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelStatCard
import com.wjljh.andbna.ui.component.PanelTertiaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.cardOutline
import com.wjljh.andbna.ui.design.StatusColors
import com.wjljh.andbna.ui.design.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassCardDefaults
import top.yukonga.miuix.kmp.material.isRenderEffectSupported
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/**
 * 状态页，骨架照 SukiSU HomeMiuix.kt：
 *   hero（110dp 中等卡 + 模式胶囊 + 22sp 标题 + 14sp 副标题 + 92dp 图标，可点走 Tilt）
 *   → 双数字卡（58dp / 30sp / 14sp）
 *   → 信息卡（每行 图标 24dp + 17sp 标题 / 14sp 值，行下 24dp、行间 0.5dp 细线）
 *   → 控制卡（无卡标题，胶囊动作行 35dp/40dp，最多一个 primary 实心）
 *
 * 业务数据只读（BotHost / BotStore / ModeStore），一行没改。
 */

/** hero 状态图标：Material 的圆环+勾 / 圆环+叹号（与 SukiSU 同款），顶层 val 只建一次。 */
private val HeroIconRunning: ImageVector = Icons.Rounded.CheckCircleOutline
private val HeroIconStopped: ImageVector = Icons.Rounded.ErrorOutline

/** python 的 state_text 里哪些算「真的在跑」：只有这两个说明 bot 已连上网关。 */
private fun stateUp(s: String): Boolean = s.contains("已上线") || s.contains("连接中")

/** 启动最多等这么久（python 起来 + bot 登录）：超时就把按钮放回可点，别卡在「启动中」。 */
private const val START_TIMEOUT_MS = 20_000L

/** 停止最多等这么久：python 停不掉时也要把按钮放回可点。 */
private const val STOP_TIMEOUT_MS = 10_000L

/** 「正在停止」至少显示这么久：停止本身是瞬时的，没有下限就一闪而过（肉眼和截图都抓不到）。 */
private const val OP_MIN_VISIBLE_MS = 2_000L

/** 启动失败的一句话原因：先认 python state_text 里的「启动失败：…」，退到 BotHost.lastError。 */
private fun startFailText(): String {
    val fromState = Regex("启动失败\\s*[：:](.+)")
        .find(BotHost.stateText())?.groupValues?.get(1)?.trim().orEmpty()
    return fromState.ifBlank { BotHost.lastError.trim() }.ifBlank { "python 没起来，日志页有细节" }.take(40)
}

@Composable
fun StatusPage(
    visible: Boolean,
    bottomInset: Dp = 0.dp,
    onOpenDetail: () -> Unit = {},
    /** 当前模式由 App 统一持有（改完立刻重组）；不传就退回 ModeStore 的落盘值 */
    mode: RunMode? = null,
    /** 「已暂停（手动关闭）」那行点下去要跳到设置页；不传就给一句提示（本页无权切页） */
    onOpenSettings: (() -> Unit)? = null,
    /** 「启用 bot」数字卡点下去切到 Bot 页（App 的 pager 回调）；不传就是纯数字卡 */
    onOpenBots: (() -> Unit)? = null,
    /** 「条记忆」数字卡点下去切到记忆页（App 的 pager 回调）；不传就是纯数字卡 */
    onOpenMemory: (() -> Unit)? = null,
) {
    // 模式入口只剩 hero（点卡片进「运行控制」页），信息卡里那行「运行模式」已删
    LocalStatusContent(visible, bottomInset, onOpenDetail, mode, onOpenSettings, onOpenBots, onOpenMemory)
}

// ── 本机托管（普通 / ADB / root）────────────────────────────────────────────

@Composable
private fun LocalStatusContent(
    visible: Boolean,
    bottomInset: Dp,
    onOpenDetail: () -> Unit,
    mode: RunMode?,
    onOpenSettings: (() -> Unit)?,
    onOpenBots: (() -> Unit)?,
    onOpenMemory: (() -> Unit)?,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    // 自动检查更新：一个进程最多查一次（真正的节流在 Updater.autoCheck 里：最短 30 分钟），
    // 开关关着就一次网络请求都不发。查到新版本 → hero 下面出一张提示卡。
    LaunchedEffect(Unit) {
        UpdateRuntime.triggerOnce(ctx, BuildConfig.VERSION_NAME)
    }
    val pendingUpdate = UpdateRuntime.release
    var updateDialog by remember { mutableStateOf(false) }

    // 用户真正选的模式：存过就用存的，没选过才回退到 initial() 的 root 探测推断
    // （不用 remember：ModeStore.get 只是一次内存里的 prefs 读，initial 的 su 探测在 RootHost 里也只跑一次）
    val curMode = mode ?: ModeStore.get(ctx) ?: ModeStore.initial(ctx)

    // 开屏先用上次缓存的状态，避免等 Python 起来才显示「运行中」
    var status by remember {
        mutableStateOf(
            BotHost.stateText().takeIf { it.isNotBlank() }
                ?: Prefs.get(ctx, "last_state").ifBlank {
                    if (BotService.alive) "连接中" else ""
                }
        )
    }
    var botCount by remember { mutableIntStateOf(0) }
    // 今日用量/花费（成本统计）：全部来自上游（usage + 余额差值），复用下面那条轮询，每 3 轮 ≈10 秒取一次
    var cost by remember { mutableStateOf<CostSnapshot?>(null) }
    var costTick by remember { mutableIntStateOf(0) }
    // hero 副标题显示运行时长：第一次判定为 running 的时刻（毫秒）
    var runSince by remember { mutableLongStateOf(0L) }
    // 服务启动时间（落盘）：来自 BotService.onCreate，跨 Compose 重组/切页/进程重启都不丢
    var svcSince by remember { mutableLongStateOf(0L) }
    // 每轮轮询都变的自增 tick：给「运行时长」这类依赖墙钟的文案制造重组（值不变时 Compose 不会重组）
    var tick by remember { mutableLongStateOf(0L) }
    // 启停的「即时操作态」："" / "starting" / "stopping"。按钮文案只看它，
    // 但收尾一律看真实状态（见 reconcileStartStop）：点完不等点击回调里的局部变量。
    var op by remember { mutableStateOf("") }
    var opSince by remember { mutableLongStateOf(0L) }
    // hero 卡正下方那条提示：启停结果只写这里（页内提示条），不走 8 秒就消失的 toast
    var opTip by remember { mutableStateOf("") }
    var opTipError by remember { mutableStateOf(false) }
    // 真实「在跑」状态的上一次采样：上升沿就是启动成功（点按钮、首屏自动拉起、看门狗拉起都算）
    var wasUp by remember { mutableStateOf(stateUp(status)) }
    // 每轮轮询采样的真实运行态：python 侧有无 bot 活着 / 前台服务是否活着
    var pyRunning by remember { mutableStateOf(false) }
    var svcAlive by remember { mutableStateOf(BotService.alive) }

    /**
     * 启停收尾，只按真实状态推进（谁触发的都放过）：
     *  · 有 bot 上线 = 启动完成 → 按钮回「停止」，提示写「启动成功」
     *  · 起不来（state_text 已经是「启动失败」或超时）→ 按钮回到可点，提示写「启动失败：原因」
     *  · 停到没进程/没服务 → 按钮回「启动」，提示写「已停止」（「正在停止」有个最短显示时长）
     */
    fun reconcileStartStop(up: Boolean, alive: Boolean) {
        val now = System.currentTimeMillis()
        val held = now - opSince
        if (up && !wasUp) {
            opTipError = false
            opTip = "启动成功"
        }
        wasUp = up
        if (op == "starting") {
            if (up) {
                op = ""
            } else if ((status.contains("失败") && held > 1200L) || held > START_TIMEOUT_MS) {
                op = ""
                opTipError = true
                opTip = "启动失败：" + startFailText()
            }
        } else if (op == "stopping") {
            if (held > STOP_TIMEOUT_MS || (held >= OP_MIN_VISIBLE_MS && !alive)) {
                // 超时了还活着 = 没停干净，如实说；否则就是停好了
                val stuck = alive
                op = ""
                opTipError = stuck
                opTip = if (stuck) "停止失败：bot 还在跑" else "已停止"
            }
        }
    }
    var memCount by remember { mutableIntStateOf(-1) }
    // 「自动拉回」那行：文案与可点动作都只从 PullBack.status() 来（读文件，别在主线程）。
    // 设置页那个开关读的是同一个键（PullBack.autoEnabled / auto_pull），两处不各存一份内存状态。
    var pull by remember { mutableStateOf(PullBack.Status("")) }
    var resumeAsk by remember { mutableStateOf(false) }
    // 每次回到前台（ON_RESUME）都让下面的轮询立刻重读一次，别等下一个 3 秒
    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumeTick++
        onPauseOrDispose { }
    }
    var msg by remember { mutableStateOf("") }
    var msgOk by remember { mutableStateOf(true) }

    val askNotif = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            msgOk = false
            msg = "没给通知权限：bot 照跑，通知栏看不到。去系统设置开一下"
        }
    }

    LaunchedEffect(Unit) {
        // 「默认开启」：有启用中的 bot 且服务没在跑，就直接拉起来
        val list = withContext(Dispatchers.IO) { BotStore.load(ctx) }
        botCount = list.count { it.enabled }
        val hasEnabled = list.any { it.enabled && it.appid.isNotBlank() && it.secret.isNotBlank() }
        // 用户点过「停止」就别自动拉起：这个默认开启只服务「没停过」的情形
        if (hasEnabled && !BotHost.isRunning() && !PullBack.isUserStopped(ctx)) {
            BotHost.init(ctx)
            BotService.start(ctx)
            // 自动拉起（不是用户点的）同样进「启动中」：按钮文案不认来源，只认状态
            op = "starting"
            opSince = System.currentTimeMillis()
        }
    }

    // 只有本页在显示时才轮询状态；顺带刷新启用 bot 数。
    // key 里必须带 curMode：只 key visible 的话协程捕获的是旧模式，切完模式「自动拉回」那行文案不会跟着变
    LaunchedEffect(visible, curMode, resumeTick) {
        if (!visible) return@LaunchedEffect
        while (true) {
            status = BotHost.stateText().also {
                if (it.isNotBlank()) Prefs.put(ctx, "last_state", it)
            }
            botCount = withContext(Dispatchers.IO) { BotStore.load(ctx).count { it.enabled } }
            pull = withContext(Dispatchers.IO) { PullBack.status(ctx, curMode) }
            svcSince = withContext(Dispatchers.IO) { Prefs.get(ctx, "svc_started_at").toLongOrNull() ?: 0L }
            tick = System.currentTimeMillis()
            // 成本快照：3 轮取一次（轮询一格 3 秒），用计数取模，不新起循环
            costTick++
            if (costTick % 3 == 1) cost = withContext(Dispatchers.IO) { loadCost(ctx) }
            // 真实状态每轮采一次：按钮文案与那条提示都只认它（切页回来 / 看门狗拉起都靠这条）
            val up = stateUp(status)
            pyRunning = BotHost.isRunning()
            svcAlive = BotService.alive
            if (up && runSince == 0L) runSince = System.currentTimeMillis()
            if (!up && runSince != 0L && !pyRunning) runSince = 0L
            reconcileStartStop(up, pyRunning || svcAlive)
            // 启动阶段更快：还没跑起来时 1 秒一次（操作态 0.8 秒），跑起来后 3 秒一次，省电
            delay(if (up) 3000L else if (pyRunning || op.isNotEmpty()) 800L else 1000L)
        }
    }

    // 记忆条数：要过 Python 才读得到，频率降到 15 秒一次；拿不到就显示「—」
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        while (true) {
            memCount = withContext(Dispatchers.IO) {
                runCatching {
                    BotStore.load(ctx).filter { it.enabled }.sumOf { b ->
                        JSONArray(BotHost.memoryList(ctx, b.appid)).length()
                    }
                }.getOrDefault(-1)
            }
            delay(15000)
        }
    }

    val running = stateUp(status)
    // 即时操作态：starting 也包含「服务/python 已经在起，但还没上线」——不看是谁点的
    val starting = op == "starting" || (!running && pyRunning)
    val stopping = op == "stopping"
    val hasError = status.contains("失败") || status.contains("异常")
    val tone = when {
        running -> StatusTone.Ok
        hasError -> StatusTone.Error
        else -> StatusTone.Idle
    }
    val heroTitle = when {
        running -> "运行中"
        starting -> "启动中"
        else -> "未运行"
    }
    // 兜底来源：本进程启动时长（SystemClock.elapsedRealtime - Process.getStartElapsedRealtime）
    // 服务与应用同进程，二者同起点；这样即使 prefs 读不到也会随轮询正常走字
    val procSince = System.currentTimeMillis() -
        (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
    val heroSubtitle = tick.let { _ -> when {
        running && svcSince > 0L -> "已运行 " + uptimeText(svcSince)
        running && procSince > 0L -> "已运行 " + uptimeText(procSince)
        running && runSince > 0L -> "已运行 " + uptimeText(runSince)
        starting -> "在起 Python 和 " + botCount + " 个 bot…"
        running -> "已运行"
        else -> status.ifBlank { "点这里开始" }
        }
    }
    // 胶囊只看 bot 是否真的在线：已上线 / 连接中才写模式名，否则一律「未启动」。
    // 「已拉起前台服务」这类中间态由下面的提示条表达，不塞进胶囊。
    val heroMode = if (running) modeShort(curMode) else "未启动"

    PanelScreen(bottomInset) {
        item(key = "hero") {
            StatusHeroCard(
                // 二级页 Route.HeroDetail 从这张卡展开
                modifier = Modifier.navTransitionSource(route = Route.HeroDetail),
                title = heroTitle,
                subtitle = heroSubtitle,
                modeLabel = heroMode,
                costCandidates = costCandidates(cost),
                tone = tone,
                onClick = onOpenDetail,
            )
        }

        // 启停结果：hero 卡正下方这一条（页内提示条，不是 toast）。
        // 成功/进行中不进 toast；失败也只走这里，一种反馈只有一个位置。
        if (opTip.isNotBlank()) item(key = "optip") {
            PanelAnimatedNotice(visible = true) {
                PanelNotice(opTip, isError = opTipError)
            }
        }

        // 发现新版本：临时提示卡紧贴 hero（Notice 级 = tertiaryContainer，与错误红卡分开）。
        // 卡上只留一行字，点它弹详情对话框（不直接开始下载）；
        // 「忽略此版本」只在对话框里给（见下方 UpdateDialog.onIgnore），卡上不再放第二个入口。
        if (pendingUpdate != null) item(key = "update") {
            Box(Modifier.fillMaxWidth().clickable { updateDialog = true }) {
                Note(
                    text = "有新版 " + pendingUpdate.versionName +
                        "，你现在是 " + BuildConfig.VERSION_NAME + " · 点一下看",
                    ok = true,
                )
            }
        }

        if (msg.isNotBlank()) item(key = "notice") {
            PanelAnimatedNotice(visible = true) {
                PanelNotice(msg, isError = !msgOk)
            }
        }

        // 双数字卡：两张都可点（浅灰按压，不加 Tilt —— Tilt 只留给 hero），
        // 跳转复用 App 的 pager 通道（底栏第 2/3 项），不新建导航栈
        item(key = "stats") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PanelTokens.StatGap),
            ) {
                PanelStatCard(
                    number = countText(botCount),
                    label = "启用 bot",
                    modifier = Modifier.weight(1f),
                    onClick = onOpenBots,
                )
                PanelStatCard(
                    number = countText(memCount),
                    label = "条记忆",
                    modifier = Modifier.weight(1f),
                    onClick = onOpenMemory,
                )
            }
        }

        // 启动 / 停止：紧跟数字卡（原来压在页面最下方，用户要求上移）。
        // 只剩一个按钮，文案跟着真实状态走：空闲「启动」→ 点了「启动中」（禁用防重复点）
        // → 起完「停止」（= 已运行态）；运行中「停止」→ 点了「正在停止」（禁用）→ 停完「启动」。
        // 结果不弹 toast，只写 hero 正下方那条提示（见上面的 optip）。
        item(key = "control") {
            PanelGroupCard {
                PanelPillRow {
                    // 运行中（含刚点停止那一小段）：显示「停止 / 正在停止」
                    if (running || stopping) {
                        PanelSecondaryButton(
                            text = if (stopping) "正在停止" else "停止",
                            onClick = {
                                if (op.isBlank()) {
                                    // 顺序在 stopByUser 里：先写停顿标记再停服务，看门狗不会中途拉回
                                    op = "stopping"
                                    opSince = System.currentTimeMillis()
                                    opTip = ""
                                    BotService.stopByUser(ctx)
                                    BotHost.stopAll()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !stopping,
                        )
                    } else {
                        PanelPrimaryButton(
                            text = if (starting) "启动中" else "启动",
                            onClick = {
                                // 没启用的 bot 也要能点：点了就说明原因，别给一个没反应的死按钮
                                if (botCount == 0) {
                                    opTipError = true
                                    opTip = "还没启用任何一个 bot：去「Bot」页加一个"
                                } else if (op.isBlank() && !starting) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    op = "starting"
                                    opSince = System.currentTimeMillis()
                                    opTip = ""
                                    BotHost.init(ctx)
                                    // 用户想跑：清掉「停止全部」的停顿标记（看门狗重新上岗），再拉服务
                                    BotService.startByUser(ctx)
                                    // 起 Python 要几秒：连读几次真实状态，别等 3 秒那轮轮询
                                    scope.launch {
                                        listOf(400L, 1200L, 2500L).forEach { wait ->
                                            delay(wait)
                                            status = BotHost.stateText()
                                            pyRunning = BotHost.isRunning()
                                            svcAlive = BotService.alive
                                            reconcileStartStop(stateUp(status), pyRunning || svcAlive)
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !starting,
                        )
                    }
                }
            }
        }

        // 资源占用卡：root / ADB 两种模式显示（普通模式没有额外保活权限、也不该多耗），
        // 排在按钮行下面，保证 CPU / 内存 / 占用合计都在首屏
        if (curMode != RunMode.NORMAL) item(key = "resource") {
            ResourceUsageCard(visible = visible)
        }

        // 自动拉回：单独一张卡，紧跟资源占用；文案与可点动作仍只从 PullBack.status() 来
        item(key = "pull") {
            PanelGroupCard {
                // 只有「达上限」和「手动关闭」两种暂停可点：前者弹确认就地恢复，后者去设置页
                val pullClick: (() -> Unit)? = when (pull.action) {
                    PullBack.Action.RESUME -> ({ resumeAsk = true })
                    PullBack.Action.SETTINGS -> ({
                        val go = onOpenSettings
                        if (go != null) {
                            go()
                        } else {
                            msgOk = true
                            msg = "自动拉回在设置里关着：去底栏「设置」打开"
                        }
                    })
                    PullBack.Action.NONE -> null
                }
                PanelInfoRow(
                    icon = Icons.Filled.Refresh,
                    title = "自动拉回",
                    value = pull.text.ifBlank { "检测中…" },
                    onClick = pullClick,
                    last = true,
                )
            }
        }

        // 首屏之后：数据目录（接着是 root / ADB 托管卡）
        item(key = "info") {
            PanelGroupCard {
                PanelInfoRow(
                    icon = Icons.Filled.Folder,
                    title = "数据目录",
                    value = BotHost.dataDir(ctx).absolutePath,
                    last = true,
                )
            }
        }

        if (curMode == RunMode.ROOT) item(key = "root") { RootCard() }
        if (curMode == RunMode.ADB) item(key = "adb") { AdbCard() }
    }

    // 更新详情：标题「发现新版本 X（当前 Y）」+ Markdown 正文 + 更新 / 取消 / 忽略此版本
    if (updateDialog && pendingUpdate != null) {
        UpdateDialog(
            current = BuildConfig.VERSION_NAME,
            newer = pendingUpdate,
            onUpdate = {
                updateDialog = false
                UpdateDownloadService.start(
                    ctx, pendingUpdate.apkUrl, pendingUpdate.apkName, pendingUpdate.size,
                )
            },
            onIgnore = {
                Updater.ignoreVersion(ctx, pendingUpdate.versionName)
                UpdateRuntime.clear()
                updateDialog = false
            },
            onDismiss = { updateDialog = false },
        )
    }

    // 「已暂停（达上限）」点卡片 → 确认后：清掉暂停状态、让看门狗重新上岗、写一行恢复日志
    PanelConfirmDialog(
        show = resumeAsk,
        title = "恢复自动拉回",
        body = "自动拉回到上限了，所以停了。恢复会清掉计数，看门狗重新上岗，" +
            "被杀后照样拉回。",
        confirmLabel = "恢复自动拉回",
        danger = false,
        onConfirm = {
            resumeAsk = false
            scope.launch {
                withContext(Dispatchers.IO) { PullBack.resumeFromLimit(ctx) }
                msgOk = true
                msg = "自动拉回开了：看门狗重新上岗"
                // 脚本被 spawn 后才写 pid/state/hb，上岗要一两秒：连读几次，别停在「未启用」上
                listOf(600L, 1500L, 3000L, 5000L).forEach { wait ->
                    delay(wait)
                    pull = withContext(Dispatchers.IO) { PullBack.status(ctx, curMode) }
                }
            }
        },
        onDismiss = { resumeAsk = false },
    )
}

// ── 页面内私有拼装 ──────────────────────────────────────────────────────────

/**
 * hero 中等卡：110dp 最小高 + 状态色淡底 + 右下角 110dp 状态图标（角被卡片裁掉）+ 底部用量小字。
 *
 * 左上角先放运行模式胶囊（SukiSU「Built-in」的位置），底下才是 22sp SemiBold 主标题
 * 与 14sp 副标题。可点（进 hero 详情）→ Tilt 按压反馈、无水波。
 */
@Composable
internal fun StatusHeroCard(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    modeLabel: String,
    /** 下段那行用量小字的候选（从全到简，宽度够的取第一条；空表就不显示） */
    costCandidates: List<String>,
    tone: StatusTone,
    onClick: () -> Unit,
) {

    val icon = if (tone == StatusTone.Ok) HeroIconRunning else HeroIconStopped
    val accent = StatusColors.accent(tone)
    val iconTint = when (tone) {
        StatusTone.Ok -> StatusColors.OkAccent
        StatusTone.Error -> PanelColors.error
        StatusTone.Warn -> StatusColors.WarnAccent
        else -> PanelColors.onSurfaceVariantSummary
    }
    // GlassCard（0.9.5-rc02）在字节码里就是 Card 的一层薄壳：两支都直接调 CardKt.Card，
    // 圆角默认 20dp（GlassCardDefaults.CornerRadius），不采样 backdrop、也不建 shader。
    // 但它的默认色/默认几何属于 glass 那一套，本机 AGSL 路径（kVogel 数组初始化）会被拒，
    // 所以先问运行时支持不支持：不支持就退回下面那支原来的淡色底 Card，绝不让 hero 崩。
    val glassAvailable = remember { isRuntimeShaderSupported() && isRenderEffectSupported() }

    if (glassAvailable) {
        // 大圆角（库默认）+ 玻璃淡色底：状态色底压到 HeroGlassTintAlpha，让页面底色透出来一点。
        // Tilt 按压与点击仍是 Card 那一套（GlassCard 的 clickable 支就是 Card 的同名参数转交）。
        GlassCard(
            modifier = modifier.fillMaxWidth().cardOutline(GlassCardDefaults.CornerRadius),
            insideMargin = PaddingValues(0.dp),
            colors = GlassCardDefaults.colors(
                color = StatusColors.surface(tone).copy(alpha = PanelTokens.HeroGlassTintAlpha),
            ),
            pressFeedbackType = PressFeedbackType.Tilt,
            showIndication = false,
            onClick = onClick,
        ) {
            HeroBody(icon, iconTint, accent, modeLabel, title, subtitle, costCandidates)
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth().cardOutline(PanelTokens.CardRadius),
            cornerRadius = PanelTokens.CardRadius,
            insideMargin = PaddingValues(0.dp),
            colors = CardDefaults.defaultColors(color = StatusColors.surface(tone)),
            pressFeedbackType = PressFeedbackType.Tilt,
            showIndication = false,
            onClick = onClick,
        ) {
            HeroBody(icon, iconTint, accent, modeLabel, title, subtitle, costCandidates)
        }
    }
}

/**
 * hero 卡的内容层：换外观只换了容器，这一层（右下图标 / 模式胶囊 / 22sp 标题 / 副标题 /
 * 用量行）的数据仍是调用方传进来的那几项。两种容器共用它。
 */
@Composable
private fun HeroBody(
    icon: ImageVector,
    iconTint: Color,
    accent: Color,
    modeLabel: String,
    title: String,
    subtitle: String,
    costCandidates: List<String>,
) {
    // 图标在**底层**先画：贴右下角后整张 110dp 被 offset 推出去 27/31，溢出的右下角落到
    // 卡片圆角外面，被卡片自己的 clip 裁掉（HyperExtreme 的水印摆法）。文字层后画 ⇒ 压在
    // 图标上面，字色不透明，长标题也不会被图标吃掉。
    Box(Modifier.fillMaxWidth().heightIn(min = PanelTokens.HeroMinHeight)) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = PanelTokens.HeroGlyphOffsetX, y = PanelTokens.HeroGlyphOffsetY)
                .size(PanelTokens.HeroGlyphSize),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = PanelTokens.HeroPadding,
                    end = PanelTokens.HeroPadding,
                    top = PanelTokens.HeroPadding,
                    bottom = PanelTokens.HeroCostBottomPadding,
                ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PanelTokens.HeroTextGap),
            ) {
                PanelModePill(text = modeLabel, tint = accent)
                Text(
                    text = title,
                    fontSize = PanelTokens.HeroTitleSize,
                    lineHeight = PanelTokens.HeroTitleLineHeight,
                    fontWeight = FontWeight.SemiBold,
                    color = PanelColors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // 空副标题就整行不画（主题页的界面缩略图只留标题，页面本身永远传非空串）
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = PanelTokens.HeroSubtitleSize,
                        color = PanelColors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (costCandidates.isNotEmpty()) {
                // 左对齐 + 右侧让出图标实占的 83dp：放不下就退到更短的一条候选（字号不动）。
                CostLineText(
                    costCandidates,
                    Modifier.padding(top = PanelTokens.HeroCostTopGap, end = PanelTokens.HeroGlyphReserve),
                )
            }
        }
    }
}

/**
 * hero 下段那行用量：**永远单行**、通栏（与上面几行同宽），不做任何折行 / 换行。
 *
 * 候选按「全 → 简」排好，逐个用真 Text 量一次（不受字体度量差异影响），取第一条放得下的；
 * 都放不下就退到最短那条（只剩次数）。maxLines=1 + clip 保证任何数据下都不折行、不越界。
 */
@Composable
private fun CostLineText(candidates: List<String>, modifier: Modifier = Modifier) {
    SubcomposeLayout(modifier.fillMaxWidth().clipToBounds()) { constraints ->
        val avail = constraints.maxWidth
        var placeable: Placeable? = null
        for ((i, s) in candidates.withIndex()) {
            val p = subcompose(i) {
                Text(
                    text = s,
                    fontSize = PanelTokens.HeroCostSize,
                    lineHeight = PanelTokens.HeroCostLineHeight,
                    color = PanelColors.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }.first().measure(Constraints())
            placeable = p
            if (p.width <= avail) break
        }
        val h = placeable?.height ?: 0
        layout(avail, h) { placeable?.place(0, 0) }
    }
}

@Composable
private fun MonoText(text: String) {
    Text(
        text = text,
        fontSize = PanelTokens.HeroSubtitleSize,
        fontFamily = FontFamily.Monospace,
        color = PanelColors.onSurfaceVariantSummary,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun countText(n: Int): String = if (n < 0) "—" else n.toString()

// ── 成本统计（今日用量）────────────────────────────────────────────────────
//
// 数据全部来自上游，本地不存价格表：
//   · 次数 / token ← chat/completions 响应的 usage（Python 侧按日期+用途累加到 usage.json）
//   · 金额 ← 今日首次余额 − 当前余额（GET /user/balance，每 10 分钟最多查一次）
// 余额查不到就是 null，这一行只显示次数与 token。

/** bot_runner.cost_snapshot 的解析结果（今日）。 */
internal data class CostSnapshot(
    val calls: Int,
    val inTokens: Long,
    val outTokens: Long,
    /** 今日花费（元）；null = 没有余额数据 / 上次查询失败 */
    val yuan: Double?,
    val searchCalls: Int,
)



internal fun parseCost(json: String): CostSnapshot? = runCatching {
    if (json.isBlank()) return null
    val o = JSONObject(json)
    CostSnapshot(
        calls = o.optInt("calls"),
        inTokens = o.optLong("in_tokens"),
        outTokens = o.optLong("out_tokens"),
        yuan = if (o.isNull("today_cost_yuan")) null else o.optDouble("today_cost_yuan"),
        searchCalls = o.optInt("search_calls"),
    )
}.getOrNull()

/**
 * 把所有启用中的 bot 的快照加起来：次数与 token 求和，金额取第一个非空值
 * （金额是账号级的余额差值，多个 bot 共用一个 Key 时不能相加，否则重复计算）。
 */
private fun loadCost(ctx: Context): CostSnapshot? {
    var calls = 0
    var tin = 0L
    var tout = 0L
    var searches = 0
    var yuan: Double? = null
    var any = false
    for (b in BotStore.load(ctx).filter { it.enabled }) {
        val s = parseCost(BotHost.costSnapshot(ctx, b.appid)) ?: continue
        any = true
        calls += s.calls
        tin += s.inTokens
        tout += s.outTokens
        searches += s.searchCalls
        if (yuan == null) yuan = s.yuan
    }
    return if (any) CostSnapshot(calls, tin, tout, yuan, searches) else null
}

/** token 数：≥10000 用「X.X万」（hero 一行放得下的紧凑写法），否则原样。 */
internal fun tokText(n: Long): String = when {
    n >= 100_000_000L -> String.format(Locale.US, "%.1f亿", n / 100_000_000.0)
    n >= 10_000L -> String.format(Locale.US, "%.1f万", n / 10_000.0)
    else -> n.toString()
}

/**
 * hero 下段那行的候选，从「全都有」到「只留次数+金额」，按顺序试到放得下为止：
 *   今日 42 次 · 12.7万/2.2万 tok · 约 ¥0.42（余额差值估算） · 联网 6 次
 * 数字太长就省掉 tokens 段（次数 / 金额 / 联网优先），永远单行。
 * 金额为 null（余额查不到）时金额段消失；整句口径说明在「设置 → 关于」页底部。
 */
internal fun costCandidates(c: CostSnapshot?): List<String> {
    if (c == null) return emptyList()
    if (c.calls <= 0 && c.inTokens == 0L && c.outTokens == 0L) return listOf("今日暂无调用")
    val head = "今日 ${c.calls} 次"
    val toks = "${tokText(c.inTokens)}/${tokText(c.outTokens)} tok"
    val toksShort = "${tokText(c.inTokens)}/${tokText(c.outTokens)}"
    val money = c.yuan?.let { String.format(Locale.US, "约 ¥%.2f", it) }
    val net = if (c.searchCalls > 0) "联网 ${c.searchCalls} 次" else null
    fun line(vararg parts: String?): String =
        parts.filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
    // 让出右侧图标位（83dp）后正常态仍能全放下；放不下才按序省：
    //   ① 去掉「 tok」两个字 ② 去掉「今日」 ③ 省 tokens 段（次数/金额/联网优先）④ 省联网 ⑤ 只剩次数
    // 字号与图标几何（110dp/BottomEnd/offset 27,31）一律不跟着变。
    return listOf(
        line(head, toks, money, net),
        line(head, toksShort, money, net),
        line("${c.calls} 次", toksShort, money, net),
        line(head, money, net),
        line(head, money),
        line(head),
    ).distinct()
}

/** 运行模式的显示用语（业务层 label 是「root 模式」，这里统一成「×× 托管」）。 */
internal fun modeText(mode: RunMode): String = when (mode) {
    RunMode.ROOT -> "root 托管"
    RunMode.ADB -> "ADB 托管"
    RunMode.NORMAL -> "本机托管"
}

/** hero 胶囊里的短模式名：普通 / ADB / root（胶囊放不下「×× 托管」，与控制页的选项名对齐）。 */
internal fun modeShort(mode: RunMode): String = when (mode) {
    RunMode.ROOT -> "root"
    RunMode.ADB -> "ADB"
    RunMode.NORMAL -> "普通"
}

/**
 * root 模式专属卡：电池白名单（开机自启已交给 BOOT_COMPLETED，不再依赖 root）。
 * 逻辑与旧版一致；版式换成信息行 + 胶囊动作行，无卡标题。
 */
@Composable
private fun RootCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rootOk by remember { mutableStateOf<Boolean?>(null) }
    var wlOk by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        busy = true
        val res = withContext(Dispatchers.IO) {
            Pair(RootHost.available(), RootHost.isWhitelisted(ctx.packageName))
        }
        rootOk = res.first
        wlOk = res.second
        busy = false
    }

    PanelGroupCard {
        PanelInfoRow(
            icon = Icons.Filled.Security,
            title = "root 托管",
            value = when (rootOk) {
                null -> "检测中…"
                true -> "已获得 root（uid 0）"
                false -> "没有拿到 root 权限"
            },
        )
        PanelInfoRow(
            icon = Icons.Filled.Smartphone,
            title = "电池白名单",
            value = if (wlOk) "已加入" else "未加入",
            last = true,
        )
        // 读数行与按钮行之间 12dp；按钮行起始对齐、间隔 8dp，不给 weight（不拉成一排等宽）
        PanelPillRow(
            modifier = Modifier.padding(top = PanelTokens.ButtonRowTopGap),
            fillWidth = false,
        ) {
            PanelPrimaryButton(
                text = "加白名单",
                onClick = {
                    busy = true
                    scope.launch {
                        msg = withContext(Dispatchers.IO) { RootHost.whitelist(ctx.packageName) }.out
                        wlOk = withContext(Dispatchers.IO) { RootHost.isWhitelisted(ctx.packageName) }
                        busy = false
                    }
                },
                enabled = !busy && rootOk != false,
            )
            // 移出白名单是破坏性操作 → 只有它走 error 系
            PanelSecondaryButton(
                text = "移出",
                onClick = {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) { RootHost.unwhitelist(ctx.packageName) }
                        wlOk = withContext(Dispatchers.IO) { RootHost.isWhitelisted(ctx.packageName) }
                        msg = "已移出白名单"
                        busy = false
                    }
                },
                danger = true,
                enabled = !busy,
            )
        }
        PanelAnimatedNotice(visible = msg.isNotBlank()) { PanelNotice(msg) }
    }
}

/**
 * ADB 模式专属卡：靠 Shizuku 拿 shell 权限做「后台豁免 + 掉了能拉回」。
 * bot 仍跑在 App 进程内（Python 在 APK 里，shell 没法单独拉起它）。
 */
@Composable
private fun AdbCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var shizukuOk by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    // Shizuku 的授权回调统一在 ShizukuShell 里注册：页面只读状态 + 调 requestPermission，不再自己挂监听
    LaunchedEffect(tick) {
        busy = true
        val st = withContext(Dispatchers.IO) { ShizukuShell.state(ctx) }
        shizukuOk = st != ShizukuState.NOT_RUNNING
        granted = st == ShizukuState.GRANTED
        busy = false
    }

    PanelGroupCard {
        PanelInfoRow(
            icon = Icons.Filled.Smartphone,
            title = "ADB 托管（Shizuku）",
            value = when {
                busy -> "检测中…"
                !shizukuOk -> "Shizuku 没在运行"
                !granted -> "Shizuku 在运行，本 App 未授权"
                else -> "已授权，可以做后台豁免"
            },
        )
        PanelInfoRow(
            icon = Icons.Filled.Security,
            title = "shell 服务",
            value = if (ShizukuShell.bound) "已连上" else "未连接",
            last = true,
        )
        PanelPillRow(
            modifier = Modifier.padding(top = PanelTokens.ButtonRowTopGap),
            fillWidth = false,
        ) {
            PanelPrimaryButton(
                text = "授权",
                onClick = {
                    // 一次走完「申请 → 绑定」：三种结果（未运行 / 已拒绝 / 已授权+bound）都以 ShizukuResult 为准
                    busy = true
                    msg = "等 Shizuku 授权…"
                    ShizukuShell.ensureAuthorized(ctx) { r ->
                        busy = false
                        shizukuOk = r.auth != ShizukuAuth.NOT_RUNNING
                        granted = r.auth == ShizukuAuth.GRANTED
                        msg = if (r.ok) r.text else r.text + "。下一步：" + r.hint
                        tick++
                    }
                },
                enabled = !busy,
            )
            PanelSecondaryButton(
                text = "连接 shell",
                onClick = {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) { ShizukuShell.bind(ctx.packageName) }
                        delay(1200)
                        msg = if (ShizukuShell.bound) "UserService 连上了"
                        else "UserService 没连上：" +
                            ShizukuShell.lastError.ifBlank { "Shizuku 13 起且已授权" }
                        busy = false
                        tick++
                    }
                },
                enabled = !busy && granted,
            )
        }
        PanelPillRow(
            modifier = Modifier.padding(top = PanelTokens.ButtonGap),
            fillWidth = false,
        ) {
            PanelTertiaryButton(
                text = "加白名单",
                onClick = {
                    busy = true
                    scope.launch {
                        msg = withContext(Dispatchers.IO) {
                            ShizukuShell.whitelist(ctx.packageName)
                        }.ifBlank { "已执行" }
                        busy = false
                        tick++
                    }
                },
                enabled = !busy && ShizukuShell.bound,
            )
            PanelTertiaryButton(
                text = "重新检测",
                onClick = { tick++ },
                enabled = !busy,
            )
        }
        // 版本建议一句话（原来的「先起 Shizuku 再开 App」那串说明已删），
        // 「换版本后要重启 App 才重新绑定」压成一行小字留着
        Text(
            text = "Shizuku 用 13.7 起的版本：旧版在 Android 17 上会自己退出",
            fontSize = PanelTokens.OnboardListNoteSize,
            lineHeight = PanelTokens.OnboardHeroBodyLineHeight,
            color = PanelColors.onSurfaceVariantSummary,
            modifier = Modifier.padding(top = PanelTokens.ButtonRowTopGap),
        )
        Text(
            text = "换过 Shizuku 版本，要重启 App 才重新绑定",
            fontSize = PanelTokens.OnboardListNoteSize,
            color = PanelColors.onSurfaceVariantSummary,
            modifier = Modifier.padding(top = PanelTokens.InfoValueGap),
        )
        PanelAnimatedNotice(visible = msg.isNotBlank()) { MonoText(msg) }
    }
}

/** hero 副标题用的运行时长文案：<1 分钟 / N 分钟 / N 小时 M 分 / N 天 M 小时 */
private fun uptimeText(sinceMs: Long): String {
    val min = ((System.currentTimeMillis() - sinceMs) / 60000L).coerceAtLeast(0L)
    return when {
        min < 1L -> "不到 1 分钟"
        min < 60L -> min.toString() + " 分钟"
        min < 1440L -> (min / 60L).toString() + " 小时"
        else -> (min / 1440L).toString() + " 天"
    }
}
