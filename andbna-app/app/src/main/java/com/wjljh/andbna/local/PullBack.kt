package com.wjljh.andbna.local

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动拉回看门狗：ADB（Shizuku shell）/ root 模式下，App 进程被杀后自动把它拉回来。
 *
 * 为什么判定与拉起都在**外部 sh 脚本**里，而不是本进程里的定时器：被杀的正是本进程，
 * 进程内的定时器跟着一起没了，永远等不到「把自己拉起来」的那一刻。所以真正干活的是一个
 * 常驻 sh 循环 —— ADB 模式用 Shizuku 的 shell 通道 spawn，root 模式用 su spawn，
 * **同一份脚本**，两种模式行为一致，不会分叉出两套逻辑。
 *
 * App 与脚本之间只有一种通信方式：外部私有目录（getExternalFilesDir）里的几个文件。
 * shell 与 root 都能读写那里，App 自己也能直接读，不需要再走 binder：
 *   autopull.off   → 看门狗该退出（模式切走 / 通道断开）
 *   autopull.pause → 用户点了「停止全部」，别拉回（user_stopped=true）
 *   autopull.state → 脚本回报的状态（state / reason / count / last / hb），UI 只读它
 *   autopull.pid   → 脚本自己的 pid
 *   autopull.log   → 日志；同一行也进 logcat（tag AndbnA），统一前缀「自动拉回：」
 */
object PullBack {

    /** 所有日志的统一前缀（脚本里也是这一行），grep 这一个词就够了 */
    const val PREFIX = "自动拉回："

    private const val TAG = "AndbnA"

    /** 检查周期（秒）：被杀后最迟一个周期内被拉起 */
    private const val PERIOD = 60

    /** 防抖：10 分钟内最多拉 3 次 */
    private const val MAX_HITS = 3
    private const val WINDOW_SEC = 600

    private const val SCRIPT = "watchdog.sh"
    private const val OFF = "autopull.off"
    private const val PAUSE = "autopull.pause"
    private const val STATE = "autopull.state"
    private const val PID = "autopull.pid"

    /** 心跳文件：脚本每轮刷新一次，App 靠它区分「脚本还在跑」和「脚本早退了」 */
    private const val HB = "autopull.hb"

    private const val LOGFILE = "autopull.log"

    /** 脚本自己的 stdout/stderr：detach 之后没人读它了，全落到这个文件里 */
    private const val RUNLOG = "autopull.run.log"

    private const val PREF = "andbna_pullback"
    private const val KEY_STOPPED = "user_stopped"

    /** 设置页那个「自动拉回」开关的落盘键（默认开，见 [autoEnabled]） */
    private const val KEY_AUTO = "auto_pull"

    /** PID 白名单：仅接受纯正整数，防止任何非数字内容拼进特权 shell 命令 */
    private val VALID_PID_RE = Regex("^[1-9][0-9]*$")
    private val SAFE_PKG_RE = Regex("^[A-Za-z0-9._]+$")
    private val SAFE_PATH_RE = Regex("^[A-Za-z0-9._/@-]+$")

    internal fun isValidPid(raw: String): Boolean = VALID_PID_RE.matches(raw.trim())

    /**
     * 特权看门狗脚本与 PID 文件的独占目录（0700），禁止放进外部存储：
     *  · root 通道：/data/adb/andbna/<pkg>/autopull（root 独占）
     *  · ADB 通道：/data/local/tmp/andbna/<pkg>/autopull（shell 独占）
     */
    internal fun privDirPath(pkg: String, mode: RunMode): String {
        val safePkg = pkg.trim().takeIf { SAFE_PKG_RE.matches(it) } ?: "com.wjljh.andbna"
        val base = if (mode == RunMode.ROOT) "/data/adb/andbna" else "/data/local/tmp/andbna"
        return "$base/$safePkg/autopull"
    }

    /** 构造校验过 PID 的 kill -0 + /proc/cmdline 探活命令；非法 PID 返回 null 拒绝执行 */
    internal fun buildKill0Cmd(pid: String): String? {
        val clean = pid.trim()
        if (!isValidPid(clean)) return null
        return "kill -0 $clean 2>/dev/null && tr '\\0' ' ' < /proc/$clean/cmdline 2>/dev/null | grep -q 'autopull/watchdog.sh' && echo alive || echo gone"
    }

    /** 构造按特权 PID 文件收尾的 shell 片段：校验纯数字且 cmdline 命中 watchdog.sh 才 kill -9，防止 PID 复用误杀 */
    internal fun buildKillByPidFileSnippet(privPidPath: String): String {
        val d = "\$"
        val qPid = sq(privPidPath)
        return "P=" + d + "(cat $qPid 2>/dev/null | tr -d ' \\t\\r\\n'); " +
            "case \"" + d + "P\" in ''|*[!0-9]*|0*) P=\"\" ;; esac; " +
            "[ -n \"" + d + "P\" ] && tr '\\0' ' ' < \"/proc/" + d + "P/cmdline\" 2>/dev/null | grep -q 'autopull/watchdog.sh' && kill -9 \"" + d + "P\" 2>/dev/null"
    }

    private fun sq(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    // ── 对外：状态 ─────────────────────────────────────────────────────────

    /** 脚本回报的状态文件（读不到就是默认值，等于「没在跑」） */
    data class State(
        val state: String = "off",
        val reason: String = "none",
        val count: Int = 0,
        val last: Long = 0L,
        val hb: Long = 0L,
        val channel: String = "",
        val pid: String = "",
    ) {
        /** 心跳够新才算活着（脚本每周期刷一次 hb） */
        val alive: Boolean
            get() = hb > 0 && System.currentTimeMillis() / 1000 - hb < PERIOD * 2
    }

    /** 卡片这一行点下去该干什么（UI 只认这个，不再自己猜文案） */
    enum class Action {
        /** 纯信息行：不可点 */
        NONE,

        /** 达上限暂停：点它弹确认，走 [resumeFromLimit] */
        RESUME,

        /** 设置里手动关掉了：点它去设置页打开 */
        SETTINGS,
    }

    /** 状态页那一行：文案 + 该行能不能点 */
    data class Status(val text: String, val action: Action = Action.NONE)

    /**
     * 状态页那一行的**唯一**判定处（设置页的开关读的是同一个键，见 [autoEnabled]）。
     *
     * 文案：已启用（带上次时间）/ 未启用（未绑定 Shizuku、没有 root）/ 已暂停（达上限、手动关闭、
     * 用户停止全部）。只有「达上限」和「手动关闭」可点，动作用 [Action] 表达。
     */
    fun status(ctx: Context, mode: RunMode): Status {
        val st = dir(ctx, mode)?.let { readState(it) } ?: State()
        return when {
            mode == RunMode.NORMAL -> Status("未启用（普通模式）")
            // 设置里关掉优先于通道状态：这是用户自己的决定，不该被写成「未绑定 Shizuku」
            !autoEnabled(ctx) -> Status("已暂停（手动关闭）", Action.SETTINGS)
            mode == RunMode.ADB && !(ShizukuShell.bound && ShizukuShell.running()) ->
                Status("未启用（未绑定 Shizuku）")
            mode == RunMode.ROOT && !RootHost.hasRoot() -> Status("未启用（没有 root 权限）")
            st.state == "paused" && st.reason == "limit" -> Status("已暂停（达上限）", Action.RESUME)
            st.state == "paused" && st.reason == "user" -> Status("已暂停（用户停止全部）")
            // 看门狗真的在跑就以它为准（文案带上次拉回时间）
            st.state == "running" && st.alive -> Status(
                if (st.last > 0) "已启用 · 上次 " + clock(st.last) else "已启用",
            )
            // 开关开着、脚本却没岗：多半是「停止全部」的停顿标记还在（start() 按设计不上岗），
            // 这种要说成「已暂停」而不是含糊的「未启用」，否则用户以为开关没生效
            isUserStopped(ctx) -> Status("已暂停（用户停止全部）")
            else -> Status("未启用")
        }
    }

    /** 兼容旧调用点：只要文案 */
    fun statusText(ctx: Context, mode: RunMode): String = status(ctx, mode).text

    /** 应用 Context：日志要同时写进看门狗那份文件，grep 一个前缀就能看到 App 侧和脚本侧 */
    @Volatile
    private var appCtx: Context? = null

    /** 统一出口：logcat（tag AndbnA）+ 看门狗日志文件，两处都是同一行「自动拉回：…」 */
    private fun log(msg: String) {
        Log.i(TAG, PREFIX + msg)
        val d = appCtx?.let { dir(it) }
        if (d == null || !d.exists()) return
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        LogRotate.appendLine(File(d, LOGFILE), stamp + " " + PREFIX + msg)
    }

    fun isUserStopped(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_STOPPED, false)

    /** 设置页「自动拉回」开关：默认开（老用户升级上来行为不变） */
    fun autoEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true)

    /**
     * 设置页开关：落盘 + 立刻生效，不用重启 App。
     *
     * 开 → 清掉 off 标记并 poke 一次（等同原来的「授权成功后立刻上岗」）；
     * 关 → 写 off 让脚本自己退出，并把 pid 那个进程收掉；之后 tick 会先看这个开关，一次都不 spawn。
     */
    fun setAutoEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        appCtx = app
        app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO, on).apply()
        if (on) {
            allDirs(app).forEach { runCatching { File(it, OFF).delete() } }
            // 关着的时候脚本已经退了，它留下的 state/hb 是「尸体」：不清掉的话心跳还新鲜，
            // start() 会以为看门狗还在跑直接 return，开关打开后要等两分钟才真上岗
            clearState(app)
            // 这个开关就是「自动拉回」的总闸：打开它 = 让它工作，所以顺带清掉「停止全部」的
            // 停顿标记（start() 会因它一次都不 spawn，卡片就永远停在「已暂停（用户停止全部）」）。
            // 想再停：按状态页的「停止」/ Bot 页的「停止全部」，标记会重新写上。
            if (isUserStopped(app)) {
                app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_STOPPED, false).apply()
                allDirs(app).forEach { runCatching { File(it, PAUSE).delete() } }
                log("设置里打开「自动拉回」：清掉「停止全部」的停顿标记")
            }
            log("设置里打开「自动拉回」：立刻开启自动拉回")
            poke(app)
        } else {
            log("设置里关闭「自动拉回」：关闭自动拉回并不主动启用")
            stop(app, "设置里关了自动拉回")
        }
    }

    /**
     * 卡片上「恢复自动拉回」：达上限暂停后，用户点卡片确认恢复。
     *
     * 三件事：① 把「达上限」的暂停状态复位 —— 计数 COUNT 只活在脚本进程里，脚本一退就没了，
     * 残留的是 state=reason=limit + 心跳这两份「尸体」，删掉即等于把计数清零；
     * ② 让看门狗重新上岗（[poke] → tick → start；start() 见到 limit 会直接 return，所以必须先清状态）；
     * ③ 写一行日志，App 侧与脚本侧都在同一份 autopull.log 里。
     */
    fun resumeFromLimit(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        allDirs(app).forEach { d ->
            runCatching { File(d, STATE).delete() }
            runCatching { File(d, HB).delete() }
            runCatching { File(d, OFF).delete() }
            // 恢复 = 用户想让自动拉回工作：停顿标记也要一起清，否则 start() 仍然不上岗
            runCatching { File(d, PAUSE).delete() }
        }
        app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_STOPPED, false).apply()
        log("已手动恢复（原因为达到上限）")
        poke(app)
    }

    // ── 对外：用户意图 ─────────────────────────────────────────────────────

    /**
     * 用户点「停止全部」/「启动全部」时调。
     *
     * 标记写两处：App 私有 prefs（user_stopped，给 UI 和 App 侧判定读）+ 外部目录里的
     * pause 文件（shell 读不到 App 私有 prefs，只能靠这个文件知道用户不想被拉回）。
     */
    fun setUserStopped(ctx: Context, stopped: Boolean) {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_STOPPED, stopped).apply()
        allDirs(app).forEach { d ->
            if (stopped) {
                if (d.exists() || d == dir(app)) {
                    runCatching {
                        d.mkdirs()
                        File(d, PAUSE).writeText("user_stopped=1")
                    }
                }
            } else {
                runCatching { File(d, PAUSE).delete() }
                // 用户重新启动 = 想跑：如果看门狗是「达上限」自己退的，顺手解除停顿让它重新上岗；
                // 没到上限就别动状态文件，否则监督线程会以为脚本没了、再起一个重复的
                val st = readState(d)
                if (st.state == "paused" && st.reason == "limit") {
                    runCatching { File(d, STATE).delete() }
                    runCatching { File(d, OFF).delete() }
                }
            }
        }
        log(
            if (stopped) "用户点「停止全部」：已写停顿标记（user_stopped=true）"
            else "用户点「启动全部」：已清停顿标记（user_stopped=false）",
        )
        poke(app)
    }

    // ── 对外：监督 ─────────────────────────────────────────────────────────

    /**
     * 保证「监督线程」在跑（幂等）：它每 20s 判一次模式与通道，
     * 满足了就把看门狗拉起来，不满足了就让它退出。
     *
     * App 启动（Activity / 前台服务 / 授权成功）都调它，所以不需要任何 UI 开关。
     */
    fun supervise(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        synchronized(this) {
            val t = supervisor
            if (t != null && t.isAlive) return
            supervisor = Thread {
                while (true) {
                    try {
                        tick(app)
                    } catch (e: Throwable) {
                        log("监督异常：" + e.message)
                    }
                    runCatching { Thread.sleep(20_000L) }
                }
            }.also {
                it.isDaemon = true
                it.name = "autopull-supervisor"
                it.start()
            }
        }
    }

    /** 立刻判一次（授权成功 / 用户点了按钮之后，不用等下一个 20s） */
    fun poke(ctx: Context) {
        val app = ctx.applicationContext
        supervise(app)
        Thread {
            runCatching { tick(app) }.onFailure { log("立即判定失败：" + it.message) }
        }.also { it.isDaemon = true }.start()
    }

    @Volatile
    private var supervisor: Thread? = null

    /** 通道连续判定失败的次数（进程刚被拉起来时 binder 还没绑上，别急着下结论） */
    private var unboundTicks = 0

    /** 上一轮看到的模式：用来发现 ADB ↔ root 切换，好换通道（任何时刻只允许一份脚本） */
    @Volatile
    private var lastMode: RunMode? = null

    /**
     * 一次判定只允许一个人做。
     *
     * 三个入口（Application 起来、Activity 起来、监督线程每 20s）会同时调它：
     * 不串行的话每人都读到「脚本不在」各 spawn 一份，后起的把先起的 pid 顶掉，
     * 日志里就是「检测到新的看门狗，本进程退出」+ 两条「看门狗已启动」。
     */
    private val gate = Any()

    private fun tick(ctx: Context) = synchronized(gate) { tickLocked(ctx) }

    private fun tickLocked(ctx: Context) {
        // 日志轮转统一交由 watchdog.sh 单进程负责，避免 App 进程与看门狗并发 rotate/truncate 丢行
        val mode = ModeStore.get(ctx) ?: ModeStore.initial(ctx)

        // 离开 ADB 模式：显式把 Shizuku 的 UserService 解绑掉。
        // 不解绑的话那个「包名:shell」的 app_process 没人叫它退，几小时后就成了 PPID=1 的孤儿
        if (lastMode == RunMode.ADB && mode != RunMode.ADB) {
            ShizukuShell.unbind("切出 ADB 模式（" + mode.label + "）")
        }

        // 设置里关掉了：一次都不 spawn；已经占着岗的脚本收掉（写 off，脚本看到就 exit）
        if (!autoEnabled(ctx)) {
            lastMode = mode
            unboundTicks = 0
            stop(ctx, "设置里关了自动拉回")
            return
        }

        // 通道对不上就换岗（模式刚切、或进程重启后旧脚本还占着岗）
        ensureChannel(ctx, mode)
        lastMode = mode

        when (mode) {
            RunMode.ADB -> {
                // 「通道可用」= 手里有代理 **且** Shizuku 的 binder 还活着：
                // 只看 bound 会被死 binder 骗（Shizuku 被 SIGKILL 时 binderDied 未必回调）
                if (!channelReady()) {
                    if (ShizukuShell.bound) ShizukuShell.invalidate("Shizuku 的 binder 已失联")
                    // **按需绑定**：这里不 bind。绑一次就是 Shizuku 起一个 `<包名>:shell` 的
                    // app_process（125MB），而本进程一死 Shizuku 不回收它 —— 那就是现场的孤儿。
                    // 真正要用 shell 的地方（spawn/stop/白名单/relaunch）会走 ensureForUse 按需绑，
                    // 只看「有没有整机 CPU」这种采样永远不 bind。
                    if (!ShizukuShell.running()) ShizukuShell.state(ctx)
                }
                if (!channelReady()) {
                    unboundTicks++
                    if (unboundTicks == 1) {
                        log(
                            "Shizuku 通道未绑定（running=" + ShizukuShell.running() +
                                "，已授权=" + ShizukuShell.hasPermission() + "：" +
                                ShizukuShell.lastError.ifBlank { "无" } + "）—— 按需绑定，等真要用 shell 再绑",
                        )
                    }
                    // 只有 Shizuku 真不可用（没跑 / 没授权）才算「通道断开」；单纯「还没按需绑定」
                    // 不能去收脚本 —— 否则每次启动都变成「bind 一次 + 杀掉看门狗」的抖动
                    val broken = !(ShizukuShell.running() && ShizukuShell.hasPermission())
                    if (broken) {
                        if (alive(ctx) && unboundTicks >= 3) {
                            stop(ctx, "Shizuku 通道断开（bound=false）")
                            unboundTicks = 0
                        }
                        return
                    }
                    // Shizuku 在跑且已授权，只是**还没按需绑定**：照常走 start()。
                    // 脚本还活着（心跳新鲜）→ 什么都不做、一个 bind 都不发；
                    // 脚本真没了 → spawnOnce 里的 ensureForUse 才按需绑一次（这才是「真要用 shell」）
                }
                unboundTicks = 0
                start(ctx, RunMode.ADB)
            }

            RunMode.ROOT -> {
                // root 通道和 ADB 走同一份脚本，只是 spawn 走 su：这里不另写一套逻辑
                if (!RootHost.hasRoot()) {
                    if (alive(ctx)) stop(ctx, "未授权/无 root 权限")
                    return
                }
                start(ctx, RunMode.ROOT)
            }

            RunMode.NORMAL -> if (alive(ctx)) stop(ctx, "运行模式已切到普通")
        }
    }

    /**
     * 保证「跑着的那份脚本」用的正是当前模式该用的通道。
     *
     * 两种情况都会换岗：① 模式刚切（ADB ↔ root ↔ 普通）；② 进程重启后旧脚本仍占着岗，
     * 而它的通道和当前模式对不上（比如上一轮是 shell 通道，这轮是 root）。
     * 不换的话 start() 会被旧心跳骗成「已经在跑」直接 return —— 一直留在旧通道，
     * 或者旧脚本没死掉，和新脚本两份同时拉回。
     *
     * 杀旧脚本必须用**它自己的**通道（root 杀得掉 shell，shell 杀不掉 root）。
     */
    private fun ensureChannel(ctx: Context, mode: RunMode) {
        val st = allDirs(ctx).map { readState(it) }.firstOrNull { it.alive } ?: State()
        val want = if (mode == RunMode.ROOT) "root" else "shell"
        val prev = lastMode
        val modeChanged = prev != null && prev != mode
        val channelDiffers = mode != RunMode.NORMAL && st.alive &&
            st.channel.isNotBlank() && st.channel != want
        if (!modeChanged && !channelDiffers) return
        val oldRoot = st.alive && st.channel == "root"
        val via = when {
            oldRoot -> RunMode.ROOT
            prev != null && prev != RunMode.NORMAL -> prev
            else -> if (oldRoot) RunMode.ROOT else RunMode.ADB
        }
        val reason = if (channelDiffers) {
            "看门狗通道与当前模式不一致（" + st.channel + " → " + want + "）"
        } else {
            "运行模式切换（" + (prev?.label ?: "-") + " → " + mode.label + "）"
        }
        stop(ctx, reason, via)
        clearState(ctx)
        unboundTicks = 0
    }

    /** 通道可用时把看门狗拉起来（已经在跑就什么都不做） */
    private fun start(ctx: Context, mode: RunMode) {
        val d = dir(ctx, mode) ?: return
        val st = readState(d)
        // 「已达上限」是脚本自己下的结论：别重启它，不然上限形同虚设（等用户点「启动全部」再解放）
        if (st.state == "paused" && st.reason == "limit") return
        // reason=off：外面正让它退出，这轮交给 stop() 收尸，别抢着重启
        if (st.state == "paused" && st.reason == "off") return
        // 三重判定：心跳新鲜但进程没了（被 kill -9 就是这么死的）也算死
        if (aliveNow(d, st)) return
        if (isUserStopped(ctx)) {
            // 用户停过且脚本不在了：标记已经表达了意图，不重新拉起
            if (!File(d, PAUSE).exists()) {
                runCatching {
                    d.mkdirs()
                    File(d, PAUSE).writeText("user_stopped=1")
                }
            }
            return
        }
        d.mkdirs()
        // 清理旧版本残留在外部存储的脚本与 PID 文件，彻底杜绝外部存储提权面
        externalDir(ctx)?.let { ext ->
            runCatching { File(ext, SCRIPT).delete() }
            runCatching { File(ext, PID).delete() }
        }
        // 到这里就是「脚本已死」：先把尸体标清楚（state=dead），日志留下死因
        if (st.hb > 0 || st.state != "off") log("看门狗已死（" + deadWhy(d, st) + "）：清掉状态并重新拉起")
        markDead(d, mode, st)
        val privDir = privDirPath(ctx.packageName, mode)
        val text = scriptText(ctx, d, mode, privDir)
        runCatching { File(d, OFF).delete() }
        var ok = spawnOnce(ctx, mode, d, privDir, text)
        if (!ok) {
            log("看门狗启动失败：pid 不存在，重试一次")
            runCatching { Thread.sleep(1000L) }
            ok = spawnOnce(ctx, mode, d, privDir, text)
        }
        if (!ok) {
            log("看门狗启动失败：pid 不存在（重试后仍不存在，" + d.absolutePath + "）")
            return
        }
        log(
            "看门狗已启动（" + mode.label + " 通道，pid " + pidOf(d) + "，周期 " + PERIOD + "s，" +
                (WINDOW_SEC / 60) + " 分钟内最多 " + MAX_HITS + " 次）",
        )
    }

    /**
     * 起一份新脚本，并且**必须**让它脱离 su / Shizuku 的 shell：父 shell 一退出就跟着死，
     * 正是「App 重启后没有自动上岗」的根本原因。
     *
     * 脚本与 PID 文件只落特权独占 0700 目录（不再放进外部存储，也不再 chmod 0777/0666），
     * 经 Base64 写入临时文件后原子改名并 chmod 0600，杜绝外部应用篡改提权。
     */
    private fun spawnOnce(ctx: Context, mode: RunMode, d: File, privDir: String, scriptBody: String): Boolean {
        if (!SAFE_PATH_RE.matches(d.absolutePath) || !SAFE_PATH_RE.matches(privDir)) {
            log("看门狗启动失败：路径含非法字符")
            return false
        }
        LogRotate.rotateIfNeeded(File(d, LOGFILE))
        LogRotate.rotateIfNeeded(File(d, RUNLOG))
        val privScript = "$privDir/$SCRIPT"
        val privPid = "$privDir/$PID"
        val b64 = java.util.Base64.getEncoder().encodeToString(scriptBody.toByteArray(Charsets.UTF_8))
        val killOld = buildKillByPidFileSnippet(privPid)
        val cmd = "umask 077; " +
            "mkdir -p " + sq(privDir) + " && chmod 0700 " + sq(privDir) + " && " +
            "mkdir -p " + sq(d.absolutePath) + " && rm -f " + sq(File(d, OFF).absolutePath) + "; " +
            killOld + "; " +
            "rm -f " + sq(privPid) + " " + sq(File(d, HB).absolutePath) + "; " +
            "printf '%s' " + sq(b64) + " | base64 -d > " + sq("$privScript.tmp") + " && " +
            "mv -f " + sq("$privScript.tmp") + " " + sq(privScript) + " && " +
            "chmod 0600 " + sq(privScript) + " && " +
            "nohup setsid sh " + sq(privScript) + " </dev/null >>" +
            sq(File(d, RUNLOG).absolutePath) + " 2>&1 & echo spawned"
        runCatching {
            // 起看门狗是「真要用 shell」的场景：ADB 通道到这里才按需绑定（启动时不绑）
            val out = if (mode == RunMode.ADB) {
                ShizukuShell.ensureForUse(ctx)
                ShizukuShell.exec(cmd)
            } else {
                RootHost.sh(cmd).out
            }
            if (!out.contains("spawned")) log("看门狗启动失败：" + out.trim())
        }
        // 脚本自己写 pid；3 秒内用 kill -0 + /proc/cmdline 验活（state/hb 会被上一份脚本的残留骗过去）
        val want = if (mode == RunMode.ROOT) "root" else "shell"
        for (i in 1..6) {
            runCatching { Thread.sleep(500L) }
            val pid = pidOf(d)
            if (isValidPid(pid) && kill0(pid, want)) return true
        }
        return false
    }

    /**
     * 让看门狗退出（写 off 标记，同时尽量立刻杀进程；通道没了就靠脚本下一轮自己看到标记）。
     *
     * [via] 指定用哪条通道去杀：换模式时必须用**旧**通道 —— shell 杀不掉 uid 0 的进程，
     * 不然切 root→ADB 时旧脚本会活下来，变成两份同时在跑。为空就按当前模式。
     */
    private fun stop(ctx: Context, reason: String, via: RunMode? = null) {
        val mode = via ?: ModeStore.get(ctx)
        val d = dir(ctx, mode) ?: return
        // 同一条暂停原因只记一次（脚本退出前心跳还新鲜，下一轮会再来一次，不该重复刷屏）
        val off = File(d, OFF)
        val same = off.exists() && runCatching { off.readText() }.getOrNull() == reason
        allDirs(ctx).forEach { dirItem ->
            if (dirItem.exists() || dirItem == d) {
                runCatching {
                    dirItem.mkdirs()
                    File(dirItem, OFF).writeText(reason)
                }
            }
        }
        // 杀进程这一步不能进「同一原因只记一次」的分支：off 内容没变、但进程还在时也得补一刀
        val stillAlive = alive(ctx)
        if (same && !stillAlive) return
        val targetMode = if (mode == RunMode.ROOT) RunMode.ROOT else RunMode.ADB
        val privPid = privDirPath(ctx.packageName, targetMode) + "/" + PID
        val cmd = buildKillByPidFileSnippet(privPid) + "; " +
            "rm -f " + sq(privPid) + "; " +
            "pkill -9 -f 'autopull/watch[d]og.sh' 2>/dev/null; echo done"
        var killed = false
        runCatching {
            if (mode == RunMode.ADB && ShizukuShell.bound) {
                ShizukuShell.exec(cmd)
                killed = true
            } else if (mode == RunMode.ROOT) {
                RootHost.sh(cmd)
                killed = true
            }
        }
        // 选中的通道不在（Shizuku 没绑 / 刚切模式）：root 早就授权过就再用 su 补一刀，
        // 否则旧脚本会活下来，和新脚本两份同时拉回（root 杀得掉任何 uid 的进程）
        if (!killed && RootHost.known() == true) runCatching { RootHost.sh(cmd) }
        if (same) return
        log("看门狗已停止（" + reason + "）")
    }

    /**
     * 换通道时清掉旧脚本留下的状态与心跳。
     *
     * 不清的话 start() 会被「上一秒刚写的心跳」骗成「已经在跑」直接 return —— 结果一直留在旧通道。
     * pid 文件故意留着：start() 起新脚本前会按它再 kill 一次，双保险。
     */
    private fun clearState(ctx: Context) {
        allDirs(ctx).forEach { d ->
            runCatching { File(d, STATE).delete() }
            runCatching { File(d, HB).delete() }
        }
    }

    private fun channelReady(): Boolean = ShizukuShell.bound && ShizukuShell.running()

    private fun alive(ctx: Context): Boolean = allDirs(ctx).any { aliveNow(it) }

    /**
     * **三重**存活判定（任何一条不成立都算「脚本已死」）：
     *   ① kill -0 <pid> 且 /proc/<pid>/cmdline 命中 watchdog.sh —— 进程真的在；
     *   ② autopull.hb 在 2 个周期（[PERIOD]*2 秒）内更新过 —— 进程在但卡死也算死；
     *   ③ state 是 running（limit / off / dead 这些「尸体状态」都不算活）。
     *
     * 文件是 App 能低成本读的，所以先读文件，最后才走通道跑 kill -0。
     */
    /** 上次通过 su 跑 kill -0 复核 root 看门狗的时间戳（毫秒）；心跳新鲜时低频抽检，避免 20s 一次 su 耗电。 */
    @Volatile
    private var lastRootKill0At = 0L

    private const val ROOT_KILL0_INTERVAL_MS = 5L * 60L * 1000L

    private fun aliveNow(d: File, st: State = readState(d)): Boolean {
        if (st.state != "running") return false
        if (!st.alive) return false
        val pid = st.pid.ifBlank { pidOf(d) }
        if (!isValidPid(pid)) return false
        // ADB 通道是按需绑定的：没绑定的时候 kill -0 得先 bind，而「只为确认还活着」不值得
        // 一个新进程（每次进程重启会多留一个 :shell 孤儿）。这种情况退一步只认心跳文件：
        // 心跳 2 个周期内刷过、state 还是 running，就当它活着；真异常会有别的路径去处理。
        if (st.channel != "root" && !ShizukuShell.bound) return true
        // root 模式下看门狗每 PERIOD 秒写一次心跳；心跳新鲜时仅每 5 分钟做一次 su kill -0 复核，
        // 把 20s 高频 su（4320 次/天）降到约 288 次/天，心跳超时仍会立刻触发拉起。
        if (st.channel == "root") {
            val now = System.currentTimeMillis()
            if (lastRootKill0At > 0L && now - lastRootKill0At < ROOT_KILL0_INTERVAL_MS) {
                return true
            }
            val ok = kill0(pid, st.channel)
            if (ok) lastRootKill0At = now
            return ok
        }
        return kill0(pid, st.channel)
    }

    /** kill -0：进程在不在。严格校验纯数字 PID 后才拼命令，并核对 /proc/cmdline。 */
    private fun kill0(pid: String, channel: String): Boolean {
        val cmd = buildKill0Cmd(pid) ?: return false
        val out = runCatching {
            when {
                channel == "root" && RootHost.hasRoot() -> RootHost.sh(cmd).out
                channel == "root" -> if (ShizukuShell.bound) ShizukuShell.exec(cmd) else ""
                ShizukuShell.bound -> ShizukuShell.exec(cmd)
                RootHost.known() == true -> RootHost.sh(cmd).out
                else -> ""
            }
        }.getOrDefault("")
        return out.contains("alive")
    }

    private fun pidOf(d: File): String {
        val fromState = readState(d).pid
        if (isValidPid(fromState)) return fromState
        return runCatching { File(d, PID).readText().trim() }
            .getOrNull()
            ?.takeIf { isValidPid(it) }
            .orEmpty()
    }

    /** 死因（只进日志；UI 只看 state） */
    private fun deadWhy(d: File, st: State): String {
        val pid = pidOf(d)
        val who = if (pid.isBlank()) "pid 未知" else "pid " + pid
        val ago = if (st.hb <= 0) -1L else System.currentTimeMillis() / 1000 - st.hb
        return when {
            st.state == "dead" -> "上一次没起来（state=dead），" + who
            st.state != "running" ->
                "state=" + st.state + (if (st.reason != "none") "/" + st.reason else "") + "，" + who
            !st.alive -> "心跳 " + ago + "s 没更新（超过 " + PERIOD * 2 + "s），" + who
            else -> who + " 不存在"
        }
    }

    /** 把尸体标成 state=dead：UI 立刻显示未启用，下一轮也不会被旧心跳骗成「还在跑」 */
    private fun markDead(d: File, mode: RunMode, st: State) {
        val ch = if (mode == RunMode.ROOT) "root" else "shell"
        val text = "state=dead\n" +
            "reason=" + (if (st.reason == "none") "dead" else st.reason) + "\n" +
            "count=" + st.count + "\n" +
            "since=0\n" +
            "last=" + st.last + "\n" +
            "channel=" + ch + "\n" +
            "pid=\n"
        runCatching { File(d, STATE).writeText(text) }
        runCatching { File(d, HB).delete() }
        runCatching { File(d, PID).delete() }
    }

    // ── 文件通道 ───────────────────────────────────────────────────────────

    private fun privateDir(ctx: Context): File = File(ctx.filesDir, "autopull")

    private fun externalDir(ctx: Context): File? = ctx.getExternalFilesDir(null)?.let { File(it, "autopull") }

    /**
     * 状态与标记目录：root 模式全程使用应用私有目录（files/autopull），不碰外部存储；
     * ADB（shell uid 2000）受 SELinux 限制无法访问 app_data_file，状态/标记退回外部私有目录，
     * 但脚本与 PID 始终只放 0700 特权目录，外部目录内绝不存放可执行脚本。
     */
    private fun dir(ctx: Context, mode: RunMode? = ModeStore.get(ctx)): File? =
        if (mode == RunMode.ROOT) privateDir(ctx) else externalDir(ctx)

    private fun allDirs(ctx: Context): List<File> =
        listOfNotNull(privateDir(ctx), externalDir(ctx)).distinctBy { it.absolutePath }

    private fun readState(d: File): State {
        val f = File(d, STATE)
        if (!f.exists()) return State()
        val m = runCatching {
            f.readLines().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
            }.toMap()
        }.getOrNull() ?: return State()
        val hb = runCatching {
            val hf = File(d, HB)
            if (hf.isFile) hf.readText().trim().toLongOrNull() ?: 0L else 0L
        }.getOrDefault(0L)
        return State(
            state = m["state"] ?: "off",
            reason = m["reason"] ?: "none",
            count = m["count"]?.toIntOrNull() ?: 0,
            last = m["last"]?.toLongOrNull() ?: 0L,
            hb = hb,
            channel = m["channel"] ?: "",
            pid = m["pid"]?.trim()?.takeIf { isValidPid(it) }.orEmpty(),
        )
    }

    private fun clock(sec: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(sec * 1000))

    // ── 看门狗脚本（ADB / root 共用同一份）────────────────────────────────

    /**
     * 脚本模板。§ 代替 $（Kotlin 原始字符串里 $ 会被当模板插值，没法直接写 shell 变量）。
     *
     * 判定只有一条：「应当运行」= 没有用户停顿标记；此时进程不在就 am start 拉回来。
     * 兜底全写在脚本里，App 死没死都不影响判定。
     */
    private fun scriptText(ctx: Context, d: File, mode: RunMode, privDir: String): String {
        val pkg = ctx.packageName
        val channel = if (mode == RunMode.ROOT) "root" else "shell"
        // 拉起日志里写的命令名：「已通过 su 拉起」/「已通过 shell 拉起」，一眼看出走的哪条通道
        val via = if (mode == RunMode.ROOT) "su" else "shell"
        return TPL
            .replace("@PKG@", pkg)
            .replace("@ACT@", "com.wjljh.andbna.MainActivity")
            .replace("@DIR@", d.absolutePath)
            .replace("@PRIV_DIR@", privDir)
            .replace("@CH@", channel)
            .replace("@VIA@", via)
            .replace("@PERIOD@", PERIOD.toString())
            .replace("@MAX@", MAX_HITS.toString())
            .replace("@WIN@", WINDOW_SEC.toString())
            .replace("§", "$")
    }

    private val TPL: String = """
#!/system/bin/sh
# AndbnA 自动拉回看门狗（由 App 生成并写入特权 0700 目录，每次启用都会覆盖）
umask 077
PKG='@PKG@'
ACT='@ACT@'
DIR='@DIR@'
PRIV_DIR='@PRIV_DIR@'
CH='@CH@'
LOG="§DIR/autopull.log"
RUNLOG="§DIR/autopull.run.log"
LOG_MAX=2097152
STATE="§DIR/autopull.state"
OFF="§DIR/autopull.off"
PAUSE="§DIR/autopull.pause"
PIDF="§PRIV_DIR/autopull.pid"
HB="§DIR/autopull.hb"
PERIOD=@PERIOD@
MAX=@MAX@
WIN=@WIN@

APP_UG=""
if [ "§CH" = "root" ]; then
  APP_UG=§(stat -c '%u:%g' "§DIR" 2>/dev/null)
fi

fix_perm() {
  if [ "§CH" = "root" ]; then
    if [ -n "§APP_UG" ]; then
      chown "§APP_UG" "§@" 2>/dev/null
      chmod 0600 "§@" 2>/dev/null
    else
      chmod 0644 "§@" 2>/dev/null
    fi
  fi
}

COUNT=0
SINCE=0
LAST=0
REASON=none
PAUSE_SEEN=0
ALIVE=0

mkdir -p "§PRIV_DIR" && chmod 0700 "§PRIV_DIR" 2>/dev/null
echo §§ > "§PIDF"
chmod 0600 "§PIDF" 2>/dev/null
: >> "§LOG" 2>/dev/null
fix_perm "§LOG"
date +%s > "§HB"
fix_perm "§HB"

rotate_log() {
  [ -f "§1" ] || return
  SZ=§(wc -c < "§1" 2>/dev/null)
  if [ -n "§SZ" ] && [ "§SZ" -ge "§LOG_MAX" ] 2>/dev/null; then
    mv -f "§1" "§1.1" 2>/dev/null || : > "§1"
    fix_perm "§1.1"
  fi
}

cap_runlog() {
  [ -f "§RUNLOG" ] || return
  SZ=§(wc -c < "§RUNLOG" 2>/dev/null)
  if [ -n "§SZ" ] && [ "§SZ" -ge "§LOG_MAX" ] 2>/dev/null; then
    cp -f "§RUNLOG" "§RUNLOG.1" 2>/dev/null
    : > "§RUNLOG" 2>/dev/null
    fix_perm "§RUNLOG" "§RUNLOG.1"
  fi
}

al() {
  rotate_log "§LOG"
  echo "§(date '+%m-%d %H:%M:%S') 自动拉回：§1" >> "§LOG"
  /system/bin/log -t AndbnA "自动拉回：§1" >/dev/null 2>&1
  fix_perm "§LOG"
}

write_state() {
  {
    echo "state=§1"
    echo "reason=§REASON"
    echo "count=§COUNT"
    echo "since=§SINCE"
    echo "last=§LAST"
    echo "channel=§CH"
    echo "pid=§§"
  } > "§STATE.tmp" && mv -f "§STATE.tmp" "§STATE"
  fix_perm "§STATE"
}

al "看门狗已启动（§CH 通道，周期 §{PERIOD}s，§((WIN/60)) 分钟内最多 §MAX 次）"
write_state running

while :; do
  # 同一时刻只允许一份看门狗：特权目录里的 pid 文件不是自己就退出（后起的赢）
  if [ -f "§PIDF" ]; then
    OTH=§(cat "§PIDF" 2>/dev/null | tr -d ' \t\r\n')
    case "§OTH" in ''|*[!0-9]*|0*) OTH="" ;; esac
    if [ -n "§OTH" ] && [ "§OTH" != "§§" ]; then
      al "检测到新的看门狗（pid §OTH），本进程退出"
      exit 0
    fi
  fi
  # 活下来就每轮抢注一次：外面（设置页关掉 / 换模式）永远按特权 pid 文件杀得掉这一个
  echo §§ > "§PIDF"
  chmod 0600 "§PIDF" 2>/dev/null
  if [ -f "§OFF" ]; then
    REASON=off
    write_state paused
    rm -f "§PIDF"
    al "看门狗已停止（收到停用标记）"
    exit 0
  fi
  if [ -f "§PAUSE" ]; then
    if [ "§PAUSE_SEEN" = "0" ]; then
      PAUSE_SEEN=1
      REASON=user
      write_state paused
      al "用户已停止全部，本轮不拉回"
    fi
  else
    if [ "§PAUSE_SEEN" = "1" ]; then
      PAUSE_SEEN=0
      REASON=none
      al "用户已重新启动，恢复拉回"
    fi
    if pidof "§PKG" >/dev/null 2>&1; then
      ALIVE=§((ALIVE + 1))
      if [ "§COUNT" -gt 0 ] && [ "§ALIVE" -ge 2 ]; then
        COUNT=0
        SINCE=0
        write_state running
        al "运行已稳定，计数重置"
      fi
    else
      ALIVE=0
      NOW=§(date +%s)
      if [ "§COUNT" -gt 0 ] && [ §((NOW - SINCE)) -ge "§WIN" ]; then
        COUNT=0
        SINCE=0
      fi
      if [ "§COUNT" -ge "§MAX" ]; then
        REASON=limit
        write_state paused
        rm -f "§PIDF"
        al "已达上限，暂停"
        exit 0
      fi
      if [ "§COUNT" -eq 0 ]; then SINCE=§NOW; fi
      COUNT=§((COUNT + 1))
      LAST=§NOW
      # 拉起：root 直接起服务（uid 0 不受 exported 限制）；shell 只能 start 无界面跳板
      # （BotService 是 exported=false，shell 起它会被 AMS Permission Denial）。
      # 两条通道都必须看返回码与输出：失败就记失败，不许再写「已通过 … 拉起」。
      if [ "§CH" = "root" ]; then
        OUT=§(am start-foreground-service -n "§PKG/com.wjljh.andbna.local.BotService" -a com.wjljh.andbna.START_LOCAL 2>&1)
      else
        OUT=§(am start -n "§PKG/com.wjljh.andbna.local.WakeActivity" 2>&1)
      fi
      RC=§?
      OK=0
      # 成功判据：rc=0、没有 Error 行、且输出里有 Starting（Activity 是 "Starting: Intent"，
      # 服务是 "Starting service: Intent"，两种都认）
      if [ "§RC" -eq 0 ] && ! printf '%s' "§OUT" | grep -q '^Error' && printf '%s' "§OUT" | grep -q 'Starting'; then
        OK=1
      fi
      write_state running
      if [ "§OK" = "1" ]; then
        al "已通过 @VIA@ 拉起（第 §{COUNT} 次）"
      else
        WHY=§(printf '%s' "§OUT" | grep -m1 -E 'Error|Exception|not exported|Permission Denial' | cut -c1-160)
        [ -z "§WHY" ] && WHY="rc=§RC 无输出"
        al "拉起失败（第 §{COUNT} 次，rc=§RC）：§WHY"
      fi
    fi
  fi
  cap_runlog
  date +%s > "§HB"
  fix_perm "§HB"
  sleep "§PERIOD"
done
"""
}
