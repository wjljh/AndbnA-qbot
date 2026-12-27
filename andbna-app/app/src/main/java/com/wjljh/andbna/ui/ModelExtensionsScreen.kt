package com.wjljh.andbna.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.LocalAuthManager
import com.wjljh.andbna.local.LocalCliBridge
import com.wjljh.andbna.local.LocalCliRunner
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

    // Antigravity 授权码输入与提交态
    var agyCodeInput by mutableStateOf("")
    var agyCodeSubmitted by mutableStateOf(false)

    var logoutBusy by mutableStateOf(false)

    var testBusy by mutableStateOf(false)
    var testResultOk by mutableStateOf<Boolean?>(null)
    var testResultText by mutableStateOf("")

    var pollJob: Job? = null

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

    fun resetLoginUi(keepMessage: String = "", isError: Boolean = false) {
        loginBusy = false
        loginActive = false
        loginUrl = ""
        loginUserCode = ""
        agyCodeInput = ""
        agyCodeSubmitted = false
        loginPhaseText = keepMessage
        loginIsError = isError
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

    val codex = remember { ExtensionCardState(LocalCliRunner.PROVIDER_CODEX, "Codex") }
    val agy = remember { ExtensionCardState(LocalCliRunner.PROVIDER_AGY, "Antigravity") }
    var confirmLogoutTarget by remember { mutableStateOf<ExtensionCardState?>(null) }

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

    fun startPolling(state: ExtensionCardState, immediateFirst: Boolean) {
        stopPolling(state)
        state.pollJob = scope.launch {
            var first = true
            while (isActive) {
                if (!first || !immediateFirst) {
                    delay(AUTH_POLL_INTERVAL_MS)
                }
                first = false
                val raw = withContext(Dispatchers.IO) { LocalAuthManager.pollLogin(state.provider) }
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
                        state.resetLoginUi(keepMessage = err, isError = true)
                        AppToast.show(err)
                        refreshStatus(state)
                        break
                    }
                    else -> {
                        if (detail.isNotBlank()) {
                            state.loginPhaseText = detail
                            state.loginIsError = false
                        }
                    }
                }
            }
        }
    }

    fun startLogin(state: ExtensionCardState) {
        stopPolling(state)
        state.loginBusy = true
        state.loginIsError = false
        state.loginPhaseText = ""
        scope.launch {
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.startLogin(state.provider) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.loginBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                state.loginUrl = obj.optString("url", "")
                state.loginUserCode = obj.optString("userCode", "")
                state.agyCodeInput = ""
                state.agyCodeSubmitted = false
                state.loginActive = true
                state.loginIsError = false
                if (state.provider == LocalCliRunner.PROVIDER_CODEX) {
                    state.loginPhaseText = "请复制设备码并在浏览器完成登录，页面会自动检查状态"
                    startPolling(state, immediateFirst = false)
                } else {
                    state.loginPhaseText = "请打开授权页完成登录，并将授权码粘贴到下方提交"
                }
            } else {
                val code = obj?.optString("code", "").orEmpty()
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "启动登录失败" }
                val line = if (code.isNotBlank()) "$msg（$code）" else msg
                state.resetLoginUi(keepMessage = line, isError = true)
                AppToast.show(line)
            }
        }
    }

    fun submitAgyCode(state: ExtensionCardState) {
        val trimmed = state.agyCodeInput.trim()
        if (trimmed.isEmpty()) {
            AppToast.show("请先粘贴授权码")
            return
        }
        state.loginBusy = true
        state.loginIsError = false
        scope.launch {
            val raw = withContext(Dispatchers.IO) { LocalAuthManager.submitCode(state.provider, trimmed) }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            state.loginBusy = false
            if (obj?.optBoolean("ok", false) == true) {
                state.agyCodeSubmitted = true
                state.loginPhaseText = "授权码已提交，正在确认登录状态…"
                state.loginIsError = false
                startPolling(state, immediateFirst = true)
            } else {
                val code = obj?.optString("code", "").orEmpty()
                val msg = obj?.optString("message", "").orEmpty().ifBlank { "提交授权码失败" }
                val line = if (code.isNotBlank()) "$msg（$code）" else msg
                if (code == "INVALID_CODE") {
                    state.loginPhaseText = line
                    state.loginIsError = true
                } else {
                    state.resetLoginUi(keepMessage = line, isError = true)
                }
                AppToast.show(line)
            }
        }
    }

    fun cancelLogin(state: ExtensionCardState) {
        stopPolling(state)
        state.resetLoginUi(keepMessage = "", isError = false)
        scope.launch {
            withContext(Dispatchers.IO) { LocalAuthManager.cancelLogin(state.provider) }
            AppToast.show("已取消登录")
        }
    }

    fun logout(state: ExtensionCardState) {
        stopPolling(state)
        state.logoutBusy = true
        state.resetLoginUi()
        state.testResultOk = null
        state.testResultText = ""
        scope.launch {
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
            val reqJson = JSONObject()
                .put("provider", state.provider)
                .put("prompt", TEST_PROMPT)
                .put("timeoutSec", TEST_TIMEOUT_SEC)
                .put("model", "")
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

    LaunchedEffect(Unit) {
        refreshStatus(codex)
        refreshStatus(agy)
    }

    // 离开页面时停止所有轮询，并清理尚未结束的交互登录会话
    DisposableEffect(Unit) {
        onDispose {
            stopPolling(codex)
            stopPolling(agy)
            val activeProviders = buildList {
                if (codex.loginActive || codex.loginBusy) add(codex.provider)
                if (agy.loginActive || agy.loginBusy) add(agy.provider)
            }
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
                    text = if (codex.statusLoading || agy.statusLoading) "刷新中…" else "刷新状态",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !codex.statusLoading && !agy.statusLoading,
                    onClick = {
                        refreshStatus(codex)
                        refreshStatus(agy)
                    },
                )
            }
        }

        // Codex 卡片
        ExtensionProviderCard(
            state = codex,
            isCodex = true,
            onLogin = { startLogin(codex) },
            onCopyCode = {
                copyToClipboard(ctx, "Codex 设备码", codex.loginUserCode)
                AppToast.show("已复制设备码")
            },
            onOpenUrl = { openExternalUrl(ctx, codex.loginUrl) },
            onSubmitCode = {},
            onCancelLogin = { cancelLogin(codex) },
            onLogoutClick = { confirmLogoutTarget = codex },
            onTest = { runTest(codex) },
        )

        // Antigravity 卡片
        ExtensionProviderCard(
            state = agy,
            isCodex = false,
            onLogin = { startLogin(agy) },
            onCopyCode = {},
            onOpenUrl = { openExternalUrl(ctx, agy.loginUrl) },
            onSubmitCode = { submitAgyCode(agy) },
            onCancelLogin = { cancelLogin(agy) },
            onLogoutClick = { confirmLogoutTarget = agy },
            onTest = { runTest(agy) },
        )

        PrefFooterHint(text = "登录与测试均在后台线程执行；离开本页会自动停止登录轮询。")
    }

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
private fun ExtensionProviderCard(
    state: ExtensionCardState,
    isCodex: Boolean,
    onLogin: () -> Unit,
    onCopyCode: () -> Unit,
    onOpenUrl: () -> Unit,
    onSubmitCode: () -> Unit,
    onCancelLogin: () -> Unit,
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
            }
        }

        if (state.testResultText.isNotBlank()) {
            PrefCardContent {
                PanelNotice(text = state.testResultText, isError = state.testResultOk == false)
            }
        }

        PrefDivider()
        PrefCardContent {
            val anyBusy = state.loginBusy || state.logoutBusy || state.testBusy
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

private fun copyToClipboard(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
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
