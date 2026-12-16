package com.wjljh.andbna.local

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.wjljh.andbna.MainActivity

/**
 * 开机自启。
 *
 * 为什么加它：之前想靠 root 在 /data/adb/service.d/ 里 am 起前台服务，
 * 实测被系统拦（non-exported 服务不接受外部 uid，root 也不行）。
 * 而 BOOT_COMPLETED 是系统自己发起的启动，不受这条限制 —— 这也是
 * 所有需要常驻的 App 的标准做法，而且**不需要 root**。
 *
 * root 模式仍然有价值：电池白名单 + 掉线后能把它拉回来。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        // 尊重用户「停止全部」意图与设置页「开机自动启动」开关
        if (PullBack.isUserStopped(context)) return
        val autoStart = context.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)
            .getString("auto_start", "1") != "0"
        if (!autoStart) return

        // BotStore.load 含磁盘 IO 与 Keystore 解密：移出主线程，并捕获 FGS 启动受限异常降级提醒
        val app = context.applicationContext
        val pending = goAsync()
        Thread({
            try {
                val bots = BotStore.load(app)
                if (bots.none { it.enabled && it.appid.isNotBlank() && it.secret.isNotBlank() }) return@Thread
                try {
                    BotService.start(app)
                } catch (e: Throwable) {
                    val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        e is ForegroundServiceStartNotAllowedException
                    Log.w(
                        TAG,
                        "开机自启拉起前台服务受限（restricted=$restricted）：" +
                            (e.message ?: e.javaClass.simpleName),
                    )
                    // 受限时发一条提醒通知，同时唤醒看门狗在 root/ADB 模式下接手恢复
                    notifyBootDeferred(app)
                    runCatching { PullBack.poke(app) }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }, "boot-start").start()
    }

    private fun notifyBootDeferred(ctx: Context) {
        RunNotification.ensureOnChannel(ctx)
        val open = PendingIntent.getActivity(
            ctx,
            NOTIF_ID_BOOT,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, RunNotification.CHANNEL_ON)
            .setContentTitle(BotService.TITLE)
            .setContentText("系统限制了开机后台启动，点此打开应用以启动 bot")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID_BOOT, n)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val NOTIF_ID_BOOT = 4712
    }
}
