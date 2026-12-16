package com.wjljh.andbna.local

import android.content.Context
import android.util.Log
import com.wjljh.andbna.ui.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新：GET 更新源 JSON（默认静态源 docs/latest.json，失败回退 GitHub releases/latest），
 * 读 tag_name / body / assets[]。
 *
 * 两件硬要求：
 *  · GitHub 的匿名 API **必须带 User-Agent**，不带直接 403（实测）；
 *  · 失败一律静默 —— 只记一条「更新：检查失败（原因）」日志，不在界面上打扰人。
 *
 * 更新源可换（prefs 键 [KEY_API]，与搜索后端同一思路）：留空 = 默认双源
 * （先 [STATIC_API]，失败/解析不出再 [FALLBACK_API]）+ 自建镜像只要返回同样形状的 JSON
 * （tag_name / body / assets[].browser_download_url / size）即可。
 */
object Updater {

    private const val TAG = "更新"

    /** 落盘键：自定义更新源（空 = 先用 [STATIC_API]，不行再 [FALLBACK_API]） */
    const val KEY_API = "update_api"

    /** 默认静态更新源：仓库 docs/latest.json（GitHub Actions 发版时自动维护，形状与 GitHub API 兼容） */
    const val STATIC_API = "https://cdn.jsdelivr.net/gh/wjljh/AndbnA-qbot@main/docs/latest.json"

    /** 静态源失败时的回退：GitHub 官方 releases/latest */
    const val FALLBACK_API = "https://api.github.com/repos/wjljh/AndbnA-qbot/releases/latest"

    /** 超时 8s：检查更新不值得让人等 */
    private const val TIMEOUT_MS = 8_000

    /** GitHub 对匿名请求要求带 UA；这也顺便说明是谁在查 */
    private const val UA = "AndbnA-Updater/1.0 (Android)"

    /** 解析出来的一个 release：展示用 tag/body，下载用 url/大小/可选 sha256 */
    data class Release(
        val tag: String,
        val versionName: String,
        val body: String,
        val apkUrl: String,
        val apkName: String,
        val size: Long,
        val sha256: String = "",
    )

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")

    fun isHttpsUrl(url: String): Boolean = url.trim().startsWith("https://", ignoreCase = true)

    private fun cleanSha256(raw: String): String {
        val s = raw.trim().removePrefix("sha256:").removePrefix("SHA256:").trim()
        return if (SHA256_RE.matches(s)) s.lowercase(java.util.Locale.ROOT) else ""
    }

    /** 检查结论：有新版 / 已最新 / 失败（自动检查失败只记日志，手动「立即检查」才提示） */
    sealed interface Result {
        data class Newer(val release: Release) : Result
        data object Latest : Result
        data object Failed : Result
    }

    /** 一次检查的结论 + 给人看的一行说明（手动「立即检查」把它直接写进界面） */
    data class Checked(val result: Result, val note: String)

    fun apiUrl(ctx: Context): String = Prefs.get(ctx, KEY_API).ifBlank { STATIC_API }

    fun setApiUrl(ctx: Context, url: String) = Prefs.put(ctx, KEY_API, url)

    suspend fun check(ctx: Context, currentVersionName: String): Result =
        checkDetailed(ctx, currentVersionName).result

    /** 一次检查：查到有更新就顺手覆盖本地缓存（失败/最新都不留过期缓存） */
    suspend fun checkDetailed(ctx: Context, currentVersionName: String): Checked =
        withContext(Dispatchers.IO) {
            val c = fetchAuto(ctx, currentVersionName)
            applyCache(ctx, c)
            c
        }

    /**
     * 手动「立即检查」：不看 30 分钟节流、不看自动检查开关，一律联网；
     * 不论成败都写 last_check_at —— 是用户自己点的，下次启动不必再补查一遍。
     */
    suspend fun checkNow(ctx: Context, currentVersionName: String): Checked =
        withContext(Dispatchers.IO) {
            val c = fetchAuto(ctx, currentVersionName)
            sp(ctx).edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
            applyCache(ctx, c)
            Log.i(TAG, "更新：手动立即检查 → " + c.note)
            c
        }

    /**
     * 一次联网检查：用户自定义源最优先；否则先静态源，失败/解析不出再回退 GitHub API **一次**。
     * 两边都失败时靠这条链路各自的日志（含 HTTP 码）说明原因。
     */
    private fun fetchAuto(ctx: Context, current: String): Checked {
        val custom = Prefs.get(ctx, KEY_API).trim()
        if (custom.isNotEmpty()) {
            Log.i(TAG, "更新：使用自定义更新源")
            return fetch(custom, current)
        }
        val first = fetch(STATIC_API, current)
        if (first.result != Result.Failed) return first
        Log.i(TAG, "更新：静态源失败，回退 GitHub API")
        return fetch(FALLBACK_API, current)
    }

    private fun fetch(url: String, current: String): Checked {
        if (!isHttpsUrl(url)) {
            return fail("更新源必须使用 HTTPS", "（已拒绝非 HTTPS 地址：" + SecureStore.redactSensitive(url) + "）")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = conn.responseCode
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                return fail("更新源被降级为非 HTTPS")
            }
            // 响应体只进日志（限流 / UA / 路径错全靠它区分），界面那行小字保持干净
            if (code != 200) return fail(reasonOf(code), errorHint(conn))
            parse(conn.inputStream.bufferedReader().use { it.readText() }, current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            fail(reasonOf(0), "（" + TIMEOUT_MS / 1000 + "s 超时：" + SecureStore.redactSensitive(url) + "）")
        } catch (e: java.net.UnknownHostException) {
            fail(reasonOf(0), "（域名解析失败：" + SecureStore.redactSensitive(e.message ?: url) + "）")
        } catch (e: java.io.IOException) {
            fail(reasonOf(0), "（" + SecureStore.redactSensitive(e.message ?: "IO 异常") + "：" + SecureStore.redactSensitive(url) + "）")
        } catch (e: Throwable) {
            fail(reasonOf(0), "（" + SecureStore.redactSensitive(e.message ?: e.javaClass.simpleName) + "）")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 非 200 时把响应体前一段带上：403/404 光看码分不清是限流、UA 还是路径错 */
    private fun errorHint(conn: HttpURLConnection): String {
        val body = runCatching {
            conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        }.getOrDefault("").trim().replace("\n", " ")
        if (body.isBlank()) return ""
        return "：" + SecureStore.redactSensitive(body.take(160))
    }

    private fun fail(reason: String, detail: String = ""): Checked {
        Log.w(TAG, "更新：检查失败（" + SecureStore.redactSensitive(reason + detail) + "）")
        return Checked(Result.Failed, reason)
    }

    /** 只把 JSON 解析成 [Release]（不判断新旧）；字段不全 / 不是 JSON 时记日志并返回 null */
    private fun parseRelease(json: String): Release? {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            Log.w(TAG, "更新：解析失败（" + SecureStore.redactSensitive(e.message ?: "不是 JSON") + "）")
            return null
        }
        val tag = root.optString("tag_name").trim()
        if (tag.isBlank()) {
            Log.w(TAG, "更新：解析失败（没有 tag_name）")
            return null
        }
        val body = root.optString("body")
        val assets: JSONArray = root.optJSONArray("assets") ?: JSONArray()
        var apkUrl = ""
        var apkName = ""
        var apkSize = 0L
        var apkSha256 = ""
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            apkUrl = a.optString("browser_download_url").trim()
            apkName = name
            apkSize = a.optLong("size")
            apkSha256 = cleanSha256(a.optString("sha256").ifBlank { a.optString("digest") })
            break
        }
        if (apkUrl.isBlank()) {
            Log.w(TAG, "更新：解析失败（" + tag + " 没有 .apk 资产）")
            return null
        }
        if (!isHttpsUrl(apkUrl)) {
            Log.w(TAG, "更新：解析失败（" + tag + " 的下载地址不是 HTTPS）")
            return null
        }
        return Release(
            tag = tag,
            versionName = tag.trimStart('v', 'V'),
            body = body.orEmpty(),
            apkUrl = apkUrl,
            apkName = apkName,
            size = apkSize,
            sha256 = apkSha256,
        )
    }

    private fun parse(json: String, current: String): Checked {
        val rel = parseRelease(json) ?: return fail("解析失败：JSON 不完整、没有 .apk 资产或下载地址非 HTTPS")
        if (compareVersions(rel.tag, current) <= 0) {
            Log.i(TAG, "更新：已是最新（当前 " + current + "，远端 " + rel.tag + "）")
            return Checked(Result.Latest, "已是最新（当前 " + current + "，远端 " + rel.tag + "）")
        }
        Log.i(TAG, "更新：发现新版本 " + rel.tag + "（" + rel.apkName + "，" + rel.size + " 字节）")
        return Checked(Result.Newer(rel), "发现新版本 " + rel.tag)
    }

    private data class ParsedVersion(val core: List<Int>, val pre: String)

    private fun parseVersion(v: String): ParsedVersion {
        val stripped = v.trim()
            .removePrefix("v").removePrefix("V")
            .substringBefore('+')
        val dash = stripped.indexOf('-')
        val corePart = if (dash >= 0) stripped.substring(0, dash) else stripped
        val prePart = if (dash >= 0) stripped.substring(dash + 1).trim() else ""
        val core = corePart.split('.').map { seg -> seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        return ParsedVersion(core, prePart)
    }

    /** 版本号主段 → 数字段（"v2.7.1-pre1" → [2,7,1]；不含预发布后缀，避免干扰核心版本号比较） */
    fun versionParts(v: String): List<Int> = parseVersion(v).core

    /**
     * 按 SemVer 比较版本号：>0 表示 a 比 b 新。
     * 同主版本下正式版高于预发布版（如 v2.7.1 > 2.7.1-pre1），预发布段按数字/字母段比较（pre10 > pre2）。
     */
    fun compareVersions(a: String, b: String): Int {
        val pa = parseVersion(a)
        val pb = parseVersion(b)
        val c = compare(pa.core, pb.core)
        if (c != 0) return c
        val aPre = pa.pre
        val bPre = pb.pre
        if (aPre.isEmpty() && bPre.isEmpty()) return 0
        if (aPre.isEmpty()) return 1
        if (bPre.isEmpty()) return -1
        return comparePreRelease(aPre, bPre)
    }

    private val PRE_TOKEN_RE = Regex("[0-9]+|[A-Za-z]+")

    private fun comparePreRelease(a: String, b: String): Int {
        val ta = PRE_TOKEN_RE.findAll(a).map { it.value }.toList()
        val tb = PRE_TOKEN_RE.findAll(b).map { it.value }.toList()
        val n = maxOf(ta.size, tb.size)
        for (i in 0 until n) {
            val xa = ta.getOrNull(i) ?: return -1
            val xb = tb.getOrNull(i) ?: return 1
            val na = xa.toLongOrNull()
            val nb = xb.toLongOrNull()
            val d = when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> xa.lowercase(java.util.Locale.ROOT).compareTo(xb.lowercase(java.util.Locale.ROOT))
            }
            if (d != 0) return if (d > 0) 1 else -1
        }
        return 0
    }

    // ── 自动检查（最短间隔 30 分钟，缓存优先）──────────────────────────────────

    /** 落盘键：自动检查开关（默认关）/ 上次检查时间 / 已忽略的版本号 */
    const val KEY_AUTO = "auto_check_update"
    const val KEY_LAST = "last_check_at"
    const val KEY_IGNORED = "ignored_version_code"

    /** 节流窗口：最少间隔 30 分钟（缓存优先，不再有 24 小时硬节流） */
    const val INTERVAL_MS: Long = 30L * 60L * 1000L

    private fun sp(ctx: Context) = ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    /**
     * 自动检查更新：**默认开**。兼容老用户 —— 键不存在（从没动过）才算默认开，
     * 用户显式关过（键在且为 false）就一直关着。
     */
    fun autoEnabled(ctx: Context): Boolean {
        val p = sp(ctx)
        return !p.contains(KEY_AUTO) || p.getBoolean(KEY_AUTO, true)
    }

    fun setAutoEnabled(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_AUTO, on).apply()
        Log.i(TAG, "更新：自动检查更新 → " + (if (on) "开" else "关"))
    }

    fun lastCheckAt(ctx: Context): Long = sp(ctx).getLong(KEY_LAST, 0L)

    fun ignoredCode(ctx: Context): Int = sp(ctx).getInt(KEY_IGNORED, 0)

    private val PRE_NUM_RE = Regex("[0-9]+")

    /**
     * 版本名 → 6 位单调整型 versionCode（与 app/build.gradle.kts 同一口径）：
     *
     *  · 正式版：major * 100_000 + minor * 10_000 + patch * 1_000
     *      例：2.7.0 → 270000、2.7.1 → 271000、2.8.0 → 280000
     *  · 预发布：对应正式版基值 - (10 - n)，其中 n 为预发布序号（1..9，缺省按 1）
     *      例：2.7.1-pre1 → 270991、2.8.0-pre1 → 279991、2.8.0-pre9 → 279999
     *
     * 对应关系保证单调递增：2.7.1 (271000) < 2.8.0-pre1 (279991) < 2.8.0-pre9 (279999) < 2.8.0 (280000)。
     */
    fun versionCodeOf(versionName: String): Int {
        val pv = parseVersion(versionName)
        val major = pv.core.getOrElse(0) { 0 }.coerceIn(0, 9999)
        val minor = pv.core.getOrElse(1) { 0 }.coerceIn(0, 9)
        val patch = pv.core.getOrElse(2) { 0 }.coerceIn(0, 9)
        val base = major * 100_000 + minor * 10_000 + patch * 1_000
        if (pv.pre.isEmpty()) return base
        val n = PRE_NUM_RE.find(pv.pre)?.value?.toIntOrNull()?.coerceIn(1, 9) ?: 1
        return (base - (10 - n)).coerceAtLeast(0)
    }

    fun dueForCheck(ctx: Context): Boolean =
        autoEnabled(ctx) && System.currentTimeMillis() - lastCheckAt(ctx) >= INTERVAL_MS

    /**
     * 启动时那一轮自动检查。三种情况直接返回 null（不联网 / 不提示）：
     * 开关关着、距上次检查不足 30 分钟（用缓存）、这个版本已被用户忽略。
     * 失败静默；**失败不写 last_check_at**，下次启动还能再试一次。
     */
    suspend fun autoCheck(ctx: Context, currentVersionName: String): Release? =
        withContext(Dispatchers.IO) {
            if (!autoEnabled(ctx)) {
                Log.i(TAG, "更新：自动检查关闭，跳过（不联网）")
                return@withContext null
            }
            if (!dueForCheck(ctx)) {
                Log.i(TAG, "更新：距上次检查不足 30 分钟，使用缓存")
                return@withContext null
            }
            when (val r = check(ctx, currentVersionName)) {
                is Result.Newer -> {
                    sp(ctx).edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
                    val code = versionCodeOf(r.release.versionName)
                    if (code > 0 && code <= ignoredCode(ctx)) {
                        clearCache(ctx)
                        Log.i(TAG, "更新：版本 " + r.release.versionName + " 已被忽略，不提示")
                        null
                    } else {
                        r.release
                    }
                }
                Result.Latest -> {
                    sp(ctx).edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
                    null
                }
                Result.Failed -> null
            }
        }

    // ── 每日 12 点后台检查（前台服务里每 10 分钟问一次）──────────────────────

    /**
     * 已过「今天 12:00」、且上次检查早于「今天 12:00」→ 查一次。
     * 与启动检查同一条口径：「自动检查更新」关着就一次网络请求都不发。
     * 成功（有新版 / 已最新）才写 last_check_at，失败不写，下一轮 10 分钟后自然重试。
     * 返回查到的 [Release]（null = 没触发 / 无新版 / 失败）。
     */
    suspend fun dailyCheckIfDue(ctx: Context, currentVersionName: String): Release? =
        withContext(Dispatchers.IO) {
            if (!autoEnabled(ctx)) {
                Log.i(TAG, "更新：每日检查跳过（自动检查已关闭）")
                return@withContext null
            }
            val now = System.currentTimeMillis()
            val noon = noonToday(now)
            if (now < noon) return@withContext null
            if (lastCheckAt(ctx) >= noon) return@withContext null
            Log.i(TAG, "更新：每日 12 点检查触发")
            val c = fetchAuto(ctx, currentVersionName)
            applyCache(ctx, c)
            when (val r = c.result) {
                is Result.Newer -> {
                    sp(ctx).edit().putLong(KEY_LAST, now).apply()
                    val code = versionCodeOf(r.release.versionName)
                    if (code > 0 && code <= ignoredCode(ctx)) {
                        Log.i(TAG, "更新：版本 " + r.release.versionName + " 已被忽略，不提示")
                        null
                    } else {
                        r.release
                    }
                }
                Result.Latest -> {
                    sp(ctx).edit().putLong(KEY_LAST, now).apply()
                    null
                }
                Result.Failed -> {
                    // 失败不写 last_check_at：这一轮不算数，10 分钟后（或下次启动）再试
                    Log.w(TAG, "更新：每日 12 点检查失败，下轮再试（" + c.note + "）")
                    null
                }
            }
        }

    /** 今天 12:00 的毫秒时间戳（本机时区；不改系统时间也能量出「过没过点」） */
    private fun noonToday(now: Long): Long = java.util.Calendar.getInstance().apply {
        timeInMillis = now
        set(java.util.Calendar.HOUR_OF_DAY, 12)
        set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0)
        set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

    // ── 下载前探活（只说清原因，不自动重试、不覆盖缓存）────────────────────────
    //
    // 用户要的是「知道到底出了什么事」，重试由用户手动点。所以这里只探活一次 assetUrl：
    // 按 HTTP 码给出具体原因，**不动缓存、不再重取 API 覆盖**。
    // 只有 404/410 算「链接失效」（发布时被替换或删除），403 / 5xx / 超时都归网络或权限问题。

    /** 下载准备结论：release 非空就能下；为空时 [reason] 是给人看的原因 */
    data class Prep(val release: Release?, val reason: String = "")

    /**
     * 下载前探活（同步，跑在下载线程上）：
     *  ① HEAD 探活 assetUrl（不支持 HEAD 的源退化成 Range: bytes=0-0 的 GET）；
     *  ② 200/206 → 直接给一个可下的 [Release]（缓存原样保留）；
     *  ③ 其它 → 返回 null + [reasonOf] 那行人话，日志记「下载失败：<原因>｜url=…」。
     */
    fun prepareDownload(ctx: Context, url: String, name: String, size: Long): Prep {
        if (!isHttpsUrl(url)) {
            Log.w(TAG, "下载失败：非 HTTPS 地址｜url=" + SecureStore.redactSensitive(url))
            return Prep(null, "下载地址必须使用 HTTPS")
        }
        val code = probe(url)
        if (code == 200 || code == 206) {
            val cached = readCache(ctx)?.release
            val cachedName = cached?.versionName.orEmpty()
            val cachedSha = if (cached != null && cached.apkUrl == url) cached.sha256 else ""
            return Prep(
                Release(
                    tag = cached?.tag?.ifBlank { "v" + cachedName } ?: ("v" + cachedName),
                    versionName = cachedName,
                    body = "",
                    apkUrl = url,
                    apkName = name,
                    size = size,
                    sha256 = cachedSha,
                )
            )
        }
        val reason = reasonOf(code)
        Log.w(
            TAG,
            "下载失败：" + reason + (if (linkDead(code)) "（链接失效）" else "") +
                "｜url=" + SecureStore.redactSensitive(url),
        )
        return Prep(null, reason)
    }

    /** 只有 404/410 算「链接失效」；403 / 5xx / 连不上都只是网络或权限问题 */
    fun linkDead(code: Int): Boolean = code == 404 || code == 410

    /** HTTP 码 → 给人看的具体原因（0 或负数 = 连不上 / 超时） */
    fun reasonOf(code: Int): String = when {
        code in 200..299 -> "HTTP " + code
        code == 401 -> "HTTP 401：需要授权"
        code == 403 -> "HTTP 403：GitHub 拒绝访问，通常是匿名请求被限流，或代理出口 IP 被限流"
        code == 404 || code == 410 -> "HTTP " + code + "：文件不存在，可能是发布时被替换或删除"
        code in 500..599 -> "GitHub 服务器错误 HTTP " + code + "，请稍后重试"
        code <= 0 -> "网络超时或连接中断，请稍后重试"
        else -> "HTTP " + code + "：无法下载，请稍后重试"
    }

    /** 探活：200/206 = 可以下；0 = 连不上（超时 / DNS / IO） */
    private fun probe(url: String): Int {
        val head = requestCode(url, "HEAD", range = false)
        // 少数源不支持 HEAD（405/403/501），退化成只取 1 字节的 GET
        return if (head == 405 || head == 501 || head == 403) requestCode(url, "GET", range = true) else head
    }

    private fun requestCode(url: String, method: String, range: Boolean): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                if (range) setRequestProperty("Range", "bytes=0-0")
            }
            conn.responseCode
        } catch (e: Throwable) {
            0
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    // ── 本地缓存（<filesDir>/update_info.json）────────────────────────────────
    //
    // 「发现新版本」不能只活在进程内存里：重启后要么重新联网（断网 / 被限流就没内容），
    // 要么干脆看不见。查到有更新就落盘一份；启动时先读它，当前版本没超过缓存版本就直接出卡。
    // 备份不含它（临时状态，BackupIO 不用管）。

    private const val CACHE_FILE = "update_info.json"

    /** 读出来的缓存：版本 + 缓存时刻（日志要写「缓存于 …」） */
    data class Cached(val release: Release, val checkedAt: Long)

    private fun cacheFile(ctx: Context) = java.io.File(ctx.filesDir, CACHE_FILE)

    /** 检查结论回写缓存：有更新→覆盖；已最新→清掉（过期）；失败→不动（断网也看得到上次结果） */
    private fun applyCache(ctx: Context, c: Checked) {
        when (val r = c.result) {
            is Result.Newer -> saveCache(ctx, r.release)
            Result.Latest -> if (clearCache(ctx)) Log.i(TAG, "更新：远端已是最新，清理过期缓存")
            Result.Failed -> Unit
        }
    }

    /** 有更新才落盘：tag / versionName / versionCode / body / assetUrl / assetSize / checkedAt */
    fun saveCache(ctx: Context, r: Release) {
        val json = JSONObject().apply {
            put("tag", r.tag)
            put("versionName", r.versionName)
            put("versionCode", versionCodeOf(r.versionName))
            put("body", r.body)
            put("assetUrl", r.apkUrl)
            // 下载落盘用的文件名（需求字段之外多这一个，省得从 URL 里猜）
            put("assetName", r.apkName)
            put("assetSize", r.size)
            put("assetSha256", r.sha256)
            put("checkedAt", System.currentTimeMillis())
        }
        runCatching { AtomicFile.write(cacheFile(ctx), json.toString()) }
            .onSuccess { Log.i(TAG, "更新：缓存已写入 " + r.versionName) }
            .onFailure { Log.w(TAG, "更新：缓存写入失败（" + (it.message ?: "IO 异常") + "）") }
    }

    /** 读缓存；文件不在 / 解析不了都返回 null（坏文件顺手删掉） */
    fun readCache(ctx: Context): Cached? {
        val f = cacheFile(ctx)
        if (!f.isFile) return null
        return try {
            val o = JSONObject(f.readText())
            val versionName = o.optString("versionName").trim()
            val url = o.optString("assetUrl").trim()
            if (versionName.isBlank() || url.isBlank()) {
                Log.w(TAG, "更新：缓存字段不全，丢弃")
                clearCache(ctx)
                return null
            }
            Cached(
                Release(
                    tag = o.optString("tag").trim().ifBlank { "v" + versionName },
                    versionName = versionName,
                    body = o.optString("body"),
                    apkUrl = url,
                    apkName = o.optString("assetName").trim().ifBlank { url.substringAfterLast('/') },
                    size = o.optLong("assetSize"),
                    sha256 = cleanSha256(o.optString("assetSha256")),
                ),
                o.optLong("checkedAt"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "更新：缓存解析失败，丢弃（" + (e.message ?: "不是 JSON") + "）")
            clearCache(ctx)
            null
        }
    }

    /** 删缓存；返回是否真的删掉了文件 */
    fun clearCache(ctx: Context): Boolean =
        runCatching { cacheFile(ctx).delete() }.getOrDefault(false)

    /**
     * 启动时用（不联网）：缓存里那个版本比当前新、且没被忽略 → 返回它。
     * 当前版本已经追平/超过缓存 = 用户装上了 → 清缓存并记一条日志。
     */
    fun cachedRelease(ctx: Context, currentVersionName: String): Release? {
        val c = readCache(ctx) ?: return null
        if (!isHttpsUrl(c.release.apkUrl)) {
            clearCache(ctx)
            return null
        }
        if (compareVersions(c.release.tag, currentVersionName) <= 0) {
            val gone = clearCache(ctx)
            Log.i(TAG, "更新：缓存已失效并清理（当前 " + currentVersionName + "，缓存 " +
                c.release.versionName + "）" + if (gone) "" else "（文件已被删过）")
            return null
        }
        val cachedCode = versionCodeOf(c.release.versionName)
        if (cachedCode <= ignoredCode(ctx)) {
            Log.i(TAG, "更新：缓存里的 " + c.release.versionName + " 已被忽略，不提示")
            return null
        }
        Log.i(TAG, "更新：命中本地缓存（" + c.release.versionName + "，缓存于 " +
            timeText(c.checkedAt) + "）")
        return c.release
    }

    /** 毫秒 → 「2026-11-06 21:44」（日志与卡片副标题共用） */
    fun timeText(at: Long): String =
        if (at <= 0L) "未知时间"
        else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(at))

    /** 逐段比较：>0 表示 a 比 b 新 */
    fun compare(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }
}
