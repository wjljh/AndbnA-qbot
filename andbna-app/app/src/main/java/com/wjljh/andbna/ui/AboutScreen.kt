package com.wjljh.andbna.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.BuildConfig
import com.wjljh.andbna.R
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.Updater
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.PrefTokens
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Settings

/**
 * 「关于」二级页（设置页最后那一行进来）。
 *
 * 版式：细线返回箭头 + 独占一行的「关于」大标题（与主题设置页同一个顶栏）
 * → 应用图标 + 名称 + 版本名/版本号 + 构建类型 → 一段介绍 → 技术信息 → 开源致谢 → 许可证说明。
 *
 * 技术信息一律现读，读不到的写「未知」，不留写死的常量（版本号不从代码里抄）。
 */
@Composable
fun AboutScreen(metrics: Metrics, onBack: () -> Unit) {
    val ctx = LocalContext.current
    // 包信息 / 设备信息是 IO，不在组合期读
    var info by remember { mutableStateOf<AboutInfo?>(null) }
    LaunchedEffect(Unit) {
        info = withContext(Dispatchers.IO) { readAbout(ctx) }
    }

    // 自动检查更新：开关落盘（默认开，老用户显式关过的照旧是关）。打开后启动时最短 30 分钟才查一次，
    // 发现新版本在状态页 hero 下面出一张提示卡；「立即检查」在下一行（无视 30 分钟节流）。
    var autoCheck by remember { mutableStateOf(Updater.autoEnabled(ctx)) }

    // 「立即检查」：无视 30 分钟节流（Updater.checkNow 仍写 last_check_at）
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // 点「立即检查」：进行中弹系统 Toast；查到新版本 → 弹共享窗（UpdateRuntime.foundNow）；
    // 已是最新 / 没查成 → 一条 AppToast。三种结果都有反馈，不会点完没动静。
    val onCheck: () -> Unit = {
        if (!checking) {
            checking = true
            Toast.makeText(ctx, "检查中…", Toast.LENGTH_SHORT).show()
            scope.launch {
                val c = Updater.checkNow(ctx, BuildConfig.VERSION_NAME)
                when (val r = c.result) {
                    is Updater.Result.Newer -> UpdateRuntime.foundNow(r.release)
                    Updater.Result.Latest -> Toast.makeText(ctx, "已是最新版本", Toast.LENGTH_SHORT).show()
                    Updater.Result.Failed -> Toast.makeText(
                        ctx, "没查成：" + c.note + "，过会儿再点一次", Toast.LENGTH_LONG
                    ).show()
                }
                checking = false
            }
        }
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = "关于",
        onBack = onBack,
    ) {
        val about = info ?: AboutInfo.EMPTY

        // ① 图标 + 名称 + 版本 + 构建类型
        PrefSection {
            PrefCardContent {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LauncherIcon(76.dp)
                    Text(
                        text = "AndbnA",
                        fontSize = 22.sp,
                        fontWeight = FontWeight(600),
                        color = PanelColors.onBackground,
                    )
                    Text(
                        text = "版本 " + about.versionName + " · " + about.versionCode,
                        fontSize = 14.sp,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "构建类型 " + about.buildType,
                        fontSize = 13.sp,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                }
            }
        }

        // ② 自动检查更新 + 立即检查
        PrefSection {
            PrefSwitchRow(
                title = "自动检查更新",
                checked = autoCheck,
                onCheckedChange = {
                    autoCheck = it
                    Updater.setAutoEnabled(ctx, it)
                },
                icon = MiuixIcons.Settings,
            )
            PrefDivider()
            PrefArrowRow(
                title = if (checking) "检查中…" else "立即检查",
                icon = Icons.Filled.Refresh,
                enabled = !checking,
                onClick = onCheck,
            )
        }

        // ③ 加入 QQ 群聊 + 在 GitHub 查看源码
        PrefSection {
            PrefArrowRow(
                title = "加入 QQ 群聊",
                summary = "点击打开 QQ 加群链接",
                icon = Icons.Filled.Forum,
                onClick = { openQqGroup(ctx) },
            )
            PrefDivider()
            PrefArrowRow(
                title = "在 GitHub 查看源码",
                summary = "点击打开项目仓库",
                icon = Icons.Filled.Code,
                onClick = { openGitHub(ctx) },
            )
        }

        // ④ 这是什么 App
        PrefSection {
            PrefCardContent(gap = 6.dp) {
                Text(
                    text = "本机 QQ 机器人托管面板",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = PanelColors.onBackground,
                )
                Text(
                    text = "Python 打包在 App 里，前台服务托管，不用另装模块。" +
                        "能同时挂几个 bot，人格和记忆各管各的。",
                    fontSize = 14.sp,
                    color = PanelColors.onSurfaceVariantSummary,
                )
            }
        }

        // ⑤ 技术信息
        PrefSection(title = "技术信息") {
            PrefBasicRow(title = "Android 版本", endText = about.android)
            PrefBasicRow(title = "设备型号", endText = about.device)
            PrefBasicRow(title = "构建类型", endText = about.buildType)
            PrefBasicRow(title = "构建时间", endText = about.buildTime)
            PrefBasicRow(title = "Python", endText = about.python)
            PrefBasicRow(title = "Chaquopy", endText = about.chaquopy)
        }

        // ④ 开源致谢（许可证说明在下一段）
        PrefSection(title = "开源致谢") {
            PrefBasicRow(title = "KernelSU-Style-UI-Kit", summary = "胶囊底栏与液体玻璃 · GPL-3.0")
            PrefBasicRow(title = "Miuix（miuix-kmp）", summary = "组件与主题 · Apache-2.0")
            PrefBasicRow(title = "DGP-Studio / Genshin.Skill", summary = "内置人格文本来源 · MIT")
            PrefBasicRow(title = "linsport / dsh-whale-persona", summary = "鲸鱼娘人格 · MIT")
            PrefBasicRow(title = "JetBrains / compose-multiplatform", summary = "引导页结构与动效参考 · Apache-2.0")
        }

        // ⑤ 许可证说明
        PrefSection(title = "许可证说明") {
            PrefCardContent {
                Text(
                    text = "著作权归各自作者，许可证看各自仓库。" +
                        "本 App 只按规格复刻界面，没打包它们的源码。",
                    fontSize = 13.sp,
                    color = PanelColors.onSurfaceVariantSummary,
                )
            }
        }

        // ⑥ 成本口径（hero 上只写「余额差值估算」，整句挂在页面最底部，10sp 小字）
        Text(
            text = COST_NOTE,
            fontSize = 10.sp,
            lineHeight = 15.sp,
            color = PanelColors.onSurfaceVariantSummary.copy(alpha = 0.8f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PrefTokens.RowPaddingH, vertical = 6.dp),
        )
    }

}

/** 成本金额的口径说明：hero 只写「约 ¥x.xx（余额差值估算）」，完整一句挂在这里。 */
internal const val COST_NOTE = "金额按上游余额差值估算，含其它端消耗"

/** 官方 QQ 群加群链接。 */
internal const val QQ_GROUP_URL = "https://qm.qq.com/q/6G2Qxf7E5O"

/** 项目 GitHub 仓库链接。 */
internal const val GITHUB_REPO_URL = "https://github.com/wjljh/AndbnA-qbot"

/** 用系统应用打开外部链接；无可用应用或异常时弹提示不崩。 */
internal fun openExternal(ctx: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        ctx.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        AppToast.show("没有可打开链接的应用")
    } catch (_: Exception) {
        AppToast.show("没有可打开链接的应用")
    }
}

/** 用系统应用打开官方 QQ 群加群链接。 */
internal fun openQqGroup(ctx: Context) = openExternal(ctx, QQ_GROUP_URL)

/** 用系统应用打开项目 GitHub 仓库链接。 */
internal fun openGitHub(ctx: Context) = openExternal(ctx, GITHUB_REPO_URL)

/** 应用图标：直接取 mipmap/ic_launcher（自适应图标 XML 也画得出来），画不出来就退回字母块。 */
@Composable
private fun LauncherIcon(size: Dp) {
    val ctx = LocalContext.current
    val bitmap = remember {
        runCatching {
            val d = ctx.getDrawable(R.mipmap.ic_launcher) ?: return@runCatching null
            val px = 180
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, px, px)
            d.draw(Canvas(bmp))
            bmp.asImageBitmap()
        }.getOrNull()
    }
    val shape = RoundedCornerShape(20.dp)
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = "应用图标",
            modifier = Modifier.size(size).clip(shape),
        )
    } else {
        Box(
            modifier = Modifier.size(size).clip(shape).background(PanelColors.primary),
            contentAlignment = Alignment.Center,
        ) {
            Text("A", fontSize = 34.sp, fontWeight = FontWeight(600), color = PanelColors.onPrimary)
        }
    }
}

/** 关于页要显示的现读信息。 */
private data class AboutInfo(
    val versionName: String,
    val versionCode: Long,
    val buildType: String,
    val buildTime: String,
    val android: String,
    val device: String,
    val python: String,
    val chaquopy: String,
) {
    companion object {
        val EMPTY = AboutInfo("未知", 0L, "未知", "未知", "未知", "未知", "未知", "未知")
    }
}

private fun readAbout(ctx: Context): AboutInfo {
    val pm = ctx.packageManager
    val pi = runCatching {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(ctx.packageName, 0)
    }.getOrNull()
    val versionName = pi?.versionName ?: "未知"
    val versionCode = when {
        pi == null -> 0L
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> pi.longVersionCode
        else -> {
            @Suppress("DEPRECATION")
            pi.versionCode.toLong()
        }
    }
    val flags = ctx.applicationInfo?.flags ?: 0
    val buildType = if (flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) "debug" else "release"
    val android = Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）"
    val device = (Build.MANUFACTURER.orEmpty() + " " + Build.MODEL.orEmpty()).trim()
    return AboutInfo(
        versionName = versionName,
        versionCode = versionCode,
        buildType = buildType,
        buildTime = buildTime(pi),
        android = android,
        device = device.ifBlank { "未知" },
        python = pythonVersion(),
        chaquopy = chaquopyVersion(),
    )
}

/** 构建时间：取包安装/更新时刻（PackageInfo.lastUpdateTime），读不到就「未知」。 */
private fun buildTime(pi: android.content.pm.PackageInfo?): String {
    val t = pi?.lastUpdateTime ?: 0L
    if (t <= 0L) return "未知"
    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
    return fmt.format(java.util.Date(t))
}

/**
 * Python 版本：走现有 Python 桥问解释器自己（bot_runner.python_version → platform.python_version()）。
 *
 * 解释器没起来就不显示任何数字：写「未知（Python 未初始化）」——绝不显示 0.0，也不为了一行
 * 版本号去把 Python 拉起来。
 */
private fun pythonVersion(): String {
    val v = runCatching { BotHost.pythonVersion() }.getOrDefault("")
    return v.ifBlank { "未知：Python 没起来" }
}

/**
 * Chaquopy 版本：构建时按根构建脚本里声明的插件版本注入 BuildConfig.CHAQUOPY_VERSION
 * （运行时依赖 com.chaquo.python.runtime:chaquopy_java 与插件同版本）；取不到就是「未知」。
 */
private fun chaquopyVersion(): String = runCatching { BuildConfig.CHAQUOPY_VERSION }.getOrDefault("")
    .ifBlank { "未知" }
