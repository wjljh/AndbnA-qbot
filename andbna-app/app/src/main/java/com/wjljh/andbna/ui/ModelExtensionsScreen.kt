package com.wjljh.andbna.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.LocalAuthManager
import com.wjljh.andbna.local.LocalCliBridge
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.RuntimeInstaller
import java.util.Locale
import kotlin.math.roundToInt
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelConfirmDialog
import com.wjljh.andbna.ui.component.PanelEllipsisField
import com.wjljh.andbna.ui.component.PanelNotice
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefFooterHint
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text

private const val AUTH_POLL_INTERVAL_MS = 2_000L
private const val TEST_PROMPT = "只回复两个字：收到"
private const val TEST_TIMEOUT_SEC = 60

private data class ManifestComponentInfo(
    val id: String,
    val version: String,
    val sizeBytes: Long,
)

private data class LoginFailureDiagnostic(
    val provider: String,
    val stage: String,
    val code: String,
    val reasonCode: String,
    val exitCode: Int?,
    val elapsedMs: Long?,
    val stderrCaptured: Boolean?,
    val outputDrained: Boolean?,
)

@Stable
private class RuntimeEnvState {
    var statusLoading by mutableStateOf(true)
    var installed by mutableStateOf<Boolean?>(null)
    var installedSizeBytes by mutableLongStateOf(0L)
    var installedVersion by mutableStateOf("")
    var installedComponentVersions by mutableStateOf<Map<String, String>>(emptyMap())

    var manifestLoading by mutableStateOf(false)
    var manifestVersion by mutableStateOf("")
    var manifestTotalBytes by mutableLongStateOf(0L)
    var manifestComponents by mutableStateOf<List<ManifestComponentInfo>>(emptyList())
    var manifestError by mutableStateOf("")

    var uninstallBusy by mutableStateOf(false)
    var noticeText by mutableStateOf("")
    var noticeIsError by mutableStateOf(false)

    val hasManifest: Boolean get() = manifestTotalBytes > 0L && manifestComponents.isNotEmpty()
}

@Stable
private class ExtensionCardState(
    val provider: String,
    val displayName: String,
) {
    var statusLoading by mutableStateOf(true)
    var installed by mutableStateOf<Boolean?>(null)
    var authState by mutableStateOf("")
    var statusDetail by mutableStateOf("正在检测状态…")

    var loginBusy by mutableStateOf(false)
    var loginActive by mutableStateOf(false)
    var loginUrl by mutableStateOf("")
    var loginUserCode by mutableStateOf("")
    var loginPhaseText by mutableStateOf("")
    var loginIsError by mutableStateOf(false)
    var loginDiagnostic by mutableStateOf<LoginFailureDiagnostic?>(null)
    var cliVersion by mutableStateOf("")
    var copyDiagBusy by mutableStateOf(false)

    // Antigravity 授权码输入与提交态
    var agyCodeInput by mutableStateOf("")
    var agyCodeSubmitted by mutableStateOf(false)

    var logoutBusy by mutableStateOf(false)

    var testBusy by mutableStateOf(false)
    var testResultOk by mutableStateOf<Boolean?>(null)
    var testResultText by mutableStateOf("")

    // 登录世代号与三类协程任务：每次启动/取消/登出/卸载递增世代号并取消旧任务，忽略旧代回调
    var loginGen: Long = 0L
    var startJob: Job? = null
    var submitJob: Job? = null
    var pollJob: Job? = null
    var cancelJob: Job? = null

    val isInstalled: Boolean get() = installed == true
    val isLoggedIn: Boolean get() = isInstalled && authState == LocalAuthManager.AUTH_STATE_LOGGED_IN

    fun statusBadgeText(): String = when (installed) {
        null -> "检测中…"
        false -> "未安装"
        true -> {
            val authLabel = when (authState) {
                LocalAuthManager.AUTH_STATE_LOGGED_IN -> "已登录"
                LocalAuthManager.AUTH_STATE_NOT_LOGGED_IN -> "未登录"
                else -> "无法确认"
            }
            "已安装 · $authLabel"
        }
    }

    fun resetLoginUi(
        keepMessage: String = "",
        isError: Boolean = false,
        diagnostic: LoginFailureDiagnostic? = null,
    ) {
        loginBusy = false
        loginActive = false
        loginUrl = ""
        loginUserCode = ""
        agyCodeInput = ""
        agyCodeSubmitted = false
        loginPhaseText = keepMessage
        loginIsError = isError
        loginDiagnostic = if (isError) diagnostic else null
    }
}

/**
 * 「模型拓展」二级页（设置页「模型配置」下方入口及模型配置本地模式快捷入口）。
 *
 * 管理运行在 proot 最小 Linux 环境中的本地 CLI（Codex / Antigravity）：
 *  · 状态检测（LocalAuthManager.status）
 *  · 交互登录（Codex 设备码轮询 / Antigravity 授权码提交 + 轮询）
 *  · 退出登录（带二次确认）
 *  · 连通性测试（LocalCliBridge.complete）
 *
 * 所有 CLI 与认证调用均在 Dispatchers.IO 执行，离开页面或点击取消立即停止轮询并清理会话。
 */
@Composable
fun ModelExtensionsScreen(
    metrics: Metrics,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val env = remember { RuntimeEnvState() }
    val installProgress by RuntimeInstaller.progressFlow.collectAsState()
    val lastOutcome by RuntimeInstaller.lastOutcomeFlow.collectAsState()
    var lastHandledOutcomeSeq by remember { mutableLongStateOf(RuntimeInstaller.lastOutcomeFlow.value?.seq ?: 0L) }
    var confirmUninstall by remember { mutableStateOf(false) }

    val codex = remember { ExtensionCardState(LocalCliRunner.PROVIDER_CODEX, "Codex") }
    val agy = remember { ExtensionCardState(LocalCliRunner.PROVIDER_AGY, "Antigravity") }
    var confirmLogoutTarget by remember { mutableStateOf<ExtensionCardState?>(null) }

    fun fetchManifestInfo() {
        if (env.manifestLoading) return
        env.manifestLoading = true
        env.manifestError = ""
        scope.launch {
            val raw = withContext(Dispatchers.IO) { RuntimeInstaller.fetchManifest() }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            env.manifestLoading = false
            if (obj?.optBoolean("ok", false) == true) {
                val arr = obj.optJSONArray("components")
                val list = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            add(
                                ManifestComponentInfo(
                                    id = item.optString("id", "").trim(),
                                    version = item.optString("version", "").trim(),
                                    sizeBytes = item.optLong("size", 0L),
                                ),
                            )
                        }
                    }
                }
                env.manifestVersion = obj.optString("version", "").trim()
                env.manifestTotalBytes = obj.optLong("totalSizeBytes", list.sumOf { it.sizeBytes })
                env.manifestComponents = list
                env.manifestError = ""
            } else {
                env.manifestError = obj?.optString("message", "").orEmpty().ifBlank { "获取环境清单失败" }
            }
        }
    }

    fun refreshEnvStatus(fetchManifestIfMissing: Boolean = true) {
        env.statusLoading = true
        scope.launch {
            val raw = withContext(Dispatchers.IO) { RuntimeInstaller.status(ctx) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            env.statusLoading = false
            if (obj == null) {
                env.installed = false
                env.installedSizeBytes = 0L
                env.installedVersion = ""
                env.installedComponentVersions = emptyMap()
            } else {
                env.installed = obj.optBoolean("installed", false)
                env.installedSizeBytes = obj.optLong("installedSizeBytes", 0L)
                env.installedVersion = obj.optString("version", "").trim()
                val compVersObj = obj.optJSONObject("componentVersions")
                val compMap = LinkedHashMap<String, String>()
                if (compVersObj != null) {
                    val keys = compVersObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim()
                        val v = compVersObj.optString(k, "").trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) {
                            compMap[k] = v
                        }
                    }
                }
                env.installedComponentVersions = compMap
            }
            if (fetchManifestIfMissing && env.installed == false && !env.hasManifest && !env.manifestLoading) {
                fetchManifestInfo()
            }
        }
    }

    fun startInstall() {
        env.noticeText = ""
        env.noticeIsError = false
        val started = RuntimeInstaller.startInstallAsync(ctx, null)
        if (!started) {
            AppToast.show("环境操作正在进行中")
        }
    }

    fun refreshStatus(state: ExtensionCardState) {
        state.statusLoading = true
        scope.launch {
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.status(state.provider) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.statusLoading = false
            if (obj == null) {
                state.installed = null
                state.authState = LocalAuthManager.AUTH_STATE_UNKNOWN
                state.statusDetail = "状态解析失败"
            } else {
                state.installed = obj.optBoolean("installed", false)
                state.authState = obj.optString("authState", LocalAuthManager.AUTH_STATE_UNKNOWN)
                state.statusDetail = obj.optString("detail", "").ifBlank { state.statusBadgeText() }
            }
        }
    }

    fun stopPolling(state: ExtensionCardState) {
        state.pollJob?.cancel()
        state.pollJob = null
    }

    /** 推进登录世代号并取消所有旧代启动/提交/轮询任务，防止旧回调回写 UI 或新会话。 */
    fun bumpLoginGeneration(state: ExtensionCardState): Long {
        state.loginGen += 1L
        state.startJob?.cancel()
        state.startJob = null
        state.submitJob?.cancel()
        state.submitJob = null
        state.pollJob?.cancel()
        state.pollJob = null
        return state.loginGen
    }

    fun prefetchCliVersionIfNeeded(state: ExtensionCardState) {
        if (!state.isInstalled || state.cliVersion.isNotBlank()) return
        scope.launch {
            val detected = withContext(Dispatchers.IO) {
                runCatching { LocalAuthManager.detectCliVersion(ctx, state.provider) }.getOrDefault("")
            }
            if (detected.isNotBlank()) {
                state.cliVersion = detected
            }
        }
    }

    fun copyLoginDiagnostic(state: ExtensionCardState) {
        val diag = state.loginDiagnostic ?: return
        if (state.copyDiagBusy) return
        val compId = if (state.provider == LocalCliRunner.PROVIDER_CODEX) "codex" else "agy"
        val cachedCliVer = state.cliVersion
        if (cachedCliVer.isNotBlank()) {
            val text = formatLoginDiagnostic(diag, env.installedVersion, cachedCliVer)
            copyToClipboard(ctx, "${state.displayName} 登录诊断信息", text, sensitive = false)
            AppToast.show("已复制诊断信息")
            return
        }
        state.copyDiagBusy = true
        scope.launch {
            val detected = withContext(Dispatchers.IO) {
                runCatching { LocalAuthManager.detectCliVersion(ctx, state.provider) }.getOrDefault("")
            }
            val resolvedEnvVer = env.installedVersion.ifBlank {
                withContext(Dispatchers.IO) {
                    runCatching { RuntimeInstaller.installedEnvVersion(ctx) }.getOrDefault("")
                }
            }
            state.copyDiagBusy = false
            if (detected.isNotBlank()) {
                state.cliVersion = detected
            }
            val resolvedCliVer = detected.ifBlank { env.installedComponentVersions[compId].orEmpty() }
            val text = formatLoginDiagnostic(diag, resolvedEnvVer, resolvedCliVer)
            copyToClipboard(ctx, "${state.displayName} 登录诊断信息", text, sensitive = false)
            AppToast.show("已复制诊断信息")
        }
    }

    fun startPolling(
        state: ExtensionCardState,
        gen: Long,
        immediateFirst: Boolean,
        keepPhaseTextWhilePending: Boolean = false,
    ) {
        stopPolling(state)
        state.pollJob = scope.launch {
            var first = true
            while (isActive && state.loginGen == gen) {
                if (!first || !immediateFirst) {
                    delay(AUTH_POLL_INTERVAL_MS)
                }
                first = false
                if (state.loginGen != gen) break
                val raw = withContext(Dispatchers.IO) { LocalAuthManager.pollLogin(state.provider) }
                if (state.loginGen != gen) break
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                val pollState = obj?.optString("state", "").orEmpty()
                val detail = obj?.optString("detail", "").orEmpty()
                when (pollState) {
                    "loggedIn" -> {
                        state.resetLoginUi(keepMessage = "已登录", isError = false)
                        AppToast.show("${state.displayName} 已登录")
                        refreshStatus(state)
                        break
                    }
                    "failed" -> {
                        val err = detail.ifBlank { "登录失败" }
                        val diag = parseLoginDiagnostic(
                            provider = state.provider,
                            obj = obj,
                            fallbackStage = if (state.agyCodeSubmitted) "VERIFY" else "POLL",
                        )
                        state.resetLoginUi(keepMessage = err, isError = true, diagnostic = diag)
                        prefetchCliVersionIfNeeded(state)
                        AppToast.show(err)
                        refreshStatus(state)
                        break
                    }
                    else -> {
                        if (!keepPhaseTextWhilePending && detail.isNotBlank()) {
                            state.loginPhaseText = detail
                            state.loginIsError = false
                            state.loginDiagnostic = null
                        }
                    }
                }
            }
        }
    }

    fun startLogin(state: ExtensionCardState) {
        val gen = bumpLoginGeneration(state)
        val pendingCancel = state.cancelJob
        state.loginBusy = true
        state.loginIsError = false
        state.loginPhaseText = ""
        state.loginDiagnostic = null
        state.startJob = scope.launch {
            pendingCancel?.join()
            if (state.loginGen != gen) return@launch
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.startLogin(state.provider) }
            if (state.loginGen != gen) return@launch
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.loginBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                state.loginUrl = obj.optString("url", "")
                state.loginUserCode = obj.optString("userCode", "")
                state.agyCodeInput = ""
                state.agyCodeSubmitted = false
                state.loginActive = true
                state.loginIsError = false
                state.loginDiagnostic = null
                if (state.provider == LocalCliRunner.PROVIDER_CODEX) {
                    state.loginPhaseText = "请复制设备码并在浏览器完成登录，页面会自动检查状态"
                    startPolling(state, gen = gen, immediateFirst = false)
                } else {
                    state.loginPhaseText = "请打开授权页完成登录，并在 10 分钟内将授权码粘贴到下方提交"
                    // 等待授权码期间同样周期轮询，及时感知 10 分钟会话超时或登录进程提前退出
                    startPolling(state, gen = gen, immediateFirst = false, keepPhaseTextWhilePending = true)
                }
            } else {
                val code = obj?.optString("code", "").orEmpty()
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "启动登录失败" }
                val line = if (code.isNotBlank()) "$msg（$code）" else msg
                val diag = parseLoginDiagnostic(
                    provider = state.provider,
                    obj = obj,
                    fallbackStage = "START",
                    fallbackCode = code,
                )
                state.resetLoginUi(keepMessage = line, isError = true, diagnostic = diag)
                prefetchCliVersionIfNeeded(state)
                AppToast.show(line)
            }
        }
    }

    fun submitAgyCode(state: ExtensionCardState) {
        if (!state.loginActive || state.loginBusy || state.agyCodeSubmitted) return
        val trimmed = state.agyCodeInput.trim()
        if (trimmed.isEmpty()) {
            AppToast.show("请先粘贴授权码")
            return
        }
        // 提交后尽早清空输入框中的敏感授权码，避免在校验等待期滞留明文状态
        state.agyCodeInput = ""
        val gen = state.loginGen
        // 提交期间暂停等待期轮询，防止与 submitCode 并发竞态
        stopPolling(state)
        state.submitJob?.cancel()
        state.loginBusy = true
        state.loginIsError = false
        state.loginDiagnostic = null
        state.submitJob = scope.launch {
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.submitCode(state.provider, trimmed) }
            if (state.loginGen != gen) return@launch
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.loginBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                state.agyCodeSubmitted = true
                state.loginPhaseText = "授权码已提交，正在确认登录状态…"
                state.loginIsError = false
                state.loginDiagnostic = null
                startPolling(state, gen = gen, immediateFirst = true)
            } else {
                val code = obj?.optString("code", "").orEmpty()
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "提交授权码失败" }
                val line = if (code.isNotBlank()) "$msg（$code）" else msg
                val diag = parseLoginDiagnostic(
                    provider = state.provider,
                    obj = obj,
                    fallbackStage = "SUBMIT_CODE",
                    fallbackCode = code,
                )
                if (code == "INVALID_CODE") {
                    state.loginPhaseText = line
                    state.loginIsError = true
                    state.loginDiagnostic = diag
                    // 会话仍活跃：恢复等待期超时监测
                    startPolling(state, gen = gen, immediateFirst = false, keepPhaseTextWhilePending = true)
                } else {
                    state.resetLoginUi(keepMessage = line, isError = true, diagnostic = diag)
                }
                prefetchCliVersionIfNeeded(state)
                AppToast.show(line)
            }
        }
    }

    fun cancelLogin(state: ExtensionCardState) {
        val gen = bumpLoginGeneration(state)
        state.resetLoginUi(keepMessage = "", isError = false)
        state.cancelJob = scope.launch {
            withContext(Dispatchers.IO) { LocalAuthManager.cancelLogin(state.provider) }
            if (state.loginGen == gen) {
                AppToast.show("已取消登录")
            }
        }
    }

    fun logout(state: ExtensionCardState) {
        bumpLoginGeneration(state)
        val pendingCancel = state.cancelJob
        state.logoutBusy = true
        state.resetLoginUi()
        state.testResultOk = null
        state.testResultText = ""
        scope.launch {
            pendingCancel?.join()
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.logout(state.provider) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.logoutBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                AppToast.show("${state.displayName} 已退出登录")
            } else {
                val code = obj?.optString("code", "").orEmpty()
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "退出登录失败" }
                AppToast.show(if (code.isNotBlank()) "$msg（$code）" else msg)
            }
            refreshStatus(state)
        }
    }

    fun runTest(state: ExtensionCardState) {
        state.testBusy = true
        state.testResultOk = null
        state.testResultText = ""
        scope.launch {
            val quotaLimit = withContext(Dispatchers.IO) {
                BotStore.readEffectiveLocalConfig(ctx).localQuotaLimitPercent
            }
            val reqJson = JSONObject()
                .put("provider", state.provider)
                .put("prompt", TEST_PROMPT)
                .put("timeoutSec", TEST_TIMEOUT_SEC)
                .put("model", "")
                .put("quotaLimitPercent", quotaLimit)
                .toString()
            val raw = withContext(Dispatchers.IO) { LocalCliBridge.complete(reqJson) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.testBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                val text = obj.optString("text", "").trim()
                state.testResultOk = true
                state.testResultText = "测试成功：$text"
            } else {
                val code = obj?.optString("code", LocalCliRunner.CODE_UNKNOWN).orEmpty()
                    .ifBlank { LocalCliRunner.CODE_UNKNOWN }
                val msg = obj?.optString("message", "").orEmpty().trim()
                state.testResultOk = false
                state.testResultText = if (msg.isNotBlank()) {
                    "测试失败（$code）：$msg"
                } else {
                    "测试失败（$code）"
                }
            }
        }
    }

    fun runUninstall() {
        bumpLoginGeneration(codex)
        bumpLoginGeneration(agy)
        codex.resetLoginUi()
        agy.resetLoginUi()
        codex.cliVersion = ""
        agy.cliVersion = ""
        codex.testResultOk = null
        codex.testResultText = ""
        agy.testResultOk = null
        agy.testResultText = ""
        env.uninstallBusy = true
        env.noticeText = ""
        env.noticeIsError = false
        scope.launch {
            val raw = withContext(Dispatchers.IO) { RuntimeInstaller.uninstall(ctx) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            env.uninstallBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                env.noticeText = "运行环境已卸载"
                env.noticeIsError = false
                AppToast.show("已卸载运行环境")
            } else {
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "卸载运行环境失败" }
                env.noticeText = msg
                env.noticeIsError = true
                AppToast.show(msg)
            }
            refreshEnvStatus(fetchManifestIfMissing = true)
            refreshStatus(codex)
            refreshStatus(agy)
        }
    }

    LaunchedEffect(lastOutcome?.seq) {
        val outcome = lastOutcome ?: return@LaunchedEffect
        if (outcome.seq <= lastHandledOutcomeSeq) return@LaunchedEffect
        lastHandledOutcomeSeq = outcome.seq
        when {
            outcome.ok -> {
                env.noticeText = outcome.message.ifBlank { "环境安装完成" }
                env.noticeIsError = false
                AppToast.show("环境安装完成")
            }
            outcome.cancelled -> {
                env.noticeText = "已取消安装"
                env.noticeIsError = false
                AppToast.show("已取消安装")
            }
            else -> {
                val msg = outcome.message.ifBlank { "环境安装失败" }
                env.noticeText = msg
                env.noticeIsError = true
                AppToast.show(msg)
            }
        }
        refreshEnvStatus(fetchManifestIfMissing = !outcome.ok)
        codex.cliVersion = ""
        agy.cliVersion = ""
        refreshStatus(codex)
        refreshStatus(agy)
    }

    LaunchedEffect(Unit) {
        refreshEnvStatus(fetchManifestIfMissing = true)
        refreshStatus(codex)
        refreshStatus(agy)
    }

    // 离开页面时停止所有登录/轮询任务并清理尚未结束的交互登录会话与敏感输入
    DisposableEffect(Unit) {
        onDispose {
            val activeProviders = buildList {
                if (codex.loginActive || codex.loginBusy) add(codex.provider)
                if (agy.loginActive || agy.loginBusy) add(agy.provider)
            }
            bumpLoginGeneration(codex)
            bumpLoginGeneration(agy)
            codex.agyCodeInput = ""
            agy.agyCodeInput = ""
            if (activeProviders.isNotEmpty()) {
                CoroutineScope(Dispatchers.IO).launch {
                    activeProviders.forEach { p ->
                        runCatching { LocalAuthManager.cancelLogin(p) }
                    }
                }
            }
        }
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = "模型拓展",
        onBack = onBack,
    ) {
        // 顶部说明卡
        PrefSection {
            PrefCardContent {
                Text(
                    text = "本地 CLI 模型运行在手机上的最小 Linux 环境（proot）中，使用前需安装并登录对应账号。",
                    fontSize = PanelTokens.SummarySize,
                    color = PanelColors.onSurfaceVariantSummary,
                )
                PanelSecondaryButton(
                    text = if (env.statusLoading || codex.statusLoading || agy.statusLoading) "刷新中…" else "刷新状态",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !env.statusLoading && !codex.statusLoading && !agy.statusLoading &&
                        !installProgress.active && !env.uninstallBusy,
                    onClick = {
                        refreshEnvStatus(fetchManifestIfMissing = true)
                        refreshStatus(codex)
                        refreshStatus(agy)
                    },
                )
            }
        }

        // 环境区块
        RuntimeEnvironmentSection(
            env = env,
            progress = installProgress,
            onRetryManifest = { fetchManifestInfo() },
            onInstall = { startInstall() },
            onCancelInstall = { RuntimeInstaller.cancel() },
            onUninstallClick = { confirmUninstall = true },
        )

        val envMutating = installProgress.active || env.uninstallBusy

        // Codex 卡片
        ExtensionProviderCard(
            state = codex,
            isCodex = true,
            envBusy = envMutating,
            onLogin = { startLogin(codex) },
            onCopyCode = {
                copyToClipboard(ctx, "Codex 设备码", codex.loginUserCode, sensitive = true)
                AppToast.show("已复制设备码")
            },
            onOpenUrl = { openExternalUrl(ctx, codex.loginUrl) },
            onSubmitCode = {},
            onCancelLogin = { cancelLogin(codex) },
            onCopyDiagnostic = { copyLoginDiagnostic(codex) },
            onLogoutClick = { confirmLogoutTarget = codex },
            onTest = { runTest(codex) },
        )

        // Antigravity 卡片
        ExtensionProviderCard(
            state = agy,
            isCodex = false,
            envBusy = envMutating,
            onLogin = { startLogin(agy) },
            onCopyCode = {},
            onOpenUrl = { openExternalUrl(ctx, agy.loginUrl) },
            onSubmitCode = { submitAgyCode(agy) },
            onCancelLogin = { cancelLogin(agy) },
            onCopyDiagnostic = { copyLoginDiagnostic(agy) },
            onLogoutClick = { confirmLogoutTarget = agy },
            onTest = { runTest(agy) },
        )

        PrefFooterHint(text = "环境安装、登录与测试均在后台线程执行；离开本页会自动停止登录轮询。")
    }

    PanelConfirmDialog(
        show = confirmUninstall,
        title = "卸载运行环境",
        body = "确认卸载本地模型运行环境？卸载将同时删除 Codex 与 Antigravity 的登录态，之后需重新安装并登录。",
        confirmLabel = "卸载",
        onConfirm = {
            confirmUninstall = false
            runUninstall()
        },
        onDismiss = { confirmUninstall = false },
    )

    val target = confirmLogoutTarget
    PanelConfirmDialog(
        show = target != null,
        title = "退出 ${target?.displayName.orEmpty()} 登录",
        body = "确认退出 ${target?.displayName.orEmpty()} 本地登录状态？退出后需重新登录才能使用本地 CLI。",
        confirmLabel = "退出登录",
        onConfirm = {
            val t = target
            confirmLogoutTarget = null
            if (t != null) logout(t)
        },
        onDismiss = { confirmLogoutTarget = null },
    )
}

@Composable
private fun RuntimeEnvironmentSection(
    env: RuntimeEnvState,
    progress: RuntimeInstaller.InstallProgress,
    onRetryManifest: () -> Unit,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onUninstallClick: () -> Unit,
) {
    PrefSection(title = "环境") {
        when {
            progress.active -> {
                PrefBasicRow(
                    title = "运行环境",
                    summary = progress.phase.ifBlank { "正在准备安装…" },
                    endActions = {
                        Text(
                            text = "${progress.percent}%",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = PanelColors.primary,
                        )
                    },
                )
                PrefCardContent {
                    val fraction = (progress.percent / 100f).coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(PanelColors.surfaceContainerHigh),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fraction)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(3.dp))
                                .background(PanelColors.primary),
                        )
                    }
                    if (progress.detail.isNotBlank()) {
                        Text(
                            text = progress.detail,
                            fontSize = PanelTokens.SummarySize,
                            color = PanelColors.onSurfaceVariantSummary,
                        )
                    }
                    PanelSecondaryButton(
                        text = if (progress.cancelling) "取消中…" else "取消",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !progress.cancelling,
                        onClick = onCancelInstall,
                    )
                }
            }

            env.statusLoading && env.installed == null -> {
                PrefBasicRow(
                    title = "运行环境",
                    summary = "正在检测本地运行环境…",
                    endText = "检测中…",
                )
            }

            env.installed == true -> {
                val versionBadge = if (env.installedVersion.isNotBlank()) {
                    "已安装 · ${env.installedVersion}"
                } else {
                    "已安装"
                }
                val sizeSummary = if (env.installedSizeBytes > 0L) {
                    "本地占用 ${formatByteSize(env.installedSizeBytes)}，重新安装不会清除登录态"
                } else {
                    "本地运行环境已就绪，重新安装不会清除登录态"
                }
                PrefBasicRow(
                    title = "运行环境",
                    summary = sizeSummary,
                    endActions = {
                        Text(
                            text = versionBadge,
                            fontSize = 14.sp,
                            color = PanelColors.primary,
                        )
                    },
                )
                if (env.noticeText.isNotBlank()) {
                    PrefCardContent {
                        PanelNotice(text = env.noticeText, isError = env.noticeIsError)
                    }
                }
                PrefDivider()
                PrefCardContent {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                    ) {
                        PanelPrimaryButton(
                            text = "重新安装",
                            modifier = Modifier.weight(1f),
                            enabled = !env.uninstallBusy,
                            onClick = onInstall,
                        )
                        PanelSecondaryButton(
                            text = if (env.uninstallBusy) "卸载中…" else "卸载",
                            modifier = Modifier.weight(1f),
                            danger = true,
                            enabled = !env.uninstallBusy,
                            onClick = onUninstallClick,
                        )
                    }
                }
            }

            else -> {
                val summary = when {
                    env.manifestLoading -> "正在获取环境组件清单…"
                    env.hasManifest -> {
                        val parts = env.manifestComponents.joinToString("、") { comp ->
                            "${manifestComponentName(comp.id)} ${formatByteSize(comp.sizeBytes)}"
                        }
                        val verPrefix = if (env.manifestVersion.isNotBlank()) "版本 ${env.manifestVersion} · " else ""
                        "$verPrefix$parts"
                    }
                    env.manifestError.isNotBlank() -> "获取环境清单失败，请重试"
                    else -> "尚未安装本地模型运行环境"
                }
                PrefBasicRow(
                    title = "运行环境",
                    summary = summary,
                    endText = "未安装",
                )
                if (env.manifestError.isNotBlank()) {
                    PrefCardContent {
                        PanelNotice(text = env.manifestError, isError = true)
                    }
                } else if (env.noticeText.isNotBlank()) {
                    PrefCardContent {
                        PanelNotice(text = env.noticeText, isError = env.noticeIsError)
                    }
                }
                PrefDivider()
                PrefCardContent {
                    if (env.manifestError.isNotBlank() && !env.hasManifest) {
                        PanelPrimaryButton(
                            text = if (env.manifestLoading) "获取中…" else "重试",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !env.manifestLoading,
                            onClick = onRetryManifest,
                        )
                    } else {
                        val installLabel = if (env.manifestLoading) {
                            "获取清单中…"
                        } else if (env.hasManifest) {
                            "安装环境（约 ${formatApproxMb(env.manifestTotalBytes)}）"
                        } else {
                            "安装环境"
                        }
                        PanelPrimaryButton(
                            text = installLabel,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !env.manifestLoading && !env.uninstallBusy,
                            onClick = onInstall,
                        )
                    }
                }
            }
        }
    }
}

private fun manifestComponentName(id: String): String = when (id) {
    "base" -> "基础"
    "glibc" -> "运行库"
    "codex" -> "Codex"
    "agy" -> "Antigravity"
    else -> id
}

private fun formatApproxMb(bytes: Long): String {
    val mb = (bytes / 1_000_000.0).roundToInt().coerceAtLeast(1)
    return "$mb MB"
}

private fun formatByteSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.US, "%.0f KB", bytes / 1_000.0)
    else -> "$bytes B"
}

@Composable
private fun ExtensionProviderCard(
    state: ExtensionCardState,
    isCodex: Boolean,
    envBusy: Boolean,
    onLogin: () -> Unit,
    onCopyCode: () -> Unit,
    onOpenUrl: () -> Unit,
    onSubmitCode: () -> Unit,
    onCancelLogin: () -> Unit,
    onCopyDiagnostic: () -> Unit,
    onLogoutClick: () -> Unit,
    onTest: () -> Unit,
) {
    PrefSection(title = state.displayName) {
        PrefBasicRow(
            title = "状态",
            summary = if (state.statusLoading) "正在检查安装与登录状态…" else state.statusDetail,
            endActions = {
                Text(
                    text = state.statusBadgeText(),
                    fontSize = 14.sp,
                    color = if (state.isLoggedIn) PanelColors.primary else PanelColors.onSurfaceVariantSummary,
                )
            },
        )

        if (state.loginActive) {
            PrefDivider()
            PrefCardContent {
                if (isCodex) {
                    Text(
                        text = "设备码",
                        fontSize = PanelTokens.SummarySize,
                        fontWeight = FontWeight(550),
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                PanelColors.surfaceContainer,
                                RoundedCornerShape(PanelTokens.CardRadius),
                            )
                            .border(
                                1.dp,
                                PanelColors.dividerLine,
                                RoundedCornerShape(PanelTokens.CardRadius),
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = state.loginUserCode,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 2.sp,
                            textAlign = TextAlign.Center,
                            color = PanelColors.onSurface,
                        )
                    }
                    if (state.loginPhaseText.isNotBlank()) {
                        PanelNotice(text = state.loginPhaseText, isError = state.loginIsError)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                    ) {
                        PanelPrimaryButton(
                            text = "复制",
                            modifier = Modifier.weight(1f),
                            enabled = state.loginUserCode.isNotBlank(),
                            onClick = onCopyCode,
                        )
                        PanelPrimaryButton(
                            text = "打开登录页",
                            modifier = Modifier.weight(1f),
                            enabled = state.loginUrl.isNotBlank(),
                            onClick = onOpenUrl,
                        )
                    }
                    PanelSecondaryButton(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelLogin,
                    )
                } else {
                    if (state.loginPhaseText.isNotBlank()) {
                        PanelNotice(text = state.loginPhaseText, isError = state.loginIsError)
                        if (state.loginIsError && state.loginDiagnostic != null) {
                            PanelSecondaryButton(
                                text = if (state.copyDiagBusy) "正在收集诊断信息…" else "复制诊断信息",
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !state.copyDiagBusy,
                                onClick = onCopyDiagnostic,
                            )
                        }
                    }
                    PanelPrimaryButton(
                        text = "打开授权页",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = state.loginUrl.isNotBlank(),
                        onClick = onOpenUrl,
                    )
                    PanelEllipsisField(
                        value = state.agyCodeInput,
                        onValueChange = {
                            if (!state.agyCodeSubmitted && !state.loginBusy) {
                                state.agyCodeInput = it
                            }
                        },
                        hint = "粘贴浏览器返回的授权码",
                        label = "授权码",
                        mono = true,
                        secret = true,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                    ) {
                        PanelPrimaryButton(
                            text = if (state.loginBusy || state.agyCodeSubmitted) "校验中…" else "提交",
                            modifier = Modifier.weight(1f),
                            enabled = !state.loginBusy && !state.agyCodeSubmitted && state.agyCodeInput.isNotBlank(),
                            onClick = onSubmitCode,
                        )
                        PanelSecondaryButton(
                            text = "取消",
                            modifier = Modifier.weight(1f),
                            onClick = onCancelLogin,
                        )
                    }
                }
            }
        } else if (state.loginPhaseText.isNotBlank()) {
            PrefCardContent {
                PanelNotice(text = state.loginPhaseText, isError = state.loginIsError)
                if (state.loginIsError && state.loginDiagnostic != null) {
                    PanelSecondaryButton(
                        text = if (state.copyDiagBusy) "正在收集诊断信息…" else "复制诊断信息",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.copyDiagBusy,
                        onClick = onCopyDiagnostic,
                    )
                }
            }
        }

        if (state.testResultText.isNotBlank()) {
            PrefCardContent {
                PanelNotice(text = state.testResultText, isError = state.testResultOk == false)
            }
        }

        PrefDivider()
        PrefCardContent {
            val anyBusy = envBusy || state.loginBusy || state.logoutBusy || state.testBusy
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
            ) {
                PanelPrimaryButton(
                    text = if (state.loginBusy && !state.loginActive) "启动中…" else "登录",
                    modifier = Modifier.weight(1f),
                    enabled = state.isInstalled && !anyBusy && !state.loginActive,
                    onClick = onLogin,
                )
                PanelSecondaryButton(
                    text = if (state.logoutBusy) "退出中…" else "退出登录",
                    modifier = Modifier.weight(1f),
                    danger = true,
                    enabled = state.isInstalled &&
                        state.authState != LocalAuthManager.AUTH_STATE_NOT_LOGGED_IN &&
                        !anyBusy && !state.loginActive,
                    onClick = onLogoutClick,
                )
                PanelSecondaryButton(
                    text = if (state.testBusy) "测试中…" else "测试",
                    modifier = Modifier.weight(1f),
                    enabled = state.isInstalled && !anyBusy && !state.loginActive,
                    onClick = onTest,
                )
            }
        }
    }
}

private fun parseLoginDiagnostic(
    provider: String,
    obj: JSONObject?,
    fallbackStage: String,
    fallbackCode: String = "",
): LoginFailureDiagnostic {
    val stage = obj?.optString("stage", "").orEmpty().trim().ifBlank { fallbackStage }
    val code = obj?.optString("code", "").orEmpty().trim().ifBlank { fallbackCode }
    val reason = obj?.optString("reasonCode", "").orEmpty().trim()
        .ifBlank { code.ifBlank { "UNKNOWN" } }
    val exitCode = if (obj != null && obj.has("exitCode") && !obj.isNull("exitCode")) {
        runCatching { obj.getInt("exitCode") }.getOrNull()
    } else {
        null
    }
    val elapsedMs = if (obj != null && obj.has("elapsedMs") && !obj.isNull("elapsedMs")) {
        runCatching { obj.getLong("elapsedMs") }.getOrNull()
    } else {
        null
    }
    val stderrCaptured = if (obj != null && obj.has("stderrCaptured") && !obj.isNull("stderrCaptured")) {
        runCatching { obj.getBoolean("stderrCaptured") }.getOrNull()
    } else {
        null
    }
    val outputDrained = if (obj != null && obj.has("outputDrained") && !obj.isNull("outputDrained")) {
        runCatching { obj.getBoolean("outputDrained") }.getOrNull()
    } else {
        null
    }
    return LoginFailureDiagnostic(
        provider = provider,
        stage = stage,
        code = code,
        reasonCode = reason,
        exitCode = exitCode,
        elapsedMs = elapsedMs,
        stderrCaptured = stderrCaptured,
        outputDrained = outputDrained,
    )
}

private fun formatLoginDiagnostic(
    diag: LoginFailureDiagnostic,
    envVersion: String,
    cliVersion: String,
): String {
    val cliKey = if (diag.provider == LocalCliRunner.PROVIDER_CODEX) "codex" else "agy"
    return buildList {
        add("provider=${diag.provider}")
        add("env=${envVersion.ifBlank { "unknown" }}")
        add("$cliKey=${cliVersion.ifBlank { "unknown" }}")
        add("stage=${diag.stage.ifBlank { "UNKNOWN" }}")
        if (diag.exitCode != null) {
            add("exit=${diag.exitCode}")
        }
        add("reason=${diag.reasonCode.ifBlank { "UNKNOWN" }}")
        if (diag.code.isNotBlank()) {
            add("code=${diag.code}")
        }
        if (diag.elapsedMs != null) {
            add("elapsedMs=${diag.elapsedMs}")
        }
        if (diag.stderrCaptured != null) {
            add("stderrCaptured=${diag.stderrCaptured}")
        }
        if (diag.outputDrained != null) {
            add("outputDrained=${diag.outputDrained}")
        }
    }.joinToString("\n")
}

private fun copyToClipboard(ctx: Context, label: String, text: String, sensitive: Boolean = false) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, text)
    if (sensitive) {
        val extras = PersistableBundle().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            } else {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        clip.description.extras = extras
    }
    cm.setPrimaryClip(clip)
}

private fun openExternalUrl(ctx: Context, url: String) {
    val clean = url.trim()
    if (!clean.startsWith("https://")) {
        AppToast.show("授权链接无效")
        return
    }
    val ok = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }.isSuccess
    if (!ok) {
        AppToast.show("无法打开浏览器")
    }
}
