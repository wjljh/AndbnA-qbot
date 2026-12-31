package com.wjljh.andbna.local

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.chaquo.python.Kwarg
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.wjljh.andbna.BuildConfig
import com.wjljh.andbna.MainActivity
import com.wjljh.andbna.local.BotStore.chatProb
import com.wjljh.andbna.local.BotStore.groupAutochat
import com.wjljh.andbna.local.BotStore.groupAutochatOverride
import com.wjljh.andbna.local.BotStore.llmApi
import com.wjljh.andbna.local.BotStore.llmJudgeModel
import com.wjljh.andbna.local.BotStore.llmKey
import com.wjljh.andbna.local.BotStore.llmModel
import com.wjljh.andbna.local.BotStore.llmProvider
import com.wjljh.andbna.local.BotStore.llmSearchModel
import com.wjljh.andbna.local.BotStore.llmSummaryModel
import com.wjljh.andbna.local.BotStore.llmVisionModel
import com.wjljh.andbna.local.BotStore.localModel
import com.wjljh.andbna.local.BotStore.localTimeoutSec
import com.wjljh.andbna.local.BotStore.replyJudge
import com.wjljh.andbna.local.BotStore.searchAuth
import com.wjljh.andbna.local.BotStore.searchBase
import com.wjljh.andbna.local.BotStore.searchProvider
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * 纯 APK 模式的托管入口：把「所有启用的 bot」一起跑起来。
 *
 * 为什么是前台服务：Android 会随时回收后台进程，而 QQ 官方机器人断线期间
 * 平台不补发消息 —— 被杀了就是真丢消息。前台服务把进程钉住。
 */
class BotService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 这里只做**不耗时**的事，而且**第一件事就是 startForeground**。
     *
     * 系统给 startForegroundService() 的窗口只有 10 秒：超时抛
     * ForegroundServiceDidNotStartInTimeException，**整个进程被杀**（真机复现：装完包 / 开机后
     * bot 没起来）。以前是先把 python 起起来、连 ws、读 localbots.json，最后才 startForeground ——
     * 冷启动一旦超过 10 秒就必然踩这条线。现在顺序反过来：先挂「正在启动…」占住前台位置，
     * 耗时的初始化交给 [startInit] 里的协程。
     */
    @Volatile
    private var inForeground: Boolean = false

    private fun promoteForeground(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        inForeground = true
    }

    private fun demoteForeground(remove: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(if (remove) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(remove)
        }
        inForeground = false
    }

    override fun onCreate() {
        super.onCreate()
        activeService = this
        // BotHost 的 appCtx 以前只由 Activity 塞（MainActivity / 三个页面）：
        // 开机广播、看门狗 am start-foreground-service、WakeActivity 这三条路**没有任何 Activity**，
        // ctx 一直是 null → startAll 的 ensure() 立刻返回 null → bot 根本没起（真机实测：
        // 只留下一条假「运行中」通知）。服务自己也有 context，这里先塞进去。
        BotHost.init(this)
        // 渠道必须先建好，否则这条「正在启动」在 Android 8+ 上落不了地（复用运行通知的同一条渠道）
        RunNotification.ensureOnChannel(this)
        promoteForeground(buildNotification(TITLE, TEXT_STARTING, RunNotification.CHANNEL_ON))
        Log.i(TAG, "前台服务：已先占前台（" + TEXT_STARTING + "），耗时初始化放到协程里做")
        // 渠道按落盘状态备好（顺带清掉旧版本遗留的「不显示」渠道）
        RunNotification.ensureChannels(this)
        // 记录服务本次启动的墙钟时间：hero 的「已运行」用它算，跨页面/进程重启都不丢
        com.wjljh.andbna.ui.Prefs.put(this, "svc_started_at", System.currentTimeMillis().toString())
        // 前台服务起来就保证「自动拉回」的监督在跑（ADB/root 满足条件时无需用户点任何开关）
        PullBack.supervise(this)
        // 每天中午 12:00 的那次更新检查：前台服务本来就在跑，一个 10 分钟醒一次的轻循环即可
        startDailyUpdateLoop()
    }

    /** 每日 12 点检查的协程作用域 / 任务（服务销毁时一起取消） */
    private val dailyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dailyJob: Job? = null

    /**
     * 轻量循环：不引入 WorkManager（前台服务常驻，系统调度器那套反而多一层不可控）。
     * 每 [DAILY_TICK_MS] 醒一次问 [Updater.dailyCheckIfDue]：过了今天 12:00 且上次检查早于 12:00 才联网。
     */
    private fun startDailyUpdateLoop() {
        if (dailyJob?.isActive == true) return
        dailyJob = dailyScope.launch {
            while (isActive) {
                try {
                    val found = Updater.dailyCheckIfDue(this@BotService, BuildConfig.VERSION_NAME)
                    if (found != null) {
                        // 进程里有人开着状态页就顺手出卡，不然下次开页也有缓存可读
                        runCatching { com.wjljh.andbna.ui.UpdateRuntime.found(found) }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "更新：每日检查异常（" + (e.message ?: e.javaClass.simpleName) + "）")
                }
                delay(DAILY_TICK_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 运行通知关闭时服务可能已退回后台；若再次经 startForegroundService 拉入，必须在任何 stopSelf/异步分支前同步进前台
        if (!inForeground && intent?.action != ACTION_REFRESH) {
            RunNotification.ensureOnChannel(this)
            val label = if (intent?.action == ACTION_STOP) TEXT_RUNNING else TEXT_STARTING
            promoteForeground(buildNotification(TITLE, label, RunNotification.CHANNEL_ON))
        }
        if (intent?.action == ACTION_STOP) {
            BotHost.stopAllAsync()
            demoteForeground(remove = true)
            stopSelf()
            return START_NOT_STICKY
        }
        // 「停止全部」的标记还在、又不是用户自己点的启动（没有 EXTRA_USER_START）：
        // 这条拉起来自系统（START_STICKY 粘性重启 / 开机广播 / 外部 am / 看门狗跳板），
        // 尊重用户的停止意图 —— 不上线，并且别留「服务退了但 Python 里还连着」的半死状态。
        val userStart = intent?.getBooleanExtra(EXTRA_USER_START, false) == true
        if (PullBack.isUserStopped(this) && !userStart) {
            val why = if (intent == null) "系统重启" else "系统重启/粘性重启"
            BotHost.logNote("跳过启动：用户已停止全部（来源=" + why + "）")
            Log.i(TAG, "跳过启动：用户已停止全部（来源=" + why + "）")
            // 幂等：真停一遍 python（关 http / 停 loop / 提升 generation），不留半死连接
            BotHost.stopAllAsync()
            demoteForeground(remove = true)
            stopSelf()
            return START_NOT_STICKY
        }
        if (userStart) {
            BotHost.logNote("启动：用户手动启动（已清停顿标记）")
            Log.i(TAG, "启动：用户手动启动（已清停顿标记）")
        }
        // ACTION_REFRESH 只重挂通知（设置页刚切换了开关），不重启 bot
        if (intent?.action == ACTION_REFRESH) {
            // 通知内容就写「运行中」，不要把逐条启动结果塞进通知栏
            applyNotification()
        } else {
            // 这里**绝不能**同步做初始化：入口已占住前台，慢活在协程里做
            startInit()
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId, -1)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId, fgsType)
    }

    private fun handleTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "前台服务收到系统超时通知（fgsType=$fgsType），正在优雅停止")
        BotHost.logNote("前台服务：收到系统超时通知，准备退出")
        BotHost.stopAllAsync()
        demoteForeground(remove = true)
        stopSelf(startId)
    }

    /** 初始化协程：起 python / 推运行时配置 / 连 ws / 读 localbots.json —— 都是可能十几秒的活 */
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initJob: Job? = null

    /** 通知与服务状态这几步回主线程做（跟 onStartCommand 同一线程，不和 applyNotification 交错） */
    private val main = Handler(Looper.getMainLooper())

    /**
     * 把原来**同步**在 onStartCommand 里做的初始化挪进 IO 协程。
     *
     * 前台位置在 onCreate 就占住了，所以这里慢多久都不会再触发
     * ForegroundServiceDidNotStartInTimeException。收尾只有两种：
     *   成功 → 通知换「运行中」（[onStarted]）
     *   失败 → 通知换「启动失败：<原因>」并 stopSelf（[onStartFailed]）
     */
    private fun startInit() {
        if (initJob?.isActive == true) return
        initJob = initScope.launch {
            val (ok, detail) = BotHost.startAllResult(this@BotService)
            // 留痕放这边（IO 线程）：logNote 走 python，失败路径上它也可能触发一次 Python.start
            if (!ok) runCatching { BotHost.logNote("前台服务：初始化失败（" + detail + "）") }
            main.post {
                // 这期间服务被停掉了或已被新实例替换：别去动已经销毁的旧实例，
                // 顺手把可能起了一半的 python 异步收尾，避免主线程抢 GIL
                if (activeService !== this@BotService) BotHost.stopAllAsync()
                else if (ok) onStarted()
                else onStartFailed(detail)
            }
        }
    }

    /** 初始化成功：通知从「正在启动…」换成「运行中」，前台状态按用户开关重挂一次 */
    private fun onStarted() {
        applyNotification()
        Log.i(TAG, "初始化完成：通知改为「" + TEXT_RUNNING + "」")
    }

    /**
     * 初始化真失败（python 都没起来 / 运行时配置推不进去）：绝不留一条死在「正在启动」的通知 ——
     * 先把它换成一条**可划掉**的「启动失败：<原因>」，再用 DETACH 让这条通知脱离服务留在栏里
     * （用户看得见原因），最后 stopSelf 退服务。
     */
    private fun onStartFailed(reason: String) {
        val why = reason.replace("\n", " ").trim().ifBlank { "未知原因" }
        Log.w(TAG, "初始化失败：" + why)
        runCatching {
            promoteForeground(
                buildNotification(TITLE, TEXT_FAILED + why.take(80), RunNotification.CHANNEL_ON, ongoing = false),
            )
            demoteForeground(remove = false)
        }
        // python 可能起了半截：后台线程真停一遍，别阻塞主线程也不留半死连接
        BotHost.stopAllAsync()
        stopSelf()
    }

    /**
     * 按开关决定「前台服务 + 通知」还是「只留服务」：
     *  开 → IMPORTANCE_LOW 渠道挂通知，服务处于前台状态；
     *  关 → stopForeground(STOP_FOREGROUND_REMOVE)：通知真的消失，服务还在但不再是前台服务。
     *
     * 关闭时也先 startForeground 一次：context.startForegroundService 要求 10 秒内必须进前台，
     * 先进再退是合法顺序；否则冷启动即抛 ForegroundServiceDidNotStartInTimeException。
     */
    private fun applyNotification(text: String = TEXT_RUNNING) {
        val on = RunNotification.enabled(this)
        if (on) {
            RunNotification.ensureOnChannel(this)
            promoteForeground(buildNotification(TITLE, text, RunNotification.CHANNEL_ON))
            Log.i(TAG, "运行通知：开（前台服务+通知）")
        } else {
            promoteForeground(buildNotification(TITLE, text, RunNotification.CHANNEL_ON))
            demoteForeground(remove = true)
            RunNotification.cancel(this)
            Log.i(TAG, "运行通知：关（已退出前台，通知已移除）")
        }
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        inForeground = false
        runCatching { initJob?.cancel() }
        runCatching { initScope.cancel() }
        runCatching { dailyJob?.cancel() }
        runCatching { dailyScope.cancel() }
        BotHost.stopAllAsync()
        // 顺手把 Shizuku 的 UserService 解绑：只靠 binder 断开去回收并不可靠（实测 Shizuku 13.7
        // 在客户端进程消失后会把 `<包名>:shell` 的 app_process 留成 PPID=1 的孤儿），
        // 这里有 onDestroy 就有机会显式退掉；force-stop 之类叫不到 onDestroy 的情况交给 ShellJanitor 兜底
        runCatching { ShizukuShell.unbind("前台服务销毁") }
        super.onDestroy()
    }

    private fun buildNotification(
        title: String,
        text: String,
        channel: String = CHANNEL_ID,
        ongoing: Boolean = true,
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, channel)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(ongoing)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "BotService"

        /** 当前存活的服务实例引用，避免旧实例 onDestroy 覆盖新实例 onCreate 的状态。 */
        @Volatile
        private var activeService: BotService? = null

        /** 服务活着就是 true。冷启动时先用它把「运行中」显示出来，不用等 Python 起来。 */
        val alive: Boolean
            get() = activeService != null

        const val CHANNEL_ID = RunNotification.CHANNEL_ON
        const val NOTIF_ID = 4711
        /** 通知标题与三段状态文案：一条通知只换第二行 */
        const val TITLE = "AndbnA"
        const val TEXT_STARTING = "正在启动…"
        const val TEXT_RUNNING = "运行中"
        const val TEXT_FAILED = "启动失败："
        const val ACTION_START = "com.wjljh.andbna.START_LOCAL"
        const val ACTION_STOP = "com.wjljh.andbna.STOP_LOCAL"
        const val ACTION_REFRESH = "com.wjljh.andbna.REFRESH_NOTIF"

        /** 每日 12 点检查的醒来自：10 分钟（起服务先查一次，之后每 10 分钟一轮） */
        private const val DAILY_TICK_MS = 10L * 60L * 1000L

        /** start() 的来源标记：只有用户自己点「启动」才带，onStartCommand 见它才放行 */
        const val EXTRA_USER_START = "com.wjljh.andbna.USER_START"

        fun start(context: Context, userStart: Boolean = false) {
            val i = Intent(context, BotService::class.java).apply {
                action = ACTION_START
                if (userStart) putExtra(EXTRA_USER_START, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        /**
         * 设置页切开关后调：服务活着就让 onStartCommand 按新状态重挂一次通知（不重启 bot）。
         * 服务没在跑时什么都不做 —— 下次启动 onCreate/onStartCommand 会自己按落盘值建渠道。
         */
        fun refreshNotification(context: Context) {
            if (!alive) return
            val i = Intent(context, BotService::class.java).apply { action = ACTION_REFRESH }
            runCatching { context.startService(i) }
        }

        /**
         * 停服务。**必须先真停 Python，再 stopService**：
         * stopService 只销毁服务、不动 python 里那些 botpy 连接，顺序反了就是
         * 「前台通知没了、服务没了，bot 还在群里回话」。
         * stop_all 内部走 stop_one（关 http + 停 loop + 提升 generation），且是幂等的，
         * 所以界面里后面再补一次 BotHost.stopAll() 也不会有第二次动作。
         */
        fun stop(context: Context) {
            BotHost.stopAllAsync()
            context.stopService(Intent(context, BotService::class.java))
        }

        /**
         * 用户**手动**点「停止」（状态页 / Hero 详情 / 控制条 / Bot 页的「停止全部」）。
         *
         * 顺序就是这件事的全部：**先写停顿标记，再停服务**。
         * 标记写两处（见 [PullBack.setUserStopped]）：App 私有 prefs 的 user_stopped
         * 与外部 `autopull.pause`（shell / root 读不到 prefs，只认这个文件）。
         * 反过来先停服务的话，stopService 之后到标记落盘之前那一小段里，看门狗（60s 一轮）
         * 会看见「App 没了」把活动拉回来 → start_all() → bot 全部重新上线，
         * 用户看到的就是「提示已停止，但 bot 还在跑」。
         *
         * 看门狗自己触发的停止（模式切换 / 通道断开 / 达上限 / 设置里关了自动拉回）
         * **不要**走这里 —— 那些场景要允许它之后继续拉回。
         */
        fun stopByUser(context: Context) {
            PullBack.setUserStopped(context, true)
            BotHost.logNote("手动停止：已写停顿标记（看门狗不再拉回）")
            Log.i(TAG, "手动停止：已写停顿标记（看门狗不再拉回）")
            stop(context)
        }

        /** 用户**手动**点「启动」：先清停顿标记（看门狗重新上岗），再拉服务 */
        fun startByUser(context: Context) {
            clearUserStopped(context)
            // 带 EXTRA_USER_START：即使标记因竞态还在，onStartCommand 也认这是用户的意图
            start(context, userStart = true)
        }

        /**
         * 清「停止全部」的停顿标记 + 留痕。
         *
         * 单独一个出口是因为 Bot 页的「启动全部」只重启 python 里的 bot、不拉服务，
         * 但同样必须先让看门狗重新上岗（不清标记的话 start() 一次都不 spawn，
         * 卡片会永远停在「已暂停（用户停止全部）」）。
         */
        fun clearUserStopped(context: Context) {
            PullBack.setUserStopped(context, false)
            BotHost.logNote("手动启动：已清停顿标记")
            Log.i(TAG, "手动启动：已清停顿标记")
        }
    }
}

/**
 * 内嵌 Python 的门面。Chaquopy 的 Python.start 只能调一次，进程内共用。
 */
object BotHost {

    @Volatile
    private var module: PyObject? = null
    @Volatile
    private var ctx: Context? = null
    @Volatile
    var lastError: String = ""
        private set

    private val ensureLock = Any()

    /** 单线程串行后台日志派发器：不挡主线程、保序，配合 ensure() 双检锁避免重复初始化 Python。 */
    private val logScope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { r ->
            Thread(r, "bot-log").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    )

    /** 串行控制线程：把主线程触发的 stopAll 挪到后台，避免在 UI 线程抢 Python GIL。 */
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bot-ctrl").apply { isDaemon = true }
    }

    val pythonReady: Boolean get() = Python.isStarted()

    fun init(context: Context) {
        ctx = context.applicationContext
    }

    private fun ensure(): PyObject? {
        module?.let { return it }
        val c = ctx ?: return null
        return synchronized(ensureLock) {
            module?.let { return it }
            if (!Python.isStarted()) {
                try {
                    Python.start(AndroidPlatform(c))
                } catch (e: Throwable) {
                    lastError = "Python 启动失败：${e.message}"
                    return null
                }
            }
            val loaded = try {
                Python.getInstance().getModule("bot_runner")
            } catch (e: Throwable) {
                lastError = "加载 bot_runner 失败：${e.message}"
                null
            }
            if (loaded != null) {
                runCatching { loaded.callAttr("init_log", dataDir(c).absolutePath) }
            }
            module = loaded
            loaded
        }
    }

    fun dataDir(context: Context): File {
        val d = File(context.filesDir, "localbot")
        if (!d.exists()) d.mkdirs()
        return d
    }

    /**
     * 把「只活在进程内存里的运行时配置」重推一遍：Key / 地址 / 主模型 + 四个槽位、回复判定、自动接话。
     *
     * startAll 之前必调；**保存了模型配置之后也必须再调一次** —— Python 的 _llm_conf 是
     * 「内存值 or llm.json」，内存里那份不换，光重启 bot 读到的还是旧 Key / 旧模型名。
     */
    fun pushRuntimeConfig(context: Context): Boolean {
        val c = context.applicationContext
        ctx = c
        val m = ensure() ?: return false
        return try {
            // 模型配置先落到数据目录，Python 侧读得到；落盘失败立即返回 false 避免假同步
            if (!BotStore.writeLlmJson(c)) {
                lastError = "写入模型配置失败（llm.json）"
                return false
            }
            val localCfg = BotStore.readEffectiveLocalConfig(c)
            val httpApisJson = BotStore.httpApisWithKeysJson(c)
            val primaryKey: String
            val primaryApi: String
            val primaryModel: String
            if (localCfg.hasExplicitHttpApis) {
                val primaryHttp = BotStore.findHttpApi(localCfg.httpApis, localCfg.provider)
                    ?: if (BotStore.httpIdOf(localCfg.provider) == null) localCfg.httpApis.firstOrNull() else null
                primaryKey = primaryHttp?.let { BotStore.readHttpApiKey(c, it.id, it.api) }.orEmpty()
                primaryApi = primaryHttp?.api.orEmpty()
                primaryModel = primaryHttp?.model.orEmpty()
            } else {
                primaryKey = c.llmKey
                primaryApi = c.llmApi
                primaryModel = c.llmModel
            }
            // Key / search_auth / B 站 Cookie 均不明文落盘，仅经内存接口推入 Python 进程
            // 四个槽位（识图/判定/摘要/搜索）留空 = 沿用主模型，由 Python 侧 _conf_for 回退
            // 若 Python 侧 set_llm 已扩展多 HTTP API / 槽位 / 额度参数则按签名传参，兼容旧 7/10/15 参调用
            val setLlmParams = runCatching {
                val fn = m["set_llm"]
                val inspect = Python.getInstance().getModule("inspect")
                inspect.callAttr("signature", fn)["parameters"]
            }.getOrNull()
            val setLlmSupportsHttpApis = runCatching {
                setLlmParams != null &&
                    setLlmParams.callAttr("__contains__", "http_apis").toBoolean()
            }.getOrDefault(false)
            val setLlmSupportsLocalModels = runCatching {
                setLlmParams != null &&
                    setLlmParams.callAttr("__contains__", "local_model_codex").toBoolean() &&
                    setLlmParams.callAttr("__contains__", "local_model_agy").toBoolean()
            }.getOrDefault(false)
            val setLlmSupportsEnabledFlags = runCatching {
                setLlmParams != null &&
                    setLlmParams.callAttr("__contains__", "enabled_http").toBoolean() &&
                    setLlmParams.callAttr("__contains__", "enabled_codex_local").toBoolean() &&
                    setLlmParams.callAttr("__contains__", "enabled_agy_local").toBoolean()
            }.getOrDefault(false)
            val setLlmSupportsSlots = runCatching {
                setLlmParams != null &&
                    setLlmParams.callAttr("__contains__", "judge_provider").toBoolean() &&
                    setLlmParams.callAttr("__contains__", "local_quota_limit_percent").toBoolean()
            }.getOrDefault(false)
            val setLlmSupportsLocal = runCatching {
                setLlmParams != null && setLlmParams.callAttr("__contains__", "provider").toBoolean()
            }.getOrDefault(false)
            when {
                setLlmSupportsSlots && setLlmSupportsLocalModels && setLlmSupportsEnabledFlags && setLlmSupportsHttpApis -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                        localCfg.provider, localCfg.localModel, localCfg.localTimeoutSec,
                        localCfg.judgeProvider, localCfg.summaryProvider,
                        localCfg.searchLlmProvider, localCfg.visionProvider,
                        localCfg.localQuotaLimitPercent,
                        Kwarg("enabled_http", localCfg.enabledHttp),
                        Kwarg("enabled_codex_local", localCfg.enabledCodexLocal),
                        Kwarg("enabled_agy_local", localCfg.enabledAgyLocal),
                        Kwarg("local_model_codex", localCfg.localModelCodex),
                        Kwarg("local_model_agy", localCfg.localModelAgy),
                        Kwarg("http_apis", httpApisJson),
                    )
                }
                setLlmSupportsSlots && setLlmSupportsLocalModels && setLlmSupportsEnabledFlags -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                        localCfg.provider, localCfg.localModel, localCfg.localTimeoutSec,
                        localCfg.judgeProvider, localCfg.summaryProvider,
                        localCfg.searchLlmProvider, localCfg.visionProvider,
                        localCfg.localQuotaLimitPercent,
                        Kwarg("enabled_http", localCfg.enabledHttp),
                        Kwarg("enabled_codex_local", localCfg.enabledCodexLocal),
                        Kwarg("enabled_agy_local", localCfg.enabledAgyLocal),
                        Kwarg("local_model_codex", localCfg.localModelCodex),
                        Kwarg("local_model_agy", localCfg.localModelAgy),
                    )
                    runCatching {
                        val llmDict = m["_llm"]
                        if (llmDict != null) {
                            val jsonMod = Python.getInstance().getModule("json")
                            llmDict.callAttr("__setitem__", "http_apis", jsonMod.callAttr("loads", httpApisJson))
                        }
                    }
                }
                setLlmSupportsSlots && setLlmSupportsLocalModels -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                        localCfg.provider, localCfg.localModel, localCfg.localTimeoutSec,
                        localCfg.judgeProvider, localCfg.summaryProvider,
                        localCfg.searchLlmProvider, localCfg.visionProvider,
                        localCfg.localQuotaLimitPercent,
                        Kwarg("local_model_codex", localCfg.localModelCodex),
                        Kwarg("local_model_agy", localCfg.localModelAgy),
                    )
                }
                setLlmSupportsSlots -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                        localCfg.provider, localCfg.localModel, localCfg.localTimeoutSec,
                        localCfg.judgeProvider, localCfg.summaryProvider,
                        localCfg.searchLlmProvider, localCfg.visionProvider,
                        localCfg.localQuotaLimitPercent,
                    )
                    runCatching {
                        val llmDict = m["_llm"]
                        if (llmDict != null) {
                            llmDict.callAttr("__setitem__", "enabled_http", localCfg.enabledHttp)
                            llmDict.callAttr("__setitem__", "enabled_codex_local", localCfg.enabledCodexLocal)
                            llmDict.callAttr("__setitem__", "enabled_agy_local", localCfg.enabledAgyLocal)
                            llmDict.callAttr("__setitem__", "local_model_codex", localCfg.localModelCodex)
                            llmDict.callAttr("__setitem__", "local_model_agy", localCfg.localModelAgy)
                        }
                    }
                }
                setLlmSupportsLocal -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                        localCfg.provider, localCfg.localModel, localCfg.localTimeoutSec,
                    )
                    runCatching {
                        val llmDict = m["_llm"]
                        if (llmDict != null) {
                            llmDict.callAttr("__setitem__", "local_model_codex", localCfg.localModelCodex)
                            llmDict.callAttr("__setitem__", "local_model_agy", localCfg.localModelAgy)
                            llmDict.callAttr("__setitem__", "judge_provider", localCfg.judgeProvider)
                            llmDict.callAttr("__setitem__", "summary_provider", localCfg.summaryProvider)
                            llmDict.callAttr("__setitem__", "search_llm_provider", localCfg.searchLlmProvider)
                            llmDict.callAttr("__setitem__", "vision_provider", localCfg.visionProvider)
                            llmDict.callAttr("__setitem__", "local_quota_limit_percent", localCfg.localQuotaLimitPercent)
                        }
                    }
                }
                else -> {
                    m.callAttr(
                        "set_llm", primaryKey, primaryApi, primaryModel, c.llmVisionModel,
                        c.llmJudgeModel, c.llmSummaryModel, c.llmSearchModel,
                    )
                    runCatching {
                        val llmDict = m["_llm"]
                        if (llmDict != null) {
                            llmDict.callAttr("__setitem__", "provider", localCfg.provider)
                            llmDict.callAttr("__setitem__", "local_model", localCfg.localModel)
                            llmDict.callAttr("__setitem__", "local_model_codex", localCfg.localModelCodex)
                            llmDict.callAttr("__setitem__", "local_model_agy", localCfg.localModelAgy)
                            llmDict.callAttr("__setitem__", "local_timeout_sec", localCfg.localTimeoutSec)
                            llmDict.callAttr("__setitem__", "judge_provider", localCfg.judgeProvider)
                            llmDict.callAttr("__setitem__", "summary_provider", localCfg.summaryProvider)
                            llmDict.callAttr("__setitem__", "search_llm_provider", localCfg.searchLlmProvider)
                            llmDict.callAttr("__setitem__", "vision_provider", localCfg.visionProvider)
                            llmDict.callAttr("__setitem__", "local_quota_limit_percent", localCfg.localQuotaLimitPercent)
                        }
                    }
                }
            }
            m.callAttr("set_search_auth", c.searchAuth, c.searchProvider, c.searchBase)
            m.callAttr("set_bili_cookie", BiliAuth.cookieHeader(c))
            // 「回复判定」：非 @ 消息由模型判要不要插话（random 则按「闲聊概率」掷骰子）
            m.callAttr("set_reply_judge", c.replyJudge, c.chatProb)
            // 「群里自动接话」三层：先交全局开关，再交每个 bot 的覆盖（"" = 跟随全局）
            m.callAttr("set_group_autochat", "", "", c.groupAutochat)
            true
        } catch (e: Throwable) {
            lastError = "推送运行时配置失败：${e.message}"
            false
        }
    }

    /** 将 B 站 Cookie（或登出时的空串）同步到已启动的 Python 进程内存，绝不拉起未启动的 Python。 */
    fun pushBiliCookie(cookie: String) {
        if (!Python.isStarted()) return
        try {
            ensure()?.callAttr("set_bili_cookie", cookie)
        } catch (_: Throwable) {
        }
    }

    /** 往「日志」页写一行（Python 侧的 log()）：仅在解释器已启动时派发，避免停服态冷启 Python，并先脱敏。 */
    fun logNote(msg: String) {
        if (!Python.isStarted()) return
        val safe = SecureStore.redactSensitive(msg)
        logScope.launch {
            if (!Python.isStarted()) return@launch
            try {
                ensure()?.callAttr("log", safe)
            } catch (_: Throwable) {
            }
        }
    }

    /** 启动所有启用中的 bot，返回逐条结果（失败时就是失败原因，界面直接显示） */
    fun startAll(context: Context): String = startAllResult(context).second

    /**
     * 同 [startAll]，但把「这次到底成没成」单独交出去 —— 前台服务据此决定通知是「运行中」还是
     * 「启动失败」。两件事必须分开看：
     *   python 起不来 / 运行时配置推不进去  = 初始化真失败（改通知 + 退服务）
     *   某个 bot 自己没连上 / 没填 secret     = 只是逐条结果里的一行，服务照常「运行中」
     * 也不再回读 [lastError] 判断成败（那是进程内共享字段，界面线程也会写）。
     */
    fun startAllResult(context: Context): Pair<Boolean, String> {
        if (ctx == null) ctx = context.applicationContext
        val m = ensure() ?: return false to lastError.ifBlank { "Python 未就绪" }
        if (!pushRuntimeConfig(context)) return false to lastError.ifBlank { "Python 未就绪" }
        return try {
            // 每个人格先落到各自的数据目录，Python 侧读得到
            BotStore.load(context).forEach { b ->
                m.callAttr(
                    "set_group_autochat",
                    b.appid,
                    context.groupAutochatOverride(b.appid),
                    context.groupAutochat,
                )
                if (b.persona.isNotBlank()) {
                    val d = File(dataDir(context), b.appid)
                    d.mkdirs()
                    PersonaAssets.writeTo(context, b.persona, d)
                }
            }
            val text = m.callAttr(
                "start_all", BotStore.enabledJson(context), dataDir(context).absolutePath
            ).toString().replace("\n", " · ")
            true to text
        } catch (e: Throwable) {
            lastError = "启动异常：${e.message}"
            false to lastError
        }
    }

    /**
     * 「验证思考强度」：用当前配置发一次最小请求（hi / max_tokens=8），拿平台的原话回来。
     *
     * 走 bot_runner.verify_reasoning_effort —— 请求体和真实调用同一处拼（_req_body），
     * 所以验的就是真会发出去的那个包（留空 = 不带该字段）。返回 state / line / detail 的 JSON 串。
     */
    fun verifyReasoning(
        context: Context,
        api: String,
        key: String,
        model: String,
        effort: String,
    ): String = try {
        ensure()?.callAttr(
            "verify_reasoning_effort", api, key, model, effort, dataDir(context).absolutePath,
        )?.toString() ?: org.json.JSONObject()
            .put("state", "fail").put("line", "失败：Python 未就绪").put("detail", "").toString()
    } catch (e: Throwable) {
        org.json.JSONObject()
            .put("state", "fail")
            .put("line", "失败：" + (e.message ?: e.javaClass.simpleName))
            .put("detail", "")
            .toString()
    }

    // ── 本机记忆（供「内容」页读）──

    private fun botDir(context: Context, appid: String): String =
        File(dataDir(context), appid).absolutePath

    /**
     * 今日成本/用量快照（bot_runner.cost_snapshot）。
     *
     * {calls, in_tokens, out_tokens, today_cost_yuan|null, search_calls}
     * token 与次数来自 chat/completions 的 usage，金额 = 今日首次余额 − 当前余额（上游余额接口）；
     * 余额查不到就是 null，界面只显示 token 与次数。失败给空串，hero 少一行字，不影响别的。
     */
    fun costSnapshot(context: Context, appid: String): String = try {
        ensure()?.callAttr("cost_snapshot", appid, dataDir(context).absolutePath)?.toString() ?: ""
    } catch (e: Throwable) {
        ""
    }

    /**
     * 「群里自动接话」开关：改了立刻生效（Python 侧 _autochat 是每条消息现读的，不用重启 bot）。
     * 关着时群里只有 @ 才回 —— 状态页那行小字读的就是这个落盘值。
     */
    fun setGroupAutochat(on: Boolean): Boolean = try {
        ensure()?.callAttr("set_group_autochat", "", "", on) != null
    } catch (e: Throwable) {
        false
    }

    /**
     * 某个 bot 的三态覆盖改了：把（覆盖值 + 当前全局值）一起推给 Python，立刻生效。
     * override = "" 跟随全局 / "1" 开 / "0" 关（落盘在 BotStore.group_autochat_override）。
     */
    fun setGroupAutochatOverride(context: Context, appid: String, override: String): Boolean = try {
        ensure()?.callAttr(
            "set_group_autochat", appid, override, context.groupAutochat,
        ) != null
    } catch (e: Throwable) {
        false
    }

    /**
     * 群资料（群名 / 人数）：bot_runner.group_info → GET /v2/groups/{openid}/info。
     *
     * 用这个 bot 自己的 AppID/AppSecret 换 token（Python 侧按 appid 缓存到过期）；
     * 返回 {"ok":true,"name":"…","members":N}，失败给空串 —— 界面用 openid 兜底，绝不挡页面。
     */
    fun groupInfo(context: Context, appid: String, gid: String): String = try {
        val secret = BotStore.load(context).firstOrNull { it.appid == appid }?.secret.orEmpty()
        ensure()?.callAttr("group_info", appid, secret, gid)?.toString() ?: ""
    } catch (e: Throwable) {
        ""
    }

    fun memoryList(context: Context, appid: String): String = try {
        ensure()?.callAttr("memory_list", botDir(context, appid))?.toString() ?: "[]"
    } catch (e: Throwable) {
        "[]"
    }

    fun memoryDelete(context: Context, appid: String, key: String): String = try {
        ensure()?.callAttr("memory_delete", botDir(context, appid), key)?.toString() ?: ""
    } catch (e: Throwable) {
        "删除失败：${e.message}"
    }

    /**
     * 一次删多段：bot_runner.memory_delete_many 把这一批写成**一条** undo 记录，
     * 所以撤销是「一次操作」而不是「一段记忆」（多选删除也能整批倒回来）。
     */
    fun memoryDeleteMany(context: Context, appid: String, keys: List<String>): String = try {
        val arr = org.json.JSONArray()
        keys.forEach { arr.put(it) }
        ensure()?.callAttr("memory_delete_many", botDir(context, appid), arr.toString())?.toString() ?: ""
    } catch (e: Throwable) {
        "删除失败：${e.message}"
    }

    /** 撤销最近一次删除：bot_runner.memory_undo 把 undo 里的行合并回 memory.json */
    fun memoryUndo(context: Context, appid: String): String = try {
        ensure()?.callAttr("memory_undo", botDir(context, appid))?.toString() ?: ""
    } catch (e: Throwable) {
        "撤销失败：${e.message}"
    }

    /** 本 bot 采集到的 openid（群 / 私聊用户），JSON 字符串；来源只有运行期的 memory.json */
    fun idsFor(context: Context, appid: String): String = try {
        ensure()?.callAttr("ids_for", botDir(context, appid))?.toString()
            ?: """{"groups":[],"users":[],"owner":""}"""
    } catch (e: Throwable) {
        lastError = "采集失败：" + (e.message ?: "")
        """{"groups":[],"users":[],"owner":""}"""
    }

    /**
     * 内置人格自带的问候文案（bot_runner._PRESET_GREETINGS 的**只读快照**）。
     *
     * 只给「问候」卡展示：内置人格的候选文本是代码里定死的，页面只读、不改。
     * 直接问运行时那张表而不是在 Kotlin 里抄一份 —— 抄一份就会跟人格正文一起漂。
     * 名字对不上 / Python 没起来 → "[]"（页面就只显示时段与时刻，不编造候选）。
     */
    fun presetGreetings(personaName: String): String {
        val m = try { ensure() } catch (e: Throwable) { null } ?: return "[]"
        return try {
            // getattr(module, "_PRESET_GREETINGS") 再从字典里按人格名取一段；整段用 json.dumps
            // 序列化回 Kotlin（PyObject 的 toString/repr 是 Python 字面量，JSON 解析器读不了）
            val table = Python.getInstance().getModule("builtins")
                .callAttr("getattr", m, "_PRESET_GREETINGS")
            val entry = table.callAttr("get", personaName.trim())
            Python.getInstance().getModule("json").callAttr("dumps", entry).toString()
        } catch (e: Throwable) {
            "[]"
        }
    }

    /**
     * 内置人格的进群欢迎语（bot_runner.builtin_welcomes 的**只读快照**）→
     * {"generic": 通用兜底, "items": {人格名: 文案}}；Python 没起来 → "{}"。
     *
     * 与 presetGreetings 同一套做法：表只在 Python 一份，Kotlin 抄一份就必然分叉
     * （改一处漏一处 → 新建的 bot 用旧欢迎语）。
     */
    fun builtinWelcomes(): String {
        val m = try { ensure() } catch (e: Throwable) { null } ?: return "{}"
        return try {
            m.callAttr("builtin_welcomes").toString()
        } catch (e: Throwable) {
            "{}"
        }
    }

    fun memoryClear(context: Context, appid: String): String = try {
        ensure()?.callAttr("memory_clear", botDir(context, appid))?.toString() ?: ""
    } catch (e: Throwable) {
        "清空失败：${e.message}"
    }

    // ── bot 数据目录（存档等各功能共用）──

    /** 所有 bot 的数据目录：<dataDir>/<appid>/ */
    private fun botDirs(context: Context): List<File> =
        dataDir(context).listFiles()?.filter { it.isDirectory }.orEmpty()

    // ── 消息存档（<botdir>/messages.db，每个 bot 一个库）──

    private fun fileBytes(f: File): Long = if (f.isFile) f.length() else 0L

    /**
     * 消息存档的占用与条数（跨全部 bot 累加）。
     *
     * 条数要走 Python 的 archive_stats —— 它跟检索、导出同一套口径（先把内存缓冲 flush 再数）。
     * Python 没起来就只报文件大小、条数给 -1（界面显示「条数未知」），
     * 绝不为了显示一行字去把解释器拉起来。
     */
    fun archiveStats(context: Context): Pair<Long, Int> {
        val dirs = botDirs(context)
        if (!Python.isStarted()) {
            return dirs.sumOf { fileBytes(File(it, "messages.db")) } to -1
        }
        val m = try { ensure() } catch (e: Throwable) { null }
            ?: return dirs.sumOf { fileBytes(File(it, "messages.db")) } to -1
        var bytes = 0L
        var rows = 0
        var known = true
        dirs.forEach { d ->
            val o = try {
                org.json.JSONObject(m.callAttr("archive_stats", d.absolutePath).toString())
            } catch (e: Throwable) {
                null
            }
            if (o == null) {
                bytes += fileBytes(File(d, "messages.db"))
                known = false
            } else {
                bytes += o.optLong("bytes", 0L)
                rows += o.optInt("rows", 0)
            }
        }
        return bytes to if (known) rows else -1
    }

    /** 清空所有 bot 的存档（DELETE + VACUUM）→ (删掉的条数, 清完的字节数)。 */
    fun archiveClear(context: Context): Pair<Int, Long> {
        val m = if (Python.isStarted()) try { ensure() } catch (e: Throwable) { null } else null
        var rows = 0
        var bytes = 0L
        botDirs(context).forEach { d ->
            val o = if (m == null) null else try {
                org.json.JSONObject(m.callAttr("archive_clear", d.absolutePath).toString())
            } catch (e: Throwable) {
                null
            }
            if (o == null) {
                // Python 没起来也得能清：直接删库文件，下次 bot 启动会重建一个空库
                val f = File(d, "messages.db")
                bytes += f.length()
                if (f.exists() && f.delete()) rows += 1
            } else {
                rows += o.optInt("rows", 0)
                bytes += o.optLong("bytes", 0L)
            }
        }
        return rows to bytes
    }

    /**
     * 导出正文（一行一条 [时间] 群/私聊 作者：消息 ⇢ 回复，时间正序）。
     *
     * 只有一个 bot 有存档时第一行就是消息本身；多个 bot 都有才在每段前加一行「# <appid>」。
     */
    fun archiveExportText(context: Context): String {
        val m = try { ensure() } catch (e: Throwable) { null } ?: return ""
        val parts = ArrayList<Pair<String, String>>()
        botDirs(context).forEach { d ->
            val t = try {
                m.callAttr("archive_export_text", d.absolutePath).toString()
            } catch (e: Throwable) {
                ""
            }
            if (t.isNotBlank()) parts.add(d.name to t)
        }
        if (parts.isEmpty()) return ""
        if (parts.size == 1) return parts[0].second
        return parts.joinToString("\n\n") { p -> "# " + p.first + "\n" + p.second }
    }

    /**
     * 真跑着的解释器版本（bot_runner.python_version）。
     * Python 没起来就返回空串 —— 调用方据此写「未知（Python 未初始化）」，
     * 绝不为了显示一行版本号去把解释器拉起来。
     */
    fun pythonVersion(): String {
        if (!Python.isStarted()) return ""
        return try {
            ensure()?.callAttr("python_version")?.toString()?.trim().orEmpty()
        } catch (e: Throwable) {
            ""
        }
    }

    fun stopAllAsync() {
        controlExecutor.execute { stopAll() }
    }

    /** 查询指定 bot 当前是否在运行（仅在 Python 已启动时查询，不触发冷启）。 */
    fun isBotRunning(appid: String): Boolean {
        if (!Python.isStarted()) return false
        val m = module ?: return false
        return try {
            m.callAttr("is_running", appid).toBoolean()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 在 Python 侧 `_gm_lock` 保护下执行群违规清零：
     * 同步读取内存 `_gm_names` 补齐群名，并清理内存兜底表 `_gm_mem`，消除跨语言无锁写与漏清表。
     * Python 未启动时不冷启解释器，直接执行回调。
     */
    fun <T> withGroupAdminResetLock(
        context: Context,
        appid: String,
        gid: String,
        groupNameHint: String,
        block: (resolvedGroupName: String) -> T,
    ): T {
        val m = if (Python.isStarted()) module else null
        if (m == null) return block(groupNameHint.trim())
        val lock = runCatching { m.get("_gm_lock") }.getOrNull()
            ?: return block(groupNameHint.trim())
        var acquired = false
        try {
            lock.callAttr("acquire")
            acquired = true
            val bdir = botDir(context, appid)
            val pyName = runCatching {
                m.callAttr("_group_name_fast", bdir, gid).toString().trim()
            }.getOrDefault("")
            val resolved = groupNameHint.trim().ifBlank { pyName }
            // 同步清理 Python 内存兜底计数表 _gm_mem，避免文件清零后仍残留内存阶梯
            runCatching {
                val gmMem = m.get("_gm_mem")
                if (gmMem != null) {
                    val builtins = Python.getInstance().getModule("builtins")
                    val keys = builtins.callAttr("list", gmMem.callAttr("keys")).asList()
                    val slug = if (resolved.isNotBlank()) GroupAdmin.groupSlug(resolved) else ""
                    val localTag = "bot:$bdir"
                    for (k in keys) {
                        val tag = runCatching { k.callAttr("__getitem__", 0).toString() }.getOrDefault("")
                        val hit = tag == localTag ||
                            (resolved.isNotBlank() && tag == resolved) ||
                            (pyName.isNotBlank() && tag == pyName) ||
                            (slug.isNotBlank() && GroupAdmin.groupSlug(tag) == slug)
                        if (hit) gmMem.callAttr("pop", k, null)
                    }
                }
            }
            return block(resolved)
        } finally {
            if (acquired) runCatching { lock.callAttr("release") }
        }
    }

    fun stopAll() {
        val m = module ?: return
        try {
            // python 侧的 stop_all 现在是「真停」：关 http/gateway + 停那个 loop +
            // 提升 generation（见 bot_runner.stop_one），不是只改状态
            val was = try {
                m.callAttr("is_running").toBoolean()
            } catch (_: Throwable) {
                false
            }
            m.callAttr("stop_all")
            // 停完后 onDestroy / 界面里那个补调的 stopAll 还会再来一次（幂等，不再有动作），
            // 只有「刚才确实在跑」这一次才记日志，否则日志里会连着三条一样的
            if (was) logNote("服务停止：已调用 stop_all()")
        } catch (e: Throwable) {
            logNote("服务停止：stop_all() 出错（" + (e.message ?: e.javaClass.simpleName) + "）")
        }
    }

    /**
     * 手动启停单个 bot（Bot 页的开关）：切换即生效，不用重启 App。
     *
     * 为什么要有：以前那个开关只落盘 localbots.json，运行中的 bot 得等下次 startAll
     * （也就是重启 App）才会变 —— 用户明确说这是痛点。走 Python 的 start_one / stop_one，
     * 只动这一个 bot，别的 bot 不断线（和 restart_one 同一个理由）。
     *
     * 返回人能读的一句结果（"已启动" / "已停止" / 失败原因），并且**一定**留一行日志：
     * 「手动启停：<name> 已启动/已停止」（[reason] 默认就是那四个字）。
     */
    fun startOne(context: Context, appid: String, reason: String = "手动启停"): String {
        val c = context.applicationContext
        ctx = c
        val why = reason.trim().ifBlank { "手动启停" }
        val bot = BotStore.load(c).firstOrNull { it.appid == appid }
        val label = bot?.title ?: appid
        val m = ensure()
        if (m == null) {
            val err = lastError.ifBlank { "Python 未就绪" }
            logNote(why + "：" + label + " 启动失败（" + err + "）")
            return "启动失败：" + err
        }
        if (bot == null) {
            logNote(why + "：" + label + " 启动失败（本机清单里没有这个 bot）")
            return "启动失败：本机清单里没有这个 bot"
        }
        if (bot.secret.isBlank()) {
            logNote(why + "：" + label + " 启动失败（缺 AppSecret）")
            return "启动失败：缺 AppSecret"
        }
        return try {
            // 人格与运行时配置先推一遍：内存里那份不换，新起来的 bot 会用旧 Key / 旧模型
            if (bot.persona.isNotBlank()) {
                val d = File(dataDir(c), appid)
                d.mkdirs()
                PersonaAssets.writeTo(c, bot.persona, d)
            }
            pushRuntimeConfig(c)
            m.callAttr(
                "set_group_autochat", appid, c.groupAutochatOverride(appid), c.groupAutochat,
            )
            val r = m.callAttr(
                "start_one", appid, bot.secret, dataDir(c).absolutePath,
            ).toString().trim()
            when {
                r == "OK" -> {
                    logNote(why + "：" + label + " 已启动")
                    "已启动"
                }
                r.contains("已经在跑") -> {
                    logNote(why + "：" + label + " 已在运行，跳过")
                    "已在运行"
                }
                else -> {
                    logNote(why + "：" + label + " 启动失败（" + r + "）")
                    "启动失败：" + r
                }
            }
        } catch (e: Throwable) {
            lastError = "启动异常：" + (e.message ?: e.javaClass.simpleName)
            logNote(why + "：" + label + " 启动失败（" + lastError + "）")
            "启动失败：" + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** 手动停单个 bot：见 [startOne]。返回 "已停止" / "未在运行" / 失败原因。 */
    fun stopOne(context: Context, appid: String, reason: String = "手动启停"): String {
        ctx = context.applicationContext
        val why = reason.trim().ifBlank { "手动启停" }
        val label = BotStore.load(context).firstOrNull { it.appid == appid }?.title ?: appid
        val m = ensure()
        if (m == null) {
            val err = lastError.ifBlank { "Python 未就绪" }
            logNote(why + "：" + label + " 停止失败（" + err + "）")
            return "停止失败：" + err
        }
        return try {
            when (val r = m.callAttr("stop_one", appid).toString().trim()) {
                "OK" -> {
                    logNote(why + "：" + label + " 已停止")
                    "已停止"
                }
                "没在跑" -> {
                    logNote(why + "：" + label + " 未运行")
                    "未在运行"
                }
                else -> {
                    logNote(why + "：" + label + " 停止失败（" + r + "）")
                    "停止失败：" + r
                }
            }
        } catch (e: Throwable) {
            lastError = "停止异常：" + (e.message ?: e.javaClass.simpleName)
            logNote(why + "：" + label + " 停止失败（" + lastError + "）")
            "停止失败：" + (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 只重启一个 bot，返回人能读的一句结果（空串 = 没在跑，无需重启）。
     *
     * 人格 / 记忆变了之后必须重连才有用：persona.txt 是**每次回复现读**的，但 botpy 在
     * run() 里长连接着，Kotlin 侧改文件不会惊动它；而为了生效去 stop_all/start_all
     * 会把同一台机上另外几个 bot 一起断线。所以走 Python 的 restart_one（停一个、起一个）。
     *
     * 注意这里**不**重写 persona.txt：人格落盘只有一个入口（编辑页保存时 writeTo），
     * 重启只负责让 python 重新连一次，读到的自然就是那份新文件。
     */
    fun restartOne(context: Context, appid: String, reason: String): String {
        val m = ensure() ?: return lastError.ifBlank { "Python 未就绪" }
        val running = try {
            m.callAttr("is_running", appid).toBoolean()
        } catch (e: Throwable) {
            false
        }
        if (!running) return ""
        val bot = BotStore.load(context).firstOrNull { it.appid == appid }
        return try {
            m.callAttr(
                "restart_one", appid, bot?.secret ?: "", dataDir(context).absolutePath, reason
            ).toString().replace("\n", " ").trim()
        } catch (e: Throwable) {
            lastError = "重启异常：${e.message}"
            "重启 $appid 失败：${e.message ?: "未知错误"}"
        }
    }

    // ── 定时消息（Python 侧期望字符串路径而非 java.io.File，防止 os.path.join 抛 TypeError） ──

    fun taskList(context: Context): String = try {
        ensure()?.callAttr("task_list", dataDir(context).absolutePath)?.toString() ?: "[]"
    } catch (e: Throwable) {
        "[]"
    }

    fun taskSave(context: Context, json: String): String = try {
        ensure()?.callAttr("task_save", dataDir(context).absolutePath, json)?.toString() ?: "没保存上"
    } catch (e: Throwable) {
        "保存失败：${e.message}"
    }

    fun isRunning(): Boolean = try {
        module?.callAttr("is_running")?.toBoolean() ?: false
    } catch (e: Throwable) {
        false
    }

    fun stateText(): String = try {
        module?.callAttr("state_text")?.toString() ?: "未启动"
    } catch (e: Throwable) {
        lastError.ifBlank { "未启动" }
    }

    /** Python 侧给的每个 bot 的运行快照（JSON）；顺手捎带一次群名补齐（内部节流） */
    fun snapshot(): String = try {
        nameBeat()
        module?.callAttr("snapshot")?.toString() ?: "[]"
    } catch (e: Throwable) {
        "[]"
    }

    /** 按档位返回对应日志文件：simple → local_bot.log；detail → local_bot.detail.log。 */
    fun logFile(context: Context, level: String): File =
        File(dataDir(context), if (level == "detail") "local_bot.detail.log" else "local_bot.log")

    /** 读指定档位最近 n 行：直读对应日志文件（无需重启 / Python 未起也读得到），缺文件回退内存。 */
    fun logTail(n: Int = 150, level: String = "simple", context: Context? = null): String {
        val want = if (level == "detail") "detail" else "simple"
        return try {
            nameBeat()
            val c = context ?: ctx
            val f = c?.let { logFile(it, want) }
            if (f != null && f.isFile) {
                readTailLines(f, n)
            } else {
                module?.callAttr("log_text", n, want)?.toString() ?: ""
            }
        } catch (e: Throwable) {
            ""
        }
    }

    /** 读当前档位完整日志文件（供「保存日志」导出用；文件不存在返回 null，调用方回退屏幕内容）。 */
    fun readLogForExport(context: Context, level: String): String? = try {
        val f = logFile(context, level)
        if (f.isFile) f.readText(Charsets.UTF_8) else null
    } catch (_: Throwable) {
        null
    }

    private fun readTailLines(file: File, n: Int): String {
        val limit = n.coerceAtLeast(1)
        val len = file.length()
        if (len <= 0L) return ""
        val maxRead = maxOf(65536L, limit.toLong() * 640L).coerceAtMost(len)
        val bytes = ByteArray(maxRead.toInt())
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(len - maxRead)
            raf.readFully(bytes)
        }
        var lines = String(bytes, Charsets.UTF_8).lines()
        if (maxRead < len && lines.size > 1) {
            lines = lines.drop(1)
        }
        if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines = lines.dropLast(1)
        }
        return lines.takeLast(limit).joinToString("\n")
    }

    // ── 群名补齐的心跳：收到群消息之后的兜底触发点 ──

    /** 心跳间隔：10 分钟一次（一次最多 5 个群 × 200ms，30 QPM 下毫无压力） */
    private const val NAME_BEAT_MS = 10L * 60 * 1000

    private var nameBeatAt = 0L
    private val nameBeatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 「收到该群消息之后也补一次群名」的触发点。
     *
     * 消息全在 Python 进程里，Kotlin 侧拿不到逐条事件；所以挂在**本来就在轮询的读口**上：
     * 日志页 / 状态页每秒读 [logTail]，bot 列表页读 [snapshot]。有人来看数据就顺手补一次 ——
     * 群里刚说过话的群，过一会儿打开记忆页/群配置页就有名字了。
     *
     * 两道闸：① 整体 [NAME_BEAT_MS] 才跑一次；② 真正的请求仍走 GroupNames.fill 的限流
     * （只补没缓存的群、一次最多 5 个、串行、间隔 200ms），失败静默。整段在 IO 协程里，不挡读口。
     */
    private fun nameBeat() {
        val c = ctx ?: return
        val now = System.currentTimeMillis()
        if (nameBeatAt > 0L && now - nameBeatAt < NAME_BEAT_MS) return
        nameBeatAt = now
        nameBeatScope.launch {
            try {
                BotStore.load(c).forEach { b ->
                    val arr = org.json.JSONObject(idsFor(c, b.appid)).optJSONArray("groups")
                    val gids = (0 until (arr?.length() ?: 0))
                        .mapNotNull { arr?.optJSONObject(it)?.optString("id") }
                    if (gids.isNotEmpty()) GroupNames.fill(c, b.appid, gids)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun probe(): String = try {
        val m = ensure()
        m?.callAttr("probe")?.toString() ?: "Python 没起来"
    } catch (e: Throwable) {
        "自检失败：${e.message}"
    }
}
