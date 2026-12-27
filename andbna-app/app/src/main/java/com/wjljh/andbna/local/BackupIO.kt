package com.wjljh.andbna.local

import android.content.Context
import android.net.Uri
import android.util.Log
import com.wjljh.andbna.local.BotStore.enabledAgyLocal
import com.wjljh.andbna.local.BotStore.enabledCodexLocal
import com.wjljh.andbna.local.BotStore.enabledHttp
import com.wjljh.andbna.local.BotStore.judgeProvider
import com.wjljh.andbna.local.BotStore.llmApi
import com.wjljh.andbna.local.BotStore.llmContextWindow
import com.wjljh.andbna.local.BotStore.llmJudgeLevel
import com.wjljh.andbna.local.BotStore.llmJudgeModel
import com.wjljh.andbna.local.BotStore.nameHitAsCall
import com.wjljh.andbna.local.BotStore.llmModel
import com.wjljh.andbna.local.BotStore.llmProvider
import com.wjljh.andbna.local.BotStore.llmReasoningEffort
import com.wjljh.andbna.local.BotStore.llmSearchModel
import com.wjljh.andbna.local.BotStore.llmSummaryModel
import com.wjljh.andbna.local.BotStore.llmVisionModel
import com.wjljh.andbna.local.BotStore.localModel
import com.wjljh.andbna.local.BotStore.localModelAgy
import com.wjljh.andbna.local.BotStore.localModelCodex
import com.wjljh.andbna.local.BotStore.localQuotaLimitPercent
import com.wjljh.andbna.local.BotStore.localTimeoutSec
import com.wjljh.andbna.local.BotStore.searchLlmProvider
import com.wjljh.andbna.local.BotStore.summaryProvider
import com.wjljh.andbna.local.BotStore.visionProvider
import com.wjljh.andbna.local.BotStore.webSearchEnabled
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 配置导出 / 导入（一键备份与换机迁移）。
 *
 * 一个 JSON 文件装下整机配置：全局（模型三件套 + 通知 / 自动拉回 / 运行模式）、
 * 每个 bot（AppID / 名字 / 是否启用 / 人格名 / 是否继承全局模型 / 称呼 / 问候 / 任务表）、
 * 每个 bot 的记忆全文、以及自定义导入的人格文件内容。
 *
 * **密钥不进备份**：AppSecret 与 API Key 一律写成占位符 [PLACEHOLDER]，
 * 换机恢复后要用户自己重新填（本机合并 / 替换导入时同一个 AppID 沿用本机已有的密钥，不用重填）。
 *
 * 落盘只走两条路：导出用 SAF 的 Uri（ActivityResultContracts.CreateDocument），
 * 导入用 SAF 的 Uri（OpenDocument）—— 从不自己写 /sdcard，也不需要任何存储权限。
 * 导入前先整份镜像到 files/backup-auto-<时间戳>/（同结构），写坏了从那儿回滚。
 *
 * 日志前缀统一「备份：」（logcat tag AndbnA），与 App 其它日志同一处看。
 */
object BackupIO {

    private const val TAG = "AndbnA"
    private const val PREFIX = "备份："

    /** 备份格式版本：以后结构变了靠它分流 */
    const val VERSION = 1

    /** 校验导入的 provider 值是否合法（支持 http / http:<id> / codex-local / agy-local）。 */
    private fun isValidImportProvider(raw: String?): Boolean {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return clean == LocalCliRunner.PROVIDER_CODEX ||
            clean == LocalCliRunner.PROVIDER_AGY ||
            BotStore.isHttpSource(clean)
    }

    /** 校验导入的槽位来源值是否合法。 */
    private fun isValidImportSlotProvider(raw: String?): Boolean {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return clean == BotStore.SLOT_PROVIDER_INHERIT ||
            clean == BotStore.SLOT_PROVIDER_OFF ||
            isValidImportProvider(clean)
    }

    /** 密钥占位符：导出写这个，导入时忽略（绝不把占位符当成真密钥落盘） */
    const val PLACEHOLDER = "<需重新填写>"

    /** 单项导入上限：备份是文本，正常几 MB 顶天，超了直接当坏文件 */
    private const val MAX_BYTES = 32 * 1024 * 1024

    /** 自动备份目录前缀（files/backup-auto-<时间戳>/） */
    const val AUTO_PREFIX = "backup-auto-"

    /** 上下文窗口默认值：只认 BotStore 那一个常量（本文件以前抄了一份，改一处漏一处） */
    private const val DEFAULT_CONTEXT_WINDOW = BotStore.DEFAULT_CONTEXT_WINDOW

    /** 每个 bot 目录里归备份管的文件 */
    private val BOT_FILES = listOf("phrases.json", "greetings.json", "tasks.json", "memory.json")

    /** 自动备份/回滚额外保护的人格落盘文件 */
    private val BOT_PERSONA_FILES = listOf("persona.txt", "persona_name.txt", PersonaAssets.META)

    /** AppID 白名单：拒绝路径分隔符、.. 等路径穿越字符 */
    private val VALID_APPID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

    internal fun isValidAppid(appid: String): Boolean = VALID_APPID_RE.matches(appid.trim())

    private val BOT_KEYS = mapOf(
        "phrases.json" to "phrases",
        "greetings.json" to "greetings",
        "tasks.json" to "tasks",
        "memory.json" to "memory",
    )

    /** 一次导入的解析结果：校验通过才有 plan */
    class Plan(
        val bots: List<JSONObject>,
        val personas: List<JSONObject>,
        val global: JSONObject?,
        /** 对话条数（memory.json 里所有行的合计） */
        val memories: Int,
        /** 会话数（memory.json 键数合计，与状态页那个「条记忆」同一口径） */
        val sessions: Int,
        val personaCount: Int,
    )

    /** 校验结果：ok=false 时 error 是给人看的一句原因（这时一个字节都没写） */
    class Check(val ok: Boolean, val error: String = "", val plan: Plan? = null, val summary: String = "")

    /** 导出 / 导入的结果：text 直接显示在面板上 */
    class Result(
        val ok: Boolean,
        val text: String,
        val bots: Int = 0,
        val memories: Int = 0,
        val sessions: Int = 0,
        val personas: Int = 0,
    )

    private fun log(msg: String) = Log.i(TAG, PREFIX + msg)

    private fun botDir(ctx: Context, appid: String): File {
        val clean = appid.trim()
        if (!isValidAppid(clean)) throw IllegalArgumentException("非法 appid：$clean")
        val base = BotHost.dataDir(ctx).canonicalFile
        val dir = File(base, clean).canonicalFile
        if (dir.parentFile != base) throw IllegalArgumentException("appid 路径越界：$clean")
        return dir
    }

    private fun writeOrThrow(f: File, text: String) {
        if (!AtomicFile.write(f, text)) {
            throw IOException("写入 " + f.name + " 失败")
        }
    }

    // ── 导出 ────────────────────────────────────────────────────────────

    /** 组出整份备份 JSON（不落盘；写文件是 [exportTo] 的事） */
    fun buildExport(ctx: Context): JSONObject {
        val bots = BotStore.load(ctx)
        val root = JSONObject()
            .put("version", VERSION)
            .put("created_at", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            .put("app", JSONObject().put("package", ctx.packageName))

        // 全局：模型三件套（不含 Key）+ 通知 / 自动拉回 / 运行模式（本地与多来源键取有效配置，覆盖仅存在于 llm.json 的情况）
        val localCfg = BotStore.readEffectiveLocalConfig(ctx)
        val llm = JSONObject()
            .put("http_apis", BotStore.httpApisToJsonArray(localCfg.httpApis))
            .put("provider", localCfg.provider)
            .put("local_model", localCfg.localModel)
            .put("local_model_codex", localCfg.localModelCodex)
            .put("local_model_agy", localCfg.localModelAgy)
            .put("local_timeout_sec", localCfg.localTimeoutSec)
            .put("enabled_http", localCfg.enabledHttp)
            .put("enabled_codex_local", localCfg.enabledCodexLocal)
            .put("enabled_agy_local", localCfg.enabledAgyLocal)
            .put("judge_provider", localCfg.judgeProvider)
            .put("summary_provider", localCfg.summaryProvider)
            .put("search_llm_provider", localCfg.searchLlmProvider)
            .put("vision_provider", localCfg.visionProvider)
            .put("local_quota_limit_percent", localCfg.localQuotaLimitPercent)
            .put("api", ctx.llmApi)
            .put("model", ctx.llmModel)
            .put("vision_model", ctx.llmVisionModel)
            .put("reasoning_effort", ctx.llmReasoningEffort)
            .put("judge_level", ctx.llmJudgeLevel)
            .put("name_hit_as_call", if (ctx.nameHitAsCall) "1" else "0")
            // 四个槽位模型 / 上下文窗口 / 联网开关：与 llm.json 同名同值（字符串原样带走）
            .put("judge_model", ctx.llmJudgeModel)
            .put("summary_model", ctx.llmSummaryModel)
            .put("search_model", ctx.llmSearchModel)
            .put("context_window", ctx.llmContextWindow.ifBlank { DEFAULT_CONTEXT_WINDOW })
            .put("web_search_enabled", if (ctx.webSearchEnabled) "true" else "false")
            .put("secret", PLACEHOLDER)
        val global = JSONObject()
            .put("llm", llm)
            .put("running_notification", RunNotification.enabled(ctx))
            .put("auto_pull", PullBack.autoEnabled(ctx))
            .put("mode", ModeStore.get(ctx)?.key ?: ModeStore.initial(ctx).key)
        jsonOf(File(BotHost.dataDir(ctx), "tasks.json"))?.let { global.put("tasks", it) }
        root.put("global", global)

        val arr = JSONArray()
        var memTotal = 0
        var sesTotal = 0
        bots.forEach { b ->
            val dir = botDir(ctx, b.appid)
            val o = JSONObject()
                .put("appid", b.appid)
                .put("name", b.name)
                .put("enabled", b.enabled)
                .put("persona", b.persona)
                .put("use_global_llm", !b.hasCustomLlmConfig)
                .put("llm_source", b.llmSource)
                .put("llm_judge_source", b.llmJudgeSource)
                .put("llm_summary_source", b.llmSummarySource)
                .put("llm_search_source", b.llmSearchSource)
                .put("llm_vision_source", b.llmVisionSource)
                .put("judge_level_override", b.judgeLevelOverride)
                .put("reply_delay_min_ms", b.replyDelayMinMs)
                .put("reply_delay_max_ms", b.replyDelayMaxMs)
                .put("secret", PLACEHOLDER)
            jsonOf(File(dir, "phrases.json"))?.let { o.put("phrases", it) }
            jsonOf(File(dir, "greetings.json"))?.let { o.put("greetings", it) }
            jsonOf(File(dir, "tasks.json"))?.let { o.put("tasks", it) }
            val mem = jsonOf(File(dir, "memory.json"))
            if (mem != null) {
                o.put("memory", mem)
                val n = countMemory(mem)
                val s = countSessions(mem)
                o.put("memory_count", n)
                o.put("session_count", s)
                memTotal += n
                sesTotal += s
            }
            arr.put(o)
        }
        root.put("bots", arr)

        val personas = JSONArray()
        PersonaAssets.customNames(ctx).forEach { name ->
            val f = File(PersonaAssets.customDir(ctx), name + ".txt")
            val text = try {
                if (f.isFile) f.readText(Charsets.UTF_8) else ""
            } catch (e: Exception) {
                ""
            }
            if (text.isEmpty()) return@forEach
            personas.put(
                JSONObject()
                    .put("name", name)
                    .put("content", text)
                    .put("original", PersonaAssets.originalName(ctx, name))
            )
        }
        root.put("personas", personas)
        log(
            "导出内容：" + bots.size + " 个 bot / " + memTotal + " 条对话 / " + sesTotal + " 个会话 / " +
                personas.length() + " 个人格（密钥不在备份里，写的是占位符）"
        )
        return root
    }

    /** 导出到用户用系统选择器挑的位置 */
    fun exportTo(ctx: Context, uri: Uri): Result {
        log("开始导出")
        val root = try {
            buildExport(ctx)
        } catch (e: Throwable) {
            val why = e.message ?: e.javaClass.simpleName
            log("导出失败：读取配置出错（" + why + "）")
            return Result(false, "导出失败：读取配置出错（" + why + "）")
        }
        val text = root.toString(2)
        return try {
            writeUri(ctx, uri, text)
            val arr = root.optJSONArray("bots") ?: JSONArray()
            var mem = 0
            var ses = 0
            for (i in 0 until arr.length()) {
                val b = arr.optJSONObject(i) ?: continue
                mem += b.optInt("memory_count", 0)
                ses += b.optInt("session_count", 0)
            }
            val personas = root.optJSONArray("personas")?.length() ?: 0
            val size = text.toByteArray(Charsets.UTF_8).size
            log(
                "导出完成：" + arr.length() + " 个 bot / " + mem + " 条对话 / " + ses + " 个会话 / " +
                    personas + " 个人格，" + fmtSize(size) + "（" + uri + "）"
            )
            Result(
                true,
                "已导出 " + arr.length() + " 个 bot / " + mem + " 条对话 / " + ses + " 个会话 / " + personas +
                    " 个人格（" + fmtSize(size) + "）。密钥不在备份里，恢复后需重新填写。",
                arr.length(), mem, ses, personas,
            )
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            log("导出失败：写文件出错（" + why + "）")
            Result(false, "导出失败：写文件出错（" + why + "）")
        }
    }

    private fun writeUri(ctx: Context, uri: Uri, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        // "wt" = 覆盖写：选择器里已有同名文件时不能追加（追加出来的是两份 JSON，导入必坏）
        val os = try {
            ctx.contentResolver.openOutputStream(uri, "wt")
        } catch (e: Exception) {
            null
        } ?: ctx.contentResolver.openOutputStream(uri, "w") ?: throw IllegalStateException("这个位置不可写，换一个目录再试")
        os.use {
            it.write(bytes)
            it.flush()
        }
    }

    // ── 导入：读 + 校验（不动数据）──────────────────────────────────────

    /** 读用户选的文件并校验；坏文件只返回 error，一个字节都不写 */
    fun check(ctx: Context, uri: Uri): Check {
        log("开始导入：读取所选文件")
        val text = try {
            readUri(ctx, uri)
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            log("导入失败：读取文件出错（" + why + "）")
            return Check(false, "读取失败：" + why)
        }
        return parse(text)
    }

    /** 校验 + 结构检查（纯函数式：不碰任何文件） */
    fun parse(text: String): Check {
        if (text.isBlank()) return fail("文件是空的")
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            return fail("不是合法的 JSON：" + brief(e.message))
        }
        if (!root.has("version")) return fail("缺少 version 字段，不像是本 App 导出的备份")
        val ver = root.optInt("version", -1)
        if (ver != VERSION) return fail("备份版本 " + ver + " 本机不支持（只认 " + VERSION + "）")
        val botsRaw = root.optJSONArray("bots") ?: return fail("缺少 bots 数组（结构不完整）")
        val bots = ArrayList<JSONObject>()
        for (i in 0 until botsRaw.length()) {
            val o = botsRaw.optJSONObject(i)
                ?: return fail("bots 第 " + (i + 1) + " 项不是对象（结构不完整）")
            val id = o.optString("appid").trim()
            if (id.isBlank()) {
                return fail("bots 第 " + (i + 1) + " 项缺少 appid（结构不完整）")
            }
            if (!isValidAppid(id)) {
                return fail("bots 第 " + (i + 1) + " 项 appid 非法（只允许字母、数字、下划线与短横线）")
            }
            val pName = o.optString("persona", "").trim()
            if (PersonaAssets.isCustom(pName)) {
                val stem = pName.removePrefix(PersonaAssets.CUSTOM_PREFIX).trim()
                if (stem.contains('/') || stem.contains('\\') || stem.contains("..") || stem.contains('\u0000')) {
                    return fail("bots 第 " + (i + 1) + " 项 persona 名称含非法路径字符")
                }
            }
            bots.add(o)
        }
        val globalRaw = root.opt("global")
        val global = when (globalRaw) {
            null, JSONObject.NULL -> null
            is JSONObject -> globalRaw
            else -> return fail("global 字段不是对象（结构不完整）")
        }
        val personas = ArrayList<JSONObject>()
        val personasRaw = root.opt("personas")
        if (personasRaw != null && personasRaw != JSONObject.NULL) {
            if (personasRaw !is JSONArray) return fail("personas 字段不是数组（结构不完整）")
            for (i in 0 until personasRaw.length()) {
                val p = personasRaw.optJSONObject(i)
                    ?: return fail("personas 第 " + (i + 1) + " 项不是对象（结构不完整）")
                if (p.optString("name").isBlank()) {
                    return fail("personas 第 " + (i + 1) + " 项缺少 name（结构不完整）")
                }
                if (!p.has("content")) {
                    return fail("personas 第 " + (i + 1) + " 项缺少 content（结构不完整）")
                }
                personas.add(p)
            }
        }
        var mem = 0
        var ses = 0
        bots.forEach { b ->
            val m = b.opt("memory")
            mem += countMemory(m)
            ses += countSessions(m)
        }
        val summary = bots.size.toString() + " 个 bot / " + mem + " 条对话 / " + ses + " 个会话 / " +
            personas.size + " 个人格"
        log("校验通过：" + summary + "（" + ver + " 版）")
        return Check(true, plan = Plan(bots, personas, global, mem, ses, personas.size), summary = summary)
    }

    private fun fail(msg: String): Check {
        log("校验失败：" + msg)
        return Check(false, msg)
    }

    private fun brief(msg: String?): String {
        val m = (msg ?: "").trim()
        if (m.isEmpty()) return "格式错误"
        // org.json 的原文是英文长句，截一句够定位就行
        return if (m.length > 80) m.substring(0, 80) + "…" else m
    }

    // ── 导入：写（先自动备份，失败回滚）─────────────────────────────────

    /**
     * 真正写入。顺序：自动备份 → 人格文件 → bot 清单 → 每个 bot 的数据文件 → 全局 → 重启受影响的 bot。
     * 任何一步抛异常都从自动备份回滚，并把原因回给人看。
     */
    fun applyPlan(ctx: Context, plan: Plan, replace: Boolean): Result {
        val mode = if (replace) "替换" else "合并"
        log("开始写入（" + mode + " 模式）")
        val appids = plan.bots.map { it.optString("appid").trim() }.filter { isValidAppid(it) }
        val existingIds = BotStore.load(ctx).map { it.appid }.filter { isValidAppid(it) }
        val affectedIds = (appids + if (replace) existingIds else emptyList()).distinct()
        // 写盘前先停受影响及替换模式被移除的运行中 bot，防止 Python 回写覆盖导入文件或遗留僵尸连接
        val wasRunning = if (BotHost.pythonReady) {
            affectedIds.filter { BotHost.isBotRunning(it) }.toSet()
        } else {
            emptySet()
        }
        wasRunning.forEach { id -> BotHost.stopOne(ctx, id, "配置导入") }

        val auto = try {
            autoBackup(ctx, mode + " 模式导入前自动备份")
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            wasRunning.forEach { id -> BotHost.startOne(ctx, id, "配置导入恢复") }
            log("导入中止：自动备份失败（" + why + "），现有数据未改动")
            return Result(false, "导入中止：自动备份失败（" + why + "），现有数据未改动")
        }
        log("已备份现有数据到 files/" + auto.name + "/")
        // 内存中暂存导入前密文 Key（绝不写进备份磁盘），用于导入失败回滚时恢复被跨域名导入解绑的原 Key
        val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
        val prevHasLlmKey = sp.contains("llm_key")
        val prevRawLlmKey = if (prevHasLlmKey) sp.getString("llm_key", null) else null
        try {
            writeAll(ctx, plan, replace)
        } catch (e: Throwable) {
            val why = e.message ?: e.javaClass.simpleName
            val rolled = rollback(ctx, auto)
            runCatching {
                val edit = sp.edit()
                if (prevHasLlmKey && prevRawLlmKey != null) {
                    edit.putString("llm_key", prevRawLlmKey)
                } else {
                    edit.remove("llm_key")
                }
                edit.commit()
            }
            if (BotHost.pythonReady) {
                BotHost.pushRuntimeConfig(ctx)
                wasRunning.forEach { id -> BotHost.startOne(ctx, id, "配置导入回滚") }
            }
            if (rolled) {
                log("导入失败：" + why + "；已回滚到导入前状态")
                return Result(false, "导入失败：" + why + "（已回滚，现有数据没变）")
            }
            log("导入失败：" + why + "；回滚没成功，备份在 files/" + auto.name)
            return Result(false, "导入失败：" + why + "（回滚失败，备份在 files/" + auto.name + "）")
        }
        // 先推新运行时配置再重启原本在跑且导入后仍启用的 bot
        val notes = ArrayList<String>()
        if (BotHost.pythonReady) {
            BotHost.pushRuntimeConfig(ctx)
            val afterById = BotStore.load(ctx).associateBy { it.appid }
            for (id in appids) {
                val b = afterById[id] ?: continue
                if (id in wasRunning && b.enabled && b.secret.isNotBlank()) {
                    val r = BotHost.startOne(ctx, id, "配置导入")
                    if (r.isNotBlank()) notes.add("$id:$r")
                }
            }
        }
        // 导入成功后裁剪旧自动备份，仅保留最近 MAX_AUTO_BACKUPS 份，避免内部存储无界膨胀
        pruneAutoBackups(ctx, keepDir = auto)
        val note = if (notes.isEmpty()) "无需重启（受影响的 bot 都没在跑）" else notes.joinToString(" · ")
        val summary = plan.bots.size.toString() + " 个 bot / " + plan.memories + " 条对话 / " +
            plan.sessions + " 个会话 / " + plan.personaCount + " 个人格"
        log("导入完成：" + mode + " 模式，" + summary + "；" + note)
        return Result(
            true,
            "导入完成（" + mode + "）：" + summary + "。已自动备份到 files/" + auto.name + "。" + note,
            plan.bots.size, plan.memories, plan.sessions, plan.personaCount,
        )
    }

    private fun writeAll(ctx: Context, plan: Plan, replace: Boolean) {
        // ① 自定义人格文件先落盘：bot 目录里的 persona.txt 要从这儿读正文
        if (plan.personas.isNotEmpty()) {
            val dir = PersonaAssets.customDir(ctx).apply { mkdirs() }
            var written = 0
            plan.personas.forEach { p ->
                val name = safeName(p.optString("name"))
                if (name.isBlank()) return@forEach
                val txtFile = PersonaAssets.resolveCustomFile(dir, name, ".txt")
                    ?: throw IOException("人格名非法：" + name)
                writeOrThrow(txtFile, p.optString("content", "").trimEnd() + "\n")
                val orig = p.optString("original", "").trim()
                if (orig.isNotBlank()) {
                    val origFile = PersonaAssets.resolveCustomFile(dir, name, ".orig")
                        ?: throw IOException("人格侧车名非法：" + name)
                    writeOrThrow(origFile, orig)
                }
                written++
            }
            log("人格文件已写入：files/personas/ 下 " + written + " 个")
        }

        // ② bot 清单：合并=同 AppID 覆盖、新的新增；替换=整体换成备份里那份
        val cur = BotStore.load(ctx)
        val byId = cur.associateBy { it.appid }
        val merged = if (replace) {
            plan.bots.map { importBot(it, byId[it.optString("appid").trim()]) }
        } else {
            val out = cur.toMutableList()
            plan.bots.forEach { p ->
                val bot = importBot(p, byId[p.optString("appid").trim()])
                val i = out.indexOfFirst { it.appid == bot.appid }
                if (i >= 0) out[i] = bot else out.add(bot)
            }
            out
        }
        if (!BotStore.save(ctx, merged, clearStaleBackup = replace)) {
            throw IOException("写入 localbots.json 失败")
        }
        log("bot 清单已写入：" + merged.size + " 条（" + (if (replace) "替换" else "合并") + " 模式）")

        // ③ 每个 bot 自己的数据文件
        for (p in plan.bots) {
            val appid = p.optString("appid").trim()
            if (!isValidAppid(appid)) throw IOException("非法 appid：" + appid)
            val dir = botDir(ctx, appid).apply { mkdirs() }
            for (fileName in BOT_FILES) {
                val v = p.opt(BOT_KEYS.getValue(fileName)) ?: continue
                if (v == JSONObject.NULL) continue
                writeOrThrow(File(dir, fileName), asText(v))
            }
            // persona.txt / persona_name.txt 跟着人格名重写（重启后立刻读到新正文）
            val persona = p.optString("persona", "")
            if (persona.isNotBlank()) {
                val readable = PersonaAssets.readText(ctx, persona) != null
                if (readable && !PersonaAssets.writeTo(ctx, persona, dir)) {
                    throw IOException("写入 " + appid + " 人格正文失败")
                } else if (!readable) {
                    log("人格正文没写进 " + appid + "（" + persona + " 读不到，可能是内置档缺失或名称非法）")
                }
            }
        }

        // ④ 全局
        plan.global?.let { applyGlobal(ctx, it) }
        if (!BotStore.writeLlmJson(ctx)) {
            throw IOException("写入 llm.json 失败")
        }
    }

    private fun importBot(p: JSONObject, old: LocalBot?): LocalBot {
        val llmSource = if (p.has("llm_source")) {
            BotStore.normalizeBotLlmSource(p.optString("llm_source", ""))
        } else {
            old?.llmSource ?: BotStore.SLOT_PROVIDER_INHERIT
        }
        val llmJudgeSource = if (p.has("llm_judge_source")) {
            BotStore.normalizeSlotProvider(p.optString("llm_judge_source", ""), allowLocal = true)
        } else {
            old?.llmJudgeSource ?: BotStore.SLOT_PROVIDER_INHERIT
        }
        val llmSummarySource = if (p.has("llm_summary_source")) {
            BotStore.normalizeSlotProvider(p.optString("llm_summary_source", ""), allowLocal = true)
        } else {
            old?.llmSummarySource ?: BotStore.SLOT_PROVIDER_INHERIT
        }
        val llmSearchSource = if (p.has("llm_search_source")) {
            BotStore.normalizeSlotProvider(p.optString("llm_search_source", ""), allowLocal = true)
        } else {
            old?.llmSearchSource ?: BotStore.SLOT_PROVIDER_INHERIT
        }
        val llmVisionSource = if (p.has("llm_vision_source")) {
            BotStore.normalizeSlotProvider(p.optString("llm_vision_source", ""), allowLocal = false)
        } else {
            old?.llmVisionSource ?: BotStore.SLOT_PROVIDER_INHERIT
        }
        val hasCustom = llmSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmJudgeSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmSummarySource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmSearchSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmVisionSource != BotStore.SLOT_PROVIDER_INHERIT
        return LocalBot(
            appid = p.optString("appid").trim(),
            // 密钥不在备份里：同一个 AppID 沿用本机已有的（含原密文损坏状态）；新 bot 只能是空（用户自己填）
            secret = old?.secret.orEmpty(),
            persona = p.optString("persona", ""),
            enabled = p.optBoolean("enabled", false),
            name = p.optString("name", ""),
            useGlobalLlm = !hasCustom,
            llmSource = llmSource,
            llmJudgeSource = llmJudgeSource,
            llmSummarySource = llmSummarySource,
            llmSearchSource = llmSearchSource,
            llmVisionSource = llmVisionSource,
            judgeLevelOverride = if (p.has("judge_level_override")) {
                LocalBot.normJudge(p.optString("judge_level_override", ""))
            } else {
                old?.judgeLevelOverride.orEmpty()
            },
            replyDelayMinMs = if (p.has("reply_delay_min_ms")) {
                p.optInt("reply_delay_min_ms", 0).coerceAtLeast(0)
            } else {
                old?.replyDelayMinMs ?: 0
            },
            replyDelayMaxMs = if (p.has("reply_delay_max_ms")) {
                p.optInt("reply_delay_max_ms", 0).coerceAtLeast(0)
            } else {
                old?.replyDelayMaxMs ?: 0
            },
            secretBroken = old?.secretBroken ?: false,
            secretRaw = old?.secretRaw.orEmpty(),
        )
    }

    private fun applyGlobal(ctx: Context, g: JSONObject) {
        g.optJSONObject("llm")?.let { l ->
            var keyUnbound = false
            if (l.has("http_apis")) {
                val rawApis = l.opt("http_apis")
                if (rawApis is JSONArray) {
                    val prevById = BotStore.loadHttpApis(ctx).associateBy { it.id }
                    val importedApis = BotStore.parseHttpApisJson(rawApis)
                    // 同 id 且接口域名变化时解绑该 id 的本机加密 Key，防止密钥发往新域名
                    importedApis.forEach { next ->
                        val prev = prevById[next.id]
                        if (prev != null && next.api.isNotEmpty() && !BotStore.sameOrigin(prev.api, next.api)) {
                            BotStore.writeHttpApiKey(ctx, next.id, "", allowClearBroken = true)
                            keyUnbound = true
                        }
                    }
                    BotStore.saveHttpApis(ctx, importedApis)
                } else {
                    log("导入忽略非法 http_apis 字段（保留现有值）")
                }
            }
            // provider / local_model / local_timeout_sec 严格类型与范围校验，非法值不覆盖现有配置
            if (l.has("provider")) {
                val rawProvider = l.opt("provider")
                val cleanProvider = (rawProvider as? String)?.trim()?.lowercase(Locale.US)
                if (isValidImportProvider(cleanProvider)) {
                    ctx.llmProvider = cleanProvider!!
                } else {
                    log("导入忽略非法 provider 字段（保留现有值）")
                }
            }
            if (l.has("local_model")) {
                val rawLocalModel = l.opt("local_model")
                if (rawLocalModel is String &&
                    rawLocalModel.trim().length <= 128 &&
                    rawLocalModel.none { it.code < 0x20 || it.code == 0x7F }
                ) {
                    ctx.localModel = rawLocalModel.trim()
                } else {
                    log("导入忽略非法 local_model 字段（保留现有值）")
                }
            }
            if (l.has("local_model_codex")) {
                val rawLocalModelCodex = l.opt("local_model_codex")
                if (rawLocalModelCodex is String &&
                    rawLocalModelCodex.trim().length <= 128 &&
                    rawLocalModelCodex.none { it.code < 0x20 || it.code == 0x7F }
                ) {
                    ctx.localModelCodex = rawLocalModelCodex.trim()
                } else {
                    log("导入忽略非法 local_model_codex 字段（保留现有值）")
                }
            }
            if (l.has("local_model_agy")) {
                val rawLocalModelAgy = l.opt("local_model_agy")
                if (rawLocalModelAgy is String &&
                    rawLocalModelAgy.trim().length <= 128 &&
                    rawLocalModelAgy.none { it.code < 0x20 || it.code == 0x7F }
                ) {
                    ctx.localModelAgy = rawLocalModelAgy.trim()
                } else {
                    log("导入忽略非法 local_model_agy 字段（保留现有值）")
                }
            }
            if (l.has("local_timeout_sec")) {
                val parsed = BotStore.parseStrictLocalTimeout(l.opt("local_timeout_sec"))
                if (parsed != null) {
                    ctx.localTimeoutSec = parsed
                } else {
                    log("导入忽略非法 local_timeout_sec 字段（要求 5~600 整数，保留现有值）")
                }
            }
            // 三来源独立开关、槽位来源与额度上限：缺键不覆盖，非法值忽略
            if (l.has("enabled_http")) {
                val parsed = BotStore.parseStrictBool(l.opt("enabled_http"))
                if (parsed != null) {
                    ctx.enabledHttp = parsed
                } else {
                    log("导入忽略非法 enabled_http 字段（保留现有值）")
                }
            }
            if (l.has("enabled_codex_local")) {
                val parsed = BotStore.parseStrictBool(l.opt("enabled_codex_local"))
                if (parsed != null) {
                    ctx.enabledCodexLocal = parsed
                } else {
                    log("导入忽略非法 enabled_codex_local 字段（保留现有值）")
                }
            }
            if (l.has("enabled_agy_local")) {
                val parsed = BotStore.parseStrictBool(l.opt("enabled_agy_local"))
                if (parsed != null) {
                    ctx.enabledAgyLocal = parsed
                } else {
                    log("导入忽略非法 enabled_agy_local 字段（保留现有值）")
                }
            }
            if (l.has("judge_provider")) {
                val clean = (l.opt("judge_provider") as? String)?.trim()?.lowercase(Locale.US)
                if (isValidImportSlotProvider(clean)) {
                    ctx.judgeProvider = clean!!
                } else {
                    log("导入忽略非法 judge_provider 字段（保留现有值）")
                }
            }
            if (l.has("summary_provider")) {
                val clean = (l.opt("summary_provider") as? String)?.trim()?.lowercase(Locale.US)
                if (isValidImportSlotProvider(clean)) {
                    ctx.summaryProvider = clean!!
                } else {
                    log("导入忽略非法 summary_provider 字段（保留现有值）")
                }
            }
            if (l.has("search_llm_provider")) {
                val clean = (l.opt("search_llm_provider") as? String)?.trim()?.lowercase(Locale.US)
                if (isValidImportSlotProvider(clean)) {
                    ctx.searchLlmProvider = clean!!
                } else {
                    log("导入忽略非法 search_llm_provider 字段（保留现有值）")
                }
            }
            if (l.has("vision_provider")) {
                val clean = (l.opt("vision_provider") as? String)?.trim()?.lowercase(Locale.US)
                if (isValidImportSlotProvider(clean)) {
                    ctx.visionProvider = BotStore.normalizeSlotProvider(clean, allowLocal = false)
                } else {
                    log("导入忽略非法 vision_provider 字段（保留现有值）")
                }
            }
            if (l.has("local_quota_limit_percent")) {
                val parsed = BotStore.parseStrictQuotaLimitPercent(l.opt("local_quota_limit_percent"))
                if (parsed != null) {
                    ctx.localQuotaLimitPercent = parsed
                } else {
                    log("导入忽略非法 local_quota_limit_percent 字段（要求 0~100 整数，保留现有值）")
                }
            }
            if (l.has("api")) {
                val rawApi = l.opt("api")
                if (rawApi is String) {
                    val prevApi = ctx.llmApi
                    val nextApi = rawApi.trim()
                    val originChanged = nextApi.isNotEmpty() && !BotStore.sameOrigin(prevApi, nextApi)
                    ctx.llmApi = nextApi
                    if (originChanged) {
                        val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
                        if (sp.getString("llm_key", "").orEmpty().isNotEmpty()) {
                            SecureStore.writePref(sp, "llm_key", "", allowClearBroken = true)
                            keyUnbound = true
                            log("导入变更了接口域名，已解除本机 API Key 绑定（需重新填写）")
                        }
                    }
                } else {
                    log("导入忽略非法 api 字段（保留现有值）")
                }
            }
            if (l.has("model")) {
                val rawModel = l.opt("model")
                if (rawModel is String) ctx.llmModel = rawModel
            }
            if (l.has("vision_model")) {
                val rawVision = l.opt("vision_model")
                if (rawVision is String) ctx.llmVisionModel = rawVision
                else log("导入忽略非法 vision_model 字段（保留现有值）")
            }
            if (l.has("reasoning_effort")) {
                val rawEffort = l.opt("reasoning_effort")
                if (rawEffort is String) ctx.llmReasoningEffort = rawEffort
            }
            // 槽位模型键：缺键不覆盖，非法类型忽略
            val old = !l.has("judge_model") && !l.has("summary_model") &&
                !l.has("search_model") && !l.has("context_window") && !l.has("web_search_enabled")
            if (l.has("judge_model")) {
                val rawJudge = l.opt("judge_model")
                if (rawJudge is String) ctx.llmJudgeModel = rawJudge
                else log("导入忽略非法 judge_model 字段（保留现有值）")
            }
            if (l.has("summary_model")) {
                val rawSummary = l.opt("summary_model")
                if (rawSummary is String) ctx.llmSummaryModel = rawSummary
                else log("导入忽略非法 summary_model 字段（保留现有值）")
            }
            if (l.has("search_model")) {
                val rawSearch = l.opt("search_model")
                if (rawSearch is String) ctx.llmSearchModel = rawSearch
                else log("导入忽略非法 search_model 字段（保留现有值）")
            }
            ctx.llmContextWindow = l.optString("context_window", DEFAULT_CONTEXT_WINDOW)
            // 旧备份没有这两个键：按默认值（偏积极 / 名字命中即回）写，不报错
            ctx.llmJudgeLevel = l.optString("judge_level", "normal")
            ctx.nameHitAsCall = l.optString("name_hit_as_call", "1").trim() != "0"
            ctx.webSearchEnabled = truthy(l.optString("web_search_enabled", "true"), true)
            log(
                "模型配置已写入：" + ctx.llmApi + " / " + ctx.llmModel +
                    "（判定 " + ctx.llmJudgeModel.ifBlank { "同主模型" } +
                    " / 摘要 " + ctx.llmSummaryModel.ifBlank { "同主模型" } +
                    " / 搜索 " + ctx.llmSearchModel.ifBlank { "同主模型" } +
                    " / 判定 " + ctx.llmJudgeLevel +
                    (if (ctx.nameHitAsCall) "（名字命中即回）" else "（名字不算被叫）") +
                    " / 窗口 " + ctx.llmContextWindow +
                    " / 联网 " + (if (ctx.webSearchEnabled) "开" else "关") +
                    (if (old) "；旧备份缺部分槽位键，已保留现有值或按默认处理" else "") +
                    (if (keyUnbound) "；接口域名变化，本机 Key 已解绑" else "；Key 不在备份里，没有改动") +
                    "）"
            )
        }
        if (g.has("running_notification")) {
            val on = g.optBoolean("running_notification", true)
            if (RunNotification.enabled(ctx) != on) RunNotification.set(ctx, on)
        }
        if (g.has("auto_pull")) {
            val on = g.optBoolean("auto_pull", true)
            if (PullBack.autoEnabled(ctx) != on) PullBack.setAutoEnabled(ctx, on)
        }
        RunMode.of(g.optString("mode", "").trim())?.let { m ->
            if (ModeStore.get(ctx) != m) {
                ModeStore.set(ctx, m)
                log("运行模式已写入 " + m.key + "（重启 App 后生效）")
            }
        }
        val tasks = g.opt("tasks")
        if (tasks != null && tasks != JSONObject.NULL) {
            writeOrThrow(File(BotHost.dataDir(ctx), "tasks.json"), asText(tasks))
        }
    }

    // ── 自动备份 / 回滚 ─────────────────────────────────────────────────

    /**
     * 把导入会碰到的文件与全局配置快照整份镜像到 files/backup-auto-<时间戳>/（相对路径不变）。
     * 任一文件复制失败立即抛异常中止导入，避免不完整 manifest 在回滚时误删原文件。
     */
    fun autoBackup(ctx: Context, reason: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var dir = File(ctx.filesDir, AUTO_PREFIX + stamp)
        var seq = 2
        while (dir.exists()) {
            dir = File(ctx.filesDir, AUTO_PREFIX + stamp + "-" + seq)
            seq++
        }
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("建不了备份目录")
        val existed = JSONArray()
        managedPaths(ctx).forEach { rel ->
            val src = File(ctx.filesDir, rel)
            if (!src.isFile) return@forEach
            val dst = File(dir, rel)
            dst.parentFile?.mkdirs()
            try {
                src.copyTo(dst, overwrite = true)
                existed.put(rel)
            } catch (e: Exception) {
                // 复制失败绝不能吞掉：否则 manifest 缺项会导致 rollback 反向删除原文件
                throw IOException("复制 " + rel + " 失败：" + (e.message ?: e.javaClass.simpleName), e)
            }
        }
        val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
        val prefsSnap = JSONObject()
            // 精确保留 prefs 中本地与多来源键的缺键态（JSONObject.NULL 表示原 prefs 无此键），避免回滚误写入默认值覆盖 llm.json
            .put(BotStore.KEY_HTTP_APIS, if (sp.contains(BotStore.KEY_HTTP_APIS)) sp.getString(BotStore.KEY_HTTP_APIS, "[]") else JSONObject.NULL)
            .put("provider", if (sp.contains("provider")) sp.getString("provider", BotStore.DEFAULT_LLM_PROVIDER) else JSONObject.NULL)
            .put("local_model", if (sp.contains("local_model")) sp.getString("local_model", "") else JSONObject.NULL)
            .put("local_model_codex", if (sp.contains("local_model_codex")) sp.getString("local_model_codex", "") else JSONObject.NULL)
            .put("local_model_agy", if (sp.contains("local_model_agy")) sp.getString("local_model_agy", "") else JSONObject.NULL)
            .put("local_timeout_sec", if (sp.contains("local_timeout_sec")) sp.getString("local_timeout_sec", "") else JSONObject.NULL)
            .put("enabled_http", if (sp.contains("enabled_http")) sp.getString("enabled_http", "1") else JSONObject.NULL)
            .put("enabled_codex_local", if (sp.contains("enabled_codex_local")) sp.getString("enabled_codex_local", "0") else JSONObject.NULL)
            .put("enabled_agy_local", if (sp.contains("enabled_agy_local")) sp.getString("enabled_agy_local", "0") else JSONObject.NULL)
            .put("judge_provider", if (sp.contains("judge_provider")) sp.getString("judge_provider", BotStore.SLOT_PROVIDER_INHERIT) else JSONObject.NULL)
            .put("summary_provider", if (sp.contains("summary_provider")) sp.getString("summary_provider", BotStore.SLOT_PROVIDER_INHERIT) else JSONObject.NULL)
            .put("search_llm_provider", if (sp.contains("search_llm_provider")) sp.getString("search_llm_provider", BotStore.SLOT_PROVIDER_INHERIT) else JSONObject.NULL)
            .put("vision_provider", if (sp.contains("vision_provider")) sp.getString("vision_provider", BotStore.SLOT_PROVIDER_INHERIT) else JSONObject.NULL)
            .put("local_quota_limit_percent", if (sp.contains("local_quota_limit_percent")) sp.getString("local_quota_limit_percent", "0") else JSONObject.NULL)
            .put("llm_api", ctx.llmApi)
            .put("llm_model", ctx.llmModel)
            .put("llm_vision_model", ctx.llmVisionModel)
            .put("llm_reasoning_effort", ctx.llmReasoningEffort)
            .put("llm_judge_model", ctx.llmJudgeModel)
            .put("llm_summary_model", ctx.llmSummaryModel)
            .put("llm_search_model", ctx.llmSearchModel)
            .put("llm_context_window", ctx.llmContextWindow)
            .put("llm_judge_level", ctx.llmJudgeLevel)
            .put("name_hit_as_call", ctx.nameHitAsCall)
            .put("web_search_enabled", ctx.webSearchEnabled)
            .put("running_notification", RunNotification.enabled(ctx))
            .put("auto_pull", PullBack.autoEnabled(ctx))
            .put("mode", ModeStore.get(ctx)?.key ?: "")
        writeOrThrow(File(dir, "prefs_snapshot.json"), prefsSnap.toString(2))
        writeOrThrow(
            File(dir, "manifest.json"),
            JSONObject()
                .put("created_at", stamp)
                .put("reason", reason)
                .put("paths", existed)
                .toString(2),
        )
        return dir
    }

    /** 仅保留最近 5 份 files/backup-auto-* 目录，避免长期多次导入造成内部存储无界增长。 */
    private const val MAX_AUTO_BACKUPS = 5

    private fun pruneAutoBackups(ctx: Context, keepDir: File? = null) {
        val keepCanon = keepDir?.let { runCatching { it.canonicalFile }.getOrNull() }
        val dirs = ctx.filesDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(AUTO_PREFIX) }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        var kept = 0
        for (d in dirs) {
            val isProtected = keepCanon != null && runCatching { d.canonicalFile }.getOrNull() == keepCanon
            if (isProtected || kept < MAX_AUTO_BACKUPS) {
                kept++
                continue
            }
            runCatching { d.deleteRecursively() }
        }
    }

    /** 从自动备份回滚：备份里有就拷回去，备份里本来没有（导入新建的）就删掉，同时恢复 prefs 快照 */
    private fun rollback(ctx: Context, dir: File): Boolean {
        val existed = try {
            JSONObject(File(dir, "manifest.json").readText(Charsets.UTF_8)).optJSONArray("paths") ?: JSONArray()
        } catch (e: Exception) {
            return false
        }
        val keep = HashSet<String>()
        for (i in 0 until existed.length()) keep.add(existed.optString(i))
        var ok = true
        keep.forEach { rel ->
            try {
                val dst = File(ctx.filesDir, rel)
                dst.parentFile?.mkdirs()
                File(dir, rel).copyTo(dst, overwrite = true)
            } catch (e: Exception) {
                ok = false
            }
        }
        BotStore.invalidateCache()
        managedPaths(ctx).forEach { rel ->
            if (!keep.contains(rel)) {
                try {
                    val f = File(ctx.filesDir, rel)
                    if (f.isFile) f.delete()
                } catch (e: Exception) {
                }
            }
        }
        val prefsFile = File(dir, "prefs_snapshot.json")
        if (prefsFile.isFile) {
            runCatching {
                val ps = JSONObject(prefsFile.readText(Charsets.UTF_8))
                val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
                val edit = sp.edit()
                if (ps.has(BotStore.KEY_HTTP_APIS)) {
                    if (ps.isNull(BotStore.KEY_HTTP_APIS)) {
                        edit.remove(BotStore.KEY_HTTP_APIS)
                    } else {
                        val v = ps.opt(BotStore.KEY_HTTP_APIS)
                        if (v is String) edit.putString(BotStore.KEY_HTTP_APIS, v)
                    }
                }
                // 精确保留原 prefs 的缺键状态：快照中为 null 表示原 prefs 无此键，回滚时移除而非写默认值
                if (ps.has("provider")) {
                    if (ps.isNull("provider")) {
                        edit.remove("provider")
                    } else {
                        val v = ps.opt("provider")
                        if (v is String) edit.putString("provider", BotStore.normalizeLlmProvider(v))
                    }
                }
                for (localModelKey in listOf("local_model", "local_model_codex", "local_model_agy")) {
                    if (ps.has(localModelKey)) {
                        if (ps.isNull(localModelKey)) {
                            edit.remove(localModelKey)
                        } else {
                            val v = ps.opt(localModelKey)
                            if (v is String) edit.putString(localModelKey, v.trim())
                        }
                    }
                }
                if (ps.has("local_timeout_sec")) {
                    if (ps.isNull("local_timeout_sec")) {
                        edit.remove("local_timeout_sec")
                    } else {
                        val raw = ps.opt("local_timeout_sec")
                        val sec = BotStore.parseStrictLocalTimeout(raw)
                            ?: (raw as? String)?.trim()?.toIntOrNull()
                                ?.takeIf { it in BotStore.MIN_LOCAL_TIMEOUT_SEC..BotStore.MAX_LOCAL_TIMEOUT_SEC }
                        if (sec != null) edit.putString("local_timeout_sec", sec.toString())
                    }
                }
                for (boolKey in listOf("enabled_http", "enabled_codex_local", "enabled_agy_local")) {
                    if (ps.has(boolKey)) {
                        if (ps.isNull(boolKey)) {
                            edit.remove(boolKey)
                        } else {
                            val b = BotStore.parseStrictBool(ps.opt(boolKey))
                            if (b != null) edit.putString(boolKey, if (b) "1" else "0")
                        }
                    }
                }
                for (slotKey in listOf("judge_provider", "summary_provider", "search_llm_provider")) {
                    if (ps.has(slotKey)) {
                        if (ps.isNull(slotKey)) {
                            edit.remove(slotKey)
                        } else {
                            val v = ps.opt(slotKey)
                            if (v is String) edit.putString(slotKey, BotStore.normalizeSlotProvider(v, allowLocal = true))
                        }
                    }
                }
                if (ps.has("vision_provider")) {
                    if (ps.isNull("vision_provider")) {
                        edit.remove("vision_provider")
                    } else {
                        val v = ps.opt("vision_provider")
                        if (v is String) edit.putString("vision_provider", BotStore.normalizeSlotProvider(v, allowLocal = false))
                    }
                }
                if (ps.has("local_quota_limit_percent")) {
                    if (ps.isNull("local_quota_limit_percent")) {
                        edit.remove("local_quota_limit_percent")
                    } else {
                        val raw = ps.opt("local_quota_limit_percent")
                        val pct = BotStore.parseStrictQuotaLimitPercent(raw)
                            ?: (raw as? String)?.trim()?.toIntOrNull()
                                ?.takeIf { it in BotStore.MIN_LOCAL_QUOTA_LIMIT_PERCENT..BotStore.MAX_LOCAL_QUOTA_LIMIT_PERCENT }
                        if (pct != null) edit.putString("local_quota_limit_percent", pct.toString())
                    }
                }
                edit.commit()
                ctx.llmApi = ps.optString("llm_api", ctx.llmApi)
                ctx.llmModel = ps.optString("llm_model", ctx.llmModel)
                ctx.llmVisionModel = ps.optString("llm_vision_model", ctx.llmVisionModel)
                ctx.llmReasoningEffort = ps.optString("llm_reasoning_effort", ctx.llmReasoningEffort)
                ctx.llmJudgeModel = ps.optString("llm_judge_model", ctx.llmJudgeModel)
                ctx.llmSummaryModel = ps.optString("llm_summary_model", ctx.llmSummaryModel)
                if (ps.has("llm_search_model")) {
                    ctx.llmSearchModel = ps.optString("llm_search_model", ctx.llmSearchModel)
                }
                ctx.llmContextWindow = ps.optString("llm_context_window", ctx.llmContextWindow)
                ctx.llmJudgeLevel = ps.optString("llm_judge_level", ctx.llmJudgeLevel)
                ctx.nameHitAsCall = ps.optBoolean("name_hit_as_call", ctx.nameHitAsCall)
                ctx.webSearchEnabled = ps.optBoolean("web_search_enabled", ctx.webSearchEnabled)
                if (ps.has("running_notification")) {
                    val on = ps.optBoolean("running_notification", true)
                    if (RunNotification.enabled(ctx) != on) RunNotification.set(ctx, on)
                }
                if (ps.has("auto_pull")) {
                    val on = ps.optBoolean("auto_pull", true)
                    if (PullBack.autoEnabled(ctx) != on) PullBack.setAutoEnabled(ctx, on)
                }
                RunMode.of(ps.optString("mode", "").trim())?.let { m ->
                    if (ModeStore.get(ctx) != m) ModeStore.set(ctx, m)
                }
            }.onFailure { ok = false }
        }
        BotStore.invalidateCache()
        log(if (ok) "已回滚（files/" + dir.name + "/）" else "回滚完成但有文件没还原（files/" + dir.name + "/）")
        return ok
    }

    /** 归备份管的文件（相对 files/ 的路径） */
    private fun managedPaths(ctx: Context): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(listOf("localbots.json", "localbot/llm.json", "localbot/tasks.json"))
        try {
            BotStore.load(ctx).map { it.appid }.filter { isValidAppid(it) }.forEach { id ->
                BOT_FILES.forEach { out.add("localbot/" + id + "/" + it) }
                BOT_PERSONA_FILES.forEach { out.add("localbot/" + id + "/" + it) }
            }
        } catch (e: Exception) {
        }
        try {
            PersonaAssets.customDir(ctx).listFiles()?.filter { it.isFile }?.forEach {
                out.add("personas/" + it.name)
            }
        } catch (e: Exception) {
        }
        return out.toList()
    }

    // ── 小工具 ─────────────────────────────────────────────────────────

    private fun readUri(ctx: Context, uri: Uri): String {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                total += n
                if (total > MAX_BYTES) throw IllegalStateException("文件超过 " + (MAX_BYTES / 1048576) + "MB")
                buf.write(chunk, 0, n)
            }
            buf.toByteArray()
        } ?: throw IllegalStateException("无法打开该文件（读取流不可用）")
        return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    /** 读成 JSON（Object 或 Array）；读不到 / 不是 JSON 返回 null */
    private fun jsonOf(f: File): Any? {
        if (!f.isFile) return null
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        if (text.isBlank()) return null
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            try {
                JSONArray(text)
            } catch (e2: Exception) {
                text
            }
        }
    }

    /** memory.json 里还剩多少条对话（所有会话加起来） */
    private fun countMemory(v: Any?): Int {
        val o = v as? JSONObject ?: return 0
        var n = 0
        val keys = o.keys()
        while (keys.hasNext()) {
            val x = o.opt(keys.next())
            n += when (x) {
                is JSONArray -> x.length()
                null, JSONObject.NULL -> 0
                else -> 1
            }
        }
        return n
    }

    /** 文件正文：字符串原样，JSON 对象 / 数组按缩进写（两者都能被下次导入读回来） */
    private fun asText(v: Any): String = when (v) {
        is String -> v
        is JSONObject -> v.toString(2)
        is JSONArray -> v.toString(2)
        else -> v.toString()
    }

    /** memory.json 有几个会话（键数），与状态页的「条记忆」同一口径 */
    private fun countSessions(v: Any?): Int = (v as? JSONObject)?.length() ?: 0

    /** 开关值：备份里存的是 "true"/"false" 字符串，也认 "1"/"0"；认不出来就用默认 */
    private fun truthy(raw: String, def: Boolean): Boolean = when (raw.trim().lowercase(Locale.US)) {
        "" -> def
        "1", "true", "on", "yes" -> true
        "0", "false", "off", "no" -> false
        else -> def
    }

    private fun fmtSize(bytes: Int): String = when {
        bytes >= 1048576 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> bytes.toString() + " 字节"
    }

    /** 人格档名：与 PersonaAssets 导入时同一套安全字符（路径分隔符含反斜杠与保留字符换成 _） */
    internal fun safeName(raw: String): String = raw.trim()
        .removePrefix(PersonaAssets.CUSTOM_PREFIX)
        .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('.')
        .take(40)
}
