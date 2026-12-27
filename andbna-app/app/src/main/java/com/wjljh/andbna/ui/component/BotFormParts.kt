package com.wjljh.andbna.ui.component

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.HttpApiConfig
import com.wjljh.andbna.local.LocalCliRunner
import com.wjljh.andbna.local.PersonaAssets
import com.wjljh.andbna.local.RuntimeInstaller
import com.wjljh.andbna.ui.PanelColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete

/**
 * Bot 表单的共享积木：「编辑 bot」页（ui/BotEditScreen.kt）与「添加 bot」页（ui/BotAddScreen.kt）
 * 用同一套区块 / 输入框 / 开关行 / 人格区块 / 模型区块，结构参数只在这一份里定：
 *
 *  · 区块：15sp 标题 + 10dp + 卡（卡内 12dp 由 [PanelGroupCard] 给）+ 10dp 卡间距 —— [BotFormSection]
 *  · 输入框：13sp 标签 + kit 的 miuix [TextField]（自带圆角底 / 边框 / 聚焦高亮）—— [BotFormField]
 *  · 开关行：17sp 标题 + 13sp 说明 + 行尾 Switch —— [BotFormSwitchRow]
 *  · 密钥 / 人格 / 模型三块整块共享（[BotFormSecretSection] / [BotFormPersonaSection] / [BotFormModelSection]）
 *
 * 两页只负责「有哪些值、保存时怎么写」，布局一行都不重复。
 */

/** 人格下拉末尾的导入项（选它 = 拉起系统文件选择器）。 */
const val PERSONA_IMPORT_ITEM = "自定义…（导入文件）"

/** 区块：15sp 标题 + 10dp + 卡（卡内 12dp 由 [PanelGroupCard] 给）+ 10dp 卡间距。 */
@Composable
fun BotFormSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = title,
            fontSize = PanelTokens.GroupTitleSize,
            fontWeight = FontWeight(550),
            color = PanelColors.onSurface,
            modifier = Modifier.padding(start = 4.dp, bottom = PanelTokens.GroupTitleGap),
        )
        PanelGroupCard { content() }
        Spacer(Modifier.height(PanelTokens.CardSpacing))
    }
}

/**
 * 输入框：框上方 13sp 标签 + kit 的 miuix [TextField]（自带圆角底、边框、聚焦高亮）。
 * 占位符走 TextField 的 label 参数，只有值为空时才显示，所以不会盖住已填内容。
 *
 * [secret] 打开时：KeyboardType.Password（输入法走系统安全键盘，不进联想 / 词库）、
 * 默认掩码、行尾一颗眼睛按钮（[SecretEyeButton]）才明文看一眼。
 */
@Composable
fun BotFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String = "",
    singleLine: Boolean = true,
    minLines: Int = 1,
    numeric: Boolean = false,
    secret: Boolean = false,
    // 接口地址这种长串：单行 + 尾部省略，聚焦后横向滚动（不再被 TextField 硬裁掉末尾）
    ellipsis: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val keyboard = KeyboardOptions(
        keyboardType = when {
            secret -> KeyboardType.Password
            numeric -> KeyboardType.Number
            else -> KeyboardType.Text
        },
    )
    var revealed by remember { mutableStateOf(false) }
    val mask = if (secret && !revealed) PasswordVisualTransformation()
    else VisualTransformation.None
    val eye: (@Composable () -> Unit)? =
        if (secret) ({ SecretEyeButton(revealed) { revealed = !revealed } }) else null
    Column(modifier.padding(vertical = 6.dp)) {
        Text(
            text = label,
            fontSize = PanelTokens.SummarySize,
            fontWeight = FontWeight(550),
            color = PanelColors.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        if (ellipsis) {
            PanelEllipsisField(value = value, onValueChange = onValueChange, hint = hint, secret = secret)
        } else {
            TextField(
                value = value,
                onValueChange = onValueChange,
                label = if (value.isEmpty()) hint else "",
                singleLine = singleLine,
                minLines = minLines,
                maxLines = if (singleLine) 1 else 5,
                keyboardOptions = keyboard,
                visualTransformation = mask,
                trailingIcon = eye,
                textStyle = TextStyle(fontSize = PanelTokens.ButtonTextSize),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 开关行：左标题 + 副标题，行尾 miuix [Switch]。 */
@Composable
fun BotFormSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = PanelTokens.InfoTitleSize,
                fontWeight = FontWeight(550),
                color = PanelColors.onSurface,
            )
            Text(
                text = summary,
                fontSize = PanelTokens.SummarySize,
                color = PanelColors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = PanelTokens.InfoValueGap),
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 密钥区块：AppSecret（掩码 + 眼睛 + 安全键盘）+ 一行落盘说明。
 *
 * [saved] 只影响提示语：编辑页里已存过就不再要求重填（留空 = 不改）。
 */
@Composable
fun BotFormSecretSection(
    saved: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    secretBroken: Boolean = false,
    bottomGap: Dp = PanelTokens.CardSpacing,
) {
    PrefSection(
        title = "密钥",
        modifier = if (bottomGap > 0.dp) Modifier.padding(bottom = bottomGap) else Modifier,
    ) {
        PrefCardContent {
            BotFormField(
                label = "AppSecret",
                value = value,
                onValueChange = onValueChange,
                hint = if (saved) "已保存，留空则不修改" else "填入 AppSecret",
                secret = true,
                ellipsis = true,
            )
        }
        if (secretBroken) {
            PrefNote(
                text = "密钥读取失败，请重新填写 AppSecret",
                color = PanelTokens.ErrorColor,
            )
        } else {
            PrefNote(
                text = if (saved) {
                    "已保存（Keystore AES-256/GCM 加密，落盘看不到明文）；留空保存 = 不改"
                } else {
                    "未填写 AppSecret 或丢失"
                },
            )
        }
    }
}

/**
 * 人格区块：miuix 下拉（内置档 + 自定义档），末尾固定一项 [PERSONA_IMPORT_ITEM]。
 * 选到导入项就 [onImport]（由 [rememberPersonaImporter] 提供的启动器拉起文件选择器）。
 * 已导入的自定义档在下面单独列一行，行尾删除图标 —— 内置档不列，也删不掉。
 */
@Composable
fun BotFormPersonaSection(
    personas: List<String>,
    selected: String,
    customNames: List<String>,
    onSelect: (String) -> Unit,
    onImport: () -> Unit,
    onDeleteCustom: (String) -> Unit,
    note: String = "",
    bottomGap: Dp = PanelTokens.CardSpacing,
) {
    val items = remember(personas) { personas + PERSONA_IMPORT_ITEM }
    PrefSection(
        title = "人格",
        modifier = if (bottomGap > 0.dp) Modifier.padding(bottom = bottomGap) else Modifier,
    ) {
        PrefDropdownRow(
            title = "人格",
            // 没选中时右侧会显示候选首项（dropdown 自身行为），说明里点明「点开才算选中」
            summary = when {
                selected.isBlank() -> "未选择，点右侧展开"
                PersonaAssets.isNone(selected) -> "当前：无人格（不注入人格语料）"
                else -> "当前：" + selected
            },
            items = items,
            selectedIndex = personas.indexOf(selected).coerceAtLeast(0),
            onSelectedIndexChange = { i ->
                if (i == items.lastIndex) onImport() else onSelect(items.getOrElse(i) { "" })
            },
        )
        if (customNames.isNotEmpty()) {
            PrefDivider()
            PrefCardContent(gap = 4.dp) {
                Text(
                    text = "已导入的自定义人格（点一行选中，行尾图标删除）",
                    fontSize = PanelTokens.SummarySize,
                    color = PanelColors.onSurfaceVariantSummary,
                )
                customNames.forEach { n ->
                    val full = PersonaAssets.CUSTOM_PREFIX + n
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(full) },
                    ) {
                        Text(
                            text = full,
                            fontSize = PanelTokens.InfoTitleSize,
                            fontWeight = if (full == selected) FontWeight(600) else FontWeight(450),
                            color = if (full == selected) PanelColors.primary else PanelColors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onDeleteCustom(full) }) {
                            Icon(
                                imageVector = MiuixIcons.Delete,
                                contentDescription = "删除这个自定义人格",
                                tint = PanelColors.error,
                            )
                        }
                    }
                }
            }
        }
        PrefNote(
            text = if (note.isNotBlank()) {
                note
            } else {
                "导入的 md / txt 复制到应用私有目录 files/personas/ ；上限 256KB。"
            },
            color = if (note.isNotBlank()) PanelColors.primary else PanelColors.onSurfaceVariantSummary,
        )
    }
}

/** Bot 模型来源选择卡中的一条候选。 */
data class BotModelChoice(
    val value: String,
    val title: String,
    val summary: String,
    val enabled: Boolean,
)

/** Bot 表单模型区块所需的可选来源快照（在 IO 线程组装）。 */
data class BotModelOptionsState(
    val globalLabel: String = "全局默认",
    val choices: List<BotModelChoice> = emptyList(),
    val httpApis: List<HttpApiConfig> = emptyList(),
)

/** 在 IO 线程加载全局模型来源、各 HTTP API 可用状态与本地 CLI 安装状态。 */
fun loadBotModelOptions(ctx: Context): BotModelOptionsState {
    val cfg = BotStore.readEffectiveLocalConfig(ctx)
    val apis = cfg.httpApis
    val globalLabel = BotStore.sourceDisplayName(cfg.provider, apis)
    val rtObj = runCatching { JSONObject(RuntimeInstaller.status(ctx)) }.getOrNull()
    val codexInstalled = rtObj?.optBoolean("codexInstalled", false) ?: false
    val agyInstalled = rtObj?.optBoolean("agyInstalled", false) ?: false

    val choices = ArrayList<BotModelChoice>()
    choices.add(
        BotModelChoice(
            value = BotStore.SLOT_PROVIDER_INHERIT,
            title = "跟随全局",
            summary = "使用模型配置的主回复来源（当前：$globalLabel）",
            enabled = true,
        )
    )
    apis.forEach { item ->
        val ks = BotStore.readHttpApiKeyState(ctx, item.id)
        val hasKey = ks.plain.isNotBlank() || ks.broken
        val hasApi = item.api.isNotBlank()
        val usable = cfg.enabledHttp && hasApi && hasKey
        val summary = when {
            !cfg.enabledHttp -> "HTTP API 未在模型配置中启用"
            !hasApi && !hasKey -> "未填接口地址和 API Key"
            !hasApi -> "未填接口地址"
            !hasKey -> "未填 API Key"
            else -> "${item.model.ifBlank { "deepseek-chat" }} · ${item.api}"
        }
        choices.add(
            BotModelChoice(
                value = BotStore.httpSourceValue(item.id),
                title = item.name,
                summary = summary,
                enabled = usable,
            )
        )
    }
    val codexUsable = cfg.enabledCodexLocal && codexInstalled
    val codexModel = cfg.effectiveLocalModelFor(LocalCliRunner.PROVIDER_CODEX)
    choices.add(
        BotModelChoice(
            value = LocalCliRunner.PROVIDER_CODEX,
            title = "Codex 本地",
            summary = when {
                !cfg.enabledCodexLocal -> "未在模型配置中启用"
                !codexInstalled -> "未安装（前往模型拓展安装）"
                codexModel.isNotBlank() -> "本地 CLI · $codexModel"
                else -> "使用手机内本地 Codex CLI"
            },
            enabled = codexUsable,
        )
    )
    val agyUsable = cfg.enabledAgyLocal && agyInstalled
    val agyModel = cfg.effectiveLocalModelFor(LocalCliRunner.PROVIDER_AGY)
    choices.add(
        BotModelChoice(
            value = LocalCliRunner.PROVIDER_AGY,
            title = "Antigravity 本地",
            summary = when {
                !cfg.enabledAgyLocal -> "未在模型配置中启用"
                !agyInstalled -> "未安装（前往模型拓展安装）"
                agyModel.isNotBlank() -> "本地 CLI · $agyModel"
                else -> "使用手机内本地 Antigravity CLI"
            },
            enabled = agyUsable,
        )
    )
    return BotModelOptionsState(
        globalLabel = globalLabel,
        choices = choices,
        httpApis = apis,
    )
}

/**
 * 模型区块：
 *  · 继承 ON = 跟随全局（模型配置的主回复来源）；
 *  · 继承 OFF = 显示「选择卡片」：跟随全局 + 各 HTTP API 配置（按名字）+ Codex 本地 + Antigravity 本地
 *    （未启用 / 未安装 / 缺凭据的来源灰掉不可选）。
 *  · 仅写入本 bot 的 localbots.json（llm_source），不再修改全局模型配置。
 */
@Composable
fun BotFormModelSection(
    inherit: Boolean,
    onInheritChange: (Boolean) -> Unit,
    selectedSource: String,
    onSelectSource: (String) -> Unit,
    options: BotModelOptionsState,
    bottomGap: Dp = PanelTokens.CardSpacing,
) {
    val activeLabel = BotStore.sourceDisplayName(selectedSource, options.httpApis)
    val missingSelected = !inherit &&
        selectedSource != BotStore.SLOT_PROVIDER_INHERIT &&
        options.choices.none { it.value == selectedSource }

    PrefSection(
        title = "模型",
        modifier = if (bottomGap > 0.dp) Modifier.padding(bottom = bottomGap) else Modifier,
    ) {
        PrefSwitchRow(
            title = "继承模型配置",
            summary = if (inherit) {
                "跟随全局（${options.globalLabel}）"
            } else {
                "独立选择：$activeLabel（仅影响本 bot）"
            },
            checked = inherit,
            onCheckedChange = { on ->
                onInheritChange(on)
                if (on) onSelectSource(BotStore.SLOT_PROVIDER_INHERIT)
            },
        )
        if (!inherit) {
            options.choices.forEach { choice ->
                PrefDivider()
                PrefChoiceRow(
                    title = choice.title,
                    summary = choice.summary,
                    selected = selectedSource == choice.value,
                    enabled = choice.enabled,
                    onClick = { onSelectSource(choice.value) },
                )
            }
            if (missingSelected) {
                PrefNote(
                    text = "原选来源（$activeLabel）已不存在，请重新选择",
                    color = PanelTokens.ErrorColor,
                )
            } else {
                PrefNote(text = "不可用的来源已灰显，可前往「设置 → 模型配置」启用或新建 HTTP API。")
            }
        }
    }
}

/**
 * 人格导入器：返回一个「拉起系统文件选择器」的 lambda。
 *
 * ActivityResultContracts.OpenDocument + mime 用 text 通配：只读（不写回、不申请存储权限），
 * 扩展名 .md/.txt 在 [PersonaAssets.importFrom] 里再校验一次；
 * 读 → 校验 256KB → 复制到 files/personas/<安全文件名>.txt，成功回调新名字。
 */
@Composable
fun rememberPersonaImporter(
    onImported: (String) -> Unit,
    onMessage: (String) -> Unit,
): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            onMessage("没有选择文件")
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val res = withContext(Dispatchers.IO) { PersonaAssets.importFrom(ctx, uri) }
            if (res.ok) onImported(res.name) else onMessage(res.message)
        }
    }
    return { launcher.launch(arrayOf("text/*")) }
}
