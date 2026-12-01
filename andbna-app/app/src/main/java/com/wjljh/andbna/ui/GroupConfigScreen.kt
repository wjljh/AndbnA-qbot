package com.wjljh.andbna.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Notes
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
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
import com.wjljh.andbna.local.BotStore.dailyLimit
import com.wjljh.andbna.local.GroupConfig
import com.wjljh.andbna.local.GroupNames
import com.wjljh.andbna.ui.component.PanelArrowRow
import com.wjljh.andbna.ui.component.PanelDropdown
import com.wjljh.andbna.ui.component.PanelEmptyState
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelNotice
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelPrimaryButton
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTextField
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.util.PredictiveBackGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.wjljh.andbna.local.BotRestarts
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「群配置」二级页（bot 详情页那一行进来）：列出 known_chats 里见过的群，一行一个，点开编辑。
 *
 * 数据全部来自运行期真落下来的记录（bot_runner.ids_for 的 groups = known_chats.json 的群
 * + memory.json 的 g+openid 键 + last_sender 的群）。
 *
 * 群名走官方 GET /v2/groups/{openid}/info（30 QPM），由 Python 侧换 token 调；取到的结果缓存在
 * <botdir>/group_names.json（7 天），列表打开时只给「没有缓存」的群补一次（最多 5 个，串行 +
 * 隔 200ms）。取不到名字/人数就只用 openid 前 8 位兜底 —— 绝不因为查不到而挡住整页。
 *
 * 行一律 [PanelArrowRow]（[feedback] = false：可点、但没有按压动画），编辑页每行是 kit 原生
 * preference（[PanelDropdown] / [SwitchPreference]），与设置页、模型配置页同一套。
 */
/** 「群配置」这一层自己的两条路由：列表 ↔ 单个群的设置。 */
private sealed interface GroupSub : NavKey {
    data object List : GroupSub
    data class Edit(val gid: String) : GroupSub
}

@Composable
fun GroupConfigScreen(metrics: Metrics, appid: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var rows by remember(appid) { mutableStateOf<List<GroupConfig.Row>>(emptyList()) }
    var names by remember(appid) { mutableStateOf<Map<String, GroupNames.Entry>>(emptyMap()) }
    var loaded by remember(appid) { mutableStateOf(false) }
    var tick by remember(appid) { mutableStateOf(0) }
    // 列表 ↔ 单群是本层自己的 NavDisplay 栈（与 App 层二级页同一条通道）：整屏滑入 + 下层视差 +
    // 跟手预览。以前就地套 AnimatedContent，那层切法拿不到 entry 级返回分发，侧滑没有预览。
    val subStack = remember(appid) { navBackStackOf(GroupSub.List) }
    fun openSub(route: GroupSub) { if (route !in subStack) subStack.add(route) }
    fun popSub() { if (subStack.size > 1) subStack.removeLastOrNull() }

    // 组合期不读盘：群列表要过 Chaquopy，一律放 IO
    LaunchedEffect(appid, tick) {
        val (r, n) = withContext(Dispatchers.IO) {
            GroupConfig.rows(ctx, appid) to GroupNames.load(ctx, appid)
        }
        rows = r
        names = n
        loaded = true
        // 打开列表时补一次群名：只有「没有有效缓存」的群会真的发请求
        val got = withContext(Dispatchers.IO) { GroupNames.fill(ctx, appid, r.map { it.id }) }
        if (got > 0) names = withContext(Dispatchers.IO) { GroupNames.load(ctx, appid) }
    }
    val expand = navExpansion()
    NavDisplay(
        backStack = subStack,
        effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius()),
        // 库的回调是「用户按了返回」而不是「已经弹过」：本层还有上一层就弹自己，只在根层交给外层
        onBack = { if (subStack.size > 1) popSub() else onBack() },
    ) {
        // 列表：本层根 entry（列表这一层的返回是回 bot 编辑页，交给外层 entry 的 gate / 库）
        entry<GroupSub.List>(swipeDismiss = NavSwipeDirection.LeftToRight) {
            GroupListPage(
                metrics = metrics,
                appid = appid,
                rows = rows,
                names = names,
                loaded = loaded,
                onPick = { id -> openSub(GroupSub.Edit(id)) },
                onBack = onBack,
            )
        }
        // 单群设置：推入式 entry，侧滑时下层（列表）跟着露出来
        entry<GroupSub.Edit>(transition = expand, swipeDismiss = NavSwipeDirection.LeftToRight) { route ->
            PredictiveBackGate(canPop = subStack.size > 1) { popSub() }
            GroupEditScreen(
                metrics = metrics,
                appid = appid,
                gid = route.gid,
                name = names[route.gid]?.name.orEmpty(),
                onBack = { popSub() },
                onSaved = { note ->
                    AppToast.show(note)
                    popSub()
                    tick++          // 覆盖状态变了，列表重新算一遍
                },
            )
        }
    }
}

/** 列表页：一张「群（N）」卡，一行一个群。 */
@Composable
private fun GroupListPage(
    metrics: Metrics,
    appid: String,
    rows: List<GroupConfig.Row>,
    names: Map<String, GroupNames.Entry>,
    loaded: Boolean,
    onPick: (String) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        containerColor = PanelColors.surface,
        topBar = { GroupConfigHeader(appid, onBack) },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState()),
        ) {
            PageColumn(metrics) {
                if (loaded && rows.isEmpty()) {
                    SectionCard(metrics) {
                        PanelEmptyState(
                            icon = Icons.Filled.Forum,
                            title = "还没有记录到群",
                            body = "让 bot 在群里被 @ 一次，再回来就能看到。" +
                                "没配过的群跟 bot 设置走。",
                        )
                    }
                }

                if (rows.isNotEmpty()) {
                    SectionCard(metrics, title = "群 · " + rows.size, gap = 10.dp) {
                        rows.forEach { row ->
                            PanelArrowRow(
                                title = groupTitle(row.id, names[row.id]),
                                summary = groupSummary(row.id, names[row.id]),
                                icon = Icons.Filled.Forum,
                                modifier = Modifier.navTransitionSource(route = GroupSub.Edit(row.id)),
                                onClick = { onPick(row.id) },
                            )
                        }
                    }
                }

                PanelNotice(
                    "一个群一份覆盖文件：groups/<openid>.json。没配过的群跟 bot 设置走",
                )
            }
        }
    }
}

/** 群行标题：有缓存就写群名，没有就写「群 + openid 前 8 位」（整串 openid 不上界面）。 */
private fun groupTitle(gid: String, name: GroupNames.Entry?): String =
    GroupNames.label(gid, name?.name.orEmpty())

/** 群行副标题：「openid 前 8 位 · N 人」；人数取不到就只写 openid 前 8 位。 */
private fun groupSummary(gid: String, name: GroupNames.Entry?): String {
    val id8 = gid.take(8)
    val members = name?.members ?: 0
    return if (members > 0) id8 + " · " + members + " 人" else id8
}

/** 单群编辑页。 */
@Composable
private fun GroupEditScreen(
    metrics: Metrics,
    appid: String,
    gid: String,
    name: String,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    // 三态：null = 跟随（该 bot 的覆盖 / 全局），落盘写 null，不是 false
    var autoReply by remember(gid) { mutableStateOf<Boolean?>(null) }
    var webSearch by remember(gid) { mutableStateOf<Boolean?>(null) }
    var enabled by remember(gid) { mutableStateOf(true) }
    // 每日额度三态：null = 跟随全局（设置页「每日上限」）、0 = 本群不限、>0 = 本群额度；
    // custom = 选的是「自定义…」（就地输入数字）
    var limit by remember(gid) { mutableStateOf<Int?>(null) }
    var custom by remember(gid) { mutableStateOf(false) }
    var error by remember(gid) { mutableStateOf("") }
    // 读盘时的原值：保存时用它判断「真的改了」，改了才重启这个 bot
    var baseline by remember(gid) { mutableStateOf<GroupConfig.Conf?>(null) }

    LaunchedEffect(gid) {
        val conf = withContext(Dispatchers.IO) { GroupConfig.load(ctx, appid, gid) }
        baseline = conf
        autoReply = conf.autoReply
        webSearch = conf.webSearch
        enabled = conf.enabled
        limit = conf.dailyLimit
        custom = conf.dailyLimit?.let { limitPresetIndex(it) == LIMIT_CUSTOM } ?: false
    }
    fun save() {
        val conf = GroupConfig.Conf(
            autoReply = autoReply,
            dailyLimit = limit?.coerceAtLeast(0),
            webSearch = webSearch,
            enabled = enabled,
            // 这一页没有「本群主人」入口（默认自动识别：群里发言的 openid 与私聊主人一致即为主人），
            // 但老数据里可能已经写了 owner_member_openid —— 原样带过去，别因为保存一次就抹掉
            ownerMemberOpenid = baseline?.ownerMemberOpenid,
        )
        scope.launch {
            val err = withContext(Dispatchers.IO) { GroupConfig.save(ctx, appid, gid, conf) }
            if (err == null) {
                // 群配置是按 mtime 热读的，但「保存完自动重启」统一走一遍更省心；
                // 值没变就不重启（点开又关掉不该把 bot 踢下线）。
                val restarted = conf != baseline && BotRestarts.requestOne(ctx, appid, "群配置保存")
                onSaved(
                    (if (conf.isDefault) "已保存：都跟随，覆盖已删，回到 bot 设置"
                    else "已保存：" + GroupNames.label(gid, name) + " 的覆盖") +
                        if (restarted) "，顺手把 bot 重启了" else "",
                )
            } else {
                error = err
            }
        }
    }

    // 「跟随全局（…）」括号里那一档**不是写死的 50**：组合期现读 BotStore.dailyLimit
    // （设置页「每日上限」那份 prefs，0 = 无上限），设置页改成 80 / 无上限，这里跟着变。
    val globalLimit = ctx.dailyLimit
    val limitIndex = if (custom) LIMIT_CUSTOM else limitIndexOf(limit)
    val limitLabels = limitItems(
        globalLimit,
        if (limitIndex == LIMIT_CUSTOM && (limit ?: 0) > 0) limit else null,
    )

    Scaffold(
        containerColor = PanelColors.surface,
        topBar = {
            TopAppBar(
                title = "群配置",
                largeTitle = "群配置",
                subtitle = if (name.isBlank()) GroupNames.label(gid, "")
                else name + " · " + gid.take(8),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = MiuixIcons.Back,
                            contentDescription = "返回",
                            tint = MiuixTheme.colorScheme.onBackground,
                        )
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState()),
        ) {
            PageColumn(metrics) {
                if (error.isNotBlank()) PanelNotice(error, isError = true)

                SectionCard(metrics, title = "接话 · 联网 · 本群", gap = 10.dp) {
                    PanelDropdown(
                        insideMargin = PanelTokens.PrefInside,
                        title = "自动接话",
                        summary = AUTO_SUMMARIES[autoIndex(autoReply)],
                        startAction = { RowIcon(Icons.Filled.Forum, PanelColors.onSurfaceVariantSummary) },
                        items = AUTO_LABELS,
                        selectedIndex = autoIndex(autoReply),
                        onSelectedIndexChange = { i ->
                            autoReply = when (i) {
                                1 -> true
                                2 -> false
                                else -> null
                            }
                        },
                    )
                    PanelDropdown(
                        insideMargin = PanelTokens.PrefInside,
                        title = "联网",
                        summary = WEB_SUMMARIES[autoIndex(webSearch)],
                        startAction = { RowIcon(Icons.Filled.Tune, PanelColors.onSurfaceVariantSummary) },
                        items = WEB_LABELS,
                        selectedIndex = autoIndex(webSearch),
                        onSelectedIndexChange = { i ->
                            webSearch = when (i) {
                                1 -> true
                                2 -> false
                                else -> null
                            }
                        },
                    )
                    // 每日额度：弹出列表（跟随全局 / 不限 / 5 / 10 / 20 / 50 / 自定义…）；
                    // 「跟随全局」不写自己的覆盖值，读设置页「每日上限」那一档
                    PanelDropdown(
                        insideMargin = PanelTokens.PrefInside,
                        title = "每日额度",
                        summary = when (limitIndex) {
                            LIMIT_FOLLOW -> "跟设置页「每日上限」走，本群不单独设"
                            LIMIT_UNLIMITED -> "这个群不限每日条数"
                            else -> "超过后该群当天不再回复"
                        },
                        startAction = { RowIcon(Icons.Filled.Speed, PanelColors.onSurfaceVariantSummary) },
                        items = limitLabels,
                        selectedIndex = limitIndex,
                        onSelectedIndexChange = { i ->
                            if (i == LIMIT_CUSTOM) {
                                custom = true          // 就地输入：下面立刻出现输入框，数字沿用当前值
                            } else {
                                custom = false
                                limit = when (i) {
                                    LIMIT_FOLLOW -> null
                                    LIMIT_UNLIMITED -> 0
                                    else -> LIMIT_PRESETS[i - 2]
                                }
                            }
                        },
                    )
                    if (limitIndex == LIMIT_CUSTOM) {
                        PanelTextField(
                            value = (limit ?: 0).let { if (it > 0) it.toString() else "" },
                            onValueChange = { v ->
                                limit = v.filter { c -> c.isDigit() }.take(4).toIntOrNull() ?: 0
                            },
                            label = "自定义额度，留空则不限",
                            numeric = true,
                        )
                    }
                    // 「本群」原来是自己一张卡（卡里只有一个开关）：并进这张卡，
                    // 组与组之间用一条细线表达，不再多造一层卡。
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 2.dp),
                        thickness = PanelTokens.Divider,
                        color = PanelColors.dividerLine,
                    )
                    SwitchPreference(
                        insideMargin = PanelTokens.PrefInside,
                        title = "整群静音",
                        summary = if (enabled) "关闭 · 这个群照常回"
                        else "开启 · @ 也不回，定时群发也跳过",
                        startAction = { RowIcon(Icons.Filled.Notes, PanelColors.onSurfaceVariantSummary) },
                        checked = !enabled,
                        onCheckedChange = { muted -> enabled = !muted },
                    )
                }

                PanelPillRow {
                    PanelPrimaryButton(text = "保存", onClick = { save() }, modifier = Modifier.weight(1f))
                    PanelSecondaryButton(text = "返回", onClick = onBack, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/** 群配置页顶栏：细线返回箭头 + 大标题（与关于页 / 主题页 / 模型配置页同一套）。 */
@Composable
private fun GroupConfigHeader(appid: String, onBack: () -> Unit) {
    TopAppBar(
        title = "群配置",
        largeTitle = "群配置",
        subtitle = "AppID " + appid,
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = MiuixIcons.Back,
                    contentDescription = "返回",
                    tint = MiuixTheme.colorScheme.onBackground,
                )
            }
        },
    )
}

/** 「跟随全局」在每日额度列表里的下标：不写覆盖值，读设置页「每日上限」那一档。 */
private const val LIMIT_FOLLOW = 0

/** 「不限」：这个群自己不限（落盘 0），与「跟随全局」是两件事。 */
private const val LIMIT_UNLIMITED = 1

/** 具体数字档（列表下标从 2 起，与 [limitItems] 一一对应）。 */
private val LIMIT_PRESETS = listOf(5, 10, 20, 50)

/** 「自定义…」在列表里的下标：跟随 + 不限 + 四个预设之后。 */
private const val LIMIT_CUSTOM = 2 + 4

/** 额度文案：与设置页「每日上限」同一套叫法。 */
private fun limitText(v: Int?): String = when {
    v == null -> "跟随全局"
    v <= 0 -> "无上限"
    else -> v.toString() + " 条/天"
}

/** 下拉文案：首项括号里是**设置页当前那一档**，一眼看出跟随的是多少。 */
private fun limitItems(global: Int, customValue: Int?): List<String> =
    listOf("跟随全局：" + limitText(global), "不限") +
        LIMIT_PRESETS.map { it.toString() + " 条/天" } +
        listOf(if (customValue != null) "自定义：" + limitText(customValue) else "自定义…")

/** 落盘值 → 下拉下标（null = 跟随全局，0 = 不限，预设档落在 2..5，其它算「自定义…」）。 */
private fun limitIndexOf(value: Int?): Int = when {
    value == null -> LIMIT_FOLLOW
    value <= 0 -> LIMIT_UNLIMITED
    else -> LIMIT_PRESETS.indexOf(value).takeIf { it >= 0 }?.plus(2) ?: LIMIT_CUSTOM
}

/** 预设之外的数字 = 停在「自定义…」那行（读盘时决定输入框摊不摊开）。 */
private fun limitPresetIndex(value: Int): Int = limitIndexOf(value)

private val AUTO_LABELS = listOf("跟随 bot 设置", "开启：该群自动接话", "关：只回 @")
private val AUTO_SUMMARIES = listOf(
    "跟随 bot 设置",
    "开启 · 没 @ 也插话",
    "关闭 · 只回 @ 的消息",
)
private val WEB_LABELS = listOf("跟随 bot 设置", "开启：允许联网", "关闭：这个群不联网")
private val WEB_SUMMARIES = listOf(
    "跟随 bot 设置",
    "开启 · 自判搜索和 #搜 #读 都能用",
    "关闭 · 自判搜索和 #搜 #读 都不出网",
)

/** 三态值 → 下拉下标（0 跟随 / 1 开 / 2 关）。 */
private fun autoIndex(v: Boolean?): Int = when (v) {
    null -> 0
    true -> 1
    false -> 2
}
