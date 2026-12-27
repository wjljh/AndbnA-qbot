package com.wjljh.andbna.ui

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
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.LocalBot
import com.wjljh.andbna.local.PersonaAssets
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.BotFormField
import com.wjljh.andbna.ui.component.BotFormModelSection
import com.wjljh.andbna.ui.component.BotFormPersonaSection
import com.wjljh.andbna.ui.component.BotFormSecretSection
import com.wjljh.andbna.ui.component.BotModelAllocation
import com.wjljh.andbna.ui.component.BotModelOptionsState
import com.wjljh.andbna.ui.component.loadBotModelOptions
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import com.wjljh.andbna.ui.component.rememberPersonaImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 新建 bot 的独立页面（Route.BotAdd）。
 *
 * 结构照抄 [BotEditScreen]：同一套外壳（顶栏返回 + 滚动正文）、同样的区块顺序与尺寸，
 * 区块 / 输入框 / 开关行 / 人格 / 模型全部来自 ui/component/BotFormParts.kt 那份共享组件 ——
 * 这里只多一个「AppID 可填」，少「定时消息 / 目标 openid」两块（那两个是建完之后才有的东西）。
 *
 * 之前「+」弹的是 OverlayDialog（AppID / 名字 / AppSecret 三个裸输入框），现在改成这一页。
 */
@Composable
fun BotAddScreen(metrics: Metrics, onBack: () -> Unit, onCreated: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    val title = "添加 bot"

    val scope = rememberCoroutineScope()
    var appid by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(true) }
    var persona by remember { mutableStateOf("") }
    var inherit by remember { mutableStateOf(true) }
    var modelAllocation by remember { mutableStateOf(BotModelAllocation()) }
    var modelOptions by remember { mutableStateOf(BotModelOptionsState()) }

    var personas by remember { mutableStateOf<List<String>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val plist = withContext(Dispatchers.IO) { PersonaAssets.listWithNone(ctx) }
        val opts = withContext(Dispatchers.IO) { loadBotModelOptions(ctx) }
        personas = plist
        // 默认选中第一个内置人格（没有则回退首项），避免新建时默认无语料
        persona = plist.firstOrNull { !PersonaAssets.isNone(it) } ?: plist.firstOrNull().orEmpty()
        modelOptions = opts
        loaded = true
    }
    val customNames = personas.filter { PersonaAssets.isCustom(it) }
        .map { it.removePrefix(PersonaAssets.CUSTOM_PREFIX) }
    val openPersonaPicker = rememberPersonaImporter(
        onImported = { n ->
            personas = PersonaAssets.listWithNone(ctx)
            persona = PersonaAssets.CUSTOM_PREFIX + n
            AppToast.show("人格已导入：" + n)
        },
        onMessage = { AppToast.show(it) },
    )

    /** 创建 = 按 AppID upsert（同 AppID 等于改它）；密钥留空则沿用旧的。 */
    fun create() {
        // 异步读取全局模型三件套未完成前禁止保存，防止关闭「沿用全局」时把已有 Key/接口覆写成空串
        if (!loaded) return
        val id = appid.trim()
        if (id.isBlank()) {
            AppToast.show("未填 AppID：请前往填写")
            return
        }
        // 读盘 / 写盘（含密钥加密）都在 IO：点一下「创建」不再卡主线程
        scope.launch {
            withContext(Dispatchers.IO) {
                val old = BotStore.load(ctx).firstOrNull { it.appid == id }
                val newSecret = secret.trim()
                val resolvedAlloc = if (inherit) BotModelAllocation() else BotModelAllocation(
                    main = BotStore.normalizeBotLlmSource(modelAllocation.main, modelOptions.httpApis),
                    judge = BotStore.normalizeSlotProvider(modelAllocation.judge, allowLocal = true, modelOptions.httpApis),
                    summary = BotStore.normalizeSlotProvider(modelAllocation.summary, allowLocal = true, modelOptions.httpApis),
                    search = BotStore.normalizeSlotProvider(modelAllocation.search, allowLocal = true, modelOptions.httpApis),
                    vision = BotStore.normalizeSlotProvider(modelAllocation.vision, allowLocal = false, modelOptions.httpApis),
                )
                val nextBot = if (old != null) {
                    // 覆盖已有 bot 时用 old.copy 保留延迟/判定覆盖与损坏密文兜底，避免静默抹掉高级配置
                    old.copy(
                        secret = newSecret.ifBlank { old.secret },
                        secretBroken = if (newSecret.isNotBlank()) false else old.secretBroken,
                        secretRaw = if (newSecret.isNotBlank()) "" else old.secretRaw,
                        persona = persona,
                        enabled = enabled,
                        name = name.trim().ifBlank { old.name },
                        useGlobalLlm = !resolvedAlloc.hasAnyCustom,
                        llmSource = resolvedAlloc.main,
                        llmJudgeSource = resolvedAlloc.judge,
                        llmSummarySource = resolvedAlloc.summary,
                        llmSearchSource = resolvedAlloc.search,
                        llmVisionSource = resolvedAlloc.vision,
                    )
                } else {
                    LocalBot(
                        appid = id,
                        secret = newSecret,
                        persona = persona,
                        enabled = enabled,
                        name = name.trim(),
                        useGlobalLlm = !resolvedAlloc.hasAnyCustom,
                        llmSource = resolvedAlloc.main,
                        llmJudgeSource = resolvedAlloc.judge,
                        llmSummarySource = resolvedAlloc.summary,
                        llmSearchSource = resolvedAlloc.search,
                        llmVisionSource = resolvedAlloc.vision,
                    )
                }
                BotStore.upsert(ctx, nextBot)
                // 新建即落人格：正文 + 来源标记（persona_meta.json）一起写 ——
                // 只写 localbots.json 的话，Python 侧只能按人格名字猜来源，
                // 导入的同名人格（也叫「鲸鱼娘」）会被当成内置档
                if (persona.isNotBlank()) {
                    PersonaAssets.writeTo(ctx, persona, java.io.File(BotHost.dataDir(ctx), id))
                }
            }
            AppToast.show("已创建：" + id)
            onCreated(id)
            onBack()
        }
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = title,
        subtitle = "AppID 跟已有的 bot 一样，就是改那个",
        onBack = onBack,
    ) {
        // ① 基本信息：AppID（可填）+ 名字 + 启用
        PrefSection(title = "基本信息") {
            PrefCardContent(gap = 4.dp) {
                BotFormField(
                    label = "AppID",
                    value = appid,
                    onValueChange = { appid = it.trim() },
                    hint = "开放平台所显示的 AppID (一串数字)",
                    numeric = true,
                )
                // 名字在添加页就能填（用户反馈「添加界面没有名字编辑选项」：
                // 字段本来就在，只是空值时只剩一行占位符，看不出是个输入框 ——
                // 占位符里写明留空的后果，用户一眼就知道能填、也能不填）
                BotFormField(
                    label = "名字",
                    value = name,
                    onValueChange = { name = it },
                    hint = "给你的 bot 起个名字，留空则显示 AppID",
                )
            }
            PrefDivider()
            PrefSwitchRow(
                title = "启用",
                summary = if (enabled) "创建完就启用，服务一起来就上线" else "关闭，创建完需手动开启",
                checked = enabled,
                onCheckedChange = { enabled = it },
            )
        }

        // ② 密钥
        BotFormSecretSection(
            saved = false,
            value = secret,
            onValueChange = { secret = it },
            bottomGap = 0.dp,
        )

        // ③ 人格：内置档 + 自定义（导入）
        BotFormPersonaSection(
            personas = personas,
            selected = persona,
            customNames = customNames,
            onSelect = { persona = it },
            onImport = { openPersonaPicker() },
            onDeleteCustom = { full ->
                PersonaAssets.deleteCustom(ctx, full)
                personas = PersonaAssets.listWithNone(ctx)
                if (persona == full) persona = ""
                AppToast.show("已删除人格：" + full.removePrefix(PersonaAssets.CUSTOM_PREFIX))
            },
            bottomGap = 0.dp,
        )

        // ④ 模型：继承开关 / 按 bot 独立来源分配卡片
        BotFormModelSection(
            inherit = inherit,
            onInheritChange = { inherit = it },
            allocation = modelAllocation,
            onAllocationChange = { modelAllocation = it },
            options = modelOptions,
            bottomGap = 0.dp,
        )

        // ⑤ 动作：与编辑页同规格，两个胶囊直接平铺
        PanelPillRow {
            PanelPrimaryButton(
                text = if (loaded) "创建" else "加载中…",
                onClick = { create() },
                enabled = loaded,
                modifier = Modifier.weight(1f),
            )
            PanelSecondaryButton(
                text = "取消",
                onClick = onBack,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
