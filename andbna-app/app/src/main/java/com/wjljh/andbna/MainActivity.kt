package com.wjljh.andbna

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.wjljh.andbna.data.initAppContext
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.LocalAuthManager
import com.wjljh.andbna.local.LocalCliBridge
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.PullBack
import com.wjljh.andbna.local.RuntimeInstaller
import com.wjljh.andbna.local.UpdateInstaller
import com.wjljh.andbna.ui.AndbnATheme
import com.wjljh.andbna.ui.PanelApp
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotHost.init(this)
        // 「自动拉回」默认启用：界面一起来就挂上监督线程，并立刻判一次
        // （poke = supervise + 马上 tick；重启后不用等 20s 的第一个周期）
        PullBack.poke(this)
        // 界面模式（miuix / material）的持久化初值：设置页切换后写回，冷启动在这里读
        // 主题页（kit 的 ColorPaletteScreen）落盘在 "settings" 里：这里灌 Context 并挂变更监听，
        // 主题页一改值根层就重组，不用重启
        initAppContext(this)
        // 左侧那条细竖线是 MIUI 的 com.miui.securitycenter/.FloatingWindow（SYSTEM_ALERT 浮窗），
        // 不属于本 App 的界面；API 31+ 可以要求系统在我们窗口上隐藏这类 overlay。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching { window.setHideOverlayWindows(true) }
        }
        enableEdgeToEdge()
        setContent {
            AndbnATheme {
                PanelApp()
            }
        }
        // 下载完成通知点下来：带着安装包路径进 Activity（前台）→ 校验 + 安装
        handleUpdateIntent(intent)
        // 启动时后台清理过期的自检报告文件
        val rtDir = LocalCliRunner.runtimeDir(applicationContext)
        Thread({ cleanupExpiredSelftestReports(rtDir) }, "selftest-sweep").apply {
            isDaemon = true
            start()
        }
        handleLocalCliSelftestIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
        handleLocalCliSelftestIntent(intent)
    }

    /**
     * 临时自检入口：通过 adb am start 传入 local_cli_selftest_provider + local_cli_selftest_token
     * 触发本地模型调用或登录自检，将脱敏后的结果与诊断信息落盘到 files/model-runtime/<outName>（默认 selftest.json）。
     *
     * 安全要求：
     * - `files/model-runtime/selftest.enabled` 必须为本应用 UID 属主的普通文件，内容为 16~128 位随机 token；
     * - Intent extra `local_cli_selftest_token` 必须与开关文件内 token 常量时间匹配，命中后立即原子删除开关文件；
     * - `auth_*` 自检结果默认不落盘 `rawJson`、`url`、`userCode`、`loginId` 原文，仅记录存在性与安全状态字段；
     * - 自检报告以 0600 落盘并按短 TTL（10 分钟）自动清理。
     *
     * 可选 extra `local_cli_selftest_action`：
     * - 缺省：走原模型补全自检
     * - auth_status / auth_start / auth_poll / auth_submit / auth_cancel / auth_logout / auth_start_cancel：
     *   调用 LocalAuthManager 对应方法并落盘脱敏 JSON 结果
     */
    private fun handleLocalCliSelftestIntent(intent: Intent?) {
        if (intent == null || !intent.hasExtra(EXTRA_SELFTEST_PROVIDER)) return

        val providedToken = intent.getStringExtra(EXTRA_SELFTEST_TOKEN).orEmpty().trim()
        val provider = intent.getStringExtra(EXTRA_SELFTEST_PROVIDER).orEmpty().trim()
        val action = intent.getStringExtra(EXTRA_SELFTEST_ACTION).orEmpty().trim().lowercase()
        val code = intent.getStringExtra(EXTRA_SELFTEST_CODE).orEmpty()
        val ids = intent.getStringExtra(EXTRA_SELFTEST_IDS).orEmpty().trim()
        val prompt = intent.getStringExtra(EXTRA_SELFTEST_PROMPT).orEmpty().ifBlank { "只回复两个字：收到" }
        val timeoutSec = intent.getIntExtra(EXTRA_SELFTEST_TIMEOUT, 60)
        val model = intent.getStringExtra(EXTRA_SELFTEST_MODEL).orEmpty().trim()
        val quotaLimitPercent = intent.getIntExtra(EXTRA_SELFTEST_QUOTA_LIMIT, 0).coerceIn(0, 100)
        val webSearch = intent.getBooleanExtra(EXTRA_SELFTEST_WEB_SEARCH, false)
        // 忽略外部传入的 backend（不允许通过自检入口选 su）
        val outName = sanitizeSelftestOutName(intent.getStringExtra(EXTRA_SELFTEST_OUT))

        // 无论校验是否通过，均立刻移除所有自检 extra，避免 Activity 重建或被拒后残留
        intent.removeExtra(EXTRA_SELFTEST_TOKEN)
        intent.removeExtra(EXTRA_SELFTEST_PROVIDER)
        intent.removeExtra(EXTRA_SELFTEST_ACTION)
        intent.removeExtra(EXTRA_SELFTEST_CODE)
        intent.removeExtra(EXTRA_SELFTEST_IDS)
        intent.removeExtra(EXTRA_SELFTEST_PROMPT)
        intent.removeExtra(EXTRA_SELFTEST_TIMEOUT)
        intent.removeExtra(EXTRA_SELFTEST_MODEL)
        intent.removeExtra(EXTRA_SELFTEST_QUOTA_LIMIT)
        intent.removeExtra(EXTRA_SELFTEST_WEB_SEARCH)
        intent.removeExtra(EXTRA_SELFTEST_BACKEND)
        intent.removeExtra(EXTRA_SELFTEST_OUT)

        if (provider.isBlank()) return
        // exported Activity 防外部拉起：一次性随机 token 开关文件（O_NOFOLLOW + UID 校验 + 常量时间比对 + 原子删除）
        if (!consumeSelftestSwitchToken(applicationContext, providedToken)) return

        val app = applicationContext
        Thread({
            val rtDir = LocalCliRunner.runtimeDir(app).apply { mkdirs() }
            cleanupExpiredSelftestReports(rtDir, excludeName = outName)
            val outFile = File(rtDir, outName)
            val startedAt = System.currentTimeMillis()

            if (action.startsWith("runtime_")) {
                val report = JSONObject()
                    .put("action", action)
                    .put("ids", ids)
                    .put("uid", android.os.Process.myUid())
                    .put("pid", android.os.Process.myPid())
                    .put("targetSdk", app.applicationInfo.targetSdkVersion)
                    .put("timestampMs", startedAt)

                try {
                    val raw = when (action) {
                        "runtime_status" -> RuntimeInstaller.status(app)
                        "runtime_manifest" -> RuntimeInstaller.fetchManifest()
                        "runtime_install" -> {
                            val phases = org.json.JSONArray()
                            var lastPhase = ""
                            val res = RuntimeInstaller.install(app, ids.ifBlank { null }) { phase, pct ->
                                if (phase != lastPhase) {
                                    lastPhase = phase
                                    phases.put("$phase ($pct%)")
                                }
                            }
                            report.put("phases", phases)
                            res
                        }
                        "runtime_uninstall" -> RuntimeInstaller.uninstall(app)
                        else -> JSONObject().put("ok", false).put("error", "unknown action").toString()
                    }
                    val parsed = runCatching { JSONObject(raw) }.getOrNull()
                    report.put("result", parsed ?: raw)
                    report.put("statusAfter", runCatching { JSONObject(RuntimeInstaller.status(app)) }.getOrNull())
                } catch (t: Throwable) {
                    report.put("ok", false).put("error", t.javaClass.simpleName)
                }

                report.put("elapsedMs", System.currentTimeMillis() - startedAt)
                writePrivateReport0600(outFile, report.toString(2))
                scheduleShortTermReportCleanup(outFile)
                android.util.Log.i("LocalCliSelftest", "runtime action=$action -> ${outFile.name}")
                return@Thread
            }

            if (action.startsWith("auth_")) {
                val report = JSONObject()
                    .put("action", action)
                    .put("provider", provider)
                    .put("uid", android.os.Process.myUid())
                    .put("pid", android.os.Process.myPid())
                    .put("targetSdk", app.applicationInfo.targetSdkVersion)
                    .put("timestampMs", startedAt)

                try {
                    when (action) {
                        "auth_status" -> {
                            val raw = LocalAuthManager.status(provider)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = false))
                        }
                        "auth_start" -> {
                            val raw = LocalAuthManager.startLogin(provider)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = true))
                        }
                        "auth_poll" -> {
                            val raw = LocalAuthManager.pollLogin(provider)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = false))
                        }
                        "auth_submit" -> {
                            val raw = LocalAuthManager.submitCode(provider, code)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = false))
                        }
                        "auth_cancel" -> {
                            val raw = LocalAuthManager.cancelLogin(provider)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = false))
                        }
                        "auth_logout" -> {
                            val raw = LocalAuthManager.logout(provider)
                            report.put("result", redactAuthResultForSelftest(raw, includeLoginFields = false))
                        }
                        "auth_start_cancel" -> {
                            val startRaw = LocalAuthManager.startLogin(provider)
                            val pollPendingRaw = LocalAuthManager.pollLogin(provider)
                            val cancelRaw = LocalAuthManager.cancelLogin(provider)
                            val pollAfterRaw = LocalAuthManager.pollLogin(provider)
                            report.put("startLogin", redactAuthResultForSelftest(startRaw, includeLoginFields = true))
                            report.put("pollPending", redactAuthResultForSelftest(pollPendingRaw, includeLoginFields = false))
                            report.put("cancelLogin", redactAuthResultForSelftest(cancelRaw, includeLoginFields = false))
                            report.put("pollAfterCancel", redactAuthResultForSelftest(pollAfterRaw, includeLoginFields = false))
                        }
                        else -> {
                            report.put("ok", false).put("error", "unknown action")
                        }
                    }
                } catch (t: Throwable) {
                    report.put("ok", false).put("error", t.javaClass.simpleName)
                }

                report.put("elapsedMs", System.currentTimeMillis() - startedAt)
                writePrivateReport0600(outFile, report.toString(2))
                scheduleShortTermReportCleanup(outFile)
                android.util.Log.i("LocalCliSelftest", "auth action=$action provider=$provider -> ${outFile.name}")
                return@Thread
            }

            if (action == "models") {
                val choices = runCatching { LocalCliRunner.listModels(app, provider) }.getOrDefault(emptyList())
                writePrivateReport0600(outFile, JSONObject().put("models", org.json.JSONArray(choices)).toString())
                scheduleShortTermReportCleanup(outFile)
                return@Thread
            }

            val requestId = UUID.randomUUID().toString()
            val reqJson = JSONObject()
                .put("provider", provider)
                .put("prompt", prompt)
                .put("timeoutSec", timeoutSec)
                .put("model", model)
                .put("requestId", requestId)
                .apply {
                    if (action == "vision") {
                        // 仅允许应用自带的测试图片，绝不从 Intent 读取路径。
                        val bytes = app.resources.openRawResource(R.drawable.ic_launcher_foreground).use { it.readBytes() }
                        put("image", "data:image/png;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                    } else if (action == "generate") {
                        val bot = "selftest_" + requestId
                        File(app.filesDir, "localbot/$bot").mkdirs()
                        put("stickerBot", bot)
                    }
                }
                .put("quotaLimitPercent", quotaLimitPercent)
                .put("webSearch", webSearch)
                .toString()

            val report = JSONObject()
                .put("requestId", requestId)
                .put("provider", provider)
                .put("quotaLimitPercent", quotaLimitPercent)
                .put("webSearch", webSearch)
                .put("backendRequested", "auto")
                .put("uid", android.os.Process.myUid())
                .put("pid", android.os.Process.myPid())
                .put("targetSdk", app.applicationInfo.targetSdkVersion)
                .put("nativeLibraryDir", app.applicationInfo.nativeLibraryDir)
                .put("timestampMs", startedAt)

            try {
                val bridgeJson = LocalCliBridge.complete(reqJson)
                val parsed = runCatching { JSONObject(bridgeJson) }.getOrNull()
                val diag = LocalCliRunner.takeDiagnostic(requestId) ?: LocalCliRunner.Diagnostic()
                report.put("bridgeJson", bridgeJson)
                    .put("ok", parsed?.optBoolean("ok", false) ?: false)
                    .put("text", parsed?.optString("text", "") ?: "")
                    .put("code", parsed?.optString("code", "") ?: "")
                    .put("message", parsed?.optString("message", "") ?: "")
                    .put("backendUsed", diag.backendUsed)
                    .put("exitCode", diag.exitCode)
                    .put("elapsedMs", diag.elapsedMs)
                    .put("stderr", diag.stderr)
                    .put("prootDiag", diag.prootDiag)
            } catch (t: Throwable) {
                report.put("ok", false)
                    .put("code", "EXCEPTION")
                    .put("message", t.javaClass.simpleName)
            }

            writePrivateReport0600(outFile, report.toString(2))
            scheduleShortTermReportCleanup(outFile)
            android.util.Log.i("LocalCliSelftest", "done -> ${outFile.name}: ok=${report.optBoolean("ok")}")
        }, "local-cli-selftest").start()
    }

    private fun consumeSelftestSwitchToken(ctx: Context, providedToken: String): Boolean {
        if (!SAFE_SELFTEST_TOKEN_REGEX.matches(providedToken)) return false
        val switchFile = File(LocalCliRunner.runtimeDir(ctx), "selftest.enabled")
        synchronized(selftestSwitchLock) {
            val fd = try {
                Os.open(switchFile.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            } catch (_: Throwable) {
                return false
            }
            var closeManually = true
            try {
                val st = Os.fstat(fd)
                if (!OsConstants.S_ISREG(st.st_mode)) return false
                if (st.st_uid != android.os.Process.myUid()) return false
                val ageMs = System.currentTimeMillis() - st.st_mtime * 1000L
                if (ageMs > SELFTEST_SWITCH_TTL_MS) {
                    runCatching { switchFile.delete() }
                    return false
                }
                if (st.st_size < 16L || st.st_size > 256L) return false
                closeManually = false
                val rawBytes = FileInputStream(fd).use { fis ->
                    val buf = ByteArray(257)
                    val n = fis.read(buf)
                    if (n <= 0 || n > 256) return false
                    buf.copyOf(n)
                }
                val expectedToken = String(rawBytes, Charsets.UTF_8).trim()
                if (!SAFE_SELFTEST_TOKEN_REGEX.matches(expectedToken)) return false
                val matched = MessageDigest.isEqual(
                    expectedToken.toByteArray(Charsets.UTF_8),
                    providedToken.toByteArray(Charsets.UTF_8),
                )
                if (!matched) return false
                return switchFile.delete()
            } catch (_: Throwable) {
                return false
            } finally {
                if (closeManually) {
                    runCatching { Os.close(fd) }
                }
            }
        }
    }

    private fun redactAuthResultForSelftest(rawJson: String, includeLoginFields: Boolean): JSONObject {
        val parsed = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return JSONObject().put("parseOk", false)
        val out = JSONObject()
        val safeKeys = listOf(
            "ok",
            "code",
            "message",
            "installed",
            "loggedIn",
            "authState",
            "state",
            "detail",
            "cancelled",
            "stage",
            "reasonCode",
            "exitCode",
            "elapsedMs",
            "stderrCaptured",
            "outputDrained",
        )
        for (k in safeKeys) {
            if (parsed.has(k) && !parsed.isNull(k)) {
                out.put(k, parsed.opt(k))
            }
        }
        val hasAnyLoginField = includeLoginFields ||
            parsed.has("url") ||
            parsed.has("userCode") ||
            parsed.has("loginId")
        if (hasAnyLoginField) {
            val url = parsed.optString("url", "").trim()
            val userCode = parsed.optString("userCode", "").trim()
            val loginId = parsed.optString("loginId", "").trim()
            out.put("hasUrl", url.isNotEmpty())
            out.put("hasUserCode", userCode.isNotEmpty())
            out.put("hasLoginId", loginId.isNotEmpty())
            if (url.isNotEmpty()) {
                val safeHost = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
                if (safeHost.isNotEmpty()) {
                    out.put("urlHost", safeHost)
                }
            }
        }
        return out
    }

    private fun writePrivateReport0600(file: File, content: String) {
        runCatching {
            // 若已有符号链接或旧文件，先 unlink 再以 O_NOFOLLOW | 0600 写入
            val existing = runCatching { Os.lstat(file.absolutePath) }.getOrNull()
            if (existing != null && !OsConstants.S_ISREG(existing.st_mode)) {
                Os.remove(file.absolutePath)
            }
            val fd = Os.open(
                file.absolutePath,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_NOFOLLOW,
                0b110_000_000,
            )
            var closeManually = true
            try {
                val st = Os.fstat(fd)
                if (!OsConstants.S_ISREG(st.st_mode)) return
                closeManually = false
                FileOutputStream(fd).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
                runCatching { Os.chmod(file.absolutePath, 0b110_000_000) }
            } finally {
                if (closeManually) {
                    runCatching { Os.close(fd) }
                }
            }
        }
    }

    private fun cleanupExpiredSelftestReports(rtDir: File, excludeName: String? = null) {
        val now = System.currentTimeMillis()
        val files = runCatching { rtDir.listFiles() }.getOrNull() ?: return
        for (f in files) {
            val name = f.name
            if (name == excludeName || name == "selftest.enabled" || !name.endsWith(".json")) continue
            val st = runCatching { Os.lstat(f.absolutePath) }.getOrNull() ?: continue
            if (!OsConstants.S_ISREG(st.st_mode)) continue
            if (now - st.st_mtime * 1000L >= SELFTEST_REPORT_TTL_MS) {
                runCatching { f.delete() }
            }
        }
    }

    private fun scheduleShortTermReportCleanup(outFile: File) {
        val writtenMtime = runCatching { outFile.lastModified() }.getOrDefault(0L)
        Thread({
            runCatching { Thread.sleep(SELFTEST_REPORT_TTL_MS) }
            runCatching {
                val st = Os.lstat(outFile.absolutePath)
                if (OsConstants.S_ISREG(st.st_mode)) {
                    val curMtime = outFile.lastModified()
                    if (writtenMtime == 0L || curMtime == writtenMtime) {
                        outFile.delete()
                    }
                }
            }
        }, "selftest-expire").apply {
            isDaemon = true
            start()
        }
    }

    private fun sanitizeSelftestOutName(raw: String?): String {
        val trimmed = raw.orEmpty().trim()
        if (trimmed.isEmpty() ||
            trimmed.length > 128 ||
            trimmed == "." ||
            trimmed == ".." ||
            trimmed == "selftest.enabled" ||
            !trimmed.endsWith(".json") ||
            !SAFE_SELFTEST_OUT_REGEX.matches(trimmed)
        ) {
            return "selftest.json"
        }
        return trimmed
    }

    companion object {
        private val selftestSwitchLock = Any()
        private const val SELFTEST_SWITCH_TTL_MS = 10L * 60L * 1000L
        private const val SELFTEST_REPORT_TTL_MS = 10L * 60L * 1000L
        private val SAFE_SELFTEST_OUT_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val SAFE_SELFTEST_TOKEN_REGEX = Regex("^[A-Za-z0-9._-]{16,128}$")
        private const val EXTRA_SELFTEST_TOKEN = "local_cli_selftest_token"
        private const val EXTRA_SELFTEST_PROVIDER = "local_cli_selftest_provider"
        private const val EXTRA_SELFTEST_ACTION = "local_cli_selftest_action"
        private const val EXTRA_SELFTEST_CODE = "local_cli_selftest_code"
        private const val EXTRA_SELFTEST_IDS = "local_cli_selftest_ids"
        private const val EXTRA_SELFTEST_PROMPT = "local_cli_selftest_prompt"
        private const val EXTRA_SELFTEST_TIMEOUT = "local_cli_selftest_timeout"
        private const val EXTRA_SELFTEST_MODEL = "local_cli_selftest_model"
        private const val EXTRA_SELFTEST_QUOTA_LIMIT = "local_cli_selftest_quota_limit"
        private const val EXTRA_SELFTEST_WEB_SEARCH = "local_cli_selftest_web_search"
        private const val EXTRA_SELFTEST_BACKEND = "local_cli_selftest_backend"
        private const val EXTRA_SELFTEST_OUT = "local_cli_selftest_out"
    }

    /**
     * 通知点下来的安装动作：消费一次性 token + 限定 cacheDir/update 内文件名 → 校验 → 按当前模式装。
     *
     * 放在 Activity 里跑而不是 Service 里：普通模式的 PackageInstaller 要能拉起系统确认页，
     * 「安装未知应用」的引导页也只能从 Activity 起（后台不允许起 Activity）。
     */
    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.action != UpdateInstaller.ACTION_INSTALL) return
        val name = intent.getStringExtra(UpdateInstaller.EXTRA_NAME).orEmpty()
        val token = intent.getStringExtra(UpdateInstaller.EXTRA_TOKEN).orEmpty()
        // 立刻消费 Intent，避免配置变更或 Activity 重建重复触发安装
        intent.action = null
        intent.removeExtra(UpdateInstaller.EXTRA_NAME)
        intent.removeExtra(UpdateInstaller.EXTRA_TOKEN)
        intent.removeExtra(UpdateInstaller.EXTRA_PATH)
        if (name.isBlank() || token.isBlank()) return
        val app = applicationContext
        Thread({
            val pending = UpdateInstaller.consumePendingInstall(app, name, token) ?: return@Thread
            UpdateInstaller.verifyAndInstall(app, pending.apk, pending.sha256)
        }, "update-verify").start()
    }
}
