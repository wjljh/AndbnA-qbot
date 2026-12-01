package com.wjljh.andbna.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wjljh.andbna.local.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「发现新版本」的进程级状态。
 *
 * 状态页那张提示卡和全 App 唯一的「发现新版本」弹窗都读它；一个进程只自动检查一次
 * （切页、重组不会把检查打成轮询，真正的节流在 [Updater.autoCheck] 里：最短 30 分钟）。
 *
 * 启动顺序刻意是「先缓存、后联网」：断网或被 GitHub 限流时，上次查到的版本仍然立刻出卡
 * （缓存见 [Updater.cachedRelease]），联网只是去确认 / 覆盖它。
 */
object UpdateRuntime {

    /** 已发现的新版本；null = 没有要提示的（状态页 hero 下面那张提示卡读它） */
    var release by mutableStateOf<Updater.Release?>(null)
        private set

    /**
     * 要「当场弹窗」的那个版本；null = 不弹。
     *
     * 弹窗只读这一个状态（宿主 [UpdateFoundDialogHost] 挂在 App.kt 根 Box），
     * 所以「关于页立即检查」和「主页那次检查」弹出来的是同一个窗，不在页面里各写一套。
     */
    var dialog by mutableStateOf<Updater.Release?>(null)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val kicked = AtomicBoolean(false)

    fun triggerOnce(ctx: Context, currentVersionName: String) {
        if (!kicked.compareAndSet(false, true)) return
        scope.launch {
            val app = ctx.applicationContext
            // ① 本地缓存：不联网也要能看见上次的结果
            val cached = Updater.cachedRelease(app, currentVersionName)
            if (cached != null) release = cached
            // ② 联网确认（30 分钟节流仍在 autoCheck 里）；失败/跳过都不动缓存
            val fresh = Updater.autoCheck(app, currentVersionName)
            when {
                // 联网结论是「有新版本」→ 提示卡 + 当场弹窗（缓存只出卡，不弹：启动就弹太烦）
                fresh != null -> foundNow(fresh)
                // 联网结论是「已最新」→ 缓存被清掉了，卡也得跟着撤；
                // 失败 / 被节流不会删缓存，所以这时保留缓存卡
                cached != null && Updater.readCache(app) == null -> release = null
            }
        }
    }

    /** 后台检查（服务里每天 12 点那次）发现新版本：只出提示卡，不打断手上的操作 */
    fun found(release: Updater.Release) {
        this.release = release
    }

    /** 用户自己点的检查（关于页「立即检查」）发现新版本：提示卡 + 当场弹窗 */
    fun foundNow(release: Updater.Release) {
        this.release = release
        dialog = release
    }

    /** 主页那张提示卡被点：把已知的这个版本弹成对话框，不再联网 */
    fun popup(release: Updater.Release) {
        dialog = release
    }

    /** 关窗（「稍后」/ 返回键 / 「立即更新」都走这里）；点完只关窗，提示卡照旧留着 */
    fun dismissDialog() {
        dialog = null
    }
}
