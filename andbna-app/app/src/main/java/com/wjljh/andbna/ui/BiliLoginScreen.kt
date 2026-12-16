package com.wjljh.andbna.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.wjljh.andbna.local.BiliAuth
import com.wjljh.andbna.ui.component.PanelSecondaryButton
import com.wjljh.andbna.ui.component.PanelTokens
import com.wjljh.andbna.ui.component.SecondaryTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 轮询间隔 2 秒，最多 90 次 = 3 分钟（官方 qrcode_key 就活这么久）。 */
private const val BILI_POLL_MS = 2000L
private const val BILI_POLL_MAX = 90

private const val BILI_WAITING = "用 B 站 App 扫码"
private const val BILI_SCANNED = "已扫描，等待确认"
private const val BILI_EXPIRED = "二维码已过期，点击刷新"
private const val BILI_FAILED = "未连上 B 站：点刷新再来"

/** 二维码下方那行：用小号是为了隔离风控，不是权限。 */
private const val BILI_HINT = "建议用小号登录"

/** 登录成功后那行状态：有昵称就带上，接口没给就明说取不到（不弹窗）。 */
private fun biliLoggedText(name: String?): String =
    if (name.isNullOrBlank()) "已登录（未获取到昵称）" else "已登录 · " + name

/**
 * 「B 站登录」二级页：一张二维码 + 一行状态字 + 刷新 / 退出登录。
 *
 * 状态机：generate 出码 → poll 每 2 秒问一次，86101 未扫码 / 86090 已扫未确认 / 0 登录成功
 * （86038 是过期）。成功那次响应里的 Set-Cookie 由 [BiliAuth] 挑三个键写进
 * filesDir/bili_cookie.txt —— 页面只显示登录状态和昵称，cookie 内容哪儿都不显示。
 *
 * 是 NavDisplay 里的二级页（Route.BiliLogin）：整屏滑入 / 返回镜像由 kit 的转场给，
 * 预测性返回走 [PredictiveBackGate]，所以这里不自己接 BackHandler。
 *
 * 登录成功后另调 nav 接口取昵称，落盘 bili_user.txt；取不到就显示「已登录（昵称取不到）」。
 */
@Composable
fun BiliLoginScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var logged by remember { mutableStateOf(false) }
    // 昵称：先读落盘缓存，没有才打接口（每进一次页面最多一次请求）
    var name by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf<ImageBitmap?>(null) }
    var status by remember { mutableStateOf(BILI_WAITING) }
    // 刷新 / 退出登录后 +1：整段「出码 + 轮询」跟着重来一遍
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt, lifecycleOwner) {
        qr = null
        val already = withContext(Dispatchers.IO) { BiliAuth.isLoggedIn(ctx) }
        logged = already
        if (already) {
            name = withContext(Dispatchers.IO) {
                BiliAuth.cachedName(ctx) ?: BiliAuth.fetchName(ctx)
            }
            return@LaunchedEffect
        }
        name = null
        status = BILI_WAITING
        val code = withContext(Dispatchers.IO) { runCatching { BiliAuth.generate() }.getOrNull() }
        if (code == null) {
            status = BILI_FAILED
            return@LaunchedEffect
        }
        qr = withContext(Dispatchers.IO) {
            runCatching { BiliAuth.qrBitmap(code.url).asImageBitmap() }.getOrNull()
        }
        // 二维码位图生成失败时直接停止，避免无码空转轮询 3 分钟
        if (qr == null) {
            status = BILI_FAILED
            return@LaunchedEffect
        }
        // 只在前台 STARTED 时轮询扫码状态：切去 B 站扫码期间不空轮询，切回后沿用同一个二维码继续轮询
        var pollsLeft = BILI_POLL_MAX
        var finished = false
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (!finished && pollsLeft > 0) {
                delay(BILI_POLL_MS)
                pollsLeft--
                val st = withContext(Dispatchers.IO) {
                    runCatching { BiliAuth.poll(ctx, code.key) }.getOrDefault(BiliAuth.State.WAITING)
                }
                when (st) {
                    BiliAuth.State.WAITING -> status = BILI_WAITING
                    BiliAuth.State.SCANNED -> status = BILI_SCANNED
                    BiliAuth.State.DONE -> {
                        logged = true
                        qr = null
                        name = withContext(Dispatchers.IO) { BiliAuth.fetchName(ctx) }
                        finished = true
                    }
                    BiliAuth.State.EXPIRED -> {
                        status = BILI_EXPIRED
                        qr = null
                        finished = true
                    }
                }
            }
            if (!finished && pollsLeft <= 0) {
                status = BILI_EXPIRED
                qr = null
                finished = true
            }
        }
    }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.surface,
        topBar = { SecondaryTopBar(title = "B 站登录", onBack = onBack) },
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = PanelTokens.PageHorizontal),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(24.dp))
            // 白底方框：二维码在深色主题下也得是白底黑块才扫得动
            Box(
                modifier = Modifier
                    .size(220.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = qr
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "B 站登录二维码",
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                    )
                } else {
                    Text(
                        text = if (logged) "已登录" else "没出码",
                        fontSize = 15.sp,
                        color = Color(0xFF888888),
                    )
                }
            }
            // 说明行：二维码下方、状态文字上方
            Spacer(Modifier.height(16.dp))
            Text(
                text = BILI_HINT,
                fontSize = 13.sp,
                color = PanelColors.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (logged) biliLoggedText(name) else status,
                fontSize = 15.sp,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (logged) "搜字幕＆标签用这个号" else "扫完在手机上点确认，二维码有效期3分钟",
                fontSize = 13.sp,
                color = PanelColors.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(PanelTokens.ButtonGap)) {
                PanelSecondaryButton(
                    text = "刷新",
                    enabled = !logged,
                    onClick = { attempt += 1 },
                )
                PanelSecondaryButton(
                    text = "退出登录",
                    enabled = logged,
                    onClick = {
                        scope.launch {
                            // logout 里 cookie + 昵称一起删
                            withContext(Dispatchers.IO) { BiliAuth.logout(ctx) }
                            logged = false
                            name = null
                            status = BILI_WAITING
                            attempt += 1
                        }
                    },
                )
            }
        }
    }
}
