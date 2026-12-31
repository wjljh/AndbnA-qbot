package com.wjljh.andbna.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.GroupAdmin
import com.wjljh.andbna.local.BotRestarts
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.local.BotStore.actionEnabled
import com.wjljh.andbna.local.BotStore.groupAutochatOverride
import com.wjljh.andbna.local.BotStore.setGroupAutochatOverride
import com.wjljh.andbna.local.BotStore.llmJudgeLevel
import com.wjljh.andbna.local.BotStore.replyDelayMaxMs
import com.wjljh.andbna.local.BotStore.replyDelayMinMs
import com.wjljh.andbna.local.BotStore.videoWatch
import com.wjljh.andbna.local.LocalBot
import com.wjljh.andbna.local.PersonaAssets
import com.wjljh.andbna.local.StickerStore
import com.wjljh.andbna.local.WordsStore
import com.wjljh.andbna.ui.component.BotFormField
import com.wjljh.andbna.ui.component.BotFormModelSection
import com.wjljh.andbna.ui.component.BotFormPersonaSection
import com.wjljh.andbna.ui.component.BotFormSecretSection
import com.wjljh.andbna.ui.component.BotModelAllocation
import com.wjljh.andbna.ui.component.BotModelOptionsState
import com.wjljh.andbna.ui.component.loadBotModelOptions
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.rememberPersonaImporter
import com.wjljh.andbna.ui.component.PanelIconPillButton
import com.wjljh.andbna.ui.component.PanelMetrics
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefDropdownRow
import com.wjljh.andbna.ui.component.PrefNote
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefSwitchRow
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import com.wjljh.andbna.ui.util.PredictiveBackGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource

/**
 * Bot 编辑页内部的二级页（群配置 / 群管理 / 表情图片库）。
 *
 * 与 App 层其它页面一样是 [NavKey] 且走同一个库 [NavDisplay]，转场因此完全同源
 * （库默认 NavTransitions.MiuixDefault），不是另写一份参数。
 */
private sealed interface BotSub : NavKey {
    data object Edit : BotSub
    data object Groups : BotSub
    data object Admin : BotSub
    data object Stickers : BotSub
}

/**
 * Bot 详细配置二级页（Route.BotEdit）。
 *
 * 顶栏：细线返回箭头 (MiuixIcons.Back) + bot 名 + AppID 副标题。
 * 正文区块顺序：基本信息 / 密钥 / 主人 openid / 人格 / 称呼 / 问候 / 模型 / 动作；
 * 老的「按点发一条固定消息」整块已下线（改由「问候」的时段承担），页面里不再出现。
 * 区块标题 15sp + 10dp，卡间距 10dp，卡内 12dp（[PanelGroupCard] 自带）。
 *
 * 「称呼」「问候」两块是本 bot 自己的（<botdir>/phrases.json、<botdir>/greetings.json），
 * 与全局旧文案无关：口癖下线，称呼 / 问候按 bot 各存一份（见 local/WordsStore.kt）。
 *
 * 输入框一律用 kit 的 miuix [TextField]（自带圆角底 + 边框 + 聚焦高亮），
 * 框上方再给一条 13sp 标签，占位符走 label 参数 —— 一眼能看出哪里能输入。
 */
@Composable
fun BotEditScreen(metrics: Metrics, appid: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 「群配置 / 群管理 / 表情图片库」是这一层自己的 NavDisplay 栈（不新增 App 路由，编辑页状态
    // 全在 remember 里、不被别的 entry 盖掉）。它们与 App 层其它二级页共用库默认转场
    // （NavTransitions.MiuixDefault），不再就地套一层 AnimatedContent。
    val subStack = remember(appid) { navBackStackOf(BotSub.Edit) }
    fun openSub(route: BotSub) { if (route !in subStack) subStack.add(route) }
    fun popSub() { if (subStack.size > 1) subStack.removeLastOrNull() }
    /** 表情库张数（右侧「N 张 / 未添加」）：只在 IO 里读 library.json */
    var stickerCount by remember(appid) { mutableStateOf(0) }
    /** 已经配过群管理规则的群数量（「群管理」卡右侧「N 个群已配置」） */
    var adminCount by remember(appid) { mutableStateOf(0) }
    // 进群欢迎（<botdir>/group_admin/_default.json 的 welcome：开关 / @ 新成员 / 欢迎语）
    var welcomeOn by remember(appid) { mutableStateOf(false) }
    var welcomeAt by remember(appid) { mutableStateOf(true) }
    var welcomeText by remember(appid) { mutableStateOf("") }
    /** 内置人格：欢迎语由人格定死（界面只读、落盘用内置那句），自定义人格才给输入框 */
    var welcomeBuiltin by remember(appid) { mutableStateOf(false) }
    /** 人格名（去掉「自定义：」前缀与 -完整/-精华/-精简 后缀）：内置欢迎语按它查表 */
    var welcomeName by remember(appid) { mutableStateOf("") }
    /** 内置人格的欢迎语表（只在 Python 一份，进页面问一次）：名字 → 文案 + 一句通用兜底 */
    var builtinW by remember(appid) { mutableStateOf(NO_BUILTIN_WELCOMES) }
    // 组合期一律不读盘、不读 prefs：bot 详情 / 模型三件套 / 人格清单 / 定时表 / openid 全在下面的
    // LaunchedEffect 里按 IO 读回来再填状态（这几行以前都是 remember { ... } 里同步读文件）。
    var bot by remember(appid) { mutableStateOf<LocalBot?>(null) }
    var title by remember(appid) { mutableStateOf(appid) }

    var secret by remember(appid) { mutableStateOf("") }
    var name by remember(appid) { mutableStateOf("") }
    var persona by remember(appid) { mutableStateOf("") }
    var enabled by remember(appid) { mutableStateOf(false) }
    var inherit by remember(appid) { mutableStateOf(true) }
    var modelAllocation by remember(appid) { mutableStateOf(BotModelAllocation()) }
    var modelOptions by remember(appid) { mutableStateOf(BotModelOptionsState()) }
    // 人格下拉的数据源：assets/personas 的内置档 + files/personas 的自定义档（导入 / 删除后重算）
    var personas by remember { mutableStateOf<List<String>>(emptyList()) }
    val customNames = personas.filter { PersonaAssets.isCustom(it) }
        .map { it.removePrefix(PersonaAssets.CUSTOM_PREFIX) }

    // 「自动获取」：本 bot 运行期落下的 openid（来源只有 files/localbot/<appid>/memory.json）
    var owner by remember(appid) { mutableStateOf("") }

    // 群里自动接话的**按 bot 覆盖**（BotStore.group_autochat_override）：""=跟随全局 / "1"=开 / "0"=关。
    // 组合期不读 prefs，等下面 IO 回来再填；生效优先级见 bot_runner._group_autochat_state。
    var autochatOverride by remember(appid) { mutableStateOf("") }

    // 观看视频的按 bot 覆盖（<botdir>/video_watch.json）：null=跟随全局 / true / false
    var videoWatchOverride by remember(appid) { mutableStateOf<Boolean?>(null) }
    /** 全局观看视频（"跟随全局 · 现在 开/关" 里那一个字用） */
    var globalVideoWatch by remember { mutableStateOf(false) }

    // 动作 / 表情的按 bot 覆盖（<botdir>/action.json）：null=跟随全局 / true=开 / false=关
    var actionOverride by remember(appid) { mutableStateOf<Boolean?>(null) }
    /** 全局动作 / 表情（"跟随全局（当前：开/关）" 里那两个字用） */
    var globalAction by remember { mutableStateOf(false) }

    // 回复判定三档覆盖（localbots.json 的 judge_level_override）：""=跟随全局 / conservative / normal / eager
    var judgeOverride by remember(appid) { mutableStateOf("") }
    /** 全局判定档（"跟随全局（正常）" 括号里那两个字用） */
    var globalJudge by remember { mutableStateOf("normal") }
    /** 全局判定模式（设置页那一行）：随机 = 按闲聊概率掷骰子，三态覆盖不生效 */
    val judgeRandom = ReplyJudgeMode.isRandom(ctx)
    // 本 bot 的回复延迟（localbots.json 的 reply_delay_min_ms/max_ms）：0/0=跟随全局、1/1=不延迟
    var delayMinMs by remember(appid) { mutableStateOf(0) }
    var delayMaxMs by remember(appid) { mutableStateOf(0) }
    /** 全局延迟（"跟随全局（3~7 秒）" 括号里那一段用） */
    var globalDelayMin by remember { mutableStateOf(3000) }
    var globalDelayMax by remember { mutableStateOf(7000) }
    // 「回复延迟 → 自定义…」的小面板
    var showDelayDialog by remember(appid) { mutableStateOf(false) }

    // 称呼（<botdir>/phrases.json）：只有两个对象，键名写死 master / others
    var aliasMaster by remember(appid) { mutableStateOf("") }
    var aliasOthers by remember(appid) { mutableStateOf("") }

    // 问候（<botdir>/greetings.json）：总开关 + 两个去处 + 时段表
    var greetOn by remember(appid) { mutableStateOf(true) }
    var greetOwner by remember(appid) { mutableStateOf(true) }
    var greetGroups by remember(appid) { mutableStateOf(true) }
    var slots by remember(appid) { mutableStateOf<List<GreetSlot>>(emptyList()) }
    // 内置人格（preset=true）：时段内容由 bot_runner._PRESET_GREETINGS 定死，页面只读
    var preset by remember(appid) { mutableStateOf(false) }
    var openSlot by remember(appid) { mutableStateOf(-1) }
    // 读盘时的原始时段表：保存时用它判断「时段真的改了」，改了才重启 bot
    var slotsBaseline by remember(appid) { mutableStateOf<List<GreetSlot>>(emptyList()) }
    // 异步加载完成前禁用保存，避免默认值覆写已有配置
    var ready by remember(appid) { mutableStateOf(false) }
    var saving by remember(appid) { mutableStateOf(false) }
    var personaSeq by remember(appid) { mutableStateOf(0) }

    /** 切换人格后联动刷新欢迎语锁定态、内置欢迎语名与问候时段表。 */
    fun onPersonaSelected(nextPersona: String) {
        persona = nextPersona
        val seq = ++personaSeq
        val wasPreset = preset
        scope.launch {
            val pName = presetPersonaName(nextPersona)
            val isBuiltin = withContext(Dispatchers.IO) { PersonaAssets.isBuiltinName(ctx, nextPersona) }
            val fixed = if (isBuiltin) {
                parsePresetSlots(withContext(Dispatchers.IO) { BotHost.presetGreetings(pName) })
            } else {
                emptyList()
            }
            val words = withContext(Dispatchers.IO) { WordsStore.loadBot(ctx, appid) }
            if (seq != personaSeq) return@launch
            welcomeBuiltin = isBuiltin
            welcomeName = pName
            openSlot = -1
            if (isBuiltin && fixed.isNotEmpty()) {
                preset = true
                slots = mergeGreetSlots(fixed, words.slots.map { it.toGreetSlot() })
            } else {
                preset = false
                // 从内置切到自定义时释放锁定，只保留含候选文案的自定义时段（避免沿用内置只读文案）
                if (wasPreset) {
                    slots = words.slots
                        .filter { it.lines.any { line -> line.isNotBlank() } }
                        .map { it.toGreetSlot() }
                }
            }
        }
    }

    // 「自定义…（导入文件）」：OpenDocument(text/*) → files/personas/<安全名>.txt → 直接选中它
    val openPersonaPicker = rememberPersonaImporter(
        onImported = { n ->
            personas = PersonaAssets.listWithNone(ctx)
            onPersonaSelected(PersonaAssets.CUSTOM_PREFIX + n)
            AppToast.show("人格已导入：" + n)
        },
        onMessage = { AppToast.show(it) },
    )

    /** 从运行记录采集本 bot 的 owner + 群列表（跨 Chaquopy 调用，只在 IO 线程跑）。 */
    suspend fun collectIds(notify: Boolean = false) {
        val ids = parseIds(withContext(Dispatchers.IO) { BotHost.idsFor(ctx, appid) })
        owner = ids.owner
        if (notify) {
            AppToast.show(
                when {
                    ids.owner.isNotBlank() && ids.groups.isEmpty() -> "已识别到主人openid，还没记到群"
                    ids.owner.isNotBlank() -> "已识别到主人，另外记在 " + ids.groups.size + " 个群"
                    ids.groups.isEmpty() -> "未采集到主人openid：启用 bot 后私信一条消息给 bot 即可回此处采集"
                    else -> "未认出主人：让主人私聊 bot 一次再来"
                }
            )
        }
    }

    LaunchedEffect(appid) {
        // ① 详情 / 可选模型来源 / 人格档：一次 IO 读回来
        val loaded = withContext(Dispatchers.IO) { BotStore.load(ctx).firstOrNull { it.appid == appid } }
        val opts = withContext(Dispatchers.IO) { loadBotModelOptions(ctx) }
        val plist = withContext(Dispatchers.IO) { PersonaAssets.listWithNone(ctx) }
        bot = loaded
        title = loaded?.title ?: appid
        name = loaded?.name.orEmpty()
        persona = loaded?.persona.orEmpty()
        enabled = loaded?.enabled ?: false
        val loadedAlloc = BotModelAllocation(
            main = BotStore.normalizeBotLlmSource(loaded?.llmSource, opts.httpApis),
            judge = BotStore.normalizeSlotProvider(loaded?.llmJudgeSource, allowLocal = true, opts.httpApis),
            summary = BotStore.normalizeSlotProvider(loaded?.llmSummarySource, allowLocal = true, opts.httpApis),
            search = BotStore.normalizeSlotProvider(loaded?.llmSearchSource, allowLocal = true, opts.httpApis),
            vision = BotStore.normalizeSlotProvider(loaded?.llmVisionSource, allowLocal = true, opts.httpApis),
        )
        modelAllocation = loadedAlloc
        inherit = !loadedAlloc.hasAnyCustom
        modelOptions = opts
        personas = plist
        // 迁移：老 bot 没有 persona_meta.json 的，打开时就地按「当前人格来源」补一份
        // （Python 侧对缺文件是「回退按名字」，导入的同名人格会被误判成内置，所以才要补）
        val curPersona = loaded?.persona.orEmpty()
        if (curPersona.isNotBlank()) {
            val d = java.io.File(BotHost.dataDir(ctx), appid)
            withContext(Dispatchers.IO) { PersonaAssets.ensurePersonaMeta(ctx, curPersona, d) }
        }
        // 群里自动接话：本 bot 的三态覆盖（设置页那一行是全局默认，两者不再共用同一个值）
        autochatOverride = withContext(Dispatchers.IO) { ctx.groupAutochatOverride(appid) }
        // 回复判定 / 回复延迟：本 bot 的覆盖（"" 与 0/0 = 跟随全局）+ 全局实际值
        judgeOverride = loaded?.judgeLevelOverride.orEmpty()
        delayMinMs = loaded?.replyDelayMinMs ?: 0
        delayMaxMs = loaded?.replyDelayMaxMs ?: 0
        // 观看视频：本 bot 的覆盖（null = 跟随全局）+ 全局那一档
        videoWatchOverride = withContext(Dispatchers.IO) { BotStore.videoWatchOverride(ctx, appid) }
        globalVideoWatch = withContext(Dispatchers.IO) { ctx.videoWatch }
        // 动作 / 表情：本 bot 的覆盖（null = 跟随全局）+ 全局那一档
        actionOverride = withContext(Dispatchers.IO) { BotStore.actionOverride(ctx, appid) }
        globalAction = withContext(Dispatchers.IO) { ctx.actionEnabled }
        globalJudge = withContext(Dispatchers.IO) { ctx.llmJudgeLevel }
        globalDelayMin = withContext(Dispatchers.IO) { ctx.replyDelayMinMs }
        globalDelayMax = withContext(Dispatchers.IO) { ctx.replyDelayMaxMs }

        // ② 称呼 + 问候：本 bot 自己的 phrases.json / greetings.json（缺文件就是空 / 默认值）
        val words = withContext(Dispatchers.IO) { WordsStore.loadBot(ctx, appid) }
        aliasMaster = words.master
        aliasOthers = words.others
        greetOn = words.enabled
        greetOwner = words.ownerTarget
        greetGroups = words.groupsTarget
        // 内置人格的候选文案只在运行时那张表里（文件里 slots 的 lines 是空的），问它一次只读快照
        val curPersonaName = presetPersonaName(curPersona)
        val fixedRaw = withContext(Dispatchers.IO) {
            if (curPersonaName.isBlank()) "[]" else BotHost.presetGreetings(curPersonaName)
        }
        val fixed = parsePresetSlots(fixedRaw)
        preset = if (PersonaAssets.isNone(curPersona)) false else (fixed.isNotEmpty() || words.preset)
        slots = mergeGreetSlots(fixed, words.slots.map { it.toGreetSlot() })
        slotsBaseline = slots

        // ③ openid：主人（问候发私聊用）+ 群列表（「另记到 N 个群」用）
        collectIds()

        // ④ 表情库张数：<botdir>/stickers/library.json（卡片右侧「N 张 / 未添加」）
        stickerCount = withContext(Dispatchers.IO) { StickerStore.load(ctx, appid).size }

        // ⑤ 群管理：已配规则的群数量 + 进群欢迎（bot 级默认，<botdir>/group_admin/_default.json）
        adminCount = withContext(Dispatchers.IO) { GroupAdmin.configured(ctx, appid).size }
        val welcome = withContext(Dispatchers.IO) { GroupAdmin.defaultWelcome(ctx, appid) }
        welcomeOn = welcome.enabled
        welcomeAt = welcome.at
        welcomeText = welcome.text
        // 内置人格 → 欢迎语锁死；判定口径与 Python 侧 _greet_preset 一致（先看 persona_meta.json）
        welcomeBuiltin = withContext(Dispatchers.IO) {
            builtinPersona(ctx, appid, loaded?.persona.orEmpty())
        }
        welcomeName = presetPersonaName(loaded?.persona.orEmpty())
        builtinW = withContext(Dispatchers.IO) { parseBuiltinWelcomes(BotHost.builtinWelcomes()) }
        ready = true
    }

    // 老的 tasks.json「定时任务」已下线：编辑页不再读写它，运行侧也不再执行（见 bot_runner._sched_loop）
    fun saveAll() {
        if (!ready || saving) return
        // 时段表先在本线程校验 / 归一化：时刻写错、候选空着都不落盘（也不静默丢时段）
        val (normalized, slotErr) = normalizeGreetSlots(slots, preset)
        if (normalized == null) {
            AppToast.show(slotErr)
            return
        }
        slots = normalized
        saving = true
        // 读盘 + 写盘（加密、落 JSON）都塞进 IO：点一下保存不该把主线程顶住
        scope.launch {
            try {
            val saved = withContext(Dispatchers.IO) {
                val old = BotStore.load(ctx).firstOrNull { it.appid == appid }
                val prevWords = WordsStore.loadBot(ctx, appid)
                val newSecret = secret.trim()
                val resolvedAlloc = if (inherit) BotModelAllocation() else BotModelAllocation(
                    main = BotStore.normalizeBotLlmSource(modelAllocation.main, modelOptions.httpApis),
                    judge = BotStore.normalizeSlotProvider(modelAllocation.judge, allowLocal = true, modelOptions.httpApis),
                    summary = BotStore.normalizeSlotProvider(modelAllocation.summary, allowLocal = true, modelOptions.httpApis),
                    search = BotStore.normalizeSlotProvider(modelAllocation.search, allowLocal = true, modelOptions.httpApis),
                    vision = BotStore.normalizeSlotProvider(modelAllocation.vision, allowLocal = true, modelOptions.httpApis),
                )
                if (old != null) {
                    BotStore.upsert(
                        ctx,
                        old.copy(
                            secret = newSecret.ifBlank { old.secret },
                            // 填了新密钥才清损坏状态让 toJson 重新加密；留空则维持原密文
                            secretBroken = if (newSecret.isNotBlank()) false else old.secretBroken,
                            secretRaw = if (newSecret.isNotBlank()) "" else old.secretRaw,
                            persona = persona,
                            enabled = enabled,
                            name = name.trim(),
                            useGlobalLlm = !resolvedAlloc.hasAnyCustom,
                            llmSource = resolvedAlloc.main,
                            llmJudgeSource = resolvedAlloc.judge,
                            llmSummarySource = resolvedAlloc.summary,
                            llmSearchSource = resolvedAlloc.search,
                            llmVisionSource = resolvedAlloc.vision,
                            // Bot 互聊：判定三档 + 延迟区间（"" / 0,0 = 跟随全局）
                            judgeLevelOverride = judgeOverride,
                            replyDelayMinMs = delayMinMs,
                            replyDelayMaxMs = delayMaxMs,
                        )
                    )
                }
                val refreshedBot = BotStore.load(ctx).firstOrNull { it.appid == appid }
                // 保存即落地：Python 每次回复读的都是 <botdir>/persona.txt，
                // 只写 localbots.json 的话运行中的 bot 要等下次 startAll 才换人格。
                if (persona.isNotBlank()) {
                    PersonaAssets.writeTo(ctx, persona, java.io.File(BotHost.dataDir(ctx), appid))
                }
                // ③ 称呼 / 问候：写本 bot 自己的两份文件（<botdir>/phrases.json + greetings.json）
                var wordsErr = ""
                if (!WordsStore.saveBotAliases(ctx, appid, aliasMaster, aliasOthers)) {
                    wordsErr = "称呼没写进 phrases.json"
                }
                if (!WordsStore.saveBotEnabled(ctx, appid, greetOn)) {
                    wordsErr = "启用开关没写进 greetings.json"
                }
                if (!WordsStore.saveBotTargets(ctx, appid, greetOwner, greetGroups)) {
                    wordsErr = "发到哪里没写进 greetings.json"
                }
                val okSlots = if (preset) {
                    // 内置人格：落 name / at / window_min / disabled，preset 保持 true（内容由运行时给）
                    WordsStore.saveBotSlotTimes(ctx, appid, normalized.map { it.toWordsSlot() })
                } else {
                    // 自定义人格 / 无人格：关掉的时段照样写盘（disabled=true），允许从原内置人格切出时清掉 preset=true
                    WordsStore.saveBotSlots(
                        ctx,
                        appid,
                        normalized.map { it.toWordsSlot() },
                        allowClearPreset = true,
                    )
                }
                if (!okSlots) wordsErr = "时段没写进 greetings.json"
                // 进群欢迎：写 <botdir>/group_admin/_default.json 的 welcome（已配规则的群同步一份）
                val welcomeErr = GroupAdmin.saveWelcome(
                    ctx,
                    appid,
                    GroupAdmin.Welcome(
                        welcomeOn,
                        welcomeAt,
                        (if (welcomeBuiltin) builtinW.of(welcomeName, welcomeText) else welcomeText).trim(),
                    ),
                )
                if (welcomeErr != null && wordsErr.isBlank()) {
                    wordsErr = welcomeErr
                }
                // 启用开关在这一页也走同一套「立刻生效」：所有配置文件写完后再起停，避免新配置还没落盘就启动
                val justStarted = old != null && !old.enabled && enabled
                if (old != null && old.enabled != enabled) {
                    if (enabled) {
                        BotHost.startOne(ctx, appid, "编辑保存")
                    } else {
                        BotHost.stopOne(ctx, appid, "编辑保存")
                    }
                }
                // 运行时只在启动时建调度循环、配置是每轮现读的，所以改动要重连一次才生效；
                // 但只有「当前启用、并非刚新启动、且值确实变了」才重连（关闭启用或已禁用绝不触发重启）。
                val slotChanged = normalized != slotsBaseline
                val changed = slotChanged || old != null && old.let { o ->
                    o.persona != persona ||
                        o.name.trim() != name.trim() ||
                        o.llmSource != resolvedAlloc.main ||
                        o.llmJudgeSource != resolvedAlloc.judge ||
                        o.llmSummarySource != resolvedAlloc.summary ||
                        o.llmSearchSource != resolvedAlloc.search ||
                        o.llmVisionSource != resolvedAlloc.vision ||
                        o.secret != secret.trim().ifBlank { o.secret } ||
                        o.judgeLevelOverride != judgeOverride ||
                        o.replyDelayMinMs != delayMinMs ||
                        o.replyDelayMaxMs != delayMaxMs ||
                        prevWords.master != aliasMaster ||
                        prevWords.others != aliasOthers ||
                        prevWords.enabled != greetOn ||
                        prevWords.ownerTarget != greetOwner ||
                        prevWords.groupsTarget != greetGroups
                }
                val note = if (!enabled || justStarted || !changed || !BotRestarts.requestOne(ctx, appid, "编辑保存")) {
                    ""
                } else {
                    "重启中「" + name.trim().ifBlank { appid } + "」…"
                }
                SavedNote(
                    note = note,
                    wordsErr = wordsErr,
                    slotChanged = slotChanged,
                    refreshedBot = refreshedBot,
                )
            }
            // 存过就是新基线：下次保存没再动时段，就不会又断一次线
            if (saved.slotChanged) slotsBaseline = slots
            if (saved.refreshedBot != null) {
                bot = saved.refreshedBot
                if (!saved.refreshedBot.secretBroken && secret.isNotBlank()) secret = ""
            }
            AppToast.show(
                when {
                    saved.wordsErr.isNotBlank() -> "已保存，但" + saved.wordsErr
                    saved.note.isNotBlank() -> "已保存 · " + saved.note
                    else -> "已保存"
                }
            )
            } finally {
                saving = false
            }
        }
    }

    // 本页 / 群配置 / 群管理 / 表情图片库：同一条 NavDisplay 通道，转场与 App 层二级页同源
    // （navExpansion()：从被点的卡片展开；拿不到锚点时库自己退回滑入）。
    // 用本层自己的栈而不是往 App 的栈上 push：编辑页状态全在 remember 里，被新 entry 盖掉会丢。
    val expand = navExpansion()
    NavDisplay(
        backStack = subStack,
        effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius()),
        // 本层三个子页能弹就弹自己（以前直接调 onBack 会一次跳出整个编辑页），只在根层退出本页
        onBack = { if (subStack.size > 1) popSub() else onBack() },
    ) {
        // 本页：根 entry，自己不带侧滑（与 App 层 Route.Main 同规矩）
        entry<BotSub.Edit>(swipeDismiss = NavSwipeDirection.None) {
            SecondaryPrefScaffold(
                metrics = metrics,
                title = title,
                subtitle = "AppID " + appid,
                onBack = onBack,
            ) {
                // ① 基本信息：AppID 只读 + 启用开关 + 名字
                PrefSection(title = "基本信息") {
                    PrefBasicRow(
                        title = "AppID 无法更改",
                        summary = appid,
                    )
                    PrefDivider()
                    PrefSwitchRow(
                        title = "启用",
                        summary = if (enabled) "保存就上线" else "保存就下线",
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                    )
                    PrefDivider()
                    PrefCardContent {
                        BotFormField(
                            label = "名字",
                            value = name,
                            onValueChange = { name = it },
                            hint = "方便认，可留空",
                        )
                    }
                }

                // ② 密钥：落盘加密（Keystore），输入框默认掩码 + 眼睛切换，留空 = 不修改
                BotFormSecretSection(
                    saved = bot?.secret?.isNotBlank() == true,
                    secretBroken = bot?.secretBroken == true,
                    value = secret,
                    onValueChange = { secret = it },
                    bottomGap = 0.dp,
                )

                // ③ 主人 openid：只留这一项（群 / 私聊 openid 两组按用户要求删掉）
                PrefSection(title = "主人 openid") {
                    PrefCardContent(gap = 8.dp) {
                        Text(
                            text = "定时问候私聊和主人互动所需要",
                            fontSize = PanelTokens.SummarySize,
                            color = PanelColors.onSurfaceVariantSummary,
                        )
                        if (owner.isBlank()) {
                            Text(
                                text = "未采集到主人openid：启用 bot 后私信一条消息给 bot 即可回此处采集",
                                fontSize = PanelTokens.SummarySize,
                                color = PanelColors.onSurfaceVariantSummary,
                            )
                        } else {
                            // 单行 + 等宽 + 超长省略号，不再用整块大方块占半屏
                            Text(
                                text = owner,
                                fontSize = PanelTokens.SummarySize,
                                fontFamily = FontFamily.Monospace,
                                color = PanelColors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        PanelPillRow {
                            PanelSecondaryButton(
                                text = "从运行记录采集",
                                onClick = { scope.launch { collectIds(notify = true) } },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                // ⑤ 人格：内置档（assets/personas）+ 自定义档（files/personas），末尾「自定义…（导入文件）」
                BotFormPersonaSection(
                    personas = personas,
                    selected = persona,
                    customNames = customNames,
                    onSelect = { onPersonaSelected(it) },
                    onImport = { openPersonaPicker() },
                    onDeleteCustom = { full ->
                        PersonaAssets.deleteCustom(ctx, full)
                        personas = PersonaAssets.listWithNone(ctx)
                        if (persona == full) onPersonaSelected("")
                        AppToast.show("已删除人格：" + full.removePrefix(PersonaAssets.CUSTOM_PREFIX))
                    },
                    bottomGap = 0.dp,
                )

                // ⑥ 称呼：只有两个对象（主人 / 其他人），写 <botdir>/phrases.json 的 aliases
                PrefSection(title = "称呼") {
                    PrefCardContent(gap = 4.dp) {
                        BotFormField(
                            label = "主人",
                            value = aliasMaster,
                            onValueChange = { aliasMaster = it },
                            hint = "怎么称呼主人",
                        )
                        BotFormField(
                            label = "其他人",
                            value = aliasOthers,
                            onValueChange = { aliasOthers = it },
                            hint = "怎么称呼其他人",
                        )
                    }
                    PrefNote(text = "主人就是上方记录到的 openid")
                }

                // ⑥′ 表情 / 图片库：一行入口（张数写进 summary），点开二级页管理。
                PrefSection {
                    PrefArrowRow(
                        title = "表情 / 图片库",
                        summary = "点开管理：导图、删图 · " +
                            (if (stickerCount > 0) stickerCount.toString() + " 张" else "未添加"),
                        modifier = Modifier.navTransitionSource(route = BotSub.Stickers),
                        onClick = { openSub(BotSub.Stickers) },
                    )
                }

                // ⑥″ 观看视频：按 bot 的三态覆盖（跟随全局 / 开 / 关）。改完立刻写文件，
                //     不用点保存 —— Python 侧每条消息现读 <botdir>/video_watch.json。
                PrefSection(title = "观看视频") {
                    val videoIdx = videoWatchIndex(videoWatchOverride)
                    PrefDropdownRow(
                        title = "观看视频",
                        summary = "是否让bot「观看」视频",
                        items = videoWatchLabels(globalVideoWatch),
                        selectedIndex = videoIdx,
                        collapsedText = if (videoIdx == 0) "跟随全局" else null,
                        onSelectedIndexChange = { i ->
                            val v = videoWatchValue(i)
                            videoWatchOverride = v
                            BotStore.setVideoWatchOverride(ctx, appid, v)
                            AppToast.show(
                                "观看视频：" + when (v) {
                                    null -> "跟随全局"
                                    true -> "开"
                                    false -> "关"
                                }
                            )
                        },
                    )
                }

                // ⑥‴ 动作 / 表情：按 bot 的三态覆盖（跟随全局 / 开 / 关），写 <botdir>/action.json。
                //      改完立刻写文件，不用点保存 —— Python 侧每条消息现读这个文件。
                PrefSection(title = "动作 / 表情") {
                    val actionIdx = actionIndex(actionOverride)
                    PrefDropdownRow(
                        title = ACTION_ROW_TITLE,
                        summary = "开启后可以在回复里用（动作）和 emoji；关闭则只用文字表达",
                        items = actionLabels(globalAction),
                        selectedIndex = actionIdx,
                        collapsedText = if (actionIdx == 0) "跟随全局" else null,
                        onSelectedIndexChange = { i ->
                            val v = actionValue(i)
                            actionOverride = v
                            BotStore.setActionOverride(ctx, appid, v)
                            AppToast.show(
                                ACTION_ROW_TITLE + "：" + when (v) {
                                    null -> "跟随全局"
                                    true -> "开"
                                    false -> "关"
                                }
                            )
                        },
                    )
                }

                // ⑦ 问候：总开关 + 发到哪 + 时段表（每段在窗口内随机挑一刻发一条）
                PrefSection(title = "问候") {
                    PrefSwitchRow(
                        title = "启用定时问候",
                        summary = if (greetOn) "到点问候" else "不启用问候",
                        checked = greetOn,
                        onCheckedChange = { greetOn = it },
                    )
                    PrefSwitchRow(
                        title = "发到主人私聊",
                        summary = "发给主人的私聊",
                        checked = greetOwner,
                        onCheckedChange = { greetOwner = it },
                    )
                    PrefSwitchRow(
                        title = "发到所有已知群",
                        summary = "运行记录里出现过的群都发，可到下方「按群单独设置」对群单独配置；需群主在群机器人资料卡中开启「机器人主动在群聊内发言」。",
                        checked = greetGroups,
                        onCheckedChange = { greetGroups = it },
                    )
                    PrefNote(text = "每天在窗口里随机挑一刻，bot 之间错开。")
                    PrefDivider()
                    // 进群欢迎：写 <botdir>/group_admin/_default.json 的 welcome（契约与群管理规则页同一份）
                    PrefSwitchRow(
                        title = "进群欢迎",
                        summary = "新成员入群欢迎",
                        checked = welcomeOn,
                        onCheckedChange = { welcomeOn = it },
                    )
                    PrefNote(text = "先去 QQ 开放平台开「群成员事件」，不然收不到")
                    PrefSwitchRow(
                        title = "@ 新成员",
                        summary = if (welcomeAt) "欢迎语前面 @ 新成员" else "不 @，只发欢迎语",
                        checked = welcomeAt,
                        onCheckedChange = { welcomeAt = it },
                    )
                    PrefCardContent {
                        if (welcomeBuiltin) {
                            // 内置人格：文案由人格定死（与 Python 侧预设一致），输入框置灰只读
                            ReadOnlyWelcomeField(
                                value = builtinW.of(welcomeName, welcomeText),
                                hint = "内置人格无法更改欢迎语",
                            )
                        } else {
                            BotFormField(
                                label = "欢迎语",
                                value = welcomeText,
                                onValueChange = { welcomeText = it },
                                hint = "比如：欢迎～随便问",
                                singleLine = false,
                                minLines = 2,
                            )
                        }
                    }
                    PrefDivider()
                    PrefCardContent(gap = 8.dp) {
                        Text(
                            text = if (preset) {
                                "内置文案无法更改，时刻和窗口可改"
                            } else {
                                "时段和问候能增删，行首可选开关"
                            },
                            fontSize = PanelTokens.SummarySize,
                            color = if (preset) PanelColors.onSurfaceVariantSummary else PanelColors.primary,
                        )
                        if (slots.isEmpty()) {
                            Text(
                                text = "设置时段",
                                fontSize = PanelTokens.SummarySize,
                                color = PanelColors.onSurfaceVariantSummary,
                            )
                        }
                        slots.forEachIndexed { index, s ->
                            if (index > 0) {
                                PrefDivider(startIndent = 0.dp, endIndent = 0.dp)
                            }
                            GreetSlotRow(
                                slot = s,
                                preset = preset,
                                expanded = openSlot == index,
                                onToggleExpand = { openSlot = if (openSlot == index) -1 else index },
                                onChange = { next ->
                                    slots = slots.toMutableList().also { it[index] = next }
                                },
                                onDelete = {
                                    slots = slots.filterIndexed { i, _ -> i != index }
                                    if (openSlot >= slots.size) openSlot = -1
                                },
                            )
                        }
                        if (!preset) {
                            PanelPillRow {
                                PanelIconPillButton(
                                    text = "添加时段",
                                    icon = MiuixIcons.Add,
                                    onClick = {
                                        slots = slots + GreetSlot(
                                            name = "",
                                            at = "12:00",
                                            windowMin = "30",
                                            lines = listOf(""),
                                        )
                                        openSlot = slots.size - 1
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                // ⑧ 群里接话：按 bot 的三态覆盖（跟随全局 / 开 / 关）。设置页那一行是全局默认，
                //    两者是**不同的存储**：这里改的是 BotStore.group_autochat_override，只影响本 bot。
                PrefSection(title = "群内接话") {
                    PrefDropdownRow(
                        title = "群里自动接话",
                        summary = "关闭时群里只回 @",
                        items = AUTOCHAT_LABELS,
                        selectedIndex = autochatIndex(autochatOverride),
                        onSelectedIndexChange = { i ->
                            val v = autochatValue(i)
                            autochatOverride = v
                            ctx.setGroupAutochatOverride(appid, v)
                            // 立刻推给 Python（判定是每条消息现读的），不用重启 bot
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    BotHost.setGroupAutochatOverride(ctx, appid, v)
                                }
                                AppToast.show("群里自动接话：" + AUTOCHAT_LABELS[i])
                            }
                        },
                    )
                }

                // 回复判定 + 回复延迟：都是**按 bot 的覆盖**（跟随全局 = 落盘 "" 与 0,0），
                // 改这里只影响本 bot，保存时跟其它字段一起写 localbots.json（沿用「保存即重启该 bot」）。
                PrefSection(title = "回复判定与延迟") {
                    if (judgeRandom) {
                        // 随机判定：三档覆盖不生效（真正生效的是设置页的「闲聊概率」），
                        // 这一行只留灰字说明、不给下拉 —— 点了也改不了任何东西。
                        PrefBasicRow(
                            title = "回复判定",
                            summary = "跟随全局 · 随机模式",
                            enabled = false,
                        )
                    } else {
                        val judgeIdx = judgeIndex(judgeOverride)
                        PrefDropdownRow(
                            title = "回复判定",
                            summary = "没被 @ 时的插话策略",
                            items = judgeLabels(globalJudge),
                            selectedIndex = judgeIdx,
                            collapsedText = if (judgeIdx == 0) "跟随全局" else null,
                            onSelectedIndexChange = { i ->
                                judgeOverride = judgeValue(i)
                                val picked = if (i == 0) "跟随全局" else judgeLabels(globalJudge)[i]
                                AppToast.show("回复判定：" + picked + "，保存后生效")
                            },
                        )
                    }
                    PrefDivider()
                    val delayIdx = botDelayIndex(delayMinMs, delayMaxMs)
                    PrefDropdownRow(
                        title = "回复延迟",
                        summary = "区间内时间回复等待时间",
                        items = botDelayLabels(globalDelayMin, globalDelayMax, delayMinMs, delayMaxMs),
                        selectedIndex = delayIdx,
                        collapsedText = if (delayIdx == 0) "跟随全局" else null,
                        onSelectedIndexChange = { i ->
                            when {
                                // 0 = 跟随全局：两个键都写 0，Python 侧按全局那档
                                i == 0 -> {
                                    delayMinMs = 0
                                    delayMaxMs = 0
                                    AppToast.show("回复延迟：跟随全局，保存后生效")
                                }
                                // 最后一项 = 自定义…：弹两行秒数面板，值回来再写状态
                                i >= BOT_DELAY_CHOICES.size + 1 -> showDelayDialog = true
                                else -> {
                                    val c = BOT_DELAY_CHOICES[i - 1]
                                    delayMinMs = c.min
                                    delayMaxMs = c.max
                                    AppToast.show("回复延迟：" + c.label + "，保存后生效")
                                }
                            }
                        },
                    )
                }

                // ⑨ 群配置：每个群单独设自动接话 / 每日额度 / 联网 / 整群静音
                //    （<botdir>/groups/<openid>.json；没配过的群沿用上面那三层判定）
                PrefSection(title = "群配置") {
                    PrefArrowRow(
                        title = "按群单独设置",
                        summary = "用于单独配置各个已进群聊",
                        modifier = Modifier.navTransitionSource(route = BotSub.Groups),
                        onClick = { openSub(BotSub.Groups) },
                    )
                }

                // ⑨′ 群管理：一行入口（右侧「N 个群已配置」），点开二级页挑群设规则
                //     （<botdir>/group_admin/<openid>.json；没配过的群完全不管）
                PrefSection {
                    PrefArrowRow(
                        title = "群管理",
                        summary = "关键词和惩罚阶梯，点开挑群 · " + adminCount + " 个群已配置",
                        modifier = Modifier.navTransitionSource(route = BotSub.Admin),
                        onClick = { openSub(BotSub.Admin) },
                    )
                }

                // ⑨ 模型：继承开关 / 按 bot 独立来源分配卡片（与「添加 bot」页同一份共享组件）
                BotFormModelSection(
                    inherit = inherit,
                    onInheritChange = { inherit = it },
                    allocation = modelAllocation,
                    onAllocationChange = { modelAllocation = it },
                    options = modelOptions,
                    bottomGap = 0.dp,
                )

                // ⑩ 动作：两个胶囊本身有底，不再给它们套一层卡（一卡一行按钮 = 最典型的臃肿）
                PanelPillRow {
                    PanelPrimaryButton(
                        text = "保存",
                        enabled = ready && !saving,
                        onClick = { saveAll() },
                        modifier = Modifier.weight(1f),
                    )
                    PanelSecondaryButton(text = "返回", onClick = onBack, modifier = Modifier.weight(1f))
                }
            }
        }

        // 三个子页：onBack 只回本层，进退都交给 NavDisplay（转场与 App 层二级页同源）
        entry<BotSub.Groups>(transition = expand, swipeDismiss = NavSwipeDirection.LeftToRight) {
            PredictiveBackGate(canPop = subStack.size > 1) { popSub() }
            GroupConfigScreen(metrics = metrics, appid = appid) { popSub() }
        }
        entry<BotSub.Admin>(transition = expand, swipeDismiss = NavSwipeDirection.LeftToRight) {
            PredictiveBackGate(canPop = subStack.size > 1) { popSub() }
            GroupAdminScreen(metrics = metrics, appid = appid) { popSub() }
        }
        entry<BotSub.Stickers>(transition = expand, swipeDismiss = NavSwipeDirection.LeftToRight) {
            PredictiveBackGate(canPop = subStack.size > 1) { popSub() }
            StickerLibraryScreen(metrics = metrics, appid = appid, botName = title) { popSub() }
        }
    }

    // 从二级页回到本页时重算右侧计数。顶栏返回 / 侧滑 / 预测性返回三条路都落在这里，
    // 所以按「栈回到只剩本页」判定，而不是挂在各个 onBack 上（手势返回不经它们）。
    LaunchedEffect(subStack.size) {
        if (subStack.size == 1) {
            stickerCount = withContext(Dispatchers.IO) { StickerStore.load(ctx, appid).size }
            adminCount = withContext(Dispatchers.IO) { GroupAdmin.configured(ctx, appid).size }
        }
    }

    // 「回复延迟 → 自定义…」：界面填秒、落盘毫秒（两个都填 0 = 不延迟 = 1/1）
    BotDelayDialog(
        show = showDelayDialog,
        initialMinSec = secFromMs(delayMinMs.coerceAtLeast(1)),
        initialMaxSec = secFromMs(delayMaxMs.coerceAtLeast(1)),
        onConfirm = { lo, hi ->
            showDelayDialog = false
            if (lo <= 0 && hi <= 0) {
                delayMinMs = 1
                delayMaxMs = 1
                AppToast.show("回复延迟：不延迟，保存后生效")
            } else {
                delayMinMs = minOf(lo, hi).coerceAtLeast(1) * 1000
                delayMaxMs = maxOf(lo, hi).coerceAtLeast(1) * 1000
                AppToast.show("回复延迟：" + botDelayText(delayMinMs, delayMaxMs) + "，保存后生效")
            }
        },
        onDismiss = { showDelayDialog = false },
    )
}

/**
 * 只读的欢迎语展示框（内置人格用）：与输入框同尺寸、同圆角，但底色压灰、文字淡一档 ——
 * 一眼看出「这段是人格自带的，改不了」，而不是给个能点却打不进字的空输入框。
 */
@Composable
private fun ReadOnlyWelcomeField(value: String, hint: String) {
    Column(Modifier.padding(top = 8.dp, bottom = 6.dp)) {
        Text(
            text = "欢迎语",
            fontSize = 13.sp,
            fontWeight = FontWeight(550),
            color = PanelColors.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        Text(
            text = value,
            fontSize = PanelTokens.ButtonTextSize,
            color = PanelColors.onSurface.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PanelTokens.CardRadius))
                .background(PanelColors.surfaceContainerHigh)
                .padding(PanelMetrics.NoticeInside),
        )
        Text(
            text = hint,
            fontSize = 13.sp,
            color = PanelColors.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 4.dp, top = 6.dp),
        )
    }
}

/**
 * 这个 bot 是不是内置人格：优先 <botdir>/persona_meta.json 的 builtin（与 Python 侧
 * _greet_preset 同一口径，名字撞上不算内置），没有该文件时按 persona_name.txt 是否带
 * 「自定义：」前缀判断 —— 与 Python 侧的回退完全一致。
 */
private fun builtinPersona(ctx: android.content.Context, appid: String, persona: String): Boolean {
    if (PersonaAssets.isNone(persona)) return false
    val dir = java.io.File(BotHost.dataDir(ctx), appid)
    val meta = java.io.File(dir, PersonaAssets.META)
    if (meta.isFile) {
        val o = runCatching { JSONObject(meta.readText(Charsets.UTF_8)) }.getOrNull()
        if (o != null && o.has("builtin")) return o.optBoolean("builtin", false)
    }
    val raw = runCatching { java.io.File(dir, "persona_name.txt").readText(Charsets.UTF_8) }
        .getOrNull().orEmpty().trim()
    if (raw.isNotBlank()) {
        if (PersonaAssets.isNone(raw)) return false
        return !raw.startsWith(PersonaAssets.CUSTOM_PREFIX)
    }
    return PersonaAssets.isBuiltinName(ctx, persona)
}

/**
 * 内置人格的进群欢迎语（bot_runner.builtin_welcomes 的**只读快照**）：人格名 → 文案 + 通用兜底。
 *
 * 表只有 Python 一份，页面进来看一次 —— 以前这里抄了一份，改一处漏一处就出现
 * 「新建的 bot 落盘成旧欢迎语」。读不到（Python 没起来）就沿用已存的文本，绝不留空。
 */
private class BuiltinWelcomes(val items: Map<String, String>, val generic: String) {
    fun of(name: String, stored: String): String =
        items[name.trim()] ?: generic.ifBlank { stored }
}

private val NO_BUILTIN_WELCOMES = BuiltinWelcomes(emptyMap(), "")

private fun parseBuiltinWelcomes(raw: String): BuiltinWelcomes = try {
    val o = JSONObject(raw)
    val items = java.util.LinkedHashMap<String, String>()
    val src = o.optJSONObject("items")
    if (src != null) {
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = src.optString(k, "").trim()
            if (v.isNotEmpty()) items[k.trim()] = v
        }
    }
    BuiltinWelcomes(items, o.optString("generic", "").trim())
} catch (e: Exception) {
    NO_BUILTIN_WELCOMES
}

/** bot_runner.ids_for() 的结果（只用 owner + groups）。 */
private data class Ids(val owner: String, val groups: List<String>)

private fun parseIds(raw: String): Ids {
    val o = runCatching { JSONObject(raw) }.getOrNull() ?: return Ids("", emptyList())
    val gs = ArrayList<String>()
    o.optJSONArray("groups")?.let { arr ->
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let { gs.add(it) }
        }
    }
    return Ids(o.optString("owner").orEmpty(), gs)
}

// ── 称呼 / 问候：页面上的中间表示 ──────────────────────────────────────
//
// 落盘格式见 local/WordsStore.kt：
//   <botdir>/phrases.json    {"aliases": {"master": "…", "others": "…"}}
//   <botdir>/greetings.json  {"preset": …, "enabled": …, "targets": {…}, "slots": […]}
// 页面只做「取值 ↔ 文案」的翻译，格式一处都没改。

/**
 * 页面上的一段问候。
 *
 * [on] 内置人格和自定义人格都认：关掉 = 落盘 disabled=true（**不从文件里删**），
 * 运行时读到就跳过这个时段；重新打开就是 disabled=false。
 */
private data class GreetSlot(
    val name: String,
    val at: String,
    val windowMin: String,
    val lines: List<String>,
    val on: Boolean = true,
) {
    fun toWordsSlot(): WordsStore.Slot = WordsStore.Slot(
        name = name.trim(),
        at = at.trim(),
        windowMin = windowMin.trim().toIntOrNull()?.coerceIn(1, 1440) ?: 30,
        lines = lines,
        disabled = !on,
    )
}

private fun WordsStore.Slot.toGreetSlot(): GreetSlot = GreetSlot(
    name = name,
    at = at,
    windowMin = windowMin.toString(),
    lines = lines,
    on = !disabled,
)

/** 保存结果：一句「顺手做了什么」+ 一句「哪一步没写成」（都可能是空串）+ 时段是否变过。 */
private data class SavedNote(
    val note: String,
    val wordsErr: String,
    val slotChanged: Boolean = false,
    val refreshedBot: LocalBot? = null,
)

/** bot_runner._PRESET_GREETINGS 里的一段（只读展示用）。 */
private data class PresetSlot(
    val name: String,
    val at: String,
    val windowMin: Int,
    val lines: List<String>,
)

/** bot_runner.preset_greetings 的 JSON → 内置人格的时段；解析不出来当没有。 */
private fun parsePresetSlots(raw: String): List<PresetSlot> = try {
    val arr = JSONArray(raw)
    (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val at = normHm(o.optString("at"))
        if (at.isEmpty()) return@mapNotNull null
        val lines = ArrayList<String>()
        o.optJSONArray("lines")?.let { la ->
            for (j in 0 until la.length()) {
                la.optString(j, "").trim().takeIf { it.isNotEmpty() }?.let { lines.add(it) }
            }
        }
        PresetSlot(
            name = o.optString("name", "").trim().ifEmpty { at },
            at = at,
            windowMin = o.optInt("window_min", 30).let { if (it <= 0) 30 else it },
            lines = lines,
        )
    }
} catch (e: Exception) {
    emptyList()
}

/**
 * 内置人格的时段表：以运行时的代码为准（名字 / 候选都从那边来），
 * 文件里的同名字段只接管「什么时候发」（at / window_min）。
 */
private fun mergeGreetSlots(fixed: List<PresetSlot>, saved: List<GreetSlot>): List<GreetSlot> {
    if (fixed.isEmpty()) return saved
    // 文件里有这个时段 → 用它记下的开关（关掉 = disabled）；文件里没有（首次迁移/还没保存过）→ 开
    return fixed.map { f ->
        val o = saved.firstOrNull { it.name == f.name }
        GreetSlot(
            name = f.name,
            at = o?.at?.takeIf { it.isNotBlank() } ?: f.at,
            windowMin = o?.windowMin?.takeIf { it.isNotBlank() } ?: f.windowMin.toString(),
            lines = f.lines,
            on = o?.on ?: true,
        )
    }
}

/** 校验 + 归一化整个时段表：第一项 null = 有问题，第二项是给人看的原因。 */
private fun normalizeGreetSlots(slots: List<GreetSlot>, preset: Boolean): Pair<List<GreetSlot>?, String> {
    val out = ArrayList<GreetSlot>(slots.size)
    slots.forEachIndexed { i, s ->
        val at = normHm(s.at)
        if (at.isEmpty()) return null to ("第 " + (i + 1) + " 个时段：开始时刻要写成 HH:MM")
        val win = s.windowMin.trim().toIntOrNull()?.coerceIn(1, 1440) ?: 30
        val lines = s.lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (!preset && s.on && lines.isEmpty()) {
            return null to ("第 " + (i + 1) + " 个时段还没有候选问候：补一条，或者把这一行关掉")
        }
        out.add(s.copy(name = s.name.trim().ifEmpty { at }, at = at, windowMin = win.toString(), lines = lines))
    }
    return out to ""
}

/** 人格下拉里的名字 → bot_runner 认的角色名（「无人格」返回空串，其余去掉「自定义：」前缀与档位后缀）。 */
private fun presetPersonaName(persona: String): String {
    if (PersonaAssets.isNone(persona)) return ""
    val n = persona.removePrefix(PersonaAssets.CUSTOM_PREFIX).trim()
    for (suf in PersonaAssets.TIER_SUFFIXES) {
        if (n.endsWith(suf)) return n.dropLast(suf.length)
    }
    return n
}

/** "8:00" / "0800" / "08:00" → "08:00"；写不成时刻 → ""。 */
private fun normHm(raw: String): String {
    val s = raw.trim()
    val h: String
    val m: String
    if (s.contains(':')) {
        h = s.substringBefore(':')
        m = s.substringAfter(':').take(2)
    } else {
        val d = s.filter { it.isDigit() }
        if (d.length < 3) return ""
        h = d.dropLast(2)
        m = d.takeLast(2)
    }
    val hh = h.toIntOrNull() ?: return ""
    val mm = m.toIntOrNull() ?: return ""
    if (hh !in 0..23 || mm !in 0..59) return ""
    return "%02d:%02d".format(hh, mm)
}

/** 开始时刻 + 窗口分钟 → 结束时刻（跨零点取模），摘要行用。 */
private fun endHm(at: String, windowMin: Int): String {
    val hm = normHm(at)
    if (hm.isEmpty()) return "—"
    val total = (hm.substringBefore(':').toInt() * 60 + hm.substringAfter(':').toInt() +
        windowMin.coerceIn(0, 24 * 60)) % (24 * 60)
    return "%02d:%02d".format(total / 60, total % 60)
}

/**
 * 一个问候时段一行：「时段名 · 08:00 – 09:00（窗口 60 分钟）」+ 行首开关；
 * 点这一行展开才显示编辑区。内置人格（[preset]）的候选文本只读，只允许改开始时刻 / 窗口分钟 / 开关；
 * 自定义人格另可选候选、改时段名、删掉整条。
 */
@Composable
private fun GreetSlotRow(
    slot: GreetSlot,
    preset: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onChange: (GreetSlot) -> Unit,
    onDelete: () -> Unit,
) {
    val win = slot.windowMin.trim().toIntOrNull()?.coerceIn(1, 1440) ?: 30
    val at = normHm(slot.at).ifEmpty { slot.at.trim() }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 内置人格也给开关：关掉只是「这个时段不发」，候选文本仍由人格自带
            Switch(checked = slot.on, onCheckedChange = { onChange(slot.copy(on = it)) })
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp)
                    .clickable { onToggleExpand() },
            ) {
                Text(
                    text = slot.name.ifBlank { at } + " · " + at + " – " + endHm(at, win) +
                        " · " + win + " 分钟内发",
                    fontSize = PanelTokens.InfoTitleSize,
                    fontWeight = FontWeight(550),
                    color = if (slot.on) PanelColors.onSurface else PanelColors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        !slot.on -> "关闭：保存后这段不发，配置保留"
                        preset -> "候选 " + slot.lines.size + " 条 · 自带，改不了"
                        slot.lines.isEmpty() -> "还没有候选问候"
                        else -> "候选 " + slot.lines.size + " 条 · 窗口内随机挑一条"
                    },
                    fontSize = 12.sp,
                    color = PanelColors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (expanded) "收起" else "展开",
                fontSize = 13.sp,
                color = PanelColors.primary,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clickable { onToggleExpand() },
            )
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth()) {
                BotFormField(
                    label = "开始时刻",
                    value = slot.at,
                    onValueChange = { nv ->
                        onChange(slot.copy(at = nv.filter { c -> c.isDigit() || c == ':' }.take(5)))
                    },
                    hint = "08:00",
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(PanelTokens.ButtonGap))
                BotFormField(
                    label = "窗口分钟",
                    value = slot.windowMin,
                    onValueChange = { nv ->
                        onChange(slot.copy(windowMin = nv.filter { c -> c.isDigit() }.take(4)))
                    },
                    hint = "30",
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
            }
            if (preset) {
                Text(
                    text = "自带文案，改不了",
                    fontSize = 13.sp,
                    fontWeight = FontWeight(550),
                    color = PanelColors.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
                if (slot.lines.isEmpty()) {
                    Text(
                        text = "启动一次 bot 才能读到候选",
                        fontSize = 13.sp,
                        color = PanelColors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                    )
                } else {
                    slot.lines.forEach { line ->
                        Text(
                            text = "· " + line,
                            fontSize = 13.sp,
                            color = PanelColors.onSurface,
                            modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                        )
                    }
                }
            } else {
                BotFormField(
                    label = "时段名",
                    value = slot.name,
                    onValueChange = { onChange(slot.copy(name = it)) },
                    hint = "早上",
                )
                Text(
                    text = "窗口内随机发送一条",
                    fontSize = 13.sp,
                    fontWeight = FontWeight(550),
                    color = PanelColors.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
                slot.lines.forEachIndexed { j, line ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BotFormField(
                            label = "问候 " + (j + 1),
                            value = line,
                            onValueChange = { nv ->
                                onChange(
                                    slot.copy(
                                        lines = slot.lines.toMutableList().also { it[j] = nv },
                                    )
                                )
                            },
                            hint = "一句话问候",
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = {
                                onChange(
                                    slot.copy(
                                        lines = slot.lines.toMutableList().also { it.removeAt(j) },
                                    )
                                )
                            }
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Delete,
                                contentDescription = "删除这条问候",
                                tint = PanelColors.error,
                            )
                        }
                    }
                }
                PanelPillRow {
                    PanelSecondaryButton(
                        text = "+ 添加问候",
                        onClick = { onChange(slot.copy(lines = slot.lines + "")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PanelPillRow {
                    PanelSecondaryButton(
                        text = "删除这个时段",
                        onClick = onDelete,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 「群里自动接话」三态的下拉文案：与 BotStore.group_autochat_override 的三个取值一一对应。 */
private val AUTOCHAT_LABELS = listOf("跟随全局", "开", "关")

/**
 * 「观看视频」三态的下拉文案：第 0 项把全局实际档写进去（与判定那行同一个写法），
 * 落盘是 <botdir>/video_watch.json 的 enabled（null / 缺文件 = 跟随全局）。
 */
private fun videoWatchLabels(globalOn: Boolean): List<String> =
    listOf("跟随全局（当前：" + (if (globalOn) "开" else "关") + "）", "开", "关")

/** 「动作 / 表情」三态行标题（设置页那一行同名，两边看到的是同一个开关的全局档与覆盖档）。 */
private const val ACTION_ROW_TITLE = "允许 bot 发动作与表情"

/**
 * 「动作 / 表情」三态的下拉文案：第 0 项把全局实际档写进去（与观看视频那行同一个写法）。
 * 落盘是 <botdir>/action.json 的 enabled，没有这个键 / 没有文件 = 跟随全局。
 */
private fun actionLabels(globalOn: Boolean): List<String> =
    listOf("跟随全局（当前：" + (if (globalOn) "开" else "关") + "）", "开", "关")

/** 落盘值 → 下拉下标（null 跟随 / true 开 / false 关）。 */
private fun actionIndex(value: Boolean?): Int = when (value) {
    true -> 1
    false -> 2
    null -> 0
}

/** 下拉下标 → 落盘值（0 = 跟随全局，action.json 里不写 enabled）。 */
private fun actionValue(index: Int): Boolean? = when (index) {
    1 -> true
    2 -> false
    else -> null
}

/** 落盘值 → 下拉下标（null 跟随 / true 开 / false 关）。 */
private fun videoWatchIndex(value: Boolean?): Int = when (value) {
    true -> 1
    false -> 2
    null -> 0
}

/** 下拉下标 → 落盘值（0 = 显式 null，Python 侧读到的就是跟随全局）。 */
private fun videoWatchValue(index: Int): Boolean? = when (index) {
    1 -> true
    2 -> false
    else -> null
}

/** 落盘值 → 下拉下标（"" 跟随 / "1" 开 / "0" 关，脏值一律按跟随）。 */
private fun autochatIndex(value: String): Int = when (value.trim()) {
    "1" -> 1
    "0" -> 2
    else -> 0
}

/** 下拉下标 → 落盘值。 */
private fun autochatValue(index: Int): String = when (index) {
    1 -> "1"
    2 -> "0"
    else -> ""
}

// ── 回复判定 / 回复延迟（Bot 互聊 1.0.8）────────────────────────────────

/**
 * 判定三档的下拉文案：第 0 项在展开列表里把**全局实际档**写进括号里；
 * 折叠态由调用点通过 collapsedText 仅显示「跟随全局」。叫法与顺序统一取 [JudgeLabels]。
 */
private fun judgeLabels(globalLevel: String): List<String> =
    listOf("跟随全局（当前：" + JudgeLabels.labelOf(globalLevel) + "）") + JudgeLabels.labels

/** 落盘值（judge_level_override）→ 下拉下标：""=跟随全局，其余按 [JudgeLabels] 的强度顺序顺延。 */
private fun judgeIndex(value: String): Int {
    val raw = value.trim().lowercase()
    val i = JudgeLabels.values.indexOf(raw)
    return if (raw.isNotEmpty() && i >= 0) i + 1 else 0
}

/** 下拉下标 → 落盘值（"" 就是跟随全局，键照样写，值为空串）。 */
private fun judgeValue(index: Int): String = JudgeLabels.values.getOrNull(index - 1).orEmpty()

/**
 * 每 bot 的延迟预设。
 *
 * 「不延迟」落盘是 1/1 毫秒而不是 0/0：0/0 已经被「跟随全局」占用（契约里 0 = 用全局），
 * 1 毫秒在运行时等价于立即回，Python 侧按「min<=0 且 max<=0 才用全局」判断也不会误判。
 */
private val BOT_DELAY_CHOICES = listOf(
    BotDelayChoice("不延迟", 1, 1),
    BotDelayChoice("1~3 秒", 1000, 3000),
    BotDelayChoice("3~7 秒", 3000, 7000),
    BotDelayChoice("6~10 秒", 6000, 10000),
)

private data class BotDelayChoice(val label: String, val min: Int, val max: Int)

/** 落盘值 → 下拉下标：0=跟随全局、1..4=预设、最后一项=自定义。 */
private fun botDelayIndex(minMs: Int, maxMs: Int): Int {
    if (minMs <= 0 && maxMs <= 0) return 0
    val i = BOT_DELAY_CHOICES.indexOfFirst { it.min == minMs && it.max == maxMs }
    return if (i >= 0) i + 1 else BOT_DELAY_CHOICES.size + 1
}

/** 延迟下拉的六项：跟随全局（括号里是全局真值）+ 四个预设 + 自定义… */
private fun botDelayLabels(
    globalMin: Int,
    globalMax: Int,
    minMs: Int,
    maxMs: Int,
): List<String> {
    val custom = botDelayIndex(minMs, maxMs) == BOT_DELAY_CHOICES.size + 1
    return listOf("跟随全局（当前：" + botDelayText(globalMin, globalMax) + "）") +
        BOT_DELAY_CHOICES.map { it.label } +
        if (custom) "自定义 · " + botDelayText(minMs, maxMs) else "自定义…"
}

/** 毫秒区间 → "3~7 秒" / "不延迟"。 */
private fun botDelayText(minMs: Int, maxMs: Int): String = when {
    minMs <= 0 && maxMs <= 0 -> "不延迟"
    minMs == maxMs -> secFromMs(minMs) + " 秒"
    else -> secFromMs(minMs) + "~" + secFromMs(maxMs) + " 秒"
}

/** 毫秒 → 秒（整秒不带小数点，非整秒留一位；不足 1 秒的自定义面板里按 0 起填）。 */
private fun secFromMs(ms: Int): String = when {
    ms < 1000 -> "0"
    ms % 1000 == 0 -> (ms / 1000).toString()
    else -> String.format(java.util.Locale.US, "%.1f", ms / 1000.0)
}

/**
 * 「回复延迟 → 自定义…」面板（本 bot）：两行秒数 + 保存 / 取消。
 *
 * 与设置页那个同一个形状，但写的是本 bot 的 reply_delay_min_ms / reply_delay_max_ms
 * （页面内只改状态，点「保存」才跟其它字段一起落盘）。
 */
@Composable
private fun BotDelayDialog(
    show: Boolean,
    initialMinSec: String,
    initialMaxSec: String,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var minSec by remember(show) { mutableStateOf(initialMinSec) }
    var maxSec by remember(show) { mutableStateOf(initialMaxSec) }
    WindowDialog(
        show = show,
        title = "回复延迟 · 本 bot",
        onDismissRequest = onDismiss,
        motion = DialogMotion.Glass,
        content = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = "两个秒数之间随机等一下，都填 0 则不延迟。",
                    fontSize = 13.sp,
                    color = PanelColors.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(PanelTokens.ButtonGap))
                BotFormField(
                    label = "最短（秒）",
                    value = minSec,
                    onValueChange = { v -> minSec = v.filter { c -> c.isDigit() }.take(4) },
                    hint = "3",
                    numeric = true,
                )
                Spacer(Modifier.height(PanelTokens.ButtonGap))
                BotFormField(
                    label = "最长（秒）",
                    value = maxSec,
                    onValueChange = { v -> maxSec = v.filter { c -> c.isDigit() }.take(4) },
                    hint = "7",
                    numeric = true,
                )
                Spacer(Modifier.height(PanelTokens.ButtonGap))
                PanelPillRow {
                    PanelPrimaryButton(
                        text = "保存",
                        onClick = {
                            onConfirm(minSec.toIntOrNull() ?: 0, maxSec.toIntOrNull() ?: 0)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PanelSecondaryButton(
                        text = "取消",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
    )
}
