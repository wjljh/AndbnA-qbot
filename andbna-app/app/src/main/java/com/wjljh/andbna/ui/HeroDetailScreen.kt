package com.wjljh.andbna.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotService
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.ModeStore
import com.wjljh.andbna.local.RootHost
import com.wjljh.andbna.local.RunMode
import com.wjljh.andbna.local.ShizukuShell
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelChoiceRow
import com.wjljh.andbna.ui.component.PanelGroupCard
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.SecondaryTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** python 的 state_text 里哪些算「真的在跑」：与状态页同一判据（只有这两个说明 bot 已连上网关）。 */
private fun stateUp(s: String): Boolean = s.contains("已上线") || s.contains("连接中")

/** 启动 / 重启最多等这么久：超时就把按钮放回可点，别卡在「启动中」。 */
private const val OP_TIMEOUT_MS = 20_000L

/** 「正在停止」至少显示这么久：停止本身是瞬时的，没有下限就一闪而过。 */
private const val OP_MIN_VISIBLE_MS = 2_000L

/**
 * hero 卡点进来的二级页：选工作模式 + 运行控制。
 *
 * 版式照 SukiSU 的二级页：SmallTopAppBar（返回 + 居中标题，与主页顶栏同一字体体系）
 * + 无标题 [PanelGroupCard] + [PanelChoiceRow]（单选圆点 / 模式名 17sp Medium / 说明 14sp，
 * 选中行整行提亮一档）+ 起始对齐的胶囊动作行（35dp / 40dp 圆角 / 间隔 8dp）。
 *
 * 为什么是二级页而不是下拉菜单：模式选择是有代价的操作（会重启服务），
 * 塞进弹层里点错就要重来；独立一页能放说明、能显示当前模式。
 *
 * 所有反馈都走 [AppToast]（全 App 一份的底部提示条）：页内不再留提示条。
 * 启停重启三态只看真实状态（state_text + BotHost.isRunning() + BotService.alive），
 * 与主页 StatusPage 的 reconcileStartStop 同一套判据。
 */
@Composable
fun HeroDetailScreen(
    metrics: Metrics,
    onBack: () -> Unit,
    /** 选完立刻告诉上一层：状态页的模式胶囊读的是 App 持有的模式，不回传就会显示旧值 */
    onModeChange: (RunMode) -> Unit = {},
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    // 用户真正选的模式：首帧走非阻塞初值，未落盘时异步探测 root 再刷新
    var curMode by remember { mutableStateOf(ModeStore.get(ctx) ?: ModeStore.initialFast(ctx)) }
    LaunchedEffect(Unit) {
        if (ModeStore.get(ctx) == null) {
            val resolved = ModeStore.resolveInitial(ctx)
            if (ModeStore.get(ctx) == null) curMode = resolved
        }
    }
    // 即时操作态："" / "start" / "stop" / "restart"。按钮文案只看它，收尾只看真实状态。
    var op by remember { mutableStateOf("") }
    var opSince by remember { mutableLongStateOf(0L) }
    // 重启的「停完该起了」标记：800ms 后才拉起，别在停的那一瞬就判失败
    var restartStarted by remember { mutableStateOf(false) }
    val tight = PlatformTextStyle(includeFontPadding = false)

    val askNotif = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) AppToast.show("无通知权限：通知看不到运行状态，可去系统设置开启")
    }

    // 读文件 + 解析 JSON 放 IO：组合期一次，不在每次重组执行
    var botCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        botCount = withContext(Dispatchers.IO) { BotStore.load(ctx).count { it.enabled } }
    }

    fun pick(m: RunMode) {
        if (m.key == "root") {
            val known = RootHost.known()
            if (known == false) {
                AppToast.show("未检测到 root 权限：若有，可去 KernelSU 或 Magisk 授权后重启 App")
                return
            }
            if (known == null) {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { RootHost.hasRoot() }
                    if (ok) {
                        curMode = m
                        ModeStore.set(ctx, m)
                        onModeChange(m)
                        AppToast.show("已切到「" + m.label + "」")
                    } else {
                        AppToast.show("未检测到 root 权限：若有，可去 KernelSU 或 Magisk 授权后重启 App")
                    }
                }
                return
            }
        }
        // ADB 模式是一次完整流程（授权 → 绑定），成不成以绑定结果为准：
        // 没授权 / 没绑上就不写模式，并把原因提示出来，不做「写了 ADB 但用不了」的静默切换
        if (m == RunMode.ADB) {
            if (op.isNotBlank()) return
            AppToast.show("等待 Shizuku 授权…")
            ShizukuShell.switchToAdb(ctx) { r ->
                if (r.ok) {
                    curMode = RunMode.ADB
                    onModeChange(RunMode.ADB)
                    AppToast.show("已切到「ADB 模式」：" + r.text)
                } else {
                    AppToast.show(
                        "未切到 ADB 模式，还是「" + curMode.label + "」：" + r.text +
                            "。下一步：" + r.hint
                    )
                }
            }
            return
        }
        curMode = m
        ModeStore.set(ctx, m)
        onModeChange(m)
        AppToast.show("已切到「" + m.label + "」")
    }

    /** 启动失败的一句话原因：先认 state_text 里的「启动失败：…」，退到 BotHost.lastError。 */
    fun failText(): String {
        val fromState = Regex("启动失败\\s*[：:](.+)")
            .find(BotHost.stateText())?.groupValues?.get(1)?.trim().orEmpty()
        return fromState.ifBlank { BotHost.lastError.trim() }
            .ifBlank { "python 未启动，去「日志」页看原因" }.take(40)
    }

    /** 启停收尾，只按真实状态推进：成功 / 失败都落一条 AppToast，别让按钮一直转。 */
    fun reconcile() {
        if (op.isBlank()) return
        val held = System.currentTimeMillis() - opSince
        val st = BotHost.stateText()
        val up = stateUp(st)
        val alive = BotHost.isRunning() || BotService.alive
        when (op) {
            "start" -> when {
                up -> {
                    op = ""
                    AppToast.show("启动成功")
                }
                (st.contains("失败") && held > 1200L) || held > OP_TIMEOUT_MS -> {
                    op = ""
                    AppToast.show("启动失败：" + failText())
                }
            }
            "stop" -> if (held > OP_TIMEOUT_MS || (held >= OP_MIN_VISIBLE_MS && !alive)) {
                op = ""
                // 超时了还活着 = 没停干净，如实说；否则就是停好了
                AppToast.show(if (alive) "停止失败：bot 还在运行" else "已停止")
            }
            "restart" -> if (restartStarted) {
                when {
                    up -> {
                        op = ""
                        AppToast.show("已重启")
                    }
                    (st.contains("失败") && held > 1200L) || held > OP_TIMEOUT_MS -> {
                        op = ""
                        AppToast.show("重启失败：" + failText())
                    }
                }
            }
        }
    }

    // 仅操作进行中且前台 STARTED 时轮询对账（空闲/后台均不跑）
    LaunchedEffect(op, lifecycleOwner) {
        if (op.isBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (op.isNotBlank()) {
                reconcile()
                delay(600L)
            }
        }
    }

    Scaffold(
        containerColor = PanelColors.surface,
        topBar = {
            SecondaryTopBar(
                title = "运行控制",
                subtitle = "现在用 " + curMode.label,
                onBack = onBack,
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = PanelTokens.PageHorizontal,
                end = PanelTokens.PageHorizontal,
                top = PanelTokens.PageTop,
                bottom = PanelTokens.BottomBarSafetyGap,
            ),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(
                PanelTokens.CardSpacing
            ),
        ) {
            item(key = "modes") {
                PanelGroupCard {
                    Text(
                        text = "换完模式需重启服务生效",
                        fontSize = PanelTokens.InfoValueSize,
                        color = PanelColors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(bottom = PanelTokens.ContentGap),
                        style = TextStyle(platformStyle = tight),
                    )
                    RunMode.entries.forEachIndexed { index, m ->
                        PanelChoiceRow(
                            title = m.label,
                            subtitle = m.summary,
                            selected = m == curMode,
                            divider = index != RunMode.entries.lastIndex,
                            onClick = { pick(m) },
                        )
                    }
                }
            }

            item(key = "control") {
                PanelGroupCard {
                    Text(
                        text = "启用中的 bot：" + botCount + " 个",
                        fontSize = PanelTokens.InfoValueSize,
                        color = PanelColors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(bottom = PanelTokens.ButtonRowTopGap),
                        style = TextStyle(platformStyle = tight),
                    )
                    // 按钮行起始对齐、间隔 8dp，不拉满宽度。
                    // 文案跟着操作态走：点了就换字并禁用，结果只由 AppToast 报（看真实状态，不看点击回调）。
                    PanelPillRow(fillWidth = false) {
                        PanelPrimaryButton(
                            text = if (op == "start") "启动中" else "启动",
                            enabled = op.isBlank(),
                            onClick = {
                                if (botCount == 0) {
                                    AppToast.show("未启用任何 bot：可去「Bot」页添加")
                                } else if (op.isBlank()) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    BotHost.init(ctx)
                                    BotService.startByUser(ctx)
                                    op = "start"
                                    opSince = System.currentTimeMillis()
                                }
                            },
                        )
                        PanelSecondaryButton(
                            text = if (op == "stop") "正在停止" else "停止",
                            enabled = op.isBlank(),
                            onClick = {
                                if (op.isBlank()) {
                                    // 同状态页：先写停顿标记再停服务，看门狗才不会拉回
                                    BotService.stopByUser(ctx)
                                    BotHost.stopAll()
                                    op = "stop"
                                    opSince = System.currentTimeMillis()
                                }
                            },
                        )
                        PanelSecondaryButton(
                            text = if (op == "restart") "正在重启" else "重启",
                            enabled = op.isBlank(),
                            onClick = {
                                if (op.isBlank()) {
                                    // 重启也是手动意图：停这一下同样写标记（停的瞬间看门狗不去拉回），
                                    // 800ms 后再清标记拉服务 —— 结束时状态是「用户要它跑」
                                    BotService.stopByUser(ctx)
                                    BotHost.stopAll()
                                    op = "restart"
                                    opSince = System.currentTimeMillis()
                                    restartStarted = false
                                    scope.launch {
                                        delay(800)
                                        BotHost.init(ctx)
                                        BotService.startByUser(ctx)
                                        restartStarted = true
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
