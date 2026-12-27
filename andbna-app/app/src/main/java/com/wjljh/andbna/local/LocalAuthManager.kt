package com.wjljh.andbna.local

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import com.wjljh.andbna.data.appContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地模型 CLI 登录状态与交互式登录管理器（codex-local / agy-local）。
 *
 * 所有子进程均通过 nativeLibraryDir 里的 proot 在 files/model-runtime/rootfs 中运行：
 * - codex-local: `codex app-server --stdio` JSON-RPC 2.0（chatgptDeviceCode / account/read / account/logout）
 * - agy-local: `agy login --status` / `agy login --no-browser`（stdin 接收授权码）/ `agy logout`
 *
 * 进程与会话状态保存在本单例（App 进程内），登录会话最长存活 10 分钟，超时自动终止子进程。
 * 注意：日志与返回明细中不记录任何 token、授权码或 auth.json 原始内容。
 */
@Keep
object LocalAuthManager {

    private const val TAG = "LocalAuthManager"

    private const val PROOT_TMP_DIR_NAME = "proot-tmp"
    private const val PROOT_L2S_DIR_NAME = "proot-l2s"

    private const val LOGIN_TIMEOUT_MS = 10L * 60L * 1000L
    private const val STARTUP_TIMEOUT_MS = 30L * 1000L
    private const val STATUS_TIMEOUT_SEC = 15L
    private const val LOGOUT_TIMEOUT_SEC = 20L
    private const val SUBMIT_EXIT_TIMEOUT_SEC = 30L
    private const val ACCOUNT_READ_TIMEOUT_MS = 15L * 1000L

    private const val MAX_STDOUT_BYTES = 256 * 1024
    private const val MAX_STDERR_BYTES = 128 * 1024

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

    private val URL_REGEX = Regex("""https://[^\s"'<>]+""")

    private val stateLock = Any()
    private val sessions = mutableMapOf<String, LoginSession>()

    private class LoginSession(
        val provider: String,
        val process: Process,
        val startedAtMs: Long,
        val deadlineMs: Long,
        val loginId: String = "",
        val url: String = "",
        val userCode: String = "",
        val stdinWriter: BufferedWriter? = null,
        val stdinStream: OutputStream? = null,
    ) {
        val writeLock = Any()
        val doneLatch = CountDownLatch(1)
        val cleanedUp = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val codeSubmitted = AtomicBoolean(false)

        @Volatile
        var submittedFinished: Boolean = false

        @Volatile
        var state: String = STATE_PENDING

        @Volatile
        var detail: String = "等待完成授权"

        val stderrTail = StringBuilder()

        fun appendStderr(line: String) {
            synchronized(stderrTail) {
                if (stderrTail.length < 4096) {
                    if (stderrTail.isNotEmpty()) stderrTail.append('\n')
                    stderrTail.append(line.take(512))
                }
            }
        }

        fun stderrSummary(): String {
            synchronized(stderrTail) {
                return sanitizeErrorSnippet(stderrTail.toString())
            }
        }
    }

    private data class CommandResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val launchError: String = "",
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
            return statusJson(installed = false, loggedIn = false, detail = "不支持的 provider: $p")
        }
        val ctx = getAppContextOrNull()
            ?: return statusJson(installed = false, loggedIn = false, detail = "appContext 未初始化")

        if (!isProviderInstalled(ctx, p)) {
            val bin = providerBinaryRelPath(p)
            return statusJson(installed = false, loggedIn = false, detail = "未安装 /$bin")
        }

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> checkCodexStatus(ctx)
                LocalCliRunner.PROVIDER_AGY -> checkAgyStatus(ctx)
                else -> statusJson(installed = false, loggedIn = false, detail = "不支持的 provider: $p")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "status($p) 异常: ${t.javaClass.simpleName}")
            statusJson(installed = true, loggedIn = false, detail = "状态检查异常: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    @Keep
    @JvmStatic
    fun startLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
        }
        val ctx = getAppContextOrNull()
            ?: return errorJson(CODE_UNKNOWN, "appContext 未初始化")

        if (!isProviderInstalled(ctx, p)) {
            return errorJson(CODE_NOT_INSTALLED, "未安装 /${providerBinaryRelPath(p)}")
        }
        if (!hasProotBinaries(ctx)) {
            return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库（libproot.so / libproot-loader.so）")
        }

        // 先终止同 provider 的旧会话，避免残留进程
        cleanupExistingSession(p, markCancelled = true, reason = "已启动新的登录会话")

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> startCodexLogin(ctx)
                LocalCliRunner.PROVIDER_AGY -> startAgyLogin(ctx)
                else -> errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startLogin($p) 异常: ${t.javaClass.simpleName}")
            errorJson(CODE_UNKNOWN, "启动登录失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    @Keep
    @JvmStatic
    fun pollLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return pollJson(STATE_FAILED, "不支持的 provider: $p")
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return pollJson(STATE_FAILED, "当前无进行中的登录会话")

        if (session.state == STATE_PENDING && System.currentTimeMillis() > session.deadlineMs) {
            finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
            return pollJson(STATE_FAILED, session.detail)
        }

        if (p == LocalCliRunner.PROVIDER_AGY && session.state == STATE_PENDING) {
            if (session.submittedFinished) {
                val ctx = getAppContextOrNull()
                    ?: return pollJson(STATE_FAILED, "appContext 未初始化")
                val statusRes = runProotCommand(
                    ctx = ctx,
                    guestArgs = listOf("/usr/local/bin/agy", "login", "--status"),
                    timeoutSec = STATUS_TIMEOUT_SEC,
                )
                return if (statusRes.ok && statusRes.exitCode == 0) {
                    val info = sanitizeStatusLine(statusRes.stdout).ifBlank { "agy 登录成功" }
                    finishSession(session, STATE_LOGGED_IN, info)
                    pollJson(STATE_LOGGED_IN, info)
                } else {
                    val err = sanitizeErrorSnippet(
                        statusRes.stderr.ifBlank { statusRes.stdout }.ifBlank { session.stderrSummary() }
                    ).ifBlank { "agy 登录未完成" }
                    finishSession(session, STATE_FAILED, err)
                    pollJson(STATE_FAILED, err)
                }
            } else if (!session.process.isAlive && !session.codeSubmitted.get()) {
                val exit = runCatching { session.process.exitValue() }.getOrDefault(-1)
                val err = session.stderrSummary().ifBlank { "agy 登录进程已退出 (exit=$exit)" }
                finishSession(session, STATE_FAILED, err)
                return pollJson(STATE_FAILED, err)
            }
        }

        return pollJson(session.state, session.detail)
    }

    @Keep
    @JvmStatic
    fun submitCode(provider: String, code: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
        }
        if (p != LocalCliRunner.PROVIDER_AGY) {
            return errorJson(CODE_UNSUPPORTED, "$p 不需要提交授权码")
        }

        val sanitizedCode = code.replace("\r", "").replace("\n", "").trim()
        if (sanitizedCode.isEmpty()) {
            return errorJson(CODE_INVALID_CODE, "授权码不能为空")
        }

        val session = synchronized(stateLock) { sessions[p] }
            ?: return errorJson(CODE_NO_ACTIVE_LOGIN, "当前无进行中的 agy 登录会话")

        if (session.state != STATE_PENDING || session.cancelled.get()) {
            return errorJson(CODE_NO_ACTIVE_LOGIN, "agy 登录会话已结束（${session.state}）")
        }
        if (System.currentTimeMillis() > session.deadlineMs) {
            finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
            return errorJson(CODE_TIMEOUT, "登录超时（超过 10 分钟）")
        }
        if (!session.process.isAlive) {
            val err = session.stderrSummary().ifBlank { "agy 登录进程已退出" }
            finishSession(session, STATE_FAILED, err)
            return errorJson(CODE_NO_ACTIVE_LOGIN, err)
        }
        if (!session.codeSubmitted.compareAndSet(false, true)) {
            return errorJson(CODE_ALREADY_SUBMITTED, "授权码已提交，请轮询登录状态")
        }

        return try {
            val out = session.stdinStream
                ?: throw IllegalStateException("stdin 不可用")
            synchronized(session.writeLock) {
                out.write((sanitizedCode + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.close() }
            }

            val remainingSec = ((session.deadlineMs - System.currentTimeMillis()) / 1000L)
                .coerceIn(1L, SUBMIT_EXIT_TIMEOUT_SEC)
            val exited = session.process.waitFor(remainingSec, TimeUnit.SECONDS)
            if (!exited) {
                finishSession(session, STATE_FAILED, "等待 agy 校验授权码超时")
                return errorJson(CODE_TIMEOUT, "等待 agy 校验授权码超时")
            }

            val exitCode = runCatching { session.process.exitValue() }.getOrDefault(-1)
            session.submittedFinished = true
            cleanupProcessOnly(session)

            if (exitCode == 0) {
                Log.i(TAG, "agy submitCode 进程正常退出 (exit=0)")
                JSONObject()
                    .put("ok", true)
                    .put("detail", "授权码已提交，请通过 pollLogin 确认登录状态")
                    .toString()
            } else {
                val err = session.stderrSummary().ifBlank { "agy 登录失败 (exit=$exitCode)" }
                finishSession(session, STATE_FAILED, err)
                Log.w(TAG, "agy submitCode 失败 (exit=$exitCode)")
                errorJson(CODE_LOGIN_FAILED, err)
            }
        } catch (t: Throwable) {
            val msg = "提交授权码失败: ${t.javaClass.simpleName}"
            finishSession(session, STATE_FAILED, msg)
            Log.e(TAG, "agy submitCode 异常: ${t.javaClass.simpleName}")
            errorJson(CODE_UNKNOWN, msg)
        }
    }

    @Keep
    @JvmStatic
    fun cancelLogin(provider: String): String {
        val p = provider.trim()
        if (!isSupportedProvider(p)) {
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
        }
        val existed = cleanupExistingSession(p, markCancelled = true, reason = "已取消登录")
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
            return errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
        }
        val ctx = getAppContextOrNull()
            ?: return errorJson(CODE_UNKNOWN, "appContext 未初始化")
        if (!isProviderInstalled(ctx, p)) {
            return errorJson(CODE_NOT_INSTALLED, "未安装 /${providerBinaryRelPath(p)}")
        }
        if (!hasProotBinaries(ctx)) {
            return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库（libproot.so / libproot-loader.so）")
        }

        // 先停止正在进行的登录会话
        cleanupExistingSession(p, markCancelled = true, reason = "已退出登录")
        synchronized(stateLock) {
            sessions.remove(p)
        }

        return try {
            when (p) {
                LocalCliRunner.PROVIDER_CODEX -> logoutCodex(ctx)
                LocalCliRunner.PROVIDER_AGY -> logoutAgy(ctx)
                else -> errorJson(CODE_UNSUPPORTED_PROVIDER, "不支持的 provider: $p")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "logout($p) 异常: ${t.javaClass.simpleName}")
            errorJson(CODE_LOGOUT_FAILED, "退出登录失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ───────────────────────────── codex-local 实现 ─────────────────────────────

    private fun checkCodexStatus(ctx: Context): String {
        val rootfs = LocalCliRunner.rootfsDir(ctx)
        val authFile = File(rootfs, "root/.codex/auth.json")
        if (!authFile.isFile || authFile.length() == 0L) {
            return statusJson(installed = true, loggedIn = false, detail = "未找到 auth.json")
        }
        if (!hasProotBinaries(ctx)) {
            return statusJson(installed = true, loggedIn = true, detail = "已检测到 auth.json")
        }

        val readRes = runCodexAccountRead(ctx)
        return if (readRes.ok) {
            statusJson(installed = true, loggedIn = readRes.loggedIn, detail = readRes.detail)
        } else {
            // app-server 校验异常时回退到 auth.json 文件存在性
            statusJson(
                installed = true,
                loggedIn = true,
                detail = "已检测到 auth.json（account/read 未确认: ${readRes.detail}）",
            )
        }
    }

    private fun runCodexAccountRead(ctx: Context): AccountReadResult {
        val pb = createProotProcessBuilder(ctx, listOf("/opt/codex", "app-server", "--stdio"))
            ?: return AccountReadResult(ok = false, loggedIn = false, detail = "缺少 proot 原生库")

        var proc: Process? = null
        try {
            val p = pb.start()
            proc = p
            val stderrBuf = ByteArrayOutputStream()
            val tErr = startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "codex-status-err")

            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))

            val initFuture = CompletableFuture<JSONObject?>()
            val readFuture = CompletableFuture<JSONObject?>()

            val tOut = Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!trimmed.startsWith("{")) continue
                        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                        val id = obj.optInt("id", -1)
                        if (id == 1 && !initFuture.isDone) {
                            initFuture.complete(obj)
                        } else if (id == 2 && !readFuture.isDone) {
                            readFuture.complete(obj)
                            break
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!initFuture.isDone) initFuture.complete(null)
                    if (!readFuture.isDone) readFuture.complete(null)
                }
            }, "codex-status-out").apply {
                isDaemon = true
                start()
            }

            writeJsonRpcLine(writer, buildInitializeRequest(1))
            val initResp = runCatching {
                initFuture.get(STATUS_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrNull()
                ?: return AccountReadResult(ok = false, loggedIn = false, detail = "initialize 超时或无响应")

            if (initResp.has("error") && !initResp.isNull("error")) {
                return AccountReadResult(
                    ok = false,
                    loggedIn = false,
                    detail = extractRpcError(initResp),
                )
            }

            writeJsonRpcLine(writer, buildInitializedNotification())
            writeJsonRpcLine(writer, buildAccountReadRequest(2))

            val readResp = runCatching {
                readFuture.get(STATUS_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrNull()
                ?: return AccountReadResult(ok = false, loggedIn = false, detail = "account/read 超时或无响应")

            tOut.join(500)
            tErr.join(200)

            if (readResp.has("error") && !readResp.isNull("error")) {
                return AccountReadResult(ok = false, loggedIn = false, detail = extractRpcError(readResp))
            }

            val result = readResp.optJSONObject("result")
            val account = result?.optJSONObject("account")
            return if (account != null) {
                AccountReadResult(ok = true, loggedIn = true, detail = summarizeCodexAccount(account))
            } else {
                AccountReadResult(ok = true, loggedIn = false, detail = "account 为空（未登录）")
            }
        } catch (t: Throwable) {
            return AccountReadResult(ok = false, loggedIn = false, detail = t.javaClass.simpleName)
        } finally {
            proc?.let { killProcessAndGroup(it) }
        }
    }

    private fun startCodexLogin(ctx: Context): String {
        val pb = createProotProcessBuilder(ctx, listOf("/opt/codex", "app-server", "--stdio"))
            ?: return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")

        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + LOGIN_TIMEOUT_MS
        val proc = pb.start()
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))

        val initFuture = CompletableFuture<JSONObject?>()
        val startFuture = CompletableFuture<JSONObject?>()
        val sessionRef = java.util.concurrent.atomic.AtomicReference<LoginSession?>(null)
        val awaitingAccountReadId = AtomicInteger(0)
        val stderrHead = StringBuilder()

        val tErr = Thread({
            try {
                BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        val s = sessionRef.get()
                        if (s != null) {
                            s.appendStderr(line)
                        } else {
                            synchronized(stderrHead) {
                                if (stderrHead.length < 4096) {
                                    if (stderrHead.isNotEmpty()) stderrHead.append('\n')
                                    stderrHead.append(line.take(512))
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "codex-login-err").apply {
            isDaemon = true
            start()
        }

        val tOut = Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("{")) continue
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue

                    val id = if (obj.has("id") && !obj.isNull("id")) obj.optInt("id", -1) else -1
                    if (id == 1 && !initFuture.isDone) {
                        initFuture.complete(obj)
                        continue
                    }
                    if (id == 2 && !startFuture.isDone) {
                        startFuture.complete(obj)
                        continue
                    }

                    val s = sessionRef.get() ?: continue
                    if (s.cancelled.get() || s.state != STATE_PENDING) {
                        break
                    }

                    val readReqId = awaitingAccountReadId.get()
                    if (readReqId > 0 && id == readReqId) {
                        if (obj.has("error") && !obj.isNull("error")) {
                            finishSession(s, STATE_FAILED, "account/read 失败: ${extractRpcError(obj)}")
                        } else {
                            val account = obj.optJSONObject("result")?.optJSONObject("account")
                            if (account != null) {
                                finishSession(s, STATE_LOGGED_IN, summarizeCodexAccount(account))
                            } else {
                                finishSession(s, STATE_FAILED, "登录完成但 account/read 返回空账号")
                            }
                        }
                        break
                    }

                    val method = obj.optString("method", "")
                    if (method == "account/login/completed") {
                        val params = obj.optJSONObject("params")
                        val notifLoginId = params?.optString("loginId", "").orEmpty()
                        if (notifLoginId.isNotEmpty() && s.loginId.isNotEmpty() && notifLoginId != s.loginId) {
                            continue
                        }
                        val success = params?.optBoolean("success", false) ?: false
                        val errMsg = params?.optString("error", "").orEmpty()
                        if (success) {
                            Log.i(TAG, "codex account/login/completed success=true, 发送 account/read 确认")
                            awaitingAccountReadId.set(3)
                            val sent = runCatching {
                                synchronized(s.writeLock) {
                                    writeJsonRpcLine(writer, buildAccountReadRequest(3))
                                }
                            }.isSuccess
                            if (!sent) {
                                finishSession(s, STATE_FAILED, "发送 account/read 确认失败")
                                break
                            }
                            // 给 account/read 单独的短超时保护，防止服务端卡住
                            Thread({
                                val done = s.doneLatch.await(ACCOUNT_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                if (!done && s.state == STATE_PENDING) {
                                    val authExists = File(LocalCliRunner.rootfsDir(ctx), "root/.codex/auth.json").isFile
                                    if (authExists) {
                                        finishSession(s, STATE_LOGGED_IN, "登录完成（auth.json 已落盘）")
                                    } else {
                                        finishSession(s, STATE_FAILED, "account/read 确认超时")
                                    }
                                }
                            }, "codex-read-guard").apply {
                                isDaemon = true
                                start()
                            }
                        } else {
                            val detail = sanitizeErrorSnippet(errMsg).ifBlank { "codex 登录未成功" }
                            finishSession(s, STATE_FAILED, detail)
                            break
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (!initFuture.isDone) initFuture.complete(null)
                if (!startFuture.isDone) startFuture.complete(null)
                val s = sessionRef.get()
                if (s != null && s.state == STATE_PENDING && !s.cancelled.get()) {
                    val exit = runCatching {
                        proc.waitFor(2, TimeUnit.SECONDS)
                        if (!proc.isAlive) proc.exitValue() else -1
                    }.getOrDefault(-1)
                    val err = s.stderrSummary().ifBlank { "codex app-server 提前退出 (exit=$exit)" }
                    finishSession(s, STATE_FAILED, err)
                }
            }
        }, "codex-login-out").apply {
            isDaemon = true
            start()
        }

        try {
            writeJsonRpcLine(writer, buildInitializeRequest(1))
            val initResp = runCatching {
                initFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
            if (initResp == null) {
                killProcessAndGroup(proc)
                tErr.join(200)
                val err = synchronized(stderrHead) { sanitizeErrorSnippet(stderrHead.toString()) }
                return errorJson(
                    CODE_TIMEOUT,
                    if (err.isNotEmpty()) "codex initialize 失败: $err" else "codex initialize 超时或无响应",
                )
            }
            if (initResp.has("error") && !initResp.isNull("error")) {
                killProcessAndGroup(proc)
                return errorJson(CODE_LOGIN_FAILED, "codex initialize 错误: ${extractRpcError(initResp)}")
            }

            writeJsonRpcLine(writer, buildInitializedNotification())
            val loginStartReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "account/login/start")
                .put("params", JSONObject().put("type", "chatgptDeviceCode"))
            writeJsonRpcLine(writer, loginStartReq)

            val startResp = runCatching {
                startFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
            if (startResp == null) {
                killProcessAndGroup(proc)
                tErr.join(200)
                val err = synchronized(stderrHead) { sanitizeErrorSnippet(stderrHead.toString()) }
                return errorJson(
                    CODE_TIMEOUT,
                    if (err.isNotEmpty()) "account/login/start 失败: $err" else "account/login/start 超时或无响应",
                )
            }
            if (startResp.has("error") && !startResp.isNull("error")) {
                killProcessAndGroup(proc)
                return errorJson(CODE_LOGIN_FAILED, "account/login/start 错误: ${extractRpcError(startResp)}")
            }

            val result = startResp.optJSONObject("result")
            val loginId = result?.optString("loginId", "").orEmpty()
            val url = result?.optString("verificationUrl", "").orEmpty()
                .ifBlank { result?.optString("authUrl", "").orEmpty() }
            val userCode = result?.optString("userCode", "").orEmpty()
            if (url.isBlank() || userCode.isBlank()) {
                killProcessAndGroup(proc)
                return errorJson(CODE_BAD_OUTPUT, "account/login/start 未返回 verificationUrl 或 userCode")
            }

            val session = LoginSession(
                provider = LocalCliRunner.PROVIDER_CODEX,
                process = proc,
                startedAtMs = startedAt,
                deadlineMs = deadline,
                loginId = loginId,
                url = url,
                userCode = userCode,
                stdinWriter = writer,
            ).apply {
                detail = "请在浏览器打开验证链接并输入验证码"
                synchronized(stderrHead) {
                    if (stderrHead.isNotEmpty()) appendStderr(stderrHead.toString())
                }
            }
            sessionRef.set(session)
            synchronized(stateLock) {
                sessions[LocalCliRunner.PROVIDER_CODEX] = session
            }
            if (!proc.isAlive && session.state == STATE_PENDING && !session.cancelled.get()) {
                val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                finishSession(session, STATE_FAILED, session.stderrSummary().ifBlank { "codex app-server 提前退出 (exit=$exit)" })
            } else {
                startWatchdog(session)
            }
            Log.i(TAG, "codex startLogin 已就绪 (loginId=${loginId.take(8)}...)")

            return JSONObject()
                .put("ok", true)
                .put("loginId", loginId)
                .put("url", url)
                .put("userCode", userCode)
                .toString()
        } catch (t: Throwable) {
            killProcessAndGroup(proc)
            tOut.interrupt()
            throw t
        }
    }

    private fun logoutCodex(ctx: Context): String {
        val pb = createProotProcessBuilder(ctx, listOf("/opt/codex", "app-server", "--stdio"))
            ?: return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")

        var proc: Process? = null
        try {
            val p = pb.start()
            proc = p
            val stderrBuf = ByteArrayOutputStream()
            startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "codex-logout-err")

            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))

            val initFuture = CompletableFuture<JSONObject?>()
            val logoutFuture = CompletableFuture<JSONObject?>()

            Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!trimmed.startsWith("{")) continue
                        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                        val id = obj.optInt("id", -1)
                        if (id == 1 && !initFuture.isDone) {
                            initFuture.complete(obj)
                        } else if (id == 2 && !logoutFuture.isDone) {
                            logoutFuture.complete(obj)
                            break
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!initFuture.isDone) initFuture.complete(null)
                    if (!logoutFuture.isDone) logoutFuture.complete(null)
                }
            }, "codex-logout-out").apply {
                isDaemon = true
                start()
            }

            writeJsonRpcLine(writer, buildInitializeRequest(1))
            val initResp = runCatching {
                initFuture.get(LOGOUT_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrNull()
                ?: return errorJson(CODE_TIMEOUT, "codex initialize 超时")

            if (initResp.has("error") && !initResp.isNull("error")) {
                return errorJson(CODE_LOGOUT_FAILED, extractRpcError(initResp))
            }

            writeJsonRpcLine(writer, buildInitializedNotification())
            // 按 ClientRequest schema：account/logout 的 params 为 null / 可省略
            val logoutReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "account/logout")
            writeJsonRpcLine(writer, logoutReq)

            val logoutResp = runCatching {
                logoutFuture.get(LOGOUT_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrNull()
                ?: return errorJson(CODE_TIMEOUT, "account/logout 超时")

            if (logoutResp.has("error") && !logoutResp.isNull("error")) {
                return errorJson(CODE_LOGOUT_FAILED, extractRpcError(logoutResp))
            }

            Log.i(TAG, "codex logout 完成")
            return JSONObject()
                .put("ok", true)
                .put("detail", "codex 已退出登录")
                .toString()
        } finally {
            proc?.let { killProcessAndGroup(it) }
        }
    }

    // ───────────────────────────── agy-local 实现 ─────────────────────────────

    private fun checkAgyStatus(ctx: Context): String {
        if (!hasProotBinaries(ctx)) {
            return statusJson(installed = true, loggedIn = false, detail = "缺少 proot 原生库")
        }
        val res = runProotCommand(
            ctx = ctx,
            guestArgs = listOf("/usr/local/bin/agy", "login", "--status"),
            timeoutSec = STATUS_TIMEOUT_SEC,
        )
        if (!res.ok) {
            val msg = if (res.timedOut) {
                "agy login --status 超时"
            } else {
                res.launchError.ifBlank { "执行 agy login --status 失败" }
            }
            return statusJson(installed = true, loggedIn = false, detail = msg)
        }
        return if (res.exitCode == 0) {
            val info = sanitizeStatusLine(res.stdout).ifBlank { "已登录" }
            statusJson(installed = true, loggedIn = true, detail = info)
        } else {
            val detail = sanitizeErrorSnippet(res.stderr.ifBlank { res.stdout })
                .ifBlank { "未登录 (exit=${res.exitCode})" }
            statusJson(installed = true, loggedIn = false, detail = detail)
        }
    }

    private fun startAgyLogin(ctx: Context): String {
        val pb = createProotProcessBuilder(ctx, listOf("/usr/local/bin/agy", "login", "--no-browser"))
            ?: return errorJson(CODE_NOT_INSTALLED, "缺少 proot 原生库")

        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + LOGIN_TIMEOUT_MS
        val proc = pb.start()
        val urlFuture = CompletableFuture<String?>()
        val sessionRef = java.util.concurrent.atomic.AtomicReference<LoginSession?>(null)
        val diagTail = StringBuilder()

        fun scanLineForUrl(line: String, isStderr: Boolean) {
            val m = URL_REGEX.find(line)
            if (m != null && !urlFuture.isDone) {
                val cleaned = m.value.trimEnd(')', ']', '.', ',', ';')
                urlFuture.complete(cleaned)
            }
            if (isStderr) {
                val s = sessionRef.get()
                if (s != null) {
                    s.appendStderr(line)
                } else {
                    synchronized(diagTail) {
                        if (diagTail.length < 4096) {
                            if (diagTail.isNotEmpty()) diagTail.append('\n')
                            diagTail.append(line.take(512))
                        }
                    }
                }
            }
        }

        val tOut = Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        scanLineForUrl(line, isStderr = false)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "agy-login-out").apply {
            isDaemon = true
            start()
        }

        val tErr = Thread({
            try {
                BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        scanLineForUrl(line, isStderr = true)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "agy-login-err").apply {
            isDaemon = true
            start()
        }

        // 若进程在吐出 URL 前提前退出，立刻解除等待
        Thread({
            runCatching { proc.waitFor() }
            tOut.join(300)
            tErr.join(300)
            if (!urlFuture.isDone) {
                urlFuture.complete(null)
            }
            val s = sessionRef.get()
            if (s != null && s.state == STATE_PENDING && !s.cancelled.get() && !s.codeSubmitted.get()) {
                val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                val err = s.stderrSummary().ifBlank { "agy 登录进程提前退出 (exit=$exit)" }
                finishSession(s, STATE_FAILED, err)
            }
        }, "agy-login-wait").apply {
            isDaemon = true
            start()
        }

        val url = runCatching {
            urlFuture.get(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()

        if (url.isNullOrBlank()) {
            killProcessAndGroup(proc)
            tErr.join(200)
            val err = synchronized(diagTail) { sanitizeErrorSnippet(diagTail.toString()) }
            val msg = if (err.isNotEmpty()) {
                "获取 agy 授权链接失败: $err"
            } else {
                "获取 agy 授权链接超时或进程提前退出"
            }
            return errorJson(CODE_LOGIN_FAILED, msg)
        }

        val session = LoginSession(
            provider = LocalCliRunner.PROVIDER_AGY,
            process = proc,
            startedAtMs = startedAt,
            deadlineMs = deadline,
            url = url,
            stdinStream = proc.outputStream,
        ).apply {
            detail = "请在浏览器完成授权并粘贴授权码"
            synchronized(diagTail) {
                if (diagTail.isNotEmpty()) appendStderr(diagTail.toString())
            }
        }
        sessionRef.set(session)
        synchronized(stateLock) {
            sessions[LocalCliRunner.PROVIDER_AGY] = session
        }
        if (!proc.isAlive && session.state == STATE_PENDING && !session.cancelled.get()) {
            val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
            finishSession(session, STATE_FAILED, session.stderrSummary().ifBlank { "agy 登录进程提前退出 (exit=$exit)" })
        } else {
            startWatchdog(session)
        }
        Log.i(TAG, "agy startLogin 已获取授权链接")

        return JSONObject()
            .put("ok", true)
            .put("url", url)
            .toString()
    }

    private fun logoutAgy(ctx: Context): String {
        val res = runProotCommand(
            ctx = ctx,
            guestArgs = listOf("/usr/local/bin/agy", "logout"),
            timeoutSec = LOGOUT_TIMEOUT_SEC,
        )
        if (!res.ok) {
            val code = if (res.timedOut) CODE_TIMEOUT else CODE_LOGOUT_FAILED
            val msg = if (res.timedOut) "agy logout 超时" else res.launchError.ifBlank { "agy logout 执行失败" }
            return errorJson(code, msg)
        }
        return if (res.exitCode == 0) {
            Log.i(TAG, "agy logout 完成")
            JSONObject()
                .put("ok", true)
                .put("detail", sanitizeStatusLine(res.stdout).ifBlank { "agy 已退出登录" })
                .toString()
        } else {
            val err = sanitizeErrorSnippet(res.stderr.ifBlank { res.stdout })
                .ifBlank { "agy logout 失败 (exit=${res.exitCode})" }
            errorJson(CODE_LOGOUT_FAILED, err)
        }
    }

    // ───────────────────────────── 会话生命周期与超时清理 ─────────────────────────────

    private fun startWatchdog(session: LoginSession) {
        Thread({
            val waitMs = (session.deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val finishedEarly = runCatching {
                session.doneLatch.await(waitMs, TimeUnit.MILLISECONDS)
            }.getOrDefault(true)
            if (!finishedEarly && session.state == STATE_PENDING && !session.cancelled.get()) {
                Log.w(TAG, "${session.provider} 登录会话超时（10 分钟），终止进程")
                finishSession(session, STATE_FAILED, "登录超时（超过 10 分钟）")
            }
        }, "local-auth-watchdog-${session.provider}").apply {
            isDaemon = true
            start()
        }
    }

    private fun cleanupExistingSession(provider: String, markCancelled: Boolean, reason: String): Boolean {
        val old = synchronized(stateLock) { sessions[provider] } ?: return false
        val wasActive = old.state == STATE_PENDING || old.process.isAlive
        if (markCancelled) {
            old.cancelled.set(true)
        }
        // codex 尝试优雅发一次 account/login/cancel（非阻塞，失败忽略）
        if (provider == LocalCliRunner.PROVIDER_CODEX && old.process.isAlive && old.loginId.isNotEmpty()) {
            old.stdinWriter?.let { w ->
                runCatching {
                    val cancelReq = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 99)
                        .put("method", "account/login/cancel")
                        .put("params", JSONObject().put("loginId", old.loginId))
                    synchronized(old.writeLock) {
                        writeJsonRpcLine(w, cancelReq)
                    }
                }
            }
        }
        if (wasActive || old.state == STATE_PENDING) {
            old.state = STATE_FAILED
            old.detail = reason
        }
        cleanupProcessOnly(old)
        old.doneLatch.countDown()
        return wasActive
    }

    private fun finishSession(session: LoginSession, newState: String, detail: String) {
        if (session.state == STATE_PENDING) {
            session.state = newState
            session.detail = detail
        }
        cleanupProcessOnly(session)
        session.doneLatch.countDown()
    }

    private fun cleanupProcessOnly(session: LoginSession) {
        if (!session.cleanedUp.compareAndSet(false, true)) return
        runCatching { session.stdinWriter?.close() }
        runCatching { session.stdinStream?.close() }
        killProcessAndGroup(session.process)
    }

    // ───────────────────────────── proot 进程工具 ─────────────────────────────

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

    private fun hasProotBinaries(ctx: Context): Boolean {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        return File(nativeLibDir, "libproot.so").isFile &&
            File(nativeLibDir, "libproot-loader.so").isFile
    }

    private fun ensureRuntimeDirs(rootfs: File, prootTmp: File, prootL2s: File) {
        prootTmp.mkdirs()
        prootL2s.mkdirs()
        File(rootfs, "proc").mkdirs()
        File(rootfs, "dev").mkdirs()
        File(rootfs, "tmp").mkdirs()
        File(rootfs, "root").mkdirs()
        File(rootfs, "system").mkdirs()
        File(rootfs, "apex").mkdirs()
    }

    private fun createProotProcessBuilder(ctx: Context, guestArgs: List<String>): ProcessBuilder? {
        val rtDir = LocalCliRunner.runtimeDir(ctx)
        val rootfs = LocalCliRunner.rootfsDir(ctx)
        val prootTmp = File(rtDir, PROOT_TMP_DIR_NAME)
        val prootL2s = File(rtDir, PROOT_L2S_DIR_NAME)
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val loaderBin = File(nativeLibDir, "libproot-loader.so")
        if (!prootBin.isFile || !loaderBin.isFile) {
            return null
        }

        ensureRuntimeDirs(rootfs, prootTmp, prootL2s)

        val cmd = ArrayList<String>(16 + guestArgs.size).apply {
            add(prootBin.absolutePath)
            add("--kill-on-exit")
            add("--link2symlink")
            add("--sysvipc")
            add("-L")
            add("-0")
            add("--rootfs=${rootfs.absolutePath}")
            add("--cwd=/root")
            add("-b"); add("/dev")
            add("-b"); add("/proc")
            add("-b"); add("/system")
            add("-b"); add("/apex")
            addAll(guestArgs)
        }

        return ProcessBuilder(cmd).apply {
            val env = environment()
            env["HOME"] = "/root"
            env["PROOT_LOADER"] = loaderBin.absolutePath
            env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
            env["PROOT_TMP_DIR"] = prootTmp.absolutePath
            env["PROOT_L2S_DIR"] = prootL2s.absolutePath
            env["SSL_CERT_FILE"] = "/etc/ssl/certs/ca-certificates.crt"
            env["TMPDIR"] = "/tmp"
        }
    }

    private fun runProotCommand(ctx: Context, guestArgs: List<String>, timeoutSec: Long): CommandResult {
        val pb = createProotProcessBuilder(ctx, guestArgs)
            ?: return CommandResult(
                ok = false,
                exitCode = -1,
                stdout = "",
                stderr = "",
                launchError = "缺少 proot 原生库",
            )

        var proc: Process? = null
        try {
            val p = pb.start()
            proc = p
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val tOut = startDrainThread(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES, "local-auth-out")
            val tErr = startDrainThread(p.errorStream, stderrBuf, MAX_STDERR_BYTES, "local-auth-err")

            val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                killProcessAndGroup(p)
                tOut.join(500)
                tErr.join(500)
                return CommandResult(
                    ok = false,
                    exitCode = -1,
                    stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                    stderr = stderrBuf.toString(Charsets.UTF_8.name()),
                    timedOut = true,
                )
            }

            tOut.join(1000)
            tErr.join(1000)
            return CommandResult(
                ok = true,
                exitCode = p.exitValue(),
                stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                stderr = stderrBuf.toString(Charsets.UTF_8.name()),
            )
        } catch (t: Throwable) {
            return CommandResult(
                ok = false,
                exitCode = -1,
                stdout = "",
                stderr = "",
                launchError = "proot 启动失败: ${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            proc?.let { if (it.isAlive) killProcessAndGroup(it) }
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
                if (n <= 0) break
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

    private fun extractPid(p: Process): Int {
        runCatching {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            return f.getInt(p)
        }
        val m = Regex("pid=(\\d+)").find(p.toString())
        return m?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    private fun killProcessAndGroup(p: Process) {
        val pid = extractPid(p)
        if (pid > 0) {
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        runCatching { p.destroyForcibly() }
    }

    // ───────────────────────────── JSON-RPC & 输出格式化 ─────────────────────────────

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

    private fun extractRpcError(resp: JSONObject): String {
        val errObj = resp.optJSONObject("error")
        if (errObj != null) {
            val msg = errObj.optString("message", "").trim()
            val code = errObj.opt("code")?.toString().orEmpty()
            return when {
                msg.isNotEmpty() && code.isNotEmpty() -> "$msg (code=$code)"
                msg.isNotEmpty() -> msg
                code.isNotEmpty() -> "RPC error $code"
                else -> "未知 RPC 错误"
            }
        }
        return resp.optString("error", "未知 RPC 错误").take(240)
    }

    private fun summarizeCodexAccount(account: JSONObject): String {
        val type = account.optString("type", "").trim()
        val plan = account.optString("planType", "").trim()
        val email = account.optString("email", "").trim()
        val parts = buildList {
            if (type.isNotEmpty()) add(type)
            if (plan.isNotEmpty()) add(plan)
            if (email.isNotEmpty()) add(email)
        }
        return if (parts.isNotEmpty()) parts.joinToString(" / ") else "已登录"
    }

    private fun sanitizeStatusLine(text: String): String =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !looksSensitive(it) }
            .firstOrNull()
            ?.take(200)
            .orEmpty()

    private fun sanitizeErrorSnippet(text: String): String =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !looksSensitive(it) }
            .toList()
            .takeLast(3)
            .joinToString(" | ")
            .take(300)

    private fun looksSensitive(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("access_token") ||
            lower.contains("refresh_token") ||
            lower.contains("id_token") ||
            lower.contains("bearer ") ||
            lower.contains("sk-")
    }

    private fun statusJson(installed: Boolean, loggedIn: Boolean, detail: String): String =
        JSONObject()
            .put("installed", installed)
            .put("loggedIn", loggedIn)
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
