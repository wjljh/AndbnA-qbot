package com.wjljh.andbna.local

import android.content.Context
import android.graphics.BitmapFactory
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 只收字节和 CLI 自己的会话 ID。模型回复、消息、图片名均不参与路径拼接。 */
internal object LocalCliMedia {
    private const val MAX_IMAGE = 10 * 1024 * 1024
    private const val MAX_CATALOG = 4 * 1024 * 1024
    private const val BRAIN = "home/agy/.gemini/antigravity-cli/brain"
    private const val GENERATED = "home/codex/.codex/generated_images"
    private val sessionId = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val modelId = Regex("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}")
    private val extensions = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp")

    class Image(val bytes: ByteArray, val mime: String, val width: Int, val height: Int) {
        val ext get() = extensions.getValue(mime)
    }

    private fun checkedImage(bytes: ByteArray): Image {
        require(bytes.size in 1..MAX_IMAGE)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        require(opts.outMimeType in extensions && opts.outWidth in 1..8192 && opts.outHeight in 1..8192)
        require(opts.outWidth.toLong() * opts.outHeight <= 24_000_000)
        return Image(bytes, opts.outMimeType, opts.outWidth, opts.outHeight)
    }

    fun decode(url: String): Image {
        require(url.length <= 13981040)
        val mime = extensions.keys.first { url.startsWith("data:$it;base64,") }
        return checkedImage(Base64.decode(url.substringAfter(','), Base64.NO_WRAP)).also { require(it.mime == mime) }
    }

    private fun InputStream.bounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) return out.toByteArray()
            require(out.size() + n <= limit)
            out.write(buf, 0, n)
        }
    }

    // Android 可将应用数据目录映射到另一个绝对路径。从可信 filesDir 开始逐级 lstat，
    // 不跟随中间符号链接，也不依赖 canonicalPath 与 absolutePath 的字符串相等性。
    fun privateDir(base: File, dir: File): Boolean {
        if (dir == base) return true
        if (dir.name == "." || dir.name == "..") return false
        val parent = dir.parentFile ?: return false
        return privateDir(base, parent) && Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    private fun readPrivate(file: File, limit: Int): ByteArray {
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            val st = Os.fstat(fd)
            require(OsConstants.S_ISREG(st.st_mode) && st.st_nlink == 1L &&
                st.st_uid == android.os.Process.myUid() && st.st_size in 1..limit.toLong()) { "CLI 文件来源异常或大小超限" }
            return FileInputStream(fd).use { it.bounded(limit) }
        } finally {
            Os.close(fd)
        }
    }

    // models / ACP 都可能阻塞在读写管道上。由调用线程控制总 deadline，并沿用 Runner 的进程组清理。
    private fun <T> exchange(pb: ProcessBuilder, deadline: Long, block: (Process) -> T): T {
        val process = pb.start()
        val group = LocalCliRunner.probeIsolatedPgrp(process)
        val task = FutureTask { block(process) }
        val worker = Thread(task, "cli-stdio").apply { isDaemon = true; start() }
        val err = Thread({
            runCatching { process.errorStream.use { input ->
                val buf = ByteArray(4096)
                while (input.read(buf) >= 0) { /* drain only */ }
            } }
        }, "cli-stderr").apply { isDaemon = true; start() }
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } finally {
            LocalCliRunner.runUninterruptibly {
                if (process.isAlive) LocalCliRunner.killProcessAndGroup(process, group)
                LocalCliRunner.closeProcessPipes(process)
                LocalCliRunner.waitProcessQuietly(process, 1000)
                LocalCliRunner.joinThreadQuietly(worker, 500)
                LocalCliRunner.joinThreadQuietly(err, 500)
            }
        }
    }

    private fun cachedCatalog(root: File): JSONObject? = runCatching {
        val dir = File(root, "home/codex/.codex")
        require(privateDir(root, dir))
        JSONObject(String(readPrivate(File(dir, "models_cache.json"), MAX_CATALOG), Charsets.UTF_8))
    }.getOrNull()

    private fun fetch(ctx: Context, provider: String, deadline: Long): String {
        val args = if (provider == LocalCliRunner.PROVIDER_CODEX) listOf("/opt/codex", "debug", "models")
            else listOf("/usr/local/bin/agy", "models")
        val pb = checkNotNull(LocalCliRunner.createProotProcessBuilder(ctx, provider, args))
        return exchange(pb, deadline) { p ->
            p.outputStream.close()
            val output = p.inputStream.bounded(MAX_CATALOG)
            check(p.waitFor() == 0)
            String(output, Charsets.UTF_8)
        }
    }

    fun models(ctx: Context, provider: String, deadline: Long): List<String> {
        if (provider == LocalCliRunner.PROVIDER_AGY) {
            return fetch(ctx, provider, deadline).lineSequence()
                .map { it.replace(Regex("\u001B\\[[0-9;]*m"), "").trim() }
                .filter { '\t' in it || "  " in it }
                .map { it.substringBefore('\t').substringBefore("  ").trim() }
                .filter(modelId::matches).distinct().take(256).toList()
        }
        require(provider == LocalCliRunner.PROVIDER_CODEX)
        val catalog = runCatching { JSONObject(fetch(ctx, provider, deadline)) }.getOrNull()
            ?: cachedCatalog(LocalCliRunner.rootfsDir(ctx)) ?: return emptyList()
        val rows = catalog.getJSONArray("models")
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.getJSONObject(i)
            row.optString("slug").takeIf { modelId.matches(it) && row.optString("visibility", "list") == "list" }
        }.distinct().take(256)
    }

    // 0.179 的在线目录强制 code_mode_only，禁用 host 后连 image_generation 也不可达。
    // 仅生图请求使用默认原生工具路由，保持 host 禁用，不修改 HOME 下的真实目录。
    fun nativeCatalog(ctx: Context, root: File, dir: File, deadline: Long): File? {
        val catalog = cachedCatalog(root) ?: JSONObject(fetch(ctx, LocalCliRunner.PROVIDER_CODEX, deadline))
        val models = catalog.getJSONArray("models")
        var changed = false
        for (i in 0 until models.length()) {
            val row = models.getJSONObject(i)
            if (row.optString("tool_mode") == "code_mode_only") {
                row.remove("tool_mode")
                changed = true
            }
        }
        if (!changed) return null
        return File(dir, "models.json").apply { writeText(JSONObject().put("models", models).toString()) }
    }

    fun agyVision(ctx: Context, root: File, req: LocalCliRunner.Request, image: Image, deadline: Long): String {
        val args = listOf("/usr/local/bin/agy", "acp", "--include-default-customizations=false")
        val pb = checkNotNull(LocalCliRunner.createProotProcessBuilder(ctx, req.provider, args))
        // ACP 没有 -p 的 --settings 覆盖，必须先确认隔离 HOME 中的拒绝规则已写入。
        val configDir = File(root, "home/agy/.gemini/config")
        check(privateDir(ctx.filesDir, configDir))
        val config = JSONObject(String(readPrivate(File(configDir, "config.json"), MAX_CATALOG), Charsets.UTF_8))
        val grants = config.getJSONObject("userSettings").getJSONObject("globalPermissionGrants")
        check(grants.getJSONArray("allow").length() == 0 &&
            grants.getJSONArray("deny").toString() == JSONArray(LocalCliRunner.agyDenyRules(false)).toString())
        var sid = ""
        try {
            return exchange(pb, deadline) { p ->
                val reader = p.inputStream.buffered()
                val writer = p.outputStream.bufferedWriter()
                val text = StringBuilder()
                var id = 0
                var remaining = 4 * 1024 * 1024
                fun rpc(method: String, params: JSONObject): JSONObject {
                    val frame = JSONObject().put("jsonrpc", "2.0").put("id", ++id)
                        .put("method", method).put("params", params)
                    writer.write(frame.toString())
                    writer.newLine()
                    writer.flush()
                    while (true) {
                        val line = ByteArrayOutputStream()
                        while (true) {
                            val b = reader.read()
                            check(b >= 0 && --remaining >= 0)
                            if (b == 10) break
                            line.write(b)
                        }
                        if (line.size() == 0) continue
                        val obj = JSONObject(line.toString("UTF-8"))
                        if (!obj.has("method")) {
                            check(obj.getInt("id") == id)
                            return obj.getJSONObject("result")
                        }
                        // 无客户端工具能力，拒绝所有反向 RPC（包括授权请求），忽略思考和状态通知。
                        check(!obj.has("id"))
                        if (obj.optString("method") != "session/update" || method != "session/prompt") continue
                        val event = obj.getJSONObject("params")
                        if (event.optString("sessionId") != sid) continue
                        val update = event.getJSONObject("update")
                        when (update.optString("sessionUpdate")) {
                            "tool_call" -> error("识图禁止工具调用")
                            "agent_message_chunk" -> {
                                val content = update.getJSONObject("content")
                                if (content.optString("type") == "text") text.append(content.getString("text"))
                                check(text.length <= 16384)
                            }
                        }
                    }
                }
                val init = rpc("initialize", JSONObject().put("protocolVersion", 1).put("clientCapabilities", JSONObject()))
                check(init.getJSONObject("agentCapabilities").getJSONObject("promptCapabilities").optBoolean("image"))
                sid = rpc("session/new", JSONObject().put("cwd", LocalCliRunner.AGY_GUEST_WORK)
                    .put("mcpServers", JSONArray())).getString("sessionId")
                check(sessionId.matches(sid))
                fun session() = JSONObject().put("sessionId", sid)
                rpc("session/set_mode", session().put("modeId", "plan"))
                if (req.model.isNotBlank()) rpc("session/set_model", session().put("modelId", req.model))
                val blocks = JSONArray().put(JSONObject().put("type", "text").put("text", req.prompt))
                    .put(JSONObject().put("type", "image").put("mimeType", image.mime)
                        .put("data", Base64.encodeToString(image.bytes, Base64.NO_WRAP)))
                check(rpc("session/prompt", session().put("prompt", blocks)).optString("stopReason") == "end_turn")
                text.toString().trim().also { check(it.isNotEmpty()) }
            }
        } finally {
            // ACP 还会在 brain 下留一份上传图片。
            if (sessionId.matches(sid)) {
                val uploads = File(root, "$BRAIN/$sid/.user_uploaded")
                if (privateDir(ctx.filesDir, uploads)) {
                    uploads.listFiles()?.filter { it.name.startsWith("uploaded_media_") }?.forEach { it.delete() }
                    uploads.delete()
                }
            }
        }
    }

    data class Turn(val id: String, val text: String = "")

    fun generatedTurn(provider: String, stdout: String): Turn? {
        // 只信任协议帧，不从自然语言、Markdown 链接或工具参数提取文件位置。
        var id = ""
        var text = ""
        for (line in stdout.lineSequence()) {
            if (!line.startsWith("{")) continue
            val frame = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (provider == LocalCliRunner.PROVIDER_CODEX) {
                when (frame.optString("type")) {
                    "thread.started" -> id = frame.optString("thread_id")
                    "item.completed" -> {
                        val item = frame.optJSONObject("item")
                        if (item != null && item.optString("type") == "agent_message") {
                            text = item.optString("text")
                        }
                    }
                }
            } else when (frame.optString("event")) {
                "init" -> id = frame.optString("conversation_id")
                "result" -> {
                    val result = frame.optJSONObject("result") ?: return null
                    if (sessionId.matches(id) && result.optString("conversation_id") == id &&
                        result.optString("status") == "SUCCESS") return Turn(id, result.optString("response"))
                }
            }
        }
        return Turn(id, text).takeIf { sessionId.matches(id) }
    }

    fun collect(ctx: Context, root: File, provider: String, bot: String, id: String,
                text: String, startedAt: Long): StickerStore.Item? {
        require(sessionId.matches(id))
        val base = if (provider == LocalCliRunner.PROVIDER_CODEX) GENERATED else BRAIN
        val dir = File(root, "$base/$id")
        if (!privateDir(ctx.filesDir, dir)) return null
        val files = dir.listFiles().orEmpty().filter {
            it.extension.lowercase() in extensions.values + "jpeg" &&
                it.lastModified() >= startedAt - 1000 && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        try {
            val file = files.singleOrNull() ?: return null
            val desc = text.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains(Regex("""[<>/\\]|\]\(|\p{Cc}""")) }
                .lastOrNull()?.take(160) ?: return null
            val image = checkedImage(readPrivate(file, StickerStore.MAX_ITEM.toInt()))
            return StickerStore.addGenerated(ctx, bot, image, desc)
        } finally {
            files.forEach { it.delete() }
            if (base == GENERATED) dir.delete()
        }
    }
}
