package com.wjljh.andbna

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.wjljh.andbna.data.initAppContext
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.LocalCliBridge
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.PullBack
import com.wjljh.andbna.local.UpdateInstaller
import com.wjljh.andbna.ui.AndbnATheme
import com.wjljh.andbna.ui.PanelApp
import org.json.JSONObject
import java.io.File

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
     * 临时自检入口：通过 adb am start 传入 local_cli_selftest_provider 触发本地模型调用，
     * 将结果与诊断信息落盘到 files/model-runtime/selftest.json。
     */
    private fun handleLocalCliSelftestIntent(intent: Intent?) {
        if (intent == null || !intent.hasExtra(EXTRA_SELFTEST_PROVIDER)) return
        // exported Activity 防外部拉起：需要私有目录里的开关文件才响应自检
        if (!File(applicationContext.filesDir, "model-runtime/selftest.enabled").isFile) return
        val provider = intent.getStringExtra(EXTRA_SELFTEST_PROVIDER).orEmpty().trim()
        val prompt = intent.getStringExtra(EXTRA_SELFTEST_PROMPT).orEmpty().ifBlank { "只回复两个字：收到" }
        val timeoutSec = intent.getIntExtra(EXTRA_SELFTEST_TIMEOUT, 60)
        val model = intent.getStringExtra(EXTRA_SELFTEST_MODEL).orEmpty().trim()
        val backend = intent.getStringExtra(EXTRA_SELFTEST_BACKEND).orEmpty().trim().lowercase()
        val outName = intent.getStringExtra(EXTRA_SELFTEST_OUT).orEmpty().trim()
            .substringAfterLast('/')
            .ifBlank { "selftest.json" }

        intent.removeExtra(EXTRA_SELFTEST_PROVIDER)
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
            val reqJson = JSONObject()
                .put("provider", provider)
                .put("prompt", prompt)
                .put("timeoutSec", timeoutSec)
                .put("model", model)
                .toString()

            val report = JSONObject()
                .put("provider", provider)
                .put("backendRequested", backend.ifBlank { "auto" })
                .put("uid", android.os.Process.myUid())
                .put("pid", android.os.Process.myPid())
                .put("targetSdk", app.applicationInfo.targetSdkVersion)
                .put("nativeLibraryDir", app.applicationInfo.nativeLibraryDir)
                .put("timestampMs", System.currentTimeMillis())

            try {
                when (backend) {
                    "proot", "su" -> {
                        val mode = if (backend == "proot") {
                            LocalCliRunner.BackendMode.PROOT_ONLY
                        } else {
                            LocalCliRunner.BackendMode.SU_ONLY
                        }
                        val res = LocalCliRunner.complete(
                            LocalCliRunner.Request(provider, prompt, timeoutSec, model),
                            mode,
                        )
                        report.put("ok", res.ok)
                            .put("text", res.text)
                            .put("code", res.code)
                            .put("message", res.message)
                            .put("backendUsed", res.diag.backendUsed)
                            .put("exitCode", res.diag.exitCode)
                            .put("elapsedMs", res.diag.elapsedMs)
                            .put("stderr", res.diag.stderr)
                            .put("prootDiag", res.diag.prootDiag)
                    }
                    else -> {
                        val bridgeJson = LocalCliBridge.complete(reqJson)
                        val parsed = runCatching { JSONObject(bridgeJson) }.getOrNull()
                        val diag = LocalCliRunner.lastDiagnostic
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
                    }
                }
            } catch (t: Throwable) {
                report.put("ok", false)
                    .put("code", "EXCEPTION")
                    .put("message", t.toString())
            }

            runCatching { outFile.writeText(report.toString(2), Charsets.UTF_8) }
            android.util.Log.i("LocalCliSelftest", "done -> ${outFile.absolutePath}: ok=${report.optBoolean("ok")}")
        }, "local-cli-selftest").start()
    }

    companion object {
        private const val EXTRA_SELFTEST_PROVIDER = "local_cli_selftest_provider"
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
