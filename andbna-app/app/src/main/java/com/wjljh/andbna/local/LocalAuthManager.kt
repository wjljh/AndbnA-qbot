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
    private const val OUTPUT_DRAIN_TIMEOUT_MS = 1500L
    private const val CLI_VERSION_TIMEOUT_SEC = 5L

    private const val MAX_STDOUT_BYTES = 256 * 1024
    private const val MAX_STDERR_BYTES = 128 * 1024
    private const val MAX_JSONL_FRAME_BYTES = 4 * 1024 * 1024
    private const val MAX_SUBMIT_CODE_BYTES = 8192
    private const val MAX_AGY_SCAN_BUFFER_CHARS = 16 * 1024
    private const val MAX_PENDING_NOTIFICATIONS = 16
    private const val MAX_URL_LENGTH = 4096
    private const val HEAD_CAPTURE_LIMIT = 2048
    private const val TAIL_CAPTURE_LIMIT = 6144

    const val AUTH_STATE_LOGGED_IN = "loggedIn"
    const val AUTH_STATE_NOT_LOGGED_IN = "notLoggedIn"
    const val AUTH_STATE_UNKNOWN = "unknown"

    private const val STATE_PENDING = "pending"
    private const val STATE_LOGGED_IN = "loggedIn"
    private const val STATE_FAILED = "failed"

    private const val STAGE_START = "START"
    private const val STAGE_URL = "URL"
    private const val STAGE_WAIT_CODE = "WAIT_CODE"
    private const val STAGE_SUBMIT_CODE = "SUBMIT_CODE"
    private const val STAGE_VERIFY = "VERIFY"
    private const val STAGE_POLL = "POLL"

    private const val REASON_CREDENTIAL_OWNER_CONFLICT = "CREDENTIAL_OWNER_CONFLICT"
    private const val REASON_PROOT_ERROR = "PROOT_ERROR"
    private const val REASON_ACCOUNT_INELIGIBLE = "ACCOUNT_INELIGIBLE"
    private const val REASON_VERIFICATION_REQUIRED = "VERIFICATION_REQUIRED"
    private const val REASON_UNSUPPORTED_REGION = "UNSUPPORTED_REGION"
    private const val REASON_VERSION_UNSUPPORTED = "VERSION_UNSUPPORTED"
    private const val REASON_INVALID_GRANT = "INVALID_GRANT"
    private const val REASON_NETWORK_TLS_ERROR = "NETWORK_TLS_ERROR"
    private const val REASON_TOKEN_EXCHANGE_FAILED = "TOKEN_EXCHANGE_FAILED"
    private const val REASON_CREDENTIAL_STORAGE_ERROR = "CREDENTIAL_STORAGE_ERROR"
    private const val REASON_PERMISSION_DENIED = "PERMISSION_DENIED"
    private const val REASON_AUTH_EXPIRED = "AUTH_EXPIRED"
    private const val REASON_RATE_LIMITED = "RATE_LIMITED"
    private const val REASON_TIMEOUT = "TIMEOUT"
    private const val REASON_NETWORK_ERROR = "NETWORK_ERROR"
    private const val REASON_NOT_LOGGED_IN = "NOT_LOGGED_IN"
    private const val REASON_UNCLASSIFIED = "UNCLASSIFIED"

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
    private val URL_QUERY_OR_FRAG_REGEX =
        Regex("""(https?://[^\s"'<>)\]}?#]+)[?#][^\s"'<>)\]}]*""", RegexOption.IGNORE_CASE)
    private val HTTP_401_REGEX = Regex("""(?<![0-9a-zA-Z])401(?![0-9a-zA-Z])""")
    private val HTTP_429_REGEX = Regex("""(?<![0-9a-zA-Z])429(?![0-9a-zA-Z])""")
    private val CLI_VERSION_TOKEN_REGEX = Regex("""\b(?:v)?\d+(?:\.\d+){1,3}(?:-[A-Za-z0-9._-]+)?\b""")
    private val SAFE_VERSION_STR_REGEX = Regex("""^[A-Za-z0-9._+-]{1,48}$""")
    private val SAFE_ACCOUNT_TOKEN_REGEX = Regex("""^[A-Za-z0-9._-]{1,32}$""")
    private val SIMPLE_EMAIL_REGEX = Regex("""^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}$""")

    // 锁顺序约定：始终先获取 stateLock，再获取 session.lock（绝不反向嵌套，且不在锁内执行阻塞 I/O 或 kill）
    private val stateLock = Any()
    private val generationSeq = AtomicLong(0L)
    private val sessions = mutableMapOf<String, LoginSession>()

    private data class CliVersionCacheEntry(
        val fileSize: Long,
        val lastModified: Long,
        val version: String,
    )

    private val cliVersionCacheLock = Any()
    private val cliVersionCache = mutableMapOf<String, CliVersionCacheEntry>()

    internal data class CliErrorClassification(
        val reasonCode: String,
        val message: String,
        val matched: Boolean,
    )

    internal class HeadTailBuffer(
        private val headLimit: Int = HEAD_CAPTURE_LIMIT,
        private val tailLimit: Int = TAIL_CAPTURE_LIMIT,
    ) {
        private val head = StringBuilder()
        private val tail = StringBuilder()
        private var hasNonBlank = false

        @Synchronized
        fun append(chunk: String, addLineSeparator: Boolean = false) {
            if (chunk.isEmpty()) return
            if (!hasNonBlank && chunk.any { !it.isWhitespace() }) {
                hasNonBlank = true
            }
            val text = if (addLineSeparator && (head.isNotEmpty() || tail.isNotEmpty())) {
                "\n$chunk"
            } else {
                chunk
            }
            var idx = 0
            if (head.length < headLimit) {
                val takeHead = minOf(headLimit - head.length, text.length)
                head.append(text, 0, takeHead)
                idx = takeHead
            }
            if (idx < text.length && tailLimit > 0) {
                val remLen = text.length - idx
                if (remLen >= tailLimit) {
                    tail.setLength(0)
                    tail.append(text, text.length - tailLimit, text.length)
                } else {
                    val overflow = tail.length + remLen - tailLimit
                    if (overflow > 0) {
                        tail.delete(0, overflow)
                    }
                    tail.append(text, idx, text.length)
                }
            }
        }

        @Synchronized
        fun clear() {
            head.setLength(0)
            tail.setLength(0)
            hasNonBlank = false
        }

        @Synchronized
        fun hasCaptured(): Boolean = hasNonBlank

        @Synchronized
        fun snapshot(): String {
            if (tail.isEmpty()) return head.toString()
            return buildString(head.length + tail.length + 1) {
                append(head)
                append('\n')
                append(tail)
            }
        }
    }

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
        val stage: String,
        val reasonCode: String,
        val exitCode: Int?,
        val elapsedMs: Long,
        val stderrCaptured: Boolean?,
        val outputDrained: Boolean?,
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
        var stage: String = STAGE_START
        var reasonCode: String = ""
        var exitCode: Int? = null
        var finishedAtMs: Long = 0L
        var stderrCaptured: Boolean? = null
        var outputDrained: Boolean? = null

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
        private val stderrInternal = HeadTailBuffer(HEAD_CAPTURE_LIMIT, TAIL_CAPTURE_LIMIT)
        private val stdoutInternal = HeadTailBuffer(HEAD_CAPTURE_LIMIT, TAIL_CAPTURE_LIMIT)
        private val postSubmitStdoutInternal = HeadTailBuffer(HEAD_CAPTURE_LIMIT, TAIL_CAPTURE_LIMIT)
        private val submitOutputActive = AtomicBoolean(false)
        private val hasStdoutStream = AtomicBoolean(false)
        private val hasStderrStream = AtomicBoolean(false)
        private val stdoutDrainedLatch = CountDownLatch(1)
        private val stderrDrainedLatch = CountDownLatch(1)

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

        fun elapsedMs(): Long {
            val end = synchronized(lock) {
                if (finishedAtMs > 0L) finishedAtMs else System.currentTimeMillis()
            }
            return (end - startedAtMs).coerceAtLeast(0L)
        }

        fun snapshot(): SessionSnapshot = synchronized(lock) {
            val end = if (finishedAtMs > 0L) finishedAtMs else System.currentTimeMillis()
            SessionSnapshot(
                phase = phase,
                state = state,
                detail = detail,
                cancelled = cancelled,
                codeSubmitted = codeSubmitted,
                awaitingVerify = awaitingVerify,
                stage = stage,
                reasonCode = reasonCode,
                exitCode = exitCode,
                elapsedMs = (end - startedAtMs).coerceAtLeast(0L),
                stderrCaptured = stderrCaptured ?: stderrInternal.hasCaptured(),
                outputDrained = outputDrained,
            )
        }

        fun processSnapshot(): Pair<Process?, Int> = synchronized(lock) {
            process to verifiedPgrp
        }

        fun markStdoutStreamStarted() {
            hasStdoutStream.set(true)
        }

        fun markStderrStreamStarted() {
            hasStderrStream.set(true)
        }

        fun markStdoutDrained() {
            stdoutDrainedLatch.countDown()
        }

        fun markStderrDrained() {
            stderrDrainedLatch.countDown()
        }

        fun markCodeSubmitting() {
            postSubmitStdoutInternal.clear()
            submitOutputActive.set(true)
        }

        fun awaitOutputDrained(timeoutMs: Long): Boolean {
            val waitErr = hasStderrStream.get()
            val waitOut = hasStdoutStream.get()
            if (!waitErr && !waitOut) return true
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            val errDone = if (waitErr) {
                runCatching {
                    val rem = (deadlineNs - System.nanoTime()).coerceAtLeast(0L)
                    stderrDrainedLatch.await(rem, TimeUnit.NANOSECONDS)
                }.getOrDefault(false)
            } else {
                true
            }
            val outDone = if (waitOut) {
                runCatching {
                    val rem = (deadlineNs - System.nanoTime()).coerceAtLeast(0L)
                    stdoutDrainedLatch.await(rem, TimeUnit.NANOSECONDS)
                }.getOrDefault(false)
            } else {
                true
            }
            return errDone && outDone
        }

        fun appendStderrInternal(chunk: String, addLineSeparator: Boolean = false) {
            stderrInternal.append(chunk, addLineSeparator = addLineSeparator)
        }

        fun appendStdoutInternal(chunk: String, addLineSeparator: Boolean = false) {
            stdoutInternal.append(chunk, addLineSeparator = addLineSeparator)
            if (submitOutputActive.get()) {
                postSubmitStdoutInternal.append(chunk, addLineSeparator = addLineSeparator)
            }
        }

        fun hasStderrCaptured(): Boolean = stderrInternal.hasCaptured()

        fun rawStderrInternal(): String = stderrInternal.snapshot()

        fun rawStdoutInternal(): String = stdoutInternal.snapshot()

        fun rawPostSubmitStdoutInternal(): String = postSubmitStdoutInternal.snapshot()
    }

    private data class CommandResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val launchFailed: Boolean = false,
        val outputDrained: Boolean = true,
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
    fun detectCliVersion(ctx: Context, provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) return ""
        val appCtx = ctx.applicationContext
        val componentId = when (p) {
            LocalCliRunner.PROVIDER_AGY -> "agy"
            LocalCliRunner.PROVIDER_CODEX -> "codex"
            else -> ""
        }
        val installedFromMeta = if (componentId.isNotEmpty()) {
            RuntimeInstaller.installedComponentVersion(appCtx, componentId)
        } else {
            ""
        }
        val rootfs = LocalCliRunner.rootfsDir(appCtx)
        val binRel = providerBinaryRelPath(p)
        val binFile = if (binRel.isNotEmpty()) File(rootfs, binRel) else null
        if (binFile == null || !binFile.isFile || !LocalCliRunner.hasProotBinaries(appCtx)) {
            return sanitizeCliVersion(installedFromMeta)
        }

        val fileSize = runCatching { binFile.length() }.getOrDefault(-1L)
        val lastMod = runCatching { binFile.lastModified() }.getOrDefault(-1L)
        synchronized(cliVersionCacheLock) {
            val cached = cliVersionCache[p]
            if (cached != null && cached.fileSize == fileSize && cached.lastModified == lastMod) {
                return cached.version.ifBlank { sanitizeCliVersion(installedFromMeta) }
            }
        }

        val guestBin = when (p) {
            LocalCliRunner.PROVIDER_AGY -> "/usr/local/bin/agy"
            LocalCliRunner.PROVIDER_CODEX -> "/opt/codex"
            else -> return sanitizeCliVersion(installedFromMeta)
        }
        val res = runProotCommand(
            ctx = appCtx,
            provider = p,
            guestArgs = listOf(guestBin, "--version"),
            timeoutSec = CLI_VERSION_TIMEOUT_SEC,
        )
        val detected = if (res.ok && res.exitCode == 0) {
            parseCliVersionOutput(res.stdout.ifBlank { res.stderr })
        } else {
            ""
        }
        if (detected.isNotBlank()) {
            synchronized(cliVersionCacheLock) {
                cliVersionCache[p] = CliVersionCacheEntry(fileSize, lastMod, detected)
            }
            return detected
        }
        return sanitizeCliVersion(installedFromMeta)
    }

    @Keep
    @JvmStatic
    fun startLogin(provider: String): String {
        val startedAt = System.currentTimeMillis()
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(
                code = CODE_UNSUPPORTED_PROVIDER,
                message = "不支持的 provider",
                stage = STAGE_START,
                reasonCode = CODE_UNSUPPORTED_PROVIDER,
                elapsedMs = 0L,
            )
        }
        val ctx = getAppContextOrNull()
            ?: return errorJson(
                code = CODE_UNKNOWN,
                message = "应用上下文未初始化",
                stage = STAGE_START,
                reasonCode = "NO_CONTEXT",
                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            )

        if (!isProviderInstalled(ctx, p)) {
            return errorJson(
                code = CODE_NOT_INSTALLED,
                message = "本地 CLI 未安装",
                stage = STAGE_START,
                reasonCode = CODE_NOT_INSTALLED,
                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            )
        }
        if (!LocalCliRunner.hasProotBinaries(ctx)) {
            return errorJson(
                code = CODE_NOT_INSTALLED,
                message = "缺少 proot 原生库",
                stage = STAGE_START,
                reasonCode = "PROOT_MISSING",
                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            )
        }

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
                    failStartupSession(session, "不支持的 provider", stage = STAGE_START, reasonCode = CODE_UNSUPPORTED_PROVIDER)
                    errorJson(
                        code = CODE_UNSUPPORTED_PROVIDER,
                        message = "不支持的 provider",
                        stage = STAGE_START,
                        reasonCode = CODE_UNSUPPORTED_PROVIDER,
                        elapsedMs = session.elapsedMs(),
                    )
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startLogin($p) 异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "启动登录发生内部异常", stage = STAGE_START, reasonCode = "EXCEPTION")
            errorJson(
                code = CODE_UNKNOWN,
                message = "启动登录发生内部异常",
                stage = STAGE_START,
                reasonCode = "EXCEPTION",
                elapsedMs = session.elapsedMs(),
                stderrCaptured = session.hasStderrCaptured(),
            )
        }
    }

    @Keep
    @JvmStatic
    fun pollLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return pollJson(
                state = STATE_FAILED,
                detail = "不支持的 provider",
                stage = STAGE_POLL,
                reasonCode = CODE_UNSUPPORTED_PROVIDER,
                elapsedMs = 0L,
            )
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return pollJson(
                state = STATE_FAILED,
                detail = "当前无进行中的登录会话",
                stage = STAGE_POLL,
                reasonCode = CODE_NO_ACTIVE_LOGIN,
                elapsedMs = 0L,
            )

        val snap = session.snapshot()
        if (snap.phase == Phase.TERMINAL) {
            return pollJson(snap)
        }

        if (System.currentTimeMillis() > session.deadlineMs) {
            val finalSnap = finishSession(
                session = session,
                newState = STATE_FAILED,
                detail = "登录超时（超过 10 分钟）",
                stage = snap.stage,
                reasonCode = REASON_TIMEOUT,
            )
            return pollJson(finalSnap)
        }

        if (p == LocalCliRunner.PROVIDER_AGY && snap.phase == Phase.ACTIVE) {
            if (snap.awaitingVerify) {
                val ctx = getAppContextOrNull()
                    ?: return pollJson(
                        state = STATE_FAILED,
                        detail = "应用上下文未初始化",
                        stage = STAGE_VERIFY,
                        reasonCode = "NO_CONTEXT",
                        elapsedMs = session.elapsedMs(),
                    )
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
                    return pollJson(postSnap)
                }

                val ownershipConflict = hasCredentialOwnershipConflict(ctx, p)
                val verifyStderrCaptured = statusRes.stderr.isNotBlank() || session.hasStderrCaptured()
                val verifyExit = if (statusRes.exitCode >= 0) statusRes.exitCode else null
                val (newState, newDetail, newReason) = if (statusRes.ok && statusRes.exitCode == 0 && !looksNotLoggedInText(statusRes.stdout)) {
                    Triple(STATE_LOGGED_IN, "agy 登录成功", "")
                } else if (!statusRes.ok) {
                    val (rc, reason) = when {
                        statusRes.timedOut -> REASON_TIMEOUT to "确认 agy 登录状态超时"
                        ownershipConflict -> REASON_CREDENTIAL_OWNER_CONFLICT to CREDENTIAL_OWNER_CONFLICT_MSG
                        else -> "VERIFY_FAILED" to "确认 agy 登录状态失败"
                    }
                    Triple(STATE_FAILED, reason, rc)
                } else {
                    val classified = classifyCliStreams(
                        stderrText = statusRes.stderr.ifBlank { session.rawStderrInternal() },
                        stdoutText = statusRes.stdout.ifBlank { session.rawPostSubmitStdoutInternal() },
                        exitCode = statusRes.exitCode,
                        defaultReason = "agy 登录未完成",
                        ownershipConflict = ownershipConflict,
                    )
                    Triple(STATE_FAILED, classified.message, classified.reasonCode)
                }
                val finalSnap = finishSession(
                    session = session,
                    newState = newState,
                    detail = newDetail,
                    stage = STAGE_VERIFY,
                    reasonCode = newReason,
                    exitCode = verifyExit,
                    stderrCaptured = verifyStderrCaptured,
                    outputDrained = statusRes.outputDrained,
                )
                return pollJson(finalSnap)
            }

            val proc = session.processSnapshot().first
            if (proc != null && !proc.isAlive) {
                // 仅当在锁内再次确认尚未提交授权码且未进入验证阶段时，才判提前退出
                val shouldFailEarlyExit = synchronized(session.lock) {
                    session.phase == Phase.ACTIVE && !session.cancelled && !session.codeSubmitted && !session.awaitingVerify
                }
                if (shouldFailEarlyExit) {
                    val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                    val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                    val ctx = getAppContextOrNull()
                    val classified = classifyCliStreams(
                        stderrText = session.rawStderrInternal(),
                        stdoutText = session.rawStdoutInternal(),
                        exitCode = if (exit >= 0) exit else null,
                        defaultReason = "agy 登录进程已提前退出",
                        ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
                    )
                    val finalSnap = finishSession(
                        session = session,
                        newState = STATE_FAILED,
                        detail = classified.message,
                        stage = STAGE_WAIT_CODE,
                        reasonCode = classified.reasonCode,
                        exitCode = if (exit >= 0) exit else null,
                        stderrCaptured = session.hasStderrCaptured(),
                        outputDrained = outputDrained,
                    )
                    return pollJson(finalSnap)
                }
            }
        }

        val finalSnap = session.snapshot()
        return pollJson(finalSnap)
    }

    @Keep
    @JvmStatic
    fun submitCode(provider: String, code: String): String {
        val submitStartedAt = System.currentTimeMillis()
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(
                code = CODE_UNSUPPORTED_PROVIDER,
                message = "不支持的 provider",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_UNSUPPORTED_PROVIDER,
                elapsedMs = 0L,
            )
        }
        if (p != LocalCliRunner.PROVIDER_AGY) {
            return errorJson(
                code = CODE_UNSUPPORTED,
                message = "该 provider 不需要提交授权码",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_UNSUPPORTED,
                elapsedMs = 0L,
            )
        }

        val sanitizedCode = code.replace("\r", "").replace("\n", "").trim()
        if (sanitizedCode.isEmpty()) {
            return errorJson(
                code = CODE_INVALID_CODE,
                message = "授权码不能为空",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_INVALID_CODE,
                elapsedMs = 0L,
            )
        }
        if (sanitizedCode.any { it.code < 0x20 || it.code == 0x7F }) {
            return errorJson(
                code = CODE_INVALID_CODE,
                message = "授权码包含非法控制字符",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_INVALID_CODE,
                elapsedMs = 0L,
            )
        }
        val codeBytes = (sanitizedCode + "\n").toByteArray(Charsets.UTF_8)
        if (sanitizedCode.length > MAX_SUBMIT_CODE_BYTES || codeBytes.size > MAX_SUBMIT_CODE_BYTES + 1) {
            return errorJson(
                code = CODE_INVALID_CODE,
                message = "授权码长度超过上限",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_INVALID_CODE,
                elapsedMs = 0L,
            )
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return errorJson(
                code = CODE_NO_ACTIVE_LOGIN,
                message = "当前无进行中的 agy 登录会话",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = CODE_NO_ACTIVE_LOGIN,
                elapsedMs = 0L,
            )

        // 原子校验并抢占 codeSubmitted：先查状态与重复提交，再查超时与进程存活
        var earlyError: String? = null
        var needTimeoutFinish = false
        var needDeadFinish = false
        var targetProc: Process? = null
        var targetStream: OutputStream? = null

        synchronized(session.lock) {
            when {
                session.phase == Phase.STARTING -> {
                    earlyError = errorJson(
                        code = CODE_NO_ACTIVE_LOGIN,
                        message = "agy 登录会话仍在启动中",
                        stage = STAGE_SUBMIT_CODE,
                        reasonCode = CODE_NO_ACTIVE_LOGIN,
                        elapsedMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(0L),
                    )
                }
                session.phase == Phase.TERMINAL || session.cancelled -> {
                    earlyError = errorJson(
                        code = CODE_NO_ACTIVE_LOGIN,
                        message = "agy 登录会话已结束",
                        stage = STAGE_SUBMIT_CODE,
                        reasonCode = session.reasonCode.ifBlank { CODE_NO_ACTIVE_LOGIN },
                        exitCode = session.exitCode,
                        elapsedMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(0L),
                        stderrCaptured = session.stderrCaptured ?: session.hasStderrCaptured(),
                        outputDrained = session.outputDrained,
                    )
                }
                session.codeSubmitted || session.awaitingVerify -> {
                    earlyError = errorJson(
                        code = CODE_ALREADY_SUBMITTED,
                        message = "授权码已提交，请轮询登录状态",
                        stage = STAGE_SUBMIT_CODE,
                        reasonCode = CODE_ALREADY_SUBMITTED,
                        elapsedMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(0L),
                    )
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
                    session.stage = STAGE_SUBMIT_CODE
                    targetProc = session.process
                    targetStream = session.stdinStream
                }
            }
        }

        earlyError?.let { return it }
        if (needTimeoutFinish) {
            finishSession(
                session = session,
                newState = STATE_FAILED,
                detail = "登录超时（超过 10 分钟）",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = REASON_TIMEOUT,
            )
            return errorJson(
                code = CODE_TIMEOUT,
                message = "登录超时（超过 10 分钟）",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = REASON_TIMEOUT,
                elapsedMs = session.elapsedMs(),
                stderrCaptured = session.hasStderrCaptured(),
            )
        }
        if (needDeadFinish) {
            val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
            val exitCode = runCatching {
                val pNow = session.processSnapshot().first
                if (pNow != null && !pNow.isAlive) pNow.exitValue() else null
            }.getOrNull()
            val ctx = getAppContextOrNull()
            val classified = classifyCliStreams(
                stderrText = session.rawStderrInternal(),
                stdoutText = session.rawStdoutInternal(),
                exitCode = exitCode,
                defaultReason = "agy 登录进程已退出",
                ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
            )
            finishSession(
                session = session,
                newState = STATE_FAILED,
                detail = classified.message,
                stage = STAGE_SUBMIT_CODE,
                reasonCode = classified.reasonCode,
                exitCode = exitCode,
                stderrCaptured = session.hasStderrCaptured(),
                outputDrained = outputDrained,
            )
            return errorJson(
                code = CODE_NO_ACTIVE_LOGIN,
                message = classified.message,
                stage = STAGE_SUBMIT_CODE,
                reasonCode = classified.reasonCode,
                exitCode = exitCode,
                elapsedMs = session.elapsedMs(),
                stderrCaptured = session.hasStderrCaptured(),
                outputDrained = outputDrained,
            )
        }

        val proc = targetProc!!
        val out = targetStream!!

        return try {
            // 标记进入 submitCode 输出采集期，隔离写入授权码前的交互提示文本
            session.markCodeSubmitting()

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
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = "写入 agy 授权码超时",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = "WRITE_TIMEOUT",
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
                LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                return errorJson(
                    code = CODE_TIMEOUT,
                    message = "写入 agy 授权码超时",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = "WRITE_TIMEOUT",
                    elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
            }
            if (writeOutcome.first != null) {
                val snap = session.snapshot()
                if (snap.cancelled || snap.phase == Phase.TERMINAL) {
                    LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                    return errorJson(
                        code = CODE_NO_ACTIVE_LOGIN,
                        message = "agy 登录会话已取消或结束",
                        stage = STAGE_SUBMIT_CODE,
                        reasonCode = snap.reasonCode.ifBlank { "CANCELLED" },
                        exitCode = snap.exitCode,
                        elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                        stderrCaptured = snap.stderrCaptured,
                        outputDrained = snap.outputDrained,
                    )
                }
                val outputDrained = if (!proc.isAlive) session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS) else false
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = "写入 agy 授权码失败",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = "WRITE_FAILED",
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = outputDrained,
                )
                LocalCliRunner.joinThreadQuietly(writeThread, 500L)
                return errorJson(
                    code = CODE_LOGIN_FAILED,
                    message = "写入 agy 授权码失败",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = "WRITE_FAILED",
                    elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = outputDrained,
                )
            }

            val remainingSec = ((session.deadlineMs - System.currentTimeMillis()) / 1000L)
                .coerceIn(1L, SUBMIT_EXIT_TIMEOUT_SEC)
            val exited = proc.waitFor(remainingSec, TimeUnit.SECONDS)
            if (!exited) {
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = "等待 agy 校验授权码超时",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = REASON_TIMEOUT,
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
                return errorJson(
                    code = CODE_TIMEOUT,
                    message = "等待 agy 校验授权码超时",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = REASON_TIMEOUT,
                    elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
            }

            val postWaitSnap = session.snapshot()
            if (postWaitSnap.phase == Phase.TERMINAL || postWaitSnap.cancelled) {
                cleanupProcessOnly(session)
                return errorJson(
                    code = CODE_NO_ACTIVE_LOGIN,
                    message = "agy 登录会话已取消或结束",
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = postWaitSnap.reasonCode.ifBlank { "CANCELLED" },
                    exitCode = postWaitSnap.exitCode,
                    elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                    stderrCaptured = postWaitSnap.stderrCaptured,
                    outputDrained = postWaitSnap.outputDrained,
                )
            }

            val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
            if (exitCode == 0) {
                val outputDrained = session.awaitOutputDrained(300L)
                val enteredVerify = synchronized(session.lock) {
                    if (session.phase == Phase.ACTIVE && !session.cancelled) {
                        session.awaitingVerify = true
                        session.stage = STAGE_VERIFY
                        session.exitCode = 0
                        session.stderrCaptured = session.hasStderrCaptured()
                        session.outputDrained = outputDrained
                        session.detail = "授权码已提交，请通过 pollLogin 确认登录状态"
                        true
                    } else {
                        false
                    }
                }
                cleanupProcessOnly(session)
                if (!enteredVerify) {
                    return errorJson(
                        code = CODE_NO_ACTIVE_LOGIN,
                        message = "agy 登录会话已取消或结束",
                        stage = STAGE_SUBMIT_CODE,
                        reasonCode = "CANCELLED",
                        elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                    )
                }
                Log.i(TAG, "agy submitCode 进程正常退出 (exit=0)")
                JSONObject()
                    .put("ok", true)
                    .put("detail", "授权码已提交，请通过 pollLogin 确认登录状态")
                    .put("stage", STAGE_SUBMIT_CODE)
                    .put("exitCode", 0)
                    .put("elapsedMs", (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L))
                    .put("stderrCaptured", session.hasStderrCaptured())
                    .put("outputDrained", outputDrained)
                    .toString()
            } else {
                // 非零退出绝不置 awaitingVerify=true；限时等待 stdout/stderr 读线程排空后再做分类
                val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                val stderrCaptured = session.hasStderrCaptured()
                val ctx = getAppContextOrNull()
                val classified = classifyCliStreams(
                    stderrText = session.rawStderrInternal(),
                    stdoutText = session.rawPostSubmitStdoutInternal(),
                    exitCode = exitCode,
                    defaultReason = "agy 登录失败",
                    ownershipConflict = ctx?.let { hasCredentialOwnershipConflict(it, p) } == true,
                )
                val elapsed = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L)
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = classified.message,
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = classified.reasonCode,
                    exitCode = exitCode,
                    stderrCaptured = stderrCaptured,
                    outputDrained = outputDrained,
                )
                Log.w(
                    TAG,
                    "agy submitCode 失败 (exit=$exitCode, reason=${classified.reasonCode}, stderrCaptured=$stderrCaptured, outputDrained=$outputDrained)",
                )
                errorJson(
                    code = CODE_LOGIN_FAILED,
                    message = classified.message,
                    stage = STAGE_SUBMIT_CODE,
                    reasonCode = classified.reasonCode,
                    exitCode = exitCode,
                    elapsedMs = elapsed,
                    stderrCaptured = stderrCaptured,
                    outputDrained = outputDrained,
                )
            }
        } catch (t: Throwable) {
            finishSession(
                session = session,
                newState = STATE_FAILED,
                detail = "提交授权码发生内部异常",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = "EXCEPTION",
                stderrCaptured = session.hasStderrCaptured(),
            )
            Log.e(TAG, "agy submitCode 异常: ${t.javaClass.simpleName}")
            errorJson(
                code = CODE_UNKNOWN,
                message = "提交授权码发生内部异常",
                stage = STAGE_SUBMIT_CODE,
                reasonCode = "EXCEPTION",
                elapsedMs = (System.currentTimeMillis() - submitStartedAt).coerceAtLeast(0L),
                stderrCaptured = session.hasStderrCaptured(),
            )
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
                failStartupSession(session, "缺少 proot 原生库", stage = STAGE_START, reasonCode = "PROOT_MISSING")
                return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库", stage = STAGE_START, reasonCode = "PROOT_MISSING", elapsedMs = session.elapsedMs())
            }

        if (!isSessionStillStarting(session)) {
            return errorJson(CODE_LOGIN_FAILED, "登录会话已取消或被新会话取代", stage = STAGE_START, reasonCode = "CANCELLED", elapsedMs = session.elapsedMs())
        }

        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            Log.e(TAG, "codex proot 启动异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "proot 启动失败", stage = STAGE_START, reasonCode = "PROOT_LAUNCH_FAILED")
            return errorJson(CODE_LOGIN_FAILED, "proot 启动失败", stage = STAGE_START, reasonCode = "PROOT_LAUNCH_FAILED", elapsedMs = session.elapsedMs())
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

        session.markStderrStreamStarted()
        val tErr = Thread({
            try {
                val errReader = BoundedLineReader(proc.errorStream, 8192)
                while (true) {
                    when (val res = errReader.readLine()) {
                        is BoundedLineResult.Line -> session.appendStderrInternal(res.text, addLineSeparator = true)
                        BoundedLineResult.FrameTooLarge -> {
                            session.appendStderrInternal("[stderr-line-truncated]", addLineSeparator = true)
                            break
                        }
                        BoundedLineResult.Eof, is BoundedLineResult.IoError -> break
                    }
                }
            } finally {
                session.markStderrDrained()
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
                    finishSession(session, STATE_FAILED, "发送 account/read 确认失败", stage = STAGE_VERIFY, reasonCode = "WRITE_FAILED")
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
                            finishSession(session, STATE_FAILED, "account/read 确认超时", stage = STAGE_VERIFY, reasonCode = REASON_TIMEOUT)
                        }
                    }
                }, "codex-read-guard").apply {
                    isDaemon = true
                    start()
                }
                return false
            } else {
                val classified = classifyCliError(
                    rawText = rawErr,
                    exitCode = null,
                    defaultReason = "codex 登录未成功",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                )
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = classified.message,
                    stage = STAGE_POLL,
                    reasonCode = classified.reasonCode,
                )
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
                                        finishSession(
                                            session = session,
                                            newState = STATE_FAILED,
                                            detail = "account/read 失败：${classifyRpcErrorReason(obj)}",
                                            stage = STAGE_VERIFY,
                                            reasonCode = "RPC_ERROR",
                                        )
                                    } else {
                                        val account = obj.optJSONObject("result")?.optJSONObject("account")
                                        if (account != null) {
                                            finishSession(
                                                session = session,
                                                newState = STATE_LOGGED_IN,
                                                detail = summarizeCodexAccount(account),
                                                stage = STAGE_VERIFY,
                                            )
                                        } else {
                                            finishSession(
                                                session = session,
                                                newState = STATE_FAILED,
                                                detail = "登录完成但 account/read 返回空账号",
                                                stage = STAGE_VERIFY,
                                                reasonCode = REASON_NOT_LOGGED_IN,
                                            )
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
                    if (frameOverflow) {
                        finishSession(
                            session = session,
                            newState = STATE_FAILED,
                            detail = "JSON-RPC 响应超过帧大小上限",
                            stage = STAGE_POLL,
                            reasonCode = CODE_BAD_OUTPUT,
                        )
                    } else {
                        val exit = runCatching {
                            proc.waitFor(2, TimeUnit.SECONDS)
                            if (!proc.isAlive) proc.exitValue() else -1
                        }.getOrDefault(-1)
                        val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                        val classified = classifyCliError(
                            rawText = session.rawStderrInternal(),
                            exitCode = if (exit >= 0) exit else null,
                            defaultReason = "codex app-server 提前退出",
                            ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                        )
                        finishSession(
                            session = session,
                            newState = STATE_FAILED,
                            detail = classified.message,
                            stage = STAGE_POLL,
                            reasonCode = classified.reasonCode,
                            exitCode = if (exit >= 0) exit else null,
                            stderrCaptured = session.hasStderrCaptured(),
                            outputDrained = outputDrained,
                        )
                    }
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
                    failStartupSession(session, "codex initialize 超时", stage = STAGE_START, reasonCode = REASON_TIMEOUT)
                    return errorJson(CODE_TIMEOUT, "codex initialize 超时", stage = STAGE_START, reasonCode = REASON_TIMEOUT, elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.Cancelled -> {
                    failStartupSession(session, "登录已取消", stage = STAGE_START, reasonCode = "CANCELLED")
                    return errorJson(CODE_LOGIN_FAILED, "登录已取消", stage = STAGE_START, reasonCode = "CANCELLED", elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.FrameTooLarge -> {
                    failStartupSession(session, "codex initialize 响应帧超过上限", stage = STAGE_START, reasonCode = CODE_BAD_OUTPUT)
                    return errorJson(CODE_BAD_OUTPUT, "codex initialize 响应帧超过上限", stage = STAGE_START, reasonCode = CODE_BAD_OUTPUT, elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.Eof, RpcReadEvent.IoFailed -> {
                    val drained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                    val exit = runCatching { if (!proc.isAlive) proc.exitValue() else null }.getOrNull()
                    val classified = classifyCliError(
                        rawText = session.rawStderrInternal(),
                        exitCode = exit,
                        defaultReason = "codex initialize 无响应",
                        ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                    )
                    failStartupSession(
                        session,
                        classified.message,
                        stage = STAGE_START,
                        reasonCode = classified.reasonCode,
                        exitCode = exit,
                        stderrCaptured = session.hasStderrCaptured(),
                        outputDrained = drained,
                    )
                    return errorJson(
                        CODE_LOGIN_FAILED,
                        classified.message,
                        stage = STAGE_START,
                        reasonCode = classified.reasonCode,
                        exitCode = exit,
                        elapsedMs = session.elapsedMs(),
                        stderrCaptured = session.hasStderrCaptured(),
                        outputDrained = drained,
                    )
                }
                is RpcReadEvent.Response -> initEv.payload
            }
            if (isRpcErrorResponse(initResp)) {
                val reason = "codex initialize 错误：${classifyRpcErrorReason(initResp)}"
                failStartupSession(session, reason, stage = STAGE_START, reasonCode = "RPC_ERROR")
                return errorJson(CODE_LOGIN_FAILED, reason, stage = STAGE_START, reasonCode = "RPC_ERROR", elapsedMs = session.elapsedMs())
            }

            if (!isSessionStillStarting(session)) {
                failStartupSession(session, "登录已取消", stage = STAGE_START, reasonCode = "CANCELLED")
                return errorJson(CODE_LOGIN_FAILED, "登录已取消", stage = STAGE_START, reasonCode = "CANCELLED", elapsedMs = session.elapsedMs())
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
                    failStartupSession(session, "account/login/start 超时", stage = STAGE_URL, reasonCode = REASON_TIMEOUT)
                    return errorJson(CODE_TIMEOUT, "account/login/start 超时", stage = STAGE_URL, reasonCode = REASON_TIMEOUT, elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.Cancelled -> {
                    failStartupSession(session, "登录已取消", stage = STAGE_URL, reasonCode = "CANCELLED")
                    return errorJson(CODE_LOGIN_FAILED, "登录已取消", stage = STAGE_URL, reasonCode = "CANCELLED", elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.FrameTooLarge -> {
                    failStartupSession(session, "account/login/start 响应帧超过上限", stage = STAGE_URL, reasonCode = CODE_BAD_OUTPUT)
                    return errorJson(CODE_BAD_OUTPUT, "account/login/start 响应帧超过上限", stage = STAGE_URL, reasonCode = CODE_BAD_OUTPUT, elapsedMs = session.elapsedMs())
                }
                RpcReadEvent.Eof, RpcReadEvent.IoFailed -> {
                    val drained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                    val exit = runCatching { if (!proc.isAlive) proc.exitValue() else null }.getOrNull()
                    val classified = classifyCliError(
                        rawText = session.rawStderrInternal(),
                        exitCode = exit,
                        defaultReason = "account/login/start 无响应",
                        ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_CODEX),
                    )
                    failStartupSession(
                        session,
                        classified.message,
                        stage = STAGE_URL,
                        reasonCode = classified.reasonCode,
                        exitCode = exit,
                        stderrCaptured = session.hasStderrCaptured(),
                        outputDrained = drained,
                    )
                    return errorJson(
                        CODE_LOGIN_FAILED,
                        classified.message,
                        stage = STAGE_URL,
                        reasonCode = classified.reasonCode,
                        exitCode = exit,
                        elapsedMs = session.elapsedMs(),
                        stderrCaptured = session.hasStderrCaptured(),
                        outputDrained = drained,
                    )
                }
                is RpcReadEvent.Response -> startEv.payload
            }
            if (isRpcErrorResponse(startResp)) {
                val reason = "account/login/start 错误：${classifyRpcErrorReason(startResp)}"
                failStartupSession(session, reason, stage = STAGE_URL, reasonCode = "RPC_ERROR")
                return errorJson(CODE_LOGIN_FAILED, reason, stage = STAGE_URL, reasonCode = "RPC_ERROR", elapsedMs = session.elapsedMs())
            }

            val result = startResp.optJSONObject("result")
            val loginId = result?.optString("loginId", "").orEmpty().trim()
            val rawUrl = result?.optString("verificationUrl", "").orEmpty()
                .ifBlank { result?.optString("authUrl", "").orEmpty() }
            val validUrl = validateCodexAuthUrl(rawUrl)
            val userCode = result?.optString("userCode", "").orEmpty().trim()
            if (validUrl == null || userCode.isBlank()) {
                failStartupSession(session, "account/login/start 未返回有效验证链接或设备码", stage = STAGE_URL, reasonCode = CODE_BAD_OUTPUT)
                return errorJson(CODE_BAD_OUTPUT, "account/login/start 未返回有效验证链接或设备码", stage = STAGE_URL, reasonCode = CODE_BAD_OUTPUT, elapsedMs = session.elapsedMs())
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
                            session.stage = STAGE_POLL
                            session.detail = "请在浏览器打开验证链接并输入验证码"
                            session.phase = Phase.ACTIVE
                        }
                    }
                }
            }

            if (activateError != null) {
                failStartupSession(session, activateError!!, stage = STAGE_URL, reasonCode = "EARLY_EXIT")
                return errorJson(CODE_LOGIN_FAILED, activateError!!, stage = STAGE_URL, reasonCode = "EARLY_EXIT", elapsedMs = session.elapsedMs())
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
                .put("stage", STAGE_URL)
                .put("elapsedMs", session.elapsedMs())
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
        val detail = classifyCliStreams(
            stderrText = res.stderr,
            stdoutText = res.stdout,
            exitCode = res.exitCode,
            defaultReason = "无法确认 agy 登录状态",
            ownershipConflict = ownershipConflict,
        ).message
        return statusJson(installed = true, authState = AUTH_STATE_UNKNOWN, detail = detail)
    }

    private fun startAgyLogin(ctx: Context, session: LoginSession): String {
        val pb = LocalCliRunner.createProotProcessBuilder(
            ctx,
            LocalCliRunner.PROVIDER_AGY,
            listOf("/usr/local/bin/agy", "login", "--no-browser"),
        )
            ?: run {
                failStartupSession(session, "缺少 proot 原生库", stage = STAGE_START, reasonCode = "PROOT_MISSING")
                return errorJson(
                    CODE_NOT_INSTALLED,
                    "缺少 proot 原生库",
                    stage = STAGE_START,
                    reasonCode = "PROOT_MISSING",
                    elapsedMs = session.elapsedMs(),
                )
            }

        if (!isSessionStillStarting(session)) {
            return errorJson(
                CODE_LOGIN_FAILED,
                "登录会话已取消或被新会话取代",
                stage = STAGE_START,
                reasonCode = "CANCELLED",
                elapsedMs = session.elapsedMs(),
            )
        }

        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            Log.e(TAG, "agy proot 启动异常: ${t.javaClass.simpleName}")
            failStartupSession(session, "proot 启动失败", stage = STAGE_START, reasonCode = "PROOT_LAUNCH_FAILED")
            return errorJson(
                CODE_LOGIN_FAILED,
                "proot 启动失败",
                stage = STAGE_START,
                reasonCode = "PROOT_LAUNCH_FAILED",
                elapsedMs = session.elapsedMs(),
            )
        }
        val verifiedPgrp = LocalCliRunner.probeIsolatedPgrp(proc)
        if (!session.attachProcess(proc, verifiedPgrp, stream = proc.outputStream)) {
            LocalCliRunner.runUninterruptibly {
                LocalCliRunner.killProcessAndGroup(proc, verifiedPgrp)
                LocalCliRunner.closeProcessPipes(proc)
                LocalCliRunner.waitProcessQuietly(proc, 1000L)
            }
            return errorJson(
                CODE_LOGIN_FAILED,
                "登录会话已取消或被新会话取代",
                stage = STAGE_START,
                reasonCode = "CANCELLED",
                elapsedMs = session.elapsedMs(),
            )
        }

        synchronized(session.lock) {
            session.stage = STAGE_URL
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
                        } else {
                            session.appendStdoutInternal(cleanChunk)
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
                if (isStderr) {
                    session.markStderrDrained()
                } else {
                    session.markStdoutDrained()
                }
            }
        }

        session.markStdoutStreamStarted()
        session.markStderrStreamStarted()
        Thread({ scanAgyStream(proc.inputStream, isStderr = false) }, "agy-login-out").apply {
            isDaemon = true
            start()
        }
        Thread({ scanAgyStream(proc.errorStream, isStderr = true) }, "agy-login-err").apply {
            isDaemon = true
            start()
        }

        // 进程退出监听：启动期提前退出立刻解除等待；活跃期未提交码提前退出立刻标记失败
        Thread({
            runCatching { proc.waitFor() }
            val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
            synchronized(session.lock) {
                session.eofSeen = true
            }
            urlFuture.complete(UrlWaitEvent.Eof)
            val shouldFail = synchronized(session.lock) {
                session.phase == Phase.ACTIVE && !session.cancelled && !session.codeSubmitted && !session.awaitingVerify
            }
            if (shouldFail) {
                val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                val classified = classifyCliStreams(
                    stderrText = session.rawStderrInternal(),
                    stdoutText = session.rawStdoutInternal(),
                    exitCode = if (exit >= 0) exit else null,
                    defaultReason = "agy 登录进程提前退出",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY),
                )
                finishSession(
                    session = session,
                    newState = STATE_FAILED,
                    detail = classified.message,
                    stage = STAGE_WAIT_CODE,
                    reasonCode = classified.reasonCode,
                    exitCode = if (exit >= 0) exit else null,
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = outputDrained,
                )
            }
        }, "agy-login-wait").apply {
            isDaemon = true
            start()
        }

        val urlEv = runCatching { urlFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        val url = when (urlEv) {
            is UrlWaitEvent.Found -> urlEv.url
            UrlWaitEvent.Cancelled -> {
                failStartupSession(session, "登录已取消", stage = STAGE_URL, reasonCode = "CANCELLED")
                return errorJson(
                    CODE_LOGIN_FAILED,
                    "登录已取消",
                    stage = STAGE_URL,
                    reasonCode = "CANCELLED",
                    elapsedMs = session.elapsedMs(),
                )
            }
            UrlWaitEvent.Eof -> {
                val outputDrained = session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
                val exit = runCatching { if (!proc.isAlive) proc.exitValue() else null }.getOrNull()
                val classified = classifyCliStreams(
                    stderrText = session.rawStderrInternal(),
                    stdoutText = session.rawStdoutInternal(),
                    exitCode = exit,
                    defaultReason = "获取 agy 授权链接失败（进程提前退出）",
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY),
                )
                val stderrCaptured = session.hasStderrCaptured()
                failStartupSession(
                    session,
                    classified.message,
                    stage = STAGE_URL,
                    reasonCode = classified.reasonCode,
                    exitCode = exit,
                    stderrCaptured = stderrCaptured,
                    outputDrained = outputDrained,
                )
                return errorJson(
                    CODE_LOGIN_FAILED,
                    classified.message,
                    stage = STAGE_URL,
                    reasonCode = classified.reasonCode,
                    exitCode = exit,
                    elapsedMs = session.elapsedMs(),
                    stderrCaptured = stderrCaptured,
                    outputDrained = outputDrained,
                )
            }
            null -> {
                failStartupSession(
                    session,
                    "获取 agy 授权链接超时",
                    stage = STAGE_URL,
                    reasonCode = REASON_TIMEOUT,
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
                return errorJson(
                    CODE_TIMEOUT,
                    "获取 agy 授权链接超时",
                    stage = STAGE_URL,
                    reasonCode = REASON_TIMEOUT,
                    elapsedMs = session.elapsedMs(),
                    stderrCaptured = session.hasStderrCaptured(),
                    outputDrained = false,
                )
            }
        }

        // 严格核对会话身份、取消状态与进程存活：已退出绝不报 ok=true
        var activateError: String? = null
        var activateReasonCode = ""
        synchronized(stateLock) {
            synchronized(session.lock) {
                when {
                    sessions[LocalCliRunner.PROVIDER_AGY] !== session || session.cancelled || session.phase != Phase.STARTING -> {
                        activateError = "登录会话已取消或被新会话取代"
                        activateReasonCode = "CANCELLED"
                    }
                    session.eofSeen || !proc.isAlive -> {
                        activateError = "agy 登录进程已提前退出"
                        activateReasonCode = "EARLY_EXIT"
                    }
                    else -> {
                        session.url = url
                        session.stage = STAGE_WAIT_CODE
                        session.detail = "请在浏览器完成授权并粘贴授权码"
                        session.phase = Phase.ACTIVE
                    }
                }
            }
        }

        if (activateError != null) {
            val outputDrained = if (activateReasonCode == "EARLY_EXIT") {
                session.awaitOutputDrained(OUTPUT_DRAIN_TIMEOUT_MS)
            } else {
                null
            }
            val exit = runCatching { if (!proc.isAlive) proc.exitValue() else null }.getOrNull()
            val (finalMsg, finalReason) = if (activateReasonCode == "EARLY_EXIT") {
                val classified = classifyCliStreams(
                    stderrText = session.rawStderrInternal(),
                    stdoutText = session.rawStdoutInternal(),
                    exitCode = exit,
                    defaultReason = activateError!!,
                    ownershipConflict = hasCredentialOwnershipConflict(ctx, LocalCliRunner.PROVIDER_AGY),
                )
                classified.message to classified.reasonCode
            } else {
                activateError!! to activateReasonCode
            }
            val stderrCaptured = session.hasStderrCaptured()
            failStartupSession(
                session,
                finalMsg,
                stage = STAGE_URL,
                reasonCode = finalReason,
                exitCode = exit,
                stderrCaptured = stderrCaptured,
                outputDrained = outputDrained,
            )
            return errorJson(
                CODE_LOGIN_FAILED,
                finalMsg,
                stage = STAGE_URL,
                reasonCode = finalReason,
                exitCode = exit,
                elapsedMs = session.elapsedMs(),
                stderrCaptured = stderrCaptured,
                outputDrained = outputDrained,
            )
        }

        session.clearStartupCancelHooks()
        startWatchdog(session)
        Log.i(TAG, "agy startLogin 已获取有效授权链接")

        return JSONObject()
            .put("ok", true)
            .put("url", url)
            .put("stage", STAGE_URL)
            .put("elapsedMs", session.elapsedMs())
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
            val err = classifyCliStreams(
                stderrText = res.stderr,
                stdoutText = res.stdout,
                exitCode = res.exitCode,
                defaultReason = "agy logout 失败",
                ownershipConflict = ownershipConflict,
            ).message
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
                    finishSession(
                        session = session,
                        newState = STATE_FAILED,
                        detail = "登录超时（超过 10 分钟）",
                        stage = snap.stage,
                        reasonCode = REASON_TIMEOUT,
                    )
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
                session.reasonCode = "CANCELLED"
                session.finishedAtMs = System.currentTimeMillis()
                session.stderrCaptured = session.hasStderrCaptured()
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

    private fun failStartupSession(
        session: LoginSession,
        reason: String,
        stage: String = STAGE_START,
        reasonCode: String = "",
        exitCode: Int? = null,
        stderrCaptured: Boolean? = null,
        outputDrained: Boolean? = null,
    ) {
        finishSession(
            session = session,
            newState = STATE_FAILED,
            detail = reason,
            stage = stage,
            reasonCode = reasonCode,
            exitCode = exitCode,
            stderrCaptured = stderrCaptured,
            outputDrained = outputDrained,
        )
        // 启动自失败（非用户主动取消）时，如果仍是当前槽位则移除，避免残留失败态；用户取消则保留以供 poll 观察
        synchronized(stateLock) {
            val keepForCancel = synchronized(session.lock) { session.cancelled }
            if (!keepForCancel && sessions[session.provider] === session) {
                sessions.remove(session.provider)
            }
        }
    }

    private fun finishSession(
        session: LoginSession,
        newState: String,
        detail: String,
        stage: String? = null,
        reasonCode: String = "",
        exitCode: Int? = null,
        stderrCaptured: Boolean? = null,
        outputDrained: Boolean? = null,
    ): SessionSnapshot {
        var becameLoggedIn = false
        val snap = synchronized(session.lock) {
            if (session.phase != Phase.TERMINAL) {
                session.phase = Phase.TERMINAL
                session.state = newState
                session.detail = detail
                if (!stage.isNullOrBlank()) {
                    session.stage = stage
                }
                session.reasonCode = reasonCode
                if (exitCode != null) {
                    session.exitCode = exitCode
                }
                session.finishedAtMs = System.currentTimeMillis()
                session.stderrCaptured = stderrCaptured ?: session.hasStderrCaptured()
                if (outputDrained != null) {
                    session.outputDrained = outputDrained
                }
                becameLoggedIn = (newState == STATE_LOGGED_IN)
            }
            val end = if (session.finishedAtMs > 0L) session.finishedAtMs else System.currentTimeMillis()
            SessionSnapshot(
                phase = session.phase,
                state = session.state,
                detail = session.detail,
                cancelled = session.cancelled,
                codeSubmitted = session.codeSubmitted,
                awaitingVerify = session.awaitingVerify,
                stage = session.stage,
                reasonCode = session.reasonCode,
                exitCode = session.exitCode,
                elapsedMs = (end - session.startedAtMs).coerceAtLeast(0L),
                stderrCaptured = session.stderrCaptured ?: session.hasStderrCaptured(),
                outputDrained = session.outputDrained,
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
                    outputDrained = (tOut?.isAlive != true) && (tErr?.isAlive != true),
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
                outputDrained = (tOut?.isAlive != true) && (tErr?.isAlive != true),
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

    internal fun sanitizeForClassification(rawText: String): String {
        if (rawText.isEmpty()) return ""
        return URL_QUERY_OR_FRAG_REGEX.replace(rawText, "$1")
    }

    internal fun parseCliVersionOutput(raw: String): String {
        val clean = stripAnsiAndControls(raw).trim()
        if (clean.isEmpty()) return ""
        val firstLine = clean.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (firstLine.isEmpty()) return ""
        CLI_VERSION_TOKEN_REGEX.find(firstLine)?.value?.let { token ->
            return sanitizeCliVersion(token)
        }
        return sanitizeCliVersion(firstLine)
    }

    private fun sanitizeCliVersion(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (SAFE_VERSION_STR_REGEX.matches(trimmed)) trimmed else ""
    }

    internal fun classifyCliStreams(
        stderrText: String,
        stdoutText: String,
        exitCode: Int?,
        defaultReason: String,
        ownershipConflict: Boolean = false,
    ): CliErrorClassification {
        if (stderrText.isNotBlank()) {
            val errClass = classifyCliError(stderrText, exitCode, defaultReason, ownershipConflict)
            if (errClass.matched) return errClass
        }
        if (stdoutText.isNotBlank()) {
            val outClass = classifyCliError(stdoutText, exitCode, defaultReason, ownershipConflict)
            if (outClass.matched) return outClass
        }
        return classifyCliError(stderrText, exitCode, defaultReason, ownershipConflict)
    }

    internal fun classifyCliError(
        rawText: String,
        exitCode: Int?,
        defaultReason: String,
        ownershipConflict: Boolean = false,
    ): CliErrorClassification {
        val lower = sanitizeForClassification(rawText).lowercase(Locale.ROOT)
        return when {
            ownershipConflict && (lower.contains("permission denied") || lower.contains("eacces") || lower.contains("read-only") || lower.isBlank()) ->
                CliErrorClassification(REASON_CREDENTIAL_OWNER_CONFLICT, CREDENTIAL_OWNER_CONFLICT_MSG, true)
            lower.contains("proot error") || lower.contains("proot_loader") || lower.contains("libtalloc") || lower.contains("ptrace") ->
                CliErrorClassification(REASON_PROOT_ERROR, "运行环境启动失败（proot 异常）", true)
            lower.contains("not eligible") || lower.contains("eligibility check failed") || lower.contains("ineligible") ->
                CliErrorClassification(REASON_ACCOUNT_INELIGIBLE, "当前 Google 账号未通过使用资格检查", true)
            lower.contains("verification required") || lower.contains("verify your account") || lower.contains("account verification") ->
                CliErrorClassification(REASON_VERIFICATION_REQUIRED, "Google 要求进一步验证账号", true)
            lower.contains("location is not supported") || lower.contains("unsupported region") ||
                lower.contains("country is not supported") || lower.contains("region is not supported") ->
                CliErrorClassification(REASON_UNSUPPORTED_REGION, "当前地区不受支持", true)
            lower.contains("version no longer supported") || lower.contains("update required") ||
                lower.contains("upgrade required") || lower.contains("minimum version") ->
                CliErrorClassification(REASON_VERSION_UNSUPPORTED, "CLI 版本过旧，请更新运行环境", true)
            lower.contains("invalid_grant") || lower.contains("invalid code") || lower.contains("malformed") ->
                CliErrorClassification(REASON_INVALID_GRANT, "授权码无效或已过期", true)
            lower.contains("no such host") || lower.contains("dial tcp") || lower.contains("x509") || lower.contains("unexpected eof") ->
                CliErrorClassification(REASON_NETWORK_TLS_ERROR, "DNS、连接或证书异常", true)
            lower.contains("token exchange failed") || lower.contains("oauth2.googleapis.com") ->
                CliErrorClassification(REASON_TOKEN_EXCHANGE_FAILED, "Google 授权码兑换失败，请检查网络及授权码", true)
            lower.contains("keyring") || lower.contains("secret service") || lower.contains("dbus") || lower.contains("failed to save") ->
                CliErrorClassification(REASON_CREDENTIAL_STORAGE_ERROR, "本地登录凭据存取失败", true)
            lower.contains("permission denied") || lower.contains("eacces") ->
                if (ownershipConflict) {
                    CliErrorClassification(REASON_CREDENTIAL_OWNER_CONFLICT, CREDENTIAL_OWNER_CONFLICT_MSG, true)
                } else {
                    CliErrorClassification(REASON_PERMISSION_DENIED, "运行权限不足", true)
                }
            lower.contains("expired") ->
                CliErrorClassification(REASON_AUTH_EXPIRED, "登录凭据或授权已过期", true)
            lower.contains("rate limit") || lower.contains("rate_limit") || HTTP_429_REGEX.containsMatchIn(lower) || lower.contains("quota") ->
                CliErrorClassification(REASON_RATE_LIMITED, "请求频率受限或配额不足", true)
            lower.contains("timeout") || lower.contains("timed out") ->
                CliErrorClassification(REASON_TIMEOUT, "操作超时", true)
            lower.contains("network") || lower.contains("dns") || lower.contains("connection") || lower.contains("tls") || lower.contains("ssl") || lower.contains("unreachable") ->
                CliErrorClassification(REASON_NETWORK_ERROR, "网络连接失败", true)
            looksNotLoggedInText(lower) || HTTP_401_REGEX.containsMatchIn(lower) ->
                CliErrorClassification(REASON_NOT_LOGGED_IN, "未登录或凭据缺失", true)
            exitCode != null && exitCode >= 0 ->
                CliErrorClassification(REASON_UNCLASSIFIED, "$defaultReason (exit=$exitCode)", false)
            else ->
                CliErrorClassification(REASON_UNCLASSIFIED, defaultReason, false)
        }
    }

    internal fun classifyCliErrorReason(
        rawText: String,
        exitCode: Int?,
        defaultReason: String,
        ownershipConflict: Boolean = false,
    ): String = classifyCliError(
        rawText = rawText,
        exitCode = exitCode,
        defaultReason = defaultReason,
        ownershipConflict = ownershipConflict,
    ).message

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

    private fun pollJson(
        state: String,
        detail: String,
        stage: String? = null,
        reasonCode: String? = null,
        exitCode: Int? = null,
        elapsedMs: Long? = null,
        stderrCaptured: Boolean? = null,
        outputDrained: Boolean? = null,
    ): String = JSONObject()
        .put("state", state)
        .put("detail", detail)
        .apply {
            if (!stage.isNullOrBlank()) put("stage", stage)
            if (!reasonCode.isNullOrBlank()) put("reasonCode", reasonCode)
            if (exitCode != null) put("exitCode", exitCode)
            if (elapsedMs != null) put("elapsedMs", elapsedMs)
            if (stderrCaptured != null) put("stderrCaptured", stderrCaptured)
            if (outputDrained != null) put("outputDrained", outputDrained)
        }
        .toString()

    private fun pollJson(snap: SessionSnapshot): String = pollJson(
        state = snap.state,
        detail = snap.detail,
        stage = snap.stage,
        reasonCode = snap.reasonCode.ifBlank { null },
        exitCode = snap.exitCode,
        elapsedMs = snap.elapsedMs,
        stderrCaptured = snap.stderrCaptured,
        outputDrained = snap.outputDrained,
    )

    private fun errorJson(
        code: String,
        message: String,
        stage: String? = null,
        reasonCode: String? = null,
        exitCode: Int? = null,
        elapsedMs: Long? = null,
        stderrCaptured: Boolean? = null,
        outputDrained: Boolean? = null,
    ): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .apply {
            if (!stage.isNullOrBlank()) put("stage", stage)
            if (!reasonCode.isNullOrBlank()) put("reasonCode", reasonCode)
            if (exitCode != null) put("exitCode", exitCode)
            if (elapsedMs != null) put("elapsedMs", elapsedMs)
            if (stderrCaptured != null) put("stderrCaptured", stderrCaptured)
            if (outputDrained != null) put("outputDrained", outputDrained)
        }
        .toString()
}
