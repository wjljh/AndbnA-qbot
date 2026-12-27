package com.wjljh.andbna.local

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wjljh.andbna.data.appContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地模型 CLI 执行器（codex-local / agy-local）。
 *
 * 运行时布局：<filesDir>/model-runtime/rootfs（内含 opt/codex、usr/local/bin/agy、lib/、etc/、root/）。
 * 优先走 jniLibs 解压出的 proot（免 root）；若 proot 失败且设备有 root，则回退 su + chroot。
 * 同一时刻只允许一个请求在跑，并发调用直接返回 BUSY。
 */
object LocalCliRunner {

    private const val TAG = "LocalCliRunner"

    const val PROVIDER_CODEX = "codex-local"
    const val PROVIDER_AGY = "agy-local"

    const val CODE_NOT_INSTALLED = "NOT_INSTALLED"
    const val CODE_ROOT_DENIED = "ROOT_DENIED"
    const val CODE_AUTH_REQUIRED = "AUTH_REQUIRED"
    const val CODE_QUOTA_EXCEEDED = "QUOTA_EXCEEDED"
    const val CODE_TIMEOUT = "TIMEOUT"
    const val CODE_EMPTY = "EMPTY"
    const val CODE_BAD_OUTPUT = "BAD_OUTPUT"
    const val CODE_BUSY = "BUSY"
    const val CODE_CANCELLED = "CANCELLED"
    const val CODE_UNKNOWN = "UNKNOWN"

    private const val RUNTIME_DIR_NAME = "model-runtime"
    private const val ROOTFS_DIR_NAME = "rootfs"
    private const val PROOT_TMP_DIR_NAME = "proot-tmp"
    private const val PROOT_L2S_DIR_NAME = "proot-l2s"

    private const val MAX_STDOUT_BYTES = 2 * 1024 * 1024
    private const val MAX_STDERR_BYTES = 256 * 1024
    private const val PID_MARKER = "ANDBNA_PID:"

    enum class BackendMode {
        AUTO,
        PROOT_ONLY,
        SU_ONLY,
    }

    data class Request(
        val provider: String,
        val prompt: String,
        val timeoutSec: Int = 60,
        val model: String = "",
    )

    data class Diagnostic(
        val backendUsed: String = "",
        val exitCode: Int = -1,
        val stderr: String = "",
        val prootDiag: String = "",
        val elapsedMs: Long = 0L,
    )

    data class Result(
        val ok: Boolean,
        val text: String = "",
        val code: String = "",
        val message: String = "",
        val diag: Diagnostic = Diagnostic(),
    )

    private val busy = AtomicBoolean(false)

    @Volatile
    var lastDiagnostic: Diagnostic = Diagnostic()
        private set

    fun runtimeDir(ctx: Context): File = File(ctx.filesDir, RUNTIME_DIR_NAME)

    fun rootfsDir(ctx: Context): File = File(runtimeDir(ctx), ROOTFS_DIR_NAME)

    fun complete(req: Request, mode: BackendMode = BackendMode.AUTO): Result {
        val startedAt = System.currentTimeMillis()
        if (req.provider != PROVIDER_CODEX && req.provider != PROVIDER_AGY) {
            return finish(
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "不支持的本地模型 provider: ${req.provider}",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        }
        if (req.prompt.isBlank()) {
            return finish(
                Result(
                    ok = false,
                    code = CODE_EMPTY,
                    message = "prompt 为空",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        }

        val ctx = try {
            appContext
        } catch (e: Throwable) {
            return finish(
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "appContext 未初始化: ${e.message ?: e.javaClass.simpleName}",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        }

        if (!busy.compareAndSet(false, true)) {
            return finish(
                Result(
                    ok = false,
                    code = CODE_BUSY,
                    message = "已有本地模型请求正在执行",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        }

        return try {
            executeLocked(ctx, req, mode, startedAt)
        } catch (t: Throwable) {
            Log.e(TAG, "本地模型执行异常", t)
            finish(
                Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = t.message ?: t.javaClass.simpleName,
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        } finally {
            busy.set(false)
        }
    }

    private fun finish(r: Result): Result {
        lastDiagnostic = r.diag
        return r
    }

    private fun executeLocked(
        ctx: Context,
        req: Request,
        mode: BackendMode,
        startedAt: Long,
    ): Result {
        val rtDir = runtimeDir(ctx)
        val rootfs = File(rtDir, ROOTFS_DIR_NAME)
        val prootTmp = File(rtDir, PROOT_TMP_DIR_NAME)
        val prootL2s = File(rtDir, PROOT_L2S_DIR_NAME)

        val binaryRelPath = when (req.provider) {
            PROVIDER_CODEX -> "opt/codex"
            PROVIDER_AGY -> "usr/local/bin/agy"
            else -> ""
        }
        val binaryFile = File(rootfs, binaryRelPath)
        if (!rootfs.isDirectory || !binaryFile.isFile) {
            return finish(
                Result(
                    ok = false,
                    code = CODE_NOT_INSTALLED,
                    message = "本地模型运行环境未安装（缺少 ${binaryFile.absolutePath}）",
                    diag = Diagnostic(elapsedMs = System.currentTimeMillis() - startedAt),
                )
            )
        }

        ensureRuntimeDirs(rootfs, prootTmp, prootL2s)

        val timeoutSec = req.timeoutSec.coerceIn(5, 600)
        val sanitizedPrompt = req.prompt.replace("\u0000", "")
        val model = req.model.trim()

        if (mode == BackendMode.SU_ONLY) {
            if (!RootHost.hasRoot()) {
                return finish(
                    Result(
                        ok = false,
                        code = CODE_ROOT_DENIED,
                        message = "未获得 root 权限，无法执行 su chroot",
                        diag = Diagnostic(
                            backendUsed = "su-chroot",
                            elapsedMs = System.currentTimeMillis() - startedAt,
                        ),
                    )
                )
            }
            val suRes = runViaSuChroot(ctx, rootfs, req.provider, sanitizedPrompt, model, timeoutSec, "", startedAt)
            return finish(suRes)
        }

        // 先走 proot
        val prootRes = runViaProot(ctx, rootfs, prootTmp, prootL2s, req.provider, sanitizedPrompt, model, timeoutSec, startedAt)
        if (prootRes.ok || mode == BackendMode.PROOT_ONLY) {
            return finish(prootRes)
        }

        // proot 跑起来了但 CLI 明确返回超时/鉴权/配额问题，不再重复跑 su
        if (prootRes.code == CODE_TIMEOUT ||
            prootRes.code == CODE_AUTH_REQUIRED ||
            prootRes.code == CODE_QUOTA_EXCEEDED
        ) {
            return finish(prootRes)
        }

        // proot 失败且有 root → fallback 到 su chroot
        val prootSummary = "exit=${prootRes.diag.exitCode}, code=${prootRes.code}, msg=${prootRes.message.take(300)}, stderr=${prootRes.diag.stderr.take(400)}"
        Log.w(TAG, "proot 执行失败，检查 root 回退: $prootSummary")
        if (!RootHost.hasRoot()) {
            return finish(prootRes)
        }

        val suRes = runViaSuChroot(ctx, rootfs, req.provider, sanitizedPrompt, model, timeoutSec, prootSummary, startedAt)
        return finish(suRes)
    }

    private fun ensureRuntimeDirs(rootfs: File, prootTmp: File, prootL2s: File) {
        prootTmp.mkdirs()
        prootL2s.mkdirs()
        File(rootfs, "proc").mkdirs()
        File(rootfs, "dev").mkdirs()
        File(rootfs, "tmp").mkdirs()
        File(rootfs, "root").mkdirs()
        File(rootfs, "system").mkdirs()
        File(rootfs, "apex").mkdirs()
    }

    private fun buildGuestArgs(provider: String, prompt: String, model: String, codexOutGuestPath: String): List<String> {
        return when (provider) {
            PROVIDER_CODEX -> buildList {
                add("/opt/codex")
                add("exec")
                add("--dangerously-bypass-approvals-and-sandbox")
                add("--skip-git-repo-check")
                if (model.isNotEmpty()) {
                    add("-m")
                    add(model)
                }
                add("-o")
                add(codexOutGuestPath)
                add("-")
            }
            PROVIDER_AGY -> buildList {
                add("/usr/local/bin/agy")
                add("-p")
                add(prompt)
                add("--output-format")
                add("text")
                if (model.isNotEmpty()) {
                    add("-m")
                    add(model)
                }
            }
            else -> emptyList()
        }
    }

    private fun runViaProot(
        ctx: Context,
        rootfs: File,
        prootTmp: File,
        prootL2s: File,
        provider: String,
        prompt: String,
        model: String,
        timeoutSec: Int,
        startedAt: Long,
    ): Result {
        val nativeLibDir = File(ctx.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeLibDir, "libproot.so")
        val loaderBin = File(nativeLibDir, "libproot-loader.so")
        if (!prootBin.isFile || !loaderBin.isFile) {
            return Result(
                ok = false,
                code = CODE_NOT_INSTALLED,
                message = "缺少 proot 原生库（${nativeLibDir.absolutePath}）",
                diag = Diagnostic(
                    backendUsed = "proot",
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }

        val id = UUID.randomUUID().toString()
        val outGuestPath = "/tmp/out-$id.txt"
        val outHostFile = File(rootfs, "tmp/out-$id.txt")
        val guestArgs = buildGuestArgs(provider, prompt, model, outGuestPath)

        // 注意：proot 不认 "--" 分隔符，客体命令直接接在绑定挂载之后
        val cmd = ArrayList<String>(16 + guestArgs.size).apply {
            add(prootBin.absolutePath)
            add("--kill-on-exit")
            add("--link2symlink")
            add("--sysvipc")
            add("-L")
            add("-0")
            add("--rootfs=${rootfs.absolutePath}")
            add("--cwd=/root")
            add("-b"); add("/dev")
            add("-b"); add("/proc")
            add("-b"); add("/system")
            add("-b"); add("/apex")
            addAll(guestArgs)
        }

        val pb = ProcessBuilder(cmd)
        val env = pb.environment()
        env["HOME"] = "/root"
        env["PROOT_LOADER"] = loaderBin.absolutePath
        env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
        env["PROOT_TMP_DIR"] = prootTmp.absolutePath
        env["PROOT_L2S_DIR"] = prootL2s.absolutePath
        env["SSL_CERT_FILE"] = "/etc/ssl/certs/ca-certificates.crt"
        env["TMPDIR"] = "/tmp"

        var proc: Process? = null
        try {
            val p = pb.start()
            proc = p

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val tOut = Thread({ drainStream(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES) }, "local-cli-out")
            val tErr = Thread({ drainStream(p.errorStream, stderrBuf, MAX_STDERR_BYTES) }, "local-cli-err")
            tOut.isDaemon = true
            tErr.isDaemon = true
            tOut.start()
            tErr.start()

            val tIn = if (provider == PROVIDER_CODEX) {
                Thread({
                    runCatching {
                        p.outputStream.use { os ->
                            os.write(prompt.toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                    }
                }, "local-cli-in").apply {
                    isDaemon = true
                    start()
                }
            } else {
                runCatching { p.outputStream.close() }
                null
            }

            val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                killProcessAndGroup(p)
                tOut.join(500)
                tErr.join(500)
                tIn?.join(200)
                val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()
                return Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "本地模型执行超时（${timeoutSec}s）",
                    diag = Diagnostic(
                        backendUsed = "proot",
                        exitCode = -1,
                        stderr = stderrStr,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }

            tIn?.join(500)
            tOut.join(2000)
            tErr.join(2000)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrBuf.toString(Charsets.UTF_8.name()).trim()

            return interpretOutcome(
                backend = "proot",
                provider = provider,
                exitCode = exitCode,
                stdout = stdoutStr,
                stderr = stderrStr,
                codexOutFile = if (provider == PROVIDER_CODEX) outHostFile else null,
                prootDiag = "",
                startedAt = startedAt,
            )
        } catch (t: Throwable) {
            return Result(
                ok = false,
                code = CODE_UNKNOWN,
                message = "proot 启动失败: ${t.message ?: t.javaClass.simpleName}",
                diag = Diagnostic(
                    backendUsed = "proot",
                    exitCode = -1,
                    stderr = t.toString(),
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        } finally {
            runCatching { proc?.let { if (it.isAlive) killProcessAndGroup(it) } }
            runCatching { if (outHostFile.exists()) outHostFile.delete() }
        }
    }

    private fun runViaSuChroot(
        ctx: Context,
        rootfs: File,
        provider: String,
        prompt: String,
        model: String,
        timeoutSec: Int,
        prootDiag: String,
        startedAt: Long,
    ): Result {
        val id = UUID.randomUUID().toString()
        val outGuestPath = "/tmp/out-$id.txt"
        val outHostFile = File(rootfs, "tmp/out-$id.txt")
        val inHostFile = if (provider == PROVIDER_CODEX) File(rootfs, "tmp/in-$id.txt") else null

        if (inHostFile != null) {
            try {
                inHostFile.writeText(prompt, Charsets.UTF_8)
            } catch (t: Throwable) {
                return Result(
                    ok = false,
                    code = CODE_UNKNOWN,
                    message = "写入临时输入文件失败: ${t.message ?: t.javaClass.simpleName}",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        prootDiag = prootDiag,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
        }

        val guestArgs = buildGuestArgs(provider, prompt, model, outGuestPath)
        val guestCmd = guestArgs.joinToString(" ") { sq(it) }
        val rootfsQ = sq(rootfs.absolutePath)
        val appUid = android.os.Process.myUid()
        val guardSec = (timeoutSec + 2).coerceAtLeast(6)

        val innerScript = buildString {
            append("mkdir -p ").append(rootfsQ).append("/proc ").append(rootfsQ).append("/dev ")
                .append(rootfsQ).append("/tmp ").append(rootfsQ).append("/root; ")
            append("if [ ! -e ").append(rootfsQ).append("/proc/self ]; then ")
                .append("mount -t proc proc ").append(rootfsQ).append("/proc 2>/dev/null || ")
                .append("mount --bind /proc ").append(rootfsQ).append("/proc 2>/dev/null || true; fi; ")
            append("if [ ! -e ").append(rootfsQ).append("/dev/urandom ]; then ")
                .append("mount --bind /dev ").append(rootfsQ).append("/dev 2>/dev/null || true; fi; ")
            append("HOME=/root SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt TMPDIR=/tmp chroot ")
                .append(rootfsQ).append(' ').append(guestCmd)
            if (inHostFile != null) {
                append(" < ").append(sq(inHostFile.absolutePath))
            }
            append("; RC=\$?; ")
            if (provider == PROVIDER_CODEX) {
                val outQ = sq(outHostFile.absolutePath)
                append("if [ -f ").append(outQ).append(" ]; then ")
                    .append("chown ").append(appUid).append(':').append(appUid).append(' ').append(outQ)
                    .append(" 2>/dev/null || chmod 644 ").append(outQ).append(" 2>/dev/null || true; fi; ")
            }
            append("exit \$RC")
        }

        val remoteScript = "echo ${PID_MARKER}\$\$ >&2; exec timeout -s KILL $guardSec sh -c ${sq(innerScript)}"

        var proc: Process? = null
        val remotePid = AtomicInteger(0)
        try {
            val p = ProcessBuilder("su", "-c", remoteScript).start()
            proc = p
            runCatching { p.outputStream.close() }

            val stdoutBuf = ByteArrayOutputStream()
            val stderrSb = StringBuilder()
            val tOut = Thread({ drainStream(p.inputStream, stdoutBuf, MAX_STDOUT_BYTES) }, "local-cli-su-out")
            val tErr = Thread({
                try {
                    p.errorStream.bufferedReader(Charsets.UTF_8).use { br ->
                        var seenPid = false
                        br.forEachLine { line ->
                            if (!seenPid && line.startsWith(PID_MARKER)) {
                                seenPid = true
                                remotePid.set(line.removePrefix(PID_MARKER).trim().toIntOrNull() ?: 0)
                            } else if (stderrSb.length < MAX_STDERR_BYTES) {
                                stderrSb.append(line).append('\n')
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "local-cli-su-err")
            tOut.isDaemon = true
            tErr.isDaemon = true
            tOut.start()
            tErr.start()

            val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                killProcessAndGroup(p)
                reapRemotePid(remotePid.get())
                tOut.join(500)
                tErr.join(500)
                return Result(
                    ok = false,
                    code = CODE_TIMEOUT,
                    message = "本地模型执行超时（${timeoutSec}s，su chroot）",
                    diag = Diagnostic(
                        backendUsed = "su-chroot",
                        exitCode = -1,
                        stderr = stderrSb.toString().trim(),
                        prootDiag = prootDiag,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }

            tOut.join(2000)
            tErr.join(2000)

            val exitCode = p.exitValue()
            val stdoutStr = stdoutBuf.toString(Charsets.UTF_8.name())
            val stderrStr = stderrSb.toString().trim()

            return interpretOutcome(
                backend = "su-chroot",
                provider = provider,
                exitCode = exitCode,
                stdout = stdoutStr,
                stderr = stderrStr,
                codexOutFile = if (provider == PROVIDER_CODEX) outHostFile else null,
                prootDiag = prootDiag,
                startedAt = startedAt,
            )
        } catch (t: Throwable) {
            return Result(
                ok = false,
                code = CODE_UNKNOWN,
                message = "su chroot 启动失败: ${t.message ?: t.javaClass.simpleName}",
                diag = Diagnostic(
                    backendUsed = "su-chroot",
                    exitCode = -1,
                    stderr = t.toString(),
                    prootDiag = prootDiag,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                ),
            )
        } finally {
            runCatching { proc?.let { if (it.isAlive) killProcessAndGroup(it) } }
            runCatching { if (inHostFile != null && inHostFile.exists()) inHostFile.delete() }
            runCatching { if (outHostFile.exists()) outHostFile.delete() }
        }
    }

    private fun interpretOutcome(
        backend: String,
        provider: String,
        exitCode: Int,
        stdout: String,
        stderr: String,
        codexOutFile: File?,
        prootDiag: String,
        startedAt: Long,
    ): Result {
        val elapsed = System.currentTimeMillis() - startedAt
        val diag = Diagnostic(
            backendUsed = backend,
            exitCode = exitCode,
            stderr = stderr,
            prootDiag = prootDiag,
            elapsedMs = elapsed,
        )

        if (exitCode != 0) {
            val combined = if (stderr.isNotBlank()) stderr else stdout.trim()
            val code = classifyError(combined)
            val detail = combined.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
                .takeLast(4)
                .joinToString(" | ")
                .take(400)
            val msg = if (detail.isNotEmpty()) {
                "$provider 退出码 $exitCode ($backend): $detail"
            } else {
                "$provider 退出码 $exitCode ($backend)"
            }
            return Result(ok = false, code = code, message = msg, diag = diag)
        }

        val text = when (provider) {
            PROVIDER_CODEX -> {
                val f = codexOutFile
                val fileText = if (f != null && f.isFile) {
                    runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                } else {
                    ""
                }
                fileText.trim()
            }
            PROVIDER_AGY -> stdout.trim()
            else -> ""
        }

        if (text.isEmpty()) {
            return Result(
                ok = false,
                code = CODE_EMPTY,
                message = "$provider 返回空输出 ($backend)",
                diag = diag,
            )
        }

        return Result(ok = true, text = text, diag = diag)
    }

    internal fun classifyError(errText: String): String {
        val lower = errText.lowercase()
        val authHints = listOf(
            "401",
            "unauthorized",
            "unauthenticated",
            "not logged in",
            "login required",
            "please log in",
            "sign in",
            "authentication",
            "invalid_api_key",
            "invalid api key",
            "auth.json",
            "token expired",
            "refresh_token",
            "refresh token",
            "missing credentials",
            "no credentials",
            "login_required",
        )
        if (authHints.any { lower.contains(it) }) {
            return CODE_AUTH_REQUIRED
        }

        val quotaHints = listOf(
            "429",
            "quota",
            "rate limit",
            "rate_limit",
            "insufficient_quota",
            "usage limit",
            "usage_limit",
            "limit exceeded",
            "too many requests",
            "billing",
            "exhausted",
            "capacity",
        )
        if (quotaHints.any { lower.contains(it) }) {
            return CODE_QUOTA_EXCEEDED
        }

        return CODE_UNKNOWN
    }

    private fun drainStream(input: InputStream, out: ByteArrayOutputStream, maxBytes: Int) {
        try {
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                if (total < maxBytes) {
                    val toWrite = minOf(n, maxBytes - total)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun extractPid(p: Process): Int {
        runCatching {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            return f.getInt(p)
        }
        val m = Regex("pid=(\\d+)").find(p.toString())
        return m?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    private fun killProcessAndGroup(p: Process) {
        val pid = extractPid(p)
        if (pid > 0) {
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        runCatching { p.destroyForcibly() }
    }

    private fun reapRemotePid(pid: Int) {
        if (pid <= 0) return
        val cmd = "kill -9 -- -$pid 2>/dev/null; kill -9 $pid 2>/dev/null; " +
            "for c in \$(pgrep -P $pid 2>/dev/null); do kill -9 -- -\$c 2>/dev/null; kill -9 \$c 2>/dev/null; done"
        runCatching {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            p.waitFor(5, TimeUnit.SECONDS)
            p.destroyForcibly()
        }
    }

    private fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
