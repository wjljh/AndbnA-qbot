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
import androidx.compose.runtime.mutableIntStateOf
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
import com.wjljh.andbna.local.HttpApiConfig
import com.wjljh.andbna.local.LocalAuthManager
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.RuntimeInstaller
import com.wjljh.andbna.local.SecureStore
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelChip
import com.wjljh.andbna.ui.component.PanelConfirmDialog
import com.wjljh.andbna.ui.component.PanelDangerSolidButton
import com.wjljh.andbna.ui.component.PanelEllipsisField
import com.wjljh.andbna.ui.component.PanelIconPillButton
import com.wjljh.andbna.ui.component.PanelIcons
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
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
import com.wjljh.andbna.ui.util.PredictiveBackGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.layout.SheetMotion
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet

/** 模型配置二级页内部栈：主配置页 + 新建/编辑单个 HTTP API 配置页。 */
private sealed interface ModelConfigSub : NavKey {
    data object Main : ModelConfigSub
    data class HttpApiEdit(val editId: String?) : ModelConfigSub
}

/**
 * 「模型配置」二级页（设置页进来）。
 *
 * 新版架构：
 *  · 「模型来源」：三路总开关（HTTP API / Codex 本地 / Antigravity 本地）+ 状态 + 模型拓展入口；
 *  · 「HTTP API 配置」：支持多组 HTTP API（id 自增 http-1/http-2…、可改名、Key 独立加密不落 llm.json），
 *    点条目编辑、点「新建」新增，支持删除（被全局/槽位/bot 引用时阻止并提示）；
 *  · 「来源分配」：主回复 + 4 个槽位（判定 / 摘要 / 搜索-LLM / 识图）按名字选各个 HTTP API 或本地来源
 *    （识图默认跟随主回复）；
 *  · 「本地模型设置」：Codex / Antigravity 专用本地模型、本地超时秒数、5 小时窗口额度上限；
 *  · 「上下文窗口」与「联网搜索」保留。
 */
@Composable
fun ModelConfigScreen(
    metrics: Metrics,
    onOpenModelExtensions: () -> Unit = {},
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val subStack = remember { navBackStackOf(ModelConfigSub.Main) }
    var httpApisRev by remember { mutableIntStateOf(0) }
    fun popSub() {
        if (subStack.size > 1) subStack.removeLastOrNull()
    }
    fun openHttpEdit(id: String?) {
        val target = ModelConfigSub.HttpApiEdit(id)
        if (subStack.lastOrNull() != target) subStack.add(target)
    }

    var httpApis by remember { mutableStateOf<List<HttpApiConfig>>(emptyList()) }
    var httpKeyStates by remember { mutableStateOf<Map<String, SecureStore.PrefState>>(emptyMap()) }

    var llmProvider by remember { mutableStateOf(BotStore.DEFAULT_LLM_PROVIDER) }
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

    var codexStatusSubtitle by remember { mutableStateOf("检测中…") }
    var agyStatusSubtitle by remember { mutableStateOf("检测中…") }

    // 思考强度（全局 llm.json 的 reasoning_effort）：仅 HTTP API 生效，本地 CLI 不适用
    var effort by remember {
        mutableStateOf(
            ModelPrefs.read(ctx, "llm_reasoning_effort").trim().let {
                if (effortPresetIndex(it) >= 0) it.lowercase() else it
            },
        )
    }
    var effortCustomOpen by remember { mutableStateOf(false) }
    var verifyBusy by remember { mutableStateOf(false) }
    var verifyDetail by remember { mutableStateOf("") }
    var verifyOpen by remember { mutableStateOf(false) }

    // 上下文窗口（token）：压缩阈值 = 它的 75%，默认 131072（128K）
    var contextWindow by remember {
        mutableStateOf(ModelPrefs.read(ctx, "llm_context_window").ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW })
    }
    var windowCustom by remember { mutableStateOf(false) }
    // 联网搜索
    var webOn by remember { mutableStateOf(ModelPrefs.read(ctx, "web_search_enabled").trim() != "0") }
    var personaStyle by remember { mutableStateOf(ModelPrefs.read(ctx, "search_persona_style").trim() != "0") }
    var autoDecide by remember { mutableStateOf(ModelPrefs.read(ctx, "search_auto_decide").trim() != "0") }
    var searchProvider by remember {
        mutableStateOf(ModelPrefs.read(ctx, "search_provider").ifBlank { "deepseek" })
    }
    var searchBase by remember { mutableStateOf(ModelPrefs.read(ctx, "search_base")) }
    var grokBase by remember {
        mutableStateOf(ModelPrefs.read(ctx, "grok_base").ifBlank { BotStore.DEFAULT_GROK_BASE })
    }
    var grokModel by remember {
        mutableStateOf(ModelPrefs.read(ctx, "grok_model").ifBlank { BotStore.DEFAULT_GROK_MODEL })
    }
    var grokReuseKey by remember { mutableStateOf(false) }
    var grokKey by remember { mutableStateOf("") }
    var searchFields by remember { mutableStateOf(ModelPrefs.read(ctx, "search_fields")) }
    var authMode by remember { mutableStateOf("") }
    var authName by remember { mutableStateOf("") }
    var authValue by remember { mutableStateOf("") }

    var configLoaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    var loadingModels by remember { mutableStateOf("") }
    var pickProvider by remember { mutableStateOf("") }
    var localChoices by remember { mutableStateOf(emptyList<String>()) }

    fun readModels(provider: String) {
        if (!configLoaded || saving || loadingModels.isNotEmpty()) return
        loadingModels = provider
        scope.launch {
            try {
                localChoices = withContext(Dispatchers.IO) {
                    runCatching { LocalCliRunner.listModels(ctx, provider) }.getOrDefault(emptyList())
                }
                if (localChoices.isEmpty()) AppToast.show("未读到模型，请检查扩展安装和登录状态，或手动填写")
                else pickProvider = provider
            } finally {
                loadingModels = ""
            }
        }
    }

    fun buildEnabledSourceKeys(
        httpOn: Boolean,
        codexOn: Boolean,
        agyOn: Boolean,
        apis: List<HttpApiConfig>,
    ): List<String> = buildList {
        if (httpOn) {
            apis.forEach { add(BotStore.httpSourceValue(it.id)) }
        }
        if (codexOn) add(LocalCliRunner.PROVIDER_CODEX)
        if (agyOn) add(LocalCliRunner.PROVIDER_AGY)
    }

    // 首次进入加载全部配置（含自动旧配置迁移）；保留任何已删除/失效的来源引用，不静默改绑
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val eff = BotStore.readEffectiveLocalConfig(ctx)
            val keyMap = eff.httpApis.associate { it.id to BotStore.readHttpApiKeyState(ctx, it.id, it.api) }
            val authRaw = ModelPrefs.read(ctx, "search_auth")
            LoadedModelConfig(eff, keyMap, authRaw, ModelPrefs.read(ctx, "grok_auth"))
        }
        val eff = loaded.effectiveLocal
        var nextHttp = eff.enabledHttp
        val nextCodex = eff.enabledCodexLocal
        val nextAgy = eff.enabledAgyLocal
        if (!nextHttp && !nextCodex && !nextAgy) {
            nextHttp = true
        }
        httpApis = eff.httpApis
        httpKeyStates = loaded.httpKeyStates
        enabledHttp = nextHttp
        enabledCodexLocal = nextCodex
        enabledAgyLocal = nextAgy
        llmProvider = eff.provider
        judgeProvider = eff.judgeProvider
        summaryProvider = eff.summaryProvider
        searchLlmProvider = eff.searchLlmProvider
        visionProvider = eff.visionProvider
        localQuotaLimitPercent = eff.localQuotaLimitPercent.toString()
        localModel = eff.localModel
        localModelCodex = eff.localModelCodex
        localModelAgy = eff.localModelAgy
        localTimeoutSec = eff.localTimeoutSec.toString()
        grokReuseKey = loaded.grokAuthRaw == "bearer"
        grokKey = loaded.grokAuthRaw.removePrefix(GROK_AUTH_PREFIX)
            .takeIf { loaded.grokAuthRaw.startsWith(GROK_AUTH_PREFIX) }.orEmpty()
        authMode = authModeOf(loaded.searchAuthRaw)
        authName = authNameOf(loaded.searchAuthRaw)
        authValue = authValueOf(loaded.searchAuthRaw)
        configLoaded = true
    }

    // 新建/编辑/删除 HTTP API 返回后刷新列表（保留原来源引用，不静默改绑）
    LaunchedEffect(httpApisRev) {
        if (httpApisRev == 0) return@LaunchedEffect
        val (apis, keys) = withContext(Dispatchers.IO) {
            val list = BotStore.loadHttpApis(ctx)
            val map = list.associate { it.id to BotStore.readHttpApiKeyState(ctx, it.id, it.api) }
            list to map
        }
        httpApis = apis
        httpKeyStates = keys
    }

    // 探测本地 CLI 安装与登录态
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
                                if (codexBinOk == false) "未安装"
                                else probeLocalSourceStatus(LocalCliRunner.PROVIDER_CODEX)
                            }
                            val agyDeferred = async {
                                if (agyBinOk == false) "未安装"
                                else probeLocalSourceStatus(LocalCliRunner.PROVIDER_AGY)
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

    val enabledSourceKeys = buildEnabledSourceKeys(enabledHttp, enabledCodexLocal, enabledAgyLocal, httpApis)
    val anyLocalEnabled = enabledCodexLocal || enabledAgyLocal

    /** 验证思考强度：用当前主回复（或首个）HTTP API 发一次最小请求验证平台是否接受 reasoning_effort。 */
    fun runVerifyEffort() {
        if (!enabledHttp) {
            AppToast.show("未启用 HTTP API，不支持验证 HTTP 思考强度")
            return
        }
        val target = BotStore.findHttpApi(httpApis, llmProvider) ?: httpApis.firstOrNull()
        val targetKey = target?.let { httpKeyStates[it.id]?.plain }.orEmpty().trim()
        if (target == null || target.api.isBlank() || targetKey.isBlank()) {
            AppToast.show("请先在「HTTP API 配置」填写接口地址和 API Key，再验证思考强度")
            return
        }
        if (effort.isBlank()) AppToast.show("未设思考强度，本次按平台默认验（${target.name}）")
        verifyBusy = true
        verifyDetail = ""
        verifyOpen = false
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                BotHost.verifyReasoning(
                    ctx,
                    target.api.trim(),
                    targetKey,
                    target.model.trim().ifBlank { "deepseek-chat" },
                    effort.trim(),
                )
            }
            val o = runCatching { JSONObject(raw) }.getOrNull()
            verifyBusy = false
            if (!enabledHttp) return@launch
            AppToast.show(
                o?.optString("line").orEmpty().ifBlank { "未验出结果：接口一个结论都没回" }
            )
            verifyDetail = o?.optString("detail").orEmpty()
        }
    }

    fun toggleSource(sourceGroup: String, checked: Boolean) {
        if (checked) {
            when (sourceGroup) {
                BotStore.DEFAULT_LLM_PROVIDER -> enabledHttp = true
                LocalCliRunner.PROVIDER_CODEX -> enabledCodexLocal = true
                LocalCliRunner.PROVIDER_AGY -> enabledAgyLocal = true
            }
            // 若刚开启 HTTP 且之前主来源无效，自动指向第一个 HTTP 配置
            val nextKeys = buildEnabledSourceKeys(
                enabledHttp || sourceGroup == BotStore.DEFAULT_LLM_PROVIDER,
                enabledCodexLocal || sourceGroup == LocalCliRunner.PROVIDER_CODEX,
                enabledAgyLocal || sourceGroup == LocalCliRunner.PROVIDER_AGY,
                httpApis,
            )
            if (llmProvider !in nextKeys && nextKeys.isNotEmpty()) {
                llmProvider = nextKeys.first()
            }
            AppToast.show("已启用「${sourceGroupLabel(sourceGroup)}」，点保存才落盘")
            return
        }
        val nextHttp = if (sourceGroup == BotStore.DEFAULT_LLM_PROVIDER) false else enabledHttp
        val nextCodex = if (sourceGroup == LocalCliRunner.PROVIDER_CODEX) false else enabledCodexLocal
        val nextAgy = if (sourceGroup == LocalCliRunner.PROVIDER_AGY) false else enabledAgyLocal
        if (!nextHttp && !nextCodex && !nextAgy) {
            AppToast.show("至少保留一个已启用的模型来源")
            return
        }
        enabledHttp = nextHttp
        enabledCodexLocal = nextCodex
        enabledAgyLocal = nextAgy

        val remainingKeys = buildEnabledSourceKeys(nextHttp, nextCodex, nextAgy, httpApis)
        val remainingSet = remainingKeys.toSet()
        fun matchesGroup(v: String): Boolean = when (sourceGroup) {
            BotStore.DEFAULT_LLM_PROVIDER -> BotStore.isHttpSource(v)
            else -> v == sourceGroup
        }

        var mainSwitched = false
        if (matchesGroup(llmProvider) || (remainingKeys.isNotEmpty() && llmProvider !in remainingSet)) {
            llmProvider = remainingKeys.firstOrNull() ?: BotStore.DEFAULT_LLM_PROVIDER
            mainSwitched = true
        }
        val slotResetTarget = if (BotStore.isLocalSource(llmProvider)) {
            defaultAuxSlotForLocalMain(nextHttp, httpApis, httpKeyStates)
        } else {
            BotStore.SLOT_PROVIDER_INHERIT
        }
        var slotsReset = false
        if (matchesGroup(judgeProvider) ||
            (BotStore.isLocalSource(llmProvider) &&
                (judgeProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(judgeProvider)))
        ) {
            judgeProvider = slotResetTarget
            slotsReset = true
        }
        if (matchesGroup(summaryProvider) ||
            (BotStore.isLocalSource(llmProvider) &&
                (summaryProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(summaryProvider)))
        ) {
            summaryProvider = slotResetTarget
            slotsReset = true
        }
        if (matchesGroup(searchLlmProvider) ||
            (BotStore.isLocalSource(llmProvider) &&
                (searchLlmProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(searchLlmProvider)))
        ) {
            searchLlmProvider = slotResetTarget
            slotsReset = true
        }
        if (matchesGroup(visionProvider)) {
            visionProvider = BotStore.SLOT_PROVIDER_INHERIT
            slotsReset = true
        }
        val closedLabel = sourceGroupLabel(sourceGroup)
        val newMainLabel = BotStore.sourceDisplayName(llmProvider, httpApis)
        val resetDesc = when (slotResetTarget) {
            BotStore.SLOT_PROVIDER_INHERIT -> "改回跟随主来源"
            BotStore.SLOT_PROVIDER_OFF -> "关闭（本地 CLI 作主回复时不复用本地）"
            else -> "切到「${BotStore.sourceDisplayName(slotResetTarget, httpApis)}」"
        }
        val toast = when {
            mainSwitched && slotsReset ->
                "已关闭「$closedLabel」，主回复来源已自动改为「$newMainLabel」，相关槽位已$resetDesc"
            mainSwitched ->
                "已关闭「$closedLabel」，主回复来源已自动改为「$newMainLabel」"
            slotsReset ->
                "已关闭「$closedLabel」，相关槽位已$resetDesc"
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
        val snapEffort = effort
        val snapWindow = contextWindow
        val snapWeb = webOn
        val snapPersonaStyle = personaStyle
        val snapAutoDecide = autoDecide
        val snapSearchProvider = searchProvider
        val isGrok = searchProvider == "grok"
        val snapSearchBase = if (isGrok) grokBase.ifBlank { BotStore.DEFAULT_GROK_BASE } else searchBase
        val snapGrokModel = grokModel.trim().ifBlank { BotStore.DEFAULT_GROK_MODEL }
        val snapSearchAuth = when {
            !isGrok -> authWire(authMode, authName, authValue, searchProvider)
            grokReuseKey -> "bearer"
            grokKey.isBlank() -> "none"
            else -> GROK_AUTH_PREFIX + grokKey.trim()
        }
        val snapSearchFields = searchFields
        val snapApis = httpApis

        saving = true
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val wasPendingSync = ModelPrefs.isPendingRuntimeSync(ctx)
                    val before = ModelPrefs.snapshot(ctx)
                    val writeOk = ModelPrefs.save(
                        ctx = ctx,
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
                        effort = snapEffort,
                        window = snapWindow,
                        web = snapWeb,
                        personaStyle = snapPersonaStyle,
                        autoDecide = snapAutoDecide,
                        searchProvider = snapSearchProvider,
                        searchBase = snapSearchBase,
                        grokModel = snapGrokModel,
                        searchAuth = snapSearchAuth,
                        searchFields = snapSearchFields,
                    )
                    if (!writeOk) {
                        SaveModelOutcome(ok = false, pushOk = false, restarted = 0)
                    } else {
                        val changed = ModelPrefs.snapshot(ctx) != before
                        val pushOk = if (BotHost.pythonReady) {
                            BotHost.pushRuntimeConfig(ctx)
                        } else {
                            true
                        }
                        ModelPrefs.setPendingRuntimeSync(ctx, !pushOk)
                        val restarted = if (pushOk && (changed || wasPendingSync)) {
                            BotRestarts.requestAllEnabled(ctx, "模型配置保存")
                        } else {
                            0
                        }
                        SaveModelOutcome(ok = true, pushOk = pushOk, restarted = restarted)
                    }
                }
                if (!outcome.ok) {
                    AppToast.show("保存失败：请检查密钥库和配置文件，未同步或重启")
                    return@launch
                }
                if (!outcome.pushOk) {
                    AppToast.show("已保存文件，但同步运行时配置失败，请重试保存")
                    return@launch
                }
                val mainName = BotStore.sourceDisplayName(snapProvider, snapApis)
                val summaryToast = if (!BotStore.isHttpSource(snapProvider)) {
                    "已保存 · 主回复 $mainName · 超时 ${resolvedTimeout} 秒" +
                        if (resolvedQuotaLimit > 0) " · 额度上限 ${resolvedQuotaLimit}%" else ""
                } else {
                    "已保存 · 主回复 $mainName · 窗口 " +
                        snapWindow.trim().ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW } +
                        (if (snapWeb) " · 联网开" else " · 联网关")
                }
                AppToast.show(
                    summaryToast + if (outcome.restarted > 0) "，在重启 ${outcome.restarted} 个 bot…" else ""
                )
            } finally {
                saving = false
            }
        }
    }

    ModelPickSheet(
        show = pickProvider.isNotEmpty(),
        title = "选择${sourceGroupLabel(pickProvider)}模型（选中即保存）",
        models = localChoices,
        current = if (pickProvider == LocalCliRunner.PROVIDER_CODEX) localModelCodex else localModelAgy,
        onDismiss = { pickProvider = "" },
        onPick = { picked ->
            val provider = pickProvider
            pickProvider = ""
            if (!saving && provider.isNotEmpty()) {
                saving = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) {
                            runCatching { ModelPrefs.selectLocalModel(ctx, provider, picked) }.getOrDefault(false)
                        }
                        if (provider == LocalCliRunner.PROVIDER_CODEX) localModelCodex = picked else localModelAgy = picked
                        AppToast.show(if (ok) "已保存模型「$picked」" else "模型保存或同步失败，请手动保存重试")
                    } finally {
                        saving = false
                    }
                }
            }
        },
    )

    // 内部双层 NavDisplay：主页面 + 新建/编辑 HTTP API 页
    NavDisplay(
        backStack = subStack,
        effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius()),
        onBack = { if (subStack.size > 1) popSub() else onBack() },
    ) {
        entry<ModelConfigSub.Main>(swipeDismiss = NavSwipeDirection.None) {
            SecondaryPrefScaffold(
                metrics = metrics,
                title = "模型配置",
                onBack = onBack,
            ) {
                // ① 模型来源卡片：三路总开关 + 状态 + 模型拓展入口
                val readyHttpCount = httpApis.count { item ->
                    val st = httpKeyStates[item.id]
                    item.api.isNotBlank() && st?.plain?.isNotBlank() == true
                }
                val brokenHttpCount = httpApis.count { item ->
                    httpKeyStates[item.id]?.broken == true
                }
                val httpStatusSubtitle = when {
                    httpApis.isEmpty() -> "未配置（请先新建 HTTP API）"
                    brokenHttpCount > 0 -> "共 ${httpApis.size} 个（${readyHttpCount} 个可用，${brokenHttpCount} 个密钥损坏需重填）"
                    readyHttpCount == httpApis.size -> "已配置 ${httpApis.size} 个"
                    else -> "共 ${httpApis.size} 个（${readyHttpCount} 个可用）"
                }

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
                }

                // ② HTTP API 配置列表 + 新建按钮
                PrefSection(title = "HTTP API 配置") {
                    if (httpApis.isEmpty()) {
                        PrefBasicRow(
                            title = "还没有 HTTP API 配置",
                            summary = "点下方「新建」添加一组接口地址、API Key 和模型",
                        )
                    } else {
                        httpApis.forEachIndexed { index, item ->
                            if (index > 0) PrefDivider()
                            val st = httpKeyStates[item.id]
                            val keySuffix = when {
                                st?.broken == true -> " · 密钥损坏，需重填"
                                st?.plain.isNullOrBlank() -> " · 未填 Key"
                                else -> ""
                            }
                            val modelPart = item.model.ifBlank { "未填模型" }
                            val apiPart = item.api.ifBlank { "未填地址" }
                            val searchSuffix = when (BotStore.normalizeHttpApiSearch(item.search)) {
                                BotStore.HTTP_SEARCH_DEEPSEEK -> " · 联网:DeepSeek"
                                BotStore.HTTP_SEARCH_GROK -> " · 联网:Grok"
                                else -> ""
                            }
                            PrefArrowRow(
                                title = item.name,
                                summary = "$modelPart · $apiPart$searchSuffix$keySuffix",
                                onClick = { openHttpEdit(item.id) },
                            )
                        }
                    }
                    PrefDivider()
                    PrefCardContent {
                        PanelPillRow {
                            PanelIconPillButton(
                                text = "新建",
                                icon = MiuixIcons.Add,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { openHttpEdit(null) },
                            )
                        }
                    }
                }

                // ③ 来源分配：主回复 + 4 个槽位（HTTP 按各个配置名字列出；失效引用保留并提示修复）
                val mainOpts = buildMainSourceOptions(enabledSourceKeys, llmProvider, httpApis)
                val mainSourceIndex = mainOpts.indexOfFirst { it.value == llmProvider }.coerceAtLeast(0)

                val judgeOpts = buildSlotSourceOptions(
                    baseKeys = buildList {
                        add(BotStore.SLOT_PROVIDER_INHERIT)
                        addAll(enabledSourceKeys)
                        add(BotStore.SLOT_PROVIDER_OFF)
                    },
                    current = judgeProvider,
                    apis = httpApis,
                )
                val summaryOpts = buildSlotSourceOptions(
                    baseKeys = buildList {
                        add(BotStore.SLOT_PROVIDER_INHERIT)
                        addAll(enabledSourceKeys)
                        add(BotStore.SLOT_PROVIDER_OFF)
                    },
                    current = summaryProvider,
                    apis = httpApis,
                )
                val searchOpts = buildSlotSourceOptions(
                    baseKeys = buildList {
                        add(BotStore.SLOT_PROVIDER_INHERIT)
                        addAll(enabledSourceKeys)
                        add(BotStore.SLOT_PROVIDER_OFF)
                    },
                    current = searchLlmProvider,
                    apis = httpApis,
                )
                val visionBaseKeys = buildList {
                    add(BotStore.SLOT_PROVIDER_INHERIT)
                    addAll(enabledSourceKeys)
                    add(BotStore.SLOT_PROVIDER_OFF)
                }
                val visionOpts = buildSlotSourceOptions(
                    baseKeys = visionBaseKeys,
                    current = visionProvider,
                    apis = httpApis,
                )

                val anyInvalidRef = listOf(mainOpts, judgeOpts, summaryOpts, searchOpts, visionOpts)
                    .any { list -> list.any { it.invalid } }
                val enabledSet = enabledSourceKeys.toSet()

                PrefSection(title = "来源分配") {
                    if (mainOpts.isEmpty()) {
                        PrefBasicRow(
                            title = "主回复来源",
                            summary = "暂无可用来源：请先新建 HTTP API 或启用本地来源",
                            enabled = false,
                        )
                    } else {
                        PrefDropdownRow(
                            title = "主回复来源",
                            summary = mainSourceSummary(llmProvider, httpApis, enabledSet),
                            items = mainOpts.map { it.label },
                            itemEnabled = mainOpts.map { it.enabled },
                            itemSummaries = mainOpts.map { it.summary },
                            selectedIndex = mainSourceIndex,
                            onSelectedIndexChange = { i ->
                                val pickedOpt = mainOpts.getOrNull(i) ?: return@PrefDropdownRow
                                if (!pickedOpt.enabled) return@PrefDropdownRow
                                val picked = pickedOpt.value
                                llmProvider = picked
                                if (BotStore.isLocalSource(picked)) {
                                    // 避免 codex / 反重力被判定/摘要/搜索-LLM 频繁调度：切到本地主回复时，
                                    // 这三个辅助槽位默认切到第一个已启用的 HTTP API，没有 HTTP 就关闭。
                                    val auxDefault = defaultAuxSlotForLocalMain(enabledHttp, httpApis, httpKeyStates)
                                    if (judgeProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(judgeProvider)) {
                                        judgeProvider = auxDefault
                                    }
                                    if (summaryProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(summaryProvider)) {
                                        summaryProvider = auxDefault
                                    }
                                    if (searchLlmProvider == BotStore.SLOT_PROVIDER_INHERIT || BotStore.isLocalSource(searchLlmProvider)) {
                                        searchLlmProvider = auxDefault
                                    }
                                    if (auxDefault == BotStore.SLOT_PROVIDER_OFF) {
                                        AppToast.show("本地 CLI 作主回复时，判定 / 摘要 / 搜索-LLM 需用 HTTP API 或关闭")
                                    } else {
                                        val auxLabel = BotStore.sourceDisplayName(auxDefault, httpApis)
                                        AppToast.show("主回复已选「${pickedOpt.label}」，判定 / 摘要 / 搜索-LLM 已默认切到「$auxLabel」，点保存才落盘")
                                    }
                                } else {
                                    AppToast.show("主回复来源已选「${pickedOpt.label}」，点保存才落盘")
                                }
                            },
                        )
                    }
                    PrefDivider()
                    PrefDropdownRow(
                        title = "判定来源",
                        summary = slotProviderSummary(judgeProvider, llmProvider, preferHttp = true, httpApis, enabledSet),
                        items = judgeOpts.map { it.label },
                        itemEnabled = judgeOpts.map { it.enabled },
                        itemSummaries = judgeOpts.map { it.summary },
                        selectedIndex = judgeOpts.indexOfFirst { it.value == judgeProvider }.coerceAtLeast(0),
                        onSelectedIndexChange = { i ->
                            val pickedOpt = judgeOpts.getOrNull(i) ?: return@PrefDropdownRow
                            if (!pickedOpt.enabled) return@PrefDropdownRow
                            judgeProvider = pickedOpt.value
                            AppToast.show("判定来源已选「${pickedOpt.label}」，点保存才落盘")
                        },
                    )
                    PrefDropdownRow(
                        title = "摘要来源",
                        summary = slotProviderSummary(summaryProvider, llmProvider, preferHttp = true, httpApis, enabledSet),
                        items = summaryOpts.map { it.label },
                        itemEnabled = summaryOpts.map { it.enabled },
                        itemSummaries = summaryOpts.map { it.summary },
                        selectedIndex = summaryOpts.indexOfFirst { it.value == summaryProvider }.coerceAtLeast(0),
                        onSelectedIndexChange = { i ->
                            val pickedOpt = summaryOpts.getOrNull(i) ?: return@PrefDropdownRow
                            if (!pickedOpt.enabled) return@PrefDropdownRow
                            summaryProvider = pickedOpt.value
                            AppToast.show("摘要来源已选「${pickedOpt.label}」，点保存才落盘")
                        },
                    )
                    PrefDropdownRow(
                        title = "搜索-LLM 来源",
                        summary = slotProviderSummary(searchLlmProvider, llmProvider, preferHttp = true, httpApis, enabledSet),
                        items = searchOpts.map { it.label },
                        itemEnabled = searchOpts.map { it.enabled },
                        itemSummaries = searchOpts.map { it.summary },
                        selectedIndex = searchOpts.indexOfFirst { it.value == searchLlmProvider }.coerceAtLeast(0),
                        onSelectedIndexChange = { i ->
                            val pickedOpt = searchOpts.getOrNull(i) ?: return@PrefDropdownRow
                            if (!pickedOpt.enabled) return@PrefDropdownRow
                            searchLlmProvider = pickedOpt.value
                            AppToast.show("搜索-LLM 来源已选「${pickedOpt.label}」，点保存才落盘")
                        },
                    )
                    PrefDropdownRow(
                        title = "识图来源",
                        summary = slotProviderSummary(visionProvider, llmProvider, preferHttp = false, httpApis, enabledSet),
                        items = visionOpts.map { it.label },
                        itemEnabled = visionOpts.map { it.enabled },
                        itemSummaries = visionOpts.map { it.summary },
                        selectedIndex = visionOpts.indexOfFirst { it.value == visionProvider }.coerceAtLeast(0),
                        onSelectedIndexChange = { i ->
                            val pickedOpt = visionOpts.getOrNull(i) ?: return@PrefDropdownRow
                            if (!pickedOpt.enabled) return@PrefDropdownRow
                            visionProvider = pickedOpt.value
                            AppToast.show("识图来源已选「${pickedOpt.label}」，点保存才落盘")
                        },
                    )
                    if (anyInvalidRef) {
                        PrefNote(
                            text = "检测到失效或未启用的来源引用，已保留原配置不会自动改绑，请手动重新选择并保存。",
                            color = PanelTokens.ErrorColor,
                        )
                    }
                    if (BotStore.isLocalSource(llmProvider)) {
                        val auxDefault = defaultAuxSlotForLocalMain(enabledHttp, httpApis, httpKeyStates)
                        PrefNote(
                            text = if (auxDefault == BotStore.SLOT_PROVIDER_OFF) {
                                "本地 CLI 作主回复时，判定 / 摘要 / 搜索-LLM 需用 HTTP API 或关闭"
                            } else {
                                "为避免频繁调度本地 CLI，主回复选本地时，判定 / 摘要 / 搜索-LLM 不复用本地 CLI，默认使用 HTTP API 或关闭。"
                            },
                            color = PanelColors.primary,
                        )
                    }
                }

                // ③′ 思考强度（全局 llm.json 的 reasoning_effort）：仅 HTTP API 生效，本地 CLI 不适用
                val effortTrim = effort.trim()
                val effortPresetAt = effortPresetIndex(effortTrim)
                val effortCustomShown = effortCustomOpen || (effortTrim.isNotEmpty() && effortPresetAt < 0)
                val effortIndex = when {
                    effortCustomShown -> EFFORT_ITEMS.lastIndex
                    effortTrim.isEmpty() -> 0
                    else -> effortPresetAt + 1
                }
                PrefSection(title = "思考强度") {
                    if (!enabledHttp) {
                        PrefBasicRow(
                            title = "思考强度（reasoning_effort）",
                            summary = "仅 HTTP API 来源生效，本地 CLI 不适用",
                            enabled = false,
                        )
                    } else {
                        PrefDropdownRow(
                            title = "取值",
                            summary = if (effortTrim.isEmpty()) "不带这个字段（平台默认）"
                            else "发出去的是 $effortTrim（仅 HTTP 来源生效）",
                            items = EFFORT_ITEMS,
                            selectedIndex = effortIndex,
                            onSelectedIndexChange = { i ->
                                verifyDetail = ""
                                verifyOpen = false
                                when {
                                    i == EFFORT_ITEMS.lastIndex -> {
                                        effortCustomOpen = true
                                        AppToast.show("各家取值不同，比如 default，填完点确定")
                                    }
                                    i == 0 -> {
                                        effortCustomOpen = false
                                        effort = ""
                                        AppToast.show("选了不指定，请求里不带 reasoning_effort")
                                    }
                                    else -> {
                                        effortCustomOpen = false
                                        effort = effortWire(EFFORT_DISPLAYS[i - 1])
                                        AppToast.show(
                                            "已选「${EFFORT_DISPLAYS[i - 1]}」，发送值 $effort，点保存才落盘"
                                        )
                                    }
                                }
                            },
                        )
                        PrefNote(
                            text = if (effortTrim.isEmpty())
                                "这次不带 reasoning_effort，按平台默认（仅 HTTP 来源生效，本地 CLI 不适用）"
                            else "这次发出去的是 $effortTrim，大写只是显示（仅 HTTP 来源生效，本地 CLI 不适用）",
                            color = PanelColors.primary,
                        )
                        if (effortCustomShown) {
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
                                    onClick = { effortCustomOpen = false },
                                )
                            }
                        }
                        PrefNote(
                            text = "官方 DeepSeek 可选 None / Minimal / Low / Medium / High / Xhigh / Ultra / Max",
                        )
                        PrefCardContent {
                            PanelPillRow {
                                PanelPrimaryButton(
                                    text = if (verifyBusy) "验证中…" else "验证思考强度",
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = configLoaded && !verifyBusy && !saving,
                                    onClick = { runVerifyEffort() },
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

                // ④ 本地模型设置：Codex / Antigravity 专用模型、超时、5 小时额度上限
                val parsedQuota = (localQuotaLimitPercent.trim().toIntOrNull()
                    ?: BotStore.DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT)
                    .coerceIn(BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT, BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT)

                PrefSection(title = "本地模型设置") {
                    if (!anyLocalEnabled) {
                        PrefBasicRow(
                            title = "本地 CLI 参数",
                            summary = "未启用 Codex 或 Antigravity 本地来源，启用后可在此配置模型、超时与额度上限",
                            enabled = false,
                        )
                    } else {
                        PrefCardContent {
                            PanelEllipsisField(
                                value = localModelCodex,
                                onValueChange = { localModelCodex = it },
                                hint = "留空使用 CLI 默认",
                                label = "Codex 本地模型",
                                mono = false,
                            )
                            PanelChip(
                                text = if (loadingModels == LocalCliRunner.PROVIDER_CODEX) "读取中…" else "读取模型",
                                onClick = { readModels(LocalCliRunner.PROVIDER_CODEX) },
                            )
                            PanelEllipsisField(
                                value = localModelAgy,
                                onValueChange = { localModelAgy = it },
                                hint = "留空使用 CLI 默认",
                                label = "Antigravity 本地模型",
                                mono = false,
                            )
                            PanelChip(
                                text = if (loadingModels == LocalCliRunner.PROVIDER_AGY) "读取中…" else "读取模型",
                                onClick = { readModels(LocalCliRunner.PROVIDER_AGY) },
                            )
                            PanelEllipsisField(
                                value = localTimeoutSec,
                                onValueChange = { v -> localTimeoutSec = v.filter { it.isDigit() }.take(3) },
                                hint = BotStore.DEFAULT_LOCAL_TIMEOUT_SEC.toString(),
                                label = "本地超时时间（秒）",
                                mono = false,
                            )
                        }
                        PrefNote(
                            text = "从列表选择模型会立即保存。手动填写后请点保存。识图默认跟随主回复，生图会存入当前 bot 的表情库。生图较慢时可调高超时时间。",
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
                                PanelChip(text = "-10%", onClick = { adjustQuotaLimit(-10) })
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
                                PanelChip(text = "+10%", onClick = { adjustQuotaLimit(10) })
                            }
                        }
                        PrefNote(
                            text = "本地 CLI 调用前检查 5 小时窗口；已用超过该比例就不再调用（0 = 不限）",
                        )
                    }
                }

                // ⑤ 上下文窗口（token）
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

                // ⑥ 联网搜索（兜底搜索源）
                PrefSection(title = "联网搜索") {
                    PrefSwitchRow(
                        title = "联网搜索",
                        summary = if (webOn && searchProvider == "grok") "开启 · 支持 #搜 和自动搜索，不支持 #读"
                        else if (webOn) "开启 · #搜 / #读 和自动搜索都能用"
                        else "关闭就完全不出网",
                        checked = webOn,
                        onCheckedChange = { webOn = it },
                    )
                    PrefNote(
                        text = "多个 HTTP API 配置里开启了联网搜索时，会按它们在列表里的顺序优先尝试；均未开启时使用下方兜底搜索源。",
                    )
                    PrefDropdownRow(
                        title = "兜底搜索服务",
                        summary = providerLabel(searchProvider) +
                            if (searchProvider == "deepseek") " · 用当前 HTTP API Key 调 /v1/tools"
                            else if (searchProvider == "grok") " · " + grokBase.ifBlank { BotStore.DEFAULT_GROK_BASE }
                            else if (searchProvider == "off") "" else " · " +
                                searchBase.ifBlank { "还未填地址" },
                        items = PROVIDER_LABELS,
                        selectedIndex = PROVIDERS.indexOf(searchProvider).coerceAtLeast(0),
                        onSelectedIndexChange = { i ->
                            searchProvider = PROVIDERS[i]
                            AppToast.show("兜底搜索服务已选「" + PROVIDER_LABELS[i] + "」，点保存才落盘")
                        },
                    )
                    if (searchProvider == "grok") {
                        PrefCardContent {
                            PanelEllipsisField(
                                value = grokBase, onValueChange = { grokBase = it },
                                hint = BotStore.DEFAULT_GROK_BASE, label = "搜索地址（完整 Responses 地址）",
                            )
                            PanelEllipsisField(
                                value = grokModel, onValueChange = { grokModel = it },
                                hint = BotStore.DEFAULT_GROK_MODEL, label = "Grok 搜索模型",
                            )
                        }
                        PrefSwitchRow(
                            title = "复用 HTTP API Key",
                            summary = if (grokReuseKey) "将当前 HTTP API Key 作为 Bearer 发往搜索地址"
                            else "使用独立的 Grok API Key",
                            checked = grokReuseKey,
                            onCheckedChange = { grokReuseKey = it },
                        )
                        if (!grokReuseKey) {
                            PrefCardContent {
                                PanelEllipsisField(
                                    value = grokKey, onValueChange = { grokKey = it },
                                    hint = "只填密钥，无需 Bearer 前缀", label = "Grok API Key", secret = true,
                                )
                            }
                        }
                    }
                    if (searchProvider == "searxng" || searchProvider == "custom") {
                        PrefCardContent {
                            PanelEllipsisField(
                                value = searchBase,
                                onValueChange = { searchBase = it },
                                hint = if (searchProvider == "searxng") "https://searx.example.com"
                                else "https://api.example.com/search?q={query}",
                                label = "搜索地址",
                                mono = true,
                            )
                        }
                        PrefDropdownRow(
                            title = "鉴权",
                            summary = AUTH_LABELS[AUTH_MODES.indexOf(authModeCoerced(authMode, searchProvider))],
                            items = AUTH_LABELS,
                            selectedIndex = AUTH_MODES.indexOf(authModeCoerced(authMode, searchProvider))
                                .coerceAtLeast(0),
                            onSelectedIndexChange = { i ->
                                authMode = AUTH_MODES[i]
                                AppToast.show("鉴权已选「" + AUTH_LABELS[i] + "」，点保存才落盘")
                            },
                        )
                        if (authModeCoerced(authMode, searchProvider) == "header") {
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
                    if (searchProvider == "custom") {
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
                            "#读 只有 DeepSeek 官方能抓。",
                    )
                }

                // ⑦ 保存按钮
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
                PrefFooterHint(text = "HTTP API 列表项保存即生效；来源开关与分配改完点保存才生效。")
            }
        }

        // 新建 / 编辑单个 HTTP API 子页（只有：名字 / 接口地址 / API Key / 模型 + 读取模型 → 保存 / 删除）
        entry<ModelConfigSub.HttpApiEdit>(swipeDismiss = NavSwipeDirection.LeftToRight) { route ->
            PredictiveBackGate(canPop = subStack.size > 1) { popSub() }
            HttpApiEditScreen(
                metrics = metrics,
                editId = route.editId,
                draftProvider = llmProvider,
                draftJudgeProvider = judgeProvider,
                draftSummaryProvider = summaryProvider,
                draftSearchLlmProvider = searchLlmProvider,
                draftVisionProvider = visionProvider,
                onChanged = {
                    httpApisRev++
                    popSub()
                },
                onBack = { popSub() },
            )
        }
    }
}

/**
 * 新建 / 编辑单个 HTTP API 配置界面：
 * 名字 / 接口地址 / API Key / 模型 +「读取模型」+「联网搜索」+「保存」（编辑态另带「删除」）。
 */
@Composable
private fun HttpApiEditScreen(
    metrics: Metrics,
    editId: String?,
    draftProvider: String,
    draftJudgeProvider: String,
    draftSummaryProvider: String,
    draftSearchLlmProvider: String,
    draftVisionProvider: String,
    onChanged: () -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val isEdit = editId != null

    var targetId by remember(editId) { mutableStateOf(editId.orEmpty()) }
    var name by remember(editId) { mutableStateOf("") }
    var api by remember(editId) { mutableStateOf("") }
    var key by remember(editId) { mutableStateOf("") }
    var keyBroken by remember(editId) { mutableStateOf(false) }
    var model by remember(editId) { mutableStateOf("") }
    var search by remember(editId) { mutableStateOf(BotStore.HTTP_SEARCH_OFF) }
    var searchBase by remember(editId) { mutableStateOf(BotStore.DEFAULT_GROK_BASE) }
    var searchModel by remember(editId) { mutableStateOf(BotStore.DEFAULT_GROK_MODEL) }
    var loaded by remember(editId) { mutableStateOf(false) }
    var saving by remember(editId) { mutableStateOf(false) }

    var fetchingModels by remember(editId) { mutableStateOf(false) }
    var models by remember(editId) { mutableStateOf<List<String>>(emptyList()) }
    var showModelSheet by remember(editId) { mutableStateOf(false) }

    var showDeleteConfirm by remember(editId) { mutableStateOf(false) }
    var deleteBlockedRefs by remember(editId) { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(editId) {
        val init = withContext(Dispatchers.IO) {
            val all = BotStore.loadHttpApis(ctx)
            if (editId != null) {
                val hit = all.firstOrNull { it.id == editId }
                val ks = BotStore.readHttpApiKeyState(ctx, editId, hit?.api)
                Triple(
                    hit ?: HttpApiConfig(editId, editId, "", ""),
                    ks,
                    true,
                )
            } else {
                val nextId = BotStore.nextHttpApiId(all)
                val nextName = BotStore.nextHttpApiName(all)
                Triple(
                    HttpApiConfig(nextId, nextName, "", ""),
                    SecureStore.PrefState("", false),
                    false,
                )
            }
        }
        targetId = init.first.id
        name = init.first.name
        api = init.first.api
        model = init.first.model
        search = BotStore.normalizeHttpApiSearch(init.first.search)
        searchBase = init.first.searchBase.ifBlank { BotStore.DEFAULT_GROK_BASE }
        searchModel = init.first.searchModel.ifBlank { BotStore.DEFAULT_GROK_MODEL }
        key = init.second.plain
        keyBroken = init.second.broken
        loaded = true
    }

    fun fetchModels() {
        if (api.isBlank() || key.isBlank()) {
            AppToast.show("先填「接口地址」和「API Key」，再读取模型")
            return
        }
        fetchingModels = true
        scope.launch {
            val out = withContext(Dispatchers.IO) { ModelCatalog.fetch(api, key) }
            fetchingModels = false
            if (out.ok) {
                models = out.models
                showModelSheet = true
            } else {
                models = emptyList()
                showModelSheet = false
                AppToast.show("没读到模型：${out.error}，地址和 Key 再核一遍")
            }
        }
    }

    fun saveItem() {
        if (!loaded || saving) return
        val cleanName = name.trim()
        val cleanApi = api.trim()
        val cleanKey = key.trim()
        val cleanModel = model.trim()
        val cleanSearch = BotStore.normalizeHttpApiSearch(search)
        val cleanSearchBase = if (cleanSearch == BotStore.HTTP_SEARCH_GROK) {
            searchBase.trim().ifBlank { BotStore.DEFAULT_GROK_BASE }
        } else {
            ""
        }
        val cleanSearchModel = if (cleanSearch == BotStore.HTTP_SEARCH_GROK) {
            searchModel.trim().ifBlank { BotStore.DEFAULT_GROK_MODEL }
        } else {
            ""
        }
        if (cleanName.isBlank()) {
            AppToast.show("请填写配置名称")
            return
        }
        if (cleanApi.isBlank()) {
            AppToast.show("请填写接口地址")
            return
        }
        saving = true
        scope.launch {
            try {
                val (ok, restarted) = withContext(Dispatchers.IO) {
                    val savedOk = BotStore.upsertHttpApi(
                        ctx,
                        HttpApiConfig(
                            id = targetId,
                            name = cleanName,
                            api = cleanApi,
                            model = cleanModel.ifBlank { "deepseek-chat" },
                            search = cleanSearch,
                            searchBase = cleanSearchBase,
                            searchModel = cleanSearchModel,
                        ),
                        key = cleanKey,
                    )
                    if (!savedOk) {
                        false to 0
                    } else {
                        if (BotHost.pythonReady) {
                            BotHost.pushRuntimeConfig(ctx)
                        }
                        val r = BotRestarts.requestAllEnabled(ctx, "HTTP API 配置保存")
                        true to r
                    }
                }
                if (!ok) {
                    AppToast.show("保存失败，请重试")
                } else {
                    AppToast.show(
                        "已保存「$cleanName」" + if (restarted > 0) "，在重启 $restarted 个 bot…" else ""
                    )
                    onChanged()
                }
            } finally {
                saving = false
            }
        }
    }

    fun tryDelete() {
        if (!loaded || saving || !isEdit) return
        scope.launch {
            val refs = withContext(Dispatchers.IO) {
                val saved = BotStore.readEffectiveLocalConfig(ctx)
                val refsSaved = BotStore.httpApiReferences(ctx, targetId, saved)
                // 同时检查主页面尚未保存的草稿引用，避免删掉当前正选中的来源
                val draft = saved.copy(
                    provider = draftProvider,
                    judgeProvider = draftJudgeProvider,
                    summaryProvider = draftSummaryProvider,
                    searchLlmProvider = draftSearchLlmProvider,
                    visionProvider = draftVisionProvider,
                )
                val refsDraft = BotStore.httpApiReferences(ctx, targetId, draft)
                (refsSaved + refsDraft).distinct()
            }
            if (refs.isNotEmpty()) {
                deleteBlockedRefs = refs
            } else {
                showDeleteConfirm = true
            }
        }
    }

    fun confirmDelete() {
        showDeleteConfirm = false
        saving = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    val deleted = BotStore.deleteHttpApi(ctx, targetId)
                    if (deleted && BotHost.pythonReady) {
                        BotHost.pushRuntimeConfig(ctx)
                    }
                    deleted
                }
                if (ok) {
                    AppToast.show("已删除「${name.ifBlank { targetId }}」")
                    onChanged()
                } else {
                    AppToast.show("删除失败，请重试")
                }
            } finally {
                saving = false
            }
        }
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = if (isEdit) "编辑 HTTP API" else "新建 HTTP API",
        subtitle = if (targetId.isNotBlank()) "ID：$targetId" else null,
        onBack = onBack,
    ) {
        PrefSection {
            PrefCardContent {
                PanelEllipsisField(
                    value = name,
                    onValueChange = { name = it },
                    hint = "如 HTTP API-1",
                    label = "名字",
                    mono = false,
                )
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
                if (keyBroken && key.isBlank()) {
                    PrefNote(
                        text = "原密钥损坏（暂时解不开），请重新填写 API Key；留空保存将保留原密文",
                        color = PanelTokens.ErrorColor,
                    )
                }
                PanelEllipsisField(
                    value = model,
                    onValueChange = { model = it },
                    hint = "deepseek-chat",
                    label = "模型",
                    mono = false,
                )
                PanelPillRow {
                    PanelSecondaryButton(
                        text = if (fetchingModels) "读取中…" else "读取模型",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = loaded && !fetchingModels && !saving,
                        onClick = { fetchModels() },
                    )
                }
            }
        }

        PrefSection(title = "联网搜索") {
            PrefDropdownRow(
                title = "搜索方式",
                summary = when (search) {
                    BotStore.HTTP_SEARCH_DEEPSEEK -> "DeepSeek 官方 · 用当前接口地址与 API Key 调 /v1/tools/search"
                    BotStore.HTTP_SEARCH_GROK -> "Grok · " + searchBase.trim().ifBlank { BotStore.DEFAULT_GROK_BASE }
                    else -> "关闭 · 该配置不用于联网搜索"
                },
                items = HTTP_SEARCH_LABELS,
                selectedIndex = HTTP_SEARCH_MODES.indexOf(search).coerceAtLeast(0),
                onSelectedIndexChange = { i ->
                    val next = HTTP_SEARCH_MODES.getOrElse(i) { BotStore.HTTP_SEARCH_OFF }
                    search = next
                    if (next == BotStore.HTTP_SEARCH_GROK) {
                        if (searchBase.isBlank()) searchBase = BotStore.DEFAULT_GROK_BASE
                        if (searchModel.isBlank()) searchModel = BotStore.DEFAULT_GROK_MODEL
                    }
                },
            )
            if (search == BotStore.HTTP_SEARCH_GROK) {
                PrefCardContent {
                    PanelEllipsisField(
                        value = searchBase,
                        onValueChange = { searchBase = it },
                        hint = BotStore.DEFAULT_GROK_BASE,
                        label = "搜索地址",
                    )
                    PanelEllipsisField(
                        value = searchModel,
                        onValueChange = { searchModel = it },
                        hint = BotStore.DEFAULT_GROK_MODEL,
                        label = "搜索模型",
                        mono = false,
                    )
                }
            }
            PrefNote(
                text = "开启后使用本条配置的 API Key 发起联网搜索；多条配置开启时按列表顺序依次尝试。",
            )
        }

        PanelPillRow {
            PanelPrimaryButton(
                text = when {
                    !loaded -> "加载中…"
                    saving -> "保存中…"
                    else -> "保存"
                },
                modifier = Modifier.weight(1f),
                enabled = loaded && !saving,
                onClick = { saveItem() },
            )
            if (isEdit) {
                PanelDangerSolidButton(
                    text = "删除",
                    modifier = Modifier.weight(1f),
                    enabled = loaded && !saving,
                    onClick = { tryDelete() },
                )
            }
        }
    }

    ModelPickSheet(
        show = showModelSheet,
        title = "选择模型",
        models = models,
        current = model,
        onPick = { picked ->
            model = picked
            showModelSheet = false
            AppToast.show("已填入「$picked」，点保存生效")
        },
        onDismiss = { showModelSheet = false },
    )

    PanelConfirmDialog(
        show = showDeleteConfirm,
        title = "删除 HTTP API",
        body = "确定删除「${name.ifBlank { targetId }}」吗？对应的加密 API Key 也会一并删除。",
        confirmLabel = "删除",
        danger = true,
        onConfirm = { confirmDelete() },
        onDismiss = { showDeleteConfirm = false },
    )

    PanelConfirmDialog(
        show = deleteBlockedRefs.isNotEmpty(),
        title = "无法删除",
        body = "「${name.ifBlank { targetId }}」正在被以下位置使用，请先切换为其他来源后再删除：\n" +
            deleteBlockedRefs.joinToString("、"),
        confirmLabel = "知道了",
        danger = false,
        onConfirm = { deleteBlockedRefs = emptyList() },
        onDismiss = { deleteBlockedRefs = emptyList() },
    )
}

/** 从底部弹出的模型选择卡片（miuix WindowBottomSheet + BasicComponent）。 */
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

private val EFFORT_DISPLAYS = listOf("None", "Minimal", "Low", "Medium", "High", "Xhigh", "Ultra", "Max")
private val EFFORT_ITEMS = listOf("不指定，用平台默认") + EFFORT_DISPLAYS + listOf("自定义…")

private fun effortWire(display: String): String = display.lowercase()

private fun effortPresetIndex(wire: String): Int =
    if (wire.isEmpty()) -1 else EFFORT_DISPLAYS.indexOfFirst { it.equals(wire, ignoreCase = true) }

private val WINDOW_PRESETS = listOf(
    "64K" to "65536",
    "128K" to "131072",
    "256K" to "262144",
    "512K" to "524288",
    "1M" to "1048576",
)
private val WINDOW_ITEMS = WINDOW_PRESETS.map { it.first } + listOf("自定义…")

private fun sourceGroupLabel(group: String): String = when (group) {
    LocalCliRunner.PROVIDER_CODEX -> "Codex 本地"
    LocalCliRunner.PROVIDER_AGY -> "Antigravity 本地"
    else -> "HTTP API"
}

private data class ModelSourceOption(
    val value: String,
    val label: String,
    val summary: String? = null,
    val enabled: Boolean = true,
    val invalid: Boolean = false,
)

private fun invalidSourceSummary(src: String, apis: List<HttpApiConfig>): String = when {
    BotStore.isHttpSource(src) && BotStore.findHttpApi(apis, src) == null ->
        "原选 HTTP 配置已不存在，请重新选择"
    else -> "原选来源当前未启用或不可用，请重新选择"
}

private fun buildMainSourceOptions(
    enabledKeys: List<String>,
    current: String,
    apis: List<HttpApiConfig>,
): List<ModelSourceOption> {
    val out = enabledKeys.map { k ->
        ModelSourceOption(
            value = k,
            label = BotStore.sourceDisplayName(k, apis),
            enabled = true,
        )
    }.toMutableList()
    if (current.isNotBlank() && out.none { it.value == current }) {
        out.add(
            ModelSourceOption(
                value = current,
                label = BotStore.sourceDisplayName(current, apis),
                summary = invalidSourceSummary(current, apis),
                enabled = false,
                invalid = true,
            )
        )
    }
    return out
}

private fun buildSlotSourceOptions(
    baseKeys: List<String>,
    current: String,
    apis: List<HttpApiConfig>,
): List<ModelSourceOption> {
    val out = baseKeys.map { k ->
        ModelSourceOption(
            value = k,
            label = slotProviderLabel(k, apis),
            enabled = true,
        )
    }.toMutableList()
    if (current.isNotBlank() && out.none { it.value == current }) {
        out.add(
            ModelSourceOption(
                value = current,
                label = slotProviderLabel(current, apis),
                summary = invalidSourceSummary(current, apis),
                enabled = false,
                invalid = true,
            )
        )
    }
    return out
}

private fun mainSourceSummary(
    source: String,
    apis: List<HttpApiConfig>,
    enabledSet: Set<String>,
): String = when {
    source !in enabledSet ->
        "失效引用（${BotStore.sourceDisplayName(source, apis)}），请手动重新选择修复"
    source == LocalCliRunner.PROVIDER_CODEX -> "使用手机内本地 Codex CLI"
    source == LocalCliRunner.PROVIDER_AGY -> "使用手机内本地 Antigravity CLI"
    BotStore.isHttpSource(source) -> {
        val hit = BotStore.findHttpApi(apis, source)
        if (hit != null) "${hit.model.ifBlank { "deepseek-chat" }} · ${hit.api.ifBlank { "未填地址" }}"
        else "失效引用（${BotStore.sourceDisplayName(source, apis)}），请手动重新选择修复"
    }
    else -> "使用 OpenAI 兼容 HTTP 接口"
}

private fun slotProviderLabel(v: String, apis: List<HttpApiConfig>): String = when (v) {
    BotStore.SLOT_PROVIDER_INHERIT -> "跟随主来源"
    BotStore.SLOT_PROVIDER_OFF -> "关闭"
    else -> BotStore.sourceDisplayName(v, apis)
}

/** 主回复选本地 CLI 时，判定 / 摘要 / 搜索-LLM 三个槽位的默认非本地来源：优先第一个已启用且可用的 HTTP API，否则关闭。 */
private fun defaultAuxSlotForLocalMain(
    enabledHttp: Boolean,
    apis: List<HttpApiConfig>,
    keyStates: Map<String, SecureStore.PrefState>,
): String {
    if (!enabledHttp || apis.isEmpty()) return BotStore.SLOT_PROVIDER_OFF
    val usable = apis.firstOrNull { item ->
        item.api.isNotBlank() && keyStates[item.id]?.plain?.isNotBlank() == true
    }
    val chosen = usable ?: apis.first()
    return BotStore.httpSourceValue(chosen.id)
}

private fun slotProviderSummary(
    slot: String,
    main: String,
    preferHttp: Boolean,
    apis: List<HttpApiConfig>,
    enabledSet: Set<String>,
): String = when (slot) {
    BotStore.SLOT_PROVIDER_INHERIT -> {
        if (preferHttp && BotStore.isLocalSource(main)) {
            "跟随主来源（主回复为本地 CLI，运行时自动改用 HTTP API 或关闭）"
        } else {
            "跟随主来源（当前：${BotStore.sourceDisplayName(main, apis)}）"
        }
    }
    BotStore.SLOT_PROVIDER_OFF -> "已关闭该槽位"
    else -> {
        val valid = slot in enabledSet &&
            (!BotStore.isHttpSource(slot) || BotStore.findHttpApi(apis, slot) != null)
        if (valid) "独立使用 ${BotStore.sourceDisplayName(slot, apis)}"
        else "失效引用（${BotStore.sourceDisplayName(slot, apis)}），请手动重新选择修复"
    }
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

private const val GROK_AUTH_PREFIX = "header:Authorization=Bearer "
private val HTTP_SEARCH_MODES = listOf(
    BotStore.HTTP_SEARCH_OFF,
    BotStore.HTTP_SEARCH_DEEPSEEK,
    BotStore.HTTP_SEARCH_GROK,
)
private val HTTP_SEARCH_LABELS = listOf("关闭", "DeepSeek 官方", "Grok")
private val PROVIDERS = listOf("deepseek", "grok", "searxng", "custom", "off")
private val PROVIDER_LABELS = listOf(
    "DeepSeek 官方", "Grok", "SearXNG 自建", "自定义 JSON 接口", "关闭，不联网",
)

private fun providerLabel(p: String): String {
    val i = PROVIDERS.indexOf(p)
    return if (i >= 0) PROVIDER_LABELS[i] else PROVIDER_LABELS[0]
}

private val AUTH_MODES = listOf("none", "bearer", "header")
private val AUTH_LABELS = listOf("无", "Bearer 用 HTTP API Key", "自定义 Header…")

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

private fun authWire(mode: String, name: String, value: String, provider: String): String {
    val m = authModeCoerced(mode, provider)
    return if (m == "header") "header:" + name.trim() + "=" + value.trim() else m
}

private data class LoadedModelConfig(
    val effectiveLocal: BotStore.EffectiveLocalConfig,
    val httpKeyStates: Map<String, SecureStore.PrefState>,
    val searchAuthRaw: String,
    val grokAuthRaw: String,
)

private data class SaveModelOutcome(
    val ok: Boolean,
    val pushOk: Boolean,
    val restarted: Int,
)

private object ModelPrefs {
    private const val KEY_PENDING_RUNTIME_SYNC = "llm_pending_runtime_sync"

    private fun sp(ctx: Context) = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    // 只提交选中的模型，保留来源开关、HTTP 配置等尚未保存的草稿。
    fun selectLocalModel(ctx: Context, provider: String, model: String): Boolean {
        val key = if (provider == LocalCliRunner.PROVIDER_CODEX) "local_model_codex" else "local_model_agy"
        if (!sp(ctx).edit().putString(key, model).putString(KEY_PENDING_RUNTIME_SYNC, "1").commit()) return false
        if (!BotStore.writeLlmJson(ctx)) return false
        if (BotHost.pythonReady && !BotHost.pushRuntimeConfig(ctx)) return false
        setPendingRuntimeSync(ctx, false)
        return true
    }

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

    private val SAVED_KEYS = listOf(
        "provider", "local_model", "local_model_codex", "local_model_agy", "local_timeout_sec",
        "enabled_http", "enabled_codex_local", "enabled_agy_local",
        "judge_provider", "summary_provider", "search_llm_provider", "vision_provider",
        "local_quota_limit_percent",
        "llm_reasoning_effort",
        "llm_context_window", "web_search_enabled", "search_persona_style",
        "search_auto_decide", "search_provider", "search_base", "search_auth",
        "search_fields", "grok_base", "grok_model", "grok_auth",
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
                "search_auth", "grok_auth" -> {
                    val st = SecureStore.readPrefState(sp(ctx), k)
                    "${st.plain}|${st.broken}"
                }
                else -> read(ctx, k)
            }
        }
    }

    fun read(ctx: Context, k: String): String = SecureStore.get(sp(ctx), k)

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
        effort: String,
        window: String,
        web: Boolean,
        personaStyle: Boolean,
        autoDecide: Boolean,
        searchProvider: String,
        searchBase: String,
        grokModel: String,
        searchAuth: String,
        searchFields: String,
    ): Boolean {
        val apis = BotStore.loadHttpApis(ctx)
        val normProvider = BotStore.normalizeLlmProvider(llmProvider, apis)
        val normTimeout = localTimeoutSec.coerceIn(
            BotStore.MIN_LOCAL_TIMEOUT_SEC,
            BotStore.MAX_LOCAL_TIMEOUT_SEC,
        )
        val normQuota = localQuotaLimitPercent.coerceIn(
            BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT,
            BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT,
        )
        // 地址和鉴权同一次提交，加密失败时不让新地址配上旧密钥。
        val encryptedAuth = SecureStore.encryptOrNull(searchAuth.trim()) ?: return false
        val prefsOk = sp(ctx).edit()
            .putString("provider", normProvider)
            .putString("enabled_http", if (enabledHttp) "1" else "0")
            .putString("enabled_codex_local", if (enabledCodexLocal) "1" else "0")
            .putString("enabled_agy_local", if (enabledAgyLocal) "1" else "0")
            .putString("judge_provider", BotStore.normalizeSlotProvider(judgeProvider, allowLocal = true, apis))
            .putString("summary_provider", BotStore.normalizeSlotProvider(summaryProvider, allowLocal = true, apis))
            .putString("search_llm_provider", BotStore.normalizeSlotProvider(searchLlmProvider, allowLocal = true, apis))
            .putString("vision_provider", BotStore.normalizeSlotProvider(visionProvider, allowLocal = true, apis))
            .putString("local_quota_limit_percent", normQuota.toString())
            .putString("local_model", localModel.trim())
            .putString("local_model_codex", localModelCodex.trim())
            .putString("local_model_agy", localModelAgy.trim())
            .putString("local_timeout_sec", normTimeout.toString())
            .putString(KEY_PENDING_RUNTIME_SYNC, "1")
            .putString("llm_reasoning_effort", effort.trim())
            .putString("llm_context_window", window.trim().ifBlank { BotStore.DEFAULT_CONTEXT_WINDOW })
            .putString("web_search_enabled", if (web) "1" else "0")
            .putString("search_persona_style", if (personaStyle) "1" else "0")
            .putString("search_auto_decide", if (autoDecide) "1" else "0")
            .putString("search_provider", searchProvider.trim().ifBlank { "deepseek" })
            .putString(BotStore.searchBasePref(searchProvider), searchBase.trim())
            .putString(BotStore.searchAuthPref(searchProvider), encryptedAuth)
            .apply { if (searchProvider == "grok") putString("grok_model", grokModel) }
            .putString("search_fields", searchFields.trim().ifBlank { "results[].title,url,summary" })
            .commit()
        val fileOk = BotStore.writeLlmJson(ctx)
        return prefsOk && fileOk
    }
}
