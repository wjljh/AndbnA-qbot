package com.wjljh.andbna.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.wjljh.andbna.local.BackupIO
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelDangerSolidButton
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefNote
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 设置页「备份与恢复」的小面板：导出 / 导入配置（一键备份与换机迁移）。
 *
 * 两级都在这个面板里完成，不再开第二个弹窗：
 *  ① 说明 + 导出 / 导入两个按钮；
 *  ② 选到一个能用的备份文件后，就地选「合并」还是「替换」（替换再就地二次确认）。
 *
 * 文件位置全交给系统的文件选择器（导出 CreateDocument / 导入 OpenDocument），
 * 自己不写 /sdcard，也不需要任何存储权限；真正的读写与校验在 [BackupIO] 里。
 */
@Composable
fun BackupPanel(
    show: Boolean,
    onDismiss: () -> Unit,
    onRestored: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<BackupIO.Plan?>(null) }
    var summary by remember { mutableStateOf("") }
    var askReplace by remember { mutableStateOf(false) }

    fun resetState() {
        plan = null
        summary = ""
        askReplace = false
        msg = ""
    }

    fun closePanel() {
        if (busy) return
        resetState()
        onDismiss()
    }

    // 面板关闭（无论点关闭、点遮罩或系统返回）统一复位待导入计划与「确定替换」二次确认态
    LaunchedEffect(show) {
        if (!show) resetState()
    }

    fun apply(replace: Boolean) {
        val p = plan ?: return
        scope.launch {
            busy = true
            val r = withContext(Dispatchers.IO) { BackupIO.applyPlan(ctx, p, replace) }
            busy = false
            resetState()
            if (r.ok) onRestored()
            // 结果交给全局提示条：面板先关，条浮在底栏上方，看得见
            onDismiss()
            AppToast.show(r.text)
        }
    }

    // 导出：系统文件选择器里挑位置（不自己写 /sdcard）
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) {
            msg = "已取消，没导出"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            val r = withContext(Dispatchers.IO) { BackupIO.exportTo(ctx, uri) }
            busy = false
            msg = ""
            onDismiss()
            AppToast.show(r.text)
        }
    }

    // 导入：只读选择器给的那一份，先校验、再让用户选合并 / 替换
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) {
            msg = "已取消，没选文件"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            val c = withContext(Dispatchers.IO) { BackupIO.check(ctx, uri) }
            busy = false
            if (c.ok && c.plan != null) {
                plan = c.plan
                summary = c.summary
                askReplace = false
                msg = ""
            } else {
                resetState()
                onDismiss()
                AppToast.show("未导入：" + c.error + "，现有数据未改动")
            }
        }
    }

    WindowDialog(
        show = show,
        title = "备份与恢复",
        onDismissRequest = { closePanel() },
        motion = DialogMotion.Glass,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PanelTokens.CardSpacing),
            ) {
                PrefSection {
                    PrefCardContent(gap = 6.dp) {
                        Text(
                            text = "导出一个 JSON，换机器时可再次导入。",
                            fontSize = PanelTokens.SummarySize,
                            color = PanelColors.onSurface,
                        )
                        Text(
                            text = "AppSecret 和 API Key 不进备份，存成 " + BackupIO.PLACEHOLDER +
                                "，恢复后自己重填。",
                            fontSize = PanelTokens.SummarySize,
                            color = PanelTokens.ErrorColor,
                        )
                    }
                    PrefDivider()
                    PrefArrowRow(
                        title = "导出配置",
                        icon = Icons.Rounded.Upload,
                        enabled = !busy,
                        onClick = {
                            if (!busy) {
                                msg = "选择保存位置…"
                                exportLauncher.launch(
                                    "andbna-backup-" + android.text.format.DateFormat.format(
                                        "yyyyMMdd-HHmm", System.currentTimeMillis()
                                    ) + ".json"
                                )
                            }
                        },
                    )
                    PrefDivider()
                    PrefArrowRow(
                        title = "导入配置",
                        icon = Icons.Rounded.Download,
                        enabled = !busy,
                        onClick = {
                            if (!busy) {
                                msg = "挑一个备份 JSON…"
                                // OpenDocument 的入参是 mime 过滤：这里认 json 与 text/*
                                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            }
                        },
                    )
                }
                if (busy) {
                    PrefNote(text = "在弄了…")
                }
                if (plan != null) {
                    PrefSection {
                        PrefCardContent(gap = PrefTokens.ContentGap) {
                            if (summary.isNotBlank()) {
                                Text(
                                    text = "文件里读到 " + summary + "，挑个导入方式：",
                                    fontSize = PanelTokens.SummarySize,
                                    color = PanelColors.onSurface,
                                )
                            }
                            if (!askReplace) {
                                PanelPillRow {
                                    PanelPrimaryButton(
                                        text = "合并导入",
                                        enabled = !busy,
                                        onClick = { if (!busy) apply(false) },
                                        modifier = Modifier.weight(1f),
                                    )
                                    PanelSecondaryButton(
                                        text = "替换导入",
                                        enabled = !busy,
                                        onClick = { if (!busy) askReplace = true },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                PanelSecondaryButton(
                                    text = "先不导入",
                                    enabled = !busy,
                                    onClick = {
                                        if (!busy) {
                                            plan = null
                                            summary = ""
                                            msg = ""
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (askReplace) {
                                Text(
                                    text = "先清空本机 bot，再写进备份的 " +
                                        (plan?.bots?.size ?: 0) + " 个。密钥留着，确定？",
                                    fontSize = PanelTokens.SummarySize,
                                    color = PanelTokens.ErrorColor,
                                )
                                PanelPillRow {
                                    PanelSecondaryButton(
                                        text = "取消",
                                        onClick = { askReplace = false },
                                        modifier = Modifier.weight(1f),
                                    )
                                    PanelDangerSolidButton(
                                        text = "确定替换",
                                        enabled = !busy,
                                        onClick = { if (!busy) apply(true) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
                if (msg.isNotBlank()) {
                    PrefNote(text = msg)
                }
                PanelSecondaryButton(
                    text = "关闭",
                    enabled = !busy,
                    onClick = { closePanel() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}
