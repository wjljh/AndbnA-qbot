package com.wjljh.andbna.local

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wjljh.andbna.data.appContext
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * 本地模型 CLI 执行器（codex-local / agy-local）。
 *
 * 运行时布局：<filesDir>/model-runtime/rootfs（内含 opt/codex、usr/local/bin/agy、lib/、etc/、root/）。
 * 默认只走 jniLibs 解压出的 proot（免 root）；仅当请求显式开启 allowSu=true 且 proot 在 CLI 启动前
 * 发生环境失败时，才在共享总超时内回退 su + chroot。
 * 同一时刻只允许一个请求在跑，并发调用直接返回 BUSY。
 */
object LocalCliRunner {

    private const val TAG = "LocalCliRunner"

    const val PROVIDER_CODEX = "codex-local"
    const val PROVIDER_AGY = "agy-local"

    const val CODE_NOT_INSTALLED = "NOT_INSTALLED"
    const val CODE_ROOT_DENIED = "ROOT_DENIED"
    const val CODE_AUTH_REQUIRED = "AUTH_REQUIRED"
    const val CODE_QUOTA_EXCEEDED = "QUOTA_EXCEEDED"
    const val CODE_TIMEOUT = "TIMEOUT"
    const val CODE_EMPTY = "EMPTY"
    const val CODE_BAD_OUTPUT = "BAD_OUTPUT"
    const val CODE_BUSY = "BUSY"
    const val CODE_CANCELLED = "CANCELLED"
    const val CODE_UNKNOWN = "UNKNOWN"

    private const val RUNTIME_DIR_NAME = "model-runtime"
    private const val ROOTFS_DIR_NAME = "rootfs"
    private const val PROOT_TMP_DIR_NAME = "proot-tmp"
    private const val PROOT_L2S_DIR_NAME = "proot-l2s"
    private const val HOST_IO_DIR_NAME = "io"
    private const val GUEST_IO_DIR_NAME = ".andbna-io"

    private const val MAX_STDOUT_BYTES = 2 * 1024 * 1024
    private const val MAX_STDERR_BYTES = 256 * 1024
    private const val MAX_QUOTA_JSONL_FRAME_BYTES = 4 * 1024 * 1024
    private const val MAX_DIAG_ENTRIES = 32
    private const val QUOTA_CACHE_TTL_NS = 5L * 60L * 1_000_000_000L
    private const val QUOTA_QUERY_MAX_BUDGET_MS = 15_000L
    private const val QUOTA_INVOKE_MIN_RESERVE_MS = 3_500L
    private const val QUOTA_MIN_TOTAL_BUDGET_MS = 1_000L
    private const val QUOTA_CLEANUP_RESERVE_MAX_MS = 1_000L
    private const val CODEX_FIVE_HOUR_WINDOW_TARGET_MINS = 300.0
    private const val CODEX_FIVE_HOUR_WINDOW_MIN_MINS = 270.0
    private const val CODEX_FIVE_HOUR_WINDOW_MAX_MINS = 330.0
    private const val PID_MARKER = "ANDBNA_PID:"
    private const val SYMLINK_REJECT_MARKER = "ANDBNA_SYMLINK_REJECTED"
    private const val SETSID_BIN = "/system/bin/setsid"

    private const val MODE_DIR_0700 = 0b111_000_000
    private const val MODE_FILE_0600 = 0b110_000_000

    private val ANSI_ESCAPE_REGEX =
        Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")
    private val AGY_FIVE_HOUR_REMAINING_REGEX =
        Regex("""five\s+hour\s+limit\s+remaining[^\r\n0-9]*(\d+(?:\.\d+)?)\s*%""", RegexOption.IGNORE_CASE)

    private val secureRandom = SecureRandom()

    enum class BackendMode {
        AUTO,
        PROOT_ONLY,
        SU_ONLY,
    }

    data class Request(
        val provider: String,
        val prompt: String,
        val timeoutSec: Int = 60,
        val model: String = "",
        val allowSu: Boolean = false,
        val requestId: String = "",
        val quotaLimitPercent: Int = 0,
    )

    data class Diagnostic(
        val backendUsed: String = "",
        val exitCode: Int = -1,
        val stderr: String = "",
        val prootDiag: String = "",
        val elapsedMs: Long = 0L,
    )

    data class Result(
        val ok: Boolean,
        val text: String = "",
        val code: String = "",
        val message: String = "",
        val diag: Diagnostic = Diagnostic(),
    )

    private class StreamDrainState {
        @Volatile var truncated: Boolean = false
        @Volatile var ioError: Throwable? = null
        @Volatile var eofReached: Boolean = false
    }

    private class StdinWriteState {
        @Volatile var completed: Boolean = false
        @Volatile var ioError: Throwable? = null
    }

    private data class ProotAttempt(
        val result: Result,
        val preLaunchFailure: Boolean,
    )

    private data class BoundedFileRead(
        val missing: Boolean = false,
        val text: String = "",
        val exceeded: Boolean = false,
        val error: String = "",
    )

    private val busy = AtomicBoolean(false)

    private data class QuotaCacheEntry(
        val usedPercent: Double,
        val fetchedAtNs: Long,
        val accountVersion: Long,
    )

    private val quotaCacheLock = Any()
    private val quotaCache = HashMap<String, QuotaCacheEntry>()
    private val quotaAccountVersions = HashMap<String, Long>()

    internal fun currentQuotaAccountVersion(provider: String): Long = synchronized(quotaCacheLock) {
        quotaAccountVersions[provider.trim()] ?: 0L
    }

    internal fun invalidateQuotaCache(provider: String? = null) {
        synchronized(quotaCacheLock) {
            if (provider.isNullOrBlank()) {
                val keys = LinkedHashSet<String>().apply {
                    add(PROVIDER_CODEX)
                    add(PROVIDER_AGY)
                    addAll(quotaAccountVersions.keys)
                    addAll(quotaCache.keys)
                }
                for (k in keys) {
                    quotaAccountVersions[k] = (quotaAccountVersions[k] ?: 0L) + 1L
                }
                quotaCache.clear()
            } else {
                val key = provider.trim()
                quotaAccountVersions[key] = (quotaAccountVersions[key] ?: 0L) + 1L
                quotaCache.remove(key)
            }
        }
    }

    /**
     * 计算本次额度查询可用的总时间预算（毫秒，含进程启动与超时清理）：
     * - 至少给正式 CLI 调用预留 [QUOTA_INVOKE_MIN_RESERVE_MS]，且额度查询不超过剩余预算的 1/4 与上限 15s；
     * - 若可用预算低于 [QUOTA_MIN_TOTAL_BUDGET_MS]，返回 0 表示直接跳过查询并 fail-open。
     */
    internal fun computeQuotaBudgetMs(remainingRequestMs: Long): Long {
        if (remainingRequestMs <= QUOTA_INVOKE_MIN_RESERVE_MS) return 0L
        val available = minOf(
            QUOTA_QUERY_MAX_BUDGET_MS,
            remainingRequestMs / 4L,
            remainingRequestMs - QUOTA_INVOKE_MIN_RESERVE_MS,
        )
        return if (available < QUOTA_MIN_TOTAL_BUDGET_MS) 0L else available
    }

    private val diagLock = Any()
    private var activeRequestId: String = ""
    private val diagByRequestId = object : LinkedHashMap<String, Diagnostic>(MAX_DIAG_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Diagnostic>?): Boolean =
            size > MAX_DIAG_ENTRIES
    }

    fun takeDiagnostic(requestId: String): Diagnostic? {
        val key = requestId.trim()
        if (key.isEmpty()) return null
        synchronized(diagLock) {
            return diagByRequestId.remove(key)
        }
    }

    fun runtimeDir(ctx: Context): File = File(ctx.filesDir, RUNTIME_DIR_NAME)

    fun rootfsDir(ctx: Context): File = File(runtimeDir(ctx), ROOTFS_DIR_NAME)

    fun complete(req: Request, mode: BackendMode = BackendMode.AUTO): Result {
        val startedAt = System.currentTimeMillis()
        val reqId = req.requestId.trim()
        if (req.provider != PROVIDER_CODEX && req.provider != PROVIDER_AGY) {
            return finish(
                reqId,
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "不支持的本地模型 provider: ${req.provider}",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        }
        if (req.prompt.isBlank()) {
            return finish(
                reqId,
                Result(
                    ok = false,
                    code = CODE_EMPTY,
                    message = "prompt 为空",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        }

        val ctx = try {
            appContext
        } catch (e: Throwable) {
            return finish(
                reqId,
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "appContext 未初始化: ${e.message ?: e.javaClass.simpleName}",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        }

        if (!busy.compareAndSet(false, true)) {
            val busyResult = Result(
                ok = false,
                code = CODE_BUSY,
                message = "已有本地模型请求正在执行",
                diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
            )
            // BUSY 不得覆盖正在执行的请求诊断（包括误用同一 requestId 的情况）
            if (reqId.isNotEmpty()) {
                synchronized(diagLock) {
                    if (reqId != activeRequestId) {
                        diagByRequestId[reqId] = busyResult.diag
                    }
                }
            }
            return busyResult
        }

        synchronized(diagLock) {
            activeRequestId = reqId
        }
        return try {
            val res = executeLocked(ctx, req, mode, startedAt)
            finish(reqId, res)
        } catch (t: Throwable) {
            Log.e(TAG, "本地模型执行异常", t)
            finish(
                reqId,
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = t.message ?: t.javaClass.simpleName,
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        } finally {
            synchronized(diagLock) {
                if (activeRequestId == reqId) {
                    activeRequestId = ""
                }
            }
            busy.set(false)
        }
    }

    private fun finish(requestId: String, r: Result): Result {
        if (requestId.isNotEmpty()) {
            synchronized(diagLock) {
                diagByRequestId[requestId] = r.diag
            }
        }
        return r
    }

    private fun executeLocked(
        ctx: Context,
        req: Request,
        mode: BackendMode,
        startedAt: Long,
    ): Result {
        val rtDir = runtimeDir(ctx)
        val rootfs = File(rtDir, ROOTFS_DIR_NAME)
        val prootTmp = File(rtDir, PROOT_TMP_DIR_NAME)
        val prootL2s = File(rtDir, PROOT_L2S_DIR_NAME)

        val binaryRelPath = when (req.provider) {
            PROVIDER_CODEX -> "opt/codex"
            PROVIDER_AGY -> "usr/local/bin/agy"
            else -> ""
        }
        val binaryFile = File(rootfs, binaryRelPath)
        if (!rootfs.isDirectory || !binaryFile.isFile) {
            return Result(
                ok = false,
                code = CODE_NOT_INSTALLED,
                message = "本地模型运行环境未安装（缺少 ${binaryFile.absolutePath}）",
                diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
            )
        }

        ensureRuntimeDirs(rootfs, prootTmp, prootL2s)
        RuntimeInstaller.updateResolvConf(ctx)

        val timeoutSec = req.timeoutSec.coerceIn(5, 600)
        val deadlineNs = System.nanoTime() + timeoutSec.toLong() * 1_000_000_000L
        val sanitizedPrompt = req.prompt.replace("\u0000", "")
        val model = req.model.trim()

        val quotaLimit = req.quotaLimitPercent.coerceIn(0, 100)
        if (quotaLimit > 0) {
            val quotaBlock = checkQuotaBeforeInvoke(
                ctx = ctx,
                provider = req.provider,
                limitPercent = quotaLimit,
                deadlineNs = deadlineNs,
                startedAt = startedAt,
            )
            if (quotaBlock != null) {
                return quotaBlock
            }
        }

        if (mode == BackendMode.SU_ONLY) {
            if (!req.allowSu) {
                return Result(
                    ok = false,
                    code = CODE_ROOT_DENIED,
                    message = "默认禁用 su chroot（请求未开启 allowSu）",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            if (!RootHost.hasRoot()) {
                return Result(
                    ok = false,
                    code = CODE_ROOT_DENIED,
                    message = "未获得 root 权限，无法执行 su chroot",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            return runViaSuChroot(
                rtDir = rtDir,
                rootfs = rootfs,
                provider = req.provider,
                prompt = sanitizedPrompt,
                model = model,
                timeoutSec = timeoutSec,
                deadlineNs = deadlineNs,
                prootDiag = "",
                startedAt = startedAt,
            )
        }

        // 优先走 proot
        val attempt = runViaProot(
            ctx = ctx,
            rootfs = rootfs,
            prootTmp = prootTmp,
            prootL2s = prootL2s,
            provider = req.provider,
            prompt = sanitizedPrompt,
            model = model,
            timeoutSec = timeoutSec,
            deadlineNs = deadlineNs,
            startedAt = startedAt,
        )
        val prootRes = attempt.result
        if (prootRes.ok || mode == BackendMode.PROOT_ONLY) {
            return prootRes
        }

        // 默认禁用 su 回退：仅当请求显式开启 allowSu 且为 CLI 启动前的环境失败才回退 su
        if (!req.allowSu || !attempt.preLaunchFailure) {
            return prootRes
        }

        val prootSummary = "exit=${prootRes.diag.exitCode}, code=${prootRes.code}, " +
            "msg=${prootRes.message.take(300)}, stderr=${prootRes.diag.stderr.take(400)}"
        Log.w(TAG, "proot 启动前环境失败且 allowSu=true，检查 root 回退: $prootSummary")

        if (remainingMs(deadlineNs) <= 0L) {
            return Result(
                ok = false,
                code = CODE_TIMEOUT,
                message = "本地模型执行超时（${timeoutSec}s）",
                diag = Diagnostic(
                    backendUsed = "proot",
                    exitCode = prootRes.diag.exitCode,
                    stderr = prootRes.diag.stderr,
                    prootDiag = prootSummary,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        if (!RootHost.hasRoot()) {
            return prootRes
        }

        if (remainingMs(deadlineNs) <= 0L) {
            return Result(
                ok = false,
                code = CODE_TIMEOUT,
                message = "本地模型执行超时（${timeoutSec}s）",
                diag = Diagnostic(
                    backendUsed = "su-chroot",
                    exitCode = -1,
                    prootDiag = prootSummary,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        return runViaSuChroot(
            rtDir = rtDir,
            rootfs = rootfs,
            provider = req.provider,
            prompt = sanitizedPrompt,
            model = model,
            timeoutSec = timeoutSec,
            deadlineNs = deadlineNs,
            prootDiag = prootSummary,
            startedAt = startedAt,
        )
    }

    internal fun hasProotBinaries(ctx: Context): Boolean {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        return File(nativeLibDir, "libproot.so").isFile &&
            File(nativeLibDir, "libproot-loader.so").isFile
    }

    internal fun createProotProcessBuilder(ctx: Context, guestArgs: List<String>): ProcessBuilder? {
        val rtDir = runtimeDir(ctx)
        val rootfs = File(rtDir, ROOTFS_DIR_NAME)
        val prootTmp = File(rtDir, PROOT_TMP_DIR_NAME)
        val prootL2s = File(rtDir, PROOT_L2S_DIR_NAME)
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val loaderBin = File(nativeLibDir, "libproot-loader.so")
        if (!prootBin.isFile || !loaderBin.isFile) {
            return null
        }
        ensureRuntimeDirs(rootfs, prootTmp, prootL2s)
        RuntimeInstaller.updateResolvConf(ctx)
        val useSetsid = File(SETSID_BIN).canExecute()
        // 注意：proot 不认 "--" 分隔符，客体命令直接接在绑定挂载之后
        val cmd = ArrayList<String>(20 + guestArgs.size).apply {
            if (useSetsid) {
                add(SETSID_BIN)
                add("-w")
            }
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

    private fun ensureRuntimeDirs(rootfs: File, prootTmp: File, prootL2s: File) {
        prootTmp.mkdirs()
        prootL2s.mkdirs()
        File(rootfs, "proc").mkdirs()
        File(rootfs, "dev").mkdirs()
        File(rootfs, "dev/shm").mkdirs()
        File(rootfs, "tmp").mkdirs()
        File(rootfs, "root").mkdirs()
        File(rootfs, "system").mkdirs()
        File(rootfs, "apex").mkdirs()
    }

    private fun buildGuestArgs(provider: String, prompt: String, model: String, codexOutGuestPath: String): List<String> {
        return when (provider) {
            PROVIDER_CODEX -> buildList {
                add("/opt/codex")
                add("exec")
                add("-s")
                add("read-only")
                add("--no-subagents")
                add("--skip-git-repo-check")
                if (model.isNotEmpty()) {
                    add("-m")
                    add(model)
                }
                add("-o")
                add(codexOutGuestPath)
                add("-")
            }
            PROVIDER_AGY -> buildList {
                add("/usr/local/bin/agy")
                add("-p")
                add(prompt)
                add("--output-format")
                add("text")
                add("--mode")
                add("plan")
                add("--disable-slash-commands")
                if (model.isNotEmpty()) {
                    add("--model")
                    add(model)
                }
            }
            else -> emptyList()
        }
    }

    private fun runViaProot(
        ctx: Context,
        rootfs: File,
        prootTmp: File,
        prootL2s: File,
        provider: String,
        prompt: String,
        model: String,
        timeoutSec: Int,
        deadlineNs: Long,
        startedAt: Long,
    ): ProotAttempt {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val loaderBin = File(nativeLibDir, "libproot-loader.so")
        if (!prootBin.isFile || !loaderBin.isFile) {
            return ProotAttempt(
                result = Result(
                    ok = false,
                    code = CODE_NOT_INSTALLED,
                    message = "缺少 proot 原生库（${nativeLibDir.absolutePath}）",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                ),
                preLaunchFailure = true,
            )
        }

        val initialRemMs = remainingMs(deadlineNs)
        if (initialRemMs <= 0L) {
            return ProotAttempt(
                result = Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "本地模型执行超时（${timeoutSec}s）",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        exitCode = -1,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                ),
                preLaunchFailure = false,
            )
        }

        var guestReqDir: File? = null
        var proc: Process? = null
        var tOut: Thread? = null
        var tErr: Thread? = null
        var tIn: Thread? = null
        var verifiedPgrp = -1
        var normalExit = false
        var alreadyCleanedUp = false

        try {
            val guestIoBase = File(rootfs, GUEST_IO_DIR_NAME)
            val reqDir = createControlledSubDir(guestIoBase, "proot")
            guestReqDir = reqDir
            val outFileName = "out-${randomHex(16)}.txt"
            val outGuestPath = "/$GUEST_IO_DIR_NAME/${reqDir.name}/$outFileName"
            val outHostFile = File(reqDir, outFileName)

            val guestArgs = buildGuestArgs(provider, prompt, model, outGuestPath)
            val pb = createProotProcessBuilder(ctx, guestArgs)
                ?: return ProotAttempt(
                    result = Result(
                        ok = false,
                        code = CODE_NOT_INSTALLED,
                        message = "缺少 proot 原生库（${nativeLibDir.absolutePath}）",
                        diag = Diagnostic(
                            backendUsed = "proot",
                            elapsedMs = System.currentTimeMillis() - startedAt,
                        ),
                    ),
                    preLaunchFailure = true,
                )

            val p = try {
                pb.start()
            } catch (t: Throwable) {
                return ProotAttempt(
                    result = Result(
                        ok = false,
                        code = CODE_UNKNOWN,
                        message = "proot 启动失败: ${t.message ?: t.javaClass.simpleName}",
                        diag = Diagnostic(
                            backendUsed = "proot",
                            exitCode = -1,
                            stderr = t.toString(),
                            elapsedMs = System.currentTimeMillis() - startedAt,
                        ),
                    ),
                    preLaunchFailure = true,
                )
            }
            proc = p
            verifiedPgrp = probeIsolatedPgrp(p)

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val stdoutState = StreamDrainState()
            val stderrState = StreamDrainState()
            val stdinState = StdinWriteState()

            val outThread = Thread(
                { drainStream(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES, stdoutState) },
                "local-cli-out",
            ).apply {
                isDaemon = true
                start()
            }
            tOut = outThread

            val errThread = Thread(
                { drainStream(p.errorStream, stderrBuf, MAX_STDERR_BYTES, stderrState) },
                "local-cli-err",
            ).apply {
                isDaemon = true
                start()
            }
            tErr = errThread

            if (provider == PROVIDER_CODEX) {
                val inThread = Thread({
                    try {
                        val bytes = prompt.toByteArray(Charsets.UTF_8)
                        p.outputStream.use { os ->
                            os.write(bytes)
                            os.flush()
                        }
                        stdinState.completed = true
                    } catch (t: Throwable) {
                        stdinState.ioError = t
                    }
                }, "local-cli-in").apply {
                    isDaemon = true
                    start()
                }
                tIn = inThread
            } else {
                stdinState.completed = true
                try {
                    p.outputStream.close()
                } catch (t: Throwable) {
                    stdinState.ioError = t
                    stdinState.completed = false
                }
            }

            val waitMs = remainingMs(deadlineNs).coerceAtLeast(1L)
            val finished = p.waitFor(waitMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                killProcessAndGroup(p, verifiedPgrp)
                closeProcessPipes(p)
                waitProcessQuietly(p, 2000L)
                joinThreadQuietly(tIn, 500L)
                joinThreadQuietly(tOut, 500L)
                joinThreadQuietly(tErr, 500L)
                alreadyCleanedUp = true
                val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()
                return ProotAttempt(
                    result = Result(
                        ok = false,
                        code = CODE_TIMEOUT,
                        message = "本地模型执行超时（${timeoutSec}s）",
                        diag = Diagnostic(
                            backendUsed = "proot",
                            exitCode = -1,
                            stderr = stderrStr,
                            elapsedMs = System.currentTimeMillis() - startedAt,
                        ),
                    ),
                    preLaunchFailure = false,
                )
            }
            normalExit = true

            joinThreadQuietly(tIn, 2000L)
            joinThreadQuietly(tOut, 2000L)
            joinThreadQuietly(tErr, 2000L)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()

            val result = interpretOutcome(
                backend = "proot",
                provider = provider,
                exitCode = exitCode,
                stdout = stdoutStr,
                stderr = stderrStr,
                stdoutState = stdoutState,
                stderrState = stderrState,
                stdinState = if (provider == PROVIDER_CODEX) stdinState else null,
                codexOutFile = if (provider == PROVIDER_CODEX) outHostFile else null,
                prootDiag = "",
                startedAt = startedAt,
            )

            val isPreLaunch = exitCode != 0 &&
                result.code != CODE_AUTH_REQUIRED &&
                result.code != CODE_QUOTA_EXCEEDED &&
                stdoutStr.isEmpty() &&
                !outHostFile.exists() &&
                isProotPreLaunchError(exitCode, stderrStr)

            return ProotAttempt(result = result, preLaunchFailure = isPreLaunch)
        } catch (t: Throwable) {
            return ProotAttempt(
                result = Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "proot 执行异常: ${t.message ?: t.javaClass.simpleName}",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        exitCode = -1,
                        stderr = t.toString(),
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                ),
                preLaunchFailure = false,
            )
        } finally {
            runUninterruptibly {
                val p = proc
                if (p != null) {
                    if (!alreadyCleanedUp && (!normalExit || p.isAlive)) {
                        killProcessAndGroup(p, verifiedPgrp)
                    }
                    closeProcessPipes(p)
                    if (!alreadyCleanedUp) {
                        waitProcessQuietly(p, 2000L)
                    }
                }
                if (!alreadyCleanedUp) {
                    joinThreadQuietly(tIn, 500L)
                    joinThreadQuietly(tOut, 500L)
                    joinThreadQuietly(tErr, 500L)
                }
                guestReqDir?.let { deleteRecursivelyNoFollow(it) }
            }
        }
    }

    private fun runViaSuChroot(
        rtDir: File,
        rootfs: File,
        provider: String,
        prompt: String,
        model: String,
        timeoutSec: Int,
        deadlineNs: Long,
        prootDiag: String,
        startedAt: Long,
    ): Result {
        val initialRemMs = remainingMs(deadlineNs)
        if (initialRemMs <= 0L) {
            return Result(
                ok = false,
                code = CODE_TIMEOUT,
                message = "本地模型执行超时（${timeoutSec}s，su chroot）",
                diag = Diagnostic(
                    backendUsed = "su-chroot",
                    exitCode = -1,
                    prootDiag = prootDiag,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        var hostReqDir: File? = null
        var guestReqDir: File? = null
        var proc: Process? = null
        var tOut: Thread? = null
        var tErr: Thread? = null
        val remotePid = AtomicInteger(0)
        var remoteReaped = false
        var normalExit = false
        var alreadyCleanedUp = false

        try {
            val hostIoBase = File(rtDir, HOST_IO_DIR_NAME)
            val guestIoBase = File(rootfs, GUEST_IO_DIR_NAME)
            val hDir = createControlledSubDir(hostIoBase, "su")
            hostReqDir = hDir
            val gDir = createControlledSubDir(guestIoBase, "su")
            guestReqDir = gDir

            val inHostFile: File?
            val resultHostFile: File?
            val guestOutHostFile: File?
            val outGuestPath: String

            if (provider == PROVIDER_CODEX) {
                val inFile = File(hDir, "in-${randomHex(16)}.txt")
                writeNewFileNoFollow(inFile, prompt.toByteArray(Charsets.UTF_8))
                inHostFile = inFile

                val resFile = File(hDir, "out-${randomHex(16)}.txt")
                createEmptyFileNoFollow(resFile)
                resultHostFile = resFile

                val guestOutName = "out-${randomHex(16)}.txt"
                outGuestPath = "/$GUEST_IO_DIR_NAME/${gDir.name}/$guestOutName"
                guestOutHostFile = File(gDir, guestOutName)
            } else {
                inHostFile = null
                resultHostFile = null
                guestOutHostFile = null
                outGuestPath = ""
            }

            val guestArgs = buildGuestArgs(provider, prompt, model, outGuestPath)
            val guestCmd = guestArgs.joinToString(" ") { sq(it) }
            val rootfsQ = sq(rootfs.absolutePath)
            val remSec = ((remainingMs(deadlineNs).coerceAtLeast(1L) + 999L) / 1000L)
            val guardSec = (remSec + 2L).coerceAtLeast(3L)

            val innerScript = buildString {
                append("mkdir -p ").append(rootfsQ).append("/proc ").append(rootfsQ).append("/dev ")
                    .append(rootfsQ).append("/tmp ").append(rootfsQ).append("/root; ")
                append("if [ ! -e ").append(rootfsQ).append("/proc/self ]; then ")
                    .append("mount -t proc proc ").append(rootfsQ).append("/proc 2>/dev/null || ")
                    .append("mount --bind /proc ").append(rootfsQ).append("/proc 2>/dev/null || true; fi; ")
                append("if [ ! -e ").append(rootfsQ).append("/dev/urandom ]; then ")
                    .append("mount --bind /dev ").append(rootfsQ).append("/dev 2>/dev/null || true; fi; ")
                if (inHostFile != null) {
                    val inQ = sq(inHostFile.absolutePath)
                    append("if [ -L ").append(inQ).append(" ] || [ ! -f ").append(inQ).append(" ]; then ")
                        .append("echo ").append(SYMLINK_REJECT_MARKER).append(" >&2; exit 125; fi; ")
                }
                append("HOME=/root SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt TMPDIR=/tmp chroot ")
                    .append(rootfsQ).append(' ').append(guestCmd)
                if (inHostFile != null) {
                    append(" < ").append(sq(inHostFile.absolutePath))
                }
                append("; RC=\$?; ")
                if (provider == PROVIDER_CODEX && guestOutHostFile != null && resultHostFile != null) {
                    val guestBaseQ = sq(guestIoBase.absolutePath)
                    val guestDirQ = sq(gDir.absolutePath)
                    val guestOutQ = sq(guestOutHostFile.absolutePath)
                    val resOutQ = sq(resultHostFile.absolutePath)
                    val copyLimit = MAX_STDOUT_BYTES + 1
                    // 严禁对客体可写路径做 root chown/chmod：防符号链接校验后有界复制到宿主受控 0600 文件
                    append("if [ -L ").append(guestBaseQ).append(" ] || [ -L ").append(guestDirQ)
                        .append(" ] || [ -L ").append(guestOutQ).append(" ] || [ -L ").append(resOutQ)
                        .append(" ]; then echo ").append(SYMLINK_REJECT_MARKER).append(" >&2; RC=125; ")
                        .append("elif [ -f ").append(guestOutQ).append(" ] && [ -f ").append(resOutQ).append(" ]; then ")
                        .append("if ! head -c ").append(copyLimit).append(" < ").append(guestOutQ)
                        .append(" > ").append(resOutQ).append("; then RC=125; fi; ")
                        .append("fi; ")
                    append("rm -f ").append(guestOutQ).append(" 2>/dev/null || true; ")
                }
                append("exit \$RC")
            }

            val remoteInner = "echo ${PID_MARKER}\$\$ >&2; exec timeout -s KILL $guardSec sh -c ${sq(innerScript)}"
            val remoteScript = if (File(SETSID_BIN).canExecute()) {
                "exec $SETSID_BIN -w sh -c ${sq(remoteInner)}"
            } else {
                remoteInner
            }

            val p = ProcessBuilder("su", "-c", remoteScript).start()
            proc = p
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val stdoutState = StreamDrainState()
            val stderrState = StreamDrainState()

            val outThread = Thread(
                { drainStream(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES, stdoutState) },
                "local-cli-su-out",
            ).apply {
                isDaemon = true
                start()
            }
            tOut = outThread

            val errThread = Thread(
                { drainSuStderr(p.errorStream, stderrBuf, MAX_STDERR_BYTES, remotePid, stderrState) },
                "local-cli-su-err",
            ).apply {
                isDaemon = true
                start()
            }
            tErr = errThread

            val waitMs = remainingMs(deadlineNs).coerceAtLeast(1L)
            val finished = p.waitFor(waitMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                val rpid = remotePid.get()
                if (rpid > 0) {
                    reapRemotePid(rpid)
                    remoteReaped = true
                }
                killProcessAndGroup(p, -1)
                closeProcessPipes(p)
                waitProcessQuietly(p, 2000L)
                joinThreadQuietly(tOut, 500L)
                joinThreadQuietly(tErr, 500L)
                if (!remoteReaped) {
                    val latePid = remotePid.get()
                    if (latePid > 0) {
                        reapRemotePid(latePid)
                        remoteReaped = true
                    }
                }
                alreadyCleanedUp = true
                return Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "本地模型执行超时（${timeoutSec}s，su chroot）",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        exitCode = -1,
                        stderr = stderrBuf.toString(Charsets.UTF_8.name()).trim(),
                        prootDiag = prootDiag,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            normalExit = true

            joinThreadQuietly(tOut, 2000L)
            joinThreadQuietly(tErr, 2000L)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()

            if (stderrStr.contains(SYMLINK_REJECT_MARKER)) {
                return Result(
                    ok = false,
                    code = CODE_BAD_OUTPUT,
                    message = "su chroot 检测到非法符号链接，已拒绝读取输出",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        exitCode = exitCode,
                        stderr = stderrStr,
                        prootDiag = prootDiag,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }

            return interpretOutcome(
                backend = "su-chroot",
                provider = provider,
                exitCode = exitCode,
                stdout = stdoutStr,
                stderr = stderrStr,
                stdoutState = stdoutState,
                stderrState = stderrState,
                stdinState = null,
                codexOutFile = if (provider == PROVIDER_CODEX) resultHostFile else null,
                prootDiag = prootDiag,
                startedAt = startedAt,
            )
        } catch (t: Throwable) {
            return Result(
                ok = false,
                code = CODE_UNKNOWN,
                message = "su chroot 执行失败: ${t.message ?: t.javaClass.simpleName}",
                diag = Diagnostic(
                    backendUsed = "su-chroot",
                    exitCode = -1,
                    stderr = t.toString(),
                    prootDiag = prootDiag,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        } finally {
            runUninterruptibly {
                val p = proc
                val needReap = !alreadyCleanedUp && (!normalExit || (p?.isAlive == true))
                if (needReap && !remoteReaped) {
                    val rpid = remotePid.get()
                    if (rpid > 0) {
                        reapRemotePid(rpid)
                        remoteReaped = true
                    }
                }
                if (p != null) {
                    if (needReap) {
                        killProcessAndGroup(p, -1)
                    }
                    closeProcessPipes(p)
                    if (!alreadyCleanedUp) {
                        waitProcessQuietly(p, 2000L)
                    }
                }
                if (!alreadyCleanedUp) {
                    joinThreadQuietly(tOut, 500L)
                    joinThreadQuietly(tErr, 500L)
                }
                if (needReap && !remoteReaped) {
                    val rpid = remotePid.get()
                    if (rpid > 0) {
                        reapRemotePid(rpid)
                        remoteReaped = true
                    }
                }
                hostReqDir?.let { deleteRecursivelyNoFollow(it) }
                guestReqDir?.let { deleteRecursivelyNoFollow(it) }
            }
        }
    }

    private fun interpretOutcome(
        backend: String,
        provider: String,
        exitCode: Int,
        stdout: String,
        stderr: String,
        stdoutState: StreamDrainState,
        stderrState: StreamDrainState,
        stdinState: StdinWriteState?,
        codexOutFile: File?,
        prootDiag: String,
        startedAt: Long,
    ): Result {
        val elapsed = System.currentTimeMillis() - startedAt
        val streamNotes = buildList {
            if (stdinState != null) {
                stdinState.ioError?.let { add("stdin 写入异常: ${it.message ?: it.javaClass.simpleName}") }
                if (!stdinState.completed && stdinState.ioError == null) add("stdin 写入未完成")
            }
            stdoutState.ioError?.let { add("stdout 读取异常: ${it.message ?: it.javaClass.simpleName}") }
            if (!stdoutState.eofReached && stdoutState.ioError == null) add("stdout 未读完")
            stderrState.ioError?.let { add("stderr 读取异常: ${it.message ?: it.javaClass.simpleName}") }
            if (!stderrState.eofReached && stderrState.ioError == null) add("stderr 未读完")
        }
        val diagStderr = if (streamNotes.isEmpty()) {
            stderr
        } else {
            val noteLine = "[io] " + streamNotes.joinToString("; ")
            if (stderr.isBlank()) noteLine else "$stderr\n$noteLine"
        }

        val diag = Diagnostic(
            backendUsed = backend,
            exitCode = exitCode,
            stderr = diagStderr,
            prootDiag = prootDiag,
            elapsedMs = elapsed,
        )

        if (exitCode != 0) {
            val combined = if (stderr.isNotBlank()) stderr else stdout.trim()
            val code = classifyError(combined)
            val detail = combined.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
                .takeLast(4)
                .joinToString(" | ")
                .take(400)
            val suffix = if (streamNotes.isNotEmpty() && detail.isEmpty()) {
                streamNotes.joinToString(" | ").take(400)
            } else {
                detail
            }
            val msg = if (suffix.isNotEmpty()) {
                "$provider 退出码 $exitCode ($backend): $suffix"
            } else {
                "$provider 退出码 $exitCode ($backend)"
            }
            return Result(ok = false, code = code, message = msg, diag = diag)
        }

        // exitCode == 0 时，stdin 未完整交付或流读取未完/异常必须明确报错，不得静默放过
        if (stdinState != null && (!stdinState.completed || stdinState.ioError != null)) {
            val reason = stdinState.ioError?.let { it.message ?: it.javaClass.simpleName } ?: "写入线程未完成"
            return Result(
                ok = false,
                code = CODE_UNKNOWN,
                message = "$provider stdin 未完整交付 ($backend): $reason",
                diag = diag,
            )
        }
        if (stdoutState.ioError != null || !stdoutState.eofReached) {
            val reason = stdoutState.ioError?.let { it.message ?: it.javaClass.simpleName } ?: "未读到 EOF"
            return Result(
                ok = false,
                code = CODE_BAD_OUTPUT,
                message = "$provider stdout 读取不完整 ($backend): $reason",
                diag = diag,
            )
        }
        if (stderrState.ioError != null || !stderrState.eofReached) {
            val reason = stderrState.ioError?.let { it.message ?: it.javaClass.simpleName } ?: "未读到 EOF"
            return Result(
                ok = false,
                code = CODE_BAD_OUTPUT,
                message = "$provider stderr 读取不完整 ($backend): $reason",
                diag = diag,
            )
        }

        val text = when (provider) {
            PROVIDER_CODEX -> {
                val f = codexOutFile
                if (f == null) {
                    ""
                } else {
                    val readRes = readRegularFileBounded(f, MAX_STDOUT_BYTES)
                    when {
                        readRes.exceeded -> {
                            return Result(
                                ok = false,
                                code = CODE_BAD_OUTPUT,
                                message = "$provider 输出超过上限 (${MAX_STDOUT_BYTES} bytes) ($backend)",
                                diag = diag,
                            )
                        }
                        readRes.error.isNotEmpty() -> {
                            return Result(
                                ok = false,
                                code = CODE_BAD_OUTPUT,
                                message = "$provider 输出文件异常 ($backend): ${readRes.error}",
                                diag = diag,
                            )
                        }
                        readRes.missing -> ""
                        else -> readRes.text.trim()
                    }
                }
            }
            PROVIDER_AGY -> {
                if (stdoutState.truncated) {
                    return Result(
                        ok = false,
                        code = CODE_BAD_OUTPUT,
                        message = "$provider stdout 超过上限 (${MAX_STDOUT_BYTES} bytes) ($backend)",
                        diag = diag,
                    )
                }
                stdout.trim()
            }
            else -> ""
        }

        if (text.isEmpty()) {
            return Result(
                ok = false,
                code = CODE_EMPTY,
                message = "$provider 返回空输出 ($backend)",
                diag = diag,
            )
        }

        return Result(ok = true, text = text, diag = diag)
    }

    internal fun classifyError(errText: String): String {
        val lower = errText.lowercase()
        val authHints = listOf(
            "401",
            "unauthorized",
            "unauthenticated",
            "not logged in",
            "login required",
            "please log in",
            "sign in",
            "authentication",
            "invalid_api_key",
            "invalid api key",
            "auth.json",
            "token expired",
            "refresh_token",
            "refresh token",
            "missing credentials",
            "no credentials",
            "login_required",
        )
        if (authHints.any { lower.contains(it) }) {
            return CODE_AUTH_REQUIRED
        }

        val quotaHints = listOf(
            "429",
            "quota",
            "rate limit",
            "rate_limit",
            "insufficient_quota",
            "usage limit",
            "usage_limit",
            "limit exceeded",
            "too many requests",
            "billing",
            "exhausted",
            "capacity",
        )
        if (quotaHints.any { lower.contains(it) }) {
            return CODE_QUOTA_EXCEEDED
        }

        return CODE_UNKNOWN
    }

    private fun isProotPreLaunchError(exitCode: Int, stderr: String): Boolean {
        val lower = stderr.lowercase()
        val preLaunchMarkers = listOf(
            "proot error:",
            "proot_loader",
            "libproot",
            "libtalloc",
            "cannot link executable",
            "cannot locate symbol",
            "ptrace(",
            "ptrace_traceme",
            "setsid:",
        )
        if (preLaunchMarkers.any { lower.contains(it) }) {
            return true
        }
        if ((exitCode == 126 || exitCode == 127) &&
            (lower.contains("proot") || lower.contains("loader") || lower.contains("permission denied"))
        ) {
            return true
        }
        return false
    }

    private fun drainStream(
        input: InputStream,
        out: ByteArrayOutputStream,
        maxBytes: Int,
        state: StreamDrainState,
    ) {
        try {
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) {
                    state.eofReached = true
                    break
                }
                if (n == 0) continue
                if (total < maxBytes) {
                    val toWrite = minOf(n, maxBytes - total)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                    if (toWrite < n) {
                        state.truncated = true
                    }
                } else {
                    state.truncated = true
                }
            }
        } catch (t: Throwable) {
            state.ioError = t
        }
    }

    /**
     * su 路径 stderr 按固定块有界读取（禁止 forEachLine 整行缓冲），同时解析首行 ANDBNA_PID:<pid>。
     */
    private fun drainSuStderr(
        input: InputStream,
        out: ByteArrayOutputStream,
        maxBytes: Int,
        remotePid: AtomicInteger,
        state: StreamDrainState,
    ) {
        try {
            val buf = ByteArray(4096)
            val headerCap = 128
            val headerBuf = ByteArrayOutputStream(headerCap)
            var headerDone = false
            var total = 0

            fun appendStderr(data: ByteArray, offset: Int, len: Int) {
                if (len <= 0) return
                if (total < maxBytes) {
                    val toWrite = minOf(len, maxBytes - total)
                    out.write(data, offset, toWrite)
                    total += toWrite
                    if (toWrite < len) {
                        state.truncated = true
                    }
                } else {
                    state.truncated = true
                }
            }

            while (true) {
                val n = input.read(buf)
                if (n < 0) {
                    state.eofReached = true
                    break
                }
                if (n == 0) continue

                if (!headerDone) {
                    var nlIdx = -1
                    for (i in 0 until n) {
                        if (buf[i] == '\n'.code.toByte()) {
                            nlIdx = i
                            break
                        }
                    }
                    if (nlIdx >= 0) {
                        val toHeader = minOf(nlIdx, headerCap - headerBuf.size())
                        if (toHeader > 0) {
                            headerBuf.write(buf, 0, toHeader)
                        }
                        headerDone = true
                        val line = headerBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                        if (nlIdx <= headerCap && line.startsWith(PID_MARKER)) {
                            remotePid.set(line.removePrefix(PID_MARKER).trim().toIntOrNull() ?: 0)
                        } else {
                            val hb = headerBuf.toByteArray()
                            appendStderr(hb, 0, hb.size)
                            if (nlIdx > toHeader) {
                                appendStderr(buf, toHeader, nlIdx - toHeader)
                            }
                            appendStderr(byteArrayOf('\n'.code.toByte()), 0, 1)
                        }
                        val restStart = nlIdx + 1
                        if (restStart < n) {
                            appendStderr(buf, restStart, n - restStart)
                        }
                    } else {
                        val remainingCap = headerCap - headerBuf.size()
                        if (n <= remainingCap) {
                            headerBuf.write(buf, 0, n)
                        } else {
                            headerDone = true
                            val hb = headerBuf.toByteArray()
                            appendStderr(hb, 0, hb.size)
                            appendStderr(buf, 0, n)
                        }
                    }
                } else {
                    appendStderr(buf, 0, n)
                }
            }

            if (!headerDone && headerBuf.size() > 0) {
                val line = headerBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                if (line.startsWith(PID_MARKER)) {
                    remotePid.set(line.removePrefix(PID_MARKER).trim().toIntOrNull() ?: 0)
                } else {
                    val hb = headerBuf.toByteArray()
                    appendStderr(hb, 0, hb.size)
                }
            }
        } catch (t: Throwable) {
            state.ioError = t
        }
    }

    private fun readRegularFileBounded(file: File, maxBytes: Int): BoundedFileRead {
        val fd = try {
            Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        } catch (e: ErrnoException) {
            return when (e.errno) {
                OsConstants.ENOENT -> BoundedFileRead(missing = true)
                OsConstants.ELOOP -> BoundedFileRead(error = "输出文件为符号链接，已拒绝读取")
                else -> BoundedFileRead(error = "打开输出文件失败: ${e.message ?: e.errno}")
            }
        } catch (t: Throwable) {
            return BoundedFileRead(error = "打开输出文件异常: ${t.message ?: t.javaClass.simpleName}")
        }

        var closeFdManually = true
        try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode)) {
                return BoundedFileRead(error = "输出目标不是普通文件")
            }
            if (st.st_size > maxBytes.toLong()) {
                return BoundedFileRead(exceeded = true)
            }
            val out = ByteArrayOutputStream(minOf(st.st_size.toInt().coerceAtLeast(0), maxBytes))
            val buf = ByteArray(4096)
            var total = 0
            closeFdManually = false
            FileInputStream(fd).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    if (total + n > maxBytes) {
                        return BoundedFileRead(exceeded = true)
                    }
                    out.write(buf, 0, n)
                    total += n
                }
            }
            return BoundedFileRead(text = out.toString(Charsets.UTF_8.name()))
        } catch (t: Throwable) {
            return BoundedFileRead(error = "读取输出文件失败: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            if (closeFdManually) {
                runCatching { Os.close(fd) }
            }
        }
    }

    private fun ensureControlledBaseDir(dir: File) {
        val path = dir.absolutePath
        val appUid = android.os.Process.myUid()
        try {
            Os.mkdir(path, MODE_DIR_0700)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EEXIST) throw e
        }
        val st = Os.lstat(path)
        if (!OsConstants.S_ISDIR(st.st_mode)) {
            throw IOException("受控目录异常（非普通目录或为符号链接）: $path")
        }
        if (st.st_uid != appUid) {
            throw IOException("受控目录属主异常: $path (uid=${st.st_uid}, expected=$appUid)")
        }
        Os.chmod(path, MODE_DIR_0700)
    }

    private fun createControlledSubDir(baseDir: File, prefix: String): File {
        ensureControlledBaseDir(baseDir)
        val sub = File(baseDir, "$prefix-${randomHex(16)}")
        Os.mkdir(sub.absolutePath, MODE_DIR_0700)
        val st = Os.lstat(sub.absolutePath)
        if (!OsConstants.S_ISDIR(st.st_mode) || st.st_uid != android.os.Process.myUid()) {
            throw IOException("受控子目录校验失败: ${sub.absolutePath}")
        }
        return sub
    }

    private fun writeNewFileNoFollow(file: File, bytes: ByteArray) {
        val fd = Os.open(
            file.absolutePath,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            MODE_FILE_0600,
        )
        var closeFdManually = true
        try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode)) {
                throw IOException("临时输入目标不是普通文件: ${file.absolutePath}")
            }
            closeFdManually = false
            FileOutputStream(fd).use { fos ->
                fos.write(bytes)
                fos.flush()
            }
        } finally {
            if (closeFdManually) {
                runCatching { Os.close(fd) }
            }
        }
    }

    private fun createEmptyFileNoFollow(file: File) {
        val fd = Os.open(
            file.absolutePath,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            MODE_FILE_0600,
        )
        try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode)) {
                throw IOException("临时输出目标不是普通文件: ${file.absolutePath}")
            }
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    private fun deleteRecursivelyNoFollow(target: File) {
        val path = target.absolutePath
        val st = try {
            Os.lstat(path)
        } catch (_: Throwable) {
            return
        }
        if (OsConstants.S_ISDIR(st.st_mode)) {
            val children = runCatching { target.listFiles() }.getOrNull()
            if (children != null) {
                for (c in children) {
                    deleteRecursivelyNoFollow(c)
                }
            }
            runCatching { Os.remove(path) }
        } else {
            runCatching { Os.remove(path) }
        }
    }

    private fun randomHex(byteLen: Int): String {
        val bytes = ByteArray(byteLen)
        secureRandom.nextBytes(bytes)
        val hex = CharArray(byteLen * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    private fun remainingMs(deadlineNs: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())

    private fun extractPid(p: Process): Int {
        runCatching {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            return f.getInt(p)
        }
        val m = Regex("pid=(\\d+)").find(p.toString())
        return m?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    private fun readPgrp(pid: Int): Int {
        val path = if (pid <= 0) "/proc/self/stat" else "/proc/$pid/stat"
        return runCatching {
            val stat = File(path).readText(Charsets.UTF_8)
            val rparen = stat.lastIndexOf(')')
            if (rparen < 0 || rparen + 2 >= stat.length) return -1
            val fields = stat.substring(rparen + 2).trim().split(' ')
            // fields[0]=state, fields[1]=ppid, fields[2]=pgrp
            fields.getOrNull(2)?.toIntOrNull() ?: -1
        }.getOrDefault(-1)
    }

    private fun readDirectChildren(pid: Int): List<Int> {
        if (pid <= 0) return emptyList()
        return runCatching {
            val taskDir = File("/proc/$pid/task")
            val result = LinkedHashSet<Int>()
            taskDir.listFiles()?.forEach { tidDir ->
                val childrenFile = File(tidDir, "children")
                if (childrenFile.isFile) {
                    childrenFile.readText(Charsets.UTF_8)
                        .trim()
                        .split(Regex("\\s+"))
                        .mapNotNull { it.toIntOrNull() }
                        .filter { it > 1 }
                        .forEach { result.add(it) }
                }
            }
            result.toList()
        }.getOrDefault(emptyList())
    }

    private fun collectDescendants(rootPid: Int, maxDepth: Int = 4, maxNodes: Int = 128): List<Int> {
        if (rootPid <= 1) return emptyList()
        val visited = LinkedHashSet<Int>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.add(rootPid to 0)
        while (queue.isNotEmpty() && visited.size < maxNodes) {
            val (cur, depth) = queue.removeFirst()
            if (depth >= maxDepth) continue
            for (c in readDirectChildren(cur)) {
                if (c > 1 && c != rootPid && visited.add(c)) {
                    queue.add(c to (depth + 1))
                    if (visited.size >= maxNodes) break
                }
            }
        }
        return visited.toList()
    }

    internal fun probeIsolatedPgrp(p: Process): Int {
        val pid = extractPid(p)
        if (pid <= 1) return -1
        val ownPgrp = readPgrp(0)
        val myPid = android.os.Process.myPid()
        val pg = readPgrp(pid)
        if (pg > 1 && pg != ownPgrp && pg != myPid) return pg
        // setsid -w 本身可能仍留在父进程组，其子进程才是新会话/新进程组首领
        for (c in readDirectChildren(pid)) {
            val cpg = readPgrp(c)
            if (cpg > 1 && cpg != ownPgrp && cpg != myPid) return cpg
        }
        return -1
    }

    internal fun killProcessAndGroup(p: Process, verifiedPgrp: Int) {
        val pid = extractPid(p)
        val ownPgrp = readPgrp(0)
        val myPid = android.os.Process.myPid()

        val pgrps = LinkedHashSet<Int>()
        val descendantPids = LinkedHashSet<Int>()

        if (pid > 1) {
            // 先查子进程树与各自 PGID，再发信号，避免先杀父进程导致子进程过继到 PID 1
            for (c in collectDescendants(pid)) {
                descendantPids.add(c)
                val cpg = readPgrp(c)
                if (cpg > 1 && cpg != ownPgrp && cpg != myPid) {
                    pgrps.add(cpg)
                }
            }
            val curPgrp = readPgrp(pid)
            if (curPgrp > 1 && curPgrp != ownPgrp && curPgrp != myPid) {
                pgrps.add(curPgrp)
            }
        }
        if (verifiedPgrp > 1 && verifiedPgrp != ownPgrp && verifiedPgrp != myPid) {
            pgrps.add(verifiedPgrp)
        }

        for (pg in pgrps) {
            runCatching { Os.kill(-pg, OsConstants.SIGKILL) }
        }
        for (c in descendantPids) {
            if (c != myPid) {
                runCatching { Os.kill(c, OsConstants.SIGKILL) }
            }
        }
        if (pid > 1 && pid != myPid) {
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        runCatching { p.destroyForcibly() }
    }

    private fun reapRemotePid(pid: Int) {
        if (pid <= 1) return
        // 先递归查子进程树与各自 PGID，再按 -pgid 与逐 PID 清理，避免先杀父进程丢失子进程
        val cmd = buildString {
            append("P=").append(pid).append("; ")
            append("ALL=\"\"; PGRPS=\"\"; ")
            append("collect() { ")
            append("for c in \$(pgrep -P \"\$1\" 2>/dev/null); do ")
            append("case \" \$ALL \" in *\" \$c \"*) ;; *) ALL=\"\$ALL \$c\"; collect \"\$c\";; esac; ")
            append("done; ")
            append("}; ")
            append("collect \"\$P\"; ")
            append("SELF_PG=\$(sed 's/.*) //' /proc/\$\$/stat 2>/dev/null | awk '{print \$3}'); ")
            append("for t in \$P \$ALL; do ")
            append("pg=\$(sed 's/.*) //' \"/proc/\$t/stat\" 2>/dev/null | awk '{print \$3}'); ")
            append("if [ -n \"\$pg\" ] && [ \"\$pg\" -gt 1 ] 2>/dev/null && [ \"\$pg\" != \"\$SELF_PG\" ]; then ")
            append("case \" \$PGRPS \" in *\" \$pg \"*) ;; *) PGRPS=\"\$PGRPS \$pg\";; esac; ")
            append("fi; ")
            append("done; ")
            append("for pg in \$PGRPS; do kill -9 -- \"-\$pg\" 2>/dev/null; done; ")
            append("for t in \$ALL \$P; do kill -9 \"\$t\" 2>/dev/null; done")
        }
        var reapProc: Process? = null
        try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            reapProc = p
            runCatching { p.outputStream.close() }
            p.waitFor(5, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        } finally {
            reapProc?.let { p ->
                if (p.isAlive) {
                    runCatching { p.destroyForcibly() }
                }
                closeProcessPipes(p)
                waitProcessQuietly(p, 1000L)
            }
        }
    }

    internal fun closeProcessPipes(p: Process) {
        runCatching { p.outputStream.close() }
        runCatching { p.inputStream.close() }
        runCatching { p.errorStream.close() }
    }

    internal fun waitProcessQuietly(p: Process, timeoutMs: Long) {
        runCatching { p.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    internal fun joinThreadQuietly(t: Thread?, timeoutMs: Long) {
        if (t == null) return
        runCatching { t.join(timeoutMs) }
    }

    internal fun runUninterruptibly(block: () -> Unit) {
        val wasInterrupted = Thread.interrupted()
        try {
            block()
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    // ───────────────────────────── 5 小时窗口额度检查与缓存 ─────────────────────────────

    /**
     * 调用本地 CLI 前检查 5 小时窗口已用比例（仅在 quotaLimitPercent > 0 时调用）。
     * - 命中 5 分钟内存缓存时直接复用，不重复拉起子进程；
     * - used >= limitPercent 返回 QUOTA_EXCEEDED，不再调用 CLI；
     * - 查询本身失败（网络/超时/解析失败）一律 fail-open 放行并记日志。
     */
    private fun checkQuotaBeforeInvoke(
        ctx: Context,
        provider: String,
        limitPercent: Int,
        deadlineNs: Long,
        startedAt: Long,
    ): Result? {
        val nowNs = System.nanoTime()
        val (cached, observedVersion) = synchronized(quotaCacheLock) {
            val ver = quotaAccountVersions[provider] ?: 0L
            val entry = quotaCache[provider]?.takeIf {
                it.accountVersion == ver && nowNs - it.fetchedAtNs < QUOTA_CACHE_TTL_NS
            }
            entry to ver
        }
        val fromCache: Boolean
        val usedPercent: Double
        if (cached != null) {
            fromCache = true
            usedPercent = cached.usedPercent
        } else {
            fromCache = false
            val remMs = remainingMs(deadlineNs)
            val totalQuotaBudgetMs = computeQuotaBudgetMs(remMs)
            if (totalQuotaBudgetMs <= 0L) {
                Log.w(
                    TAG,
                    "5 小时额度查询跳过（剩余预算 ${remMs}ms 优先预留给正式调用），按 fail-open 放行: provider=$provider",
                )
                return null
            }
            val cleanupReserveMs = minOf(QUOTA_CLEANUP_RESERVE_MAX_MS, totalQuotaBudgetMs / 3L)
            val queryStartNs = System.nanoTime()
            val totalQuotaDeadlineNs = queryStartNs + TimeUnit.MILLISECONDS.toNanos(totalQuotaBudgetMs)
            val workDeadlineNs = totalQuotaDeadlineNs - TimeUnit.MILLISECONDS.toNanos(cleanupReserveMs)
            val queried = try {
                when (provider) {
                    PROVIDER_CODEX -> queryCodexQuotaUsedPercent(ctx, workDeadlineNs, totalQuotaDeadlineNs)
                    PROVIDER_AGY -> queryAgyQuotaUsedPercent(ctx, workDeadlineNs, totalQuotaDeadlineNs)
                    else -> null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "5 小时额度查询异常，按 fail-open 放行: provider=$provider, err=${t.javaClass.simpleName}")
                null
            }
            if (queried == null) {
                Log.w(TAG, "5 小时额度查询失败，按 fail-open 放行: provider=$provider")
                return null
            }
            usedPercent = queried
            var versionChanged = false
            synchronized(quotaCacheLock) {
                val currentVer = quotaAccountVersions[provider] ?: 0L
                if (currentVer == observedVersion) {
                    quotaCache[provider] = QuotaCacheEntry(
                        usedPercent = usedPercent,
                        fetchedAtNs = System.nanoTime(),
                        accountVersion = currentVer,
                    )
                } else {
                    versionChanged = true
                }
            }
            if (versionChanged) {
                Log.w(
                    TAG,
                    "5 小时额度查询期间账号已变更（v$observedVersion），丢弃旧结果不回填缓存并按 fail-open 放行: provider=$provider",
                )
                return null
            }
        }

        val usedText = formatQuotaPercent(usedPercent)
        Log.i(TAG, "5 小时额度检查: provider=$provider, used=${usedText}%, limit=${limitPercent}%, cached=$fromCache")
        if (usedPercent >= limitPercent.toDouble()) {
            return Result(
                ok = false,
                code = CODE_QUOTA_EXCEEDED,
                message = "本地 CLI 5 小时窗口已用 ${usedText}%，已达到上限 ${limitPercent}%",
                diag = Diagnostic(
                    backendUsed = "quota-check",
                    exitCode = 0,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }
        return null
    }

    private fun queryCodexQuotaUsedPercent(
        ctx: Context,
        workDeadlineNs: Long,
        totalDeadlineNs: Long,
    ): Double? {
        if (remainingMs(workDeadlineNs) <= 0L) {
            Log.w(TAG, "codex 额度查询预算已耗尽，按 fail-open 放行")
            return null
        }
        val pb = createProotProcessBuilder(ctx, listOf("/opt/codex", "app-server", "--stdio"))
            ?: run {
                Log.w(TAG, "codex 额度查询失败：缺少 proot 原生库")
                return null
            }

        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        try {
            if (remainingMs(workDeadlineNs) <= 0L) {
                Log.w(TAG, "codex 额度查询启动前超时")
                return null
            }
            val p = pb.start()
            proc = p
            verifiedPgrp = probeIsolatedPgrp(p)

            val stderrBuf = ByteArrayOutputStream()
            val stderrState = StreamDrainState()
            tErr = Thread(
                { drainStream(p.errorStream, stderrBuf, MAX_STDERR_BYTES, stderrState) },
                "codex-quota-err",
            ).apply {
                isDaemon = true
                start()
            }

            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            val initFuture = CompletableFuture<JSONObject?>()
            val rateFuture = CompletableFuture<JSONObject?>()

            tOut = Thread({
                try {
                    val buf = ByteArray(8192)
                    val lineBuf = ByteArrayOutputStream(256)
                    var pos = 0
                    var limit = 0
                    while (true) {
                        if (pos >= limit) {
                            val n = p.inputStream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            pos = 0
                            limit = n
                        }
                        var nlIdx = -1
                        for (i in pos until limit) {
                            if (buf[i] == '\n'.code.toByte()) {
                                nlIdx = i
                                break
                            }
                        }
                        if (nlIdx >= 0) {
                            val pieceLen = nlIdx - pos
                            if (lineBuf.size() + pieceLen > MAX_QUOTA_JSONL_FRAME_BYTES) {
                                break
                            }
                            if (pieceLen > 0) lineBuf.write(buf, pos, pieceLen)
                            pos = nlIdx + 1
                            val line = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r').trim()
                            lineBuf.reset()
                            if (!line.startsWith("{")) continue
                            val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            if (obj.has("method") && !obj.isNull("method")) continue
                            val id = when (val rawId = obj.opt("id")) {
                                is Int -> rawId
                                is Long -> if (rawId in Int.MIN_VALUE..Int.MAX_VALUE) rawId.toInt() else null
                                else -> null
                            } ?: continue
                            if (id == 1 && !initFuture.isDone) {
                                initFuture.complete(obj)
                            } else if (id == 2 && !rateFuture.isDone) {
                                rateFuture.complete(obj)
                                break
                            }
                        } else {
                            val pieceLen = limit - pos
                            if (lineBuf.size() + pieceLen > MAX_QUOTA_JSONL_FRAME_BYTES) {
                                break
                            }
                            lineBuf.write(buf, pos, pieceLen)
                            pos = limit
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    initFuture.complete(null)
                    rateFuture.complete(null)
                }
            }, "codex-quota-out").apply {
                isDaemon = true
                start()
            }

            if (remainingMs(workDeadlineNs) <= 0L) {
                Log.w(TAG, "codex 额度查询 initialize 前超时")
                return null
            }
            val initReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "initialize")
                .put(
                    "params",
                    JSONObject().put(
                        "clientInfo",
                        JSONObject().put("name", "andbna").put("version", "1.0"),
                    ),
                )
            writer.write(initReq.toString())
            writer.write("\n")
            writer.flush()

            val initWaitMs = remainingMs(workDeadlineNs)
            if (initWaitMs <= 0L) {
                Log.w(TAG, "codex 额度查询 initialize 超时")
                return null
            }
            val initResp = runCatching { initFuture.get(initWaitMs, TimeUnit.MILLISECONDS) }.getOrNull()
            if (initResp == null || (initResp.has("error") && !initResp.isNull("error"))) {
                Log.w(TAG, "codex 额度查询 initialize 失败")
                return null
            }

            if (remainingMs(workDeadlineNs) <= 0L) {
                Log.w(TAG, "codex 额度查询 account/rateLimits/read 前超时")
                return null
            }
            val initializedNotif = JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "initialized")
            val rateReq = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "account/rateLimits/read")
                .put("params", JSONObject())
            writer.write(initializedNotif.toString())
            writer.write("\n")
            writer.write(rateReq.toString())
            writer.write("\n")
            writer.flush()

            val rateWaitMs = remainingMs(workDeadlineNs)
            if (rateWaitMs <= 0L) {
                Log.w(TAG, "codex 额度查询 account/rateLimits/read 超时")
                return null
            }
            val rateResp = runCatching { rateFuture.get(rateWaitMs, TimeUnit.MILLISECONDS) }.getOrNull()
            if (rateResp == null) {
                Log.w(TAG, "codex 额度查询 account/rateLimits/read 超时或无响应")
                return null
            }
            val parsed = parseCodexRateLimitsUsedPercent(rateResp)
            if (parsed == null) {
                Log.w(TAG, "codex 额度查询响应解析失败")
            }
            return parsed
        } catch (t: Throwable) {
            Log.w(TAG, "codex 额度查询异常: ${t.javaClass.simpleName}")
            return null
        } finally {
            runUninterruptibly {
                proc?.let { p ->
                    killProcessAndGroup(p, verifiedPgrp)
                    closeProcessPipes(p)
                    val waitProcMs = remainingMs(totalDeadlineNs).coerceIn(0L, 600L)
                    if (waitProcMs > 0L) waitProcessQuietly(p, waitProcMs)
                }
                val joinOutMs = remainingMs(totalDeadlineNs).coerceIn(0L, 200L)
                if (joinOutMs > 0L) joinThreadQuietly(tOut, joinOutMs)
                val joinErrMs = remainingMs(totalDeadlineNs).coerceIn(0L, 200L)
                if (joinErrMs > 0L) joinThreadQuietly(tErr, joinErrMs)
            }
        }
    }

    private fun queryAgyQuotaUsedPercent(
        ctx: Context,
        workDeadlineNs: Long,
        totalDeadlineNs: Long,
    ): Double? {
        if (remainingMs(workDeadlineNs) <= 0L) {
            Log.w(TAG, "agy 额度查询预算已耗尽，按 fail-open 放行")
            return null
        }
        val pb = createProotProcessBuilder(ctx, listOf("/usr/local/bin/agy", "usage"))
            ?: run {
                Log.w(TAG, "agy 额度查询失败：缺少 proot 原生库")
                return null
            }

        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        var normalExit = false
        try {
            if (remainingMs(workDeadlineNs) <= 0L) {
                Log.w(TAG, "agy usage 额度查询启动前超时")
                return null
            }
            val p = pb.start()
            proc = p
            verifiedPgrp = probeIsolatedPgrp(p)
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val stdoutState = StreamDrainState()
            val stderrState = StreamDrainState()
            tOut = Thread(
                { drainStream(p.inputStream, stdoutBuf, MAX_STDERR_BYTES, stdoutState) },
                "agy-quota-out",
            ).apply {
                isDaemon = true
                start()
            }
            tErr = Thread(
                { drainStream(p.errorStream, stderrBuf, MAX_STDERR_BYTES, stderrState) },
                "agy-quota-err",
            ).apply {
                isDaemon = true
                start()
            }

            val waitMs = remainingMs(workDeadlineNs)
            if (waitMs <= 0L) {
                Log.w(TAG, "agy usage 额度查询超时（启动即耗尽工作预算）")
                return null
            }
            val finished = p.waitFor(waitMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                Log.w(TAG, "agy usage 额度查询超时（预算 ${waitMs}ms）")
                return null
            }
            normalExit = true
            val drainOutMs = remainingMs(totalDeadlineNs).coerceIn(0L, 500L)
            if (drainOutMs > 0L) joinThreadQuietly(tOut, drainOutMs)
            val drainErrMs = remainingMs(totalDeadlineNs).coerceIn(0L, 500L)
            if (drainErrMs > 0L) joinThreadQuietly(tErr, drainErrMs)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrBuf.toString(Charsets.UTF_8.name())
            if (exitCode != 0) {
                Log.w(TAG, "agy usage 返回非零退出码: exit=$exitCode")
                return null
            }
            val parsed = parseAgyUsageUsedPercent(stdoutStr)
                ?: parseAgyUsageUsedPercent(stderrStr)
            if (parsed == null) {
                Log.w(TAG, "agy usage 输出未匹配到 Five Hour Limit Remaining")
            }
            return parsed
        } catch (t: Throwable) {
            Log.w(TAG, "agy 额度查询异常: ${t.javaClass.simpleName}")
            return null
        } finally {
            runUninterruptibly {
                proc?.let { p ->
                    if (!normalExit || p.isAlive) {
                        killProcessAndGroup(p, verifiedPgrp)
                    }
                    closeProcessPipes(p)
                    if (!normalExit) {
                        val waitProcMs = remainingMs(totalDeadlineNs).coerceIn(0L, 600L)
                        if (waitProcMs > 0L) waitProcessQuietly(p, waitProcMs)
                    }
                }
                if (!normalExit) {
                    val joinOutMs = remainingMs(totalDeadlineNs).coerceIn(0L, 200L)
                    if (joinOutMs > 0L) joinThreadQuietly(tOut, joinOutMs)
                    val joinErrMs = remainingMs(totalDeadlineNs).coerceIn(0L, 200L)
                    if (joinErrMs > 0L) joinThreadQuietly(tErr, joinErrMs)
                }
            }
        }
    }

    private fun readFiniteDouble(obj: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val raw = obj.opt(k)
            val v = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }
            if (v != null && v.isFinite()) return v
        }
        return null
    }

    /**
     * 从单个 rateLimits 对象中筛选 5 小时窗口（windowDurationMins 在 270~330 分钟区间内，优先最接近 300 分钟者）。
     * 同时检查 primary 与 secondary；未找到合法 5 小时窗口返回 null（fail-open）。
     */
    private fun extractCodexFiveHourUsedPercent(rateLimits: JSONObject?): Double? {
        if (rateLimits == null) return null
        val candidates = listOfNotNull(
            rateLimits.optJSONObject("primary"),
            rateLimits.optJSONObject("secondary"),
        )
        var bestUsed: Double? = null
        var bestDist = Double.POSITIVE_INFINITY
        for (win in candidates) {
            val mins = readFiniteDouble(win, "windowDurationMins", "window_duration_mins") ?: continue
            if (mins !in CODEX_FIVE_HOUR_WINDOW_MIN_MINS..CODEX_FIVE_HOUR_WINDOW_MAX_MINS) continue
            val used = readFiniteDouble(win, "usedPercent", "used_percent") ?: continue
            if (used < 0.0) continue
            val dist = kotlin.math.abs(mins - CODEX_FIVE_HOUR_WINDOW_TARGET_MINS)
            if (bestUsed == null || dist < bestDist) {
                bestUsed = used
                bestDist = dist
            }
        }
        return bestUsed
    }

    internal fun parseCodexRateLimitsUsedPercent(resp: JSONObject): Double? {
        if (resp.has("error") && !resp.isNull("error")) return null
        val result = resp.optJSONObject("result") ?: return null
        // 两套结构都尝试：先解析 rateLimits，若缺窗口或无 5 小时窗口再回退解析 rateLimitsByLimitId.codex
        return extractCodexFiveHourUsedPercent(result.optJSONObject("rateLimits"))
            ?: extractCodexFiveHourUsedPercent(
                result.optJSONObject("rateLimitsByLimitId")?.optJSONObject("codex"),
            )
    }

    internal fun parseAgyUsageUsedPercent(rawOutput: String): Double? {
        if (rawOutput.isBlank()) return null
        val clean = ANSI_ESCAPE_REGEX.replace(rawOutput, "")
        val m = AGY_FIVE_HOUR_REMAINING_REGEX.find(clean) ?: return null
        val remaining = m.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return null
        if (!remaining.isFinite() || remaining < 0.0 || remaining > 100.0) return null
        return (100.0 - remaining).coerceIn(0.0, 100.0)
    }

    private fun formatQuotaPercent(v: Double): String {
        val rounded = v.roundToInt().toDouble()
        return if (kotlin.math.abs(v - rounded) < 0.05) {
            rounded.toInt().toString()
        } else {
            String.format(Locale.US, "%.1f", v)
        }
    }

    private fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
