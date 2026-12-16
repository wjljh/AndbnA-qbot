package com.wjljh.andbna.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 群友与称呼存储：
 *  · 群友表（只读）：<botdir>/group_members/<gid>.json = {"OID大写": [openid, 昵称, 身份]}
 *  · 称呼表（读写）：<botdir>/aliases/<gid>.json = {"OID大写": "称呼"}
 *
 * 与 Python 侧契约完全一致（见 bot_runner.py 的 _gm_members_path / _gm_alias_path）：
 *  · 只读 group_members，绝不改写群友表；
 *  · aliases 键一律用 openid 大写，值直接是称呼字符串；
 *  · 留空保存 = 删除该键（恢复按群名片称呼），写盘走 [AtomicFile.write]。
 */
object GroupPeople {

    const val MEMBERS_DIR = "group_members"
    const val ALIASES_DIR = "aliases"

    data class Person(
        val openid: String,
        val nick: String,
        val role: String,
        val alias: String,
        val masterName: String = "",
        val othersName: String = "",
        val isMaster: Boolean = false,
    ) {
        /** bot 实际会怎么叫他：个人称呼 > 主人/其他人默认称呼 > 群名片。 */
        val shown: String
            get() = alias.ifBlank {
                (if (isMaster) masterName else othersName).ifBlank { displayNick }
            }

        /** 上面那个 shown 是不是主人/其他人那栏的默认词。 */
        val shownIsDefault: Boolean
            get() = alias.isBlank() && (if (isMaster) masterName else othersName).isNotBlank()

        /** 群主 / 管理员显示身份标签；普通成员或未知身份返回空串。 */
        val roleLabel: String
            get() = when (role.lowercase(Locale.ROOT)) {
                "owner" -> "群主"
                "admin" -> "管理员"
                else -> ""
            }

        /** 群名片为空时用 openid 前 8 位兜底。 */
        val displayNick: String
            get() = nick.ifBlank { openid.take(8) }
    }

    fun membersFile(ctx: Context, appid: String, gid: String): File =
        File(File(BotHost.dataDir(ctx), appid.trim()), MEMBERS_DIR).resolve(gid.trim() + ".json")

    fun aliasesFile(ctx: Context, appid: String, gid: String): File =
        File(File(BotHost.dataDir(ctx), appid.trim()), ALIASES_DIR).resolve(gid.trim() + ".json")

    /** 只读群友列表并合并当前称呼；群主 → 管理员 → 普通成员，同身份按显示名排序。 */
    fun load(ctx: Context, appid: String, gid: String): List<Person> {
        val g = gid.trim()
        if (appid.trim().isEmpty() || g.isEmpty()) return emptyList()
        val f = membersFile(ctx, appid, g)
        if (!f.isFile) return emptyList()
        val obj = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return emptyList()
        val aliases = loadAliases(ctx, appid, g)
        val owner = ownerOpenid(ctx, appid, g)
        val (masterName, othersName) = botAliases(ctx, appid)
        val seen = LinkedHashMap<String, Person>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            val v = obj.opt(rawKey)
            val parsed = parseMember(rawKey, v) ?: continue
            val upper = parsed.openid.uppercase(Locale.ROOT)
            seen[upper] = parsed.copy(
                alias = aliases[upper].orEmpty(),
                masterName = masterName,
                othersName = othersName,
                isMaster = owner.isNotEmpty() && upper == owner,
            )
        }
        return seen.values.sortedWith(
            compareBy<Person>({ roleRank(it.role) }, { it.displayNick.lowercase(Locale.ROOT) }, { it.openid })
        )
    }

    /** org.json 的 optString 会把 JSONObject.NULL 读成字面量 "null"，统一在此拦截。 */
    internal fun optCleanString(o: JSONObject, key: String): String {
        if (o.isNull(key)) return ""
        val v = o.optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    /** 主人 openid：群级 groups/<gid>.json 的 owner_member_openid 优先，否则 owner.json 的 user_openid。 */
    fun ownerOpenid(ctx: Context, appid: String, gid: String): String {
        val dir = File(BotHost.dataDir(ctx), appid.trim())
        val g = gid.trim()
        if (g.isEmpty()) return ""
        for (name in listOf(g, g.take(8))) {
            if (name.isEmpty()) continue
            val f = File(File(dir, "groups"), name + ".json")
            if (!f.isFile) continue
            val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            val v = optCleanString(o, "owner_member_openid")
            if (v.isNotEmpty()) return v.uppercase(Locale.ROOT)
        }
        val f = File(dir, "owner.json")
        if (!f.isFile) return ""
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return ""
        return optCleanString(o, "user_openid").uppercase(Locale.ROOT)
    }

    /** bot 编辑页那两栏：phrases.json 的 aliases.master / aliases.others（没配 → 空串）。 */
    fun botAliases(ctx: Context, appid: String): Pair<String, String> {
        val f = File(File(BotHost.dataDir(ctx), appid.trim()), "phrases.json")
        if (!f.isFile) return "" to ""
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return "" to ""
        val a = o.optJSONObject("aliases") ?: return "" to ""
        return a.optString("master", "").trim() to a.optString("others", "").trim()
    }

    /** 读当前群的称呼表：键一律归一成 openid 大写，空值忽略。 */
    fun loadAliases(ctx: Context, appid: String, gid: String): Map<String, String> {
        val g = gid.trim()
        if (appid.trim().isEmpty() || g.isEmpty()) return emptyMap()
        val f = aliasesFile(ctx, appid, g)
        if (!f.isFile) return emptyMap()
        val obj = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val upper = k.trim().uppercase(Locale.ROOT)
            if (upper.isEmpty()) continue
            val alias = obj.optString(k, "").trim()
            if (alias.isNotEmpty()) out[upper] = alias
        }
        return out
    }

    /**
     * 写单个群友的称呼：
     *  · [rawAlias] trim 后非空 → 写入 `{"OID大写": "称呼"}`；
     *  · [rawAlias] trim 后为空 → 删掉该键（恢复按群名片称呼）。
     * 返回 null = 成功，否则返回可展示的失败原因。
     */
    fun setAlias(
        ctx: Context,
        appid: String,
        gid: String,
        openid: String,
        rawAlias: String,
    ): String? {
        val a = appid.trim()
        val g = gid.trim()
        val key = openid.trim().uppercase(Locale.ROOT)
        if (a.isEmpty() || g.isEmpty() || key.isEmpty()) return "缺少群或成员信息，保存失败"
        val f = aliasesFile(ctx, a, g)
        val obj = if (f.isFile) {
            runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        } else {
            JSONObject()
        }
        // 清理大小写不一致的旧键，确保键始终是 openid 大写且不重复
        val toRemove = ArrayList<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.trim().equals(key, ignoreCase = true)) toRemove.add(k)
        }
        toRemove.forEach { obj.remove(it) }

        val clean = rawAlias.trim()
        if (clean.isNotEmpty()) {
            obj.put(key, clean)
        }
        return if (AtomicFile.write(f, obj.toString(2))) null
        else "写入 " + ALIASES_DIR + "/" + g + ".json 失败"
    }

    /** 纯前端过滤：按昵称或称呼包含匹配（忽略大小写）。 */
    fun filter(people: List<Person>, query: String): List<Person> {
        val q = query.trim()
        if (q.isEmpty()) return people
        return people.filter { p ->
            p.nick.contains(q, ignoreCase = true) ||
                p.alias.contains(q, ignoreCase = true)
        }
    }

    private fun parseMember(rawKey: String, value: Any?): Person? {
        return when (value) {
            is JSONArray -> {
                if (value.length() < 2) return null
                val oid = value.optString(0, "").trim().ifBlank { rawKey.trim() }
                if (oid.isEmpty()) return null
                val nick = value.optString(1, "").trim()
                val role = if (value.length() > 2) value.optString(2, "").trim().lowercase(Locale.ROOT) else ""
                Person(openid = oid, nick = nick, role = role, alias = "")
            }
            is String -> {
                val oid = rawKey.trim()
                val nick = value.trim()
                if (oid.isEmpty() || nick.isEmpty()) return null
                Person(openid = oid, nick = nick, role = "", alias = "")
            }
            else -> null
        }
    }

    private fun roleRank(role: String): Int = when (role.lowercase(Locale.ROOT)) {
        "owner" -> 0
        "admin" -> 1
        else -> 2
    }
}
