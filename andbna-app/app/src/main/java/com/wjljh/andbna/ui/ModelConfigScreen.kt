package com.wjljh.andbna.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wjljh.andbna.ModelCatalog
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotRestarts
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.LocalAuthManager
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.RuntimeInstaller
import com.wjljh.andbna.local.SecureStore
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelChip
import com.wjljh.andbna.ui.component.PanelEllipsisField
import com.wjljh.andbna.ui.component.PanelIcons
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefDropdownRow
import com.wjljh.andbna.ui.component.PrefFooterHint
import com.wjljh.andbna.ui.component.PrefNote
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.SheetMotion
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet

/**
 * 「模型配置」二级页（设置页那一行进来）。
 *
 * 版式照「关于 / 主题设置」：细线返回箭头 + 大标题一行（同一个顶栏）。
 * 读写分成两步，互不代替：
 *   · 「读取模型」只问接口要列表（[ModelCatalog] 的 GET {base}/v1/models），
 *     拿到了从**底部弹一张选择卡片**（miuix 的 OverlayBottomSheet + BasicComponent 行，不自绘），
 *     选中 → 卡片消失、值填进对应输入框 —— 这一步**不落盘**；
 *   · 「保存」才把地址 / Key / 主模型 / 识图模型一起写进 prefs + localbot/llm.json。
 *
 * 识图模型留空 = 识图沿用主模型：落盘存空串，不在这里复制主模型的名字（复制了以后改主模型就不同步了）。
 *
 * 思考强度同样是「留空 = 请求体不带该字段（平台默认）」：各家取值不一样，所以是下拉候选
 * （与人格选择器同一个 miuix 下拉，末尾还有「自定义…」），真伪由「验证思考强度」发一次最小请求问平台。
 */
@Composable
fun ModelConfigScreen(
    metrics: Metrics,
    onOpenModelExtensions: () -> Unit = {},
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var llmProvider by remember {
        mutableStateOf(BotStore.normalizeLlmProvider(ModelPrefs.read(ctx, "provider")))
    }
    var enabledHttp by remember { mutableStateOf(true) }
    var enabledCodexLocal by remember { mutableStateOf(false) }
    var enabledAgyLocal by remember { mutableStateOf(false) }
    var judgeProvider by remember { mutableStateOf(BotStore.SLOT_PROVIDER_INHERIT) }
    var summaryProvider by remember { mutableStateOf(BotStore.SLOT_PROVIDER_INHERIT) }
    var searchLlmProvider by remember { mutableStateOf(BotStore.SLOT_PROVIDER_INHERIT) }
    var visionProvider by remember { mutableStateOf(BotStore.SLOT_PROVIDER_INHERIT) }
    var localQuotaLimitPercent by remember {
        mutableStateOf(
            ModelPrefs.read(ctx, "local_quota_limit_percent")
                .ifBlank { BotStore.DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT.toString() }
        )
    }
    var localModel by remember { mutableStateOf(ModelPrefs.read(ctx, "local_model")) }
    var localModelCodex by remember { mutableStateOf(ModelPrefs.read(ctx, "local_model_codex")) }
    var localModelAgy by remember { mutableStateOf(ModelPrefs.read(ctx, "local_model_agy")) }
    var localTimeoutSec by remember {
        mutableStateOf(
            ModelPrefs.read(ctx, "local_timeout_sec")
                .ifBlank { BotStore.DEFAULT_LOCAL_TIMEOUT_SEC.toString() }
        )
    }
    // 本地来源状态副标题（IO 线程加载 RuntimeInstaller.status + LocalAuthManager.status）
    var codexStatusSubtitle by remember { mutableStateOf("检测中…") }
    var agyStatusSubtitle by remember { mutableStateOf("检测中…") }

    val enabledSourceKeys = buildList {
        if (enabledHttp) add(BotStore.DEFAULT_LLM_PROVIDER)
        if (enabledCodexLocal) add(LocalCliRunner.PROVIDER_CODEX)
        if (enabledAgyLocal) add(LocalCliRunner.PROVIDER_AGY)
    }.ifEmpty { listOf(BotStore.DEFAULT_LLM_PROVIDER) }
    val anyLocalEnabled = enabledCodexLocal || enabledAgyLocal

    val mainUsesHttp = llmProvider == BotStore.DEFAULT_LLM_PROVIDER
    val judgeEffProvider = resolveEffectiveSlotProvider(judgeProvider, llmProvider, allowLocal = true)
    val summaryEffProvider = resolveEffectiveSlotProvider(summaryProvider, llmProvider, allowLocal = true)
    val searchEffProvider = resolveEffectiveSlotProvider(searchLlmProvider, llmProvider, allowLocal = true)
    val visionEffProvider = resolveEffectiveSlotProvider(visionProvider, llmProvider, allowLocal = false)
    val anyHttpUsed = mainUsesHttp ||
        judgeEffProvider == BotStore.DEFAULT_LLM_PROVIDER ||
        summaryEffProvider == BotStore.DEFAULT_LLM_PROVIDER ||
        searchEffProvider == BotStore.DEFAULT_LLM_PROVIDER ||
        visionEffProvider == BotStore.DEFAULT_LLM_PROVIDER
    // 只要 HTTP API 已启用，或任意槽位（如主回复本地但识图显式 HTTP）实际需要 HTTP，就保持 HTTP 配置区可用
    val httpActive = enabledHttp || anyHttpUsed

    var api by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_api")) }
    var key by remember { mutableStateOf("") }
    var keyBroken by remember { mutableStateOf(false) }
    var mainModel by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_model")) }
    var visionModel by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_vision_model")) }
    var judgeModel by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_judge_model")) }
    var summaryModel by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_summary_model")) }
    var searchModel by remember { mutableStateOf(ModelPrefs.read(ctx, "llm_search_model")) }
    // 上下文窗口（token）：压缩阈值 = 它的 75%，默认 131072（128K）
    var contextWindow by remember {
        mutableStateOf(ModelPrefs.read(ctx, "llm_context_window").ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW })
    }
    // 联网搜索（DeepSeek 官方 Search / Fetch）：默认开
    var webOn by remember {
        mutableStateOf(ModelPrefs.read(ctx, "web_search_enabled").trim() != "0")
    }
    // 搜索结果人设化加工：默认开（关掉 = 原始列表贴法，便于对比）
    var personaStyle by remember {
        mutableStateOf(ModelPrefs.read(ctx, "search_persona_style").trim() != "0")
    }
    // 让模型自己判断该不该联网查：默认开（关掉 = 只认 #搜/#读 与触发词）
    var autoDecide by remember {
        mutableStateOf(ModelPrefs.read(ctx, "search_auto_decide").trim() != "0")
    }
    // 上下文窗口的「自定义…」：只是把输入框就地摊开，值仍由 contextWindow 持有
    var windowCustom by remember { mutableStateOf(false) }
    // 搜索后端（deepseek / searxng / custom / off）与它的三个字段
    var provider by remember {
        mutableStateOf(ModelPrefs.read(ctx, "search_provider").ifBlank { "deepseek" })
    }
    var searchBase by remember { mutableStateOf(ModelPrefs.read(ctx, "search_base")) }
    var searchFields by remember { mutableStateOf(ModelPrefs.read(ctx, "search_fields")) }
    // 鉴权："" = 跟随默认（deepseek 用 bearer、其它用 none）；密钥类字段与仅在 llm.json 中的本地配置在 IO 加载
    var authMode by remember { mutableStateOf("") }
    var authName by remember { mutableStateOf("") }
    var authValue by remember { mutableStateOf("") }
    var configLoaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val eff = BotStore.readEffectiveLocalConfig(ctx)
            val keyState = ModelPrefs.readKeyState(ctx)
            val authRaw = ModelPrefs.read(ctx, "search_auth")
            LoadedModelConfig(eff, keyState, authRaw)
        }
        val eff = loaded.effectiveLocal
        var nextHttp = eff.enabledHttp
        val nextCodex = eff.enabledCodexLocal
        val nextAgy = eff.enabledAgyLocal
        if (!nextHttp && !nextCodex && !nextAgy) {
            nextHttp = true
        }
        val enabledSet = buildSet {
            if (nextHttp) add(BotStore.DEFAULT_LLM_PROVIDER)
            if (nextCodex) add(LocalCliRunner.PROVIDER_CODEX)
            if (nextAgy) add(LocalCliRunner.PROVIDER_AGY)
        }
        val nextMain = if (eff.provider in enabledSet) {
            eff.provider
        } else {
            enabledSet.first()
        }
        enabledHttp = nextHttp
        enabledCodexLocal = nextCodex
        enabledAgyLocal = nextAgy
        llmProvider = nextMain
        judgeProvider = sanitizeSlotForEnabled(eff.judgeProvider, enabledSet, allowLocal = true)
        summaryProvider = sanitizeSlotForEnabled(eff.summaryProvider, enabledSet, allowLocal = true)
        searchLlmProvider = sanitizeSlotForEnabled(eff.searchLlmProvider, enabledSet, allowLocal = true)
        visionProvider = sanitizeSlotForEnabled(eff.visionProvider, enabledSet, allowLocal = false)
        localQuotaLimitPercent = eff.localQuotaLimitPercent.toString()
        localModel = eff.localModel
        localModelCodex = eff.localModelCodex
        localModelAgy = eff.localModelAgy
        localTimeoutSec = eff.localTimeoutSec.toString()
        key = loaded.keyState.plain
        keyBroken = loaded.keyState.broken
        authMode = authModeOf(loaded.searchAuthRaw)
        authName = authNameOf(loaded.searchAuthRaw)
        authValue = authValueOf(loaded.searchAuthRaw)
        configLoaded = true
    }

    // 独立 IO 协程探测本地 CLI 安装与登录状态（进入页面与返回页面时刷新），不阻塞配置加载与保存按钮
    var probingLocalStatus by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (!probingLocalStatus) {
            probingLocalStatus = true
            scope.launch {
                try {
                    val (codexSub, agySub) = withContext(Dispatchers.IO) {
                        val rtObj = runCatching { JSONObject(RuntimeInstaller.status(ctx)) }.getOrNull()
                        val codexBinOk = rtObj?.optBoolean("codexInstalled", false)
                        val agyBinOk = rtObj?.optBoolean("agyInstalled", false)
                        coroutineScope {
                            val codexDeferred = async {
                                if (codexBinOk == false) {
                                    "未安装"
                                } else {
                                    probeLocalSourceStatus(LocalCliRunner.PROVIDER_CODEX)
                                }
                            }
                            val agyDeferred = async {
                                if (agyBinOk == false) {
                                    "未安装"
                                } else {
                                    probeLocalSourceStatus(LocalCliRunner.PROVIDER_AGY)
                                }
                            }
                            codexDeferred.await() to agyDeferred.await()
                        }
                    }
                    codexStatusSubtitle = codexSub
                    agyStatusSubtitle = agySub
                } finally {
                    probingLocalStatus = false
                }
            }
        }
        onPauseOrDispose {}
    }
    // 老配置可能存过大写（显示值）：预设项一律归一到小写发送值，自定义值原样保留
    var effort by remember {
        mutableStateOf(
            ModelPrefs.read(ctx, "llm_reasoning_effort").trim().let {
                if (effortPresetIndex(it) >= 0) it.lowercase() else it
            },
        )
    }
    // 「自定义…」：只是把输入框就地摊开，值仍由 effort 持有
    var customOpen by remember { mutableStateOf(false) }

    val effortTrim = effort.trim()
    val presetAt = effortPresetIndex(effortTrim)
    val customShown = customOpen || (effortTrim.isNotEmpty() && presetAt < 0)
    // 列表选中项：空 = 第一项「不指定」，预设值 = 顺位，其余（default 之类）= 末尾「自定义…」
    val effortIndex = when {
        customShown -> EFFORT_ITEMS.lastIndex
        effortTrim.isEmpty() -> 0
        else -> presetAt + 1
    }

    // 验证思考强度：结论走 AppToast，可展开详情还能在这里看（完整响应在日志里，前缀「思考强度验证：」）
    var verifyBusy by remember { mutableStateOf(false) }
    var verifyDetail by remember { mutableStateOf("") }
    var verifyOpen by remember { mutableStateOf(false) }

    // busy: 正在读哪一路（"" 表示空闲）；sheetFor: 卡片为哪一路弹着
    // 结果反馈一律走 AppToast：页内不再留提示条
    var busy by remember { mutableStateOf("") }
    var sheetFor by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }

    fun readInto(target: String) {
        if (!httpActive) {
            AppToast.show("未启用 HTTP API，无法读取 HTTP 模型")
            return
        }
        if (api.isBlank() || key.isBlank()) {
            AppToast.show("先填「接口地址」和「API Key」，再读取模型")
            return
        }
        busy = target
        scope.launch {
            val out = withContext(Dispatchers.IO) { ModelCatalog.fetch(api, key) }
            busy = ""
            if (!httpActive) {
                models = emptyList()
                sheetFor = ""
                return@launch
            }
            if (out.ok) {
                models = out.models
                sheetFor = target
            } else {
                models = emptyList()
                sheetFor = ""
                AppToast.show("没读到模型：" + out.error + "，地址和 Key 再核一遍")
            }
        }
    }

    fun toggleSource(sourceKey: String, checked: Boolean) {
        if (checked) {
            when (sourceKey) {
                BotStore.DEFAULT_LLM_PROVIDER -> enabledHttp = true
                LocalCliRunner.PROVIDER_CODEX -> enabledCodexLocal = true
                LocalCliRunner.PROVIDER_AGY -> enabledAgyLocal = true
            }
            AppToast.show("已启用「${llmProviderLabel(sourceKey)}」，点保存才落盘")
            return
        }
        val nextHttp = if (sourceKey == BotStore.DEFAULT_LLM_PROVIDER) false else enabledHttp
        val nextCodex = if (sourceKey == LocalCliRunner.PROVIDER_CODEX) false else enabledCodexLocal
        val nextAgy = if (sourceKey == LocalCliRunner.PROVIDER_AGY) false else enabledAgyLocal
        val remaining = buildList {
            if (nextHttp) add(BotStore.DEFAULT_LLM_PROVIDER)
            if (nextCodex) add(LocalCliRunner.PROVIDER_CODEX)
            if (nextAgy) add(LocalCliRunner.PROVIDER_AGY)
        }
        if (remaining.isEmpty()) {
            AppToast.show("至少保留一个已启用的模型来源")
            return
        }
        enabledHttp = nextHttp
        enabledCodexLocal = nextCodex
        enabledAgyLocal = nextAgy

        var mainSwitched = false
        if (llmProvider == sourceKey) {
            llmProvider = remaining.first()
            mainSwitched = true
        }
        var slotsReset = false
        if (judgeProvider == sourceKey) {
            judgeProvider = BotStore.SLOT_PROVIDER_INHERIT
            slotsReset = true
        }
        if (summaryProvider == sourceKey) {
            summaryProvider = BotStore.SLOT_PROVIDER_INHERIT
            slotsReset = true
        }
        if (searchLlmProvider == sourceKey) {
            searchLlmProvider = BotStore.SLOT_PROVIDER_INHERIT
            slotsReset = true
        }
        if (visionProvider == sourceKey) {
            visionProvider = BotStore.SLOT_PROVIDER_INHERIT
            slotsReset = true
        }
        if (!nextHttp) {
            sheetFor = ""
            models = emptyList()
            verifyDetail = ""
            verifyOpen = false
        }
        val closedLabel = llmProviderLabel(sourceKey)
        val toast = when {
            mainSwitched && slotsReset ->
                "已关闭「$closedLabel」，主回复来源已自动改为「${llmProviderLabel(llmProvider)}」，相关槽位已改回跟随主来源"
            mainSwitched ->
                "已关闭「$closedLabel」，主回复来源已自动改为「${llmProviderLabel(llmProvider)}」"
            slotsReset ->
                "已关闭「$closedLabel」，相关槽位已改回跟随主来源"
            else ->
                "已关闭「$closedLabel」，点保存才落盘"
        }
        AppToast.show(toast)
    }

    fun adjustQuotaLimit(delta: Int) {
        val cur = (localQuotaLimitPercent.trim().toIntOrNull() ?: BotStore.DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT)
            .coerceIn(BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT, BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT)
        val next = (cur + delta).coerceIn(
            BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT,
            BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT,
        )
        localQuotaLimitPercent = next.toString()
    }

    fun save() {
        if (!configLoaded || saving) return
        val resolvedTimeout = (localTimeoutSec.trim().toIntOrNull() ?: BotStore.DEFAULT_LOCAL_TIMEOUT_SEC)
            .coerceIn(BotStore.MIN_LOCAL_TIMEOUT_SEC, BotStore.MAX_LOCAL_TIMEOUT_SEC)
        localTimeoutSec = resolvedTimeout.toString()
        val resolvedQuotaLimit = (localQuotaLimitPercent.trim().toIntOrNull()
            ?: BotStore.DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT)
            .coerceIn(BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT, BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT)
        localQuotaLimitPercent = resolvedQuotaLimit.toString()

        val snapEnabledHttp = enabledHttp
        val snapEnabledCodex = enabledCodexLocal
        val snapEnabledAgy = enabledAgyLocal
        val snapProvider = llmProvider
        val snapJudgeProvider = judgeProvider
        val snapSummaryProvider = summaryProvider
        val snapSearchLlmProvider = searchLlmProvider
        val snapVisionProvider = visionProvider
        val snapLocalModel = localModel
        val snapLocalModelCodex = localModelCodex
        val snapLocalModelAgy = localModelAgy
        val snapIsLocal = snapProvider != BotStore.DEFAULT_LLM_PROVIDER
        val snapApi = api
        val snapKey = key.trim()
        val snapMainModel = mainModel
        val snapVision = visionModel
        val snapJudge = judgeModel
        val snapSummary = summaryModel
        val snapSearch = searchModel
        val snapWindow = contextWindow
        val snapWeb = webOn
        val snapPersonaStyle = personaStyle
        val snapAutoDecide = autoDecide
        val snapEffort = effort
        val snapSearchProvider = provider
        val snapSearchBase = searchBase
        val snapSearchAuth = authWire(authMode, authName, authValue, provider)
        val snapSearchFields = searchFields

        saving = true
        scope.launch {
            try {
                // 保存（含 Keystore 加密、prefs 写盘、llm.json 合并写与 fsync）全放 IO 线程，避免卡主线程
                val outcome = withContext(Dispatchers.IO) {
                    val wasPendingSync = ModelPrefs.isPendingRuntimeSync(ctx)
                    val before = ModelPrefs.snapshot(ctx)
                    val writeOk = ModelPrefs.save(
                        ctx,
                        llmProvider = snapProvider,
                        enabledHttp = snapEnabledHttp,
                        enabledCodexLocal = snapEnabledCodex,
                        enabledAgyLocal = snapEnabledAgy,
                        judgeProvider = snapJudgeProvider,
                        summaryProvider = snapSummaryProvider,
                        searchLlmProvider = snapSearchLlmProvider,
                        visionProvider = snapVisionProvider,
                        localQuotaLimitPercent = resolvedQuotaLimit,
                        localModel = snapLocalModel,
                        localModelCodex = snapLocalModelCodex,
                        localModelAgy = snapLocalModelAgy,
                        localTimeoutSec = resolvedTimeout,
                        api = snapApi, key = snapKey, model = snapMainModel, vision = snapVision,
                        judge = snapJudge, summary = snapSummary, search = snapSearch,
                        window = snapWindow, web = snapWeb, personaStyle = snapPersonaStyle,
                        autoDecide = snapAutoDecide, effort = snapEffort,
                        searchProvider = snapSearchProvider, searchBase = snapSearchBase,
                        searchAuth = snapSearchAuth,
                        searchFields = snapSearchFields,
                    )
                    val broken = ModelPrefs.readKeyState(ctx).broken
                    if (!writeOk) {
                        SaveModelOutcome(ok = false, pushOk = false, keyBroken = broken, restarted = 0)
                    } else {
                        val changed = ModelPrefs.snapshot(ctx) != before
                        // 保存成功后保证同步到运行中的 Python（即使本次 prefs 快照相同也推一次），
                        // 防止上次写 llm.json 失败后原样重试时运行时永久残留旧来源/额度。
                        val pushOk = if (BotHost.pythonReady) {
                            BotHost.pushRuntimeConfig(ctx)
                        } else {
                            true
                        }
                        ModelPrefs.setPendingRuntimeSync(ctx, !pushOk)
                        val restarted = if (pushOk && (changed || wasPendingSync)) {
                            // 全局配置：所有启用中的 bot 都要重连（Key / 模型名只在进程内存里，光重启不够）
                            BotRestarts.requestAllEnabled(ctx, "模型配置保存")
                        } else {
                            0
                        }
                        SaveModelOutcome(ok = true, pushOk = pushOk, keyBroken = broken, restarted = restarted)
                    }
                }
                keyBroken = outcome.keyBroken
                if (!outcome.ok) {
                    AppToast.show("保存失败：写入 llm.json 失败，配置未同步，未触发重启")
                    return@launch
                }
                if (!outcome.pushOk) {
                    AppToast.show("已保存文件，但同步运行时配置失败，请重试保存")
                    return@launch
                }
                val summaryToast = if (snapIsLocal) {
                    "已保存 · 主回复 " + llmProviderLabel(snapProvider) +
                        " · 超时 " + resolvedTimeout + " 秒" +
                        if (resolvedQuotaLimit > 0) " · 额度上限 ${resolvedQuotaLimit}%" else ""
                } else {
                    "已保存 · 主模型 " + snapMainModel.trim().ifBlank { "deepseek-chat" } +
                        " · 窗口 " + snapWindow.trim().ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW } +
                        (if (snapWeb) " · 联网开" else " · 联网关")
                }
                AppToast.show(
                    summaryToast + if (outcome.restarted > 0) "，在重启 " + outcome.restarted + " 个 bot…" else ""
                )
            } finally {
                saving = false
            }
        }
    }

    /** 验证思考强度：用当前配置发一次最小请求（留空也照发，那就是平台默认行为）。 */
    fun runVerify() {
        if (!httpActive) {
            AppToast.show("未启用 HTTP API，不支持验证 HTTP 思考强度")
            return
        }
        if (api.isBlank() || key.isBlank()) {
            AppToast.show("先填「接口地址」和「API Key」，再验证思考强度")
            return
        }
        if (effort.isBlank()) AppToast.show("未设思考强度，本次按平台默认验")
        verifyBusy = true
        verifyDetail = ""
        verifyOpen = false
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                BotHost.verifyReasoning(
                    ctx, api.trim(), key.trim(),
                    mainModel.trim().ifBlank { "deepseek-chat" }, effort.trim(),
                )
            }
            val o = runCatching { JSONObject(raw) }.getOrNull()
            verifyBusy = false
            if (!httpActive) return@launch
            AppToast.show(
                o?.optString("line").orEmpty().ifBlank { "未验出结果：接口一个结论都没回" }
            )
            verifyDetail = o?.optString("detail").orEmpty()
        }
    }

    fun pick(name: String) {
        when (sheetFor) {
            "main" -> mainModel = name
            "vision" -> visionModel = name
            "judge" -> judgeModel = name
            "summary" -> summaryModel = name
            "search" -> searchModel = name
        }
        sheetFor = ""
        AppToast.show("已填入「" + name + "」，点保存后落盘")
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = "模型配置",
        onBack = onBack,
    ) {
        // ① 模型来源独立卡片：三路并存，各自独立开关 + 状态副标题 + 本地额度上限
        val httpConfigured = api.isNotBlank() && (key.isNotBlank() || keyBroken)
        val httpStatusSubtitle = if (httpConfigured) {
            "已配置（${mainModel.trim().ifBlank { "deepseek-chat" }}）"
        } else {
            "未配置"
        }
        val parsedQuota = (localQuotaLimitPercent.trim().toIntOrNull()
            ?: BotStore.DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT)
            .coerceIn(BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT, BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT)

        PrefSection(title = "模型来源") {
            PrefSwitchRow(
                title = "HTTP API",
                summary = httpStatusSubtitle,
                checked = enabledHttp,
                onCheckedChange = { toggleSource(BotStore.DEFAULT_LLM_PROVIDER, it) },
            )
            PrefDivider()
            PrefSwitchRow(
                title = "Codex 本地",
                summary = codexStatusSubtitle,
                checked = enabledCodexLocal,
                onCheckedChange = { toggleSource(LocalCliRunner.PROVIDER_CODEX, it) },
            )
            PrefDivider()
            PrefSwitchRow(
                title = "Antigravity 本地",
                summary = agyStatusSubtitle,
                checked = enabledAgyLocal,
                onCheckedChange = { toggleSource(LocalCliRunner.PROVIDER_AGY, it) },
            )
            PrefDivider()
            PrefArrowRow(
                title = "模型拓展",
                summary = "查看安装、登录状态或测试连通",
                icon = PanelIcons.Layers,
                onClick = onOpenModelExtensions,
            )
            PrefDivider()
            PrefBasicRow(
                title = "本地额度上限",
                summary = if (parsedQuota == 0) "当前不限（0%）"
                else "5 小时窗口已用 ≥ ${parsedQuota}% 时不再调用",
                endText = if (parsedQuota == 0) "不限" else "${parsedQuota}%",
            )
            PrefCardContent {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PanelChip(
                        text = "-10%",
                        onClick = { adjustQuotaLimit(-10) },
                    )
                    PanelEllipsisField(
                        value = localQuotaLimitPercent,
                        onValueChange = { v ->
                            val digits = v.filter { it.isDigit() }.take(3)
                            val clamped = digits.toIntOrNull()?.coerceIn(0, 100)?.toString() ?: ""
                            localQuotaLimitPercent = if (digits.isEmpty()) "" else clamped
                        },
                        hint = "0",
                        label = "上限比例（0~100%）",
                        mono = false,
                        modifier = Modifier.weight(1f),
                    )
                    PanelChip(
                        text = "+10%",
                        onClick = { adjustQuotaLimit(10) },
                    )
                }
            }
            PrefNote(
                text = "本地 CLI 调用前检查 5 小时窗口；已用超过该比例就不再调用（0 = 不限）",
            )
        }

        // ② 来源分配：主回复来源 + 4 个槽位来源（判定 / 摘要 / 搜索-LLM / 识图）+ 本地 CLI 参数
        val mainSourceLabels = enabledSourceKeys.map { llmProviderLabel(it) }
        val mainSourceIndex = enabledSourceKeys.indexOf(llmProvider).coerceAtLeast(0)

        val generalSlotKeys = buildList {
            add(BotStore.SLOT_PROVIDER_INHERIT)
            addAll(enabledSourceKeys)
            add(BotStore.SLOT_PROVIDER_OFF)
        }
        val generalSlotLabels = generalSlotKeys.map { slotProviderLabel(it) }

        val visionSlotKeys = buildList {
            add(BotStore.SLOT_PROVIDER_INHERIT)
            if (enabledHttp) add(BotStore.DEFAULT_LLM_PROVIDER)
            add(BotStore.SLOT_PROVIDER_OFF)
        }
        val visionSlotLabels = visionSlotKeys.map { slotProviderLabel(it) }

        PrefSection(title = "来源分配") {
            PrefDropdownRow(
                title = "主回复来源",
                summary = llmProviderSummary(llmProvider),
                items = mainSourceLabels,
                selectedIndex = mainSourceIndex,
                onSelectedIndexChange = { i ->
                    val next = enabledSourceKeys[i]
                    llmProvider = next
                    AppToast.show("主回复来源已选「" + mainSourceLabels[i] + "」，点保存才落盘")
                },
            )
            PrefDivider()
            PrefDropdownRow(
                title = "判定来源",
                summary = slotProviderSummary(judgeProvider, llmProvider, allowLocal = true),
                items = generalSlotLabels,
                selectedIndex = generalSlotKeys.indexOf(judgeProvider).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    judgeProvider = generalSlotKeys[i]
                    AppToast.show("判定来源已选「" + generalSlotLabels[i] + "」，点保存才落盘")
                },
            )
            PrefDropdownRow(
                title = "摘要来源",
                summary = slotProviderSummary(summaryProvider, llmProvider, allowLocal = true),
                items = generalSlotLabels,
                selectedIndex = generalSlotKeys.indexOf(summaryProvider).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    summaryProvider = generalSlotKeys[i]
                    AppToast.show("摘要来源已选「" + generalSlotLabels[i] + "」，点保存才落盘")
                },
            )
            PrefDropdownRow(
                title = "搜索-LLM 来源",
                summary = slotProviderSummary(searchLlmProvider, llmProvider, allowLocal = true),
                items = generalSlotLabels,
                selectedIndex = generalSlotKeys.indexOf(searchLlmProvider).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    searchLlmProvider = generalSlotKeys[i]
                    AppToast.show("搜索-LLM 来源已选「" + generalSlotLabels[i] + "」，点保存才落盘")
                },
            )
            PrefDropdownRow(
                title = "识图来源",
                summary = slotProviderSummary(visionProvider, llmProvider, allowLocal = false),
                items = visionSlotLabels,
                selectedIndex = visionSlotKeys.indexOf(visionProvider).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    visionProvider = visionSlotKeys[i]
                    AppToast.show("识图来源已选「" + visionSlotLabels[i] + "」，点保存才落盘")
                },
            )
            if (anyLocalEnabled) {
                PrefDivider()
                PrefCardContent {
                    PanelEllipsisField(
                        value = localModelCodex,
                        onValueChange = { localModelCodex = it },
                        hint = "留空沿用「本地模型」或 CLI 默认",
                        label = "Codex 本地模型",
                        mono = false,
                    )
                    PanelEllipsisField(
                        value = localModelAgy,
                        onValueChange = { localModelAgy = it },
                        hint = "留空沿用「本地模型」或 CLI 默认",
                        label = "Antigravity 本地模型",
                        mono = false,
                    )
                    PanelEllipsisField(
                        value = localModel,
                        onValueChange = { localModel = it },
                        hint = "留空使用 CLI 默认",
                        label = "本地模型（可选）",
                        mono = false,
                    )
                    PanelEllipsisField(
                        value = localTimeoutSec,
                        onValueChange = { v -> localTimeoutSec = v.filter { it.isDigit() }.take(3) },
                        hint = BotStore.DEFAULT_LOCAL_TIMEOUT_SEC.toString(),
                        label = "本地超时时间（秒）",
                        mono = false,
                    )
                }
            }
        }

        // ③ HTTP 主模型（仅启用本地 CLI 且无槽位使用 HTTP 时折叠，不丢已填配置）
        PrefSection(title = "主模型") {
            if (!httpActive) {
                PrefBasicRow(
                    title = "HTTP 主模型",
                    summary = "仅启用本地 CLI 时不适用，原有配置会保留",
                    enabled = false,
                )
            } else {
                if (!mainUsesHttp) {
                    PrefNote(
                        text = "当前主回复走「${llmProviderLabel(llmProvider)}」，此处主模型作为 HTTP 槽位留空时的回退值",
                        color = PanelColors.primary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                PrefCardContent {
                    PanelEllipsisField(
                        value = mainModel,
                        onValueChange = { mainModel = it },
                        hint = "deepseek-chat",
                        mono = false,
                    )
                    PanelPillRow {
                        PanelPrimaryButton(
                            text = if (busy == "main") "读取中…" else "读取模型",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = busy.isEmpty(),
                            onClick = { readInto("main") },
                        )
                    }
                }
            }
        }

        // ④ 接口：地址 + Key（未启用 HTTP API 且无槽位走 HTTP 时折叠，不丢已填 HTTP 配置）
        PrefSection(title = "接口") {
            if (!httpActive) {
                PrefBasicRow(
                    title = "接口地址与 API Key",
                    summary = "仅启用本地 CLI 时不适用，原有配置会保留",
                    enabled = false,
                )
            } else {
                PrefCardContent {
                    PanelEllipsisField(
                        value = api,
                        onValueChange = { api = it },
                        hint = "https://api.deepseek.com",
                        label = "接口地址",
                    )
                    PanelEllipsisField(
                        value = key,
                        onValueChange = { key = it },
                        hint = "sk-…",
                        secret = true,
                        label = "API Key",
                    )
                }
                if (keyBroken && key.isBlank()) {
                    PrefNote(text = "原密钥暂时解不开，留空将保留原密文")
                }
            }
        }

        // ⑤ 四个槽位模型：识图 / 判定 / 摘要 / 搜索。兼容主回复本地但部分槽位显式 HTTP 的混合模式。
        PrefSection(title = "其他模型") {
            if (!httpActive) {
                PrefBasicRow(
                    title = "识图 / 判定 / 摘要 / 搜索模型",
                    summary = "仅启用本地 CLI 时不适用，原有 HTTP 槽位配置会保留",
                    enabled = false,
                )
            } else {
                PrefCardContent {
                    SlotBlock(
                        title = "识图模型",
                        help = slotModelHelp("留空则沿用主模型", visionEffProvider),
                        value = visionModel,
                        main = mainModel,
                        busy = busy == "vision",
                        anyBusy = busy.isNotEmpty(),
                        onValueChange = { visionModel = it },
                        onRead = { readInto("vision") },
                    )
                }
                PrefDivider()
                PrefCardContent {
                    SlotBlock(
                        title = "判定模型",
                        help = slotModelHelp("留空则沿用主模型", judgeEffProvider),
                        value = judgeModel,
                        main = mainModel,
                        busy = busy == "judge",
                        anyBusy = busy.isNotEmpty(),
                        onValueChange = { judgeModel = it },
                        onRead = { readInto("judge") },
                    )
                }
                PrefDivider()
                PrefCardContent {
                    SlotBlock(
                        title = "摘要模型",
                        help = slotModelHelp("留空则沿用主模型", summaryEffProvider),
                        value = summaryModel,
                        main = mainModel,
                        busy = busy == "summary",
                        anyBusy = busy.isNotEmpty(),
                        onValueChange = { summaryModel = it },
                        onRead = { readInto("summary") },
                    )
                }
                PrefDivider()
                PrefCardContent {
                    SlotBlock(
                        title = "搜索模型",
                        help = slotModelHelp("留空则沿用主模型，#搜 / #读 转述靠它", searchEffProvider),
                        value = searchModel,
                        main = mainModel,
                        busy = busy == "search",
                        anyBusy = busy.isNotEmpty(),
                        onValueChange = { searchModel = it },
                        onRead = { readInto("search") },
                    )
                }
            }
        }

        // ⑥ 思考强度：点一行 → 弹列表面板（未启用 HTTP API 时折叠）
        PrefSection(title = "思考强度") {
            if (!httpActive) {
                PrefBasicRow(
                    title = "思考强度与验证",
                    summary = "仅启用本地 CLI 时不适用（仅 HTTP 接口支持）",
                    enabled = false,
                )
            } else {
                PrefDropdownRow(
                    title = "取值",
                    // 不指定 = 请求体里不带 reasoning_effort（用平台默认），右侧直接显示选中项
                    summary = if (effortTrim.isEmpty()) "不带这个字段"
                    else "发出去的是 " + effortTrim,
                    items = EFFORT_ITEMS,
                    selectedIndex = effortIndex,
                    onSelectedIndexChange = { i ->
                        verifyDetail = ""
                        verifyOpen = false
                        when {
                            // 「自定义…」只是就地摊开输入框，不改当前值
                            i == EFFORT_ITEMS.lastIndex -> {
                                customOpen = true
                                AppToast.show("各家取值不同，比如 default，填完点确定")
                            }
                            i == 0 -> {
                                customOpen = false
                                effort = ""
                                AppToast.show("选了不指定，请求里不带 reasoning_effort")
                            }
                            else -> {
                                customOpen = false
                                // 显示大写，存/发小写（协议要的就是小写）
                                effort = effortWire(EFFORT_DISPLAYS[i - 1])
                                AppToast.show(
                                    "已选「" + EFFORT_DISPLAYS[i - 1] +
                                        "」，发送值 " + effort + "，点保存才落盘"
                                )
                            }
                        }
                    },
                )
                // 大写只用于显示：这里把真正会发出去的值写死给用户看，免得以为发了 Upper
                PrefNote(
                    text = if (effortTrim.isEmpty())
                        "这次不带 reasoning_effort，按平台默认"
                    else "这次发出去的是 " + effortTrim + "，大写只是显示",
                    color = PanelColors.primary,
                )
                if (customShown) {
                    PrefCardContent {
                        PanelEllipsisField(
                            value = effort,
                            onValueChange = { effort = it },
                            hint = "填任意值，例如 default",
                            label = "自定义思考强度",
                            mono = false,
                        )
                        PanelChip(
                            text = "确定",
                            onClick = { customOpen = false },
                        )
                    }
                }
                PrefNote(
                    text = "官方 DeepSeek 可选 None / Minimal / Low / Medium / High / " +
                        "Xhigh / Ultra / Max",
                )
                PrefCardContent {
                    PanelPillRow {
                        PanelPrimaryButton(
                            text = if (verifyBusy) "验证中…" else "验证思考强度",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !verifyBusy && busy.isEmpty(),
                            onClick = { runVerify() },
                        )
                    }
                    if (verifyDetail.isNotBlank()) {
                        PanelChip(
                            text = if (verifyOpen) "收起详情" else "展开详情",
                            onClick = { verifyOpen = !verifyOpen },
                        )
                        if (verifyOpen) {
                            Text(
                                text = verifyDetail,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = PanelColors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }

        // ⑤ 上下文窗口（token）：与思考强度同一套「点一行 → 弹列表」样式
        val winPreset = WINDOW_PRESETS.indexOfFirst { it.second == contextWindow.trim() }
        val winCustomShown = windowCustom || winPreset < 0
        PrefSection(title = "上下文窗口") {
            PrefDropdownRow(
                title = "取值",
                summary = if (winCustomShown)
                    "自定义 " + contextWindow.trim().ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW }
                else "现在 " + WINDOW_PRESETS[winPreset].first +
                    " · " + WINDOW_PRESETS[winPreset].second,
                items = WINDOW_ITEMS,
                selectedIndex = if (winCustomShown) WINDOW_ITEMS.lastIndex else winPreset,
                onSelectedIndexChange = { i ->
                    if (i == WINDOW_ITEMS.lastIndex) {
                        windowCustom = true
                        AppToast.show("各家上限不同，64K~1M 常见，填完点保存")
                    } else {
                        windowCustom = false
                        contextWindow = WINDOW_PRESETS[i].second
                        AppToast.show(
                            "已选「" + WINDOW_PRESETS[i].first + "」，" +
                                WINDOW_PRESETS[i].second + " tokens，点保存才落盘"
                        )
                    }
                },
            )
            if (winCustomShown) {
                PrefCardContent {
                    PanelEllipsisField(
                        value = contextWindow,
                        onValueChange = { contextWindow = it },
                        hint = BotStore.DEFAULT_CONTEXT_WINDOW,
                        mono = false,
                    )
                    PanelChip(text = "确定", onClick = { windowCustom = false })
                }
            }
            val win = contextWindow.trim().toLongOrNull()
                ?: BotStore.DEFAULT_CONTEXT_WINDOW.toLong()
            PrefNote(
                text = "单位 token，默认 131072（128K）。估到 " + (win * 75 / 100) +
                    " tokens 才压旧对话，填大了也不多花钱。",
            )
        }

        // ⑥ 联网：搜索后端可换（DeepSeek 官方 / SearXNG / 自定义 JSON / 关）
        PrefSection(title = "联网搜索") {
            PrefSwitchRow(
                title = "联网搜索",
                summary = if (webOn) "开启 · #搜 / #读 和自动搜索都能用"
                else "关闭就完全不出网",
                checked = webOn,
                onCheckedChange = { webOn = it },
            )
            // 搜索服务：与「思考强度」同一个弹出列表样式
            PrefDropdownRow(
                title = "搜索服务",
                summary = providerLabel(provider) +
                    if (provider == "deepseek") " · 用主模型 Key 调 /v1/tools"
                    else if (provider == "off") "" else " · " +
                        searchBase.ifBlank { "还未填地址" },
                items = PROVIDER_LABELS,
                selectedIndex = PROVIDERS.indexOf(provider).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    provider = PROVIDERS[i]
                    AppToast.show("搜索服务已选「" + PROVIDER_LABELS[i] + "」，点保存才落盘")
                },
            )
            if (provider == "searxng" || provider == "custom") {
                PrefCardContent {
                    PanelEllipsisField(
                        value = searchBase,
                        onValueChange = { searchBase = it },
                        hint = if (provider == "searxng") "https://searx.example.com"
                        else "https://api.example.com/search?q={query}",
                        label = "搜索地址",
                        mono = true,
                    )
                }
                PrefDropdownRow(
                    title = "鉴权",
                    summary = AUTH_LABELS[AUTH_MODES.indexOf(authModeCoerced(authMode, provider))],
                    items = AUTH_LABELS,
                    selectedIndex = AUTH_MODES.indexOf(authModeCoerced(authMode, provider))
                        .coerceAtLeast(0),
                    onSelectedIndexChange = { i ->
                        authMode = AUTH_MODES[i]
                        AppToast.show("鉴权已选「" + AUTH_LABELS[i] + "」，点保存才落盘")
                    },
                )
                if (authModeCoerced(authMode, provider) == "header") {
                    PrefCardContent {
                        PanelEllipsisField(
                            value = authName, onValueChange = { authName = it },
                            hint = "X-API-Key", label = "Header 名", mono = true,
                        )
                        PanelEllipsisField(
                            value = authValue, onValueChange = { authValue = it },
                            hint = "值，不进日志", label = "Header 值", secret = true,
                        )
                    }
                }
            }
            if (provider == "custom") {
                PrefCardContent {
                    PanelEllipsisField(
                        value = searchFields,
                        onValueChange = { searchFields = it },
                        hint = "results[].title,url,summary",
                        label = "结果字段路径",
                        mono = true,
                    )
                }
            }
            PrefDivider()
            PrefSwitchRow(
                title = "模型自己判断是否需要",
                summary = if (autoDecide)
                    "开启 · 拿不准就先搜再答，最多 5 次"
                else "关闭 · 只有 #搜 / #读 和几个触发词才联网",
                checked = autoDecide,
                onCheckedChange = { autoDecide = it },
            )
            PrefSwitchRow(
                title = "搜索结果人设化回答",
                summary = if (personaStyle)
                    "开启 · 搜完按人格说一段，最多带 1 条链接"
                else "关闭 · 原始列表，标题摘要加链接逐条贴",
                checked = personaStyle,
                onCheckedChange = { personaStyle = it },
            )
            PrefNote(
                text = "不用打前缀：拿不准它就自己搜。" +
                    "#搜 / #读 只有主人能用。" +
                    "中转站一般没有 /v1/tools，改用 SearXNG 或自定义。" +
                    "#读 只有 DeepSeek 官方能抓。" +
                    "DeepSeek 官方计费：按 token 计费。",
            )
        }

        // ⑦ 保存：只在这里落盘（先读取后保存的顺序也成立）。
        //    按钮自己就有软底，不再给它套一层卡。
        PanelPrimaryButton(
            text = when {
                !configLoaded -> "加载中…"
                saving -> "保存中…"
                else -> "保存"
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = configLoaded && !saving,
            onClick = { save() },
        )
        PrefFooterHint(text = "这一页改完点保存才生效，没保存的不算。")
    }

    // 底部选择卡片：miuix 的 WindowBottomSheet（motion = SheetMotion.Glass）+ miuix 的 BasicComponent 行
    // 常驻组合、靠 show 开关：退出动画要留在组合里才播得完（material3 的 if 包法会直接抽掉）
    ModelPickSheet(
        show = httpActive && sheetFor.isNotBlank(),
        title = when (sheetFor) {
            "vision" -> "选择识图模型"
            "judge" -> "选择判定模型"
            "summary" -> "选择摘要模型"
            "search" -> "选择搜索模型"
            else -> "选择主模型"
        },
        models = models,
        current = when (sheetFor) {
            "vision" -> visionModel
            "judge" -> judgeModel
            "summary" -> summaryModel
            "search" -> searchModel
            else -> mainModel
        },
        onPick = { pick(it) },
        onDismiss = { sheetFor = "" },
    )
}

/**
 * 一个模型槽位（识图 / 判定 / 摘要 / 搜索）在「其他模型」卡里的一段：小标签 + 输入框 +
 * 「当前 → 实际使用」+ 留空说明 + 读取模型。
 *
 * 四个槽位版式完全一致，只有标题与说明不同，所以共用这一个 composable —— 段内**不再套卡**，
 * 段落之间靠 [SlotDivider] 分隔。
 * 「实际使用」那一行就是 Python 侧 _conf_for 的回退结果：留空 → 主模型。
 */
@Composable
private fun SlotBlock(
    title: String,
    help: String,
    value: String,
    main: String,
    busy: Boolean,
    anyBusy: Boolean,
    onValueChange: (String) -> Unit,
    onRead: () -> Unit,
) {
    val cur = value.trim()
    val actual = cur.ifBlank { main.trim().ifBlank { "deepseek-chat" } }
    Text(
        text = title,
        fontSize = PanelTokens.SummarySize,
        fontWeight = FontWeight(550),
        color = PanelColors.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 4.dp),
    )
    PanelEllipsisField(
        value = value,
        onValueChange = onValueChange,
        hint = "留空跟主模型",
        mono = false,
    )
    Text(
        text = "填的是 " + cur.ifBlank { "空着" } + " → 实际用 " + actual,
        fontSize = PanelTokens.SummarySize,
        color = PanelColors.primary,
        modifier = Modifier.padding(start = 4.dp),
    )
    Text(
        text = help,
        fontSize = PanelTokens.SummarySize,
        color = PanelColors.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 4.dp),
    )
    PanelPillRow(modifier = Modifier.padding(top = 4.dp)) {
        PanelPrimaryButton(
            text = if (busy) "读取中…" else "读取模型",
            modifier = Modifier.fillMaxWidth(),
            enabled = !anyBusy,
            onClick = onRead,
        )
    }
}

/**
 * 从底部弹出的模型选择卡片。
 *
 * 用 miuix 的 WindowBottomSheet + [SheetMotion.Glass]（rc02 起这个参数才有）：进出、拖拽回落、
 * 遮罩淡入淡出全部是库里的预设，这里不自绘卡片形状 / 拖拽 / 遮罩。
 * 里面的候选行仍是 miuix 的 BasicComponent —— 与设置页同一个行样式。
 */
@Composable
private fun ModelPickSheet(
    show: Boolean,
    title: String,
    models: List<String>,
    current: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    WindowBottomSheet(
        show = show,
        onDismissRequest = onDismiss,
        motion = SheetMotion.Glass,
        backgroundColor = MiuixTheme.colorScheme.surface,
    ) {
        Text(
            text = title,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            color = PanelColors.onBackground,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            items(models, key = { it }) { name ->
                BasicComponent(
                    title = name,
                    summary = if (name == current) "现在填的就是它" else null,
                    onClick = { onPick(name) },
                )
            }
        }
    }
}

/**
 * 「思考强度」下拉的候选：第一项是默认（不发送该字段），最后一项是自定义输入。
 *
 * 列表是**显示**用的首字母大写；协议要小写（DeepSeek 官方大小写敏感，实测发 Low 会 422），
 * 所以选中后存的、发的都是小写发送值 —— llm.json 里也是小写，换平台看文件都清楚。
 * 「自定义…」里的字符串原样透传（大小写由用户负责，验证按钮会告诉他平台认不认）。
 */
private val EFFORT_DISPLAYS = listOf("None", "Minimal", "Low", "Medium", "High", "Xhigh", "Ultra", "Max")

/**
 * 上下文窗口的快捷胶囊：显示名 → 填进输入框的值（token）。
 *
 * 只是「帮用户少打字」，点完仍然可以自由输入 —— 不做区间校验、不锁定，
 * 因为各家模型的真实上限差别很大（64K 到 1M），这里给的是常见档位。
 */
private val WINDOW_PRESETS = listOf(
    "64K" to "65536",
    "128K" to "131072",
    "256K" to "262144",
    "512K" to "524288",
    "1M" to "1048576",
)
private val WINDOW_ITEMS = WINDOW_PRESETS.map { it.first } + listOf("自定义…")

/** 模型来源（与 Python 侧 llm.json 的 provider 键一致）。 */
private val LLM_PROVIDERS = listOf(
    BotStore.DEFAULT_LLM_PROVIDER,
    LocalCliRunner.PROVIDER_CODEX,
    LocalCliRunner.PROVIDER_AGY,
)
private val LLM_PROVIDER_LABELS = listOf("HTTP API", "Codex 本地", "Antigravity 本地")

private fun llmProviderLabel(p: String): String {
    val i = LLM_PROVIDERS.indexOf(BotStore.normalizeLlmProvider(p))
    return if (i >= 0) LLM_PROVIDER_LABELS[i] else LLM_PROVIDER_LABELS[0]
}

private fun llmProviderSummary(p: String): String = when (BotStore.normalizeLlmProvider(p)) {
    LocalCliRunner.PROVIDER_CODEX -> "使用手机内本地 Codex CLI"
    LocalCliRunner.PROVIDER_AGY -> "使用手机内本地 Antigravity CLI"
    else -> "使用 OpenAI 兼容 HTTP 接口"
}

private fun slotProviderLabel(v: String): String = when (v) {
    BotStore.SLOT_PROVIDER_INHERIT -> "跟随主来源"
    BotStore.SLOT_PROVIDER_OFF -> "关闭"
    else -> llmProviderLabel(v)
}

private fun resolveEffectiveSlotProvider(slot: String, main: String, allowLocal: Boolean): String {
    val norm = BotStore.normalizeSlotProvider(slot, allowLocal)
    return when (norm) {
        BotStore.SLOT_PROVIDER_INHERIT -> {
            if (!allowLocal && main != BotStore.DEFAULT_LLM_PROVIDER) {
                BotStore.SLOT_PROVIDER_OFF
            } else {
                main
            }
        }
        else -> norm
    }
}

private fun sanitizeSlotForEnabled(slot: String, enabled: Set<String>, allowLocal: Boolean): String {
    val norm = BotStore.normalizeSlotProvider(slot, allowLocal)
    return when (norm) {
        BotStore.SLOT_PROVIDER_INHERIT, BotStore.SLOT_PROVIDER_OFF -> norm
        else -> if (norm in enabled) norm else BotStore.SLOT_PROVIDER_INHERIT
    }
}

private fun slotProviderSummary(slot: String, main: String, allowLocal: Boolean): String = when (slot) {
    BotStore.SLOT_PROVIDER_INHERIT -> {
        if (!allowLocal && main != BotStore.DEFAULT_LLM_PROVIDER) {
            "跟随主来源（本地不支持识图，将视为关闭）"
        } else {
            "跟随主来源（当前：${llmProviderLabel(main)}）"
        }
    }
    BotStore.SLOT_PROVIDER_OFF -> "已关闭该槽位"
    else -> "独立使用 ${llmProviderLabel(slot)}"
}

private fun slotModelHelp(baseHelp: String, effectiveProvider: String): String = when (effectiveProvider) {
    BotStore.DEFAULT_LLM_PROVIDER -> baseHelp
    BotStore.SLOT_PROVIDER_OFF -> "$baseHelp（当前该槽位已关闭）"
    else -> "$baseHelp（当前该槽位走 ${llmProviderLabel(effectiveProvider)}，此 HTTP 模型名暂不生效）"
}

/** IO 线程查询单个本地来源的安装与登录态，返回状态副标题。 */
private fun probeLocalSourceStatus(provider: String): String {
    val obj = runCatching { JSONObject(LocalAuthManager.status(provider)) }.getOrNull()
        ?: return "无法确认"
    if (!obj.optBoolean("installed", false)) return "未安装"
    val authState = obj.optString("authState", LocalAuthManager.AUTH_STATE_UNKNOWN)
    return when {
        obj.optBoolean("loggedIn", false) || authState == LocalAuthManager.AUTH_STATE_LOGGED_IN -> "已安装 · 已登录"
        authState == LocalAuthManager.AUTH_STATE_NOT_LOGGED_IN -> "已安装 · 未登录"
        else -> "无法确认"
    }
}

/** 搜索后端（与 Python 侧 _SEARCH_PROVIDERS 一致）。 */
private val PROVIDERS = listOf("deepseek", "searxng", "custom", "off")
private val PROVIDER_LABELS = listOf(
    "DeepSeek 官方", "SearXNG 自建", "自定义 JSON 接口", "关闭，不联网",
)

private fun providerLabel(p: String): String {
    val i = PROVIDERS.indexOf(p)
    return if (i >= 0) PROVIDER_LABELS[i] else PROVIDER_LABELS[0]
}

/** 鉴权：none / bearer（用主模型 Key）/ header:Name=Value。 */
private val AUTH_MODES = listOf("none", "bearer", "header")
private val AUTH_LABELS = listOf("无", "Bearer 用主模型 Key", "自定义 Header…")

/** 空串 = 跟随后端默认：DeepSeek 官方用 bearer，其它用 none。 */
private fun authModeCoerced(mode: String, provider: String): String = when {
    mode == "none" || mode == "bearer" || mode == "header" -> mode
    provider == "deepseek" -> "bearer"
    else -> "none"
}

private fun authModeOf(raw: String): String = when {
    raw.startsWith("header:") -> "header"
    raw.equals("none", true) -> "none"
    raw.equals("bearer", true) -> "bearer"
    else -> ""
}

private fun authNameOf(raw: String): String {
    if (!raw.startsWith("header:") || !raw.contains("=")) return ""
    return raw.removePrefix("header:").substringBefore("=").trim()
}

private fun authValueOf(raw: String): String {
    if (!raw.startsWith("header:") || !raw.contains("=")) return ""
    return raw.removePrefix("header:").substringAfter("=").trim()
}

/** 存进 llm.json 的 search_auth：header 模式下把名与值拼成 header:Name=Value。 */
private fun authWire(mode: String, name: String, value: String, provider: String): String {
    val m = authModeCoerced(mode, provider)
    return if (m == "header") "header:" + name.trim() + "=" + value.trim() else m
}
private val EFFORT_ITEMS = listOf("不指定，用平台默认") + EFFORT_DISPLAYS + listOf("自定义…")

/** 显示项 → 发送值（小写）。 */
private fun effortWire(display: String): String = display.lowercase()

/** 发送值在候选里的位置：大小写不敏感地认（老配置存过大写也能对回显示项）。 */
private fun effortPresetIndex(wire: String): Int =
    if (wire.isEmpty()) -1 else EFFORT_DISPLAYS.indexOfFirst { it.equals(wire, ignoreCase = true) }

private data class LoadedModelConfig(
    val effectiveLocal: BotStore.EffectiveLocalConfig,
    val keyState: SecureStore.PrefState,
    val searchAuthRaw: String,
)

private data class SaveModelOutcome(
    val ok: Boolean,
    val pushOk: Boolean,
    val keyBroken: Boolean,
    val restarted: Int,
)

/** 模型配置的读写：Key 走 SecureStore（密文落盘），其余字段是普通 prefs。 */
private object ModelPrefs {
    private const val KEY_PENDING_RUNTIME_SYNC = "llm_pending_runtime_sync"

    private fun sp(ctx: Context) = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    fun isPendingRuntimeSync(ctx: Context): Boolean =
        sp(ctx).getString(KEY_PENDING_RUNTIME_SYNC, "0").orEmpty().trim() == "1"

    fun setPendingRuntimeSync(ctx: Context, pending: Boolean) {
        val edit = sp(ctx).edit()
        if (pending) {
            edit.putString(KEY_PENDING_RUNTIME_SYNC, "1")
        } else {
            edit.remove(KEY_PENDING_RUNTIME_SYNC)
        }
        edit.commit()
    }

    /** 保存会写到的那些键：保存前后各取一次，值真变了才自动重启 bot。 */
    private val SAVED_KEYS = listOf(
        "provider", "local_model", "local_model_codex", "local_model_agy", "local_timeout_sec",
        "enabled_http", "enabled_codex_local", "enabled_agy_local",
        "judge_provider", "summary_provider", "search_llm_provider", "vision_provider",
        "local_quota_limit_percent",
        "llm_api", "llm_key", "llm_model", "llm_vision_model", "llm_judge_model",
        "llm_summary_model", "llm_search_model",
        "llm_context_window", "web_search_enabled", "search_persona_style",
        "search_auto_decide", "search_provider", "search_base", "search_auth",
        "search_fields", "llm_reasoning_effort",
    )

    fun snapshot(ctx: Context): String {
        val localCfg = BotStore.readEffectiveLocalConfig(ctx)
        return SAVED_KEYS.joinToString("\u0000") { k ->
            when (k) {
                "provider" -> localCfg.provider
                "local_model" -> localCfg.localModel
                "local_model_codex" -> localCfg.localModelCodex
                "local_model_agy" -> localCfg.localModelAgy
                "local_timeout_sec" -> localCfg.localTimeoutSec.toString()
                "enabled_http" -> if (localCfg.enabledHttp) "1" else "0"
                "enabled_codex_local" -> if (localCfg.enabledCodexLocal) "1" else "0"
                "enabled_agy_local" -> if (localCfg.enabledAgyLocal) "1" else "0"
                "judge_provider" -> localCfg.judgeProvider
                "summary_provider" -> localCfg.summaryProvider
                "search_llm_provider" -> localCfg.searchLlmProvider
                "vision_provider" -> localCfg.visionProvider
                "local_quota_limit_percent" -> localCfg.localQuotaLimitPercent.toString()
                "llm_key", "search_auth" -> {
                    val st = SecureStore.readPrefState(sp(ctx), k)
                    "${st.plain}|${st.broken}"
                }
                else -> read(ctx, k)
            }
        }
    }

    fun readKeyState(ctx: Context): SecureStore.PrefState =
        SecureStore.readPrefState(sp(ctx), "llm_key")

    fun read(ctx: Context, k: String): String {
        val v = SecureStore.get(sp(ctx), k)
        // 老版本把识图模型写在 vision_model 里：新键为空时读旧值顶上，保存时再迁到新键
        if (k == "llm_vision_model" && v.isBlank()) {
            return sp(ctx).getString("vision_model", "").orEmpty()
        }
        return v
    }

    fun save(
        ctx: Context,
        llmProvider: String,
        enabledHttp: Boolean,
        enabledCodexLocal: Boolean,
        enabledAgyLocal: Boolean,
        judgeProvider: String,
        summaryProvider: String,
        searchLlmProvider: String,
        visionProvider: String,
        localQuotaLimitPercent: Int,
        localModel: String,
        localModelCodex: String,
        localModelAgy: String,
        localTimeoutSec: Int,
        api: String,
        key: String,
        model: String,
        vision: String,
        judge: String,
        summary: String,
        search: String,
        window: String,
        web: Boolean,
        personaStyle: Boolean,
        autoDecide: Boolean,
        effort: String,
        searchProvider: String,
        searchBase: String,
        searchAuth: String,
        searchFields: String,
    ): Boolean {
        val normProvider = BotStore.normalizeLlmProvider(llmProvider)
        val normTimeout = localTimeoutSec.coerceIn(
            BotStore.MIN_LOCAL_TIMEOUT_SEC,
            BotStore.MAX_LOCAL_TIMEOUT_SEC,
        )
        val normQuota = localQuotaLimitPercent.coerceIn(
            BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT,
            BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT,
        )
        val prefsOk = sp(ctx).edit()
            .putString("provider", normProvider)
            .putString("enabled_http", if (enabledHttp) "1" else "0")
            .putString("enabled_codex_local", if (enabledCodexLocal) "1" else "0")
            .putString("enabled_agy_local", if (enabledAgyLocal) "1" else "0")
            .putString("judge_provider", BotStore.normalizeSlotProvider(judgeProvider, allowLocal = true))
            .putString("summary_provider", BotStore.normalizeSlotProvider(summaryProvider, allowLocal = true))
            .putString("search_llm_provider", BotStore.normalizeSlotProvider(searchLlmProvider, allowLocal = true))
            .putString("vision_provider", BotStore.normalizeSlotProvider(visionProvider, allowLocal = false))
            .putString("local_quota_limit_percent", normQuota.toString())
            .putString("local_model", localModel.trim())
            .putString("local_model_codex", localModelCodex.trim())
            .putString("local_model_agy", localModelAgy.trim())
            .putString("local_timeout_sec", normTimeout.toString())
            // 先持久标记待同步：若后续写 llm.json 或推送运行时失败，下次原样重试仍会强制同步与重启
            .putString(KEY_PENDING_RUNTIME_SYNC, "1")
            .putString("llm_api", api.trim())
            .putString("llm_model", model.trim())
            // 四个槽位留空就存空串：Python 侧按「空 = 用主模型」回退
            .putString("llm_vision_model", vision.trim())
            .putString("llm_judge_model", judge.trim())
            .putString("llm_summary_model", summary.trim())
            .putString("llm_search_model", search.trim())
            // 上下文窗口：留空就写默认 131072（Python 侧同一口径；老配置里的值不动）
            .putString("llm_context_window", window.trim().ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW })
            .putString("web_search_enabled", if (web) "1" else "0")
            .putString("search_persona_style", if (personaStyle) "1" else "0")
            .putString("search_auto_decide", if (autoDecide) "1" else "0")
            // 搜索后端：换后端不动上层（统一 [{title,url,summary}]）；search_auth 走 SecureStore 加密写入口
            .putString("search_provider", searchProvider.trim().ifBlank { "deepseek" })
            .putString("search_base", searchBase.trim())
            .putString("search_fields", searchFields.trim()
                .ifBlank { "results[].title,url,summary" })
            // 思考强度留空也存空串：Python 侧按「空 = 请求体不带 reasoning_effort」
            .putString("llm_reasoning_effort", effort.trim())
            // 老键读完就删：只保留一个识图模型键
            .remove("vision_model")
            .commit()
        SecureStore.writePref(sp(ctx), "llm_key", key.trim())
        SecureStore.writePref(sp(ctx), "search_auth", searchAuth.trim())
        val fileOk = BotStore.writeLlmJson(ctx)
        return prefsOk && fileOk
    }
}
