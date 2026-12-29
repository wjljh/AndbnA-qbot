package com.wjljh.andbna.local

import android.content.Context
import android.net.ConnectivityManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * 本地模型运行环境（proot rootfs）下载、校验、解压与卸载管理器。
 *
 * 运行时根目录：<filesDir>/model-runtime/rootfs（与 [LocalCliRunner.rootfsDir] 一致）。
 * 安装元数据：<filesDir>/model-runtime/installed.json。
 *
 * 设计要点：
 * - 纯 Kotlin + JDK（HttpURLConnection / GZIPInputStream / 自解析 ustar/GNU tar），不引入第三方依赖。
 * - 所有网络地址强制 HTTPS（含重定向每一跳），校验组件 size 与 SHA-256。
 * - tar 解压到独立 staging 目录，拒绝绝对路径、`..`、符号链接/硬链接/设备节点，且禁止触碰 `root/`，
 *   合并阶段逐文件原子替换进 rootfs，重装不丢失 `root/.codex/auth.json` 等登录态。
 * - 安装后确保 `proc/`、`dev/shm/`、`tmp/`、`root/` 等目录存在，更新 `etc/resolv.conf`，
 *   并校验对应组件核心二进制（含 `opt/codex`、`usr/local/bin/agy`）存在且可执行。
 */
@Keep
object RuntimeInstaller {

    private const val TAG = "RuntimeInstaller"

    const val MANIFEST_URL =
        "https://github.com/wjljh/AndbnA-runtime/releases/latest/download/manifest.json"

    private const val USER_AGENT = "AndbnA-RuntimeInstaller/1.0 (Android)"
    private const val MANIFEST_TIMEOUT_MS = 15_000
    private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 20_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private const val MAX_TAR_META_BYTES = 64 * 1024
    private const val IO_BUF_SIZE = 64 * 1024
    private const val TAR_BLOCK_SIZE = 512

    private const val INSTALLED_META_FILE = "installed.json"
    private const val STAGING_DIR_NAME = "staging"
    private const val DOWNLOAD_DIR_NAME = "download-tmp"

    const val CODE_BUSY = "BUSY"
    const val CODE_CANCELLED = "CANCELLED"
    const val CODE_NETWORK = "NETWORK_ERROR"
    const val CODE_BAD_MANIFEST = "BAD_MANIFEST"
    const val CODE_UNKNOWN_COMPONENT = "UNKNOWN_COMPONENT"
    const val CODE_SIZE_MISMATCH = "SIZE_MISMATCH"
    const val CODE_CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH"
    const val CODE_EXTRACT_FAILED = "EXTRACT_FAILED"
    const val CODE_VERIFY_FAILED = "VERIFY_FAILED"
    const val CODE_IO = "IO_ERROR"

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
    private val SAFE_ID_RE = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

    private val FALLBACK_DNS = listOf("223.5.5.5", "119.29.29.29", "8.8.8.8")
    private const val MAX_RESOLV_NAMESERVERS = 3

    data class InstallProgress(
        val active: Boolean = false,
        val phase: String = "",
        val percent: Int = 0,
        val detail: String = "",
        val cancelling: Boolean = false,
    )

    data class InstallOutcome(
        val seq: Long = 0L,
        val ok: Boolean = false,
        val cancelled: Boolean = false,
        val code: String = "",
        val message: String = "",
    )

    private data class ManifestComponent(
        val id: String,
        val version: String,
        val size: Long,
        val sha256: String,
        val file: String,
        val requires: List<String>,
        val url: String,
    )

    private data class RuntimeManifest(
        val schema: Int,
        val version: String,
        val abi: String,
        val manifestUrl: String,
        val minAppVersionCode: Int,
        val components: List<ManifestComponent>,
        val rawJson: JSONObject,
    )

    private class CancelledException : IOException("安装已取消")

    private val busy = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val activeConn = AtomicReference<HttpURLConnection?>(null)
    private val outcomeSeq = AtomicLong(0L)
    private val dnsPermWarned = AtomicBoolean(false)

    private val _progress = MutableStateFlow(InstallProgress())
    val progressFlow: StateFlow<InstallProgress> = _progress.asStateFlow()

    private val _lastOutcome = MutableStateFlow<InstallOutcome?>(null)
    val lastOutcomeFlow: StateFlow<InstallOutcome?> = _lastOutcome.asStateFlow()

    @Keep
    @JvmStatic
    fun isBusy(): Boolean = busy.get()

    @Keep
    @JvmStatic
    fun cancel() {
        cancelRequested.set(true)
        val cur = _progress.value
        if (cur.active) {
            _progress.value = cur.copy(cancelling = true, phase = "正在取消…")
        }
        runCatching { activeConn.get()?.disconnect() }
    }

    /**
     * 查询当前运行环境安装状态。
     * 返回 JSON：{"installed":bool,"installedSizeBytes":long,"version":"...","componentVersions":{"agy":"..."},"codexInstalled":bool,"agyInstalled":bool}
     */
    @Keep
    @JvmStatic
    fun status(ctx: Context): String {
        val appCtx = ctx.applicationContext
        val rtDir = LocalCliRunner.runtimeDir(appCtx)
        val rootfs = LocalCliRunner.rootfsDir(appCtx)

        val codexFile = File(rootfs, "opt/codex")
        val agyFile = File(rootfs, "usr/local/bin/agy")
        val codexOk = isRegularFileNoFollow(codexFile) && codexFile.canExecute()
        val agyOk = isRegularFileNoFollow(agyFile) && agyFile.canExecute()
        val installed = rootfs.isDirectory && codexOk && agyOk
        val sizeBytes = if (rootfs.isDirectory) computeDirSizeNoFollow(rootfs) else 0L

        val meta = readInstalledMeta(rtDir)
        val version = meta?.optString("version", "").orEmpty().trim()
        val componentVersionsObj = JSONObject().apply {
            for ((id, ver) in extractInstalledComponentVersions(meta)) {
                put(id, ver)
            }
        }

        return JSONObject()
            .put("installed", installed)
            .put("installedSizeBytes", sizeBytes)
            .put("version", version)
            .put("componentVersions", componentVersionsObj)
            .put("codexInstalled", codexOk)
            .put("agyInstalled", agyOk)
            .toString()
    }

    /** 读取 installed.json 中记录的运行环境总版本号；无记录返回空串。 */
    @Keep
    @JvmStatic
    fun installedEnvVersion(ctx: Context): String {
        val rtDir = LocalCliRunner.runtimeDir(ctx.applicationContext)
        return readInstalledMeta(rtDir)?.optString("version", "").orEmpty().trim()
    }

    /** 读取 installed.json 中记录的各已安装组件版本号映射（如 base / glibc / codex / agy）。 */
    fun installedComponentVersions(ctx: Context): Map<String, String> {
        val rtDir = LocalCliRunner.runtimeDir(ctx.applicationContext)
        return extractInstalledComponentVersions(readInstalledMeta(rtDir))
    }

    /** 读取 installed.json 中指定组件的版本号；无记录返回空串。 */
    @Keep
    @JvmStatic
    fun installedComponentVersion(ctx: Context, componentId: String): String {
        val id = componentId.trim()
        if (id.isEmpty()) return ""
        return installedComponentVersions(ctx)[id].orEmpty()
    }

    private fun extractInstalledComponentVersions(meta: JSONObject?): Map<String, String> {
        val comps = meta?.optJSONObject("components") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = comps.keys()
        while (keys.hasNext()) {
            val id = keys.next().trim()
            if (id.isEmpty()) continue
            val ver = comps.optJSONObject(id)?.optString("version", "").orEmpty().trim()
            if (ver.isNotEmpty()) {
                out[id] = ver
            }
        }
        return out
    }

    /**
     * 同步获取远端 manifest.json（15 秒超时），调用方应在 IO 线程调用。
     * 成功返回包含原 manifest 字段及 "ok":true、"totalSizeBytes":long 的 JSON；
     * 失败返回 {"ok":false,"code":"...","message":"..."}。
     */
    @Keep
    @JvmStatic
    fun fetchManifest(): String {
        return try {
            val manifest = downloadAndParseManifest(checkCancel = false)
            val totalSize = manifest.components.sumOf { it.size }
            val out = JSONObject(manifest.rawJson.toString())
            out.put("ok", true)
            out.put("totalSizeBytes", totalSize)
            out.toString()
        } catch (e: ManifestException) {
            errorJson(e.code, e.message ?: "获取环境清单失败")
        } catch (t: Throwable) {
            Log.w(TAG, "fetchManifest failed: ${t.javaClass.simpleName}: ${t.message}")
            errorJson(CODE_NETWORK, friendlyNetworkError(t))
        }
    }

    /**
     * 在后台线程异步启动安装，进度通过 [progressFlow] 与 [lastOutcomeFlow] 推送。
     * 若已有安装/卸载进行中，返回 false。
     */
    fun startInstallAsync(ctx: Context, ids: String? = null): Boolean {
        if (busy.get()) return false
        val appCtx = ctx.applicationContext
        Thread({
            install(appCtx, ids, null)
        }, "runtime-installer").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /**
     * 同步安装（Java / 反射 / selftest 便捷重载，无进度回调）。
     */
    @Keep
    @JvmStatic
    fun install(ctx: Context, ids: String?): String = install(ctx, ids, null)

    /**
     * 同步安装运行环境（调用方应在 IO 线程调用）。
     *
     * @param ids 组件 ID 列表（逗号分隔或 JSON 数组，如 "base" / "base,codex"；null 或空字符串表示全部安装）
     * @param onProgress 可选进度回调 (phase, percent 0..100)
     */
    fun install(
        ctx: Context,
        ids: String?,
        onProgress: ((phase: String, percent: Int) -> Unit)?,
    ): String {
        val appCtx = ctx.applicationContext
        if (!busy.compareAndSet(false, true)) {
            return errorJson(CODE_BUSY, "环境操作正在进行中")
        }

        cancelRequested.set(false)
        val rtDir = LocalCliRunner.runtimeDir(appCtx)
        val rootfs = LocalCliRunner.rootfsDir(appCtx)
        val stagingDir = File(rtDir, STAGING_DIR_NAME)
        val downloadDir = File(rtDir, DOWNLOAD_DIR_NAME)

        fun emit(phase: String, percent: Int, detail: String = "") {
            val pct = percent.coerceIn(0, 100)
            _progress.value = InstallProgress(
                active = true,
                phase = phase,
                percent = pct,
                detail = detail,
                cancelling = cancelRequested.get(),
            )
            runCatching { onProgress?.invoke(phase, pct) }
        }

        val startedAt = System.currentTimeMillis()
        var finalJson = ""
        var finalOk = false
        var finalCancelled = false
        var finalCode = ""
        var finalMessage = ""

        try {
            rtDir.mkdirs()
            deleteRecursivelyNoFollow(stagingDir)
            deleteRecursivelyNoFollow(downloadDir)
            if (!stagingDir.mkdirs() || !downloadDir.mkdirs()) {
                throw IOException("无法创建临时目录")
            }

            emit("正在获取环境清单…", 1)
            checkNotCancelled()

            val manifest = downloadAndParseManifest(checkCancel = true)
            checkNotCancelled()

            val selected = resolveComponents(manifest, ids)
            val totalDownloadBytes = selected.sumOf { it.size }.coerceAtLeast(1L)
            val downloadedFiles = LinkedHashMap<ManifestComponent, File>()

            // 1. 下载全部选中组件并同步校验 size + sha256（进度 2% ~ 70%）
            var completedDownloadBytes = 0L
            for ((index, comp) in selected.withIndex()) {
                checkNotCancelled()
                val label = componentLabel(comp.id)
                val destFile = File(downloadDir, "${comp.id}.tar.gz")
                val partFile = File(downloadDir, "${comp.id}.tar.gz.part")
                emit(
                    phase = "正在下载 $label（${index + 1}/${selected.size}）",
                    percent = 2 + ((completedDownloadBytes * 68L) / totalDownloadBytes).toInt(),
                    detail = "0.0 / ${formatMb(comp.size)}",
                )

                downloadAndVerifyComponent(comp, partFile, destFile) { compGot ->
                    val overall = completedDownloadBytes + compGot
                    val pct = 2 + ((overall * 68L) / totalDownloadBytes).toInt()
                    emit(
                        phase = "正在下载 $label（${index + 1}/${selected.size}）",
                        percent = pct.coerceIn(2, 70),
                        detail = "${formatMb(compGot)} / ${formatMb(comp.size)}",
                    )
                }
                completedDownloadBytes += comp.size
                downloadedFiles[comp] = destFile
            }

            // 2. 解压到 staging 目录（进度 70% ~ 95%），每解压完一个立即删 .tar.gz 节省存储
            var completedExtractWeight = 0L
            for ((index, comp) in selected.withIndex()) {
                checkNotCancelled()
                val label = componentLabel(comp.id)
                val archive = downloadedFiles[comp]!!
                val basePct = 70 + ((completedExtractWeight * 25L) / totalDownloadBytes).toInt()
                emit(
                    phase = "正在解压 $label（${index + 1}/${selected.size}）",
                    percent = basePct.coerceIn(70, 95),
                    detail = "",
                )
                extractTarGzToStaging(archive, stagingDir) { extractedInComp ->
                    // 压缩比约 2.5x，估算单组件解压进度
                    val estUncompressed = (comp.size * 5L / 2L).coerceAtLeast(comp.size)
                    val frac = (extractedInComp.toDouble() / estUncompressed.toDouble()).coerceIn(0.0, 0.99)
                    val weighted = completedExtractWeight + (comp.size * frac).toLong()
                    val pct = 70 + ((weighted * 25L) / totalDownloadBytes).toInt()
                    emit(
                        phase = "正在解压 $label（${index + 1}/${selected.size}）",
                        percent = pct.coerceIn(70, 95),
                        detail = "已解压 ${formatMb(extractedInComp)}",
                    )
                }
                runCatching { archive.delete() }
                completedExtractWeight += comp.size
            }

            // 3. 原子合并 staging → rootfs（绝不触碰 root/）
            checkNotCancelled()
            emit("正在安装到运行目录…", 96)
            if (!rootfs.exists() && !rootfs.mkdirs()) {
                throw IOException("无法创建 rootfs 目录")
            }
            mergeStagingIntoRootfs(stagingDir, rootfs)

            // 4. 补齐必备运行目录、修复可执行位、更新 etc/resolv.conf
            emit("正在写入网络与目录配置…", 98)
            ensureRuntimeLayout(rtDir, rootfs)
            updateResolvConf(appCtx)

            // 5. 安装后校验核心文件并预检 Codex --disable 特性名
            emit("正在校验安装结果…", 99)
            verifyInstalledComponents(rootfs, selected)
            LocalCliRunner.invalidateCodexFeatureCache()
            if (selected.any { it.id == "codex" }) {
                runCatching { LocalCliRunner.preflightCodexDisableFeatures(appCtx, maxBudgetMs = 5_000L) }
            }

            // 6. 写入安装元数据
            saveInstalledMeta(rtDir, manifest, selected)

            val elapsedMs = System.currentTimeMillis() - startedAt
            val installedIds = JSONArray().apply { selected.forEach { put(it.id) } }
            val resultObj = JSONObject()
                .put("ok", true)
                .put("version", manifest.version)
                .put("components", installedIds)
                .put("downloadedBytes", totalDownloadBytes)
                .put("elapsedMs", elapsedMs)
                .put("message", "环境安装完成")

            finalOk = true
            finalMessage = "环境安装完成"
            finalJson = resultObj.toString()
            emit("安装完成", 100)
            Log.i(
                TAG,
                "install ok: version=${manifest.version}, components=${selected.map { it.id }}, elapsedMs=$elapsedMs",
            )
        } catch (_: CancelledException) {
            finalCancelled = true
            finalCode = CODE_CANCELLED
            finalMessage = "已取消安装"
            finalJson = errorJson(CODE_CANCELLED, finalMessage)
            Log.i(TAG, "install cancelled")
        } catch (e: ManifestException) {
            finalCode = e.code
            finalMessage = e.message ?: "安装失败"
            finalJson = errorJson(finalCode, finalMessage)
            Log.w(TAG, "install failed [${e.code}]: ${e.message}")
        } catch (t: Throwable) {
            finalCode = when {
                cancelRequested.get() -> CODE_CANCELLED
                t is SecurityException -> CODE_EXTRACT_FAILED
                t is IOException -> CODE_IO
                else -> CODE_IO
            }
            finalCancelled = finalCode == CODE_CANCELLED
            finalMessage = if (finalCancelled) "已取消安装" else (t.message?.take(200) ?: t.javaClass.simpleName)
            finalJson = errorJson(finalCode, finalMessage)
            Log.w(TAG, "install error [$finalCode]: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            activeConn.set(null)
            deleteRecursivelyNoFollow(stagingDir)
            deleteRecursivelyNoFollow(downloadDir)
            _progress.value = InstallProgress(active = false)
            _lastOutcome.value = InstallOutcome(
                seq = outcomeSeq.incrementAndGet(),
                ok = finalOk,
                cancelled = finalCancelled,
                code = finalCode,
                message = finalMessage,
            )
            busy.set(false)
        }

        return finalJson
    }

    /**
     * 卸载运行环境：删除 rootfs（含 root/ 下的登录态）、proot 临时目录与安装元数据。
     */
    @Keep
    @JvmStatic
    fun uninstall(ctx: Context): String {
        val appCtx = ctx.applicationContext
        if (!busy.compareAndSet(false, true)) {
            return errorJson(CODE_BUSY, "环境操作正在进行中")
        }
        return try {
            runCatching { LocalAuthManager.cancelLogin(LocalCliRunner.PROVIDER_CODEX) }
            runCatching { LocalAuthManager.cancelLogin(LocalCliRunner.PROVIDER_AGY) }
            LocalCliRunner.invalidateCodexFeatureCache()
            LocalCliRunner.invalidateQuotaCache(null)

            val rtDir = LocalCliRunner.runtimeDir(appCtx)
            val rootfs = LocalCliRunner.rootfsDir(appCtx)
            deleteRecursivelyNoFollow(rootfs)
            deleteRecursivelyNoFollow(File(rtDir, STAGING_DIR_NAME))
            deleteRecursivelyNoFollow(File(rtDir, DOWNLOAD_DIR_NAME))
            deleteRecursivelyNoFollow(File(rtDir, "proot-tmp"))
            deleteRecursivelyNoFollow(File(rtDir, "proot-l2s"))
            deleteRecursivelyNoFollow(File(rtDir, INSTALLED_META_FILE))

            if (rootfs.exists()) {
                errorJson(CODE_IO, "卸载失败：无法完全删除运行环境目录")
            } else {
                Log.i(TAG, "uninstall ok")
                JSONObject()
                    .put("ok", true)
                    .put("message", "已卸载运行环境")
                    .toString()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "uninstall failed: ${t.javaClass.simpleName}: ${t.message}")
            errorJson(CODE_IO, "卸载失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            busy.set(false)
        }
    }

    /**
     * 后台异步更新 etc/resolv.conf（适合 Application.onCreate 启动期调用）。
     */
    fun updateResolvConfIfInstalledAsync(ctx: Context) {
        val appCtx = ctx.applicationContext
        Thread({
            val rootfs = LocalCliRunner.rootfsDir(appCtx)
            if (rootfs.isDirectory && File(rootfs, "etc").isDirectory) {
                runCatching { updateResolvConf(appCtx) }
            }
        }, "runtime-dns-sync").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 根据 Android 当前活动网络（ConnectivityManager LinkProperties）更新 rootfs/etc/resolv.conf。
     * 若无权限或无活动网络，保留已有有效 resolv.conf；若缺失则写入公共 DNS 兜底。
     */
    @Keep
    @JvmStatic
    fun updateResolvConf(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        val rootfs = LocalCliRunner.rootfsDir(appCtx)
        if (!rootfs.isDirectory) return false

        val etcDir = File(rootfs, "etc")
        if (!etcDir.exists() && !etcDir.mkdirs()) return false
        val resolvFile = File(etcDir, "resolv.conf")

        val activeDns = queryActiveNetworkDns(appCtx)
        val content: String = if (activeDns.isNotEmpty()) {
            val merged = LinkedHashSet<String>()
            for (ip in activeDns) {
                if (merged.size >= MAX_RESOLV_NAMESERVERS) break
                merged.add(ip)
            }
            for (fb in FALLBACK_DNS) {
                if (merged.size >= MAX_RESOLV_NAMESERVERS) break
                merged.add(fb)
            }
            buildResolvConfText("# written by AndbnA from active network", merged.toList())
        } else {
            // 无 ACCESS_NETWORK_STATE 或当前无活动网络：若已有有效 resolv.conf 则保留，否则写兜底
            if (hasValidNameserver(resolvFile)) {
                return true
            }
            buildResolvConfText("# written by AndbnA (fallback DNS)", FALLBACK_DNS)
        }

        val existing = runCatching {
            if (isRegularFileNoFollow(resolvFile)) resolvFile.readText(Charsets.UTF_8) else null
        }.getOrNull()
        if (existing == content) {
            return true
        }

        val ok = AtomicFile.write(resolvFile, content)
        if (ok) {
            runCatching { Os.chmod(resolvFile.absolutePath, 0b110_100_100) }
        }
        return ok
    }

    private fun queryActiveNetworkDns(ctx: Context): List<String> {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptyList()
            val net = cm.activeNetwork ?: return emptyList()
            val lp = cm.getLinkProperties(net) ?: return emptyList()
            val v4 = LinkedHashSet<String>()
            val v6 = LinkedHashSet<String>()
            for (addr in lp.dnsServers) {
                if (addr.isAnyLocalAddress) continue
                val raw = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                if (raw.isEmpty() || raw.any { it.isWhitespace() || it < ' ' }) continue
                if (addr is Inet4Address) v4.add(raw) else v6.add(raw)
            }
            buildList(v4.size + v6.size) {
                addAll(v4)
                addAll(v6)
            }
        } catch (se: SecurityException) {
            if (dnsPermWarned.compareAndSet(false, true)) {
                Log.w(TAG, "无法读取活动网络 DNS（缺少 ACCESS_NETWORK_STATE），将保留现有或使用兜底 DNS")
            }
            emptyList()
        } catch (t: Throwable) {
            Log.w(TAG, "读取活动网络 DNS 失败: ${t.javaClass.simpleName}")
            emptyList()
        }
    }

    private fun hasValidNameserver(file: File): Boolean {
        if (!isRegularFileNoFollow(file) || file.length() <= 0L) return false
        return runCatching {
            file.readLines(Charsets.UTF_8).any { line ->
                val t = line.trim()
                t.startsWith("nameserver ") && t.substringAfter("nameserver").trim().isNotEmpty()
            }
        }.getOrDefault(false)
    }

    private fun buildResolvConfText(header: String, servers: List<String>): String = buildString {
        append(header).append('\n')
        for (ip in servers) {
            append("nameserver ").append(ip).append('\n')
        }
        append("options timeout:2 attempts:2\n")
    }

    // ───────────────────────────── Manifest 下载与依赖解析 ─────────────────────────────

    private class ManifestException(val code: String, message: String) : Exception(message)

    private fun downloadAndParseManifest(checkCancel: Boolean): RuntimeManifest {
        var conn: HttpURLConnection? = null
        try {
            conn = openHttpsConnection(
                rawUrl = MANIFEST_URL,
                connectTimeoutMs = MANIFEST_TIMEOUT_MS,
                readTimeoutMs = MANIFEST_TIMEOUT_MS,
                checkCancel = checkCancel,
            )
            if (checkCancel) activeConn.set(conn)
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw ManifestException(CODE_NETWORK, "获取环境清单失败（HTTP $code）")
            }
            val body = readBoundedText(conn.inputStream, MAX_MANIFEST_BYTES, checkCancel)
            return parseManifestJson(body)
        } catch (e: CancelledException) {
            throw e
        } catch (e: ManifestException) {
            throw e
        } catch (t: Throwable) {
            if (checkCancel && cancelRequested.get()) throw CancelledException()
            throw ManifestException(CODE_NETWORK, friendlyNetworkError(t))
        } finally {
            if (checkCancel) activeConn.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }

    private fun parseManifestJson(raw: String): RuntimeManifest {
        val root = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            throw ManifestException(CODE_BAD_MANIFEST, "环境清单 JSON 解析失败")
        }
        val schema = root.optInt("schema", -1)
        if (schema != 1) {
            throw ManifestException(CODE_BAD_MANIFEST, "不支持的环境清单格式（schema=$schema）")
        }
        val version = root.optString("version", "").trim()
        if (version.isEmpty()) {
            throw ManifestException(CODE_BAD_MANIFEST, "环境清单缺少版本号")
        }
        val abi = root.optString("abi", "").trim()
        val manifestUrl = root.optString("manifestUrl", "").trim()
        val minAppVersionCode = root.optInt("minAppVersionCode", 0)
        val arr = root.optJSONArray("components")
            ?: throw ManifestException(CODE_BAD_MANIFEST, "环境清单缺少组件列表")

        val list = ArrayList<ManifestComponent>(arr.length())
        val seenIds = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw ManifestException(CODE_BAD_MANIFEST, "环境清单组件项无效")
            val id = o.optString("id", "").trim()
            if (!SAFE_ID_RE.matches(id) || !seenIds.add(id)) {
                throw ManifestException(CODE_BAD_MANIFEST, "环境清单组件 ID 无效或重复：$id")
            }
            val compVer = o.optString("version", "").trim()
            val size = o.optLong("size", -1L)
            if (size <= 0L) {
                throw ManifestException(CODE_BAD_MANIFEST, "组件 $id 大小无效")
            }
            val sha256 = o.optString("sha256", "").trim().lowercase(Locale.ROOT)
            if (!SHA256_RE.matches(sha256)) {
                throw ManifestException(CODE_BAD_MANIFEST, "组件 $id 校验和格式无效")
            }
            val file = o.optString("file", "").trim()
            val url = o.optString("url", "").trim()
            if (!isHttpsUrl(url)) {
                throw ManifestException(CODE_BAD_MANIFEST, "组件 $id 下载地址不是 HTTPS")
            }
            val reqArr = o.optJSONArray("requires")
            val reqs = ArrayList<String>()
            if (reqArr != null) {
                for (j in 0 until reqArr.length()) {
                    val r = reqArr.optString(j, "").trim()
                    if (r.isNotEmpty()) reqs.add(r)
                }
            }
            list.add(
                ManifestComponent(
                    id = id,
                    version = compVer,
                    size = size,
                    sha256 = sha256,
                    file = file,
                    requires = reqs,
                    url = url,
                ),
            )
        }
        if (list.isEmpty()) {
            throw ManifestException(CODE_BAD_MANIFEST, "环境清单组件列表为空")
        }
        return RuntimeManifest(
            schema = schema,
            version = version,
            abi = abi,
            manifestUrl = manifestUrl,
            minAppVersionCode = minAppVersionCode,
            components = list,
            rawJson = root,
        )
    }

    private fun resolveComponents(manifest: RuntimeManifest, rawIds: String?): List<ManifestComponent> {
        val byId = manifest.components.associateBy { it.id }
        val requested = parseRequestedIds(rawIds)
        val targets = if (requested.isEmpty()) manifest.components.map { it.id } else requested

        val ordered = LinkedHashMap<String, ManifestComponent>()
        val visiting = HashSet<String>()

        fun visit(id: String) {
            if (ordered.containsKey(id)) return
            val comp = byId[id]
                ?: throw ManifestException(CODE_UNKNOWN_COMPONENT, "未知运行环境组件：$id")
            if (!visiting.add(id)) {
                throw ManifestException(CODE_BAD_MANIFEST, "环境清单存在循环依赖：$id")
            }
            for (dep in comp.requires) {
                visit(dep)
            }
            visiting.remove(id)
            ordered[id] = comp
        }

        for (id in targets) {
            visit(id)
        }
        return ordered.values.toList()
    }

    private fun parseRequestedIds(rawIds: String?): List<String> {
        val trimmed = rawIds?.trim().orEmpty()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                ?: throw ManifestException(CODE_UNKNOWN_COMPONENT, "无效的组件 ID 列表")
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        return trimmed.split(',', ' ', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    // ───────────────────────────── HTTPS 下载与校验 ─────────────────────────────

    private fun openHttpsConnection(
        rawUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        checkCancel: Boolean,
    ): HttpURLConnection {
        var currentUrl = rawUrl.trim()
        for (hop in 0..MAX_REDIRECTS) {
            if (checkCancel) checkNotCancelled()
            if (!isHttpsUrl(currentUrl)) {
                throw ManifestException(CODE_NETWORK, "已拒绝非 HTTPS 下载地址")
            }
            val urlObj = URL(currentUrl)
            val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "*/*")
            }
            if (checkCancel) activeConn.set(conn)
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                runCatching { conn.disconnect() }
                if (checkCancel) activeConn.compareAndSet(conn, null)
                if (loc.isEmpty()) {
                    throw ManifestException(CODE_NETWORK, "重定向缺少目标地址（HTTP $code）")
                }
                currentUrl = URL(urlObj, loc).toString()
                continue
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                runCatching { conn.disconnect() }
                throw ManifestException(CODE_NETWORK, "下载链接被降级为非 HTTPS")
            }
            return conn
        }
        throw ManifestException(CODE_NETWORK, "重定向次数过多")
    }

    private fun downloadAndVerifyComponent(
        comp: ManifestComponent,
        partFile: File,
        destFile: File,
        onBytes: (Long) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        try {
            if (partFile.exists()) partFile.delete()
            if (destFile.exists()) destFile.delete()

            conn = openHttpsConnection(
                rawUrl = comp.url,
                connectTimeoutMs = DOWNLOAD_CONNECT_TIMEOUT_MS,
                readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS,
                checkCancel = true,
            )
            activeConn.set(conn)
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw ManifestException(CODE_NETWORK, "下载 ${comp.id} 失败（HTTP $code）")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var got = 0L
            var lastEmitBytes = 0L
            val buf = ByteArray(IO_BUF_SIZE)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { fos ->
                    while (true) {
                        checkNotCancelled()
                        val n = input.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > comp.size) {
                            throw ManifestException(
                                CODE_SIZE_MISMATCH,
                                "组件 ${comp.id} 实际下载大小超过预期（>$got / ${comp.size}）",
                            )
                        }
                        fos.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        if (got - lastEmitBytes >= 256 * 1024L || got == comp.size) {
                            lastEmitBytes = got
                            onBytes(got)
                        }
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }

            checkNotCancelled()
            if (got != comp.size || partFile.length() != comp.size) {
                throw ManifestException(
                    CODE_SIZE_MISMATCH,
                    "组件 ${comp.id} 文件大小校验失败（实际 $got，预期 ${comp.size}）",
                )
            }

            val actualSha = bytesToHex(digest.digest())
            if (!actualSha.equals(comp.sha256, ignoreCase = true)) {
                throw ManifestException(
                    CODE_CHECKSUM_MISMATCH,
                    "组件 ${comp.id} SHA-256 校验失败，文件可能损坏",
                )
            }

            if (!AtomicFile.replace(partFile, destFile)) {
                throw IOException("无法落盘组件缓存文件：${comp.id}")
            }
        } catch (e: CancelledException) {
            runCatching { partFile.delete() }
            throw e
        } catch (e: ManifestException) {
            runCatching { partFile.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            if (cancelRequested.get()) throw CancelledException()
            throw ManifestException(CODE_NETWORK, "下载 ${comp.id} 失败：${friendlyNetworkError(t)}")
        } finally {
            activeConn.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }

    private fun readBoundedText(input: InputStream, maxBytes: Int, checkCancel: Boolean): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        input.use { ins ->
            while (true) {
                if (checkCancel) checkNotCancelled()
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw ManifestException(CODE_BAD_MANIFEST, "环境清单体积超过上限")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    // ───────────────────────────── 纯 Java tar.gz 安全解压 ─────────────────────────────

    private fun extractTarGzToStaging(
        tarGzFile: File,
        stagingDir: File,
        onExtractedBytes: (Long) -> Unit,
    ) {
        val stagingCanonical = stagingDir.canonicalPath
        val header = ByteArray(TAR_BLOCK_SIZE)
        val buf = ByteArray(IO_BUF_SIZE)
        var totalExtracted = 0L
        var lastEmit = 0L

        GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile), IO_BUF_SIZE), IO_BUF_SIZE).use { tarIn ->
            var pendingLongName: String? = null
            var pendingPaxPath: String? = null
            var pendingPaxSize: Long? = null

            while (true) {
                checkNotCancelled()
                val hasHeader = readTarHeaderBlock(tarIn, header)
                if (!hasHeader || isAllZeroBlock(header)) {
                    break
                }
                verifyTarHeaderChecksum(header)

                val rawName = readNullTerminatedUtf8(header, 0, 100)
                val mode = parseOctal(header, 100, 8).toInt()
                val headerSize = parseTarSize(header, 124, 12)
                val typeflag = header[156].toInt().toChar()
                val magic = String(header, 257, 5, Charsets.US_ASCII)
                val prefix = if (magic == "ustar") readNullTerminatedUtf8(header, 345, 155) else ""

                // GNU LongName ('L')
                if (typeflag == 'L') {
                    val data = readExactBytesBounded(tarIn, headerSize, MAX_TAR_META_BYTES)
                    skipTarPadding(tarIn, headerSize)
                    pendingLongName = trimTrailingNul(data)
                    continue
                }
                // PAX Extended Header ('x')
                if (typeflag == 'x') {
                    val data = readExactBytesBounded(tarIn, headerSize, MAX_TAR_META_BYTES)
                    skipTarPadding(tarIn, headerSize)
                    val pax = parsePaxRecords(data)
                    pax["path"]?.let { pendingPaxPath = it }
                    pax["size"]?.toLongOrNull()?.let { pendingPaxSize = it }
                    continue
                }
                // PAX Global Header ('g')
                if (typeflag == 'g') {
                    skipFully(tarIn, headerSize)
                    skipTarPadding(tarIn, headerSize)
                    continue
                }

                val entryRawPath = pendingPaxPath
                    ?: pendingLongName
                    ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                val entrySize = pendingPaxSize ?: headerSize
                pendingLongName = null
                pendingPaxPath = null
                pendingPaxSize = null

                if (entrySize < 0L) {
                    throw IOException("tar 条目大小无效：$entryRawPath")
                }

                when (typeflag) {
                    '1', '2' -> throw SecurityException("压缩包包含禁止的链接条目：$entryRawPath")
                    '3', '4', '6' -> throw SecurityException("压缩包包含禁止的特殊设备条目：$entryRawPath")
                    '5' -> {
                        val rel = sanitizeTarEntryPath(entryRawPath, allowEmpty = true)
                        if (rel.isNotEmpty()) {
                            val dir = resolveSafeStagingTarget(stagingDir, stagingCanonical, rel)
                            ensureNoSymlinkAncestors(stagingDir, rel)
                            if (dir.exists()) {
                                val st = Os.lstat(dir.absolutePath)
                                if (!OsConstants.S_ISDIR(st.st_mode)) {
                                    throw SecurityException("目标目录冲突：$rel")
                                }
                            } else if (!dir.mkdirs() && !dir.isDirectory) {
                                throw IOException("创建目录失败：$rel")
                            }
                            val safeDirMode = (mode and 0b111_111_111) or 0b111_000_000
                            runCatching { Os.chmod(dir.absolutePath, safeDirMode) }
                        }
                        if (entrySize > 0L) {
                            skipFully(tarIn, entrySize)
                            skipTarPadding(tarIn, entrySize)
                        }
                    }
                    '0', '\u0000' -> {
                        val rel = sanitizeTarEntryPath(entryRawPath, allowEmpty = false)
                        val dest = resolveSafeStagingTarget(stagingDir, stagingCanonical, rel)
                        ensureNoSymlinkAncestors(stagingDir, rel)
                        val parent = dest.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                            throw IOException("创建父目录失败：$rel")
                        }
                        val existingStat = runCatching { Os.lstat(dest.absolutePath) }.getOrNull()
                        if (existingStat != null) {
                            if (OsConstants.S_ISLNK(existingStat.st_mode)) {
                                throw SecurityException("拒绝覆盖符号链接：$rel")
                            }
                            if (OsConstants.S_ISDIR(existingStat.st_mode)) {
                                throw IOException("普通文件与目录冲突：$rel")
                            }
                            dest.delete()
                        }

                        var remaining = entrySize
                        FileOutputStream(dest).use { fos ->
                            while (remaining > 0L) {
                                checkNotCancelled()
                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val n = tarIn.read(buf, 0, toRead)
                                if (n <= 0) {
                                    throw EOFException("tar 归档提前结束：$rel")
                                }
                                fos.write(buf, 0, n)
                                remaining -= n
                                totalExtracted += n
                                if (totalExtracted - lastEmit >= 1024 * 1024L) {
                                    lastEmit = totalExtracted
                                    onExtractedBytes(totalExtracted)
                                }
                            }
                            fos.flush()
                        }
                        skipTarPadding(tarIn, entrySize)
                        val safeFileMode = (mode and 0b111_111_111) or 0b110_000_000
                        Os.chmod(dest.absolutePath, safeFileMode)
                    }
                    else -> throw SecurityException("压缩包包含不支持的条目类型（$typeflag）：$entryRawPath")
                }
            }
        }
        onExtractedBytes(totalExtracted)
    }

    private fun sanitizeTarEntryPath(rawPath: String, allowEmpty: Boolean): String {
        if (rawPath.contains('\u0000') || rawPath.contains('\\')) {
            throw SecurityException("tar 条目路径包含非法字符")
        }
        if (rawPath.startsWith("/")) {
            throw SecurityException("tar 拒绝绝对路径：$rawPath")
        }
        var p = rawPath
        while (p.startsWith("./")) {
            p = p.removePrefix("./")
        }
        while (p.endsWith("/")) {
            p = p.dropLast(1)
        }
        if (p.isEmpty() || p == ".") {
            if (allowEmpty) return ""
            throw SecurityException("tar 文件路径为空：$rawPath")
        }
        val segments = p.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") {
                throw SecurityException("tar 拒绝非法路径段：$rawPath")
            }
        }
        // 严禁覆盖 root/ 与 home/ 下的登录凭据目录
        if (segments.first() == "root" || segments.first() == "home") {
            throw SecurityException("tar 拒绝写入凭据隔离目录：$rawPath")
        }
        return segments.joinToString("/")
    }

    private fun resolveSafeStagingTarget(stagingDir: File, stagingCanonical: String, relPath: String): File {
        val target = File(stagingDir, relPath)
        val canon = target.canonicalPath
        if (!canon.startsWith("$stagingCanonical${File.separator}")) {
            throw SecurityException("tar 路径逃逸：$relPath")
        }
        return target
    }

    private fun ensureNoSymlinkAncestors(baseDir: File, relPath: String) {
        var cur = baseDir
        for (seg in relPath.split('/')) {
            cur = File(cur, seg)
            val st = runCatching { Os.lstat(cur.absolutePath) }.getOrNull() ?: break
            if (OsConstants.S_ISLNK(st.st_mode)) {
                throw SecurityException("检测到符号链接路径：$relPath")
            }
        }
    }

    private fun readTarHeaderBlock(input: InputStream, block: ByteArray): Boolean {
        var offset = 0
        while (offset < block.size) {
            val n = input.read(block, offset, block.size - offset)
            if (n < 0) {
                if (offset == 0) return false
                throw EOFException("tar 头数据不完整")
            }
            offset += n
        }
        return true
    }

    private fun isAllZeroBlock(block: ByteArray): Boolean {
        for (b in block) {
            if (b.toInt() != 0) return false
        }
        return true
    }

    private fun verifyTarHeaderChecksum(header: ByteArray) {
        val expected = parseOctal(header, 148, 8)
        var unsignedSum = 0L
        var signedSum = 0L
        for (i in 0 until TAR_BLOCK_SIZE) {
            if (i in 148..155) {
                unsignedSum += 32L
                signedSum += 32L
            } else {
                val b = header[i]
                unsignedSum += (b.toInt() and 0xFF).toLong()
                signedSum += b.toLong()
            }
        }
        if (expected != unsignedSum && expected != signedSum) {
            throw IOException("tar 头校验和无效（header=$expected, calc=$unsignedSum）")
        }
    }

    private fun readNullTerminatedUtf8(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        val limit = offset + len
        while (end < limit && buf[end].toInt() != 0) {
            end++
        }
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        var result = 0L
        var started = false
        val limit = offset + len
        for (i in offset until limit) {
            val c = buf[i].toInt() and 0xFF
            if (c == 0) break
            if (c == ' '.code) {
                if (started) break
                continue
            }
            if (c !in '0'.code..'7'.code) {
                throw IOException("tar 八进制字段无效")
            }
            started = true
            result = (result shl 3) or (c - '0'.code).toLong()
        }
        return result
    }

    private fun parseTarSize(buf: ByteArray, offset: Int, len: Int): Long {
        val first = buf[offset].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            // GNU base-256 正数编码
            var result = (first and 0x7F).toLong()
            for (i in (offset + 1) until (offset + len)) {
                result = (result shl 8) or (buf[i].toInt() and 0xFF).toLong()
            }
            return result
        }
        return parseOctal(buf, offset, len)
    }

    private fun readExactBytesBounded(input: InputStream, size: Long, maxBytes: Int): ByteArray {
        if (size < 0L || size > maxBytes.toLong()) {
            throw IOException("tar 扩展元数据超过上限：$size")
        }
        val out = ByteArray(size.toInt())
        var offset = 0
        while (offset < out.size) {
            val n = input.read(out, offset, out.size - offset)
            if (n < 0) throw EOFException("tar 扩展元数据提前结束")
            offset += n
        }
        return out
    }

    private fun trimTrailingNul(bytes: ByteArray): String {
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun parsePaxRecords(bytes: ByteArray): Map<String, String> {
        val map = HashMap<String, String>()
        var pos = 0
        while (pos < bytes.size) {
            var sp = pos
            while (sp < bytes.size && bytes[sp].toInt() != ' '.code) sp++
            if (sp >= bytes.size) break
            val recLen = String(bytes, pos, sp - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            if (recLen <= 0 || pos + recLen > bytes.size) break
            val contentStart = sp + 1
            val contentEnd = (pos + recLen - 1).coerceAtLeast(contentStart)
            val line = String(bytes, contentStart, contentEnd - contentStart, Charsets.UTF_8)
            val eq = line.indexOf('=')
            if (eq > 0) {
                map[line.substring(0, eq)] = line.substring(eq + 1)
            }
            pos += recLen
        }
        return map
    }

    private fun skipTarPadding(input: InputStream, entrySize: Long) {
        val rem = entrySize % TAR_BLOCK_SIZE.toLong()
        if (rem != 0L) {
            skipFully(input, TAR_BLOCK_SIZE.toLong() - rem)
        }
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(4096)
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped > 0L) {
                left -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
                if (n < 0) throw EOFException("tar 跳过填充数据时遇到 EOF")
                left -= n
            }
        }
    }

    // ───────────────────────────── 合并、目录结构与安装校验 ─────────────────────────────

    private fun mergeStagingIntoRootfs(stagingDir: File, rootfs: File) {
        val children = stagingDir.listFiles() ?: return
        for (child in children) {
            // 双重防线：绝不触碰 rootfs/root 与 rootfs/home 下的登录态
            if (child.name == "root" || child.name == "home") continue
            mergeEntryRecursive(child, File(rootfs, child.name))
        }
    }

    private fun mergeEntryRecursive(src: File, dst: File) {
        val srcStat = Os.lstat(src.absolutePath)
        val srcMode = srcStat.st_mode and 0b111_111_111
        if (OsConstants.S_ISLNK(srcStat.st_mode)) {
            throw SecurityException("拒绝合并符号链接：${src.name}")
        }
        if (OsConstants.S_ISDIR(srcStat.st_mode)) {
            val dstStat = runCatching { Os.lstat(dst.absolutePath) }.getOrNull()
            if (dstStat != null) {
                if (OsConstants.S_ISLNK(dstStat.st_mode) || !OsConstants.S_ISDIR(dstStat.st_mode)) {
                    Os.remove(dst.absolutePath)
                }
            }
            if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) {
                throw IOException("无法创建目标目录：${dst.name}")
            }
            runCatching { Os.chmod(dst.absolutePath, srcMode or 0b111_000_000) }
            val sub = src.listFiles() ?: return
            for (c in sub) {
                mergeEntryRecursive(c, File(dst, c.name))
            }
        } else if (OsConstants.S_ISREG(srcStat.st_mode)) {
            val parent = dst.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("无法创建目标父目录：${dst.name}")
            }
            val dstStat = runCatching { Os.lstat(dst.absolutePath) }.getOrNull()
            if (dstStat != null && OsConstants.S_ISLNK(dstStat.st_mode)) {
                Os.remove(dst.absolutePath)
            }
            if (!AtomicFile.replace(src, dst)) {
                throw IOException("原子替换文件失败：${dst.name}")
            }
            Os.chmod(dst.absolutePath, srcMode or 0b110_000_000)
        }
    }

    private fun ensureRuntimeLayout(rtDir: File, rootfs: File) {
        File(rtDir, "proot-tmp").mkdirs()
        File(rtDir, "proot-l2s").mkdirs()

        val requiredDirs = listOf(
            "proc",
            "dev",
            "dev/shm",
            "tmp",
            "etc",
            "home/codex",
            "home/codex/work",
            "home/codex/.codex",
            "home/agy",
            "home/agy/work",
            "home/agy/.gemini",
            "home/agy/.gemini/config",
        )
        for (rel in requiredDirs) {
            val d = File(rootfs, rel)
            if (!d.exists()) d.mkdirs()
        }

        // 确保核心可执行文件具备 +x 权限
        val execTargets = listOf(
            "opt/codex",
            "usr/local/bin/agy",
            "lib/ld-linux-aarch64.so.1",
            "lib/aarch64-linux-gnu/libc.so.6",
        )
        for (rel in execTargets) {
            val f = File(rootfs, rel)
            if (isRegularFileNoFollow(f)) {
                runCatching { Os.chmod(f.absolutePath, 0b111_101_101) }
            }
        }
    }

    private fun verifyInstalledComponents(rootfs: File, selected: List<ManifestComponent>) {
        val selectedIds = selected.map { it.id }.toSet()
        if ("base" in selectedIds) {
            val cert = File(rootfs, "etc/ssl/certs/ca-certificates.crt")
            val hosts = File(rootfs, "etc/hosts")
            val resolv = File(rootfs, "etc/resolv.conf")
            if (!isRegularFileNoFollow(cert) || !isRegularFileNoFollow(hosts) || !isRegularFileNoFollow(resolv)) {
                throw ManifestException(CODE_VERIFY_FAILED, "基础配置文件校验失败")
            }
        }
        if ("glibc" in selectedIds) {
            val ld = File(rootfs, "lib/ld-linux-aarch64.so.1")
            val libc = File(rootfs, "lib/aarch64-linux-gnu/libc.so.6")
            if (!isRegularFileNoFollow(ld) || !isRegularFileNoFollow(libc)) {
                throw ManifestException(CODE_VERIFY_FAILED, "glibc 运行库校验失败")
            }
        }
        if ("codex" in selectedIds) {
            val codex = File(rootfs, "opt/codex")
            if (!isRegularFileNoFollow(codex) || !codex.canExecute()) {
                throw ManifestException(CODE_VERIFY_FAILED, "Codex 可执行文件校验失败（opt/codex）")
            }
        }
        if ("agy" in selectedIds) {
            val agy = File(rootfs, "usr/local/bin/agy")
            if (!isRegularFileNoFollow(agy) || !agy.canExecute()) {
                throw ManifestException(CODE_VERIFY_FAILED, "Antigravity 可执行文件校验失败（usr/local/bin/agy）")
            }
        }
    }

    private fun readInstalledMeta(rtDir: File): JSONObject? {
        val f = File(rtDir, INSTALLED_META_FILE)
        if (!isRegularFileNoFollow(f)) return null
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun saveInstalledMeta(
        rtDir: File,
        manifest: RuntimeManifest,
        installedNow: List<ManifestComponent>,
    ) {
        val prev = readInstalledMeta(rtDir)
        val compsObj = prev?.optJSONObject("components")?.let { JSONObject(it.toString()) } ?: JSONObject()
        for (c in installedNow) {
            compsObj.put(
                c.id,
                JSONObject()
                    .put("version", c.version)
                    .put("size", c.size)
                    .put("sha256", c.sha256),
            )
        }
        val meta = JSONObject()
            .put("schema", manifest.schema)
            .put("version", manifest.version)
            .put("abi", manifest.abi)
            .put("installedAtMs", System.currentTimeMillis())
            .put("components", compsObj)
        AtomicFile.write(File(rtDir, INSTALLED_META_FILE), meta.toString(2))
    }

    // ───────────────────────────── 工具方法 ─────────────────────────────

    private fun checkNotCancelled() {
        if (cancelRequested.get()) throw CancelledException()
    }

    private fun isHttpsUrl(url: String): Boolean =
        url.trim().startsWith("https://", ignoreCase = true)

    private fun isRegularFileNoFollow(file: File): Boolean {
        val st = runCatching { Os.lstat(file.absolutePath) }.getOrNull() ?: return false
        return OsConstants.S_ISREG(st.st_mode)
    }

    private fun computeDirSizeNoFollow(dir: File): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val st = runCatching { Os.lstat(cur.absolutePath) }.getOrNull() ?: continue
            if (OsConstants.S_ISLNK(st.st_mode)) continue
            if (OsConstants.S_ISREG(st.st_mode)) {
                total += st.st_size.coerceAtLeast(0L)
            } else if (OsConstants.S_ISDIR(st.st_mode)) {
                val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
                for (c in children) stack.add(c)
            }
        }
        return total
    }

    private fun deleteRecursivelyNoFollow(target: File) {
        val path = target.absolutePath
        val st = runCatching { Os.lstat(path) }.getOrNull() ?: return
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

    private fun componentLabel(id: String): String = when (id) {
        "base" -> "基础配置"
        "glibc" -> "运行库"
        "codex" -> "Codex"
        "agy" -> "Antigravity"
        else -> id
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)

    private fun bytesToHex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    private fun friendlyNetworkError(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "网络连接超时，请检查网络后重试"
        is java.net.UnknownHostException -> "无法解析 GitHub 域名，请检查网络连接"
        is javax.net.ssl.SSLException -> "TLS 安全连接失败，请检查网络环境"
        else -> "网络请求失败：${t.message?.take(120) ?: t.javaClass.simpleName}"
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()
}
