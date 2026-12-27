package com.wjljh.andbna

import android.app.Application
import com.wjljh.andbna.data.initAppContext
import com.wjljh.andbna.local.PullBack
import com.wjljh.andbna.local.RuntimeInstaller
import com.wjljh.andbna.local.ShellJanitor
import com.wjljh.andbna.local.ShizukuShell

/**
 * 进程级入口。
 *
 * 「自动拉回」必须在**进程一起来**就上岗，而不是等到某个 Activity / Service 被创建：
 * 被看门狗 am start 拉回来、或只起了前台服务时，都不一定有 Activity 走 onCreate。
 * 先初始化进程级 Context 与 ShizukuShell.appCtx，再启动监督线程与清理器，避免早期回调读到未初始化状态。
 */
class AndbnAApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 进程一起即初始化全局 appContext（服务/广播场景无 Activity 也能安全读 settings）
        initAppContext(this)
        // 给 ShizukuShell 一个 App 级 ctx：它的 bind 硬门要按当前运行模式判断（必须在 PullBack.poke 之前赋值）
        ShizukuShell.appCtx = this
        PullBack.poke(this)
        // 兜底清理：su 起的一次性 shell 万一还是被落下了（客户端被杀、超时），在这里收掉，
        // 一个孤儿 ~70MB，攒一堆能把手机 RAM 吃穿。启动一次 + 之后每 10 分钟一次，root 模式才跑
        ShellJanitor.start(this)
        // 若本地模型运行环境已安装，启动时异步按当前网络刷新 etc/resolv.conf
        RuntimeInstaller.updateResolvConfIfInstalledAsync(this)
    }
}
