package com.wjljh.andbna.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.wjljh.andbna.BuildConfig
import com.wjljh.andbna.local.UpdateDownloadService
import com.wjljh.andbna.local.Updater
import com.wjljh.andbna.ui.component.MarkdownText
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefSection
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 「发现新版本」弹窗：全 App 只有这一份，两个入口共用
 * ── 设置 → 关于 → 「立即检查」查到新版，主页那次检查查到新版。
 *
 * 标题写清「发现新版本 X（当前 Y）」，正文是 release body 的 Markdown 渲染
 * （原生，见 [MarkdownText]；body 为空就退化成一行说明）。
 *
 * 两个动作：[onUpdate] 走原有下载/安装流程（[UpdateDownloadService]），[onLater] 只关窗
 * —— 关窗后状态页 hero 下面那张提示卡还在，想更新再点它。
 */
@Composable
fun UpdateFoundDialog(
    current: String,
    newer: Updater.Release,
    onUpdate: () -> Unit,
    onLater: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = "发现新版本 " + newer.versionName + "（当前 " + current + "）",
        onDismissRequest = onLater,
        motion = DialogMotion.Glass,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PanelTokens.CardSpacing),
            ) {
                PrefSection {
                    PrefCardContent {
                        val body = newer.body.trim()
                        if (body.isEmpty()) {
                            Text(
                                text = "此版本没写更新说明",
                                fontSize = PanelTokens.InfoValueSize,
                                color = PanelColors.onSurfaceVariantSummary,
                            )
                        } else {
                            MarkdownText(markdown = body, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                PanelPillRow {
                    PanelSecondaryButton(
                        text = "稍后",
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                    PanelPrimaryButton(
                        text = "立即更新",
                        onClick = onUpdate,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
    )
}

/**
 * 弹窗唯一宿主：挂在 App.kt 根 Box 里（与 [com.wjljh.andbna.ui.component.AppToastHost] 并列），
 * 所以不管当前在哪个页面 / 哪个二级路由，弹的都是同一个窗。
 *
 * 视图只读 [UpdateRuntime.dialog]：谁查到新版本谁去写那个状态，这里不关心入口是谁。
 */
@Composable
fun UpdateFoundDialogHost() {
    val ctx = LocalContext.current
    val newer = UpdateRuntime.dialog ?: return
    UpdateFoundDialog(
        current = BuildConfig.VERSION_NAME,
        newer = newer,
        onUpdate = {
            // 先关窗再下载：下载走前台服务，进度在通知栏，窗留着只会挡住页面
            UpdateRuntime.dismissDialog()
            UpdateDownloadService.start(ctx, newer.apkUrl, newer.apkName, newer.size)
        },
        onLater = { UpdateRuntime.dismissDialog() },
    )
}
