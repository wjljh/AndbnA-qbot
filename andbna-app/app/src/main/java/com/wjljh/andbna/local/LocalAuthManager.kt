package com.wjljh.andbna.local

import android.content.Context
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import com.wjljh.andbna.data.appContext
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.URI
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 本地模型 CLI 登录状态与交互式登录管理器（codex-local / agy-local）。
 *
 * 所有子进程均复用 [LocalCliRunner] 的 proot + setsid 隔离进程组运行在
 * `files/model-runtime/rootfs` 中（永不调用 su）：
 * - codex-local: `codex app-server --stdio` JSON-RPC 2.0（chatgptDeviceCode / account/read / account/logout）
 * - agy-local: `agy login --status` / `agy login --no-browser`（stdin 接收授权码）/ `agy logout`
 *
 * 凭据目录属主说明：
 * - codex 凭据隔离在 `rootfs/home/codex/.codex`，agy 凭据隔离在 `rootfs/home/agy/.gemini`。
 * - 若历史版本曾通过 `su + chroot` 运行过 CLI，凭据目录/文件可能变成 `uid=0 (root)` 属主并带 `0600/0700` 权限，
 *   导致免 root 的 proot 进程访问凭据失败（EACCES）。
 * - 本管理器不会自动提权修改属主；检测到属主与当前应用 UID 不一致时会返回明确诊断，
 *   运维侧需在部署/恢复时统一 `chown -R <appUid>:<appUid>` + `restorecon` 修复凭据目录属主。
 *
 * 安全约束：
 * - 日志与错误返回值统一白名单化，不透传 CLI 原始错误文本或异常 message，不记录 token、授权 URL 或设备码。
 * - 登录会话最长存活 10 分钟，按 provider 原子登记代际（generation），支持启动期取消与隔离进程组回收。
 */
@Keep
object LocalAuthManager {

    private const val TAG = "LocalAuthManager"

    private const val LOGIN_TIMEOUT_MS = 10L * 60L * 1000L
    private const val STARTUP_TIMEOUT_MS = 30L * 1000L
    private const val STATUS_TIMEOUT_SEC = 15L
    private const val LOGOUT_TIMEOUT_SEC = 20L
    private const val SUBMIT_WRITE_TIMEOUT_MS = 5L * 1000L
    private const val SUBMIT_EXIT_TIMEOUT_SEC = 30L
    private const val ACCOUNT_READ_TIMEOUT_MS = 15L * 1000L
    private const val CANCEL_RPC_GRACE_MS = 200L
    private const val AGY_URL_SETTLE_MS = 250L

    private const val MAX_STDOUT_BYTES = 256 * 1024
    private const val MAX_STDERR_BYTES = 128 * 1024
    private const val MAX_JSONL_FRAME_BYTES = 4 * 1024 * 1024
    private const val MAX_SUBMIT_CODE_BYTES = 8192
    private const val MAX_AGY_SCAN_BUFFER_CHARS = 16 * 1024
    private const val MAX_PENDING_NOTIFICATIONS = 16
    private const val MAX_URL_LENGTH = 4096

    const val AUTH_STATE_LOGGED_IN = "loggedIn"
    const val AUTH_STATE_NOT_LOGGED_IN = "notLoggedIn"
    const val AUTH_STATE_UNKNOWN = "unknown"

    private const val STATE_PENDING = "pending"
    private const val STATE_LOGGED_IN = "loggedIn"
    private const val STATE_FAILED = "failed"

    private const val CODE_UNSUPPORTED_PROVIDER = "UNSUPPORTED_PROVIDER"
    private const val CODE_NOT_INSTALLED = LocalCliRunner.CODE_NOT_INSTALLED
    private const val CODE_TIMEOUT = LocalCliRunner.CODE_TIMEOUT
    private const val CODE_BAD_OUTPUT = LocalCliRunner.CODE_BAD_OUTPUT
    private const val CODE_UNKNOWN = LocalCliRunner.CODE_UNKNOWN
    private const val CODE_LOGIN_FAILED = "LOGIN_FAILED"
    private const val CODE_LOGOUT_FAILED = "LOGOUT_FAILED"
    private const val CODE_NO_ACTIVE_LOGIN = "NO_ACTIVE_LOGIN"
    private const val CODE_INVALID_CODE = "INVALID_CODE"
    private const val CODE_ALREADY_SUBMITTED = "ALREADY_SUBMITTED"
    private const val CODE_UNSUPPORTED = "UNSUPPORTED"

    private val ANSI_ESCAPE_REGEX =
        Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")
    private val URL_CANDIDATE_REGEX = Regex("""https://[^\s"'<>)\]}]+""")
    private val SAFE_ACCOUNT_TOKEN_REGEX = Regex("""^[A-Za-z0-9._-]{1,32}$""")
    private val SIMPLE_EMAIL_REGEX = Regex("""^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}$""")

    // 锁顺序约定：始终先获取 stateLock，再获取 session.lock（绝不反向嵌套，且不在锁内执行阻塞 I/O 或 kill）
    private val stateLock = Any()
    private val generationSeq = AtomicLong(0L)
    private val sessions = mutableMapOf<String, LoginSession>()

    private enum class Phase {
        STARTING,
        ACTIVE,
        TERMINAL,
    }

    private data class SessionSnapshot(
        val phase: Phase,
        val state: String,
        val detail: String,
        val cancelled: Boolean,
        val codeSubmitted: Boolean,
        val awaitingVerify: Boolean,
    )

    private sealed class RpcReadEvent {
        data class Response(val payload: JSONObject) : RpcReadEvent()
        object FrameTooLarge : RpcReadEvent()
        object Eof : RpcReadEvent()
        object Cancelled : RpcReadEvent()
        object IoFailed : RpcReadEvent()
    }

    private sealed class UrlWaitEvent {
        data class Found(val url: String) : UrlWaitEvent()
        object Eof : UrlWaitEvent()
        object Cancelled : UrlWaitEvent()
    }

    private sealed class BoundedLineResult {
        data class Line(val text: String) : BoundedLineResult()
        object Eof : BoundedLineResult()
        object FrameTooLarge : BoundedLineResult()
        data class IoError(val cause: Throwable) : BoundedLineResult()
    }

    private class LoginSession(
        val provider: String,
        val generation: Long,
        val startedAtMs: Long,
        val deadlineMs: Long,
    ) {
        val lock = Any()
        val writeLock = Any()
        val cleanupLock = Any()
        val doneLatch = CountDownLatch(1)
        val bindingLatch = CountDownLatch(1)
        val cleanedUp = AtomicBoolean(false)

        // 以下字段均由 lock 保护
        var phase: Phase = Phase.STARTING
        var state: String = STATE_PENDING
        var detail: String = "正在启动登录会话"
        var cancelled: Boolean = false
        var codeSubmitted: Boolean = false
        var awaitingVerify: Boolean = false
        var eofSeen: Boolean = false

        var process: Process? = null
        var verifiedPgrp: Int = -1
        var loginId: String = ""
        var url: String = ""
        var userCode: String = ""
        var stdinWriter: BufferedWriter? = null
        var stdinStream: OutputStream? = null

        val pendingNotifications = ArrayDeque<JSONObject>()
        private val startupCancelHooks = mutableListOf<() -> Unit>()

        // 仅用于内部分类，绝不透传原始文本给外部调用方
        private val stderrInternal = StringBuilder()

        fun registerStartupCancelHook(hook: () -> Unit) {
            val fireImmediately = synchronized(lock) {
                if (cancelled || phase == Phase.TERMINAL) {
                    true
                } else {
                    startupCancelHooks.add(hook)
                    false
                }
            }
            if (fireImmediately) {
                runCatching { hook() }
            }
        }

        fun fireStartupCancelHooks() {
            val hooks = synchronized(lock) {
                val copy = startupCancelHooks.toList()
                startupCancelHooks.clear()
                copy
            }
            for (h in hooks) {
                runCatching { h() }
            }
            bindingLatch.countDown()
        }

        fun clearStartupCancelHooks() {
            synchronized(lock) {
                startupCancelHooks.clear()
            }
        }

        fun attachProcess(
            proc: Process,
            pgrp: Int,
            writer: BufferedWriter? = null,
            stream: OutputStream? = null,
        ): Boolean = synchronized(lock) {
            if (cancelled || phase == Phase.TERMINAL) {
                false
            } else {
                process = proc
                verifiedPgrp = pgrp
                stdinWriter = writer
                stdinStream = stream
                true
            }
        }

        fun snapshot(): SessionSnapshot = synchronized(lock) {
            SessionSnapshot(
                phase = phase,
                state = state,
                detail = detail,
                cancelled = cancelled,
                codeSubmitted = codeSubmitted,
                awaitingVerify = awaitingVerify,
            )
        }

        fun processSnapshot(): Pair<Process?, Int> = synchronized(lock) {
            process to verifiedPgrp
        }

        fun appendStderrInternal(chunk: String) {
            if (chunk.isEmpty()) return
            synchronized(stderrInternal) {
                if (stderrInternal.length < 4096) {
                    val remaining = 4096 - stderrInternal.length
                    if (stderrInternal.isNotEmpty() && remaining > 1) {
                        stderrInternal.append('\n')
                    }
                    stderrInternal.append(chunk.take((4096 - stderrInternal.length).coerceAtLeast(0)))
                }
            }
        }

        fun rawStderrInternal(): String = synchronized(stderrInternal) {
            stderrInternal.toString()
        }
    }

    private data class CommandResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val launchFailed: Boolean = false,
    )

    private data class AccountReadResult(
        val ok: Boolean,
        val loggedIn: Boolean,
        val detail: String,
    )

    // ───────────────────────────── 公共 @JvmStatic API ─────────────────────────────

    @Keep
    @JvmStatic
    fun status(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return statusJson(installed = false, authState = AUTH_STATE_UNKNOWN, detail = "不支持的 provider")
        }
        val ctx = getAppContextOrNull()
            ?: return statusJson(installed = false, authState = AUTH_STATE_UNKNOWN, detail = "应用上下文未初始化")

        if (!isProviderInstalled(ctx, p)) {
            return statusJson(installed = false, authState = AUTH_STATE_NOT_LOGGED_IN, detail = "本地 CLI 未安装")
        }

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> checkCodexStatus(ctx)
                LocalCliRunner.PROVIDER_AGY -> checkAgyStatus(ctx)
                else -> statusJson(installed = false, authState = AUTH_STATE_UNKNOWN, detail = "不支持的 provider")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "status($p) 异常: ${t.javaClass.simpleName}")
            statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = "状态检查发生内部异常")
        }
    }

    @Keep
    @JvmStatic
    fun startLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
        }
        val ctx = getAppContextOrNull()
            ?: return errorJson(CODE_UNKNOWN, "应用上下文未初始化")

        if (!isProviderInstalled(ctx, p)) {
            return errorJson(CODE_NOT_INSTALLED, "本地 CLI 未安装")
        }
        if (!LocalCliRunner.hasProotBinaries(ctx)) {
            return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")
        }

        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + LOGIN_TIMEOUT_MS
        val session = LoginSession(
            provider = p,
            generation = generationSeq.incrementAndGet(),
            startedAtMs = startedAt,
            deadlineMs = deadline,
        )

        // 原子登记 STARTING 会话，同时取出并作废同 provider 的旧代会话
        val previous = synchronized(stateLock) {
            val old = sessions[p]
            sessions[p] = session
            old
        }
        if (previous != null) {
            cancelSession(previous, reason = "已启动新的登录会话")
        }

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> startCodexLogin(ctx, session)
                LocalCliRunner.PROVIDER_AGY -> startAgyLogin(ctx, session)
                else -> {
                    failStartupSession(session, "不支持的 provider")
                    errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startLogin($p) 异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "启动登录发生内部异常")
            errorJson(CODE_UNKNOWN, "启动登录发生内部异常")
        }
    }

    @Keep
    @JvmStatic
    fun pollLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return pollJson(STATE_FAILED, "不支持的 provider")
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return pollJson(STATE_FAILED, "当前无进行中的登录会话")

        val snap = session.snapshot()
        if (snap.phase == Phase.TERMINAL) {
            return pollJson(snap.state, snap.detail)
        }

        if (System.currentTimeMillis() > session.deadlineMs) {
            val finalSnap = finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
            return pollJson(finalSnap.state, finalSnap.detail)
        }

        if (p == LocalCliRunner.PROVIDER_AGY && snap.phase == Phase.ACTIVE) {
            if (snap.awaitingVerify) {
                val ctx = getAppContextOrNull()
                    ?: return pollJson(STATE_FAILED, "应用上下文未初始化")
                val statusRes = runProotCommand(
                    ctx = ctx,
                    provider = LocalCliRunner.PROVIDER_AGY,
                    guestArgs = listOf("/usr/local/bin/agy", "login", "--status"),
                    timeoutSec = STATUS_TIMEOUT_SEC,
                )

                // 执行 --status 之后重新核对会话身份、取消与终态，并提交唯一终态快照
                val isCurrent = synchronized(stateLock) { sessions[p] === session }
                val postSnap = session.snapshot()
                if (!isCurrent || postSnap.phase == Phase.TERMINAL || postSnap.cancelled) {
                    return pollJson(postSnap.state, postSnap.detail)
                }

                val ownershipConflict = hasCredentialOwnershipConflict(ctx, p)
                val (newState, newDetail) = if (statusRes.ok && statusRes.exitCode == 0 && !looksNotLoggedInText(statusRes.stdout)) {
                    STATE_LOGGED_IN to "agy 登录成功"
                } else if (!statusRes.ok) {
                    val reason = if (statusRes.timedOut) {
                        "确认 agy 登录状态超时"
                    } else if (ownershipConflict) {
                        CREDENTIAL_OWNER_CONFLICT_MSG
                    } else {
                        "确认 agy 登录状态失败"
                    }
                    STATE_FAILED to reason
                } else {
                    val combined = statusRes.stderr.ifBlank { statusRes.stdout }.ifBlank { session.rawStderrInternal() }
                    val reason = classifyCliErrorReason(
                        rawText = combined,
                        exitCode = statusRes.exitCode,
                        defaultReason = "agy 登录未完成",
                        ownershipConflict = ownershipConflict,
                    )
                    STATE_FAILED to reason
                }
                val finalSnap = finishSession(session, newState, newDetail)
                return pollJson(finalSnap.state, finalSnap.detail)
            }

            val proc = session.processSnapshot().first
            if (proc != null && !proc.isAlive) {
                // 仅当在锁内再次确认尚未提交授权码且未进入验证阶段时，才判提前退出
                val shouldFailEarlyExit = synchronized(session.lock) {
                    session.phase == Phase.ACTIVE && !session.cancelled && !session.codeSubmitted && !session.awaitingVerify
                }
                if (shouldFailEarlyExit) {
                    val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                    val ctx = getAppContextOrNull()
                    val reason = classifyCliErrorReason(
                        rawText = session.rawStderrInternal(),
                        exitCode = exit,
                        defaultReason = "agy 登录进程已提前退出",
                        ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
                    )
                    val finalSnap = finishSession(session, STATE_FAILED, reason)
                    return pollJson(finalSnap.state, finalSnap.detail)
                }
            }
        }

        val finalSnap = session.snapshot()
        return pollJson(finalSnap.state, finalSnap.detail)
    }

    @Keep
    @JvmStatic
    fun submitCode(provider: String, code: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
        }
        if (p != LocalCliRunner.PROVIDER_AGY) {
            return errorJson(CODE_UNSUPPORTED, "该 provider 不需要提交授权码")
        }

        val sanitizedCode = code.replace("\r", "").replace("\n", "").trim()
        if (sanitizedCode.isEmpty()) {
            return errorJson(CODE_INVALID_CODE, "授权码不能为空")
        }
        if (sanitizedCode.any { it.code < 0x20 || it.code == 0x7F }) {
            return errorJson(CODE_INVALID_CODE, "授权码包含非法控制字符")
        }
        val codeBytes = (sanitizedCode + "\n").toByteArray(Charsets.UTF_8)
        if (sanitizedCode.length > MAX_SUBMIT_CODE_BYTES || codeBytes.size > MAX_SUBMIT_CODE_BYTES + 1) {
            return errorJson(CODE_INVALID_CODE, "授权码长度超过上限")
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return errorJson(CODE_NO_ACTIVE_LOGIN, "当前无进行中的 agy 登录会话")

        // 原子校验并抢占 codeSubmitted：先查状态与重复提交，再查超时与进程存活
        var earlyError: String? = null
        var needTimeoutFinish = false
        var needDeadFinish = false
        var targetProc: Process? = null
        var targetStream: OutputStream? = null

        synchronized(session.lock) {
            when {
                session.phase == Phase.STARTING -> {
                    earlyError = errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话仍在启动中")
                }
                session.phase == Phase.TERMINAL || session.cancelled -> {
                    earlyError = errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话已结束")
                }
                session.codeSubmitted || session.awaitingVerify -> {
                    earlyError = errorJson(CODE_ALREADY_SUBMITTED, "授权码已提交，请轮询登录状态")
                }
                System.currentTimeMillis() > session.deadlineMs -> {
                    needTimeoutFinish = true
                }
                session.process == null || session.process?.isAlive != true -> {
                    needDeadFinish = true
                }
                session.stdinStream == null -> {
                    needDeadFinish = true
                }
                else -> {
                    session.codeSubmitted = true
                    targetProc = session.process
                    targetStream = session.stdinStream
                }
            }
        }

        earlyError?.let { return it }
        if (needTimeoutFinish) {
            finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
            return errorJson(CODE_TIMEOUT, "登录超时（超过 10 分钟）")
        }
        if (needDeadFinish) {
            val ctx = getAppContextOrNull()
            val err = classifyCliErrorReason(
                rawText = session.rawStderrInternal(),
                exitCode = null,
                defaultReason = "agy 登录进程已退出",
                ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
            )
            finishSession(session, STATE_FAILED, err)
            return errorJson(CODE_NO_ACTIVE_LOGIN, err)
        }

        val proc = targetProc!!
        val out = targetStream!!

        return try {
            // 独立写线程 + 写超时，防止 stdin 管道满阻塞取消/看门狗
            val writeFuture = CompletableFuture<Throwable?>()
            val writeThread = Thread({
                try {
                    synchronized(session.writeLock) {
                        out.write(codeBytes)
                        out.flush()
                        runCatching { out.close() }
                    }
                    writeFuture.complete(null)
                } catch (t: Throwable) {
                    writeFuture.complete(t)
                }
            }, "agy-submit-write").apply {
                isDaemon = true
                start()
            }

            val writeTimeoutMs = (session.deadlineMs - System.currentTimeMillis())
                .coerceIn(500L, SUBMIT_WRITE_TIMEOUT_MS)
            val writeOutcome = try {
                writeFuture.get(writeTimeoutMs, TimeUnit.MILLISECONDS) to true
            } catch (_: java.util.concurrent.TimeoutException) {
                null to false
            }

            if (!writeOutcome.second) {
                finishSession(session, STATE_FAILED, "写入 agy 授权码超时")
                LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                return errorJson(CODE_TIMEOUT, "写入 agy 授权码超时")
            }
            if (writeOutcome.first != null) {
                val snap = session.snapshot()
                if (snap.cancelled || snap.phase == Phase.TERMINAL) {
                    LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                    return errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话已取消或结束")
                }
                finishSession(session, STATE_FAILED, "写入 agy 授权码失败")
                LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                return errorJson(CODE_LOGIN_FAILED, "写入 agy 授权码失败")
            }

            val remainingSec = ((session.deadlineMs - System.currentTimeMillis()) / 1000L)
                .coerceIn(1L, SUBMIT_EXIT_TIMEOUT_SEC)
            val exited = proc.waitFor(remainingSec, TimeUnit.SECONDS)
            if (!exited) {
                finishSession(session, STATE_FAILED, "等待 agy 校验授权码超时")
                return errorJson(CODE_TIMEOUT, "等待 agy 校验授权码超时")
            }

            val postWaitSnap = session.snapshot()
            if (postWaitSnap.phase == Phase.TERMINAL || postWaitSnap.cancelled) {
                cleanupProcessOnly(session)
                return errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话已取消或结束")
            }

            val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
            if (exitCode == 0) {
                val enteredVerify = synchronized(session.lock) {
                    if (session.phase == Phase.ACTIVE && !session.cancelled) {
                        session.awaitingVerify = true
                        session.detail = "授权码已提交，请通过 pollLogin 确认登录状态"
                        true
                    } else {
                        false
                    }
                }
                cleanupProcessOnly(session)
                if (!enteredVerify) {
                    return errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话已取消或结束")
                }
                Log.i(TAG, "agy submitCode 进程正常退出 (exit=0)")
                JSONObject()
                    .put("ok", true)
                    .put("detail", "授权码已提交，请通过 pollLogin 确认登录状态")
                    .toString()
            } else {
                // 非零退出绝不置 awaitingVerify=true
                val ctx = getAppContextOrNull()
                val err = classifyCliErrorReason(
                    rawText = session.rawStderrInternal(),
                    exitCode = exitCode,
                    defaultReason = "agy 登录失败",
                    ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
                )
                finishSession(session, STATE_FAILED, err)
                Log.w(TAG, "agy submitCode 失败 (exit=$exitCode)")
                errorJson(CODE_LOGIN_FAILED, err)
            }
        } catch (t: Throwable) {
            finishSession(session, STATE_FAILED, "提交授权码发生内部异常")
            Log.e(TAG, "agy submitCode 异常: ${t.javaClass.simpleName}")
            errorJson(CODE_UNKNOWN, "提交授权码发生内部异常")
        }
    }

    @Keep
    @JvmStatic
    fun cancelLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
        }
        val target = synchronized(stateLock) { sessions[p] }
        val existed = if (target != null) {
            cancelSession(target, reason = "已取消登录")
        } else {
            false
        }
        return JSONObject()
            .put("ok", true)
            .put("cancelled", existed)
            .put("detail", if (existed) "已取消 $p 登录" else "当前无进行中的 $p 登录")
            .toString()
    }

    @Keep
    @JvmStatic
    fun logout(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
        }
        val ctx = getAppContextOrNull()
            ?: return errorJson(CODE_UNKNOWN, "应用上下文未初始化")
        if (!isProviderInstalled(ctx, p)) {
            return errorJson(CODE_NOT_INSTALLED, "本地 CLI 未安装")
        }
        if (!LocalCliRunner.hasProotBinaries(ctx)) {
            return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")
        }

        // 原子移除并作废当前（包括 STARTING 中）的登录会话，并递增账号版本 + 清掉该 provider 的额度缓存
        val old = synchronized(stateLock) { sessions.remove(p) }
        if (old != null) {
            cancelSession(old, reason = "已退出登录")
        }
        LocalCliRunner.invalidateQuotaCache(p)

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> logoutCodex(ctx)
                LocalCliRunner.PROVIDER_AGY -> logoutAgy(ctx)
                else -> errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "logout($p) 异常: ${t.javaClass.simpleName}")
            errorJson(CODE_LOGOUT_FAILED, "退出登录发生内部异常")
        } finally {
            // 退出完成后再递增一次账号版本并清缓存，防止退出期间并发启动的查询把旧账号额度回填
            LocalCliRunner.invalidateQuotaCache(p)
        }
    }

    // ───────────────────────────── codex-local 实现 ─────────────────────────────

    private fun checkCodexStatus(ctx: Context): String {
        val rootfs = LocalCliRunner.rootfsDir(ctx)
        LocalCliRunner.ensureProviderHomePrepared(rootfs, LocalCliRunner.PROVIDER_CODEX)
        val authFile = LocalCliRunner.codexAuthFile(rootfs)
        val hasAuthFile = authFile.isFile && authFile.length() > 0L
        val hasLegacyResidual = LocalCliRunner.hasLegacyCodexAuthResidual(rootfs)
        val legacyHint = if (hasLegacyResidual) "（检测到旧 /root/.codex/auth.json 残留，已忽略不会重新迁入）" else ""

        if (!LocalCliRunner.hasProotBinaries(ctx)) {
            val diag = if (hasAuthFile) "缺少 proot 原生库，无法校验登录状态（检测到 auth.json，仅诊断）"
            else "缺少 proot 原生库，无法校验登录状态"
            return statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = diag + legacyHint)
        }

        val readRes = runCodexAccountRead(ctx)
        return when {
            readRes.ok && readRes.loggedIn -> {
                statusJson(installed = true, authState = AUTH_STATE_LOGGED_IN, detail = readRes.detail)
            }
            readRes.ok && !readRes.loggedIn -> {
                val detail = if (hasAuthFile) {
                    "未登录（检测到 auth.json，但 account/read 返回空账号）"
                } else {
                    "未登录"
                }
                statusJson(installed = true, authState = AUTH_STATE_NOT_LOGGED_IN, detail = detail + legacyHint)
            }
            else -> {
                val ownerHint = if (hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX)) {
                    "；$CREDENTIAL_OWNER_CONFLICT_MSG"
                } else {
                    ""
                }
                val fileHint = if (hasAuthFile) "（检测到 auth.json，仅诊断）" else ""
                statusJson(
                    installed = true,
                    authState = AUTH_STATE_UNKNOWN,
                    detail = "无法确认登录状态：${readRes.detail}$fileHint$ownerHint$legacyHint",
                )
            }
        }
    }

    private fun runCodexAccountRead(ctx: Context): AccountReadResult {
        val pb = LocalCliRunner.createProotProcessBuilder(
            ctx,
            LocalCliRunner.PROVIDER_CODEX,
            listOf("/opt/codex", "app-server", "--stdio"),
        )
            ?: return AccountReadResult(ok = false, loggedIn = false, detail = "缺少 proot 原生库")

        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        try {
            val p = pb.start()
            proc = p
            verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(p)
            val stderrBuf = ByteArrayOutputStream()
            tErr = startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "codex-status-err")

            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            val initFuture = CompletableFuture<RpcReadEvent>()
            val readFuture = CompletableFuture<RpcReadEvent>()

            tOut = Thread({
                val lineReader = BoundedLineReader(p.inputStream, MAX_JSONL_FRAME_BYTES)
                try {
                    while (true) {
                        when (val res = lineReader.readLine()) {
                            is BoundedLineResult.Line -> {
                                val obj = parseJsonObjectOrNull(res.text) ?: continue
                                if (!isRpcResponse(obj)) continue
                                val id = exactIntId(obj) ?: continue
                                if (id == 1 && !initFuture.isDone) {
                                    initFuture.complete(RpcReadEvent.Response(obj))
                                } else if (id == 2 && !readFuture.isDone) {
                                    readFuture.complete(RpcReadEvent.Response(obj))
                                    break
                                }
                            }
                            BoundedLineResult.FrameTooLarge -> {
                                initFuture.complete(RpcReadEvent.FrameTooLarge)
                                readFuture.complete(RpcReadEvent.FrameTooLarge)
                                break
                            }
                            BoundedLineResult.Eof -> {
                                initFuture.complete(RpcReadEvent.Eof)
                                readFuture.complete(RpcReadEvent.Eof)
                                break
                            }
                            is BoundedLineResult.IoError -> {
                                initFuture.complete(RpcReadEvent.IoFailed)
                                readFuture.complete(RpcReadEvent.IoFailed)
                                break
                            }
                        }
                    }
                } finally {
                    initFuture.complete(RpcReadEvent.Eof)
                    readFuture.complete(RpcReadEvent.Eof)
                }
            }, "codex-status-out").apply {
                isDaemon = true
                start()
            }

            writeJsonRpcLine(writer, buildInitializeRequest(1))
            val initEv = runCatching { initFuture.get(STATUS_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull()
                ?: return AccountReadResult(ok = false, loggedIn = false, detail = "initialize 超时")
            val initResp = when (initEv) {
                is RpcReadEvent.Response -> initEv.payload
                RpcReadEvent.FrameTooLarge -> return AccountReadResult(ok = false, loggedIn = false, detail = "initialize 响应帧超过上限")
                RpcReadEvent.Eof -> return AccountReadResult(ok = false, loggedIn = false, detail = "app-server 提前退出")
                RpcReadEvent.Cancelled -> return AccountReadResult(ok = false, loggedIn = false, detail = "请求已取消")
                RpcReadEvent.IoFailed -> return AccountReadResult(ok = false, loggedIn = false, detail = "读取 initialize 响应失败")
            }
            if (isRpcErrorResponse(initResp)) {
                return AccountReadResult(ok = false, loggedIn = false, detail = classifyRpcErrorReason(initResp))
            }

            writeJsonRpcLine(writer, buildInitializedNotification())
            writeJsonRpcLine(writer, buildAccountReadRequest(2))

            val readEv = runCatching { readFuture.get(STATUS_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull()
                ?: return AccountReadResult(ok = false, loggedIn = false, detail = "account/read 超时")
            val readResp = when (readEv) {
                is RpcReadEvent.Response -> readEv.payload
                RpcReadEvent.FrameTooLarge -> return AccountReadResult(ok = false, loggedIn = false, detail = "account/read 响应帧超过上限")
                RpcReadEvent.Eof -> return AccountReadResult(ok = false, loggedIn = false, detail = "app-server 提前退出")
                RpcReadEvent.Cancelled -> return AccountReadResult(ok = false, loggedIn = false, detail = "请求已取消")
                RpcReadEvent.IoFailed -> return AccountReadResult(ok = false, loggedIn = false, detail = "读取 account/read 响应失败")
            }
            if (isRpcErrorResponse(readResp)) {
                return AccountReadResult(ok = false, loggedIn = false, detail = classifyRpcErrorReason(readResp))
            }

            val result = readResp.optJSONObject("result")
                ?: return AccountReadResult(ok = false, loggedIn = false, detail = "account/read 响应结构无效")
            val account = result.optJSONObject("account")
            return if (account != null) {
                AccountReadResult(ok = true, loggedIn = true, detail = summarizeCodexAccount(account))
            } else {
                AccountReadResult(ok = true, loggedIn = false, detail = "未登录")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "runCodexAccountRead 异常: ${t.javaClass.simpleName}")
            return AccountReadResult(ok = false, loggedIn = false, detail = "account/read 调用异常")
        } finally {
            LocalCliRunner.runUninterruptibly {
                proc?.let { p ->
                    LocalCliRunner.killProcessAndGroup(p, verifiedPgrp)
                    LocalCliRunner.closeProcessPipes(p)
                    LocalCliRunner.waitProcessQuietly(p, 1000L)
                }
                LocalCliRunner.joinThreadQuietly(tOut, 500L)
                LocalCliRunner.joinThreadQuietly(tErr, 300L)
            }
        }
    }

    private fun startCodexLogin(ctx: Context, session: LoginSession): String {
        val pb = LocalCliRunner.createProotProcessBuilder(
            ctx,
            LocalCliRunner.PROVIDER_CODEX,
            listOf("/opt/codex", "app-server", "--stdio"),
        )
            ?: run {
                failStartupSession(session, "缺少 proot 原生库")
                return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")
            }

        if (!isSessionStillStarting(session)) {
            return errorJson(CODE_LOGIN_FAILED, "登录会话已取消或被新会话取代")
        }

        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            Log.e(TAG, "codex proot 启动异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "proot 启动失败")
            return errorJson(CODE_LOGIN_FAILED, "proot 启动失败")
        }
        val verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(proc)
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

        if (!session.attachProcess(proc, verifiedPgrp, writer = writer, stream = proc.outputStream)) {
            LocalCliRunner.runUninterruptibly {
                LocalCliRunner.killProcessAndGroup(proc, verifiedPgrp)
                LocalCliRunner.closeProcessPipes(proc)
                LocalCliRunner.waitProcessQuietly(proc, 1000L)
            }
            return errorJson(CODE_LOGIN_FAILED, "登录会话已取消或被新会话取代")
        }

        val initFuture = CompletableFuture<RpcReadEvent>()
        val startFuture = CompletableFuture<RpcReadEvent>()
        val awaitingAccountReadId = AtomicInteger(0)

        session.registerStartupCancelHook {
            initFuture.complete(RpcReadEvent.Cancelled)
            startFuture.complete(RpcReadEvent.Cancelled)
        }

        val tErr = Thread({
            val errReader = BoundedLineReader(proc.errorStream, 8192)
            while (true) {
                when (val res = errReader.readLine()) {
                    is BoundedLineResult.Line -> session.appendStderrInternal(res.text)
                    BoundedLineResult.FrameTooLarge -> {
                        session.appendStderrInternal("[stderr-line-truncated]")
                        break
                    }
                    BoundedLineResult.Eof, is BoundedLineResult.IoError -> break
                }
            }
        }, "codex-login-err").apply {
            isDaemon = true
            start()
        }

        fun handleCodexNotification(obj: JSONObject): Boolean {
            val method = obj.optString("method", "")
            if (method != "account/login/completed") return false
            val params = obj.optJSONObject("params")
            val notifLoginId = params?.optString("loginId", "").orEmpty()
            val expectedLoginId = synchronized(session.lock) { session.loginId }
            if (notifLoginId.isNotEmpty() && expectedLoginId.isNotEmpty() && notifLoginId != expectedLoginId) {
                return false
            }
            val success = params?.optBoolean("success", false) ?: false
            val rawErr = params?.optString("error", "").orEmpty()
            if (success) {
                Log.i(TAG, "codex account/login/completed success=true, 发送 account/read 确认")
                awaitingAccountReadId.set(3)
                val sent = runCatching {
                    synchronized(session.writeLock) {
                        writeJsonRpcLine(writer, buildAccountReadRequest(3))
                    }
                }.isSuccess
                if (!sent) {
                    finishSession(session, STATE_FAILED, "发送 account/read 确认失败")
                    return true
                }
                // account/read 确认超时保护：绝不回退到 auth.json isFile，必须收到有效 account/read 响应
                Thread({
                    val done = runCatching {
                        session.doneLatch.await(ACCOUNT_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }.getOrDefault(true)
                    if (!done) {
                        val snap = session.snapshot()
                        if (snap.phase == Phase.ACTIVE && !snap.cancelled) {
                            finishSession(session, STATE_FAILED, "account/read 确认超时")
                        }
                    }
                }, "codex-read-guard").apply {
                    isDaemon = true
                    start()
                }
                return false
            } else {
                val detail = classifyCliErrorReason(
                    rawText = rawErr,
                    exitCode = null,
                    defaultReason = "codex 登录未成功",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                )
                finishSession(session, STATE_FAILED, detail)
                return true
            }
        }

        val tOut = Thread({
            val lineReader = BoundedLineReader(proc.inputStream, MAX_JSONL_FRAME_BYTES)
            var frameOverflow = false
            try {
                while (true) {
                    when (val res = lineReader.readLine()) {
                        is BoundedLineResult.Line -> {
                            val obj = parseJsonObjectOrNull(res.text) ?: continue

                            if (isRpcResponse(obj)) {
                                val id = exactIntId(obj) ?: continue
                                if (id == 1 && !initFuture.isDone) {
                                    initFuture.complete(RpcReadEvent.Response(obj))
                                    continue
                                }
                                if (id == 2 && !startFuture.isDone) {
                                    startFuture.complete(RpcReadEvent.Response(obj))
                                    // 等待 startCodexLogin 绑定 loginId 并进入 ACTIVE（或失败/取消）后再继续处理后续通知与 EOF
                                    runCatching { session.bindingLatch.await(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                                    val snapAfterBind = session.snapshot()
                                    if (snapAfterBind.phase != Phase.ACTIVE || snapAfterBind.cancelled) {
                                        break
                                    }
                                    // 先按序处理启动阶段缓存的通知
                                    val buffered = synchronized(session.lock) {
                                        val list = session.pendingNotifications.toList()
                                        session.pendingNotifications.clear()
                                        list
                                    }
                                    var terminated = false
                                    for (notif in buffered) {
                                        if (handleCodexNotification(notif)) {
                                            terminated = true
                                            break
                                        }
                                    }
                                    if (terminated) break
                                    continue
                                }

                                val readReqId = awaitingAccountReadId.get()
                                if (readReqId > 0 && id == readReqId) {
                                    if (isRpcErrorResponse(obj)) {
                                        finishSession(session, STATE_FAILED, "account/read 失败：${classifyRpcErrorReason(obj)}")
                                    } else {
                                        val account = obj.optJSONObject("result")?.optJSONObject("account")
                                        if (account != null) {
                                            finishSession(session, STATE_LOGGED_IN, summarizeCodexAccount(account))
                                        } else {
                                            finishSession(session, STATE_FAILED, "登录完成但 account/read 返回空账号")
                                        }
                                    }
                                    break
                                }
                            } else if (isRpcNotification(obj)) {
                                val phaseNow = synchronized(session.lock) {
                                    if (session.phase == Phase.STARTING) {
                                        if (session.pendingNotifications.size < MAX_PENDING_NOTIFICATIONS) {
                                            session.pendingNotifications.addLast(obj)
                                        }
                                    }
                                    session.phase
                                }
                                if (phaseNow == Phase.TERMINAL) break
                                if (phaseNow == Phase.ACTIVE) {
                                    if (handleCodexNotification(obj)) break
                                }
                            }
                        }
                        BoundedLineResult.FrameTooLarge -> {
                            frameOverflow = true
                            initFuture.complete(RpcReadEvent.FrameTooLarge)
                            startFuture.complete(RpcReadEvent.FrameTooLarge)
                            break
                        }
                        BoundedLineResult.Eof -> {
                            initFuture.complete(RpcReadEvent.Eof)
                            startFuture.complete(RpcReadEvent.Eof)
                            break
                        }
                        is BoundedLineResult.IoError -> {
                            initFuture.complete(RpcReadEvent.IoFailed)
                            startFuture.complete(RpcReadEvent.IoFailed)
                            break
                        }
                    }
                }
            } finally {
                initFuture.complete(RpcReadEvent.Eof)
                startFuture.complete(RpcReadEvent.Eof)
                synchronized(session.lock) {
                    session.eofSeen = true
                }
                // 确保等待绑定结束，避免 EOF 丢失窗口
                runCatching { session.bindingLatch.await(5, TimeUnit.SECONDS) }
                val snap = session.snapshot()
                if (snap.phase == Phase.ACTIVE && !snap.cancelled) {
                    val reason = if (frameOverflow) {
                        "JSON-RPC 响应超过帧大小上限"
                    } else {
                        val exit = runCatching {
                            proc.waitFor(2, TimeUnit.SECONDS)
                            if (!proc.isAlive) proc.exitValue() else -1
                        }.getOrDefault(-1)
                        classifyCliErrorReason(
                            rawText = session.rawStderrInternal(),
                            exitCode = if (exit >= 0) exit else null,
                            defaultReason = "codex app-server 提前退出",
                            ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                        )
                    }
                    finishSession(session, STATE_FAILED, reason)
                }
            }
        }, "codex-login-out").apply {
            isDaemon = true
            start()
        }

        try {
            synchronized(session.writeLock) {
                writeJsonRpcLine(writer, buildInitializeRequest(1))
            }
            val initEv = runCatching { initFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            val initResp = when (initEv) {
                null -> {
                    failStartupSession(session, "codex initialize 超时")
                    return errorJson(CODE_TIMEOUT, "codex initialize 超时")
                }
                RpcReadEvent.Cancelled -> {
                    failStartupSession(session, "登录已取消")
                    return errorJson(CODE_LOGIN_FAILED, "登录已取消")
                }
                RpcReadEvent.FrameTooLarge -> {
                    failStartupSession(session, "codex initialize 响应帧超过上限")
                    return errorJson(CODE_BAD_OUTPUT, "codex initialize 响应帧超过上限")
                }
                RpcReadEvent.Eof, RpcReadEvent.IoFailed -> {
                    LocalCliRunner.joinThreadQuietly(tErr, 200L)
                    val reason = classifyCliErrorReason(
                        rawText = session.rawStderrInternal(),
                        exitCode = null,
                        defaultReason = "codex initialize 无响应",
                        ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                    )
                    failStartupSession(session, reason)
                    return errorJson(CODE_LOGIN_FAILED, reason)
                }
                is RpcReadEvent.Response -> initEv.payload
            }
            if (isRpcErrorResponse(initResp)) {
                val reason = "codex initialize 错误：${classifyRpcErrorReason(initResp)}"
                failStartupSession(session, reason)
                return errorJson(CODE_LOGIN_FAILED, reason)
            }

            if (!isSessionStillStarting(session)) {
                failStartupSession(session, "登录已取消")
                return errorJson(CODE_LOGIN_FAILED, "登录已取消")
            }

            val loginStartReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "account/login/start")
                .put("params", JSONObject().put("type", "chatgptDeviceCode"))
            synchronized(session.writeLock) {
                writeJsonRpcLine(writer, buildInitializedNotification())
                writeJsonRpcLine(writer, loginStartReq)
            }

            val startEv = runCatching { startFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            val startResp = when (startEv) {
                null -> {
                    failStartupSession(session, "account/login/start 超时")
                    return errorJson(CODE_TIMEOUT, "account/login/start 超时")
                }
                RpcReadEvent.Cancelled -> {
                    failStartupSession(session, "登录已取消")
                    return errorJson(CODE_LOGIN_FAILED, "登录已取消")
                }
                RpcReadEvent.FrameTooLarge -> {
                    failStartupSession(session, "account/login/start 响应帧超过上限")
                    return errorJson(CODE_BAD_OUTPUT, "account/login/start 响应帧超过上限")
                }
                RpcReadEvent.Eof, RpcReadEvent.IoFailed -> {
                    LocalCliRunner.joinThreadQuietly(tErr, 200L)
                    val reason = classifyCliErrorReason(
                        rawText = session.rawStderrInternal(),
                        exitCode = null,
                        defaultReason = "account/login/start 无响应",
                        ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                    )
                    failStartupSession(session, reason)
                    return errorJson(CODE_LOGIN_FAILED, reason)
                }
                is RpcReadEvent.Response -> startEv.payload
            }
            if (isRpcErrorResponse(startResp)) {
                val reason = "account/login/start 错误：${classifyRpcErrorReason(startResp)}"
                failStartupSession(session, reason)
                return errorJson(CODE_LOGIN_FAILED, reason)
            }

            val result = startResp.optJSONObject("result")
            val loginId = result?.optString("loginId", "").orEmpty().trim()
            val rawUrl = result?.optString("verificationUrl", "").orEmpty()
                .ifBlank { result?.optString("authUrl", "").orEmpty() }
            val validUrl = validateCodexAuthUrl(rawUrl)
            val userCode = result?.optString("userCode", "").orEmpty().trim()
            if (validUrl == null || userCode.isBlank()) {
                failStartupSession(session, "account/login/start 未返回有效验证链接或设备码")
                return errorJson(CODE_BAD_OUTPUT, "account/login/start 未返回有效验证链接或设备码")
            }

            // 严格核对会话身份、取消状态及进程存活后再切入 ACTIVE；已退出绝不报 ok=true
            var activateError: String? = null
            synchronized(stateLock) {
                synchronized(session.lock) {
                    when {
                        sessions[LocalCliRunner.PROVIDER_CODEX] !== session || session.cancelled || session.phase != Phase.STARTING -> {
                            activateError = "登录会话已取消或被新会话取代"
                        }
                        session.eofSeen || !proc.isAlive -> {
                            activateError = "codex 登录进程已提前退出"
                        }
                        else -> {
                            session.loginId = loginId
                            session.url = validUrl
                            session.userCode = userCode
                            session.detail = "请在浏览器打开验证链接并输入验证码"
                            session.phase = Phase.ACTIVE
                        }
                    }
                }
            }

            if (activateError != null) {
                failStartupSession(session, activateError!!)
                return errorJson(CODE_LOGIN_FAILED, activateError!!)
            }

            session.clearStartupCancelHooks()
            session.bindingLatch.countDown()
            startWatchdog(session)
            Log.i(TAG, "codex startLogin 已就绪")

            return JSONObject()
                .put("ok", true)
                .put("loginId", loginId)
                .put("url", validUrl)
                .put("userCode", userCode)
                .toString()
        } catch (t: Throwable) {
            failStartupSession(session, "codex 启动登录异常")
            throw t
        } finally {
            // 确保 tOut 绝不会永久阻塞在 bindingLatch 上
            session.bindingLatch.countDown()
        }
    }

    private fun logoutCodex(ctx: Context): String {
        val pb = LocalCliRunner.createProotProcessBuilder(
            ctx,
            LocalCliRunner.PROVIDER_CODEX,
            listOf("/opt/codex", "app-server", "--stdio"),
        )
            ?: return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")

        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        try {
            val p = pb.start()
            proc = p
            verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(p)
            val stderrBuf = ByteArrayOutputStream()
            tErr = startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "codex-logout-err")

            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            val initFuture = CompletableFuture<RpcReadEvent>()
            val logoutFuture = CompletableFuture<RpcReadEvent>()

            tOut = Thread({
                val lineReader = BoundedLineReader(p.inputStream, MAX_JSONL_FRAME_BYTES)
                try {
                    while (true) {
                        when (val res = lineReader.readLine()) {
                            is BoundedLineResult.Line -> {
                                val obj = parseJsonObjectOrNull(res.text) ?: continue
                                if (!isRpcResponse(obj)) continue
                                val id = exactIntId(obj) ?: continue
                                if (id == 1 && !initFuture.isDone) {
                                    initFuture.complete(RpcReadEvent.Response(obj))
                                } else if (id == 2 && !logoutFuture.isDone) {
                                    logoutFuture.complete(RpcReadEvent.Response(obj))
                                    break
                                }
                            }
                            BoundedLineResult.FrameTooLarge -> {
                                initFuture.complete(RpcReadEvent.FrameTooLarge)
                                logoutFuture.complete(RpcReadEvent.FrameTooLarge)
                                break
                            }
                            BoundedLineResult.Eof -> {
                                initFuture.complete(RpcReadEvent.Eof)
                                logoutFuture.complete(RpcReadEvent.Eof)
                                break
                            }
                            is BoundedLineResult.IoError -> {
                                initFuture.complete(RpcReadEvent.IoFailed)
                                logoutFuture.complete(RpcReadEvent.IoFailed)
                                break
                            }
                        }
                    }
                } finally {
                    initFuture.complete(RpcReadEvent.Eof)
                    logoutFuture.complete(RpcReadEvent.Eof)
                }
            }, "codex-logout-out").apply {
                isDaemon = true
                start()
            }

            writeJsonRpcLine(writer, buildInitializeRequest(1))
            val initEv = runCatching { initFuture.get(LOGOUT_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull()
                ?: return errorJson(CODE_TIMEOUT, "codex initialize 超时")
            val initResp = when (initEv) {
                is RpcReadEvent.Response -> initEv.payload
                RpcReadEvent.FrameTooLarge -> return errorJson(CODE_BAD_OUTPUT, "codex initialize 响应帧超过上限")
                RpcReadEvent.Eof, RpcReadEvent.IoFailed, RpcReadEvent.Cancelled ->
                    return errorJson(CODE_LOGOUT_FAILED, "codex app-server 提前退出")
            }
            if (isRpcErrorResponse(initResp)) {
                return errorJson(CODE_LOGOUT_FAILED, classifyRpcErrorReason(initResp))
            }

            writeJsonRpcLine(writer, buildInitializedNotification())
            val logoutReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "account/logout")
            writeJsonRpcLine(writer, logoutReq)

            val logoutEv = runCatching { logoutFuture.get(LOGOUT_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull()
                ?: return errorJson(CODE_TIMEOUT, "account/logout 超时")
            val logoutResp = when (logoutEv) {
                is RpcReadEvent.Response -> logoutEv.payload
                RpcReadEvent.FrameTooLarge -> return errorJson(CODE_BAD_OUTPUT, "account/logout 响应帧超过上限")
                RpcReadEvent.Eof, RpcReadEvent.IoFailed, RpcReadEvent.Cancelled ->
                    return errorJson(CODE_LOGOUT_FAILED, "codex app-server 提前退出")
            }
            if (isRpcErrorResponse(logoutResp)) {
                return errorJson(CODE_LOGOUT_FAILED, classifyRpcErrorReason(logoutResp))
            }

            // 登出后写入迁移完成标记并尝试清理旧 /root/.codex/auth.json 残留，阻止旧凭据复活
            val hasLegacyResidual = LocalCliRunner.preventCodexLegacyResurrection(LocalCliRunner.rootfsDir(ctx))
            val detail = if (hasLegacyResidual) {
                "codex 已退出登录（检测到旧 /root/.codex/auth.json 残留，已禁止重新迁入）"
            } else {
                "codex 已退出登录"
            }
            Log.i(TAG, "codex logout 完成 (legacyResidual=$hasLegacyResidual)")
            return JSONObject()
                .put("ok", true)
                .put("detail", detail)
                .toString()
        } finally {
            LocalCliRunner.runUninterruptibly {
                proc?.let { p ->
                    LocalCliRunner.killProcessAndGroup(p, verifiedPgrp)
                    LocalCliRunner.closeProcessPipes(p)
                    LocalCliRunner.waitProcessQuietly(p, 1000L)
                }
                LocalCliRunner.joinThreadQuietly(tOut, 500L)
                LocalCliRunner.joinThreadQuietly(tErr, 300L)
            }
        }
    }

    // ───────────────────────────── agy-local 实现 ─────────────────────────────

    private fun checkAgyStatus(ctx: Context): String {
        if (!LocalCliRunner.hasProotBinaries(ctx)) {
            return statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = "缺少 proot 原生库，无法校验登录状态")
        }
        val res = runProotCommand(
            ctx = ctx,
            provider = LocalCliRunner.PROVIDER_AGY,
            guestArgs = listOf("/usr/local/bin/agy", "login", "--status"),
            timeoutSec = STATUS_TIMEOUT_SEC,
        )
        val ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY)
        if (!res.ok) {
            val msg = when {
                res.timedOut -> "agy 状态检查超时"
                ownershipConflict -> CREDENTIAL_OWNER_CONFLICT_MSG
                else -> "执行 agy 状态检查失败"
            }
            return statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = msg)
        }
        if (res.exitCode == 0) {
            if (looksNotLoggedInText(res.stdout)) {
                return statusJson(installed = true, authState = AUTH_STATE_NOT_LOGGED_IN, detail = "未登录")
            }
            return statusJson(installed = true, authState = AUTH_STATE_LOGGED_IN, detail = "已登录")
        }
        val combined = res.stderr.ifBlank { res.stdout }
        if (looksNotLoggedInText(combined)) {
            return statusJson(installed = true, authState = AUTH_STATE_NOT_LOGGED_IN, detail = "未登录")
        }
        val detail = classifyCliErrorReason(
            rawText = combined,
            exitCode = res.exitCode,
            defaultReason = "无法确认 agy 登录状态",
            ownershipConflict = ownershipConflict,
        )
        return statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = detail)
    }

    private fun startAgyLogin(ctx: Context, session: LoginSession): String {
        val pb = LocalCliRunner.createProotProcessBuilder(
            ctx,
            LocalCliRunner.PROVIDER_AGY,
            listOf("/usr/local/bin/agy", "login", "--no-browser"),
        )
            ?: run {
                failStartupSession(session, "缺少 proot 原生库")
                return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")
            }

        if (!isSessionStillStarting(session)) {
            return errorJson(CODE_LOGIN_FAILED, "登录会话已取消或被新会话取代")
        }

        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            Log.e(TAG, "agy proot 启动异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "proot 启动失败")
            return errorJson(CODE_LOGIN_FAILED, "proot 启动失败")
        }
        val verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(proc)
        if (!session.attachProcess(proc, verifiedPgrp, stream = proc.outputStream)) {
            LocalCliRunner.runUninterruptibly {
                LocalCliRunner.killProcessAndGroup(proc, verifiedPgrp)
                LocalCliRunner.closeProcessPipes(proc)
                LocalCliRunner.waitProcessQuietly(proc, 1000L)
            }
            return errorJson(CODE_LOGIN_FAILED, "登录会话已取消或被新会话取代")
        }

        val urlFuture = CompletableFuture<UrlWaitEvent>()
        session.registerStartupCancelHook {
            urlFuture.complete(UrlWaitEvent.Cancelled)
        }

        fun scanAgyStream(input: InputStream, isStderr: Boolean) {
            val buf = CharArray(2048)
            val rolling = StringBuilder()
            val pendingUrlRef = AtomicReference<String?>(null)
            val pendingUrlSeq = AtomicLong(0L)
            try {
                InputStreamReader(input, Charsets.UTF_8).use { reader ->
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        val chunk = String(buf, 0, n)
                        val cleanChunk = stripAnsiAndControls(chunk)
                        if (isStderr) {
                            session.appendStderrInternal(cleanChunk)
                        }
                        if (!urlFuture.isDone) {
                            rolling.append(cleanChunk)
                            if (rolling.length > MAX_AGY_SCAN_BUFFER_CHARS) {
                                rolling.delete(0, rolling.length - MAX_AGY_SCAN_BUFFER_CHARS)
                            }
                            val text = rolling.toString()
                            val matches = URL_CANDIDATE_REGEX.findAll(text).toList()
                            for (m in matches) {
                                val raw = m.value
                                val atEndOfBuffer = (m.range.last + 1) >= text.length
                                val valid = validateAgyAuthUrl(raw) ?: continue
                                if (!atEndOfBuffer) {
                                    // URL 后已有空白/换行或结束分隔符，确认完整
                                    urlFuture.complete(UrlWaitEvent.Found(valid))
                                    break
                                } else {
                                    // 无换行提示场景：短静默防截断后提交
                                    pendingUrlRef.set(valid)
                                    val seq = pendingUrlSeq.incrementAndGet()
                                    Thread({
                                        runCatching { Thread.sleep(AGY_URL_SETTLE_MS) }
                                        if (!urlFuture.isDone && pendingUrlSeq.get() == seq) {
                                            pendingUrlRef.get()?.let { settled ->
                                                urlFuture.complete(UrlWaitEvent.Found(settled))
                                            }
                                        }
                                    }, "agy-url-settle").apply {
                                        isDaemon = true
                                        start()
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                // 流结束时若有待定无换行 URL，立即释放（后续仍会校验进程是否存活）
                if (!urlFuture.isDone) {
                    pendingUrlRef.get()?.let { settled ->
                        urlFuture.complete(UrlWaitEvent.Found(settled))
                    }
                }
            }
        }

        val tOut = Thread({ scanAgyStream(proc.inputStream, isStderr = false) }, "agy-login-out").apply {
            isDaemon = true
            start()
        }
        val tErr = Thread({ scanAgyStream(proc.errorStream, isStderr = true) }, "agy-login-err").apply {
            isDaemon = true
            start()
        }

        // 进程退出监听：启动期提前退出立刻解除等待；活跃期未提交码提前退出立刻标记失败
        Thread({
            runCatching { proc.waitFor() }
            LocalCliRunner.joinThreadQuietly(tOut, 300L)
            LocalCliRunner.joinThreadQuietly(tErr, 300L)
            synchronized(session.lock) {
                session.eofSeen = true
            }
            urlFuture.complete(UrlWaitEvent.Eof)
            val shouldFail = synchronized(session.lock) {
                session.phase == Phase.ACTIVE && !session.cancelled && !session.codeSubmitted && !session.awaitingVerify
            }
            if (shouldFail) {
                val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                val reason = classifyCliErrorReason(
                    rawText = session.rawStderrInternal(),
                    exitCode = if (exit >= 0) exit else null,
                    defaultReason = "agy 登录进程提前退出",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY),
                )
                finishSession(session, STATE_FAILED, reason)
            }
        }, "agy-login-wait").apply {
            isDaemon = true
            start()
        }

        val urlEv = runCatching { urlFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        val url = when (urlEv) {
            is UrlWaitEvent.Found -> urlEv.url
            UrlWaitEvent.Cancelled -> {
                failStartupSession(session, "登录已取消")
                return errorJson(CODE_LOGIN_FAILED, "登录已取消")
            }
            UrlWaitEvent.Eof -> {
                LocalCliRunner.joinThreadQuietly(tErr, 200L)
                val reason = classifyCliErrorReason(
                    rawText = session.rawStderrInternal(),
                    exitCode = runCatching { if (!proc.isAlive) proc.exitValue() else null }.getOrNull(),
                    defaultReason = "获取 agy 授权链接失败（进程提前退出）",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY),
                )
                failStartupSession(session, reason)
                return errorJson(CODE_LOGIN_FAILED, reason)
            }
            null -> {
                failStartupSession(session, "获取 agy 授权链接超时")
                return errorJson(CODE_TIMEOUT, "获取 agy 授权链接超时")
            }
        }

        // 严格核对会话身份、取消状态与进程存活：已退出绝不报 ok=true
        var activateError: String? = null
        synchronized(stateLock) {
            synchronized(session.lock) {
                when {
                    sessions[LocalCliRunner.PROVIDER_AGY] !== session || session.cancelled || session.phase != Phase.STARTING -> {
                        activateError = "登录会话已取消或被新会话取代"
                    }
                    session.eofSeen || !proc.isAlive -> {
                        activateError = "agy 登录进程已提前退出"
                    }
                    else -> {
                        session.url = url
                        session.detail = "请在浏览器完成授权并粘贴授权码"
                        session.phase = Phase.ACTIVE
                    }
                }
            }
        }

        if (activateError != null) {
            failStartupSession(session, activateError!!)
            return errorJson(CODE_LOGIN_FAILED, activateError!!)
        }

        session.clearStartupCancelHooks()
        startWatchdog(session)
        Log.i(TAG, "agy startLogin 已获取有效授权链接")

        return JSONObject()
            .put("ok", true)
            .put("url", url)
            .toString()
    }

    private fun logoutAgy(ctx: Context): String {
        val res = runProotCommand(
            ctx = ctx,
            provider = LocalCliRunner.PROVIDER_AGY,
            guestArgs = listOf("/usr/local/bin/agy", "logout"),
            timeoutSec = LOGOUT_TIMEOUT_SEC,
        )
        val ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY)
        if (!res.ok) {
            val code = if (res.timedOut) CODE_TIMEOUT else CODE_LOGOUT_FAILED
            val msg = when {
                res.timedOut -> "agy logout 超时"
                ownershipConflict -> CREDENTIAL_OWNER_CONFLICT_MSG
                else -> "agy logout 执行失败"
            }
            return errorJson(code, msg)
        }
        return if (res.exitCode == 0) {
            Log.i(TAG, "agy logout 完成")
            JSONObject()
                .put("ok", true)
                .put("detail", "agy 已退出登录")
                .toString()
        } else {
            val err = classifyCliErrorReason(
                rawText = res.stderr.ifBlank { res.stdout },
                exitCode = res.exitCode,
                defaultReason = "agy logout 失败",
                ownershipConflict = ownershipConflict,
            )
            errorJson(CODE_LOGOUT_FAILED, err)
        }
    }

    // ───────────────────────────── 会话生命周期与超时清理 ─────────────────────────────

    private fun isSessionStillStarting(session: LoginSession): Boolean = synchronized(stateLock) {
        synchronized(session.lock) {
            sessions[session.provider] === session && !session.cancelled && session.phase == Phase.STARTING
        }
    }

    private fun startWatchdog(session: LoginSession) {
        Thread({
            val waitMs = (session.deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val finishedEarly = runCatching {
                session.doneLatch.await(waitMs, TimeUnit.MILLISECONDS)
            }.getOrDefault(true)
            if (!finishedEarly) {
                val snap = session.snapshot()
                if (snap.phase != Phase.TERMINAL && !snap.cancelled) {
                    Log.w(TAG, "${session.provider} 登录会话超时（10 分钟），终止进程")
                    finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
                }
            }
        }, "local-auth-watchdog-${session.provider}").apply {
            isDaemon = true
            start()
        }
    }

    private fun cancelSession(session: LoginSession, reason: String): Boolean {
        var wasActive = false
        var shouldSendCodexCancel = false
        var cancelLoginId = ""
        var cancelWriter: BufferedWriter? = null

        synchronized(session.lock) {
            wasActive = session.phase != Phase.TERMINAL || session.process?.isAlive == true
            session.cancelled = true
            if (session.phase != Phase.TERMINAL) {
                session.phase = Phase.TERMINAL
                session.state = STATE_FAILED
                session.detail = reason
            }
            if (session.provider == LocalCliRunner.PROVIDER_CODEX &&
                session.process?.isAlive == true &&
                session.loginId.isNotEmpty() &&
                session.stdinWriter != null
            ) {
                shouldSendCodexCancel = true
                cancelLoginId = session.loginId
                cancelWriter = session.stdinWriter
            }
        }

        // 唤醒所有启动期等待者
        session.fireStartupCancelHooks()

        // codex 尝试在短超时独立线程内发一次 account/login/cancel（绝不因管道满阻塞 cancelLogin）
        if (shouldSendCodexCancel && cancelWriter != null) {
            val w = cancelWriter!!
            val cancelThread = Thread({
                runCatching {
                    val cancelReq = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 99)
                        .put("method", "account/login/cancel")
                        .put("params", JSONObject().put("loginId", cancelLoginId))
                    synchronized(session.writeLock) {
                        writeJsonRpcLine(w, cancelReq)
                    }
                }
            }, "codex-cancel-rpc").apply {
                isDaemon = true
                start()
            }
            LocalCliRunner.joinThreadQuietly(cancelThread, CANCEL_RPC_GRACE_MS)
        }

        cleanupProcessOnly(session)
        session.doneLatch.countDown()
        return wasActive
    }

    private fun failStartupSession(session: LoginSession, reason: String) {
        finishSession(session, STATE_FAILED, reason)
        // 启动自失败（非用户主动取消）时，如果仍是当前槽位则移除，避免残留失败态；用户取消则保留以供 poll 观察
        synchronized(stateLock) {
            val keepForCancel = synchronized(session.lock) { session.cancelled }
            if (!keepForCancel && sessions[session.provider] === session) {
                sessions.remove(session.provider)
            }
        }
    }

    private fun finishSession(session: LoginSession, newState: String, detail: String): SessionSnapshot {
        var becameLoggedIn = false
        val snap = synchronized(session.lock) {
            if (session.phase != Phase.TERMINAL) {
                session.phase = Phase.TERMINAL
                session.state = newState
                session.detail = detail
                becameLoggedIn = (newState == STATE_LOGGED_IN)
            }
            SessionSnapshot(
                phase = session.phase,
                state = session.state,
                detail = session.detail,
                cancelled = session.cancelled,
                codeSubmitted = session.codeSubmitted,
                awaitingVerify = session.awaitingVerify,
            )
        }
        if (becameLoggedIn) {
            // 登录成功（含切换账号）时递增账号版本并清缓存，避免沿用旧账号缓存或被并发旧查询回填
            LocalCliRunner.invalidateQuotaCache(session.provider)
        }
        session.fireStartupCancelHooks()
        cleanupProcessOnly(session)
        session.doneLatch.countDown()
        return snap
    }

    /**
     * 强制终止顺序：先杀隔离进程组与进程，再关闭所有管道，最后等待回收并标记 cleanedUp=true。
     */
    private fun cleanupProcessOnly(session: LoginSession) {
        synchronized(session.cleanupLock) {
            val (proc, pgrp) = session.processSnapshot()
            if (proc == null) return
            if (session.cleanedUp.get() && !proc.isAlive) return
            LocalCliRunner.runUninterruptibly {
                // 1. 先杀进程组和进程（解除潜在管道写阻塞）
                LocalCliRunner.killProcessAndGroup(proc, pgrp)
                // 2. 再关闭所有进程管道与包装流
                LocalCliRunner.closeProcessPipes(proc)
                val (writer, stream) = synchronized(session.lock) { session.stdinWriter to session.stdinStream }
                runCatching { stream?.close() }
                runCatching { writer?.close() }
                // 3. 短等回收
                LocalCliRunner.waitProcessQuietly(proc, 1000L)
                // 4. 清理完成后再置位
                session.cleanedUp.set(true)
            }
        }
    }

    // ───────────────────────────── proot 命令执行与凭据诊断 ─────────────────────────────

    private fun isSupportedProvider(provider: String): Boolean =
        provider == LocalCliRunner.PROVIDER_CODEX || provider == LocalCliRunner.PROVIDER_AGY

    private fun providerBinaryRelPath(provider: String): String = when (provider) {
        LocalCliRunner.PROVIDER_CODEX -> "opt/codex"
        LocalCliRunner.PROVIDER_AGY -> "usr/local/bin/agy"
        else -> ""
    }

    private fun getAppContextOrNull(): Context? = runCatching { appContext }.getOrNull()

    private fun isProviderInstalled(ctx: Context, provider: String): Boolean {
        val rootfs = LocalCliRunner.rootfsDir(ctx)
        val rel = providerBinaryRelPath(provider)
        return rel.isNotEmpty() && rootfs.isDirectory && File(rootfs, rel).isFile
    }

    private const val CREDENTIAL_OWNER_CONFLICT_MSG =
        "凭据目录属主与当前应用 UID 不一致（可能曾混用 su 运行），请重置凭据目录属主"

    private fun hasCredentialOwnershipConflict(ctx: Context, provider: String): Boolean {
        val appUid = android.os.Process.myUid()
        val rootfs = LocalCliRunner.rootfsDir(ctx)
        val targets = when (provider) {
            LocalCliRunner.PROVIDER_CODEX -> {
                val homeDir = File(rootfs, "home/codex")
                listOf(
                    homeDir,
                    File(homeDir, "work"),
                    File(homeDir, ".codex"),
                    File(homeDir, ".codex/auth.json"),
                )
            }
            LocalCliRunner.PROVIDER_AGY -> {
                val homeDir = File(rootfs, "home/agy")
                listOf(
                    homeDir,
                    File(homeDir, "work"),
                    File(homeDir, ".gemini"),
                    File(homeDir, ".gemini/config"),
                    File(homeDir, ".gemini/antigravity-cli"),
                    File(homeDir, ".config/antigravity"),
                    File(homeDir, ".agy"),
                )
            }
            else -> emptyList()
        }
        for (target in targets) {
            val st = runCatching { Os.lstat(target.absolutePath) }.getOrNull() ?: continue
            if (st.st_uid != appUid) return true
            if (target.isDirectory && target.name != "codex" && target.name != "agy") {
                val children = runCatching { target.listFiles() }.getOrNull().orEmpty()
                for (child in children.take(32)) {
                    val cst = runCatching { Os.lstat(child.absolutePath) }.getOrNull() ?: continue
                    if (cst.st_uid != appUid) return true
                }
            }
        }
        return false
    }

    private fun runProotCommand(
        ctx: Context,
        provider: String,
        guestArgs: List<String>,
        timeoutSec: Long,
    ): CommandResult {
        val pb = LocalCliRunner.createProotProcessBuilder(ctx, provider, guestArgs)
            ?: return CommandResult(
                ok = false,
                exitCode = -1,
                stdout = "",
                stderr = "",
                launchFailed = true,
            )

        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        var normalExit = false
        try {
            val p = pb.start()
            proc = p
            verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(p)
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            tOut = startDrainThread(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES, "local-auth-out")
            tErr = startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "local-auth-err")

            val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                LocalCliRunner.runUninterruptibly {
                    LocalCliRunner.killProcessAndGroup(p, verifiedPgrp)
                    LocalCliRunner.closeProcessPipes(p)
                    LocalCliRunner.waitProcessQuietly(p, 1000L)
                    LocalCliRunner.joinThreadQuietly(tOut, 500L)
                    LocalCliRunner.joinThreadQuietly(tErr, 500L)
                }
                return CommandResult(
                    ok = false,
                    exitCode = -1,
                    stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                    stderr = stderrBuf.toString(Charsets.UTF_8.name()),
                    timedOut = true,
                )
            }
            normalExit = true
            LocalCliRunner.joinThreadQuietly(tOut, 1000L)
            LocalCliRunner.joinThreadQuietly(tErr, 1000L)
            return CommandResult(
                ok = true,
                exitCode = p.exitValue(),
                stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                stderr = stderrBuf.toString(Charsets.UTF_8.name()),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "runProotCommand 异常: ${t.javaClass.simpleName}")
            return CommandResult(
                ok = false,
                exitCode = -1,
                stdout = "",
                stderr = "",
                launchFailed = true,
            )
        } finally {
            LocalCliRunner.runUninterruptibly {
                proc?.let { p ->
                    if (!normalExit || p.isAlive) {
                        LocalCliRunner.killProcessAndGroup(p, verifiedPgrp)
                    }
                    LocalCliRunner.closeProcessPipes(p)
                    if (!normalExit) {
                        LocalCliRunner.waitProcessQuietly(p, 1000L)
                    }
                }
                if (!normalExit) {
                    LocalCliRunner.joinThreadQuietly(tOut, 300L)
                    LocalCliRunner.joinThreadQuietly(tErr, 300L)
                }
            }
        }
    }

    private fun startDrainThread(
        input: InputStream,
        out: ByteArrayOutputStream,
        maxBytes: Int,
        name: String,
    ): Thread = Thread({
        try {
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (total < maxBytes) {
                    val toWrite = minOf(n, maxBytes - total)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                }
            }
        } catch (_: Throwable) {
        }
    }, name).apply {
        isDaemon = true
        start()
    }

    // ───────────────────────────── 有界 JSONL 读取器 ─────────────────────────────

    private class BoundedLineReader(
        private val input: InputStream,
        private val maxFrameBytes: Int,
    ) {
        private val chunk = ByteArray(8192)
        private var pos = 0
        private var limit = 0
        private var eofReached = false

        fun readLine(): BoundedLineResult {
            val lineBuf = ByteArrayOutputStream(256)
            while (true) {
                if (pos >= limit) {
                    if (eofReached) {
                        return if (lineBuf.size() > 0) {
                            BoundedLineResult.Line(decodeTrimmedCr(lineBuf.toByteArray()))
                        } else {
                            BoundedLineResult.Eof
                        }
                    }
                    val n = try {
                        input.read(chunk)
                    } catch (t: Throwable) {
                        return BoundedLineResult.IoError(t)
                    }
                    if (n < 0) {
                        eofReached = true
                        return if (lineBuf.size() > 0) {
                            BoundedLineResult.Line(decodeTrimmedCr(lineBuf.toByteArray()))
                        } else {
                            BoundedLineResult.Eof
                        }
                    }
                    if (n == 0) continue
                    pos = 0
                    limit = n
                }

                var nlIdx = -1
                for (i in pos until limit) {
                    if (chunk[i] == '\n'.code.toByte()) {
                        nlIdx = i
                        break
                    }
                }
                if (nlIdx >= 0) {
                    val pieceLen = nlIdx - pos
                    if (lineBuf.size() + pieceLen > maxFrameBytes) {
                        return BoundedLineResult.FrameTooLarge
                    }
                    if (pieceLen > 0) {
                        lineBuf.write(chunk, pos, pieceLen)
                    }
                    pos = nlIdx + 1
                    return BoundedLineResult.Line(decodeTrimmedCr(lineBuf.toByteArray()))
                } else {
                    val pieceLen = limit - pos
                    if (lineBuf.size() + pieceLen > maxFrameBytes) {
                        return BoundedLineResult.FrameTooLarge
                    }
                    lineBuf.write(chunk, pos, pieceLen)
                    pos = limit
                }
            }
        }

        private fun decodeTrimmedCr(bytes: ByteArray): String {
            var end = bytes.size
            if (end > 0 && bytes[end - 1] == '\r'.code.toByte()) {
                end--
            }
            return String(bytes, 0, end, Charsets.UTF_8)
        }
    }

    // ───────────────────────────── JSON-RPC 2.0 严格校验 ─────────────────────────────

    private fun parseJsonObjectOrNull(line: String): JSONObject? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun isValidJsonRpcVersion(obj: JSONObject): Boolean =
        !obj.has("jsonrpc") || obj.opt("jsonrpc") == "2.0"

    private fun hasNonNullMethod(obj: JSONObject): Boolean =
        obj.has("method") && !obj.isNull("method")

    private fun exactIntId(obj: JSONObject): Int? {
        if (!obj.has("id") || obj.isNull("id")) return null
        return when (val raw = obj.opt("id")) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
            else -> null
        }
    }

    private fun isRpcErrorResponse(obj: JSONObject): Boolean {
        if (!isValidJsonRpcVersion(obj) || hasNonNullMethod(obj)) return false
        val hasError = obj.has("error") && !obj.isNull("error")
        val hasNonNullResult = obj.has("result") && !obj.isNull("result")
        return hasError && !hasNonNullResult
    }

    private fun isRpcResultResponse(obj: JSONObject): Boolean {
        if (!isValidJsonRpcVersion(obj) || hasNonNullMethod(obj)) return false
        val hasResult = obj.has("result")
        val hasNonNullError = obj.has("error") && !obj.isNull("error")
        return hasResult && !hasNonNullError
    }

    private fun isRpcResponse(obj: JSONObject): Boolean =
        isRpcResultResponse(obj) || isRpcErrorResponse(obj)

    private fun isRpcNotification(obj: JSONObject): Boolean {
        if (!isValidJsonRpcVersion(obj)) return false
        val hasId = obj.has("id") && !obj.isNull("id")
        return !hasId && obj.opt("method") is String
    }

    private fun buildInitializeRequest(id: Int): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put(
            "params",
            JSONObject().put(
                "clientInfo",
                JSONObject()
                    .put("name", "andbna")
                    .put("version", "1.0"),
            ),
        )
        .put("method", "initialize")

    private fun buildInitializedNotification(): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("method", "initialized")

    private fun buildAccountReadRequest(id: Int): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("method", "account/read")
        .put("params", JSONObject())

    private fun writeJsonRpcLine(writer: BufferedWriter, payload: JSONObject) {
        writer.write(payload.toString())
        writer.write("\n")
        writer.flush()
    }

    // ───────────────────────────── URL 校验与错误白名单化 ─────────────────────────────

    private fun stripAnsiAndControls(text: String): String {
        val noAnsi = ANSI_ESCAPE_REGEX.replace(text, "")
        val sb = StringBuilder(noAnsi.length)
        for (ch in noAnsi) {
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch.code >= 0x20 && ch.code != 0x7F) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun validateAgyAuthUrl(rawCandidate: String): String? {
        val trimmed = rawCandidate.trim().trimEnd(')', ']', '}', '.', ',', ';', '"', '\'', '>')
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        val path = uri.rawPath.orEmpty()
        if (!path.startsWith("/") || path.length <= 1) return null
        val allowedHost = host == "accounts.google.com" ||
            host == "antigravity.google" || host.endsWith(".antigravity.google") ||
            host == "antigravity.dev" || host.endsWith(".antigravity.dev") ||
            host == "antigravity.googleapis.com" || host.endsWith(".antigravity.googleapis.com") ||
            host == "antigravity.ai" || host.endsWith(".antigravity.ai")
        if (!allowedHost) return null
        return trimmed
    }

    internal fun validateCodexAuthUrl(rawCandidate: String): String? {
        val trimmed = rawCandidate.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        val allowedHost = host == "openai.com" || host.endsWith(".openai.com") ||
            host == "chatgpt.com" || host.endsWith(".chatgpt.com")
        if (!allowedHost) return null
        return trimmed
    }

    private fun looksNotLoggedInText(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return lower.contains("not signed in") ||
            lower.contains("not logged in") ||
            lower.contains("unauthenticated") ||
            lower.contains("unauthorized") ||
            lower.contains("login required") ||
            lower.contains("login_required") ||
            lower.contains("no credentials") ||
            lower.contains("missing credentials") ||
            lower.contains("run 'agy login'") ||
            lower.contains("please log in")
    }

    private fun classifyRpcErrorReason(resp: JSONObject): String {
        val errObj = resp.optJSONObject("error")
        val numericCode = when (val rawCode = errObj?.opt("code")) {
            is Int -> rawCode
            is Long -> if (rawCode in Int.MIN_VALUE..Int.MAX_VALUE) rawCode.toInt() else null
            else -> null
        }
        val lowerMsg = errObj?.optString("message", "").orEmpty().lowercase(Locale.ROOT)
        return when {
            numericCode == -32601 || lowerMsg.contains("method not found") || lowerMsg.contains("unsupported") ->
                "当前 CLI 版本不支持该 RPC 方法"
            lowerMsg.contains("cancel") ->
                "登录已取消"
            lowerMsg.contains("expired") || lowerMsg.contains("token_expired") ->
                "登录凭据已过期"
            looksNotLoggedInText(lowerMsg) || lowerMsg.contains("401") ->
                "未登录或凭据已失效"
            lowerMsg.contains("rate limit") || lowerMsg.contains("rate_limit") || lowerMsg.contains("429") || lowerMsg.contains("quota") ->
                "请求频率受限或配额不足"
            lowerMsg.contains("invalid") || lowerMsg.contains("bad request") || numericCode == -32602 ->
                "请求参数或授权信息无效"
            lowerMsg.contains("timeout") || lowerMsg.contains("timed out") ->
                "RPC 请求超时"
            lowerMsg.contains("network") || lowerMsg.contains("dns") || lowerMsg.contains("connect") || lowerMsg.contains("tls") || lowerMsg.contains("ssl") ->
                "网络连接失败"
            numericCode != null ->
                "RPC 调用失败 (code=$numericCode)"
            else ->
                "RPC 调用失败"
        }
    }

    private fun classifyCliErrorReason(
        rawText: String,
        exitCode: Int?,
        defaultReason: String,
        ownershipConflict: Boolean = false,
    ): String {
        val lower = rawText.lowercase(Locale.ROOT)
        return when {
            ownershipConflict && (lower.contains("permission denied") || lower.contains("eacces") || lower.contains("read-only") || lower.isBlank()) ->
                CREDENTIAL_OWNER_CONFLICT_MSG
            lower.contains("proot error") || lower.contains("proot_loader") || lower.contains("libtalloc") || lower.contains("ptrace") ->
                "运行环境启动失败（proot 异常）"
            lower.contains("permission denied") || lower.contains("eacces") ->
                if (ownershipConflict) CREDENTIAL_OWNER_CONFLICT_MSG else "运行权限不足"
            lower.contains("invalid_grant") || lower.contains("invalid code") || lower.contains("malformed") ->
                "授权码无效或已过期"
            lower.contains("expired") ->
                "登录凭据或授权已过期"
            looksNotLoggedInText(lower) || lower.contains("401") ->
                "未登录或凭据缺失"
            lower.contains("rate limit") || lower.contains("rate_limit") || lower.contains("429") || lower.contains("quota") ->
                "请求频率受限或配额不足"
            lower.contains("timeout") || lower.contains("timed out") ->
                "操作超时"
            lower.contains("network") || lower.contains("dns") || lower.contains("connection") || lower.contains("tls") || lower.contains("ssl") || lower.contains("unreachable") ->
                "网络连接失败"
            exitCode != null && exitCode >= 0 ->
                "$defaultReason (exit=$exitCode)"
            else ->
                defaultReason
        }
    }

    private fun summarizeCodexAccount(account: JSONObject): String {
        val type = account.optString("type", "").trim().takeIf { SAFE_ACCOUNT_TOKEN_REGEX.matches(it) }.orEmpty()
        val plan = account.optString("planType", "").trim().takeIf { SAFE_ACCOUNT_TOKEN_REGEX.matches(it) }.orEmpty()
        val maskedEmail = maskEmail(account.optString("email", "").trim())
        val parts = buildList {
            if (type.isNotEmpty()) add(type)
            if (plan.isNotEmpty()) add(plan)
            if (maskedEmail.isNotEmpty()) add(maskedEmail)
        }
        return if (parts.isNotEmpty()) parts.joinToString(" / ") else "已登录"
    }

    private fun maskEmail(raw: String): String {
        if (!SIMPLE_EMAIL_REGEX.matches(raw)) return ""
        val at = raw.indexOf('@')
        if (at <= 0 || at >= raw.length - 1) return ""
        val local = raw.substring(0, at)
        val domain = raw.substring(at + 1)
        val prefix = if (local.length <= 2) local.take(1) else local.take(2)
        return "$prefix***@$domain"
    }

    private fun statusJson(installed: Boolean, authState: String, detail: String): String =
        JSONObject()
            .put("installed", installed)
            .put("loggedIn", authState == AUTH_STATE_LOGGED_IN)
            .put("authState", authState)
            .put("detail", detail)
            .toString()

    private fun pollJson(state: String, detail: String): String =
        JSONObject()
            .put("state", state)
            .put("detail", detail)
            .toString()

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()
}
