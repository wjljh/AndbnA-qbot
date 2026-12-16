package com.wjljh.andbna.local

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.wjljh.andbna.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 更新包的校验与安装（三条路径）。
 *
 * 校验四条，与 SukiSU 的 verifyApk() 一致，任意一条不过就发「更新包校验失败」并停手：
 *  ① 包名 == BuildConfig.APPLICATION_ID（本包，debug/release 各自比对各自的 applicationId）；
 *  ② versionCode **严格大于**已安装版本；
 *  ③ ABI 匹配（包内 lib/<abi>/ 与本机 Build.SUPPORTED_ABIS 有交集）；
 *  ④ 签名与已安装版本一致（比对 PackageManager 给出的签名证书）。
 *
 * 安装分三种模式：
 *  · root：`cat apk | pm install -S <size>` —— 走 su 把字节流灌进 pm 的 stdin，
 *    不让 pm 自己去开 App 私有目录（SELinux 会拦）；
 *  · ADB(Shizuku)：同一条命令，字节流经 binder 传文件描述符到 shell 进程再灌进 pm；
 *  · 普通：PackageInstaller 建 session → 写入 → commit；没有「安装未知应用」权限先引导去开，
 *    仍然失败就用 FileProvider + ACTION_VIEW 交给系统安装器。
 */
object UpdateInstaller {

    private const val TAG = "更新"

    /** 完成通知点下来的动作：MainActivity 收到后校验一次性 token 与私有目录文件名再装 */
    const val ACTION_INSTALL = "com.wjljh.andbna.action.UPDATE_INSTALL"
    const val EXTRA_PATH = "path"
    const val EXTRA_NAME = "apk_name"
    const val EXTRA_TOKEN = "install_token"

    private const val PREF_PENDING = "andbna_update_install"
    private const val KEY_TOKEN = "token"
    private const val KEY_NAME = "name"
    private const val KEY_SHA256 = "sha256"
    private val SAFE_APK_NAME = Regex("^[A-Za-z0-9._-]+\\.apk$")
    private val pendingLock = Any()

    data class PendingInstall(val apk: File, val sha256: String)

    /** 校验是否为合法纯 APK 文件名，拒绝路径分隔符与穿越。 */
    internal fun isSafeApkName(name: String): Boolean =
        name.isNotBlank() && SAFE_APK_NAME.matches(name) && !name.contains("..")

    /** 仅接受私有 updateDir 下的非符号链接普通文件，防止外部传入任意路径或符号链接 TOCTOU。 */
    internal fun resolveTrustedApk(updateDir: File, rawName: String): File? {
        val name = rawName.trim()
        if (!isSafeApkName(name)) return null
        return try {
            val base = updateDir.canonicalFile
            val rawFile = File(base, name)
            if (Files.isSymbolicLink(rawFile.toPath())) return null
            val canon = rawFile.canonicalFile
            if (canon.parentFile != base || !canon.isFile) null else canon
        } catch (_: Throwable) {
            null
        }
    }

    /** 计算文件 SHA-256 十六进制摘要（用于下载后登记与安装前防 TOCTOU 复核）。 */
    internal fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 下载完成登记一次性安装票据（落私有 prefs，跨进程重启仍有效，外部应用无法伪造）。 */
    fun registerPendingInstall(ctx: Context, apkName: String, sha256: String): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        synchronized(pendingLock) {
            ctx.getSharedPreferences(PREF_PENDING, Context.MODE_PRIVATE).edit()
                .putString(KEY_TOKEN, token)
                .putString(KEY_NAME, apkName.trim())
                .putString(KEY_SHA256, sha256.lowercase())
                .commit()
        }
        return token
    }

    /** 校验并消费一次性票据；不匹配或文件不在私有 updateDir 时静默拒绝并记日志。 */
    fun consumePendingInstall(ctx: Context, name: String, token: String): PendingInstall? {
        val cleanName = name.trim()
        val cleanToken = token.trim()
        if (!isSafeApkName(cleanName) || cleanToken.isBlank()) {
            Log.w(TAG, "更新：拒绝非法安装请求（文件名或票据无效）")
            return null
        }
        val expectedSha = synchronized(pendingLock) {
            val sp = ctx.getSharedPreferences(PREF_PENDING, Context.MODE_PRIVATE)
            val storedToken = sp.getString(KEY_TOKEN, "").orEmpty()
            val storedName = sp.getString(KEY_NAME, "").orEmpty()
            val storedSha = sp.getString(KEY_SHA256, "").orEmpty()
            val match = storedToken.isNotEmpty() &&
                MessageDigest.isEqual(
                    storedToken.toByteArray(Charsets.UTF_8),
                    cleanToken.toByteArray(Charsets.UTF_8),
                ) &&
                storedName == cleanName
            if (!match) return@synchronized null
            sp.edit().clear().commit()
            storedSha
        }
        if (expectedSha == null) {
            Log.w(TAG, "更新：拒绝未授权或已过期的安装请求")
            return null
        }
        val apk = resolveTrustedApk(UpdateDownloadService.dir(ctx), cleanName)
        if (apk == null) {
            Log.w(TAG, "更新：安装包不在受信任私有目录或为符号链接，已拒绝")
            return null
        }
        return PendingInstall(apk, expectedSha)
    }

    private const val CHANNEL = UpdateDownloadService.CHANNEL
    private const val ID_RESULT = 4803

    /** 校验结论：ok=false 时 [reason] 直接进通知，写人话 */
    data class Check(val ok: Boolean, val reason: String = "")

    fun verify(ctx: Context, apk: File): Check {
        if (!apk.isFile || apk.length() <= 0L) return Check(false, "安装包不存在或为空")
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val arch = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
            ?: return Check(false, "读不出安装包信息（文件损坏或不是 APK）")
        // ABI/签名都要靠 sourceDir 指向这个文件才算得出来
        arch.applicationInfo?.let {
            it.sourceDir = apk.absolutePath
            it.publicSourceDir = apk.absolutePath
        }

        // ① 包名
        if (arch.packageName != BuildConfig.APPLICATION_ID) {
            return Check(false, "包名不符：" + arch.packageName + " ≠ " + BuildConfig.APPLICATION_ID)
        }

        // ② 版本号必须更高
        val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            arch.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            arch.versionCode.toLong()
        }
        val installed = runCatching {
            val self = pm.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) self.longVersionCode
            else {
                @Suppress("DEPRECATION")
                self.versionCode.toLong()
            }
        }.getOrDefault(0L)
        if (newCode <= installed) return Check(false, "版本不高于已安装：$newCode ≤ $installed")

        // ③ ABI
        val abis = apkAbis(apk)
        if (abis.isNotEmpty() && abis.none { Build.SUPPORTED_ABIS.contains(it) }) {
            return Check(false, "ABI 不匹配：包内 " + abis.joinToString("/") + "，本机 " +
                Build.SUPPORTED_ABIS.joinToString("/"))
        }

        // ④ 签名（支持多签名全集合比对与 APK v3 证书轮转链校验）
        val mine = installedSigningProfile(pm, ctx.packageName)
        val theirs = archiveSigningProfile(arch)
        if (mine == null || theirs == null) return Check(false, "读不出签名（无法确认是自己的包）")
        if (!signaturesCompatible(mine, theirs)) return Check(false, "签名与已安装版本不一致")

        return Check(true)
    }

    /** 校验通过才装；强制限定在私有 updateDir 内并在校验前后复核摘要，关闭 TOCTOU 时间窗。 */
    fun verifyAndInstall(ctx: Context, apk: File, expectedSha256: String = "") {
        val trusted = resolveTrustedApk(UpdateDownloadService.dir(ctx), apk.name)
        if (trusted == null || trusted.canonicalPath != runCatching { apk.canonicalPath }.getOrNull()) {
            Log.w(TAG, "更新：拒绝非受信任路径安装（" + apk.name + "）")
            notify(ctx, "更新包校验失败", "安装包路径不受信任")
            return
        }
        val preSha = runCatching { sha256Hex(trusted) }.getOrNull()
        if (preSha == null || (expectedSha256.isNotBlank() && !preSha.equals(expectedSha256, ignoreCase = true))) {
            Log.w(TAG, "更新：安装包摘要与下载记录不一致，疑似被篡改")
            notify(ctx, "更新包校验失败", "安装包完整性校验未通过")
            return
        }
        val c = verify(ctx, trusted)
        if (!c.ok) {
            Log.w(TAG, "更新：校验失败（" + c.reason + "）")
            notify(ctx, "更新包校验失败", c.reason)
            return
        }
        val postSha = runCatching { sha256Hex(trusted) }.getOrNull()
        if (postSha == null || postSha != preSha) {
            Log.w(TAG, "更新：校验后安装包发生变更，已中止安装")
            notify(ctx, "更新包校验失败", "安装包在校验期间发生变化")
            return
        }
        Log.i(TAG, "更新：校验通过（" + trusted.name + "，" + trusted.length() + " 字节）")
        when (ModeStore.get(ctx) ?: RunMode.NORMAL) {
            RunMode.ROOT -> installRoot(ctx, trusted, preSha)
            RunMode.ADB -> installAdb(ctx, trusted, preSha)
            RunMode.NORMAL -> installNormal(ctx, trusted)
        }
    }

    // ── root ────────────────────────────────────────────────────────────────

    /**
     * `pm install -S <size>` 读 stdin：把 APK 字节从 App 进程灌进 su 里那个 pm。
     * 不带 `-r`：四条校验已保证 versionCode 比已装的新，这是正常升级，不需要强制覆盖。
     */
    private fun installRoot(ctx: Context, apk: File, expectedSha256: String) {
        val size = apk.length()
        Thread({
            var p: Process? = null
            val out = StringBuilder()
            try {
                if (Files.isSymbolicLink(apk.toPath()) || sha256Hex(apk) != expectedSha256) {
                    Log.w(TAG, "更新：root 安装前摘要复核失败")
                    notify(ctx, "更新包校验失败", "安装包完整性校验未通过")
                    return@Thread
                }
                // timeout 兜底：客户端死了也不留一个卡住的 pm
                p = ProcessBuilder("su", "-c", "exec timeout -s KILL 180 pm install -S " + size)
                    .redirectErrorStream(true)
                    .start()
                val proc = p
                val reader = Thread {
                    runCatching {
                        proc.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') }
                    }
                }
                reader.start()
                runCatching {
                    FileInputStream(apk).use { input -> proc.outputStream.use { input.copyTo(it) } }
                }.onFailure { Log.w(TAG, "更新：写 su stdin 失败（" + it.message + "）") }
                val done = proc.waitFor(180, TimeUnit.SECONDS)
                reader.join(2_000)
                val text = out.toString().trim()
                if (done && text.contains("Success", ignoreCase = true)) {
                    Log.i(TAG, "更新：root 安装已提交（" + text.replace('\n', ' ') + "）")
                } else {
                    Log.w(TAG, "更新：root 安装失败（done=" + done + "，" + text.ifBlank { "无输出" } + "）")
                    notify(ctx, "更新失败", "root 安装失败：" + text.ifBlank { "pm 没有输出" }.take(120))
                }
            } catch (e: Throwable) {
                Log.w(TAG, "更新：root 安装异常（" + (e.message ?: e.javaClass.simpleName) + "）")
                notify(ctx, "更新失败", "root 安装异常：" + (e.message ?: ""))
            } finally {
                runCatching { p?.destroy() }
            }
        }, "update-install-root").start()
    }

    // ── ADB(Shizuku) ────────────────────────────────────────────────────────

    /** 同一条 pm install 命令，字节流经 binder 送进 shell 进程（shell 读不到 App 私有目录） */
    private fun installAdb(ctx: Context, apk: File, expectedSha256: String) {
        Thread({
            try {
                if (Files.isSymbolicLink(apk.toPath()) || sha256Hex(apk) != expectedSha256) {
                    Log.w(TAG, "更新：ADB 安装前摘要复核失败")
                    notify(ctx, "更新包校验失败", "安装包完整性校验未通过")
                    return@Thread
                }
                if (!ShizukuShell.ensureForUse(ctx, waitMs = 4_000L)) {
                    Log.w(TAG, "更新：ADB 通道不可用（" + ShizukuShell.lastError + "）")
                    notify(ctx, "更新失败", "Shizuku 通道不可用：" + ShizukuShell.lastError.ifBlank { "没绑定上" })
                    return@Thread
                }
                val text = ShizukuShell.pmInstall(apk, apk.length())
                if (text.contains("Success", ignoreCase = true)) {
                    Log.i(TAG, "更新：ADB 安装已提交（" + text.replace('\n', ' ') + "）")
                } else {
                    Log.w(TAG, "更新：ADB 安装失败（" + text.ifBlank { "无输出" } + "）")
                    notify(ctx, "更新失败", "ADB 安装失败：" + text.ifBlank { "pm 没有输出" }.take(120))
                }
            } catch (e: Throwable) {
                Log.w(TAG, "更新：ADB 安装异常（" + (e.message ?: e.javaClass.simpleName) + "）")
                notify(ctx, "更新失败", "ADB 安装异常：" + (e.message ?: ""))
            }
        }, "update-install-adb").start()
    }

    // ── 普通模式 ────────────────────────────────────────────────────────────

    private fun installNormal(ctx: Context, apk: File) {
        Thread({
            val pm = ctx.packageManager
            val allowed = runCatching { pm.canRequestPackageInstalls() }.getOrDefault(true)
            if (!allowed) {
                Log.w(TAG, "更新：没有「安装未知应用」权限，引导去开")
                notify(ctx, "需要允许安装未知应用", "在设置里给本应用打开「安装未知应用」，再点完成通知装一次")
                runCatching {
                    ctx.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + ctx.packageName),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
                // 引导授权后直接返回，不能继续拉起安装会话顶掉授权设置页
                return@Thread
            }
            val committed = runCatching { sessionInstall(ctx, apk) }.getOrElse { e ->
                Log.w(TAG, "更新：PackageInstaller 失败（" + (e.message ?: e.javaClass.simpleName) + "）")
                false
            }
            // 仍失败（有的 ROM 不给 PackageInstaller 机会）→ 交给系统安装器
            if (!committed) openSystemInstaller(ctx, apk)
        }, "update-install-normal").start()
    }

    /** PackageInstaller：建 session → 写满 base.apk → commit（系统会弹自己的确认页） */
    private fun sessionInstall(ctx: Context, apk: File): Boolean {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            runCatching { setSize(apk.length()) }
        }
        val id = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(id).use { session ->
                val out = session.openWrite("base.apk", 0L, apk.length())
                try {
                    FileInputStream(apk).use { it.copyTo(out) }
                    out.flush()
                    session.fsync(out)
                } finally {
                    runCatching { out.close() }
                }
                val report = Intent(ctx, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(ctx, id, report, flags)
                session.commit(pending.intentSender)
                committed = true
            }
        } catch (e: Throwable) {
            if (!committed) runCatching { installer.abandonSession(id) }
            throw e
        }
        Log.i(TAG, "更新：已提交系统安装")
        return true
    }

    /** 最后一条路：FileProvider 给系统安装器一个可读 uri */
    private fun openSystemInstaller(ctx: Context, apk: File) {
        val uri = runCatching {
            FileProvider.getUriForFile(ctx, ctx.packageName + ".updatefp", apk)
        }.getOrElse { e ->
            Log.w(TAG, "更新：拿不到 FileProvider uri（" + e.message + "）")
            notify(ctx, "更新失败", "系统安装器无法打开安装包：" + (e.message ?: ""))
            return
        }
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure { e ->
            Log.w(TAG, "更新：拉起系统安装器失败（" + e.message + "）")
            notify(ctx, "更新失败", "拉起系统安装器失败：" + (e.message ?: ""))
        }
    }

    // ── 校验用到的小工具 ────────────────────────────────────────────────────

    /** 包里的 ABI 列表：读 zip 的 lib/<abi>/ 目录名（armeabi-v7a 这类带连字符的名字原样返回） */
    private fun apkAbis(apk: File): List<String> = runCatching {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("lib/") && it.count { c -> c == '/' } >= 2 }
                .map { it.split('/')[1] }
                .filter { it.isNotBlank() }
                .toSet()
                .toList()
        }
    }.getOrDefault(emptyList())

    /** 签名证书指纹轮廓：区分多签名全集合与单签名证书轮转历史（history 按旧→新排列，末项为当前签名）。 */
    internal data class SigningProfile(
        val multipleSigners: Boolean,
        val certDigests: List<String>,
    )

    private fun certSha256Hex(sig: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun installedSigningProfile(pm: PackageManager, pkg: String): SigningProfile? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        extractSigningProfile(pm.getPackageInfo(pkg, flags))
    }.getOrNull()

    private fun archiveSigningProfile(info: PackageInfo): SigningProfile? =
        runCatching { extractSigningProfile(info) }.getOrNull()

    private fun extractSigningProfile(info: PackageInfo): SigningProfile? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return null
            val multi = si.hasMultipleSigners()
            val raw = if (multi) si.apkContentsSigners else si.signingCertificateHistory
            val digests = raw?.map { certSha256Hex(it) }.orEmpty()
            return if (digests.isEmpty()) null else SigningProfile(multi, digests)
        }
        @Suppress("DEPRECATION")
        val raw = info.signatures
        val digests = raw?.map { certSha256Hex(it) }.orEmpty()
        if (digests.isEmpty()) return null
        return SigningProfile(multipleSigners = digests.size > 1, certDigests = digests)
    }

    /**
     * 校验安装包签名与已安装版本兼容：
     *  · 多签名：双方签名者证书全集合必须完全一致（忽略顺序）；
     *  · 单签名/轮转：新包的签名历史（经 PackageManager 校验的 v3 轮转链）必须包含已安装版本的当前签名（history 末项）。
     *    既支持常规同证书升级，也支持 [A] → [A, B] 密钥轮转，同时拒绝回退到旧证书 [A, B] → [A] 或无关证书 [C]。
     */
    internal fun signaturesCompatible(installed: SigningProfile, archive: SigningProfile): Boolean {
        if (installed.certDigests.isEmpty() || archive.certDigests.isEmpty()) return false
        if (installed.multipleSigners || archive.multipleSigners) {
            return installed.multipleSigners == archive.multipleSigners &&
                installed.certDigests.toSet() == archive.certDigests.toSet()
        }
        val currentInstalled = installed.certDigests.last()
        return currentInstalled in archive.certDigests
    }

    // ── 通知 ────────────────────────────────────────────────────────────────

    fun notify(ctx: Context, title: String, text: String) {
        UpdateDownloadService.ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .build()
        runCatching {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID_RESULT, n)
        }
    }
}

/** PackageInstaller 的 commit 回执：处理待用户确认弹窗与最终结果 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().trim()
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    Log.w("更新", "更新：系统未返回安装确认页 Intent")
                    UpdateInstaller.notify(context, "更新失败", "无法打开系统安装确认页")
                    return
                }
                runCatching {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { e ->
                    Log.w("更新", "更新：拉起系统安装确认页失败（" + (e.message ?: e.javaClass.simpleName) + "）")
                    UpdateInstaller.notify(context, "更新失败", "拉起系统安装确认页失败：" + (e.message ?: ""))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i("更新", "更新：系统安装完成")
            }
            else -> {
                Log.w("更新", "更新：系统安装未完成（" + msg.ifBlank { "状态码 $status" } + "）")
                val detail = if (msg.isNotBlank()) "系统安装器：$msg" else "安装被取消"
                UpdateInstaller.notify(context, "更新失败", detail)
            }
        }
    }
}
