package com.wjljh.andbna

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
import com.wjljh.andbna.local.UpdateInstaller
import com.wjljh.andbna.ui.AndbnATheme
import com.wjljh.andbna.ui.PanelApp
import org.json.JSONObject
import java.io.File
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
        handleLocalCliSelftestIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
        handleLocalCliSelftestIntent(intent)
    }

    /**
     * 临时自检入口：通过 adb am start 传入 local_cli_selftest_provider 触发本地模型调用或登录自检，
     * 将结果与诊断信息落盘到 files/model-runtime/<outName>（默认 selftest.json）。
     *
     * 可选 extra `local_cli_selftest_action`：
     * - 缺省：走原模型补全自检
     * - auth_status / auth_start / auth_poll / auth_submit / auth_cancel / auth_logout / auth_start_cancel：
     *   调用 LocalAuthManager 对应方法并落盘 JSON 结果
     */
    private fun handleLocalCliSelftestIntent(intent: Intent?) {
        if (intent == null || !intent.hasExtra(EXTRA_SELFTEST_PROVIDER)) return
        // exported Activity 防外部拉起：一次性开关文件，命中即原子删除（非普通文件或删不掉则拒绝执行）
        val switchFile = File(LocalCliRunner.runtimeDir(applicationContext), "selftest.enabled")
        val isSwitchReg = runCatching {
            OsConstants.S_ISREG(Os.lstat(switchFile.absolutePath).st_mode)
        }.getOrDefault(false)
        if (!isSwitchReg || !switchFile.delete()) return

        val provider = intent.getStringExtra(EXTRA_SELFTEST_PROVIDER).orEmpty().trim()
        val action = intent.getStringExtra(EXTRA_SELFTEST_ACTION).orEmpty().trim().lowercase()
        val code = intent.getStringExtra(EXTRA_SELFTEST_CODE).orEmpty()
        val prompt = intent.getStringExtra(EXTRA_SELFTEST_PROMPT).orEmpty().ifBlank { "只回复两个字：收到" }
        val timeoutSec = intent.getIntExtra(EXTRA_SELFTEST_TIMEOUT, 60)
        val model = intent.getStringExtra(EXTRA_SELFTEST_MODEL).orEmpty().trim()
        // 忽略外部传入的 backend（不允许通过自检入口选 su）
        val outName = sanitizeSelftestOutName(intent.getStringExtra(EXTRA_SELFTEST_OUT))

        intent.removeExtra(EXTRA_SELFTEST_PROVIDER)
        intent.removeExtra(EXTRA_SELFTEST_ACTION)
        intent.removeExtra(EXTRA_SELFTEST_CODE)
        intent.removeExtra(EXTRA_SELFTEST_PROMPT)
        intent.removeExtra(EXTRA_SELFTEST_TIMEOUT)
        intent.removeExtra(EXTRA_SELFTEST_MODEL)
        intent.removeExtra(EXTRA_SELFTEST_BACKEND)
        intent.removeExtra(EXTRA_SELFTEST_OUT)
        if (provider.isBlank()) return

        val app = applicationContext
        Thread({
            val rtDir = LocalCliRunner.runtimeDir(app).apply { mkdirs() }
            val outFile = File(rtDir, outName)
            val startedAt = System.currentTimeMillis()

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
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_start" -> {
                            val raw = LocalAuthManager.startLogin(provider)
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_poll" -> {
                            val raw = LocalAuthManager.pollLogin(provider)
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_submit" -> {
                            val raw = LocalAuthManager.submitCode(provider, code)
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_cancel" -> {
                            val raw = LocalAuthManager.cancelLogin(provider)
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_logout" -> {
                            val raw = LocalAuthManager.logout(provider)
                            report.put("rawJson", raw)
                            runCatching { JSONObject(raw) }.getOrNull()?.let { report.put("result", it) }
                        }
                        "auth_start_cancel" -> {
                            val startRaw = LocalAuthManager.startLogin(provider)
                            val pollPendingRaw = LocalAuthManager.pollLogin(provider)
                            val cancelRaw = LocalAuthManager.cancelLogin(provider)
                            val pollAfterRaw = LocalAuthManager.pollLogin(provider)
                            report.put("startLogin", runCatching { JSONObject(startRaw) }.getOrDefault(startRaw))
                            report.put("pollPending", runCatching { JSONObject(pollPendingRaw) }.getOrDefault(pollPendingRaw))
                            report.put("cancelLogin", runCatching { JSONObject(cancelRaw) }.getOrDefault(cancelRaw))
                            report.put("pollAfterCancel", runCatching { JSONObject(pollAfterRaw) }.getOrDefault(pollAfterRaw))
                        }
                        else -> {
                            report.put("ok", false).put("error", "unknown action: $action")
                        }
                    }
                } catch (t: Throwable) {
                    report.put("ok", false).put("error", t.toString())
                }

                report.put("elapsedMs", System.currentTimeMillis() - startedAt)
                runCatching { outFile.writeText(report.toString(2), Charsets.UTF_8) }
                android.util.Log.i("LocalCliSelftest", "auth action=$action provider=$provider -> ${outFile.absolutePath}")
                return@Thread
            }

            val requestId = UUID.randomUUID().toString()
            val reqJson = JSONObject()
                .put("provider", provider)
                .put("prompt", prompt)
                .put("timeoutSec", timeoutSec)
                .put("model", model)
                .put("requestId", requestId)
                .toString()

            val report = JSONObject()
                .put("requestId", requestId)
                .put("provider", provider)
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
                    .put("message", t.toString())
            }

            runCatching { outFile.writeText(report.toString(2), Charsets.UTF_8) }
            android.util.Log.i("LocalCliSelftest", "done -> ${outFile.absolutePath}: ok=${report.optBoolean("ok")}")
        }, "local-cli-selftest").start()
    }

    private fun sanitizeSelftestOutName(raw: String?): String {
        val trimmed = raw.orEmpty().trim()
        if (trimmed.isEmpty() ||
            trimmed.length > 128 ||
            trimmed == "." ||
            trimmed == ".." ||
            trimmed == "selftest.enabled" ||
            !SAFE_SELFTEST_OUT_REGEX.matches(trimmed)
        ) {
            return "selftest.json"
        }
        return trimmed
    }

    companion object {
        private val SAFE_SELFTEST_OUT_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private const val EXTRA_SELFTEST_PROVIDER = "local_cli_selftest_provider"
        private const val EXTRA_SELFTEST_ACTION = "local_cli_selftest_action"
        private const val EXTRA_SELFTEST_CODE = "local_cli_selftest_code"
        private const val EXTRA_SELFTEST_PROMPT = "local_cli_selftest_prompt"
        private const val EXTRA_SELFTEST_TIMEOUT = "local_cli_selftest_timeout"
        private const val EXTRA_SELFTEST_MODEL = "local_cli_selftest_model"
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
