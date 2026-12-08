package com.wjljh.andbna.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.GroupNames
import com.wjljh.andbna.local.GroupPeople
import com.wjljh.andbna.ui.component.AppToast
import com.wjljh.andbna.ui.component.PanelEmptyState
import com.wjljh.andbna.ui.component.PanelMetrics
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.PrefArrowRow
import com.wjljh.andbna.ui.component.PrefCardContent
import com.wjljh.andbna.ui.component.PrefDivider
import com.wjljh.andbna.ui.component.PrefFooterHint
import com.wjljh.andbna.ui.component.PrefSection
import com.wjljh.andbna.ui.component.SecondaryPrefScaffold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 记忆页 → 群会话进入的「群友」二级页：
 *  · 顶栏：标题「群友」+ 副标题写群名（走 [SecondaryPrefScaffold]）；
 *  · 顶部：纯前端搜索框（按昵称 / 称呼即时过滤，不发网络请求）；
 *  · 列表：只读 <botdir>/group_members/<gid>.json 并合并 <botdir>/aliases/<gid>.json；
 *  · 点行弹出「设置称呼」弹窗，保存写 aliases 文件（留空 = 删掉该键），列表即时刷新并弹提示。
 */
@Composable
fun GroupPeopleScreen(
    metrics: Metrics,
    appid: String,
    gid: String,
    groupName: String,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var people by remember(appid, gid) { mutableStateOf<List<GroupPeople.Person>>(emptyList()) }
    var loaded by remember(appid, gid) { mutableStateOf(false) }
    var tick by remember(appid, gid) { mutableIntStateOf(0) }
    var resolvedName by remember(appid, gid, groupName) {
        mutableStateOf(GroupNames.label(gid, groupName))
    }
    var query by remember(appid, gid) { mutableStateOf("") }

    // 弹窗状态：拆成 editing + showDialog，关闭动画期间保留内容不闪烁
    var editing by remember { mutableStateOf<GroupPeople.Person?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }

    LaunchedEffect(appid, gid, tick) {
        val (list, cachedName) = withContext(Dispatchers.IO) {
            val members = GroupPeople.load(ctx, appid, gid)
            val fallbackName = if (groupName.isBlank()) {
                GroupNames.load(ctx, appid)[gid]?.name.orEmpty()
            } else {
                groupName
            }
            members to GroupNames.label(gid, fallbackName)
        }
        people = list
        if (cachedName.isNotBlank()) resolvedName = cachedName
        loaded = true
    }

    val filtered = remember(people, query) { GroupPeople.filter(people, query) }

    fun saveAlias(person: GroupPeople.Person, raw: String) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                GroupPeople.setAlias(ctx, appid, gid, person.openid, raw)
            }
            if (err != null) {
                AppToast.show(err)
            } else {
                val clean = raw.trim()
                // 先更新内存状态实现零延迟刷新，再 tick++ 从磁盘校验
                people = people.map { p ->
                    if (p.openid.equals(person.openid, ignoreCase = true)) p.copy(alias = clean) else p
                }
                showDialog = false
                tick++
                AppToast.show("已保存称呼")
            }
        }
    }

    SecondaryPrefScaffold(
        metrics = metrics,
        title = "群友",
        subtitle = resolvedName,
        onBack = onBack,
    ) {
        // 顶部搜索框：纯前端按昵称 / 称呼即时过滤
        PrefSection {
            PrefCardContent {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = if (query.isEmpty()) "搜索昵称或称呼" else "",
                    singleLine = true,
                    maxLines = 1,
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清除搜索",
                                    tint = PanelColors.onSurfaceVariantSummary,
                                )
                            }
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = PanelColors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(end = 12.dp),
                            )
                        }
                    },
                    textStyle = TextStyle(fontSize = PanelTokens.ButtonTextSize),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        when {
            loaded && people.isEmpty() -> {
                PrefSection {
                    PrefCardContent {
                        PanelEmptyState(
                            icon = Icons.Filled.Person,
                            title = "",
                            body = "此群还没记录到任何群友，检查一下权限或者让群友在群里说句话试试？",
                        )
                    }
                }
            }
            loaded && filtered.isEmpty() -> {
                PrefSection {
                    PrefCardContent {
                        PanelEmptyState(
                            icon = Icons.Rounded.Search,
                            title = "没有匹配的群友",
                            body = "试试换个昵称或称呼关键词",
                        )
                    }
                }
            }
            filtered.isNotEmpty() -> {
                val sectionTitle = if (query.trim().isEmpty()) {
                    "群友 · " + people.size
                } else {
                    "搜索结果 · " + filtered.size + " / " + people.size
                }
                PrefSection(title = sectionTitle) {
                    filtered.forEachIndexed { idx, person ->
                        val rowTitle = buildString {
                            append(person.displayNick)
                            if (person.roleLabel.isNotEmpty()) {
                                append(" · ").append(person.roleLabel)
                            }
                        }
                        val rowSummary = when {
                            person.alias.isNotBlank() -> "称呼：" + person.alias
                            person.shownIsDefault -> "称呼：" + person.shown + "（默认）"
                            else -> "称呼：" + person.displayNick + "（群名片）"
                        }
                        PrefArrowRow(
                            title = rowTitle,
                            summary = rowSummary,
                            icon = Icons.Filled.Person,
                            endActions = {
                                Text(
                                    text = person.alias.ifBlank {
                                        if (person.shownIsDefault) "默认" else "群名片"
                                    },
                                    fontSize = 13.sp,
                                    color = if (person.alias.isNotBlank() || person.shownIsDefault)
                                        PanelColors.primary
                                    else PanelColors.onSurfaceVariantActions,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 120.dp),
                                )
                            },
                            onClick = {
                                editing = person
                                draft = person.alias
                                showDialog = true
                            },
                        )
                        if (idx < filtered.lastIndex) PrefDivider()
                    }
                }
            }
        }

        PrefFooterHint("点击群友可修改此 bot 对他的称呼")
    }

    val target = editing
    WindowDialog(
        show = showDialog && target != null,
        title = "设置称呼",
        onDismissRequest = { showDialog = false },
        motion = DialogMotion.Glass,
        content = {
            if (target != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(PanelTokens.RowSpacing),
                ) {
                    Text(
                        text = buildString {
                            append("群名片：").append(target.displayNick)
                            if (target.roleLabel.isNotEmpty()) append(" · ").append(target.roleLabel)
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = PanelColors.onSurfaceVariantSummary,
                    )
                    TextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = if (draft.isEmpty()) "留空表示按bot记忆称呼" else "",
                        singleLine = true,
                        maxLines = 1,
                        textStyle = TextStyle(fontSize = PanelTokens.ButtonTextSize),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PanelMetrics.ButtonGap),
                    ) {
                        TextButton(
                            text = "取消",
                            onClick = { showDialog = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存",
                            onClick = { saveAlias(target, draft) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
        },
    )
}
