package com.wjljh.andbna.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * 群管理规则：<botdir>/group_admin/<group_openid>.json。
 *
 * 契约（Python 侧按这些键名读，改格式要两边一起改）：
 * {{"enabled":false,"mode":"keyword+model",
 *  "keywords":["卖挂","开挂","外挂","挂机脚本","辅助脚本"],
 *  "steps":[{{"n":1,"mute_min":10}},{{"n":2,"mute_min":60}}],
 *  "kick_at":0,"warn_enabled":true,"recall_enabled":true,
 *  "bot_kick_enabled":false,"announces":false,"announce_welcome_remind":false,
 *  "welcome":{{"enabled":false,"at":true,"text":""}}}}
 *
 * 三条约定：
 *  · mode 只有三个值：keyword / keyword+model / model，未知值按推荐的 keyword+model 处理；
 *  · 文件不存在 = 这个群还没配置（列表里显示「未配置」），读出来是带默认词库与两级阶梯的规则；
 *  · 文件存在时**缺项按默认补**，但空的 keywords / steps 数组算「用户真的删空了」，不补回默认。
 *
 * 进群欢迎（welcome）由 bot 详情页「问候 › 进群欢迎」写在 <botdir>/group_admin/_default.json，
 * 本群文件里没有 welcome 就沿用那份默认 —— 所以下面 [load] 会拿 [_default] 兜底。
 *
 * 统计（[stats]）读共享计数文件 <botdir>/group_admin/_stats.json：
 *   {{"<gid>":{{"users":3,"hits":7}}}}（读不到就返回 null，页面显示「—」）。
 */
object GroupAdmin {

    /** 规则目录名（与 Python 侧一致，别改）。 */
    const val DIR = "group_admin"

    /** bot 级欢迎语默认值（本群文件没有 welcome 时用它）。 */
    const val DEFAULT_FILE = "_default.json"

    /** 共享计数文件（运行侧写，这里只读）。 */
    const val STATS_FILE = "_stats.json"

    /** 跨 bot 共享违规目录与文件名（与 Python _GM_SHARED 一致）。 */
    const val SHARED_DIR = "group_admin_shared"
    const val VIOLATIONS_FILE = "violations.json"

    /** 默认词库：契约里那一组。 */
    val DEFAULT_KEYWORDS = listOf("卖挂", "开挂", "外挂", "挂机脚本", "辅助脚本")

    /** 默认阶梯：第 1 次禁言 10 分钟、第 2 次禁言 60 分钟。 */
    val DEFAULT_STEPS = listOf(Step(n = 1, muteMin = 10), Step(n = 2, muteMin = 60))

    /** 停用踢出（不踢出）。 */
    const val KICK_DISABLED = 0

    const val MODE_KEYWORD = "keyword"
    const val MODE_KEYWORD_MODEL = "keyword+model"
    const val MODE_MODEL = "model"

    /** 三级阶梯：第 [n] 次违规 → 禁言 [muteMin] 分钟。 */
    data class Step(val n: Int = 1, val muteMin: Int = 10)

    /** 进群欢迎：开关 + 是否 @ 新成员 + 欢迎语文本。 */
    data class Welcome(val enabled: Boolean = false, val at: Boolean = true, val text: String = "")

    /** 一个群的完整规则（缺省值 = 契约里的默认值）。 */
    data class Rule(
        val enabled: Boolean = false,
        val mode: String = MODE_KEYWORD_MODEL,
        val keywords: List<String> = DEFAULT_KEYWORDS,
        val steps: List<Step> = DEFAULT_STEPS,
        val kickAt: Int = KICK_DISABLED,
        val warnEnabled: Boolean = true,
        val recallEnabled: Boolean = true,
        /** bot 自主踢人：默认关。禁言不受它控制（常开）。 */
        val botKickEnabled: Boolean = false,
        /** 允许 bot 看群公告：默认关（与 Python 侧同一个键 announces）。 */
        val announces: Boolean = false,
        /** 新人入群提醒看群公告：默认关（与 Python 侧同一个键 announce_welcome_remind；旧规则缺此键时继承 announces）。 */
        val announceWelcomeRemind: Boolean = false,
        val welcome: Welcome = Welcome(),
    )

    /** 共享计数文件里本群的那一行。 */
    data class Stats(val users: Int = 0, val hits: Int = 0)

    fun dir(ctx: Context, appid: String): File =
        File(BotHost.dataDir(ctx), appid.trim()).resolve(DIR)

    fun file(ctx: Context, appid: String, gid: String): File =
        File(dir(ctx, appid), gid.trim() + ".json")

    fun has(ctx: Context, appid: String, gid: String): Boolean =
        gid.trim().isNotBlank() && file(ctx, appid, gid).isFile

    private val GID_RE = Regex("[0-9a-fA-F]{8}|[0-9a-fA-F]{16,64}")

    /** 只列出完整或旧版 8 位群 ID 的规则文件，排除默认配置、统计和违规计数。 */
    fun configured(ctx: Context, appid: String): List<String> {
        val fs = runCatching { dir(ctx, appid).listFiles() }.getOrNull().orEmpty()
        return fs.filter { it.isFile && it.name.endsWith(".json") && !it.name.endsWith(".$VIOLATIONS_FILE") }
            .map { it.name.removeSuffix(".json") }
            .filter { GID_RE.matches(it) }
            .sorted()
    }

    /** 读一个群的规则；没有文件 / 坏 JSON → 契约默认值（welcome 走 bot 级默认）。 */
    fun load(ctx: Context, appid: String, gid: String): Rule {
        val base = Rule(
            welcome = defaultWelcome(ctx, appid),
            announces = defaultAnnounces(ctx, appid),
            announceWelcomeRemind = defaultAnnounceWelcomeRemind(ctx, appid),
        )
        val f = file(ctx, appid, gid)
        if (!f.isFile) return base
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return base
        val announcesVal = if (o.isNull("announces")) base.announces
        else o.optBoolean("announces", base.announces)
        // 旧数据兼容：旧规则文件只有 announces，没有 announce_welcome_remind 时继承本群 announces，
        // 避免老用户升级后开关行为突变。
        val announceRemindVal = when {
            !o.isNull("announce_welcome_remind") -> o.optBoolean("announce_welcome_remind", base.announceWelcomeRemind)
            !o.isNull("announces") -> announcesVal
            else -> base.announceWelcomeRemind
        }
        return Rule(
            enabled = if (o.isNull("enabled")) base.enabled else o.optBoolean("enabled", base.enabled),
            mode = normMode(if (o.isNull("mode")) base.mode else o.optString("mode", base.mode)),
            keywords = if (o.isNull("keywords")) base.keywords else keywords(o.optJSONArray("keywords")),
            steps = if (o.isNull("steps")) base.steps else steps(o.optJSONArray("steps")),
            kickAt = if (o.isNull("kick_at")) base.kickAt
            else o.optInt("kick_at", base.kickAt).coerceIn(0, 99),
            warnEnabled = if (o.isNull("warn_enabled")) base.warnEnabled
            else o.optBoolean("warn_enabled", base.warnEnabled),
            recallEnabled = if (o.isNull("recall_enabled")) base.recallEnabled
            else o.optBoolean("recall_enabled", base.recallEnabled),
            botKickEnabled = if (o.isNull("bot_kick_enabled")) base.botKickEnabled
            else o.optBoolean("bot_kick_enabled", base.botKickEnabled),
            announces = announcesVal,
            announceWelcomeRemind = announceRemindVal,
            // 本群文件里没有 welcome 就用 bot 级默认（「问候 › 进群欢迎」写的那份）
            welcome = if (o.isNull("welcome")) base.welcome
            else welcome(o.optJSONObject("welcome"), base.welcome),
        )
    }

    /**
     * 写一个群的规则：[.tmp] → rename 原子替换（进程被杀不会留下半截 JSON）。
     * 返回 null = 成功，否则是给人看的原因（页面直接提示）。
     */
    fun save(ctx: Context, appid: String, gid: String, rule: Rule): String? {
        val key = gid.trim()
        if (key.isBlank()) return "没有群 openid，写不了"
        if (rule.keywords.isEmpty() && rule.mode != MODE_MODEL) {
            return "关键词判定至少要有一个词：补一个，或者把判定方式改成「只用模型」"
        }
        val o = JSONObject()
            .put("enabled", rule.enabled)
            .put("mode", normMode(rule.mode))
            .put("keywords", JSONArray(clampKeywords(rule.keywords)))
            .put("steps", stepsJson(rule.steps))
            .put("kick_at", rule.kickAt.coerceIn(0, 99))
            .put("warn_enabled", rule.warnEnabled)
            .put("recall_enabled", rule.recallEnabled)
            .put("bot_kick_enabled", rule.botKickEnabled)
            .put("announces", rule.announces)
            .put("announce_welcome_remind", rule.announceWelcomeRemind)
            .put("welcome", welcomeJson(rule.welcome))
        return if (AtomicFile.write(file(ctx, appid, key), o.toString(2))) null
        else "写入 " + DIR + "/" + key + ".json 失败"
    }

    /** _default.json 里的 announces：群文件没写这个键时的兜底（与 Python _gm_conf_of 一致）。 */
    fun defaultAnnounces(ctx: Context, appid: String): Boolean {
        val f = File(dir(ctx, appid), DEFAULT_FILE)
        if (!f.isFile) return false
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return false
        return o.optBoolean("announces", false)
    }

    /** _default.json 里的 announce_welcome_remind：缺此键时回落到 _default.json 的 announces。 */
    fun defaultAnnounceWelcomeRemind(ctx: Context, appid: String): Boolean {
        val f = File(dir(ctx, appid), DEFAULT_FILE)
        if (!f.isFile) return false
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return false
        if (!o.isNull("announce_welcome_remind")) {
            return o.optBoolean("announce_welcome_remind", false)
        }
        return o.optBoolean("announces", false)
    }

    fun defaultWelcome(ctx: Context, appid: String): Welcome {
        val f = File(dir(ctx, appid), DEFAULT_FILE)
        if (!f.isFile) return Welcome()
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return Welcome()
        return welcome(o.optJSONObject("welcome"), Welcome())
    }

    /**
     * 写 bot 级进群欢迎：先落 [_default]，再把**已经存在**的每个群规则文件的 welcome 同步一份。
     *
     * 两处都要写的原因：新群还没有规则文件，靠 [_default] 兜底；已经配过的群文件里有自己的
     * welcome 键，不同步的话在详情页改完对它们不生效 —— 而这一页本来就是「一改全群生效」。
     */
    fun saveWelcome(ctx: Context, appid: String, w: Welcome): String? {
        val defaults = File(dir(ctx, appid), DEFAULT_FILE)
        val body = if (defaults.exists()) {
            runCatching {
                val input = JSONTokener(defaults.readText(Charsets.UTF_8))
                val obj = input.nextValue() as JSONObject
                require(input.nextClean() == '\u0000')
                obj
            }.getOrNull() ?: return "无法读取或解析 $DIR/$DEFAULT_FILE，未更新进群欢迎"
        } else JSONObject()
        body.put("welcome", welcomeJson(w, body.optJSONObject("welcome")))
        if (!AtomicFile.write(defaults, body.toString(2))) {
            return "写入 " + DIR + "/" + DEFAULT_FILE + " 失败"
        }
        configured(ctx, appid).forEach { gid ->
            val f = file(ctx, appid, gid)
            val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return@forEach
            o.put("welcome", welcomeJson(w, o.optJSONObject("welcome")))
            AtomicFile.write(f, o.toString(2))
        }
        return null
    }

    /** 本群统计（共享计数文件里的那一行）；读不到 / 没有这一行 → null（页面显示「—」）。 */
    fun stats(ctx: Context, appid: String, gid: String): Stats? {
        val f = File(dir(ctx, appid), STATS_FILE)
        if (!f.isFile) return null
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val row = o.optJSONObject(gid.trim()) ?: return null
        val users = row.optInt("users", row.optInt("violators", 0))
        val hits = row.optInt("hits", row.optInt("count", 0))
        return Stats(users.coerceAtLeast(0), hits.coerceAtLeast(0))
    }

    private val AT_TAG_RE = Regex("<@!?[^>]*>")
    private val WS_RE = Regex("\\s+")
    private val UNDERSCORE_RE = Regex("_+")
    private const val ZW_CHARS = "\u200b\u200c\u200d\ufeff\u2060"

    /** 群名转共享目录名（与 Python _gm_slug 同口径）。 */
    fun groupSlug(name: String): String {
        var s = Normalizer.normalize(name, Normalizer.Form.NFKC)
        s = AT_TAG_RE.replace(s, "")
        s = WS_RE.replace(s, "").lowercase(Locale.ROOT)
        for (ch in ZW_CHARS) s = s.replace(ch.toString(), "")
        val sb = StringBuilder(s.length)
        for (ch in s) {
            sb.append(if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_')
        }
        return UNDERSCORE_RE.replace(sb.toString(), "_").trim('_').take(60)
    }

    private val resetLock = Any()

    /** 从 <botdir>/known_chats.json 回退查群名（与 Python _group_name_fast 保持同一兜底链）。 */
    private fun groupNameFromKnownChats(ctx: Context, appid: String, gid: String): String {
        val f = File(File(BotHost.dataDir(ctx), appid.trim()), "known_chats.json")
        if (!f.isFile) return ""
        val o = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return ""
        val arr = o.optJSONArray("chats") ?: return ""
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.optString("openid", "").trim() == gid) {
                val nm = c.optString("name", "").trim()
                if (nm.isNotBlank()) return nm
            }
        }
        return ""
    }

    /**
     * 清零本群两处违规计数（及 Python 内存兜底表 _gm_mem）：
     *  · files/localbot/group_admin_shared/<群名>/violations.json（及本 bot 独立退化文件）
     *  · files/localbot/<appid>/group_admin/_stats.json → <gid>.{users:0, hits:0}
     * 运行期经 BotHost.withGroupAdminResetLock 持 Python `_gm_lock` 执行并同步查 `_gm_names`，
     * 消除跨语言并发写与未落盘群名导致的漏清表。返回 null = 成功，否则是给人看的原因。
     */
    fun resetViolations(ctx: Context, appid: String, gid: String, groupName: String = ""): String? {
        val key = gid.trim()
        if (key.isBlank()) return "没有群 openid，重置不了"
        return synchronized(resetLock) {
            BotHost.withGroupAdminResetLock(ctx, appid, key, groupName) { resolvedFromPy ->
                val resolvedName = resolvedFromPy.trim()
                    .ifBlank { GroupNames.load(ctx, appid)[key]?.name.orEmpty().trim() }
                    .ifBlank { groupNameFromKnownChats(ctx, appid, key) }
                val emptyViolations = JSONObject().put("users", JSONObject()).toString(2)
                val targets = LinkedHashSet<File>()
                if (resolvedName.isNotBlank()) {
                    val sharedRoot = File(BotHost.dataDir(ctx), SHARED_DIR)
                    val slug = groupSlug(resolvedName)
                    if (slug.isNotBlank()) {
                        targets.add(File(File(sharedRoot, slug), VIOLATIONS_FILE))
                    }
                    if (resolvedName != slug && !resolvedName.contains('/') && !resolvedName.contains('\\') &&
                        resolvedName != "." && resolvedName != ".."
                    ) {
                        val rawFile = File(File(sharedRoot, resolvedName), VIOLATIONS_FILE)
                        if (rawFile.isFile) targets.add(rawFile)
                    }
                }
                val localFile = File(dir(ctx, appid), key.take(64).ifBlank { "nogid" } + "." + VIOLATIONS_FILE)
                if (localFile.isFile) targets.add(localFile)
                for (vf in targets) {
                    if (vf.isFile && !AtomicFile.write(vf, emptyViolations)) {
                        return@withGroupAdminResetLock "重置失败：写盘没成功"
                    }
                }
                val statsFile = File(dir(ctx, appid), STATS_FILE)
                val statsObj = if (statsFile.isFile) {
                    runCatching { JSONObject(statsFile.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
                } else {
                    JSONObject()
                }
                statsObj.put(key, JSONObject().put("users", 0).put("hits", 0))
                if (AtomicFile.write(statsFile, statsObj.toString(2))) null
                else "重置失败：写盘没成功"
            }
        }
    }

    /** 判定方式归一：只认契约里的三个值，其余（含空串）按推荐的 keyword+model。 */
    fun normMode(raw: String): String = when (raw.trim()) {
        MODE_KEYWORD -> MODE_KEYWORD
        MODE_MODEL -> MODE_MODEL
        else -> MODE_KEYWORD_MODEL
    }

    /** 词条清洗：去首尾空白、去空串、去重（保持顺序）。 */
    fun clampKeywords(list: List<String>): List<String> =
        list.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 阶梯清洗：按 n 升序、n 去重、禁言分钟 1..43200（30 天）。 */
    fun clampSteps(list: List<Step>): List<Step> {
        val seen = LinkedHashMap<Int, Step>()
        list.forEach { s ->
            val n = s.n.coerceIn(1, 99)
            if (!seen.containsKey(n)) {
                seen[n] = Step(n, s.muteMin.coerceIn(1, 43200))
            }
        }
        return seen.values.sortedBy { it.n }
    }

    private fun keywords(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    private fun steps(arr: JSONArray?): List<Step> {
        if (arr == null) return emptyList()
        val out = ArrayList<Step>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Step(
                    n = o.optInt("n", i + 1).coerceIn(1, 99),
                    muteMin = o.optInt("mute_min", 10).coerceIn(1, 43200),
                )
            )
        }
        return clampSteps(out)
    }

    private fun stepsJson(list: List<Step>): JSONArray {
        val arr = JSONArray()
        clampSteps(list).forEach { s -> arr.put(JSONObject().put("n", s.n).put("mute_min", s.muteMin)) }
        return arr
    }

    private fun welcome(o: JSONObject?, fallback: Welcome): Welcome {
        if (o == null) return fallback
        return Welcome(
            enabled = if (o.isNull("enabled")) fallback.enabled else o.optBoolean("enabled", fallback.enabled),
            at = if (o.isNull("at")) fallback.at else o.optBoolean("at", fallback.at),
            text = if (o.isNull("text")) fallback.text else o.optString("text", fallback.text).trim(),
        )
    }

    private fun welcomeJson(w: Welcome, existing: JSONObject? = null): JSONObject = (existing ?: JSONObject())
        .put("enabled", w.enabled)
        .put("at", w.at)
        .put("text", w.text.trim())

}
