package com.wjljh.andbna.local

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wjljh.andbna.data.appContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

/**
 * 本地模型 CLI 执行器（codex-local / agy-local）。
 *
 * 运行时布局：<filesDir>/model-runtime/rootfs（内含 opt/codex、usr/local/bin/agy、lib/、etc/、
 * home/codex/、home/agy/）。
 * 固定仅通过 jniLibs 解压出的 proot（免 root、PROOT_ONLY）执行，彻底禁用 su + chroot 回退；
 * 仅挂载 `/dev` 与 `/proc`，使用严格白名单环境变量，并为 codex 与 agy 分别隔离 HOME 与空工作目录。
 * 同一时刻只允许一个 CLI 子进程在跑；并发请求按 FIFO 公平锁排队等待，直到本次请求 deadline 超时才返回 TIMEOUT。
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
    private const val GUEST_IO_DIR_NAME = ".andbna-io"

    const val CODEX_GUEST_HOME = "/home/codex"
    const val CODEX_GUEST_WORK = "/home/codex/work"
    const val CODEX_GUEST_CODEX_HOME = "/home/codex/.codex"
    const val AGY_GUEST_HOME = "/home/agy"
    const val AGY_GUEST_WORK = "/home/agy/work"

    private const val MAX_STDOUT_BYTES = 2 * 1024 * 1024
    private const val MAX_STDERR_BYTES = 256 * 1024
    private const val MAX_MIGRATE_FILE_BYTES = 2 * 1024 * 1024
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
    private const val SETSID_BIN = "/system/bin/setsid"

    private const val MODE_DIR_0700 = 0b111_000_000
    private const val MODE_FILE_0600 = 0b110_000_000

    // agy 内置 generate_image 不在文件/命令/MCP 拒绝项内，生图无需解除 write_file 限制。
    private val AGY_BASE_DENY_RULES = listOf(
        "command(*)",
        "read_file(*)",
        "read_file(/)",
        "write_file(*)",
        "write_file(/)",
        "mcp(*)",
    )
    private val AGY_WEB_DENY_RULES = listOf(
        "read_url(*)",
        "execute_url(*)",
    )
    private const val AGY_EMPTY_MCP_CONFIG_JSON = """{"mcpServers":{}}"""

    private const val CODEX_LEGACY_MIGRATED_MARKER = ".legacy_migrated"

    /** codex exec 默认禁用的 21 个本机/桌面/子代理/MCP 特性（0.179 实测均支持；不认识时预检过滤或降级）。 */
    internal val CODEX_DISABLE_FEATURES = listOf(
        "shell_tool",
        "unified_exec",
        "apps",
        "hooks",
        "plugins",
        "remote_plugin",
        "view_image",
        "browser_use",
        "in_app_browser",
        "in_app_local_automation",
        "computer_use",
        "sleep_tool",
        "shell_snapshot",
        "multi_agent",
        "goals",
        "defer_goal_tools",
        "defer_async_user_messaging",
        "mcp_connection_sharing",
        "skill_mcp_dependency_install",
        "tool_call_mcp_elicitation",
        "tool_suggest",
    )

    private val CODEX_FEATURE_NAME_RE = Regex("^[a-z0-9_]{2,64}$")

    private data class CodexFeatureProbeCache(
        val mtime: Long,
        val size: Long,
        val disableFeatures: List<String>,
        val note: String,
    )

    private val codexFeatureLock = Any()

    @Volatile
    private var codexFeatureCache: CodexFeatureProbeCache? = null

    internal fun invalidateCodexFeatureCache() {
        synchronized(codexFeatureLock) {
            codexFeatureCache = null
        }
    }

    internal fun agyDenyRules(webSearch: Boolean): List<String> =
        if (webSearch) AGY_BASE_DENY_RULES else AGY_BASE_DENY_RULES + AGY_WEB_DENY_RULES

    internal fun agySettingsJson(webSearch: Boolean): String =
        JSONObject()
            .put(
                "permissions",
                JSONObject()
                    .put("allow", JSONArray())
                    .put("ask", JSONArray())
                    .put("deny", JSONArray(agyDenyRules(webSearch))),
            )
            .put("toolPermission", "request-review")
            .toString()

    private val homePrepLock = Any()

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
        val webSearch: Boolean = false,
        val image: String = "",
        val stickerBot: String = "",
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
        val stickerId: String = "",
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

    private data class BoundedFileRead(
        val missing: Boolean = false,
        val text: String = "",
        val exceeded: Boolean = false,
        val error: String = "",
    )

    // 每个 provider 一把公平锁：同一 provider 串行（FIFO 排队），codex 与 agy 可并行（各自独立进程）
    private val execLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()
    private fun execLockFor(provider: String): ReentrantLock =
        execLocks.computeIfAbsent(provider.trim().lowercase(java.util.Locale.ROOT)) { ReentrantLock(true) }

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

    fun listModels(ctx: Context, provider: String): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        val execLock = execLockFor(provider)
        if (execLock.isHeldByCurrentThread || !execLock.tryLock(10, TimeUnit.SECONDS)) return emptyList()
        return try {
            LocalCliMedia.models(ctx, provider, deadline)
        } finally {
            execLock.unlock()
        }
    }

    fun complete(req: Request, mode: BackendMode = BackendMode.PROOT_ONLY): Result {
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

        // timeoutSec <= 0：不限时（生图模式，生成图片可能很慢）
        val unlimitedTime = req.timeoutSec <= 0
        val timeoutSec = if (unlimitedTime) 0 else req.timeoutSec.coerceIn(5, 600)
        val deadlineNs = if (unlimitedTime) Long.MAX_VALUE
                         else System.nanoTime() + timeoutSec.toLong() * 1_000_000_000L

        val execLock = execLockFor(req.provider)

        // 防同线程重入死锁（正常调用链不会嵌套，但显式保护避免意外重入）
        if (execLock.isHeldByCurrentThread) {
            return finishWithoutClobberingActive(
                reqId,
                Result(
                    ok = false,
                    code = CODE_BUSY,
                    message = "同一线程内不允许重入调用本地模型",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        }

        val waitMs = remainingMs(deadlineNs)
        val acquired = try {
            if (waitMs <= 0L) {
                execLock.tryLock()
            } else {
                execLock.tryLock(waitMs, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return finishWithoutClobberingActive(
                reqId,
                Result(
                    ok = false,
                    code = CODE_CANCELLED,
                    message = "等待本地模型队列时被中断",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                ),
            )
        }

        if (!acquired) {
            return finishWithoutClobberingActive(
                reqId,
                Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "等待前序本地模型请求完成超时（${timeoutSec}s）",
                    diag = Diagnostic(
                        backendUsed = "queue-wait",
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                ),
            )
        }

        val waitedMs = System.currentTimeMillis() - startedAt
        if (waitedMs >= 50L) {
            Log.i(TAG, "本地模型排队等待完成: provider=${req.provider}, waitedMs=$waitedMs")
        }

        synchronized(diagLock) {
            activeRequestId = reqId
        }
        return try {
            val res = executeLocked(ctx, req, mode, startedAt, timeoutSec, deadlineNs)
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
            execLock.unlock()
        }
    }

    private fun finishWithoutClobberingActive(requestId: String, r: Result): Result {
        if (requestId.isNotEmpty()) {
            synchronized(diagLock) {
                if (requestId != activeRequestId) {
                    diagByRequestId[requestId] = r.diag
                }
            }
        }
        return r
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
        timeoutSec: Int,
        deadlineNs: Long,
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
        ensureProviderHomePrepared(rootfs, req.provider, webSearch = req.webSearch)
        RuntimeInstaller.updateResolvConf(ctx)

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

        // P1-1：固定 PROOT_ONLY，彻底禁用 su chroot 路径
        if (mode == BackendMode.SU_ONLY) {
            return Result(
                ok = false,
                code = CODE_ROOT_DENIED,
                message = "已禁用 su chroot，本地模型仅支持 proot 运行",
                diag = Diagnostic(
                    backendUsed = "proot",
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        val media = if (req.image.isNotEmpty()) {
            val image = runCatching { LocalCliMedia.decode(req.image) }.getOrNull()
                ?: return Result(false, code = CODE_BAD_OUTPUT, message = "图片格式或大小不合法")
            if (req.provider == PROVIDER_AGY) {
                return try {
                    val desc = LocalCliMedia.agyVision(ctx, rootfs, req, image, deadlineNs)
                    Result(true, desc, diag = Diagnostic("proot", 0, elapsedMs = System.currentTimeMillis() - startedAt))
                } catch (e: Exception) {
                    val code = if (e is java.util.concurrent.TimeoutException) CODE_TIMEOUT else CODE_BAD_OUTPUT
                    Result(false, code = code, message = "Antigravity ACP 识图失败，检查登录、模型与版本")
                }
            }
            image
        } else null
        return runViaProot(
            image = media,
            stickerBot = req.stickerBot,
            ctx = ctx,
            rootfs = rootfs,
            prootTmp = prootTmp,
            prootL2s = prootL2s,
            provider = req.provider,
            prompt = sanitizedPrompt,
            model = model,
            webSearch = req.webSearch,
            timeoutSec = timeoutSec,
            deadlineNs = deadlineNs,
            startedAt = startedAt,
        )
    }

    internal fun hasProotBinaries(ctx: Context): Boolean {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        return File(nativeLibDir, "libproot.so").isFile &&
            File(nativeLibDir, "libproot-loader.so").isFile
    }

    internal fun codexAuthFile(rootfs: File): File = File(rootfs, "home/codex/.codex/auth.json")

    internal fun codexLegacyAuthFile(rootfs: File): File = File(rootfs, "root/.codex/auth.json")

    private fun codexLegacyMarkerFile(newCodexDir: File): File = File(newCodexDir, CODEX_LEGACY_MIGRATED_MARKER)

    private fun writeCodexLegacyMarker(newCodexDir: File): Boolean {
        ensureDir0700(newCodexDir)
        val marker = codexLegacyMarkerFile(newCodexDir)
        val ok = AtomicFile.write(marker, "1\n")
        if (ok) runCatching { Os.chmod(marker.absolutePath, MODE_FILE_0600) }
        return ok && isRegularFileNoFollow(marker)
    }

    /** 检测是否存在未清理掉的旧布局 `/root/.codex/auth.json` 残留。 */
    internal fun hasLegacyCodexAuthResidual(rootfs: File): Boolean =
        runCatching { Os.lstat(codexLegacyAuthFile(rootfs).absolutePath) }.isSuccess

    /**
     * 登出时阻止旧 `/root/.codex/auth.json` 复活：
     * 写入迁移完成标记，并尝试清理旧路径残留；返回清理后是否仍有无法删除的残留文件。
     */
    internal fun preventCodexLegacyResurrection(rootfs: File): Boolean = synchronized(homePrepLock) {
        ensureDir0700(File(rootfs, "home"))
        val homeDir = ensureDir0700(File(rootfs, "home/codex"))
        val newCodexDir = ensureDir0700(File(homeDir, ".codex"))
        writeCodexLegacyMarker(newCodexDir)
        val legacyAuth = codexLegacyAuthFile(rootfs)
        if (runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess) {
            runCatching { Os.remove(legacyAuth.absolutePath) }
        }
        val stillExists = runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess
        if (stillExists) {
            Log.w(TAG, "检测到旧 codex 凭据残留 root/.codex/auth.json 且无法删除，已打迁移完成标记阻止复活")
        }
        stillExists
    }

    internal fun ensureProviderHomePrepared(rootfs: File, provider: String, webSearch: Boolean = false) {
        synchronized(homePrepLock) {
            ensureDir0700(File(rootfs, "home"))
            when (provider) {
                PROVIDER_CODEX -> {
                    val homeDir = ensureDir0700(File(rootfs, "home/codex"))
                    ensureDir0700(File(homeDir, "work"))
                    val codexDir = ensureDir0700(File(homeDir, ".codex"))
                    migrateLegacyCodexAuth(rootfs, codexDir)
                }
                PROVIDER_AGY -> {
                    val homeDir = ensureDir0700(File(rootfs, "home/agy"))
                    ensureDir0700(File(homeDir, "work"))
                    migrateLegacyAgyState(rootfs, homeDir)
                    ensureAgySecurityPolicy(homeDir, webSearch)
                }
            }
        }
    }

    private fun ensureDir0700(dir: File): File {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        runCatching { Os.chmod(dir.absolutePath, MODE_DIR_0700) }
        return dir
    }

    private fun isRegularFileNoFollow(file: File): Boolean {
        val st = runCatching { Os.lstat(file.absolutePath) }.getOrNull() ?: return false
        return OsConstants.S_ISREG(st.st_mode)
    }

    private fun isDirNoFollow(file: File): Boolean {
        val st = runCatching { Os.lstat(file.absolutePath) }.getOrNull() ?: return false
        return OsConstants.S_ISDIR(st.st_mode)
    }

    /**
     * 把旧布局 `<rootfs>/root/.codex/auth.json` 迁移到 `<rootfs>/home/codex/.codex/auth.json`，
     * 写入迁移完成标记（.legacy_migrated）并清理旧位置，防止登出后旧残留凭据重新迁入复活。
     */
    private fun migrateLegacyCodexAuth(rootfs: File, newCodexDir: File) {
        val marker = codexLegacyMarkerFile(newCodexDir)
        val targetAuth = File(newCodexDir, "auth.json")
        val legacyAuth = codexLegacyAuthFile(rootfs)
        val legacyExists = runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess

        // 已打过迁移完成标记：绝不再从旧路径迁入，顺手尝试清理残留并记录告警
        if (isRegularFileNoFollow(marker)) {
            if (legacyExists) {
                runCatching { Os.remove(legacyAuth.absolutePath) }
                if (runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess) {
                    Log.w(TAG, "检测到残留旧 codex 凭据 root/.codex/auth.json（已忽略，不会重新迁入）")
                } else {
                    Log.i(TAG, "已清理残留旧 codex 凭据 root/.codex/auth.json")
                }
            }
            return
        }

        if (isRegularFileNoFollow(targetAuth) && targetAuth.length() > 0L) {
            if (legacyExists) {
                runCatching { Os.remove(legacyAuth.absolutePath) }
                if (runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess) {
                    Log.w(TAG, "新目录已有 codex auth.json，但旧 root/.codex/auth.json 无法删除，已打标记防复活")
                }
            }
            writeCodexLegacyMarker(newCodexDir)
            return
        }
        if (!isRegularFileNoFollow(legacyAuth) || legacyAuth.length() <= 0L) {
            if (isRegularFileNoFollow(legacyAuth)) {
                runCatching { Os.remove(legacyAuth.absolutePath) }
            }
            if (!legacyExists || runCatching { Os.lstat(legacyAuth.absolutePath) }.isFailure) {
                writeCodexLegacyMarker(newCodexDir)
            }
            return
        }
        val readRes = readRegularFileBounded(legacyAuth, MAX_MIGRATE_FILE_BYTES)
        if (readRes.missing || readRes.exceeded || readRes.error.isNotEmpty() || readRes.text.isEmpty()) {
            Log.w(TAG, "迁移旧 codex auth.json 失败: err=${readRes.error}")
            return
        }
        if (AtomicFile.write(targetAuth, readRes.text)) {
            runCatching { Os.chmod(targetAuth.absolutePath, MODE_FILE_0600) }
            if (isRegularFileNoFollow(targetAuth) && targetAuth.length() > 0L) {
                runCatching { Os.remove(legacyAuth.absolutePath) }
                val residual = runCatching { Os.lstat(legacyAuth.absolutePath) }.isSuccess
                writeCodexLegacyMarker(newCodexDir)
                if (residual) {
                    Log.w(TAG, "已将 codex auth.json 迁移至隔离目录，但旧 root/.codex/auth.json 清理失败（已打标记防复活）")
                } else {
                    Log.i(TAG, "已将 codex auth.json 迁移至隔离目录 home/codex/.codex")
                }
            }
        }
    }

    /**
     * 把旧布局 `<rootfs>/root/.gemini`（及 `.config/antigravity`、`.agy`）迁到 `<rootfs>/home/agy/`。
     * 仅在所有子目录与文件复制成功且验证通过后才删除源目录，绝不误删。
     */
    private fun migrateLegacyAgyState(rootfs: File, newAgyHome: File) {
        val legacyGemini = File(rootfs, "root/.gemini")
        val targetGemini = File(newAgyHome, ".gemini")
        val targetHasState = isDirNoFollow(File(targetGemini, "antigravity-cli"))
        if (!targetHasState && isDirNoFollow(legacyGemini)) {
            migrateLegacyDirSafe(legacyGemini, targetGemini, ".gemini")
        }
        val legacyConfigAgy = File(rootfs, "root/.config/antigravity")
        val targetConfigAgy = File(newAgyHome, ".config/antigravity")
        if (!targetConfigAgy.exists() && isDirNoFollow(legacyConfigAgy)) {
            val newCfgDir = ensureDir0700(File(newAgyHome, ".config"))
            if (isDirNoFollow(newCfgDir)) {
                migrateLegacyDirSafe(legacyConfigAgy, targetConfigAgy, ".config/antigravity")
            }
        }
        val legacyDotAgy = File(rootfs, "root/.agy")
        val targetDotAgy = File(newAgyHome, ".agy")
        if (!targetDotAgy.exists() && isDirNoFollow(legacyDotAgy)) {
            migrateLegacyDirSafe(legacyDotAgy, targetDotAgy, ".agy")
        }
    }

    private fun migrateLegacyDirSafe(srcDir: File, dstDir: File, label: String) {
        if (!dstDir.exists() && srcDir.renameTo(dstDir)) {
            Log.i(TAG, "已将 $label 目录整体迁移至隔离目录")
            return
        }
        val copied = copyDirectoryNoFollow(srcDir, dstDir)
        val verified = copied && verifyDirectoryMigrated(srcDir, dstDir)
        if (verified) {
            deleteRecursivelyNoFollow(srcDir)
            Log.i(TAG, "已将 $label 目录复制并校验迁移至隔离目录")
        } else {
            Log.w(TAG, "迁移 $label 目录未全部成功或校验失败，保留原目录避免误删")
        }
    }

    private fun copyDirectoryNoFollow(srcDir: File, dstDir: File): Boolean {
        return try {
            val st = Os.lstat(srcDir.absolutePath)
            if (!OsConstants.S_ISDIR(st.st_mode)) return false
            if (!dstDir.exists()) {
                if (!dstDir.mkdirs() && !dstDir.isDirectory) return false
            }
            if (!isDirNoFollow(dstDir)) return false
            runCatching { Os.chmod(dstDir.absolutePath, (st.st_mode and 0b111_111_111) or MODE_DIR_0700) }
            val children = srcDir.listFiles() ?: return false
            for (child in children) {
                val cst = runCatching { Os.lstat(child.absolutePath) }.getOrNull() ?: return false
                // 遇到符号链接或特殊节点拒绝静默删源，上报失败保留源目录
                if (OsConstants.S_ISLNK(cst.st_mode)) {
                    Log.w(TAG, "迁移目录遇到符号链接，中止并保留源目录: ${child.name}")
                    return false
                }
                val dstChild = File(dstDir, child.name)
                if (OsConstants.S_ISDIR(cst.st_mode)) {
                    if (!copyDirectoryNoFollow(child, dstChild)) return false
                } else if (OsConstants.S_ISREG(cst.st_mode)) {
                    if (dstChild.exists()) {
                        val dstSt = runCatching { Os.lstat(dstChild.absolutePath) }.getOrNull()
                        if (dstSt == null || !OsConstants.S_ISREG(dstSt.st_mode)) return false
                        continue
                    }
                    val tmp = File.createTempFile("mig.", ".tmp", dstDir)
                    var moved = false
                    try {
                        var writtenBytes = 0L
                        FileInputStream(child).use { ins ->
                            java.io.FileOutputStream(tmp).use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    writtenBytes += n
                                }
                                out.flush()
                                out.fd.sync()
                            }
                        }
                        if (writtenBytes != cst.st_size) {
                            Log.w(TAG, "迁移文件字节数不一致: ${child.name} (copied=$writtenBytes, src=${cst.st_size})")
                            return false
                        }
                        moved = AtomicFile.replace(tmp, dstChild)
                        if (!moved) {
                            Log.w(TAG, "迁移文件原子替换失败: ${child.name}")
                            return false
                        }
                        runCatching { Os.chmod(dstChild.absolutePath, (cst.st_mode and 0b111_111_111) or MODE_FILE_0600) }
                        val dstSt = runCatching { Os.lstat(dstChild.absolutePath) }.getOrNull()
                        if (dstSt == null || !OsConstants.S_ISREG(dstSt.st_mode) || dstSt.st_size != cst.st_size) {
                            Log.w(TAG, "迁移文件落盘校验失败: ${child.name}")
                            return false
                        }
                    } finally {
                        if (!moved) runCatching { tmp.delete() }
                    }
                } else {
                    Log.w(TAG, "迁移目录遇到非普通文件/目录节点，中止并保留源目录: ${child.name}")
                    return false
                }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "迁移目录失败: ${t.javaClass.simpleName}")
            false
        }
    }

    /** 递归校验源目录中所有子目录与普通文件均已落到目标目录（防止部分失败后误删源）。 */
    private fun verifyDirectoryMigrated(srcDir: File, dstDir: File): Boolean {
        if (!isDirNoFollow(srcDir) || !isDirNoFollow(dstDir)) return false
        val children = srcDir.listFiles() ?: return false
        for (child in children) {
            val cst = runCatching { Os.lstat(child.absolutePath) }.getOrNull() ?: return false
            val dstChild = File(dstDir, child.name)
            when {
                OsConstants.S_ISDIR(cst.st_mode) -> {
                    if (!verifyDirectoryMigrated(child, dstChild)) return false
                }
                OsConstants.S_ISREG(cst.st_mode) -> {
                    val dstSt = runCatching { Os.lstat(dstChild.absolutePath) }.getOrNull() ?: return false
                    if (!OsConstants.S_ISREG(dstSt.st_mode)) return false
                    if (cst.st_size > 0L && dstSt.st_size <= 0L) return false
                }
                else -> return false
            }
        }
        return true
    }

    /**
     * 强制写入 agy 1.5.32 拒绝策略到 `home/agy/.gemini/config/config.json` 与 `mcp_config.json`，
     * 关闭内置 swarm 插件、清空 MCP 配置并拒绝本机工具权限（command/read_file/write_file/mcp）；
     * 仅在 `webSearch=false` 时一并拒绝 `read_url(*)` / `execute_url(*)`。
     */
    private fun ensureAgySecurityPolicy(agyHome: File, webSearch: Boolean = false) {
        val geminiDir = ensureDir0700(File(agyHome, ".gemini"))
        val configDir = ensureDir0700(File(geminiDir, "config"))

        val configFile = File(configDir, "config.json")
        val existingObj = runCatching {
            if (isRegularFileNoFollow(configFile)) JSONObject(configFile.readText(Charsets.UTF_8)) else null
        }.getOrNull() ?: JSONObject()

        val pluginsObj = existingObj.optJSONObject("plugins") ?: JSONObject()
        val swarmObj = pluginsObj.optJSONObject("swarm") ?: JSONObject()
        swarmObj.put("enabled", false)
        pluginsObj.put("swarm", swarmObj)
        existingObj.put("plugins", pluginsObj)

        val userSettingsObj = existingObj.optJSONObject("userSettings") ?: JSONObject()
        val grantsObj = JSONObject()
            .put("allow", JSONArray())
            .put("ask", JSONArray())
            .put("deny", JSONArray(agyDenyRules(webSearch)))
        userSettingsObj.put("globalPermissionGrants", grantsObj)
        userSettingsObj.put("permissionGrantsV2Migrated", true)
        existingObj.put("userSettings", userSettingsObj)

        val desiredConfig = existingObj.toString(2) + "\n"
        val currentConfig = runCatching {
            if (isRegularFileNoFollow(configFile)) configFile.readText(Charsets.UTF_8) else null
        }.getOrNull()
        if (currentConfig != desiredConfig) {
            if (AtomicFile.write(configFile, desiredConfig)) {
                runCatching { Os.chmod(configFile.absolutePath, MODE_FILE_0600) }
            }
        }

        val mcpFile = File(configDir, "mcp_config.json")
        val currentMcp = runCatching {
            if (isRegularFileNoFollow(mcpFile)) mcpFile.readText(Charsets.UTF_8).trim() else null
        }.getOrNull()
        if (currentMcp != AGY_EMPTY_MCP_CONFIG_JSON) {
            if (AtomicFile.write(mcpFile, AGY_EMPTY_MCP_CONFIG_JSON + "\n")) {
                runCatching { Os.chmod(mcpFile.absolutePath, MODE_FILE_0600) }
            }
        }

        val hooksFile = File(configDir, "hooks.json")
        if (runCatching { Os.lstat(hooksFile.absolutePath) }.isSuccess) {
            runCatching { Os.remove(hooksFile.absolutePath) }
        }
    }

    internal fun createProotProcessBuilder(
        ctx: Context,
        provider: String,
        guestArgs: List<String>,
        webSearch: Boolean = false,
    ): ProcessBuilder? {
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
        ensureProviderHomePrepared(rootfs, provider, webSearch = webSearch)
        RuntimeInstaller.updateResolvConf(ctx)

        val guestHome = when (provider) {
            PROVIDER_CODEX -> CODEX_GUEST_HOME
            PROVIDER_AGY -> AGY_GUEST_HOME
            else -> "/tmp"
        }
        val guestCwd = when (provider) {
            PROVIDER_CODEX -> CODEX_GUEST_WORK
            PROVIDER_AGY -> AGY_GUEST_WORK
            else -> "/tmp"
        }

        val useSetsid = File(SETSID_BIN).canExecute()
        // 注意：proot 不认 "--" 分隔符，客体命令直接接在绑定挂载之后；
        // P1-2：去掉 /system 与 /apex 绑定，仅保留最小必要 /dev 与 /proc。
        val cmd = ArrayList<String>(16 + guestArgs.size).apply {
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
            add("--cwd=$guestCwd")
            add("-b"); add("/dev")
            add("-b"); add("/proc")
            addAll(guestArgs)
        }
        return ProcessBuilder(cmd).apply {
            val env = environment()
            // P1-2：清空继承自 Android app 进程的全部环境变量，仅传最小白名单
            env.clear()
            env["PATH"] = "/opt:/usr/local/bin:/usr/bin:/bin"
            env["HOME"] = guestHome
            if (provider == PROVIDER_CODEX) {
                env["CODEX_HOME"] = CODEX_GUEST_CODEX_HOME
            }
            env["LANG"] = "C.UTF-8"
            env["LC_ALL"] = "C.UTF-8"
            env["TMPDIR"] = "/tmp"
            env["SSL_CERT_FILE"] = "/etc/ssl/certs/ca-certificates.crt"
            env["PROOT_LOADER"] = loaderBin.absolutePath
            env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
            env["PROOT_TMP_DIR"] = prootTmp.absolutePath
            env["PROOT_L2S_DIR"] = prootL2s.absolutePath
        }
    }

    private fun ensureRuntimeDirs(rootfs: File, prootTmp: File, prootL2s: File) {
        prootTmp.mkdirs()
        prootL2s.mkdirs()
        File(rootfs, "proc").mkdirs()
        File(rootfs, "dev").mkdirs()
        File(rootfs, "dev/shm").mkdirs()
        File(rootfs, "tmp").mkdirs()
        File(rootfs, "home").mkdirs()
    }

    internal fun buildGuestArgs(
        provider: String,
        prompt: String,
        model: String,
        codexOutGuestPath: String,
        webSearch: Boolean = false,
        codexDisableFeatures: List<String> = CODEX_DISABLE_FEATURES,
        imagePath: String? = null,
        catalogPath: String? = null,
        generate: Boolean = false,
    ): List<String> {
        return when (provider) {
            PROVIDER_CODEX -> buildList {
                add("/opt/codex")
                add("exec")
                // P0-2：忽略用户配置与规则，临时无落盘会话，只读沙箱 + 禁用本机工具能力；
                // 联网搜索按 qbot「联网搜索」开关控制（codex 0.179 支持 live/cached/disabled）。
                // 下方 --disable 列表均为本机/桌面浏览器/子代理/MCP 功能，不影响服务端 web_search，保持全禁。
                add("--ignore-user-config")
                add("--ignore-rules")
                add("--ephemeral")
                add("-s")
                add("read-only")
                add("--no-subagents")
                add("--skip-git-repo-check")
                add("-c"); add("sandbox_mode=read-only")
                add("-c"); add(if (webSearch) "web_search=live" else "web_search=disabled")
                for (feat in codexDisableFeatures) {
                    add("--disable"); add(feat)
                }
                if (model.isNotEmpty()) {
                    add("-m")
                    add(model)
                }
                if (imagePath != null) { add("-i"); add(imagePath) }
                if (catalogPath != null) { add("-c"); add("model_catalog_json=\"$catalogPath\"") }
                if (generate) add("--json")
                add("-c"); add("features.image_generation=$generate")
                add("-o")
                add(codexOutGuestPath)
                add("-")
            }
            PROVIDER_AGY -> buildList {
                add("/usr/local/bin/agy")
                add("-p")
                add(prompt)
                add("--output-format")
                add(if (generate) "stream-json" else "text")
                add("--mode")
                add("plan")
                add("--disable-slash-commands")
                // P0-3：会话级覆盖 permissions.deny，与 home/agy/.gemini/config/config.json 双层一致；
                // webSearch=true 时放开 read_url/execute_url（--mode plan 本身允许 search_web），其余 deny 保持不动。
                add("--settings")
                add(agySettingsJson(webSearch))
                if (model.isNotEmpty()) {
                    add("--model")
                    add(model)
                }
            }
            else -> emptyList()
        }
    }

    internal fun isCodexUnknownFeatureError(errText: String): Boolean {
        val lower = errText.lowercase(Locale.ROOT)
        if (lower.contains("unknown feature flag") ||
            lower.contains("unknown feature") ||
            lower.contains("unrecognized feature") ||
            lower.contains("invalid feature") ||
            lower.contains("no such feature")
        ) {
            return true
        }
        return lower.contains("--disable") && (
            lower.contains("unknown") ||
                lower.contains("invalid") ||
                lower.contains("unexpected") ||
                lower.contains("not found")
            )
    }

    /**
     * 预检当前已安装的 `/opt/codex` 识别的 `--disable` 特性名（按二进制 mtime+size 缓存）：
     * - 通过 `/opt/codex features list` 识别支持列表，过滤未知特性名并写可见日志；
     * - 若预检本身不支持或超时，保留完整列表并在实际调用报未知特性时触发只读降级。
     */
    internal fun preflightCodexDisableFeatures(
        ctx: Context,
        maxBudgetMs: Long = 5_000L,
    ): Pair<List<String>, String> {
        val rootfs = rootfsDir(ctx)
        val codexBin = File(rootfs, "opt/codex")
        if (!isRegularFileNoFollow(codexBin)) return CODEX_DISABLE_FEATURES to ""
        val mtime = codexBin.lastModified()
        val size = codexBin.length()
        synchronized(codexFeatureLock) {
            val cached = codexFeatureCache
            if (cached != null && cached.mtime == mtime && cached.size == size) {
                return cached.disableFeatures to cached.note
            }
        }
        if (maxBudgetMs < 1_000L || !hasProotBinaries(ctx)) {
            return CODEX_DISABLE_FEATURES to ""
        }
        val pb = createProotProcessBuilder(ctx, PROVIDER_CODEX, listOf("/opt/codex", "features", "list"))
            ?: return CODEX_DISABLE_FEATURES to ""
        var proc: Process? = null
        var verifiedPgrp = -1
        var tOut: Thread? = null
        var tErr: Thread? = null
        var normalExit = false
        try {
            val p = pb.start()
            proc = p
            verifiedPgrp = probeIsolatedPgrp(p)
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val outState = StreamDrainState()
            val errState = StreamDrainState()
            tOut = Thread({ drainStream(p.inputStream, stdoutBuf, MAX_STDERR_BYTES, outState) }, "codex-feat-out").apply {
                isDaemon = true
                start()
            }
            tErr = Thread({ drainStream(p.errorStream, stderrBuf, MAX_STDERR_BYTES, errState) }, "codex-feat-err").apply {
                isDaemon = true
                start()
            }

            if (!p.waitFor(maxBudgetMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "Codex features list 预检超时（${maxBudgetMs}ms），沿用默认 --disable 列表")
                return CODEX_DISABLE_FEATURES to ""
            }
            normalExit = true
            joinThreadQuietly(tOut, 500L)
            joinThreadQuietly(tErr, 500L)
            if (p.exitValue() != 0) {
                Log.w(TAG, "Codex features list 预检退出码 ${p.exitValue()}，沿用默认 --disable 列表")
                return CODEX_DISABLE_FEATURES to ""
            }
            val recognized = HashSet<String>()
            val outText = ANSI_ESCAPE_REGEX.replace(stdoutBuf.toString(Charsets.UTF_8.name()), "")
            for (line in outText.lineSequence()) {
                val token = line.trim().split(Regex("\\s+")).firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
                if (CODEX_FEATURE_NAME_RE.matches(token)) {
                    recognized.add(token)
                }
            }
            if (recognized.isEmpty()) {
                return CODEX_DISABLE_FEATURES to ""
            }
            val supported = CODEX_DISABLE_FEATURES.filter { it in recognized }
            val skipped = CODEX_DISABLE_FEATURES.filter { it !in recognized }
            val note = if (skipped.isNotEmpty()) {
                "Codex --disable 预检跳过不识别的特性名：${skipped.joinToString(", ")}"
            } else {
                ""
            }
            if (note.isNotEmpty()) {
                Log.w(TAG, note)
                BotHost.logNote(note)
            }
            synchronized(codexFeatureLock) {
                codexFeatureCache = CodexFeatureProbeCache(mtime, size, supported, note)
            }
            return supported to note
        } catch (t: Throwable) {
            Log.w(TAG, "Codex features list 预检异常: ${t.javaClass.simpleName}")
            return CODEX_DISABLE_FEATURES to ""
        } finally {
            runUninterruptibly {
                proc?.let { p ->
                    if (!normalExit || p.isAlive) killProcessAndGroup(p, verifiedPgrp)
                    closeProcessPipes(p)
                    if (!normalExit) waitProcessQuietly(p, 500L)
                }
                if (!normalExit) {
                    joinThreadQuietly(tOut, 200L)
                    joinThreadQuietly(tErr, 200L)
                }
            }
        }
    }

    private fun runViaProot(
        image: LocalCliMedia.Image?,
        stickerBot: String,
        ctx: Context,
        rootfs: File,
        prootTmp: File,
        prootL2s: File,
        provider: String,
        prompt: String,
        model: String,
        webSearch: Boolean,
        timeoutSec: Int,
        deadlineNs: Long,
        startedAt: Long,
    ): Result {
        var disableFeatures = CODEX_DISABLE_FEATURES
        var preflightNote = ""
        if (provider == PROVIDER_CODEX) {
            val budget = minOf(5_000L, remainingMs(deadlineNs) / 4L)
            val (probed, note) = preflightCodexDisableFeatures(ctx, maxBudgetMs = budget)
            disableFeatures = probed
            preflightNote = note
        }

        val first = runViaProotOnce(
            image = image,
            stickerBot = stickerBot,
            ctx = ctx,
            rootfs = rootfs,
            prootTmp = prootTmp,
            prootL2s = prootL2s,
            provider = provider,
            prompt = prompt,
            model = model,
            webSearch = webSearch,
            codexDisableFeatures = disableFeatures,
            timeoutSec = timeoutSec,
            deadlineNs = deadlineNs,
            startedAt = startedAt,
            extraDiagNote = preflightNote,
        )

        if (!first.ok &&
            provider == PROVIDER_CODEX &&
            disableFeatures.isNotEmpty() &&
            isCodexUnknownFeatureError(first.diag.stderr + "\n" + first.message)
        ) {
            val briefErr = first.message.take(200)
            val warn = "Codex --disable 特性名不识别（$briefErr），已降级为只读沙箱（无 --disable 列表）重试"
            Log.w(TAG, warn)
            BotHost.logNote(warn)
            val codexBin = File(rootfs, "opt/codex")
            if (isRegularFileNoFollow(codexBin)) {
                synchronized(codexFeatureLock) {
                    codexFeatureCache = CodexFeatureProbeCache(
                        mtime = codexBin.lastModified(),
                        size = codexBin.length(),
                        disableFeatures = emptyList(),
                        note = warn,
                    )
                }
            }
            if (remainingMs(deadlineNs) >= 2_000L) {
                val retry = runViaProotOnce(
                    image = image,
                    stickerBot = stickerBot,
                    ctx = ctx,
                    rootfs = rootfs,
                    prootTmp = prootTmp,
                    prootL2s = prootL2s,
                    provider = provider,
                    prompt = prompt,
                    model = model,
                    webSearch = webSearch,
                    codexDisableFeatures = emptyList(),
                    timeoutSec = timeoutSec,
                    deadlineNs = deadlineNs,
                    startedAt = startedAt,
                    extraDiagNote = warn,
                )
                return if (retry.ok) {
                    retry
                } else {
                    retry.copy(
                        message = "${retry.message}（此前因 --disable 不兼容已降级只读重试：$briefErr）",
                    )
                }
            }
            return first.copy(
                message = "$warn；剩余超时不足未能重试",
                diag = first.diag.copy(prootDiag = warn),
            )
        }
        return first
    }

    private fun runViaProotOnce(
        image: LocalCliMedia.Image?,
        stickerBot: String,
        ctx: Context,
        rootfs: File,
        prootTmp: File,
        prootL2s: File,
        provider: String,
        prompt: String,
        model: String,
        webSearch: Boolean,
        codexDisableFeatures: List<String>,
        timeoutSec: Int,
        deadlineNs: Long,
        startedAt: Long,
        extraDiagNote: String,
    ): Result {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val loaderBin = File(nativeLibDir, "libproot-loader.so")
        if (!prootBin.isFile || !loaderBin.isFile) {
            return Result(
                ok = false,
                code = CODE_NOT_INSTALLED,
                message = "缺少 proot 原生库（${nativeLibDir.absolutePath}）",
                diag = Diagnostic(
                    backendUsed = "proot",
                    prootDiag = extraDiagNote,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        val initialRemMs = remainingMs(deadlineNs)
        if (initialRemMs <= 0L) {
            return Result(
                ok = false,
                code = CODE_TIMEOUT,
                message = "本地模型执行超时（${timeoutSec}s）",
                diag = Diagnostic(
                    backendUsed = "proot",
                    exitCode = -1,
                    prootDiag = extraDiagNote,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        val generate = stickerBot.isNotEmpty()
        val stdoutBuf = ByteArrayOutputStream()
        var mediaHandled = false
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

            val imagePath = image?.let {
                val file = File(reqDir, "input.${it.ext}")
                file.writeBytes(it.bytes)
                "/$GUEST_IO_DIR_NAME/${reqDir.name}/${file.name}"
            }
            // 不再改 model_catalog（去掉 tool_mode 的 nativeCatalog）：
            // code_mode_host 已启用，原生 image_generation 与 web_search 可共存；
            // 改过的 catalog 配 web_search=live 会被 API 拒（web.run schema 不匹配）。
            val catalogPath: String? = null
            val guestArgs = buildGuestArgs(
                imagePath = imagePath,
                catalogPath = catalogPath,
                generate = generate,
                provider = provider,
                prompt = prompt,
                model = model,
                codexOutGuestPath = outGuestPath,
                webSearch = webSearch,
                codexDisableFeatures = codexDisableFeatures,
            )
            val pb = createProotProcessBuilder(ctx, provider, guestArgs, webSearch = webSearch)
                ?: return Result(
                    ok = false,
                    code = CODE_NOT_INSTALLED,
                    message = "缺少 proot 原生库（${nativeLibDir.absolutePath}）",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        prootDiag = extraDiagNote,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )

            val p = try {
                pb.start()
            } catch (t: Throwable) {
                return Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "proot 启动失败: ${t.message ?: t.javaClass.simpleName}",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        exitCode = -1,
                        stderr = t.toString(),
                        prootDiag = extraDiagNote,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            proc = p
            verifiedPgrp = probeIsolatedPgrp(p)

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
                return Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "本地模型执行超时（${timeoutSec}s）",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        exitCode = -1,
                        stderr = stderrStr,
                        prootDiag = extraDiagNote,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            normalExit = true

            joinThreadQuietly(tIn, 2000L)
            joinThreadQuietly(tOut, 2000L)
            joinThreadQuietly(tErr, 2000L)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()

            val turn = if (generate) LocalCliMedia.generatedTurn(provider, stdoutStr) else null
            val outcome = interpretOutcome(
                backend = "proot",
                provider = provider,
                exitCode = exitCode,
                stdout = if (generate) turn?.text.orEmpty() else stdoutStr,
                stderr = stderrStr,
                stdoutState = stdoutState,
                stderrState = stderrState,
                stdinState = if (provider == PROVIDER_CODEX) stdinState else null,
                codexOutFile = if (provider == PROVIDER_CODEX) outHostFile else null,
                prootDiag = extraDiagNote,
                startedAt = startedAt,
            )
            if (!generate || !outcome.ok) return outcome
            val item = turn?.let {
                LocalCliMedia.collect(ctx, rootfs, provider, stickerBot, it.id, outcome.text, startedAt)
            }
            if (item == null) {
                // 生图意愿由模型自己判断：这次没生成图片 → 按普通文本回复返回
                return outcome
            }
            mediaHandled = true
            return outcome.copy(text = item.desc, stickerId = item.id)
        } catch (t: Throwable) {
            return Result(
                ok = false,
                code = CODE_UNKNOWN,
                message = "proot 执行异常: ${t.message ?: t.javaClass.simpleName}",
                diag = Diagnostic(
                    backendUsed = "proot",
                    exitCode = -1,
                    stderr = t.toString(),
                    prootDiag = extraDiagNote,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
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
                if (generate && !mediaHandled) runCatching {
                    // 超时或无正文时也只清理本次 CLI 会话的产物，不入库。
                    LocalCliMedia.generatedTurn(provider, stdoutBuf.toString("UTF-8"))?.let {
                        LocalCliMedia.collect(ctx, rootfs, provider, stickerBot, it.id, "", startedAt)
                    }
                }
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
        if (deadlineNs == Long.MAX_VALUE) Long.MAX_VALUE / 2_000_000L
        else TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())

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
        val pb = createProotProcessBuilder(ctx, PROVIDER_CODEX, listOf("/opt/codex", "app-server", "--stdio"))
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
        val pb = createProotProcessBuilder(ctx, PROVIDER_AGY, listOf("/usr/local/bin/agy", "usage"))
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
}
