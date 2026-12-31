package com.wjljh.andbna.local

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 一组 HTTP OpenAI 兼容 API 配置（全局多套并存）。
 *
 * 元数据（id / name / api / model / search / search_base / search_model）存
 * prefs("http_apis") 与 localbot/llm.json("http_apis")；
 * API Key **绝不落 llm.json**，按 id 存 SecureStore/prefs 加密键 "http_api_key_<id>"。
 */
data class HttpApiConfig(
    val id: String,
    val name: String,
    val api: String,
    val model: String,
    /** 联网搜索模式：""（关闭）| "deepseek" | "grok" */
    val search: String = BotStore.HTTP_SEARCH_OFF,
    /** Grok 联网搜索地址（可选，默认 https://api.grok.com/v1/responses） */
    val searchBase: String = "",
    /** Grok 联网搜索模型（可选，默认取本条 model，再默认 grok-4.7） */
    val searchModel: String = "",
) {
    fun toPublicJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("api", api)
        .put("model", model)
        .put("search", BotStore.normalizeHttpApiSearch(search))
        .put("search_base", searchBase.trim())
        .put("search_model", searchModel.trim())
}

/**
 * 本机模式的 bot 清单。
 *
 * 每个 bot 一条：AppID / AppSecret / 人格 / 是否启用。
 * 存在 App 私有目录的 localbots.json 里（和之前的 prefs 分开，
 * 因为要存多条记录；旧的单条 prefs 会在首次读取时自动迁移过来）。
 */
data class LocalBot(
    val appid: String,
    val secret: String = "",
    val persona: String = "",
    val enabled: Boolean = false,
    /** 显示名：给这个 bot 起个好记的名字，空则回落到 AppID */
    val name: String = "",
    /** 是否沿用全局的模型配置（与五个 per-bot 来源字段同步：全为 "inherit" 时为 true） */
    val useGlobalLlm: Boolean = true,
    /** 本 bot 独立选择的主回复来源：inherit | http:<id> | codex-local | agy-local */
    val llmSource: String = BotStore.SLOT_PROVIDER_INHERIT,
    /** 本 bot 四个槽位独立来源：inherit | http:<id> | codex-local | agy-local | off */
    val llmJudgeSource: String = BotStore.SLOT_PROVIDER_INHERIT,
    val llmSummarySource: String = BotStore.SLOT_PROVIDER_INHERIT,
    val llmSearchSource: String = BotStore.SLOT_PROVIDER_INHERIT,
    val llmVisionSource: String = BotStore.SLOT_PROVIDER_INHERIT,
    /** 回复判定三档覆盖："" = 跟随全局 / conservative / normal / eager（键名 judge_level_override） */
    val judgeLevelOverride: String = "",
    /** 本 bot 的回复延迟（毫秒）：0 = 用全局（键名 reply_delay_min_ms / reply_delay_max_ms） */
    val replyDelayMinMs: Int = 0,
    val replyDelayMaxMs: Int = 0,
    /** 原密文解不开：落盘必须原样写回 [secretRaw]，避免任何保存把密文覆盖成空串 */
    val secretBroken: Boolean = false,
    /** 落盘时的原始密文（enc:v1:…）：用于解不开或加密失败时保底 */
    val secretRaw: String = "",
) {
    val title: String get() = name.ifBlank { appid }

    /** 只要主回复或任一槽位不是 inherit，即视为本 bot 有独立来源分配。 */
    val hasCustomLlmConfig: Boolean
        get() = llmSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmJudgeSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmSummarySource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmSearchSource != BotStore.SLOT_PROVIDER_INHERIT ||
            llmVisionSource != BotStore.SLOT_PROVIDER_INHERIT

    /** 落盘一律加密：业务代码用的 [secret] 始终是明文，加密只发生在这里 */
    fun toJson(fallbackRaw: String = ""): JSONObject {
        val storedSecret = when {
            secretBroken -> secretRaw
            secret.isEmpty() -> ""
            else -> SecureStore.encryptOrNull(secret) ?: run {
                // 密钥库不可用时拒绝降级明文，优先保住已有密文不被写空
                val keep = secretRaw.takeIf { SecureStore.isEncrypted(it) }
                    ?: fallbackRaw.takeIf { SecureStore.isEncrypted(it) }
                if (keep != null) {
                    Log.w("BotStore", "bot $appid 密钥加密失败，保留原有密文")
                    keep
                } else {
                    Log.w("BotStore", "bot $appid 密钥加密失败且无原有密文，暂写空串（不落明文）")
                    ""
                }
            }
        }
        return JSONObject()
            .put("appid", appid)
            .put("secret", storedSecret)
            .put("persona", persona)
            .put("enabled", enabled)
            .put("name", name)
            .put("use_global_llm", !hasCustomLlmConfig)
            .put("llm_source", llmSource)
            .put("llm_judge_source", llmJudgeSource)
            .put("llm_summary_source", llmSummarySource)
            .put("llm_search_source", llmSearchSource)
            .put("llm_vision_source", llmVisionSource)
            // Bot 互聊：每 bot 的判定覆盖 + 延迟覆盖（0 = 用全局）
            .put("judge_level_override", judgeLevelOverride)
            .put("reply_delay_min_ms", replyDelayMinMs)
            .put("reply_delay_max_ms", replyDelayMaxMs)
    }

    companion object {
        fun from(j: JSONObject): LocalBot {
            val raw = j.optString("secret")
            val encrypted = SecureStore.isEncrypted(raw)
            val decrypted = if (encrypted) SecureStore.decryptOrNull(raw) else raw
            val broken = encrypted && decrypted == null
            val normSource = BotStore.normalizeBotLlmSource(j.optString("llm_source", ""))
            val normJudge = BotStore.normalizeSlotProvider(j.optString("llm_judge_source", ""), allowLocal = true)
            val normSummary = BotStore.normalizeSlotProvider(j.optString("llm_summary_source", ""), allowLocal = true)
            val normSearch = BotStore.normalizeSlotProvider(j.optString("llm_search_source", ""), allowLocal = true)
            val normVision = BotStore.normalizeSlotProvider(j.optString("llm_vision_source", ""), allowLocal = true)
            val hasCustom = normSource != BotStore.SLOT_PROVIDER_INHERIT ||
                normJudge != BotStore.SLOT_PROVIDER_INHERIT ||
                normSummary != BotStore.SLOT_PROVIDER_INHERIT ||
                normSearch != BotStore.SLOT_PROVIDER_INHERIT ||
                normVision != BotStore.SLOT_PROVIDER_INHERIT
            return LocalBot(
                appid = j.optString("appid"),
                // 旧明文没有前缀，原样读出；BotStore.load 负责在密钥库可用时加密写回
                secret = decrypted.orEmpty(),
                persona = j.optString("persona"),
                enabled = j.optBoolean("enabled"),
                name = j.optString("name"),
                useGlobalLlm = !hasCustom,
                llmSource = normSource,
                llmJudgeSource = normJudge,
                llmSummarySource = normSummary,
                llmSearchSource = normSearch,
                llmVisionSource = normVision,
                judgeLevelOverride = normJudge(j.optString("judge_level_override")),
                replyDelayMinMs = j.optInt("reply_delay_min_ms", 0).coerceAtLeast(0),
                replyDelayMaxMs = j.optInt("reply_delay_max_ms", 0).coerceAtLeast(0),
                secretBroken = broken,
                secretRaw = if (encrypted) raw else "",
            )
        }

        /** 脏值一律当「跟随全局」：Python 侧也只认这三个字面值 */
        fun normJudge(raw: String): String = raw.trim().lowercase()
            .let { if (it in setOf("conservative", "normal", "eager")) it else "" }
    }
}

object BotStore {

    private const val TAG = "BotStore"

    private val storeLock = Any()

    /** 保护 localbot/llm.json 的读改写互斥，防止 SettingsPage / ModelConfigScreen / BotService 并发丢更新。 */
    private val llmJsonLock = Any()

    private data class LoadCache(
        val path: String,
        val mtime: Long,
        val size: Long,
        val bots: List<LocalBot>,
    )

    @Volatile
    private var loadCache: LoadCache? = null

    internal fun invalidateCache() {
        synchronized(storeLock) { loadCache = null }
    }

    /** 「群里自动接话」按 bot 覆盖的落盘键（值 = {appid: "1"/"0"}，缺键 = 跟随全局）。 */
    const val KEY_AUTOCHAT_OVERRIDE = "group_autochat_override"

    private fun file(filesDir: File): File = File(filesDir, "localbots.json")

    /** 上一份写好过的清单（坏文件时用它顶上）。 */
    private fun bakFile(filesDir: File): File = File(filesDir, "localbots.json.bak")

    private data class RosterRead(
        val bots: List<LocalBot>,
        val hadPlaintext: Boolean,
        val hasAnySecret: Boolean,
    )

    private data class RawSnapshot(
        val text: String,
        val rawSecretsByAppid: Map<String, String>,
        val hasAnySecret: Boolean,
    )

    // 不触发加解密，只检验现有文件是否可解析且含非空 secret，供写前轮转 .bak 与加密失败保底
    private fun inspectRawFile(f: File): RawSnapshot? {
        if (!f.isFile) return null
        val txt = try {
            f.readText()
        } catch (_: Exception) {
            return null
        }
        if (txt.isBlank()) return null
        return try {
            val arr = JSONArray(txt)
            val secrets = HashMap<String, String>()
            var anySecret = false
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val raw = o.optString("secret")
                if (raw.isNotBlank()) {
                    anySecret = true
                    val id = o.optString("appid")
                    if (id.isNotBlank()) secrets[id] = raw
                }
            }
            RawSnapshot(txt, secrets, anySecret)
        } catch (_: Exception) {
            null
        }
    }

    /** 解析一份清单；文件不存在 / 空 / 解析失败 / 全是 NUL → null（视为不可用）。 */
    private fun readRoster(f: File): RosterRead? {
        if (!f.isFile) return null
        val txt = try {
            f.readText()
        } catch (_: Exception) {
            return null
        }
        if (txt.isBlank()) return null
        return try {
            val arr = JSONArray(txt)
            val out = ArrayList<LocalBot>()
            var plain = false
            var anySecret = false
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val raw = o.optString("secret")
                if (raw.isNotEmpty() && !SecureStore.isEncrypted(raw)) plain = true
                if (raw.isNotBlank()) anySecret = true
                out.add(LocalBot.from(o))
            }
            RosterRead(out, plain, anySecret)
        } catch (_: Exception) {
            null
        }
    }

    /** 自动备份目录里的清单按时间倒序（backup-auto-YYYYMMDD-HHMMSS 名字可直接按字典序比）。 */
    private fun backupRosters(filesDir: File): List<File> {
        val dirs = filesDir.listFiles { f -> f.isDirectory && f.name.startsWith("backup-auto-") }
            ?: return emptyList()
        return dirs.sortedByDescending { it.name }
            .map { File(it, "localbots.json") }
            .filter { it.isFile }
    }

    internal fun loadFromDir(filesDir: File): List<LocalBot> = synchronized(storeLock) {
        val f = file(filesDir)
        if (f.isFile) {
            val cached = loadCache
            if (cached != null &&
                cached.path == f.absolutePath &&
                cached.mtime == f.lastModified() &&
                cached.size == f.length()
            ) {
                return@synchronized ArrayList(cached.bots)
            }
        }
        val primary = readRoster(f)
        var chosen = primary
        var recovered = false

        if (primary == null) {
            // 主文件损坏或缺失时，按 .bak → 最新 backup-auto-* 寻找可用副本
            val sources = ArrayList<File>()
            sources.add(bakFile(filesDir))
            sources.addAll(backupRosters(filesDir))
            var firstParseable: RosterRead? = null
            var withSecret: RosterRead? = null
            for (src in sources) {
                val r = readRoster(src) ?: continue
                if (firstParseable == null) firstParseable = r
                if (r.hasAnySecret) {
                    withSecret = r
                    break
                }
            }
            if (withSecret != null) {
                chosen = withSecret
                recovered = true
            } else if (firstParseable != null) {
                chosen = firstParseable
                recovered = true
            }
        } else if (primary.bots.isNotEmpty() && !primary.hasAnySecret) {
            // 仅按同 AppID 交集定向补回缺失密钥，绝不整表用旧 .bak 覆写替换导入或新建的无密钥新清单
            val needIds = primary.bots.map { it.appid }.filter { it.isNotBlank() }.toSet()
            val backupById = HashMap<String, LocalBot>()
            var backupHadPlaintext = false
            val sources = ArrayList<File>()
            sources.add(bakFile(filesDir))
            sources.addAll(backupRosters(filesDir))
            for (src in sources) {
                val r = readRoster(src) ?: continue
                if (!r.hasAnySecret) continue
                for (b in r.bots) {
                    if (b.appid in needIds && b.appid !in backupById && (b.secret.isNotBlank() || b.secretBroken)) {
                        backupById[b.appid] = b
                        if (r.hadPlaintext) backupHadPlaintext = true
                    }
                }
                if (backupById.size == needIds.size) break
            }
            if (backupById.isNotEmpty()) {
                val patched = primary.bots.map { b ->
                    val hit = backupById[b.appid]
                    if (hit != null && b.secret.isBlank() && !b.secretBroken) {
                        b.copy(
                            secret = hit.secret,
                            secretBroken = hit.secretBroken,
                            secretRaw = hit.secretRaw,
                        )
                    } else {
                        b
                    }
                }
                chosen = RosterRead(
                    bots = patched,
                    hadPlaintext = primary.hadPlaintext || backupHadPlaintext,
                    hasAnySecret = true,
                )
                recovered = true
            }
        }

        val out = ArrayList<LocalBot>(chosen?.bots.orEmpty())
        val hadPlaintext = chosen?.hadPlaintext ?: false
        val canEncryptPlaintext = !hadPlaintext || out.all { b ->
            b.secretBroken || b.secret.isEmpty() || SecureStore.encryptOrNull(b.secret) != null
        }
        if (recovered && canEncryptPlaintext) {
            saveToDir(filesDir, out)
        } else if (hadPlaintext && canEncryptPlaintext) {
            // 旧明文只在密钥库能加密时回写，避免密钥库不可用时把明文写空
            saveToDir(filesDir, out)
        } else if (hadPlaintext) {
            Log.w(TAG, "密钥库当前不可用，暂缓旧明文加密回写")
        }
        // 文件正常且无待重试的损坏密文/明文迁移时缓存结果，避免 StatusPage 高频轮询反复触发 TEE 解密
        if (f.isFile && !hadPlaintext && out.none { it.secretBroken }) {
            loadCache = LoadCache(f.absolutePath, f.lastModified(), f.length(), out.toList())
        }
        out
    }

    fun load(ctx: Context): List<LocalBot> = synchronized(storeLock) {
        val out = ArrayList<LocalBot>(loadFromDir(ctx.filesDir))
        // 从旧版单条 prefs 迁移一次
        if (out.isEmpty()) {
            val sp = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
            val id = sp.getString("local_appid", "").orEmpty()
            // 旧版 flat prefs 里的密钥也是明文：读出来顺手加密写回，再搬进 localbots.json
            val sec = SecureStore.readPref(sp, "local_secret")
            if (id.isNotBlank()) {
                out.add(
                    LocalBot(
                        appid = id.trim(),
                        secret = sec.trim(),
                        persona = PersonaAssets.selected(ctx),
                        enabled = true,
                    )
                )
                save(ctx, out)
            }
        }
        out
    }

    internal fun saveToDir(
        filesDir: File,
        bots: List<LocalBot>,
        clearStaleBackup: Boolean = false,
    ): Boolean = synchronized(storeLock) {
        loadCache = null
        val main = file(filesDir)
        val bak = bakFile(filesDir)
        val existing = inspectRawFile(main)
        val newHasSecret = bots.any { it.secret.isNotBlank() || it.secretBroken }
        val newIds = bots.map { it.appid }.filter { it.isNotBlank() }.toSet()
        val overlapsExistingSecret = existing != null && existing.rawSecretsByAppid.keys.any { it in newIds }
        if (clearStaleBackup && !newHasSecret && !overlapsExistingSecret) {
            // 替换模式导入全新无密钥清单时清掉陈旧 .bak，避免后续误恢复旧清单
            runCatching { if (bak.exists()) bak.delete() }
        } else if (existing != null && existing.hasAnySecret) {
            // 写新内容前，只把「上一份可解析且至少有一条非空 secret」的旧主文件复制到 .bak，
            // 绝不把刚写的新内容写进 .bak，也绝不用全空主文件覆盖 .bak 里的好副本
            AtomicFile.write(bak, existing.text)
        }
        val arr = JSONArray()
        val rawById = existing?.rawSecretsByAppid.orEmpty()
        bots.forEach { arr.put(it.toJson(fallbackRaw = rawById[it.appid].orEmpty())) }
        val text = arr.toString(2)
        val ok = AtomicFile.write(main, text)
        loadCache = null
        ok
    }

    fun save(ctx: Context, bots: List<LocalBot>, clearStaleBackup: Boolean = false): Boolean =
        saveToDir(ctx.filesDir, bots, clearStaleBackup)

    fun upsert(ctx: Context, bot: LocalBot) = synchronized(storeLock) {
        val list = load(ctx).toMutableList()
        val idx = list.indexOfFirst { it.appid == bot.appid }
        if (idx >= 0) {
            val prev = list[idx]
            // 调用方留空 secret 表示不改：旧记录原密文损坏时必须继续保留密文，避免添加页等路径覆盖成空串
            val merged = if (prev.secretBroken && bot.secret.isBlank() && !bot.secretBroken) {
                bot.copy(secretBroken = true, secretRaw = prev.secretRaw)
            } else {
                bot
            }
            list[idx] = merged
        } else {
            list.add(bot)
        }
        save(ctx, list)
        Unit
    }

    fun remove(ctx: Context, appid: String) = synchronized(storeLock) {
        val next = load(ctx).filter { it.appid != appid }
        save(ctx, next, clearStaleBackup = next.isEmpty())
        Unit
    }

    fun setEnabled(ctx: Context, appid: String, enabled: Boolean) = synchronized(storeLock) {
        val list = load(ctx).map { if (it.appid == appid) it.copy(enabled = enabled) else it }
        save(ctx, list)
        Unit
    }

    fun setPersona(ctx: Context, appid: String, persona: String) = synchronized(storeLock) {
        val list = load(ctx).map { if (it.appid == appid) it.copy(persona = persona) else it }
        save(ctx, list)
        Unit
    }

    /**
     * 交给 Python 的启动清单（只含启用的）。
     *
     * 这里必须是**明文** secret：这是进程内交接，不落盘；如果直接把 toJson()（密文）
     * 丢过去，botpy 会拿着 enc:v1:… 去登录，平台回 100016 invalid appid or secret。
     */
    fun enabledJson(ctx: Context): String {
        val arr = JSONArray()
        load(ctx).filter { it.enabled }.forEach { b ->
            arr.put(
                JSONObject()
                    .put("appid", b.appid)
                    .put("secret", b.secret)
                    .put("persona", b.persona)
                    .put("enabled", b.enabled)
                    .put("name", b.name)
                    .put("use_global_llm", !b.hasCustomLlmConfig)
                    .put("llm_source", b.llmSource)
                    .put("llm_judge_source", b.llmJudgeSource)
                    .put("llm_summary_source", b.llmSummarySource)
                    .put("llm_search_source", b.llmSearchSource)
                    .put("llm_vision_source", b.llmVisionSource)
                    // 每 bot 的判定 / 延迟覆盖（"" 与 0 = 用全局），Python 侧按 bot 现读
                    .put("judge_level_override", b.judgeLevelOverride)
                    .put("reply_delay_min_ms", b.replyDelayMinMs)
                    .put("reply_delay_max_ms", b.replyDelayMaxMs)
            )
        }
        return arr.toString()
    }

    fun selectedAppid(ctx: Context): String =
        ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
            .getString("selected_bot", "").orEmpty()

    fun selectAppid(ctx: Context, appid: String) {
        ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
            .edit().putString("selected_bot", appid).apply()
    }

    // ── 模型配置（全局一份，所有 bot 共用）──

    private fun sp(ctx: Context) = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    var Context.llmKey: String
        get() = SecureStore.readPref(sp(this), "llm_key")
        set(v) {
            SecureStore.writePref(sp(this), "llm_key", v)
        }

    var Context.llmApi: String
        get() = sp(this).getString("llm_api", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_api", v.trim()).apply()
        }

    /** 模型来源默认值：HTTP OpenAI 兼容接口（旧值，兼容解析时视作第一个 HTTP 配置）。 */
    const val DEFAULT_LLM_PROVIDER = "http"

    /** 多 HTTP API 来源统一前缀（如 http:http-1）。 */
    const val HTTP_SOURCE_PREFIX = "http:"

    /** 槽位来源特殊值：跟随主来源 / 关闭。 */
    const val SLOT_PROVIDER_INHERIT = "inherit"
    const val SLOT_PROVIDER_OFF = "off"

    /** prefs 里保存 HTTP API 配置数组的键名（不含 key）。 */
    const val KEY_HTTP_APIS = "http_apis"

    /** 单条 HTTP API 配置的联网搜索取值：""（关闭）| "deepseek" | "grok"。 */
    const val HTTP_SEARCH_OFF = ""
    const val HTTP_SEARCH_DEEPSEEK = "deepseek"
    const val HTTP_SEARCH_GROK = "grok"

    /** 归一化单条 HTTP API 的联网搜索模式，非法或缺失统一为 ""（关闭）。 */
    fun normalizeHttpApiSearch(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
        HTTP_SEARCH_DEEPSEEK -> HTTP_SEARCH_DEEPSEEK
        HTTP_SEARCH_GROK -> HTTP_SEARCH_GROK
        else -> HTTP_SEARCH_OFF
    }

    /** 一次性旧配置（单套 api/key/model → http_apis）迁移及遮罩动画完成标记。 */
    const val KEY_HTTP_APIS_MIGRATED = "http_apis_migration_v1_done"

    /** 若后台服务先于 UI 完成了旧配置数据迁移，记录此标记让 UI 补播一次迁移遮罩动画。 */
    private const val KEY_HTTP_APIS_MIGRATION_PENDING_UI = "http_apis_migration_pending_ui"

    /** HTTP API id 合法格式（如 http-1、http-2）。 */
    private val VALID_HTTP_ID_RE = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    private val HTTP_NUM_RE = Regex("^http-(\\d+)$")

    /** 判断来源值是否为 HTTP（含旧值 "http" 与新值 "http:<id>"）。 */
    fun isHttpSource(raw: String?): Boolean {
        val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return norm == DEFAULT_LLM_PROVIDER ||
            (norm.startsWith(HTTP_SOURCE_PREFIX) && isValidHttpApiId(norm.removePrefix(HTTP_SOURCE_PREFIX)))
    }

    /** 判断来源值是否为本地 CLI（codex-local / agy-local）。 */
    fun isLocalSource(raw: String?): Boolean {
        val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return norm == LocalCliRunner.PROVIDER_CODEX || norm == LocalCliRunner.PROVIDER_AGY
    }

    /** 校验 HTTP API id 是否合法。 */
    fun isValidHttpApiId(id: String?): Boolean {
        val clean = id?.trim()?.lowercase(Locale.US).orEmpty()
        return clean.isNotEmpty() && VALID_HTTP_ID_RE.matches(clean)
    }

    /** 提取 "http:<id>" 中的 id；旧值 "http" 或非 HTTP 返回 null。 */
    fun httpIdOf(raw: String?): String? {
        val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (!norm.startsWith(HTTP_SOURCE_PREFIX)) return null
        val id = norm.removePrefix(HTTP_SOURCE_PREFIX).trim()
        return id.takeIf { isValidHttpApiId(it) }
    }

    /** 构造标准 HTTP 来源值 "http:<id>"。 */
    fun httpSourceValue(id: String): String = HTTP_SOURCE_PREFIX + id.trim().lowercase(Locale.US)

    /** 某条 HTTP API 的加密密钥在 SharedPreferences 中的键名。 */
    const val HTTP_KEY_PREF_PREFIX = "http_api_key_"

    /** 某条 HTTP API 密钥绑定的 origin（scheme://host:port）在 SharedPreferences 中的键名。 */
    const val HTTP_ORIGIN_PREF_PREFIX = "http_api_origin_"

    /** 旧全局 llm_key 绑定的 origin（scheme://host:port）。 */
    const val KEY_LLM_KEY_ORIGIN = "llm_key_origin"

    fun httpKeyPrefName(id: String): String = HTTP_KEY_PREF_PREFIX + id.trim().lowercase(Locale.US)

    fun httpKeyOriginPrefName(id: String): String = HTTP_ORIGIN_PREF_PREFIX + id.trim().lowercase(Locale.US)

    /** 本地 CLI 默认超时与合法区间（秒），与 LocalCliRunner 同一口径。 */
    const val DEFAULT_LOCAL_TIMEOUT_SEC = 60
    const val MIN_LOCAL_TIMEOUT_SEC = 5
    const val MAX_LOCAL_TIMEOUT_SEC = 600

    /** 本地 CLI 5 小时窗口额度上限默认值与合法区间（0 = 不限，0~100）。 */
    const val DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT = 0
    const val MIN_LOCAL_QUOTA_LIMIT_PERCENT = 0
    const val MAX_LOCAL_QUOTA_LIMIT_PERCENT = 100

    /** 归一化模型来源值：支持 http:<id> / http（映射为首个 HTTP 配置） / codex-local / agy-local。 */
    fun normalizeLlmProvider(raw: String?, httpApis: List<HttpApiConfig> = emptyList()): String {
        val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
        val firstHttp = httpApis.firstOrNull()?.let { httpSourceValue(it.id) } ?: DEFAULT_LLM_PROVIDER
        return when {
            norm == LocalCliRunner.PROVIDER_CODEX -> LocalCliRunner.PROVIDER_CODEX
            norm == LocalCliRunner.PROVIDER_AGY -> LocalCliRunner.PROVIDER_AGY
            norm.startsWith(HTTP_SOURCE_PREFIX) -> {
                val id = norm.removePrefix(HTTP_SOURCE_PREFIX).trim()
                if (isValidHttpApiId(id)) httpSourceValue(id) else firstHttp
            }
            norm == DEFAULT_LLM_PROVIDER -> firstHttp
            else -> firstHttp
        }
    }

    /**
     * 归一化槽位来源值：支持 inherit / http:<id> / http / codex-local / agy-local / off。
     * 与 Python 侧 _provider_for 同一口径：
     * - 仅 null（缺键）/ 空串 / 显式 "inherit" 允许继承；
     * - [allowLocal] 为 false 时，本地来源统一视为 off；
     * - 其余未知值一律按 "off" 处理（绝不回落成 inherit）。
     */
    fun normalizeSlotProvider(
        raw: String?,
        allowLocal: Boolean = true,
        httpApis: List<HttpApiConfig> = emptyList(),
    ): String {
        val norm = raw?.trim()?.lowercase(Locale.US)
        val firstHttp = httpApis.firstOrNull()?.let { httpSourceValue(it.id) } ?: DEFAULT_LLM_PROVIDER
        return when {
            norm.isNullOrEmpty() || norm == SLOT_PROVIDER_INHERIT -> SLOT_PROVIDER_INHERIT
            norm == DEFAULT_LLM_PROVIDER -> firstHttp
            norm.startsWith(HTTP_SOURCE_PREFIX) -> {
                val id = norm.removePrefix(HTTP_SOURCE_PREFIX).trim()
                if (isValidHttpApiId(id)) httpSourceValue(id) else SLOT_PROVIDER_OFF
            }
            norm == SLOT_PROVIDER_OFF -> SLOT_PROVIDER_OFF
            norm == LocalCliRunner.PROVIDER_CODEX ->
                if (allowLocal) LocalCliRunner.PROVIDER_CODEX else SLOT_PROVIDER_OFF
            norm == LocalCliRunner.PROVIDER_AGY ->
                if (allowLocal) LocalCliRunner.PROVIDER_AGY else SLOT_PROVIDER_OFF
            else -> SLOT_PROVIDER_OFF
        }
    }

    /** 归一化每 bot 的 llm_source：inherit | http:<id> | http | codex-local | agy-local。 */
    fun normalizeBotLlmSource(raw: String?, httpApis: List<HttpApiConfig> = emptyList()): String {
        val norm = raw?.trim()?.lowercase(Locale.US)
        val firstHttp = httpApis.firstOrNull()?.let { httpSourceValue(it.id) } ?: DEFAULT_LLM_PROVIDER
        return when {
            norm.isNullOrEmpty() || norm == SLOT_PROVIDER_INHERIT -> SLOT_PROVIDER_INHERIT
            norm == DEFAULT_LLM_PROVIDER -> firstHttp
            norm.startsWith(HTTP_SOURCE_PREFIX) -> {
                val id = norm.removePrefix(HTTP_SOURCE_PREFIX).trim()
                if (isValidHttpApiId(id)) httpSourceValue(id) else SLOT_PROVIDER_INHERIT
            }
            norm == LocalCliRunner.PROVIDER_CODEX -> LocalCliRunner.PROVIDER_CODEX
            norm == LocalCliRunner.PROVIDER_AGY -> LocalCliRunner.PROVIDER_AGY
            else -> SLOT_PROVIDER_INHERIT
        }
    }

    /** 解析 JSONArray 或 JSON 文本为去重、合法的 [HttpApiConfig] 列表（绝不读取/保留 key）。 */
    fun parseHttpApisJson(raw: Any?): List<HttpApiConfig> {
        val arr = when (raw) {
            is JSONArray -> raw
            is String -> runCatching {
                val t = raw.trim()
                if (t.isEmpty()) null else JSONArray(t)
            }.getOrNull()
            else -> null
        } ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<HttpApiConfig>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim().lowercase(Locale.US)
            if (!isValidHttpApiId(id) || !seen.add(id)) continue
            val name = o.optString("name", "").trim().ifBlank { defaultHttpApiName(id) }
            val api = o.optString("api", "").trim()
            val model = o.optString("model", "").trim()
            val search = normalizeHttpApiSearch(o.optString("search", ""))
            val searchBase = o.optString("search_base", "").trim()
            val searchModel = o.optString("search_model", "").trim()
            out.add(
                HttpApiConfig(
                    id = id,
                    name = name,
                    api = api,
                    model = model,
                    search = search,
                    searchBase = searchBase,
                    searchModel = searchModel,
                )
            )
        }
        return out
    }

    private fun defaultHttpApiName(id: String): String {
        val m = HTTP_NUM_RE.matchEntire(id.trim().lowercase(Locale.US))
        return if (m != null) "HTTP API-${m.groupValues[1]}" else id
    }

    /** 将 [HttpApiConfig] 列表序列化为公开 JSONArray（不含 key）。 */
    fun httpApisToJsonArray(apis: List<HttpApiConfig>): JSONArray {
        val arr = JSONArray()
        apis.forEach { arr.put(it.toPublicJson()) }
        return arr
    }

    /** 计算下一个自增 HTTP API id（http-1, http-2, ...）。 */
    fun nextHttpApiId(apis: List<HttpApiConfig>): String {
        var maxNum = 0
        val used = HashSet<String>()
        apis.forEach { item ->
            val low = item.id.trim().lowercase(Locale.US)
            used.add(low)
            val m = HTTP_NUM_RE.matchEntire(low)
            if (m != null) {
                val n = m.groupValues[1].toIntOrNull() ?: 0
                if (n > maxNum) maxNum = n
            }
        }
        var next = maxNum + 1
        while ("http-$next" in used) next++
        return "http-$next"
    }

    /** 根据下一个 id 生成默认名字（如 HTTP API-1），如撞名则继续递增。 */
    fun nextHttpApiName(apis: List<HttpApiConfig>): String {
        val id = nextHttpApiId(apis)
        val existingNames = apis.map { it.name.trim() }.toSet()
        var candidate = defaultHttpApiName(id)
        if (candidate !in existingNames) return candidate
        var n = (HTTP_NUM_RE.matchEntire(id)?.groupValues?.get(1)?.toIntOrNull() ?: 1) + 1
        while ("HTTP API-$n" in existingNames) n++
        return "HTTP API-$n"
    }

    private fun readLegacyJsonPlainKey(existing: JSONObject?): String {
        val raw = (existing?.opt("key") as? String)?.trim().orEmpty()
        return if (raw.isEmpty() || raw == BackupIO.PLACEHOLDER) "" else raw
    }

    private fun findStoredHttpApi(
        prefs: android.content.SharedPreferences,
        ctx: Context,
        cleanId: String,
    ): HttpApiConfig? {
        val apis = if (prefs.contains(KEY_HTTP_APIS)) {
            parseHttpApisJson(prefs.getString(KEY_HTTP_APIS, ""))
        } else {
            val existing = readLlmJsonFile(ctx)
            if (existing != null && existing.has(KEY_HTTP_APIS) && !existing.isNull(KEY_HTTP_APIS)) {
                parseHttpApisJson(existing.opt(KEY_HTTP_APIS))
            } else {
                emptyList()
            }
        }
        return apis.firstOrNull { it.id == cleanId }
    }

    /**
     * 读取指定 HTTP API 的加密密钥状态（区分「为空」与「原密文暂解不开」），并严格校验 origin 绑定：
     * - 密钥仅在与绑定 origin（scheme://host:port）完全一致时可用；
     * - http-1 回读旧全局 llm_key 时同样校验 origin，且仅在未独立存储 http_api_key_http-1 且存在配置时生效。
     */
    fun readHttpApiKeyState(
        ctx: Context,
        id: String,
        expectedApi: String? = null,
    ): SecureStore.PrefState = synchronized(llmJsonLock) {
        val clean = id.trim().lowercase(Locale.US)
        if (!isValidHttpApiId(clean)) return@synchronized SecureStore.PrefState("", false)
        val prefs = sp(ctx)
        val prefKey = httpKeyPrefName(clean)
        val originPrefKey = httpKeyOriginPrefName(clean)
        val storedConfig = findStoredHttpApi(prefs, ctx, clean)
        val targetApi = expectedApi?.trim()?.ifBlank { null } ?: storedConfig?.api
        val targetOrigin = extractOrigin(targetApi)

        if (prefs.contains(prefKey)) {
            val raw = prefs.getString(prefKey, "").orEmpty()
            if (raw.isEmpty()) return@synchronized SecureStore.PrefState("", false)
            if (targetOrigin == null) return@synchronized SecureStore.PrefState("", false)
            val boundOrigin = prefs.getString(originPrefKey, "").orEmpty().trim()
            if (boundOrigin.isNotEmpty()) {
                if (boundOrigin != targetOrigin) {
                    return@synchronized SecureStore.PrefState("", false)
                }
            } else {
                // 兼容老版本写入但尚未落 origin 侧车的键：仅当当前已存同 id 配置的 origin 与目标一致时放行并补写
                val storedOrigin = extractOrigin(storedConfig?.api)
                if (storedOrigin == null || storedOrigin != targetOrigin) {
                    return@synchronized SecureStore.PrefState("", false)
                }
                if (clean == "http-1") {
                    val legacyOrigin = prefs.getString(KEY_LLM_KEY_ORIGIN, "").orEmpty().trim()
                    if (legacyOrigin.isNotEmpty() && legacyOrigin != targetOrigin) {
                        return@synchronized SecureStore.PrefState("", false)
                    }
                }
                prefs.edit().putString(originPrefKey, targetOrigin).apply()
            }
            return@synchronized SecureStore.readPrefState(prefs, prefKey)
        }
        // 兼容升级兜底：尚未复制密钥时，http-1 仅在 origin 严格匹配且配置存在时允许回退读旧全局 llm_key
        if (clean == "http-1" && prefs.contains("llm_key") && targetOrigin != null) {
            if (prefs.contains(KEY_HTTP_APIS) && storedConfig == null) {
                return@synchronized SecureStore.PrefState("", false)
            }
            val rawLegacy = prefs.getString("llm_key", "").orEmpty()
            if (rawLegacy.isEmpty()) return@synchronized SecureStore.PrefState("", false)
            val legacyOrigin = prefs.getString(KEY_LLM_KEY_ORIGIN, "").orEmpty().trim()
                .ifEmpty { extractOrigin(prefs.getString("llm_api", "")).orEmpty() }
            if (legacyOrigin.isEmpty() || legacyOrigin != targetOrigin) {
                return@synchronized SecureStore.PrefState("", false)
            }
            return@synchronized SecureStore.readPrefState(prefs, "llm_key")
        }
        SecureStore.PrefState("", false)
    }

    fun readHttpApiKey(ctx: Context, id: String, expectedApi: String? = null): String =
        readHttpApiKeyState(ctx, id, expectedApi).plain

    fun writeHttpApiKey(
        ctx: Context,
        id: String,
        key: String,
        api: String? = null,
        allowClearBroken: Boolean = false,
    ) = synchronized(llmJsonLock) {
        val clean = id.trim().lowercase(Locale.US)
        if (!isValidHttpApiId(clean)) return@synchronized
        val prefs = sp(ctx)
        val prefKey = httpKeyPrefName(clean)
        val originPrefKey = httpKeyOriginPrefName(clean)
        val trimmed = key.trim()
        SecureStore.writePref(prefs, prefKey, trimmed, allowClearBroken = allowClearBroken)
        val storedAfter = prefs.getString(prefKey, "").orEmpty()
        val edit = prefs.edit()
        if (storedAfter.isEmpty()) {
            edit.remove(originPrefKey)
        } else if (trimmed.isNotEmpty()) {
            val resolvedApi = api?.trim()?.ifBlank { null } ?: findStoredHttpApi(prefs, ctx, clean)?.api
            val origin = extractOrigin(resolvedApi).orEmpty()
            if (origin.isNotEmpty()) {
                edit.putString(originPrefKey, origin)
            } else {
                edit.remove(originPrefKey)
            }
        }
        edit.commit()
    }

    fun deleteHttpApiKey(ctx: Context, id: String) = synchronized(llmJsonLock) {
        val clean = id.trim().lowercase(Locale.US)
        if (!isValidHttpApiId(clean)) return@synchronized
        sp(ctx).edit()
            .remove(httpKeyPrefName(clean))
            .remove(httpKeyOriginPrefName(clean))
            .commit()
    }

    private data class HttpApisResolveResult(
        val apis: List<HttpApiConfig>,
        val hasExplicitList: Boolean,
        val persistedOk: Boolean,
    )

    /**
     * 读取或迁移 HTTP API 配置列表（仅在 [llmJsonLock] 下调用）。
     *
     * 严格区分「显式空列表（已迁移/已清空）」与「从未迁移」；
     * 若 prefs 与 llm.json 均未含 http_apis，且旧全局 api / prefs llm_key / llm.json 明文 key 任一有值，
     * 则先安全加密迁移至 http_api_key_http-1（绑定 origin）并提交 prefs，持久化失败时返回 persistedOk=false。
     */
    private fun resolveHttpApisDetailed(
        prefs: android.content.SharedPreferences,
        existing: JSONObject?,
    ): HttpApisResolveResult {
        if (prefs.contains(KEY_HTTP_APIS)) {
            return HttpApisResolveResult(
                apis = parseHttpApisJson(prefs.getString(KEY_HTTP_APIS, "")),
                hasExplicitList = true,
                persistedOk = true,
            )
        }
        if (existing != null && existing.has(KEY_HTTP_APIS) && !existing.isNull(KEY_HTTP_APIS)) {
            val fromFile = parseHttpApisJson(existing.opt(KEY_HTTP_APIS))
            return HttpApisResolveResult(
                apis = fromFile,
                hasExplicitList = true,
                persistedOk = true,
            )
        }
        if (prefs.getString(KEY_HTTP_APIS_MIGRATED, "") == "1") {
            return HttpApisResolveResult(
                apis = emptyList(),
                hasExplicitList = true,
                persistedOk = true,
            )
        }
        // 旧配置升级迁移：存在全局 api、prefs llm_key 或 llm.json 明文 key 时自动建 http-1（「HTTP API-1」）
        val legacyApi = prefs.getString("llm_api", "").orEmpty().trim()
            .ifBlank { (existing?.opt("api") as? String)?.trim().orEmpty() }
        val legacyModel = prefs.getString("llm_model", "").orEmpty().trim()
            .ifBlank { (existing?.opt("model") as? String)?.trim().orEmpty() }
        val legacyPrefKeyRaw = prefs.getString("llm_key", "").orEmpty().trim()
        val legacyJsonKey = readLegacyJsonPlainKey(existing)
        if (legacyApi.isBlank() && legacyPrefKeyRaw.isBlank() && legacyJsonKey.isBlank()) {
            return HttpApisResolveResult(
                apis = emptyList(),
                hasExplicitList = false,
                persistedOk = true,
            )
        }
        val migrated = listOf(
            HttpApiConfig(
                id = "http-1",
                name = "HTTP API-1",
                api = legacyApi,
                model = legacyModel.ifBlank { "deepseek-chat" },
            )
        )
        val targetKeyPref = httpKeyPrefName("http-1")
        val targetOriginPref = httpKeyOriginPrefName("http-1")
        val origin = extractOrigin(legacyApi).orEmpty()
        val sourceKeyRaw = legacyPrefKeyRaw.ifEmpty { legacyJsonKey }
        val needWriteTargetKey = prefs.getString(targetKeyPref, "").orEmpty().isEmpty() && sourceKeyRaw.isNotEmpty()
        val encryptedTargetKey: String? = if (needWriteTargetKey) {
            if (SecureStore.isEncrypted(sourceKeyRaw)) {
                sourceKeyRaw
            } else {
                SecureStore.encryptOrNull(sourceKeyRaw) ?: run {
                    Log.w(TAG, "旧配置明文 Key 加密失败，暂缓迁移以避免丢失密钥")
                    return HttpApisResolveResult(
                        apis = migrated,
                        hasExplicitList = false,
                        persistedOk = false,
                    )
                }
            }
        } else {
            null
        }
        val edit = prefs.edit().putString(KEY_HTTP_APIS, httpApisToJsonArray(migrated).toString())
        if (encryptedTargetKey != null) {
            edit.putString(targetKeyPref, encryptedTargetKey)
            if (origin.isNotEmpty()) edit.putString(targetOriginPref, origin) else edit.remove(targetOriginPref)
            if (legacyPrefKeyRaw.isEmpty()) {
                edit.putString("llm_key", encryptedTargetKey)
                if (origin.isNotEmpty()) edit.putString(KEY_LLM_KEY_ORIGIN, origin) else edit.remove(KEY_LLM_KEY_ORIGIN)
            }
        } else if (prefs.getString(targetKeyPref, "").orEmpty().isNotEmpty() &&
            origin.isNotEmpty() && !prefs.contains(targetOriginPref)
        ) {
            edit.putString(targetOriginPref, origin)
        }
        if (legacyPrefKeyRaw.isNotEmpty() && origin.isNotEmpty() && !prefs.contains(KEY_LLM_KEY_ORIGIN)) {
            edit.putString(KEY_LLM_KEY_ORIGIN, origin)
        }
        // 旧值 "http" 顺手迁到 "http:http-1"
        if (prefs.contains("provider") && prefs.getString("provider", "").orEmpty().trim().equals("http", true)) {
            edit.putString("provider", httpSourceValue("http-1"))
        }
        for (slotKey in listOf("judge_provider", "summary_provider", "search_llm_provider", "vision_provider")) {
            if (prefs.contains(slotKey) && prefs.getString(slotKey, "").orEmpty().trim().equals("http", true)) {
                edit.putString(slotKey, httpSourceValue("http-1"))
            }
        }
        if (prefs.getString(KEY_HTTP_APIS_MIGRATED, "") != "1") {
            edit.putString(KEY_HTTP_APIS_MIGRATION_PENDING_UI, "1")
        }
        val committed = edit.commit()
        if (!committed) {
            Log.w(TAG, "旧配置迁移写入 prefs 失败，将等待重试")
            return HttpApisResolveResult(
                apis = migrated,
                hasExplicitList = false,
                persistedOk = false,
            )
        }
        return HttpApisResolveResult(
            apis = migrated,
            hasExplicitList = true,
            persistedOk = true,
        )
    }

    private fun resolveHttpApisFrom(
        prefs: android.content.SharedPreferences,
        existing: JSONObject?,
    ): List<HttpApiConfig> = resolveHttpApisDetailed(prefs, existing).apis

    /**
     * 是否需要展示一次性升级迁移遮罩动画：
     * - 已打过 [KEY_HTTP_APIS_MIGRATED] 标记 → false（绝不重复弹）；
     * - 后台已先迁移并留下 pending_ui 标记 → true；
     * - prefs 与 llm.json 均无 http_apis 且存在旧版 api/key（含仅 llm.json 明文 key） → true；
     * - 其余（全新安装或已是新版）→ false。
     */
    fun needsHttpApisMigration(ctx: Context): Boolean = synchronized(llmJsonLock) {
        val prefs = sp(ctx)
        if (prefs.getString(KEY_HTTP_APIS_MIGRATED, "") == "1") return@synchronized false
        if (prefs.getString(KEY_HTTP_APIS_MIGRATION_PENDING_UI, "") == "1") return@synchronized true
        if (prefs.contains(KEY_HTTP_APIS)) return@synchronized false
        val existing = readLlmJsonFile(ctx)
        if (existing != null && existing.has(KEY_HTTP_APIS) && !existing.isNull(KEY_HTTP_APIS)) {
            return@synchronized false
        }
        val legacyApi = prefs.getString("llm_api", "").orEmpty().trim()
            .ifBlank { (existing?.opt("api") as? String)?.trim().orEmpty() }
        val legacyKeyRaw = prefs.getString("llm_key", "").orEmpty().trim()
        val legacyJsonKey = readLegacyJsonPlainKey(existing)
        legacyApi.isNotBlank() || legacyKeyRaw.isNotBlank() || legacyJsonKey.isNotBlank()
    }

    /**
     * 执行旧版单套模型配置向多 HTTP API 配置（http-1「HTTP API-1」）的一次性迁移，
     * 仅在 prefs 持久化与 localbot/llm.json 写入均成功后才打上永久完成标记；失败可重试。
     */
    fun runHttpApisMigration(ctx: Context): Boolean = synchronized(llmJsonLock) {
        val prefs = sp(ctx)
        val existing = readLlmJsonFile(ctx)
        val resolved = resolveHttpApisDetailed(prefs, existing)
        if (!resolved.persistedOk) return@synchronized false
        val writeOk = writeLlmJson(ctx)
        if (!writeOk) return@synchronized false
        prefs.edit()
            .putString(KEY_HTTP_APIS_MIGRATED, "1")
            .remove(KEY_HTTP_APIS_MIGRATION_PENDING_UI)
            .commit()
    }

    /** 线程安全读取全局 HTTP API 列表（含自动旧配置迁移）。 */
    fun loadHttpApis(ctx: Context): List<HttpApiConfig> = synchronized(llmJsonLock) {
        val prefs = sp(ctx)
        val existing = if (!prefs.contains(KEY_HTTP_APIS)) readLlmJsonFile(ctx) else null
        resolveHttpApisFrom(prefs, existing)
    }

    /**
     * 保存 HTTP API 列表到 prefs + llm.json（不含 key）：
     * - 同步清理已被移除 id 的残留密钥与 origin 绑定；
     * - 列表非空时将首条同步到旧镜像（且仅同源密钥可同步，异源/无密钥则清旧 llm_key）；
     * - 列表清空时一并清理旧 llm_api/llm_model/llm_key/llm_key_origin 镜像，防止旧 "http" 回退旧凭据。
     */
    fun saveHttpApis(ctx: Context, apis: List<HttpApiConfig>): Boolean = synchronized(llmJsonLock) {
        val clean = apis.mapNotNull { item ->
            val id = item.id.trim().lowercase(Locale.US)
            if (!isValidHttpApiId(id)) return@mapNotNull null
            HttpApiConfig(
                id = id,
                name = item.name.trim().ifBlank { defaultHttpApiName(id) },
                api = item.api.trim(),
                model = item.model.trim(),
                search = normalizeHttpApiSearch(item.search),
                searchBase = item.searchBase.trim(),
                searchModel = item.searchModel.trim(),
            )
        }
        val validIds = clean.map { it.id }.toSet()
        val first = clean.firstOrNull()
        val prefs = sp(ctx)
        val edit = prefs.edit()
            .putString(KEY_HTTP_APIS, httpApisToJsonArray(clean).toString())
        // 清理已不在列表中的孤儿密钥与 origin 绑定
        for (prefName in prefs.all.keys) {
            when {
                prefName.startsWith(HTTP_KEY_PREF_PREFIX) -> {
                    val keyId = prefName.removePrefix(HTTP_KEY_PREF_PREFIX)
                    if (keyId !in validIds) edit.remove(prefName)
                }
                prefName.startsWith(HTTP_ORIGIN_PREF_PREFIX) -> {
                    val keyId = prefName.removePrefix(HTTP_ORIGIN_PREF_PREFIX)
                    if (keyId !in validIds) edit.remove(prefName)
                }
            }
        }
        if (first != null) {
            edit.putString("llm_api", first.api)
            edit.putString("llm_model", first.model)
            val firstKeyPref = httpKeyPrefName(first.id)
            val firstOriginPref = httpKeyOriginPrefName(first.id)
            val firstOrigin = extractOrigin(first.api).orEmpty()
            val firstRawKey = prefs.getString(firstKeyPref, "").orEmpty()
            val firstBoundOrigin = prefs.getString(firstOriginPref, "").orEmpty().trim()
            if (firstRawKey.isNotEmpty() &&
                firstOrigin.isNotEmpty() &&
                (firstBoundOrigin.isEmpty() || firstBoundOrigin == firstOrigin)
            ) {
                edit.putString("llm_key", firstRawKey)
                edit.putString(KEY_LLM_KEY_ORIGIN, firstOrigin)
                if (firstBoundOrigin.isEmpty()) {
                    edit.putString(firstOriginPref, firstOrigin)
                }
            } else if (first.id == "http-1" &&
                !prefs.contains(firstKeyPref) &&
                firstOrigin.isNotEmpty()
            ) {
                val legacyRawKey = prefs.getString("llm_key", "").orEmpty()
                val legacyOrigin = prefs.getString(KEY_LLM_KEY_ORIGIN, "").orEmpty().trim()
                    .ifEmpty { extractOrigin(prefs.getString("llm_api", "")).orEmpty() }
                if (legacyRawKey.isNotEmpty() && legacyOrigin == firstOrigin) {
                    // 同源旧 llm_key 尚未复制到 http_api_key_http-1 时顺手安全绑定，不丢失同源密钥
                    edit.putString(firstKeyPref, legacyRawKey)
                    edit.putString(firstOriginPref, firstOrigin)
                    edit.putString(KEY_LLM_KEY_ORIGIN, firstOrigin)
                } else {
                    edit.remove("llm_key")
                    edit.remove(KEY_LLM_KEY_ORIGIN)
                }
            } else {
                edit.remove("llm_key")
                edit.remove(KEY_LLM_KEY_ORIGIN)
            }
        } else {
            // 显式清空最后一套 HTTP 配置：同步清理旧镜像，禁止旧 "http" 回退旧凭据
            edit.putString("llm_api", "")
            edit.putString("llm_model", "")
            edit.remove("llm_key")
            edit.remove(KEY_LLM_KEY_ORIGIN)
        }
        val prefsOk = edit.commit()
        prefsOk && writeLlmJson(ctx)
    }

    /** 新增或更新单个 HTTP API（含其加密 key 与 origin 绑定）并原子写入 llm.json。 */
    fun upsertHttpApi(
        ctx: Context,
        item: HttpApiConfig,
        key: String,
        allowClearBroken: Boolean = false,
    ): Boolean = synchronized(llmJsonLock) {
        val id = item.id.trim().lowercase(Locale.US)
        if (!isValidHttpApiId(id)) return@synchronized false
        val current = resolveHttpApisFrom(sp(ctx), readLlmJsonFile(ctx)).toMutableList()
        val cleanItem = HttpApiConfig(
            id = id,
            name = item.name.trim().ifBlank { defaultHttpApiName(id) },
            api = item.api.trim(),
            model = item.model.trim(),
            search = normalizeHttpApiSearch(item.search),
            searchBase = item.searchBase.trim(),
            searchModel = item.searchModel.trim(),
        )
        val idx = current.indexOfFirst { it.id == id }
        val prev = if (idx >= 0) current[idx] else null
        val originChanged = prev != null && !sameOrigin(prev.api, cleanItem.api)
        if (idx >= 0) current[idx] = cleanItem else current.add(cleanItem)
        writeHttpApiKey(
            ctx = ctx,
            id = id,
            key = key,
            api = cleanItem.api,
            allowClearBroken = allowClearBroken || originChanged,
        )
        // 如果这是第一个 HTTP API 且原主来源是空/旧值 "http"，顺手绑定到它
        val prefs = sp(ctx)
        val rawProvider = prefs.getString("provider", "").orEmpty().trim().lowercase(Locale.US)
        if (current.size == 1 && (rawProvider.isEmpty() || rawProvider == DEFAULT_LLM_PROVIDER)) {
            prefs.edit().putString("provider", httpSourceValue(id)).commit()
        }
        saveHttpApis(ctx, current)
    }

    /** 删除单个 HTTP API 及其加密密钥与 origin 绑定，并原子更新 llm.json。调用前应先检查 [httpApiReferences]。 */
    fun deleteHttpApi(ctx: Context, id: String): Boolean = synchronized(llmJsonLock) {
        val cleanId = id.trim().lowercase(Locale.US)
        val current = resolveHttpApisFrom(sp(ctx), readLlmJsonFile(ctx))
        val next = current.filter { it.id != cleanId }
        deleteHttpApiKey(ctx, cleanId)
        saveHttpApis(ctx, next)
    }

    /**
     * 检查指定 HTTP API 是否被全局主来源、四个槽位或任意 bot 引用。
     * 返回引用方名称列表；空列表表示可安全删除。
     */
    fun httpApiReferences(
        ctx: Context,
        id: String,
        effectiveLocal: EffectiveLocalConfig? = null,
    ): List<String> {
        val cleanId = id.trim().lowercase(Locale.US)
        val target = httpSourceValue(cleanId)
        val cfg = effectiveLocal ?: readEffectiveLocalConfig(ctx)
        val firstId = cfg.httpApis.firstOrNull()?.id
        fun matches(src: String): Boolean {
            val norm = src.trim().lowercase(Locale.US)
            return norm == target || (norm == DEFAULT_LLM_PROVIDER && firstId == cleanId)
        }
        val refs = ArrayList<String>()
        if (matches(cfg.provider)) refs.add("主回复来源")
        if (matches(cfg.judgeProvider)) refs.add("判定来源")
        if (matches(cfg.summaryProvider)) refs.add("摘要来源")
        if (matches(cfg.searchLlmProvider)) refs.add("搜索-LLM 来源")
        if (matches(cfg.visionProvider)) refs.add("识图来源")
        load(ctx).forEach { b ->
            if (matches(b.llmSource)) refs.add("Bot「${b.title}」主回复")
            if (matches(b.llmJudgeSource)) refs.add("Bot「${b.title}」判定")
            if (matches(b.llmSummarySource)) refs.add("Bot「${b.title}」摘要")
            if (matches(b.llmSearchSource)) refs.add("Bot「${b.title}」搜索-LLM")
            if (matches(b.llmVisionSource)) refs.add("Bot「${b.title}」识图")
        }
        return refs
    }

    /**
     * 构造包含明文 key 的 HTTP API JSON 串，**仅用于进程内推给 Python 内存（set_llm）**，绝不落盘。
     */
    fun httpApisWithKeysJson(ctx: Context): String {
        val apis = loadHttpApis(ctx)
        val arr = JSONArray()
        apis.forEach { item ->
            arr.put(
                item.toPublicJson()
                    .put("key", readHttpApiKey(ctx, item.id, item.api))
            )
        }
        return arr.toString()
    }

    /** 按来源值解析当前对应的 HTTP API 配置（支持 http:<id> 与旧值 http）。 */
    fun findHttpApi(apis: List<HttpApiConfig>, source: String?): HttpApiConfig? {
        val norm = source?.trim()?.lowercase(Locale.US).orEmpty()
        if (norm == DEFAULT_LLM_PROVIDER) return apis.firstOrNull()
        val id = httpIdOf(norm) ?: return null
        return apis.firstOrNull { it.id == id }
    }

    /** 把来源值翻译成给人看的短名（如「HTTP API-1」/「Codex 本地」/「Antigravity 本地」）。 */
    fun sourceDisplayName(source: String?, apis: List<HttpApiConfig>): String {
        val norm = source?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            norm.isEmpty() || norm == SLOT_PROVIDER_INHERIT -> "跟随全局"
            norm == SLOT_PROVIDER_OFF -> "关闭"
            norm == LocalCliRunner.PROVIDER_CODEX -> "Codex 本地"
            norm == LocalCliRunner.PROVIDER_AGY -> "Antigravity 本地"
            isHttpSource(norm) -> findHttpApi(apis, norm)?.name
                ?: httpIdOf(norm)?.let { "HTTP（已删除：$it）" }
                ?: "HTTP API"
            else -> norm
        }
    }

    private val STRICT_INT_RE = Regex("^[+-]?\\d+$")

    /** 统一严格整数解析（用于校验与正常读取统一口径）：接受整数、整值浮点及纯十进制整数字符串（如 "60"/"80"），拒绝布尔、小数、单位后缀与越界值。 */
    private fun parseStrictIntInRange(raw: Any?, min: Int, max: Int): Int? {
        val v: Long = when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            is Short -> raw.toLong()
            is Byte -> raw.toLong()
            is Double -> {
                if (!raw.isFinite() || raw % 1.0 != 0.0) return null
                if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) return null
                raw.toLong()
            }
            is Float -> {
                if (!raw.isFinite() || raw % 1.0f != 0.0f) return null
                raw.toLong()
            }
            is String -> {
                val s = raw.trim()
                if (!STRICT_INT_RE.matches(s)) return null
                s.toLongOrNull() ?: return null
            }
            else -> return null
        }
        return if (v in min.toLong()..max.toLong()) v.toInt() else null
    }

    /** 严格解析本地超时秒数（仅接受 5..600 的整数或纯整数字符串，非法返回 null）。 */
    internal fun parseStrictLocalTimeout(raw: Any?): Int? =
        parseStrictIntInRange(raw, MIN_LOCAL_TIMEOUT_SEC, MAX_LOCAL_TIMEOUT_SEC)

    /** 严格解析本地额度上限百分比（仅接受 0..100 的整数或纯整数字符串，非法返回 null）。 */
    internal fun parseStrictQuotaLimitPercent(raw: Any?): Int? =
        parseStrictIntInRange(raw, MIN_LOCAL_QUOTA_LIMIT_PERCENT, MAX_LOCAL_QUOTA_LIMIT_PERCENT)

    /** 严格解析布尔值（JSON Boolean、0/1 整数或 "1"/"0"/"true"/"false" 字符串，其余返回 null）。 */
    internal fun parseStrictBool(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is Int -> when (raw) {
            1 -> true
            0 -> false
            else -> null
        }
        is Long -> when (raw) {
            1L -> true
            0L -> false
            else -> null
        }
        is String -> when (raw.trim().lowercase(java.util.Locale.US)) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }
        else -> null
    }

    /** 提取 http/https URL 的规范 origin（scheme://host:port），非法或带 userInfo 返回 null。 */
    internal fun extractOrigin(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(java.util.Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!uri.rawUserInfo.isNullOrEmpty()) return null
        val host = uri.host?.lowercase(java.util.Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        return "$scheme://$host:$port"
    }

    /** 两个 http/https URL 是否严格同源（协议 + 主机 + 端口一致）。 */
    internal fun sameOrigin(urlA: String?, urlB: String?): Boolean {
        val a = extractOrigin(urlA) ?: return false
        val b = extractOrigin(urlB) ?: return false
        return a == b
    }

    /** 有效本地与多来源模型配置（prefs 缺键时回退读 localbot/llm.json，避免仅文件配置被 UI 误判成默认值）。 */
    data class EffectiveLocalConfig(
        val provider: String,
        val localModel: String,
        val localTimeoutSec: Int,
        val enabledHttp: Boolean = true,
        val enabledCodexLocal: Boolean = false,
        val enabledAgyLocal: Boolean = false,
        val judgeProvider: String = SLOT_PROVIDER_INHERIT,
        val summaryProvider: String = SLOT_PROVIDER_INHERIT,
        val searchLlmProvider: String = SLOT_PROVIDER_INHERIT,
        val visionProvider: String = SLOT_PROVIDER_INHERIT,
        val localQuotaLimitPercent: Int = DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT,
        val localModelCodex: String = "",
        val localModelAgy: String = "",
        val httpApis: List<HttpApiConfig> = emptyList(),
        /** 区分「显式空列表/已迁移」与「从未迁移」，避免最后一套 HTTP 删除后仍回退旧镜像凭据。 */
        val hasExplicitHttpApis: Boolean = false,
    ) {
        /** 按本地来源解析最终生效的模型名：优先专用键，留空回落通用 local_model。 */
        fun effectiveLocalModelFor(targetProvider: String): String = when (targetProvider) {
            LocalCliRunner.PROVIDER_CODEX -> localModelCodex.ifBlank { localModel }
            LocalCliRunner.PROVIDER_AGY -> localModelAgy.ifBlank { localModel }
            else -> localModel
        }
    }

    private fun readLlmJsonFile(ctx: Context): JSONObject? {
        val file = File(ctx.filesDir, "localbot/llm.json")
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun resolveSlotFrom(
        prefs: android.content.SharedPreferences,
        existing: JSONObject?,
        key: String,
        allowLocal: Boolean = true,
        httpApis: List<HttpApiConfig> = emptyList(),
    ): String = if (prefs.contains(key)) {
        val raw = runCatching { prefs.getString(key, null) }.getOrNull()
        // 仅 null / 空串 / "inherit" 允许继承；prefs 里存在非字符串脏值时按未知值处理为 off
        if (raw == null && runCatching { prefs.all[key] }.getOrNull() != null) {
            SLOT_PROVIDER_OFF
        } else {
            normalizeSlotProvider(raw, allowLocal, httpApis)
        }
    } else if (existing == null || !existing.has(key) || existing.isNull(key)) {
        SLOT_PROVIDER_INHERIT
    } else {
        when (val raw = existing.opt(key)) {
            is String -> normalizeSlotProvider(raw, allowLocal, httpApis)
            else -> SLOT_PROVIDER_OFF
        }
    }

    private fun resolveEnabledFrom(
        prefs: android.content.SharedPreferences,
        existing: JSONObject?,
        key: String,
        defaultVal: Boolean,
    ): Boolean = if (prefs.contains(key)) {
        val raw = runCatching { prefs.all[key] }.getOrNull()
        parseStrictBool(raw) ?: defaultVal
    } else if (existing != null && existing.has(key) && !existing.isNull(key)) {
        parseStrictBool(existing.opt(key)) ?: defaultVal
    } else {
        defaultVal
    }

    private fun resolveLocalConfigFrom(
        prefs: android.content.SharedPreferences,
        existing: JSONObject?,
        resolvedApis: HttpApisResolveResult? = null,
    ): EffectiveLocalConfig {
        val apisResult = resolvedApis ?: resolveHttpApisDetailed(prefs, existing)
        val httpApis = apisResult.apis
        val resolvedProvider = if (prefs.contains("provider")) {
            normalizeLlmProvider(prefs.getString("provider", DEFAULT_LLM_PROVIDER), httpApis)
        } else {
            val raw = existing?.opt("provider")
            if (raw is String) normalizeLlmProvider(raw, httpApis)
            else normalizeLlmProvider(DEFAULT_LLM_PROVIDER, httpApis)
        }
        val resolvedLocalModel = if (prefs.contains("local_model")) {
            prefs.getString("local_model", "").orEmpty().trim()
        } else {
            val raw = existing?.opt("local_model")
            if (raw is String) raw.trim() else ""
        }
        val resolvedLocalModelCodex = if (prefs.contains("local_model_codex")) {
            prefs.getString("local_model_codex", "").orEmpty().trim()
        } else {
            val raw = existing?.opt("local_model_codex")
            if (raw is String) raw.trim() else ""
        }
        val resolvedLocalModelAgy = if (prefs.contains("local_model_agy")) {
            prefs.getString("local_model_agy", "").orEmpty().trim()
        } else {
            val raw = existing?.opt("local_model_agy")
            if (raw is String) raw.trim() else ""
        }
        val resolvedLocalTimeout = if (prefs.contains("local_timeout_sec")) {
            parseStrictLocalTimeout(runCatching { prefs.all["local_timeout_sec"] }.getOrNull())
                ?: DEFAULT_LOCAL_TIMEOUT_SEC
        } else {
            parseStrictLocalTimeout(existing?.opt("local_timeout_sec"))
                ?: DEFAULT_LOCAL_TIMEOUT_SEC
        }
        val resolvedJudge = resolveSlotFrom(prefs, existing, "judge_provider", allowLocal = true, httpApis = httpApis)
        val resolvedSummary = resolveSlotFrom(prefs, existing, "summary_provider", allowLocal = true, httpApis = httpApis)
        val resolvedSearch = resolveSlotFrom(prefs, existing, "search_llm_provider", allowLocal = true, httpApis = httpApis)
        val resolvedVision = resolveSlotFrom(prefs, existing, "vision_provider", allowLocal = true, httpApis = httpApis)

        // 迁移逻辑（与 Python _provider_enabled 一致）：
        // 缺键时 enabled_http 默认 true；enabled_codex_local / enabled_agy_local 默认 false，
        // 但若现有主来源或任一合法辅助槽位已是 codex-local / agy-local 则自动迁移为 true
        val codexUsed = resolvedProvider == LocalCliRunner.PROVIDER_CODEX ||
            resolvedJudge == LocalCliRunner.PROVIDER_CODEX ||
            resolvedSummary == LocalCliRunner.PROVIDER_CODEX ||
            resolvedSearch == LocalCliRunner.PROVIDER_CODEX ||
            resolvedVision == LocalCliRunner.PROVIDER_CODEX
        val agyUsed = resolvedProvider == LocalCliRunner.PROVIDER_AGY ||
            resolvedJudge == LocalCliRunner.PROVIDER_AGY ||
            resolvedSummary == LocalCliRunner.PROVIDER_AGY ||
            resolvedSearch == LocalCliRunner.PROVIDER_AGY ||
            resolvedVision == LocalCliRunner.PROVIDER_AGY

        val resolvedEnabledHttp = resolveEnabledFrom(prefs, existing, "enabled_http", defaultVal = true)
        val resolvedEnabledCodex = resolveEnabledFrom(prefs, existing, "enabled_codex_local", defaultVal = codexUsed)
        val resolvedEnabledAgy = resolveEnabledFrom(prefs, existing, "enabled_agy_local", defaultVal = agyUsed)

        val resolvedQuotaLimit = if (prefs.contains("local_quota_limit_percent")) {
            parseStrictQuotaLimitPercent(runCatching { prefs.all["local_quota_limit_percent"] }.getOrNull())
                ?: DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT
        } else {
            parseStrictQuotaLimitPercent(existing?.opt("local_quota_limit_percent"))
                ?: DEFAULT_LOCAL_QUOTA_LIMIT_PERCENT
        }

        return EffectiveLocalConfig(
            provider = resolvedProvider,
            localModel = resolvedLocalModel,
            localTimeoutSec = resolvedLocalTimeout,
            enabledHttp = resolvedEnabledHttp,
            enabledCodexLocal = resolvedEnabledCodex,
            enabledAgyLocal = resolvedEnabledAgy,
            judgeProvider = resolvedJudge,
            summaryProvider = resolvedSummary,
            searchLlmProvider = resolvedSearch,
            visionProvider = resolvedVision,
            localQuotaLimitPercent = resolvedQuotaLimit,
            localModelCodex = resolvedLocalModelCodex,
            localModelAgy = resolvedLocalModelAgy,
            httpApis = httpApis,
            hasExplicitHttpApis = apisResult.hasExplicitList,
        )
    }

    private val LOCAL_CONFIG_PREF_KEYS = arrayOf(
        KEY_HTTP_APIS,
        "provider", "local_model", "local_model_codex", "local_model_agy", "local_timeout_sec",
        "enabled_http", "enabled_codex_local", "enabled_agy_local",
        "judge_provider", "summary_provider", "search_llm_provider", "vision_provider",
        "local_quota_limit_percent",
    )

    /** 在互斥锁下读取有效本地配置：prefs 存在则优先 prefs，缺失则读取 llm.json。 */
    fun readEffectiveLocalConfig(ctx: Context): EffectiveLocalConfig = synchronized(llmJsonLock) {
        val prefs = sp(ctx)
        val needFile = LOCAL_CONFIG_PREF_KEYS.any { !prefs.contains(it) }
        val existing = if (needFile) readLlmJsonFile(ctx) else null
        resolveLocalConfigFrom(prefs, existing)
    }

    /** 模型来源（http / codex-local / agy-local）：prefs 缺键时回退读 llm.json。 */
    var Context.llmProvider: String
        get() = readEffectiveLocalConfig(this).provider
        set(v) {
            sp(this).edit().putString("provider", normalizeLlmProvider(v)).apply()
        }

    /** 本地 CLI 可选模型名（空串 = 使用 CLI 默认）：prefs 缺键时回退读 llm.json。 */
    var Context.localModel: String
        get() = readEffectiveLocalConfig(this).localModel
        set(v) {
            sp(this).edit().putString("local_model", v.trim()).apply()
        }

    /** Codex 本地 CLI 专用模型名（空串 = 回落 local_model 或 CLI 默认）：prefs 缺键时回退读 llm.json。 */
    var Context.localModelCodex: String
        get() = readEffectiveLocalConfig(this).localModelCodex
        set(v) {
            sp(this).edit().putString("local_model_codex", v.trim()).apply()
        }

    /** Antigravity 本地 CLI 专用模型名（空串 = 回落 local_model 或 CLI 默认）：prefs 缺键时回退读 llm.json。 */
    var Context.localModelAgy: String
        get() = readEffectiveLocalConfig(this).localModelAgy
        set(v) {
            sp(this).edit().putString("local_model_agy", v.trim()).apply()
        }

    /** 本地 CLI 超时秒数（默认 60，5~600）：prefs 缺键时回退读 llm.json。 */
    var Context.localTimeoutSec: Int
        get() = readEffectiveLocalConfig(this).localTimeoutSec
        set(v) {
            sp(this).edit()
                .putString("local_timeout_sec", v.coerceIn(MIN_LOCAL_TIMEOUT_SEC, MAX_LOCAL_TIMEOUT_SEC).toString())
                .apply()
        }

    /** 三来源独立开关：HTTP API（默认开）、Codex 本地（默认关，若现有 provider 为 codex-local 则迁开）、Antigravity 本地。 */
    var Context.enabledHttp: Boolean
        get() = readEffectiveLocalConfig(this).enabledHttp
        set(v) {
            sp(this).edit().putString("enabled_http", if (v) "1" else "0").apply()
        }

    var Context.enabledCodexLocal: Boolean
        get() = readEffectiveLocalConfig(this).enabledCodexLocal
        set(v) {
            sp(this).edit().putString("enabled_codex_local", if (v) "1" else "0").apply()
        }

    var Context.enabledAgyLocal: Boolean
        get() = readEffectiveLocalConfig(this).enabledAgyLocal
        set(v) {
            sp(this).edit().putString("enabled_agy_local", if (v) "1" else "0").apply()
        }

    /** 四个槽位独立来源：inherit | http | codex-local | agy-local | off。 */
    var Context.judgeProvider: String
        get() = readEffectiveLocalConfig(this).judgeProvider
        set(v) {
            sp(this).edit().putString("judge_provider", normalizeSlotProvider(v, allowLocal = true)).apply()
        }

    var Context.summaryProvider: String
        get() = readEffectiveLocalConfig(this).summaryProvider
        set(v) {
            sp(this).edit().putString("summary_provider", normalizeSlotProvider(v, allowLocal = true)).apply()
        }

    var Context.searchLlmProvider: String
        get() = readEffectiveLocalConfig(this).searchLlmProvider
        set(v) {
            sp(this).edit().putString("search_llm_provider", normalizeSlotProvider(v, allowLocal = true)).apply()
        }

    var Context.visionProvider: String
        get() = readEffectiveLocalConfig(this).visionProvider
        set(v) {
            sp(this).edit().putString("vision_provider", normalizeSlotProvider(v, allowLocal = true)).apply()
        }

    /** 本地 CLI 5 小时窗口额度上限百分比（0~100，0 = 不限）。 */
    var Context.localQuotaLimitPercent: Int
        get() = readEffectiveLocalConfig(this).localQuotaLimitPercent
        set(v) {
            sp(this).edit()
                .putString(
                    "local_quota_limit_percent",
                    v.coerceIn(MIN_LOCAL_QUOTA_LIMIT_PERCENT, MAX_LOCAL_QUOTA_LIMIT_PERCENT).toString(),
                )
                .apply()
        }

    var Context.llmModel: String
        get() = sp(this).getString("llm_model", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_model", v.trim()).apply()
        }

    /**
     * 识图模型：留空 = 识图沿用主模型（落盘也存空串，不复制主模型的名字）。
     *
     * 键名统一成 llm_vision_model（与 llm_model 同一套）；老版本的 vision_model 只在
     * 新键为空时读一次兜底，写的时候不再写它（下次保存顺手删掉，见 ModelPrefs.save）。
     */
    var Context.llmVisionModel: String
        get() = sp(this).getString("llm_vision_model", "").orEmpty()
            .ifBlank { sp(this).getString("vision_model", "").orEmpty() }
        set(v) {
            sp(this).edit().putString("llm_vision_model", v.trim()).apply()
        }

    /** 回复判定用的模型：留空 = 沿用主模型（判定是短问答，配个便宜模型省钱）。 */
    var Context.llmJudgeModel: String
        get() = sp(this).getString("llm_judge_model", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_judge_model", v.trim()).apply()
        }

    /**
     * 回复判定的主动程度（1.0.6）：conservative / normal / eager。
     *
     * 只影响「没 @ 本 bot 的群消息」；Python 侧按这个值换提示词倾向，认不出就落回 normal。
     */
    var Context.llmJudgeLevel: String
        get() = sp(this).getString("llm_judge_level", "normal").orEmpty().ifBlank { "normal" }
        set(v) {
            sp(this).edit().putString("llm_judge_level", v.trim().ifBlank { "normal" }).apply()
        }

    /** 名字命中就当被叫（默认开）：正文里出现人格名或称呼 → 跳过回复判定直接回。 */
    var Context.nameHitAsCall: Boolean
        // 历史/备份都按字符串存（"1"/"0"），别用 getBoolean 撞 ClassCastException
        get() = sp(this).getString("name_hit_as_call", "1").orEmpty().trim() != "0"
        set(v) {
            sp(this).edit().putString("name_hit_as_call", if (v) "1" else "0").apply()
        }

    /** 上下文摘要用的模型：留空 = 沿用主模型（压缩时才用一次）。 */
    var Context.llmSummaryModel: String
        get() = sp(this).getString("llm_summary_model", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_summary_model", v.trim()).apply()
        }

    /** 搜索结果转述用的模型：留空 = 沿用主模型（#搜 / #读 人设化加工时才用一次）。 */
    var Context.llmSearchModel: String
        get() = sp(this).getString("llm_search_model", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_search_model", v.trim()).apply()
        }

    /** 上下文窗口的默认值（token，128K）：与 bot_runner._DEFAULT_WINDOW 同一套口径，改这里一处。 */
    const val DEFAULT_CONTEXT_WINDOW = "131072"

    private const val LLM_WINDOW_KEY = "llm_context_window"

    /**
     * 上下文窗口（token）：压缩阈值 = 这个值的 75%。默认 131072（128K）。
     *
     * 这是**估算阈值基数**，不是硬上限：真正发出去的只有 system + 摘要 + 最近 12 条。
     * 存字符串是为了让输入框原样保存；Python 侧读不到 / 解析失败都按 131072 处理。
     * 老配置里已经存着的值（例如 64000、用户自己试过的 600）一律不动。
     */
    var Context.llmContextWindow: String
        get() = sp(this).getString(LLM_WINDOW_KEY, DEFAULT_CONTEXT_WINDOW).orEmpty()
            .ifBlank { DEFAULT_CONTEXT_WINDOW }
        set(v) {
            sp(this).edit().putString(LLM_WINDOW_KEY, v.trim().ifBlank { DEFAULT_CONTEXT_WINDOW }).apply()
        }

    /** 联网搜索（DeepSeek 官方 Search / Fetch）：默认开。关掉后 #搜/#读 与自动搜索都不发请求。 */
    var Context.webSearchEnabled: Boolean
        // 历史键按字符串存（"0"/"1"），别用 getBoolean 撞 ClassCastException
        get() = sp(this).getString("web_search_enabled", "1").orEmpty().trim() != "0"
        set(v) {
            sp(this).edit().putString("web_search_enabled", if (v) "1" else "0").apply()
        }

    /**
     * 搜索结果人设化加工（默认开）：#搜 / #读 交给模型按人格**合成一段自然回答**
     * （至多带一条洗过跟踪参数的链接）。关掉 = 原始列表贴法（标题｜摘要 + 链接逐条贴），
     * 只用于调试 / 对比。
     */
    var Context.searchPersonaStyle: Boolean
        get() = sp(this).getString("search_persona_style", "1").orEmpty().trim() != "0"
        set(v) {
            sp(this).edit().putString("search_persona_style", if (v) "1" else "0").apply()
        }

    const val DEFAULT_GROK_BASE = "https://api.grok.com/v1/responses"
    const val DEFAULT_GROK_MODEL = "grok-4.7"

    /**
     * 搜索后端（默认 deepseek）：deepseek / grok / searxng / custom / off。
     *
     * 后端可换，上层只认统一结构 [{title,url,summary}]：中转站与第三方模型通常没有
     * DeepSeek 那套 /v1/tools 接口，那就改用自建 SearXNG 或自定义 JSON 接口。
     */
    var Context.searchProvider: String
        get() = sp(this).getString("search_provider", "deepseek").orEmpty()
            .ifBlank { "deepseek" }
        set(v) {
            sp(this).edit().putString("search_provider", v.trim().ifBlank { "deepseek" }).apply()
        }

    // Grok 与自建搜索分开保存，切换服务时不把地址和密钥带到另一个后端。
    fun searchBasePref(provider: String) = if (provider == "grok") "grok_base" else "search_base"
    fun searchAuthPref(provider: String) = if (provider == "grok") "grok_auth" else "search_auth"

    /** 搜索后端地址：grok 填完整 Responses 地址，searxng 填实例根地址，custom 填带 {query} 占位（或不带、自动加 ?q=）的地址。 */
    var Context.searchBase: String
        get() = sp(this).getString(searchBasePref(searchProvider), "").orEmpty()
            .ifBlank { if (searchProvider == "grok") DEFAULT_GROK_BASE else "" }
        set(v) {
            sp(this).edit().putString(searchBasePref(searchProvider), v.trim()).apply()
        }

    /** 搜索鉴权：none / bearer（用主模型 Key）/ header:Name=Value；SharedPreferences 侧走 Keystore 加密。 */
    var Context.searchAuth: String
        get() = SecureStore.readPref(sp(this), searchAuthPref(searchProvider))
            .ifBlank { if (searchProvider == "grok") "none" else "" }
        set(v) {
            SecureStore.writePref(sp(this), searchAuthPref(searchProvider), v)
        }

    /** 自定义后端的结果字段路径：默认 results[].title,url,summary。 */
    var Context.searchFields: String
        get() = sp(this).getString("search_fields", "results[].title,url,summary").orEmpty()
            .ifBlank { "results[].title,url,summary" }
        set(v) {
            sp(this).edit()
                .putString("search_fields", v.trim().ifBlank { "results[].title,url,summary" }).apply()
        }

    /**
     * 让模型自己判断「要不要先上网查」（默认开）。
     *
     * 开：普通聊天里模型不确定或需要最新信息时，自己输出一行 <search>关键词</search>，
     * 程序搜完再让它按资料回答（一条消息最多一次搜索 + 一次额外模型调用）。
     * 关：退回老逻辑 —— 只有 #搜 / #读 和「最近/新闻/价格」这类触发词才会联网。
     */
    var Context.searchAutoDecide: Boolean
        get() = sp(this).getString("search_auto_decide", "1").orEmpty().trim() != "0"
        set(v) {
            sp(this).edit().putString("search_auto_decide", if (v) "1" else "0").apply()
        }

    /**
     * 思考强度（可选）：空串 = 请求体里不带 reasoning_effort（按平台默认跑）。
     *
     * 各家取值不一样（DeepSeek 官方 off/low/high/max，百炼 default/low/medium/high/xhigh/max，
     * 部分模型只认 default），所以这里不枚举、不校验，存什么就发什么。
     */
    var Context.llmReasoningEffort: String
        get() = sp(this).getString("llm_reasoning_effort", "").orEmpty()
        set(v) {
            sp(this).edit().putString("llm_reasoning_effort", v.trim()).apply()
        }

    // ── Bot 互聊（1.0.8）：多 bot 之间谁回、说几句、多久停、真人限速、回复延迟 ──
    //
    // 六个键名与 Python 侧一字不改：gate_enabled / bot_max_turns / bot_silence_minutes /
    // human_hourly_limit / reply_delay_min_ms / reply_delay_max_ms。
    // prefs 里存一份（界面立刻能读到），llm.json 里再写一份（bot_runner._llm_conf 每次都重读文件）。

    /** 多 bot 由总模型决定谁回（默认开）：关掉 = 每个启用的 bot 各回各的。 */
    var Context.botGateEnabled: Boolean
        // 历史/备份都按字符串存（"1"/"0"），别用 getBoolean 撞 ClassCastException
        get() = sp(this).getString("gate_enabled", "1").orEmpty().trim() != "0"
        set(v) {
            sp(this).edit().putString("gate_enabled", if (v) "1" else "0").apply()
        }

    /** 每个 bot 连续发言上限（默认 6）：到上限就静默一段时间。 */
    var Context.botMaxTurns: Int
        get() = sp(this).getString("bot_max_turns", "").orEmpty().trim().toIntOrNull()
            ?.takeIf { it > 0 } ?: 6
        set(v) {
            sp(this).edit().putString("bot_max_turns", v.coerceAtLeast(1).toString()).apply()
        }

    /** 到上限后静默多少分钟（默认 10）。 */
    var Context.botSilenceMinutes: Int
        get() = sp(this).getString("bot_silence_minutes", "").orEmpty().trim().toIntOrNull()
            ?.takeIf { it > 0 } ?: 10
        set(v) {
            sp(this).edit().putString("bot_silence_minutes", v.coerceAtLeast(1).toString()).apply()
        }

    /** 真人每小时最多发几条（默认 40）：超过就只当观众，不插话。 */
    var Context.humanHourlyLimit: Int
        get() = sp(this).getString("human_hourly_limit", "").orEmpty().trim().toIntOrNull()
            ?.takeIf { it > 0 } ?: 40
        set(v) {
            sp(this).edit().putString("human_hourly_limit", v.coerceAtLeast(1).toString()).apply()
        }

    /**
     * 设置页「每日上限」：0 = 无上限（落盘就是字符串 "0"），默认 50 条/天。
     *
     * 这是**全局**那一档：群配置里的「跟随全局」就是读它（llm.json 的 daily_limit，Python 侧同一口径）。
     * 历史值（"50" / 空白 / 脏值）一律按默认 50 处理，不报错。
     */
    var Context.dailyLimit: Int
        get() = sp(this).getString("daily_limit", "").orEmpty().trim().toIntOrNull()
            ?.coerceAtLeast(0) ?: 50
        set(v) {
            sp(this).edit().putString("daily_limit", v.coerceAtLeast(0).toString()).apply()
        }

    /** 全局回复延迟（毫秒，默认 3000 / 7000）：0 = 不延迟。 */
    var Context.replyDelayMinMs: Int
        get() = sp(this).getString("reply_delay_min_ms", "").orEmpty().trim().toIntOrNull()
            ?.coerceAtLeast(0) ?: 3000
        set(v) {
            sp(this).edit().putString("reply_delay_min_ms", v.coerceAtLeast(0).toString()).apply()
        }

    var Context.replyDelayMaxMs: Int
        get() = sp(this).getString("reply_delay_max_ms", "").orEmpty().trim().toIntOrNull()
            ?.coerceAtLeast(0) ?: 7000
        set(v) {
            sp(this).edit().putString("reply_delay_max_ms", v.coerceAtLeast(0).toString()).apply()
        }

    /**
     * 非主人不称呼主人（默认开）：对方不是主人时，回复里的「主人」换成 phrases.json 的 others 称呼。
     *
     * 缺省 true 用 contains 判断，别让 getString 的默认值盖掉用户显式关闭（缺键 → true，"0" → false）。
     */
    var Context.masterWordGuard: Boolean
        get() = sp(this).let {
            !it.contains("master_word_guard") ||
                it.getString("master_word_guard", "1").orEmpty().trim() != "0"
        }
        set(v) {
            sp(this).edit().putString("master_word_guard", if (v) "1" else "0").apply()
        }

    /**
     * 允许多条连发（默认开）：一次回复可拆成几条发送，由 bot 自行决定。
     *
     * 与 [masterWordGuard] 同一套写法：缺键 → true（别让 getString 的默认值盖掉用户显式关闭）。
     * prefs 存一份给界面读，llm.json 里再写一份 multi_reply_enabled（Python 侧每条消息现读文件，不用重启）。
     */
    var Context.multiReplyEnabled: Boolean
        get() = sp(this).let {
            !it.contains("multi_reply_enabled") ||
                it.getString("multi_reply_enabled", "1").orEmpty().trim() != "0"
        }
        set(v) {
            sp(this).edit().putString("multi_reply_enabled", if (v) "1" else "0").apply()
        }

    /**
     * 允许 bot 自己发表情（默认开）：二级页「表情 / 图片库」顶部那个开关。
     *
     * 与 [masterWordGuard] 同一套写法：缺键 → true（别让 getString 的默认值盖掉用户显式关闭）。
     * prefs 存一份给界面读，llm.json 里再写一份（Python 侧每条消息现读文件，不用重启 bot）。
     */
    var Context.stickerEnabled: Boolean
        get() = sp(this).let {
            !it.contains("sticker_enabled") ||
                it.getString("sticker_enabled", "1").orEmpty().trim() != "0"
        }
        set(v) {
            sp(this).edit().putString("sticker_enabled", if (v) "1" else "0").apply()
        }

    /**
     * 允许 bot 观看视频（默认关）：设置页「回复节奏 - 表情 / 图片库管理」卡里那一行。
     *
     * 与 [stickerEnabled] 同一套写法（缺键 → false，别让 getString 的默认值盖掉用户显式关闭）。
     * prefs 存一份给界面读，llm.json 里再写一份 video_watch（Python 侧每条消息现读文件，不用重启）。
     * 打开后 bot 才会去搜 B 站字幕＆标签和抖音标签。
     */
    var Context.videoWatch: Boolean
        get() = sp(this).getString("video_watch", "0").orEmpty().trim() == "1"
        set(v) {
            sp(this).edit().putString("video_watch", if (v) "1" else "0").apply()
        }

    /**
     * 允许 bot 发动作与表情（默认**关**）：设置页「回复节奏」卡里那一行全局开关。
     *
     * 与 [videoWatch] 同一套写法（缺键 → false，别让 getString 的默认值盖掉用户显式关闭）。
     * prefs 存一份给界面读，llm.json 里再写一份 action_enabled（Python 侧每条消息现读文件，不用重启）。
     * 生效优先级：单 bot 覆盖（<botdir>/action.json）> 这里 > 默认关闭。
     */
    var Context.actionEnabled: Boolean
        get() = sp(this).getString("action_enabled", "0").orEmpty().trim() == "1"
        set(v) {
            sp(this).edit().putString("action_enabled", if (v) "1" else "0").apply()
        }

    /** 每 bot 观看视频覆盖文件名（与 Python 侧同名）：{"enabled": true|false|null}，null = 跟随全局。 */
    const val VIDEO_WATCH_CONF = "video_watch.json"

    /** 本 bot 的覆盖文件路径（<botdir>/video_watch.json）。 */
    fun videoWatchFile(ctx: Context, appid: String): File =
        File(WordsStore.botDir(ctx, appid), VIDEO_WATCH_CONF)

    /** 读覆盖：文件不在 / 读不出来 / enabled 是 null 或脏值，都当跟随全局。 */
    fun videoWatchOverride(ctx: Context, appid: String): Boolean? {
        val f = videoWatchFile(ctx, appid)
        if (!f.isFile) return null
        val o = try {
            JSONObject(f.readText())
        } catch (_: Exception) {
            return null
        }
        return o.opt("enabled") as? Boolean
    }

    /** 写覆盖：null 写成显式 null（不是删键），Python 读到的就是「跟随全局」。 */
    fun setVideoWatchOverride(ctx: Context, appid: String, value: Boolean?) {
        val o = JSONObject().put("enabled", if (value == null) JSONObject.NULL else value)
        AtomicFile.write(videoWatchFile(ctx, appid), o.toString(2))
    }

    /** 每 bot 动作/表情覆盖文件名（与 Python 侧同名）：{"enabled": true|false}，没有这个键 = 跟随全局。 */
    const val ACTION_CONF = "action.json"

    /** 本 bot 的覆盖文件路径（<botdir>/action.json）。 */
    fun actionFile(ctx: Context, appid: String): File =
        File(WordsStore.botDir(ctx, appid), ACTION_CONF)

    /** 读覆盖：文件不在 / 读不出来 / enabled 缺失或脏值，都当跟随全局（返回 null）。 */
    fun actionOverride(ctx: Context, appid: String): Boolean? {
        val f = actionFile(ctx, appid)
        if (!f.isFile) return null
        val o = try {
            JSONObject(f.readText())
        } catch (_: Exception) {
            return null
        }
        return o.opt("enabled") as? Boolean
    }

    /**
     * 写覆盖：null = 跟随全局 → 写 {}（契约里「字段缺失 = 跟随全局」）。
     * 不写 {"enabled": null}：按「先看键在不在」读的实现会把它当成显式的关。
     */
    fun setActionOverride(ctx: Context, appid: String, value: Boolean?) {
        val o = if (value == null) JSONObject() else JSONObject().put("enabled", value)
        AtomicFile.write(actionFile(ctx, appid), o.toString(2))
    }

    /**
     * 自己发图频率的候选值：落盘就是这几个数（llm.json 的 sticker_every_n）。
     * -1 = 模型判断（发不发、发几张让它自己定），正的 = 每 N 条回复最多 1 张。
     */
    val stickerEveryOptions: IntArray = intArrayOf(-1, 3, 5, 10, 20, 50)

    /** 同一张图冷却分钟的候选值（llm.json 的 sticker_cooldown_min）：最小单位是分钟，1~10080 都能填。 */
    val stickerCooldownOptions: IntArray = intArrayOf(10, 30, 60, 120, 360)

    /** 冷却分钟上限（10080 分钟 = 7 天）。 */
    const val STICKER_COOLDOWN_MAX = 10080

    /** 每 bot 覆盖文件名（与 Python 侧同名）：null / 缺键 = 跟随全局。 */
    const val STICKER_CONF = "sticker_conf.json"

    /** 频率下拉文案：-1 写「模型判断」，10 是默认档。 */
    fun stickerEveryLabel(n: Int): String =
        if (n < 0) "模型判断" else "每 " + n + " 条" + if (n == 10) "（默认）" else ""

    /** 冷却下拉文案：分钟 → 人话（120 / 360 写小时，其余照分钟写，60 还是「60 分钟」）。 */
    fun stickerCooldownLabel(min: Int): String = when {
        min == 120 -> "2 小时"
        min == 360 -> "6 小时"
        min > 60 && min % 60 == 0 -> (min / 60).toString() + " 小时"
        else -> min.toString() + " 分钟"
    }

    /**
     * 隔几条回复才允许 bot 自己发一张（默认 10，-1 = 模型判断）。
     *
     * 缺键 / 脏值 / 不在候选里一律回落 10：界面下拉按候选表定位当前值，认不出的值会让行尾显示错位。
     * prefs 存一份给界面读，llm.json 里再写一份 int（Python 侧 _sticker_conf 按 mtime 现读，改完下一次回复就生效）。
     */
    var Context.stickerEveryN: Int
        get() = sp(this).getString("sticker_every_n", "").orEmpty().trim().toIntOrNull()
            ?.takeIf { it in stickerEveryOptions } ?: 10
        set(v) {
            sp(this).edit().putString("sticker_every_n", v.toString()).apply()
        }

    /**
     * 同一张图多少分钟内不重复发（默认 10，1~10080）。
     *
     * 老版本只存小时（sticker_cooldown_h）：读到就按它 ×60 顶上，写的时候只写
     * sticker_cooldown_min —— 老键 Python 还兼容读，这边不再写它。
     */
    var Context.stickerCooldownMin: Int
        get() {
            val prefs = sp(this)
            prefs.getString("sticker_cooldown_min", "").orEmpty().trim().toIntOrNull()
                ?.takeIf { it in 1..STICKER_COOLDOWN_MAX }
                ?.let { return it }
            prefs.getString("sticker_cooldown_h", "").orEmpty().trim().toIntOrNull()
                ?.takeIf { it in 1..(STICKER_COOLDOWN_MAX / 60) }
                ?.let { return it * 60 }
            return 10
        }
        set(v) {
            sp(this).edit()
                .putString("sticker_cooldown_min", v.coerceIn(1, STICKER_COOLDOWN_MAX).toString()).apply()
        }

    // ── 每 bot 的表情节奏覆盖（<botdir>/sticker_conf.json）──
    //
    // {"every_n": -1|3|5|10|20|50|null, "cooldown_min": 10|30|60|120|360|自定义|null}
    // null / 键缺失 = 跟随全局（全局那档在 llm.json 的 sticker_every_n / sticker_cooldown_min）。
    // Python 侧每次现读这份文件，认不出的值整份当跟随全局 —— 所以这边读也一律当 null。

    /** 一个 bot 的覆盖：两个 null 就是全跟随全局。 */
    data class StickerOverride(val everyN: Int? = null, val cooldownMin: Int? = null)

    fun stickerConfFile(ctx: Context, appid: String): File =
        File(WordsStore.botDir(ctx, appid), STICKER_CONF)

    /** 读覆盖：文件不在 / 读不出来 / 值不认识，都当跟随全局。 */
    fun stickerOverride(ctx: Context, appid: String): StickerOverride {
        val f = stickerConfFile(ctx, appid)
        if (!f.isFile) return StickerOverride()
        val o = try {
            JSONObject(f.readText())
        } catch (_: Exception) {
            return StickerOverride()
        }
        val every = if (o.isNull("every_n")) null
        else o.optInt("every_n", 0).takeIf { it in stickerEveryOptions }
        val cool = if (o.isNull("cooldown_min")) null
        else o.optInt("cooldown_min", 0).takeIf { it in 1..STICKER_COOLDOWN_MAX }
        return StickerOverride(every, cool)
    }

    /** 写覆盖：null 写成显式 null（不是删键），Python 读到的就是「跟随全局」。 */
    fun setStickerOverride(ctx: Context, appid: String, value: StickerOverride) {
        val o = JSONObject()
        putIntOrNull(o, "every_n", value.everyN)
        putIntOrNull(o, "cooldown_min", value.cooldownMin)
        AtomicFile.write(stickerConfFile(ctx, appid), o.toString(2))
    }

    /** JSONObject 没有「写 null」的重载：显式写 JSONObject.NULL，别让键消失。 */
    private fun putIntOrNull(o: JSONObject, key: String, v: Int?) {
        if (v == null) o.put(key, JSONObject.NULL) else o.put(key, v)
    }

    /**
     * 日志页显示 / 导出档位：simple（简洁 → local_bot.log，默认）/ detail（详细 → local_bot.detail.log）。
     *
     * Python 侧始终双轨同时写入两份文件；这里记录用户上次选的显示档位，
     * 脏值 / 缺键一律回落到 simple。
     */
    var Context.logLevel: String
        get() = sp(this).getString("log_level", "").orEmpty().trim()
            .let { if (it == "detail") "detail" else "simple" }
        set(v) {
            sp(this).edit()
                .putString("log_level", if (v.trim() == "detail") "detail" else "simple")
                .apply()
        }

    /** 回复判定：llm=模型判断要不要插话，random=按闲聊概率掷骰子 */
    var Context.replyJudge: String
        get() = sp(this).getString("reply_judge", "llm").orEmpty().ifBlank { "llm" }
        set(v) {
            sp(this).edit().putString("reply_judge", v.trim().ifBlank { "llm" }).apply()
        }

    val Context.chatProb: String
        get() = sp(this).getString("chat_prob", "0.3").orEmpty().ifBlank { "0.3" }

    /**
     * 群里自动接话（默认关）：开了才轮到「回复判定」决定要不要插话。
     *
     * 设置页与 Bot 编辑页各有一行，写的是同一个键（全局开关，所有 bot 共用）：
     * 关着时群里只有 @ 才回 —— 这是「觉得 bot 必须 @ 才回」那个反馈的根因。
     * 写入后要立刻生效：调 BotHost.setGroupAutochat（Python 侧 _autochat 每条消息现读）。
     */
    var Context.groupAutochat: Boolean
        // 历史键是字符串（"0"/"1"），按字符串读，别用 getBoolean 撞 ClassCastException
        get() = sp(this).getString("group_autochat", "0").orEmpty().trim() == "1"
        set(v) {
            sp(this).edit().putString("group_autochat", if (v) "1" else "0").apply()
        }

    /**
     * 按 bot 的「群里自动接话」覆盖（Bot 编辑页三态）："" = 跟随全局 / "1" = 开 / "0" = 关。
     *
     * 与全局键 [groupAutochat] 分开存（prefs 键 group_autochat_override，值是 {appid: "1"/"0"}）：
     * 改某个 bot 的覆盖不动全局开关；生效优先级见 bot_runner._group_autochat_state
     * （群配置显式值 > 该 bot 覆盖 > 全局）。
     */
    fun Context.groupAutochatOverride(appid: String): String {
        val o = runCatching {
            JSONObject(sp(this).getString(KEY_AUTOCHAT_OVERRIDE, "").orEmpty().ifBlank { "{}" })
        }.getOrNull() ?: return ""
        val v = o.optString(appid.trim(), "").trim()
        return if (v == "1" || v == "0") v else ""
    }

    fun Context.setGroupAutochatOverride(appid: String, value: String) {
        val key = appid.trim()
        if (key.isBlank()) return
        val o = runCatching {
            JSONObject(sp(this).getString(KEY_AUTOCHAT_OVERRIDE, "").orEmpty().ifBlank { "{}" })
        }.getOrNull() ?: JSONObject()
        if (value == "1" || value == "0") o.put(key, value) else o.remove(key)
        sp(this).edit().putString(KEY_AUTOCHAT_OVERRIDE, o.toString()).apply()
    }

    /**
     * 把模型配置写到 localbot/llm.json 给 Python 读。
     *
     * 只写非密钥配置：Key / search_auth 不再落盘 —— 运行时由 BotHost.pushRuntimeConfig 经内存接口交给 Python。
     * 整个读改写受 [llmJsonLock] 串行保护，防止并发丢更新；返回是否原子落盘成功。
     * 保留的 balance_api 仅在 HTTP 模式且与当前 api 严格同源时允许留存，非同源或本地模式一律清理。
     */
    fun writeLlmJson(ctx: Context): Boolean = synchronized(llmJsonLock) {
        val file = File(ctx.filesDir, "localbot/llm.json")
        val existing = readLlmJsonFile(ctx)
        val prefs = sp(ctx)
        val resolvedApis = resolveHttpApisDetailed(prefs, existing)
        if (!resolvedApis.persistedOk) {
            Log.w(TAG, "writeLlmJson 中止：旧配置密钥尚未安全加密落盘，拒绝删除 llm.json 原明文 key")
            return@synchronized false
        }
        // 兜底保护：若旧 llm.json 仍含明文 key（非占位符）且未写入 prefs，先加密迁入 prefs 再删 JSON 的 key
        val strayJsonKey = readLegacyJsonPlainKey(existing)
        if (strayJsonKey.isNotEmpty() && existing != null && !existing.has(KEY_HTTP_APIS)) {
            val jsonApi = (existing.opt("api") as? String)?.trim().orEmpty()
            val targetItem = resolvedApis.apis.firstOrNull { sameOrigin(it.api, jsonApi) }
                ?: resolvedApis.apis.firstOrNull { it.id == "http-1" && jsonApi.isEmpty() }
            if (targetItem != null && prefs.getString(httpKeyPrefName(targetItem.id), "").orEmpty().isEmpty()) {
                val enc = SecureStore.encryptOrNull(strayJsonKey) ?: run {
                    Log.w(TAG, "writeLlmJson 中止：llm.json 明文 key 加密失败，拒绝覆盖原文件")
                    return@synchronized false
                }
                val origin = extractOrigin(targetItem.api.ifBlank { jsonApi }).orEmpty()
                val edit = prefs.edit().putString(httpKeyPrefName(targetItem.id), enc)
                if (origin.isNotEmpty()) edit.putString(httpKeyOriginPrefName(targetItem.id), origin)
                if (prefs.getString("llm_key", "").orEmpty().isEmpty()) {
                    edit.putString("llm_key", enc)
                    if (origin.isNotEmpty()) edit.putString(KEY_LLM_KEY_ORIGIN, origin)
                }
                if (!edit.commit()) {
                    Log.w(TAG, "writeLlmJson 中止：llm.json 明文 key 提交 prefs 失败，拒绝覆盖原文件")
                    return@synchronized false
                }
            }
        }
        val localCfg = resolveLocalConfigFrom(prefs, existing, resolvedApis)
        val api: String
        val model: String
        if (localCfg.hasExplicitHttpApis) {
            if (localCfg.httpApis.isEmpty()) {
                api = ""
                model = ""
            } else {
                val primaryHttp = findHttpApi(localCfg.httpApis, localCfg.provider)
                    ?: if (httpIdOf(localCfg.provider) == null) localCfg.httpApis.firstOrNull() else null
                api = primaryHttp?.api.orEmpty()
                model = primaryHttp?.model?.ifBlank { "deepseek-chat" }.orEmpty()
            }
        } else {
            api = ctx.llmApi
            model = ctx.llmModel.ifBlank { "deepseek-chat" }
        }

        val o = mergeLlmJsonBase(existing, api = api, provider = localCfg.provider)
            // 多 HTTP API 配置（不含 key，key 仅走 SecureStore + 内存 pushRuntimeConfig）
            .put("http_apis", httpApisToJsonArray(localCfg.httpApis))
            // 模型来源与本地 CLI 参数（http:<id> | codex-local | agy-local）
            .put("provider", localCfg.provider)
            .put("local_model", localCfg.localModel)
            .put("local_model_codex", localCfg.localModelCodex)
            .put("local_model_agy", localCfg.localModelAgy)
            .put("local_timeout_sec", localCfg.localTimeoutSec)
            // 三来源独立开关、按槽位来源与本地 CLI 5 小时窗口额度上限
            .put("enabled_http", localCfg.enabledHttp)
            .put("enabled_codex_local", localCfg.enabledCodexLocal)
            .put("enabled_agy_local", localCfg.enabledAgyLocal)
            .put("judge_provider", localCfg.judgeProvider)
            .put("summary_provider", localCfg.summaryProvider)
            .put("search_llm_provider", localCfg.searchLlmProvider)
            .put("vision_provider", localCfg.visionProvider)
            .put("local_quota_limit_percent", localCfg.localQuotaLimitPercent)
            .put("api", api)
            .put("model", model)
            // 四个槽位模型：空串就是「沿用主模型」，Python 侧按空回退（这里不复制主模型）
            .put("vision_model", ctx.llmVisionModel)
            .put("judge_model", ctx.llmJudgeModel)
            .put("summary_model", ctx.llmSummaryModel)
            .put("search_model", ctx.llmSearchModel)
            // 思考强度：空串也写（Python 侧按空 = 请求体不带该字段）
            .put("reasoning_effort", ctx.llmReasoningEffort)
            // 回复判定两件套：主动程度三档 + 名字命中是否算被叫
            .put("judge_level", ctx.llmJudgeLevel)
            .put("name_hit_as_call", ctx.nameHitAsCall)
            // 上下文压缩阈值基数（token，默认 131072）与两个联网开关
            .put("context_window", ctx.llmContextWindow.toIntOrNull() ?: DEFAULT_CONTEXT_WINDOW.toInt())
            .put("web_search_enabled", ctx.webSearchEnabled)
            .put("search_persona_style", ctx.searchPersonaStyle)
            .put("search_auto_decide", ctx.searchAutoDecide)
            // 搜索后端：换后端不影响上层（统一 [{title,url,summary}]）；
            // search_auth 含鉴权密钥不再明文落盘 llm.json，由 BotHost.pushRuntimeConfig 经 set_search_auth 推入 Python 内存
            .put("search_provider", ctx.searchProvider)
            .put("search_base", ctx.searchBase)
            .put("grok_model", prefs.getString("grok_model", "").orEmpty().ifBlank { DEFAULT_GROK_MODEL })
            .put("search_fields", ctx.searchFields)
            // Bot 互聊（1.0.8）：多 bot 谁回 / 连续发言上限 / 静默分钟 / 真人每小时上限 / 回复延迟
            .put("gate_enabled", ctx.botGateEnabled)
            .put("bot_max_turns", ctx.botMaxTurns)
            .put("bot_silence_minutes", ctx.botSilenceMinutes)
            .put("human_hourly_limit", ctx.humanHourlyLimit)
            .put("reply_delay_min_ms", ctx.replyDelayMinMs)
            .put("reply_delay_max_ms", ctx.replyDelayMaxMs)
            // 非主人不称呼主人（默认 true）：false = 只注入规则、不替换「主人」
            .put("master_word_guard", ctx.masterWordGuard)
            // 允许多条连发（默认 true）：开启时允许一次回复拆成最多 3 条发送
            .put("multi_reply_enabled", ctx.multiReplyEnabled)
            // 允许 bot 自己发表情（默认 true）：图片库本身在 <botdir>/stickers/
            .put("sticker_enabled", ctx.stickerEnabled)
            // 发图节奏：隔几条回复发一张（-1 = 模型判断）/ 同一张图冷却多少分钟
            .put("sticker_every_n", ctx.stickerEveryN)
            .put("sticker_cooldown_min", ctx.stickerCooldownMin)
            // 允许 bot 观看视频（默认 false）：开了才去搜 B 站字幕＆标签和抖音标签
            .put("video_watch", ctx.videoWatch)
            // 允许 bot 发动作与表情（默认 false）：开了才能在回复里用（动作）和 emoji
            .put("action_enabled", ctx.actionEnabled)
            // 全局每日上限：群配置「跟随全局」时 Python 侧读这一档（0 = 无上限）
            .put("daily_limit", ctx.dailyLimit)
            // 日志档位偏好（simple / detail）：Python 侧双轨同时落盘，供兼容与内存视图使用
            .put("log_level", ctx.logLevel)
        AtomicFile.write(file, o.toString(2))
    }

    /**
     * 基于现有 llm.json 复制底稿，保留非受管/扩展字段，同时：
     * - 确保绝不残留明文密钥字段（key / search_auth）
     * - 本地模式或与 api 非同源的 balance_api 一律丢弃，防止 HTTP Key 被发往非预期域名
     */
    internal fun mergeLlmJsonBase(
        existing: JSONObject?,
        api: String = "",
        provider: String = DEFAULT_LLM_PROVIDER,
    ): JSONObject {
        val copy = if (existing != null) {
            runCatching { JSONObject(existing.toString()) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        copy.remove("key")
        copy.remove("search_auth")
        // 清理 http_apis 中可能被外部写入的任何 key 字段
        copy.optJSONArray("http_apis")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.remove("key")
            }
        }
        val rawBalance = copy.opt("balance_api")
        val keepBalance = isHttpSource(provider) &&
            rawBalance is String &&
            rawBalance.isNotBlank() &&
            sameOrigin(rawBalance, api)
        if (!keepBalance) {
            copy.remove("balance_api")
        }
        return copy
    }
}