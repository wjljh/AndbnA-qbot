package com.wjljh.andbna.local

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * B 站扫码登录（官方 passport 接口，不用逆向）。
 *
 * 两步：generate 拿到 data.url（要编码成二维码的内容）+ data.qrcode_key；之后每 2 秒 poll 一次，
 * data.code = 86101 未扫码 / 86090 已扫未确认 / 0 成功（86038 = 二维码过期）。
 * 成功那次响应的 Set-Cookie 就是登录态，**只留 SESSDATA / bili_jct / DedeUserID** 这三个
 * 写进 filesDir/bili_cookie.txt（单行 `key=value; key=value`，Python 侧读它去搜字幕＆标签）。
 *
 * Cookie 只落盘、不打印：任何日志 / 界面都不许出现它的内容。
 *
 * 登录成功后另走 nav 接口取昵称（[fetchName]），落盘 filesDir/bili_user.txt（单行昵称），
 * 设置页下次直接读文件，不必每次打接口。日志只写失败原因，一行，不含 cookie。
 */
object BiliAuth {

    /** 登录态文件（App 私有目录，单行）。 */
    const val COOKIE_FILE = "bili_cookie.txt"

    /** 昵称文件（单行昵称），退出登录一起删。 */
    const val USER_FILE = "bili_user.txt"

    private const val TAG = "BiliAuth"

    private const val GENERATE = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
    private const val POLL = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key="
    private const val NAV = "https://api.bilibili.com/x/web-interface/nav"

    /** nav 接口按桌面站口径回昵称，用桌面 UA 最稳。 */
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"

    /** 带 App 的 UA，不走 kit 的 okhttp 默认串（passport 对空 UA 会挑剔）。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"

    /** 只留这三个：SESSDATA 鉴权、bili_jct 防 CSRF、DedeUserID 认人。 */
    private val KEEP = listOf("SESSDATA", "bili_jct", "DedeUserID")

    private const val TIMEOUT_MS = 10000

    /** generate 的返回：要编码成二维码的内容 + 轮询用的 key。 */
    data class Qr(val url: String, val key: String)

    /** poll 的四态：未扫码 / 已扫未确认 / 成功 / 过期。网络错按 [Waiting] 继续轮询。 */
    enum class State { WAITING, SCANNED, DONE, EXPIRED }

    fun cookieFile(ctx: Context): File = File(ctx.filesDir, COOKIE_FILE)

    /** 已登录 = 文件在且里面有 SESSDATA（缺这个就等于没登录）。 */
    fun isLoggedIn(ctx: Context): Boolean = readCookies(ctx).containsKey("SESSDATA")

    /** 退出登录：登录态 + 昵称一起删，并清空 Python 进程内存中的 Cookie。 */
    fun logout(ctx: Context) {
        runCatching { cookieFile(ctx).delete() }
        runCatching { userFile(ctx).delete() }
        BotHost.pushBiliCookie("")
    }

    /** 仅限内存传递给请求头或 Python 内存接口；未登录返回空串，绝不打印进日志。 */
    fun cookieHeader(ctx: Context): String {
        val jar = readCookies(ctx)
        if (!jar.containsKey("SESSDATA")) return ""
        return KEEP.mapNotNull { k -> jar[k]?.let { k + "=" + it } }.joinToString("; ")
    }

    fun userFile(ctx: Context): File = File(ctx.filesDir, USER_FILE)

    /** 上次存下来的昵称（没有就是 null）：设置页只读这个，不打接口。 */
    fun cachedName(ctx: Context): String? = runCatching {
        val f = userFile(ctx)
        if (!f.isFile) null else f.readText().trim().ifBlank { null }
    }.getOrNull()

    /**
     * 打 nav 接口取昵称：成功落盘并返回；失败返回 null（只记一行原因，别弹窗）。
     * isLogin=false / code≠0 / 网络错 全走 null，界面显示「昵称取不到」。
     */
    fun fetchName(ctx: Context): String? {
        val jar = readCookies(ctx)
        if (!jar.containsKey("SESSDATA")) {
            Log.w(TAG, "B站登录：未登录，跳过拉取昵称")
            return null
        }
        val cookie = KEEP.mapNotNull { k -> jar[k]?.let { k + "=" + it } }.joinToString("; ")
        val conn = open(NAV)
        // 桌面 UA 覆盖 open() 里那串移动端 UA；cookie 只进请求头，不进日志
        conn.setRequestProperty("User-Agent", DESKTOP_UA)
        conn.setRequestProperty("Cookie", cookie)
        val body = try {
            readText(conn)
        } catch (e: Exception) {
            Log.w(TAG, "B站登录：拉取昵称请求失败（" + e.javaClass.simpleName + "）")
            return null
        } finally {
            conn.disconnect()
        }
        val root = runCatching { JSONObject(body) }.getOrNull()
        if (root == null) {
            Log.w(TAG, "B站登录：拉取昵称返回格式异常")
            return null
        }
        val code = root.optInt("code", -1)
        if (code != 0) {
            Log.w(TAG, "B站登录：拉取昵称失败（错误码 " + code + "）")
            return null
        }
        val data = root.optJSONObject("data")
        if (data == null || !data.optBoolean("isLogin", false)) {
            Log.w(TAG, "B站登录：登录状态已过期，请重新扫码")
            return null
        }
        val name = data.optString("uname").trim()
        if (name.isBlank()) {
            Log.w(TAG, "B站登录：接口未返回昵称")
            return null
        }
        Log.i(TAG, "B站登录：已获取昵称")
        return if (saveName(ctx, name)) name else null
    }

    /** 原子写昵称（单行）。 */
    private fun saveName(ctx: Context, name: String): Boolean = AtomicFile.write(userFile(ctx), name)

    /** 读回登录态（键 → 值），只在内存用，不给界面显示；兼容旧版明文并自动原位加密迁移。 */
    private fun readCookies(ctx: Context): Map<String, String> {
        val f = cookieFile(ctx)
        if (!f.isFile) return emptyMap()
        val raw = runCatching { f.readText() }.getOrDefault("").trim()
        if (raw.isEmpty()) return emptyMap()
        val text = if (SecureStore.isEncrypted(raw)) {
            SecureStore.decryptOrNull(raw) ?: return emptyMap()
        } else {
            // 旧版明文文件：读出后原位升级为 Keystore 密文（加密失败时保留原值不破坏）
            SecureStore.encryptOrNull(raw)?.let { enc -> AtomicFile.write(f, enc) }
            raw
        }
        return text.split(";").mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() }.toMap()
    }

    /** 生成二维码：失败抛异常，界面自己转成一句人话。 */
    fun generate(): Qr {
        val root = JSONObject(get(GENERATE))
        if (root.optInt("code", -1) != 0) throw IllegalStateException("passport " + root.optInt("code", -1))
        val data = root.optJSONObject("data") ?: throw IllegalStateException("no data")
        val url = data.optString("url").trim()
        val key = data.optString("qrcode_key").trim()
        if (url.isBlank() || key.isBlank()) throw IllegalStateException("no qrcode")
        return Qr(url, key)
    }

    /**
     * 轮询一次：成功时顺手把登录态落盘（原子写），返回 [State.DONE]。
     * 网络异常 / 不认识的 code 都当 [State.WAITING]（下一轮接着问）。
     */
    fun poll(ctx: Context, key: String): State {
        val conn = open(POLL + URLEncoder.encode(key, "UTF-8"))
        val body: String
        val setCookies: List<String>
        try {
            body = readText(conn)
            setCookies = cookies(conn)
        } catch (_: Exception) {
            return State.WAITING
        } finally {
            conn.disconnect()
        }
        val data = runCatching { JSONObject(body).optJSONObject("data") }.getOrNull()
            ?: return State.WAITING
        return when (data.optInt("code", -1)) {
            86101 -> State.WAITING
            86090 -> State.SCANNED
            86038 -> State.EXPIRED
            0 -> if (saveCookies(ctx, setCookies)) State.DONE else State.WAITING
            else -> State.WAITING
        }
    }

    /** 从 Set-Cookie 头里挑出那三个键，经 SecureStore 加密后原子写进 bili_cookie.txt 并推入 Python 内存。 */
    private fun saveCookies(ctx: Context, setCookies: List<String>): Boolean {
        val picked = LinkedHashMap<String, String>()
        for (line in setCookies) {
            val head = line.substringBefore(';')
            val i = head.indexOf('=')
            if (i <= 0) continue
            val name = head.substring(0, i).trim()
            val value = head.substring(i + 1).trim()
            if (name in KEEP && value.isNotBlank()) picked[name] = value
        }
        if (!picked.containsKey("SESSDATA")) return false
        val text = picked.entries.joinToString("; ") { it.key + "=" + it.value }
        val enc = SecureStore.encryptOrNull(text)
        if (enc == null) {
            Log.w(TAG, "B站登录：密钥库加密失败，拒绝明文落盘 Cookie")
            return false
        }
        if (!AtomicFile.write(cookieFile(ctx), enc)) return false
        BotHost.pushBiliCookie(text)
        return true
    }

    /** 二维码位图：zxing 出 BitMatrix，再自己画成 Bitmap（不做缩放，尺寸给 512 够扫）。 */
    fun qrBitmap(content: String, size: Int = 512): Bitmap {
        val hints = mapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val w = matrix.width
        val h = matrix.height
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = TIMEOUT_MS
        readTimeout = TIMEOUT_MS
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", UA)
        setRequestProperty("Accept", "application/json")
        setRequestProperty("Referer", "https://www.bilibili.com/")
    }

    /** 读响应体（4xx 也读错误流，passport 的错误信息在 body 里）。 */
    private fun readText(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    /** 所有 Set-Cookie 头（同名头会来好几条，按顺序留着）。 */
    private fun cookies(conn: HttpURLConnection): List<String> = conn.headerFields.entries
        .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
        .flatMap { it.value.orEmpty() }

    private fun get(url: String): String {
        val conn = open(url)
        return try {
            readText(conn)
        } finally {
            conn.disconnect()
        }
    }
}
