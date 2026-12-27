package com.wjljh.andbna.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 每个 bot 独立的称呼 / 问候语存储（运行期由 Python 侧现读）：
 *
 *  · <botdir>/phrases.json    {"aliases": {"master": "怎么叫主人", "others": "怎么叫其他人"}}
 *  · <botdir>/greetings.json  {"preset": true|false, "enabled": true|false, "targets": {...},
 *                              "slots": [{"name": "早上", "at": "08:00", "window_min": 30,
 *                                         "disabled": false, "lines": ["…"]}]}
 *
 * 读取一律容错：文件缺失 / 解析失败 → 当空，不抛给页面。
 * 写入走 AtomicFile 原子替换，避免进程被杀时留下半截 JSON。
 */
object WordsStore {

    const val PHRASES = "phrases.json"
    const val GREETINGS = "greetings.json"

    private fun trimAll(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    // ── 每个 bot 一份（运行期在 Python 侧）────────────────────────────────
    // 内置人格的时段内容由 bot_runner._PRESET_GREETINGS 定死（页面只读文案），
    // 但「什么时候发 / 关不关」由文件说了算：disabled=true 的时段留着不调度。

    /** 一个问候时段：at 起 window_min 分钟内随机一刻发一条，内容只从本时段 lines 里抽。 */
    class Slot(
        val name: String = "",
        val at: String = "08:00",
        val windowMin: Int = 30,
        val lines: List<String> = emptyList(),
        /** true = 页面上关掉了这个时段：还留在文件里（随时能开回来），但运行时不发。 */
        val disabled: Boolean = false,
    )

    class BotWords(
        val master: String = "",
        val others: String = "",
        val preset: Boolean = false,
        val enabled: Boolean = true,
        val ownerTarget: Boolean = true,
        val groupsTarget: Boolean = true,
        val slots: List<Slot> = emptyList(),
    )

    fun botDir(ctx: Context, appid: String): File =
        File(File(ctx.filesDir, "localbot"), appid.trim())

    fun botFile(ctx: Context, appid: String, name: String): File = File(botDir(ctx, appid), name)

    /** 读本 bot 的称呼与问候；文件缺失 / 结构不对一律当空（不抛给页面）。 */
    fun loadBot(ctx: Context, appid: String): BotWords {
        val aliases = try {
            JSONObject(botFile(ctx, appid, PHRASES).readText()).optJSONObject("aliases")
        } catch (e: Exception) {
            null
        }
        val slots = ArrayList<Slot>()
        var preset = false
        var enabled = true
        var ownerTarget = true
        var groupsTarget = true
        try {
            val o = JSONObject(botFile(ctx, appid, GREETINGS).readText())
            preset = o.optBoolean("preset", false)
            enabled = o.optBoolean("enabled", true)
            val t = o.optJSONObject("targets")
            if (t != null) {
                ownerTarget = t.optBoolean("owner", true)
                groupsTarget = t.optBoolean("groups", true)
            }
            val arr = o.optJSONArray("slots")
            for (i in 0 until (arr?.length() ?: 0)) {
                val s = arr?.optJSONObject(i) ?: continue
                val at = s.optString("at", "").trim()
                val lines = trimAll(s.optJSONArray("lines"))
                val off = s.optBoolean("disabled", false)
                // 内置人格的 lines 恒为空（内容在代码里），不能因此把这条时段丢掉，
                // 否则页面读不到文件里的 at / window_min / disabled；关着的时段同理（内容可以空，
                // 打开时页面会提示补候选）。自定义人格没内容也没关 = 没配，跳过。
                if (at.isEmpty() || (lines.isEmpty() && !preset && !off)) continue
                slots.add(
                    Slot(
                        name = s.optString("name", "").trim().ifEmpty { at },
                        at = at,
                        windowMin = s.optInt("window_min", 30).let { if (it <= 0) 30 else it },
                        lines = lines,
                        disabled = off,
                    )
                )
            }
        } catch (e: Exception) {
        }
        return BotWords(
            master = aliases?.optString("master", "")?.trim().orEmpty(),
            others = aliases?.optString("others", "")?.trim().orEmpty(),
            preset = preset,
            enabled = enabled,
            ownerTarget = ownerTarget,
            groupsTarget = groupsTarget,
            slots = slots,
        )
    }

    /** 只改称呼：写本 bot 的 phrases.json（空串照样落盘，表示「不称呼」）。 */
    fun saveBotAliases(ctx: Context, appid: String, master: String, others: String): Boolean {
        val o = try {
            val al = JSONObject()
            al.put("master", master.trim())
            al.put("others", others.trim())
            JSONObject().put("aliases", al).toString(1)
        } catch (e: Exception) {
            return false
        }
        return AtomicFile.write(botFile(ctx, appid, PHRASES), o)
    }

    /** 发到哪（主人私聊 / 所有已知群）：整份文件其它键原样留着。 */
    fun saveBotTargets(ctx: Context, appid: String, owner: Boolean, groups: Boolean): Boolean {
        val f = botFile(ctx, appid, GREETINGS)
        val o = try {
            JSONObject(f.readText())
        } catch (e: Exception) {
            JSONObject()
        }
        return try {
            val t = JSONObject()
            t.put("owner", owner)
            t.put("groups", groups)
            o.put("targets", t)
            AtomicFile.write(f, o.toString(1))
        } catch (e: Exception) {
            false
        }
    }

    /** 开关定时问候（默认关）：整份文件其它键原样留着。 */
    fun saveBotEnabled(ctx: Context, appid: String, enabled: Boolean): Boolean {
        val f = botFile(ctx, appid, GREETINGS)
        val o = try {
            JSONObject(f.readText())
        } catch (e: Exception) {
            JSONObject()
        }
        return try {
            o.put("enabled", enabled)
            AtomicFile.write(f, o.toString(1))
        } catch (e: Exception) {
            false
        }
    }

    /** 改自定义人格（或「无人格」）的时段表；内置人格（文件里 preset=true）未显式允许切出时拒绝写入，返回 false。 */
    fun saveBotSlots(
        ctx: Context,
        appid: String,
        slots: List<Slot>,
        allowClearPreset: Boolean = false,
    ): Boolean {
        val f = botFile(ctx, appid, GREETINGS)
        val cur = try {
            JSONObject(f.readText())
        } catch (e: Exception) {
            JSONObject()
        }
        if (!allowClearPreset && cur.optBoolean("preset", false)) return false
        return try {
            val arr = JSONArray()
            slots.forEach { s ->
                val o = JSONObject()
                o.put("name", s.name.trim())
                o.put("at", s.at.trim())
                o.put("window_min", s.windowMin)
                // 关掉的时段不删：disabled=true 留在文件里，运行时跳过，页面下次还能打开
                o.put("disabled", s.disabled)
                val lines = JSONArray()
                s.lines.map { it.trim() }.filter { it.isNotEmpty() }.forEach { lines.put(it) }
                o.put("lines", lines)
                arr.put(o)
            }
            cur.put("preset", false)
            cur.put("slots", arr)
            AtomicFile.write(f, cur.toString(1))
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 内置人格只改「什么时候发、关不关」：name / at / window_min / disabled 落盘，preset 保持 true。
     *
     * 内置人格的候选文案由 bot_runner._PRESET_GREETINGS 定死（运行时按名字取），
     * 所以这里**不写 lines**，也绝不把 preset 翻成 false —— 翻掉就等于把用户的内置人格降级成
     * 自定义人格，下次启动会把时段内容清空。
     * disabled=true 的那条照样落盘（运行时读到就跳过），所以「关掉某个时段」对内置人格也成立；
     * 整条从文件里删掉则是更强的意思（运行时不再补回，见 bot_runner._greetings_conf）。
     */
    fun saveBotSlotTimes(ctx: Context, appid: String, slots: List<Slot>): Boolean {
        val f = botFile(ctx, appid, GREETINGS)
        val cur = try {
            JSONObject(f.readText())
        } catch (e: Exception) {
            JSONObject()
        }
        return try {
            val arr = JSONArray()
            slots.forEach { s ->
                val o = JSONObject()
                o.put("name", s.name.trim().ifEmpty { s.at.trim() })
                o.put("at", s.at.trim())
                o.put("window_min", s.windowMin)
                o.put("disabled", s.disabled)
                o.put("lines", JSONArray())
                arr.put(o)
            }
            cur.put("preset", true)
            cur.put("slots", arr)
            AtomicFile.write(f, cur.toString(1))
        } catch (e: Exception) {
            false
        }
    }

}
