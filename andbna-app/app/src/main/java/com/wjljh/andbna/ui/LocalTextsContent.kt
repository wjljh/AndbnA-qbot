package com.wjljh.andbna.ui

import android.content.Context
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Notes
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wjljh.andbna.local.BotHost
import com.wjljh.andbna.local.GroupNames
import com.wjljh.andbna.local.LocalBot
import com.wjljh.andbna.local.MemoryRepo
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelCheckCircle
import com.wjljh.andbna.ui.component.PanelChip
import com.wjljh.andbna.ui.component.PanelConfirmDialog
import com.wjljh.andbna.ui.component.PanelIconPillButton
import com.wjljh.andbna.ui.component.PanelIcons
import com.wjljh.andbna.ui.component.PanelMetrics
import com.wjljh.andbna.ui.component.PanelPillRow
import com.wjljh.andbna.ui.component.PanelScreen
import com.wjljh.andbna.ui.component.PanelSelectBar
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefBasicRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.PrefTokens
import com.wjljh.andbna.ui.component.modeClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text

/**
 * 多选的选中键：同一个会话 key 在不同 bot 那里是两份记忆，必须带上所属 bot 才分得清。
 * data class 的 equals 正好是「appid + key」两段，集合去重 / 命中判断都直接用它。
 */
private data class SelectedKey(val appid: String, val key: String)

/**
 * 「记忆」页（本机模式）：列表语言照 SukiSU SuperUserMiuix.kt:550-624：
 *  · 行 = 前置图标 40dp（圆角 12dp）+ 主标题 17sp(550) + 副标题 14sp + 右侧动作，行高 ≥64dp、行间 0.5dp
 *  · 批量操作收在底部胶囊行（35dp / 40dp 圆角 / 间隔 8dp）
 *  · 会话展开用 animateContentSize()；卡片无卡标题；提示条走 AnimatedVisibility
 *
 * 为什么按 bot 分开：QQ 的 openid 是按 bot 分配的 —— 同一个人在不同 bot 那里
 * openid 完全不同，所以记忆、称呼、群记录必须每个 bot 一份，混在一起就全乱了。
 * 读走 BotHost.memoryList；写（删 / 清）走 MemoryRepo —— 它按运行模式分流到本机数据或面板。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalTextsContent(
    metrics: Metrics,
    bottomInset: Dp = 0.dp,
    onOpen: (String) -> Unit = {},
    onOpenGroupPeople: (appid: String, gid: String, groupName: String) -> Unit = { _, _, _ -> },
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 读盘解析放 IO：组合期一次，不阻塞首帧
    var bots by remember { mutableStateOf<List<LocalBot>>(emptyList()) }
    LaunchedEffect(Unit) {
        bots = withContext(Dispatchers.IO) { BotStore.load(ctx) }
    }
    var sessions by remember { mutableStateOf<Map<String, List<org.json.JSONObject>>>(emptyMap()) }
    // 每个 bot 一份群名缓存（group_names.json）：key = appid，取不到名字就显示「群 + openid 前 8 位」
    var names by remember { mutableStateOf<Map<String, Map<String, GroupNames.Entry>>>(emptyMap()) }
    var tick by remember { mutableIntStateOf(0) }
    var expandedBot by remember { mutableStateOf("") }
    // 多选（相册式）：sel 存「哪个 bot 的哪个会话」—— 同一个 key 在不同 bot 那里是两份记忆，
    // 只存 key 分不清，所以带上 appid。长按任意行进入并选中它；进入后点任何 bot 分组里的行
    // 都能加选 / 取消；退到 0 项自动退出（底栏随之回来）。
    var sel by remember { mutableStateOf<Set<SelectedKey>>(emptySet()) }
    val selecting = sel.isNotEmpty()
    var confirmDel by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    // 撤销窗口现在交给全局提示条（8 秒，与条同寿）：
    // 删除成功后 AppToast.show(..., action = "撤销") —— 条一消失，按钮跟着没了

    LaunchedEffect(tick, bots.size) {
        val read = readLocalSessions(ctx, bots)
        sessions = read
        // 先把已有缓存摊上来（首帧就能看到群名），再给「还没有缓存」的群补一次
        names = withContext(Dispatchers.IO) { loadNames(ctx, bots) }
        val got = withContext(Dispatchers.IO) { fillNames(ctx, bots, read) }
        if (got > 0) names = withContext(Dispatchers.IO) { loadNames(ctx, bots) }
    }

    // 多选态把底部胶囊导航栏收走（App.kt 据这个 local 决定画不画底栏），
    // 退出（取消 / 删除完成 / 撤销后 / 离开本页）就还回来。
    val bottomBarVisible = LocalBottomBarVisible.current
    LaunchedEffect(selecting) { bottomBarVisible.value = !selecting }
    DisposableEffect(Unit) { onDispose { bottomBarVisible.value = true } }

    // 多选：退出 / 进入 / 选中切换 / 全选 —— 都只是集合里多一个或少一个 SelectedKey
    fun exitSelect() {
        sel = emptySet()
    }

    fun enterSelect(appid: String, key: String) {
        sel = sel + SelectedKey(appid, key)
    }

    fun toggleSelect(appid: String, key: String) {
        val k = SelectedKey(appid, key)
        sel = if (k in sel) sel - k else sel + k
    }

    /** 全选 = 当前列表里所有 bot 的所有会话 */
    fun selectAll() {
        sel = sessions.entries.flatMap { (appid, list) ->
            list.map { SelectedKey(appid, it.optString("key")) }
        }.toSet()
    }

    /** 行尾那个「删」：单个 bot 的一次批量删除 */
    fun deleteKeys(appid: String, keys: List<String>) {
        if (appid.isBlank() || keys.isEmpty()) return
        scope.launch {
            val r = withContext(Dispatchers.IO) { MemoryRepo.deleteMany(ctx, appid, keys) }
            AppToast.show(r.text, action = if (r.undo) "撤销" else null) {
                scope.launch {
                    val rs = withContext(Dispatchers.IO) { listOf(appid).map { MemoryRepo.undo(ctx, it) } }
                    AppToast.show(rs.joinToString("；") { it.text })
                    tick++
                }
            }
            exitSelect()
            tick++
        }
    }

    /**
     * 多选删除：按 appid 分组，每组一次 MemoryRepo.deleteMany（底层删完会自动重启那个 bot）。
     * 不绕过 MemoryRepo：分流、回执文案、undo 记录都在它里面。
     */
    fun deleteSelected() {
        if (sel.isEmpty()) return
        val groups = sel.groupBy({ it.appid }, { it.key })
        val total = sel.size
        scope.launch {
            val rs = withContext(Dispatchers.IO) {
                groups.map { (appid, keys) -> appid to MemoryRepo.deleteMany(ctx, appid, keys) }
            }
            val text = if (rs.size == 1) {
                rs.first().second.text
            } else {
                rs.joinToString("；") { (appid, r) ->
                    (bots.firstOrNull { it.appid == appid }?.title ?: appid) + "：" + r.text
                }
            }
            val canUndo = rs.all { it.second.undo }
            val undoAppids = if (canUndo) rs.map { it.first } else emptyList()
            AppToast.show(text, action = if (canUndo) "撤销" else null) {
                scope.launch {
                    val undone = withContext(Dispatchers.IO) {
                        undoAppids.map { MemoryRepo.undo(ctx, it) }
                    }
                    AppToast.show(undone.joinToString("；") { it.text })
                    tick++
                }
            }
            Log.i(TAG, "多选删除：$total 段 / ${groups.size} 个 bot")
            exitSelect()
            tick++
        }
    }

    // 下拉刷新：真去重读 memory.json（BotHost.memoryList），失败也把 refreshing 收回 false
    fun refreshMemory() {
        scope.launch {
            refreshing = true
            try {
                val m = readLocalSessions(ctx, bots)
                sessions = m
                val n = m.values.sumOf { it.size }
                Log.i(TAG, "记忆刷新：$n 段")
                if (!AppToast.hasAction()) AppToast.show("刷新完：$n 段")
            } catch (e: Throwable) {
                AppToast.show("刷新失败：" + (e.message ?: "未知错误"))
                Log.e(TAG, "记忆刷新失败：" + e.message, e)
            } finally {
                refreshing = false
            }
        }
    }

    val allSessions = sessions.values.flatten()
    val enabledBots = bots.count { it.enabled }
    val totalEntries = allSessions.sumOf { it.optInt("count") }
    // 系统返回键：多选态只退出多选、留在记忆页；非多选态不拦，走默认回退
    BackHandler(enabled = selecting) { exitSelect() }

    // 多选条挂在顶栏槽位（PanelScreen 的 topBar，在 LazyColumn 之外）：滚动列表时纹丝不动
    PanelScreen(
        bottomInset = bottomInset,
        refreshing = refreshing,
        onRefresh = if (selecting) null else ({ refreshMemory() }),
        topBar = if (selecting) ({
            PanelSelectBar(
                count = sel.size,
                onSelectAll = { selectAll() },
                onCancel = { exitSelect() },
                onDelete = { if (sel.isNotEmpty()) confirmDel = true },
            )
        }) else null,
    ) {
        item(key = "overview") {
            PrefSection {
                PrefBasicRow(
                    title = "启用 bot",
                    summary = "${enabledBots} 个",
                    icon = Icons.Filled.Smartphone,
                )
                PrefDivider()
                PrefBasicRow(
                    title = "会话",
                    summary = "${allSessions.size} 个",
                    icon = Icons.Filled.Forum,
                )
                PrefDivider()
                PrefBasicRow(
                    title = "条目",
                    summary = "${totalEntries} 条",
                    icon = Icons.Filled.Notes,
                )
            }
        }

        bots.forEach { bot ->
            val chats = sessions[bot.appid].orEmpty()
            val expanded = expandedBot == bot.appid
            // 多选中把每一组都展开：跨 bot 选择时不能有「选了却看不见」的行
            val shown = if (expanded || selecting) chats else chats.take(4)
            item(key = "bot-" + bot.appid) {
                PrefSection {
                    // 卡片头：与 BotCard 同规格（PrefCardContent + 17sp(550) 标题 + 副标题）
                    PrefCardContent(gap = PanelTokens.InfoValueGap) {
                        Text(
                            text = bot.title,
                            fontSize = PanelTokens.EntityTitleSize,
                            fontWeight = FontWeight(550),
                            color = PanelColors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = buildString {
                                append(if (bot.enabled) "已启用" else "未启用")
                                if (bot.persona.isNotBlank()) append(" · ").append(bot.persona)
                                append(" · ${chats.size} 个会话")
                            },
                            fontSize = PanelTokens.EntitySubtitleSize,
                            color = PanelColors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PrefDivider()
                    // 会话行：展开/收起走 animateContentSize()
                    Column(Modifier.animateContentSize()) {
                        if (chats.isEmpty()) {
                            PrefCardContent {
                                Text(
                                    text = "这个 bot 还没有记忆",
                                    fontSize = PanelTokens.EntitySubtitleSize,
                                    color = PanelColors.onSurfaceVariantSummary,
                                )
                            }
                        }
                        shown.forEachIndexed { idx, c ->
                            val key = c.optString("key")
                            val isGroup = key.startsWith("g")
                            val gid = if (isGroup) key.removePrefix("g") else ""
                            val title = chatTitle(c.optString("type"), key, names[bot.appid].orEmpty())
                            val picked = SelectedKey(bot.appid, key)
                            MemorySessionRow(
                                icon = if (isGroup) Icons.Filled.Forum else Icons.Filled.Person,
                                title = title,
                                subtitle = "${c.optInt("count")} 条 · ${c.optString("last")}",
                                isGroup = isGroup,
                                selecting = selecting,
                                checked = picked in sel,
                                onClick = when {
                                    selecting -> ({ toggleSelect(bot.appid, key) })
                                    isGroup -> ({ onOpenGroupPeople(bot.appid, gid, title) })
                                    else -> null
                                },
                                onLongClick = { if (!selecting) enterSelect(bot.appid, key) },
                                onDelete = { deleteKeys(bot.appid, listOf(key)) },
                            )
                            if (idx != shown.lastIndex) {
                                PrefDivider()
                            }
                        }
                    }
                    // 卡片底部分隔的独立动作行（同 BotCard 的 PrefDivider + PrefCardContent + PanelPillRow）
                    PrefDivider()
                    PrefCardContent {
                        PanelPillRow {
                            if (chats.size > 4) {
                                PanelSecondaryButton(
                                    text = if (expanded) "收起" else "看全部 ${chats.size} 个",
                                    onClick = { expandedBot = if (expanded) "" else bot.appid },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            PanelSecondaryButton(
                                text = "详情",
                                onClick = { onOpen(bot.appid) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        if (bots.isEmpty()) {
            item(key = "empty") {
                PrefSection {
                    PrefBasicRow(
                        title = "还没有 bot",
                        summary = "去「Bot」页添加新 Bot ，记忆才可用",
                    )
                }
            }
        }

    }

    // 二次确认：多选删除一定先弹这个；文案写明段数与「8 秒内可撤销」（= 提示条寿命）
    PanelConfirmDialog(
        show = confirmDel,
        title = "删除所选记忆",
        body = "要删 " + sel.size + " 段记忆，8 秒内能撤销",
        confirmLabel = "删除 " + sel.size + " 段",
        onConfirm = {
            confirmDel = false
            deleteSelected()
        },
        onDismiss = { confirmDel = false },
    )
}

/** 记忆详情（二级页）：群 openid / 主人 openid / 全部会话，规则与旧版一致。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoryDetailContent(
    metrics: Metrics,
    appid: String,
    bottomInset: Dp = 0.dp,
    onOpenGroupPeople: (appid: String, gid: String, groupName: String) -> Unit = { _, _, _ -> },
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var chats by remember { mutableStateOf<List<org.json.JSONObject>>(emptyList()) }
    var names by remember { mutableStateOf<Map<String, GroupNames.Entry>>(emptyMap()) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(appid, tick) {
        val list = withContext(Dispatchers.IO) {
            val out = ArrayList<org.json.JSONObject>()
            try {
                val arr = JSONArray(BotHost.memoryList(ctx, appid))
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
            } catch (_: Exception) {
            }
            out
        }
        chats = list
        // 群名：先摊缓存，再给「还没有缓存」的群补一次（一次 ≤ GroupNames.BATCH 个、串行 200ms）
        names = withContext(Dispatchers.IO) { GroupNames.load(ctx, appid) }
        val gids = list.map { it.optString("key") }
            .filter { it.startsWith("g") }.map { it.removePrefix("g") }
        val got = withContext(Dispatchers.IO) { GroupNames.fill(ctx, appid, gids) }
        if (got > 0) names = withContext(Dispatchers.IO) { GroupNames.load(ctx, appid) }
    }

    // 群 openid：记忆键就是 g + group_openid
    val totalCount = chats.sumOf { it.optInt("count") }
    val groups = chats.filter { it.optString("key").startsWith("g") }
    val privates = chats.filter { it.optString("key").startsWith("p") }

    PanelScreen(bottomInset) {
        item(key = "groups") {
            PrefSection {
                PrefCardContent(gap = PanelTokens.InfoValueGap) {
                    Text(
                        text = "群聊 · ${groups.size}",
                        fontSize = PanelTokens.EntityTitleSize,
                        fontWeight = FontWeight(550),
                        color = PanelColors.onSurface,
                    )
                    Text(
                        text = "群名取不到时显示 openid 前 8 位",
                        fontSize = PanelTokens.EntitySubtitleSize,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                }
                PrefDivider()
                PrefCardContent {
                    if (groups.isEmpty()) {
                        Text(
                            text = "还没有记录到群",
                            fontSize = PanelTokens.EntitySubtitleSize,
                            color = PanelColors.onSurfaceVariantSummary,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                            verticalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap),
                        ) {
                            groups.forEach { g ->
                                val gid = g.optString("key").removePrefix("g")
                                val label = GroupNames.label(gid, names[gid]?.name.orEmpty())
                                PanelChip(text = label, onClick = { onOpenGroupPeople(appid, gid, label) })
                            }
                        }
                    }
                }
            }
        }

        item(key = "sessions") {
            PrefSection {
                PrefCardContent(gap = PanelTokens.InfoValueGap) {
                    Text(
                        text = "记忆：$totalCount 条 · ${chats.size} 个会话",
                        fontSize = PanelTokens.EntityTitleSize,
                        fontWeight = FontWeight(550),
                        color = PanelColors.onSurface,
                    )
                    Text(
                        text = "私聊 ${privates.size} 个 · 群 ${groups.size} 个",
                        fontSize = PanelTokens.EntitySubtitleSize,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                }
                PrefDivider()
                chats.forEachIndexed { i, c ->
                    val key = c.optString("key")
                    val isGroup = key.startsWith("g")
                    val gid = if (isGroup) key.removePrefix("g") else ""
                    val title = chatTitle(c.optString("type"), key, names)
                    MemorySessionRow(
                        icon = if (isGroup) Icons.Filled.Forum else Icons.Filled.Person,
                        title = title,
                        subtitle = "${c.optInt("count")} 条 · ${c.optString("last")}",
                        isGroup = isGroup,
                        selecting = false,
                        checked = false,
                        onClick = if (isGroup) ({ onOpenGroupPeople(appid, gid, title) }) else null,
                        onLongClick = null,
                        onDelete = {
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { MemoryRepo.delete(ctx, appid, key) }
                                AppToast.show(r.text, action = if (r.undo) "撤销" else null) {
                                    scope.launch {
                                        val u = withContext(Dispatchers.IO) { MemoryRepo.undo(ctx, appid) }
                                        AppToast.show(u.text)
                                        tick++
                                    }
                                }
                                tick++
                            }
                        },
                    )
                    if (i != chats.lastIndex) {
                        PrefDivider()
                    }
                }
                PrefDivider()
                PrefCardContent {
                    PanelPillRow {
                        PanelSecondaryButton(
                            text = "刷新",
                            onClick = { tick++ },
                            modifier = Modifier.weight(1f),
                        )
                        PanelIconPillButton(
                            text = "清空此bot",
                            icon = PanelIcons.Delete,
                            danger = true,
                            onClick = {
                                scope.launch {
                                    val cleared = withContext(Dispatchers.IO) { MemoryRepo.clear(ctx, appid) }
                                    AppToast.show(cleared.text)
                                    tick++
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 记忆卡片内的会话行：统一走 [PrefTokens.RowPaddingH]（16dp）左右内边距、通栏按压反馈，
 * 保留多选圈 / 图标 / 主副标题 / 行尾删除按钮 / 群会话右侧「群友 ›」入口（私聊不显示）。
 */
@Composable
private fun MemorySessionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isGroup: Boolean,
    selecting: Boolean,
    checked: Boolean,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = PanelTokens.EntityRowMinHeight)
            .modeClickable(onClick, enabled = true, onLongClick = onLongClick)
            .padding(horizontal = PrefTokens.RowPaddingH, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            PanelCheckCircle(
                checked = checked,
                modifier = Modifier.padding(end = PanelTokens.ContentGap),
            )
        }
        Box(
            modifier = Modifier
                .padding(end = PanelTokens.ContentGap)
                .size(PanelTokens.EntityIconSize)
                .clip(RoundedCornerShape(PanelTokens.EntityIconRadius))
                .background(PanelColors.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = PanelColors.onSurface.copy(alpha = 0.9f),
                modifier = Modifier.size(PanelMetrics.RowIconSize),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = PanelTokens.EntityTitleSize,
                fontWeight = FontWeight(550),
                color = PanelColors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = PanelTokens.EntitySubtitleSize,
                color = PanelColors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!selecting) {
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = PanelIcons.Delete,
                    contentDescription = "删除",
                    tint = PanelColors.onSurfaceVariantSummary,
                    modifier = Modifier.size(PanelTokens.ButtonIconSize),
                )
            }
            if (isGroup) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 2.dp),
                ) {
                    Text(
                        text = "群友",
                        fontSize = PanelTokens.SummarySize,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                    Icon(
                        imageVector = PanelIcons.ChevronForward,
                        contentDescription = "群友",
                        tint = PanelColors.onSurfaceVariantSummary,
                        modifier = Modifier.size(PanelMetrics.RowIconSize),
                    )
                }
            }
        }
    }
}


private const val TAG = "LocalTexts"

/**
 * 记忆行主标题：群 → 直接写群名，取不到写「群 + openid 前 8 位」（不再有 g 前缀那串 openid）；
 * 私聊保持「私聊 · p + openid 前 8 位」的旧样子，只是 openid 也压到 8 位。
 */
private fun chatTitle(
    type: String,
    key: String,
    names: Map<String, GroupNames.Entry>,
): String {
    if (key.startsWith("g")) {
        val gid = key.removePrefix("g")
        return GroupNames.label(gid, names[gid]?.name.orEmpty())
    }
    return type + " · " + GroupNames.shortKey(key)
}

/** 每个 bot 一份群名缓存（<botdir>/group_names.json）。 */
private fun loadNames(
    ctx: Context,
    bots: List<LocalBot>,
): Map<String, Map<String, GroupNames.Entry>> =
    bots.associate { it.appid to GroupNames.load(ctx, it.appid) }

/**
 * 给「还没有缓存」的群补名字：限流全在 [GroupNames.fill] 里（一次最多 5 个、串行、间隔 200ms），
 * 查不到就静默 —— 页面上永远是「群名 or 群 + openid 前 8 位」，不会被一个名字卡住。
 */
private suspend fun fillNames(
    ctx: Context,
    bots: List<LocalBot>,
    sessions: Map<String, List<org.json.JSONObject>>,
): Int {
    var got = 0
    bots.forEach { b ->
        val gids = sessions[b.appid].orEmpty()
            .map { it.optString("key") }
            .filter { it.startsWith("g") }
            .map { it.removePrefix("g") }
        if (gids.isEmpty()) return@forEach
        got += GroupNames.fill(ctx, b.appid, gids)
    }
    return got
}

/** 重读每个 bot 的会话列表（BotHost.memoryList）：首帧和下拉刷新共用同一份读取逻辑。 */
private suspend fun readLocalSessions(
    ctx: Context,
    bots: List<LocalBot>,
): Map<String, List<org.json.JSONObject>> = withContext(Dispatchers.IO) {
    val out = HashMap<String, List<org.json.JSONObject>>()
    bots.forEach { b ->
        val list = ArrayList<org.json.JSONObject>()
        try {
            val arr = JSONArray(BotHost.memoryList(ctx, b.appid))
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
        } catch (_: Exception) {
        }
        out[b.appid] = list
    }
    out
}

