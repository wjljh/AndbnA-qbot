package com.wjljh.andbna.ui.component

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wjljh.andbna.local.BotStore
import com.wjljh.andbna.ui.PanelColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 升级一次性迁移遮罩动画宿主（挂载在 PanelApp 顶层）。
 *
 * 仅在检测到旧版单套模型配置（llm.json / prefs 含旧 api/key 且无 http_apis，且尚未打过
 * [BotStore.KEY_HTTP_APIS_MIGRATED] 标记）时触发一次：
 *  · 显示全屏半透明遮罩 + 居中进度卡片（约 1.3 秒）；
 *  · 后台 IO 线程执行 [BotStore.runHttpApisMigration]（在应用私有目录内将旧配置迁移至 http-1，无需任何权限）；
 *  · 完成后自动淡出并写入永久标记，后续启动不再出现。
 */
@Composable
fun ModelMigrationOverlayHost() {
    val ctx = LocalContext.current
    var visible by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        val need = withContext(Dispatchers.IO) { BotStore.needsHttpApisMigration(ctx) }
        if (!need) return@LaunchedEffect
        Log.i("AndbnA", "检测到旧版模型配置，开始一次性迁移遮罩动画")
        visible = true
        done = false
        progress.snapTo(0f)
        coroutineScope {
            val migrateJob = async(Dispatchers.IO) {
                BotStore.runHttpApisMigration(ctx)
            }
            progress.animateTo(
                targetValue = 0.82f,
                animationSpec = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            )
            migrateJob.await()
        }
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing),
        )
        done = true
        delay(280L)
        visible = false
        Log.i("AndbnA", "旧版模型配置迁移遮罩动画完成")
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(180)) + scaleIn(initialScale = 0.96f, animationSpec = tween(220)),
        exit = fadeOut(animationSpec = tween(220)) + scaleOut(targetScale = 0.97f, animationSpec = tween(220)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.48f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 32.dp)
                    .widthIn(min = 240.dp, max = 310.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(PanelColors.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (done) PanelIcons.Layers else PanelIcons.Update,
                        contentDescription = null,
                        tint = PanelColors.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = if (done) "模型配置迁移完成" else "正在迁移模型配置…",
                    fontSize = 17.sp,
                    fontWeight = FontWeight(600),
                    color = PanelColors.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (done) {
                        "已整理为多 HTTP API 配置「HTTP API-1」"
                    } else {
                        "正在将旧版接口数据整理至多配置目录"
                    },
                    fontSize = 13.sp,
                    color = PanelColors.onSurfaceVariantSummary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(PanelColors.surfaceContainerHigh),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.value.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(PanelColors.primary),
                    )
                }
            }
        }
    }
}
