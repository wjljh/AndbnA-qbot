package com.wjljh.andbna.local

import androidx.annotation.Keep
import org.json.JSONObject

/**
 * Python(Chaquopy) → Kotlin 本地模型桥。
 *
 * Python 侧调用：
 *   from java import jclass
 *   res = jclass("com.wjljh.andbna.local.LocalCliBridge").complete(json.dumps(req))
 *
 * request:
 *   {"provider":"codex-local"|"agy-local","prompt":"...","timeoutSec":60,"model":"","allowSu":false,"requestId":"","webSearch":false}
 * response:
 *   {"ok":true,"text":"..."}
 *   | {"ok":false,"code":"NOT_INSTALLED|ROOT_DENIED|AUTH_REQUIRED|QUOTA_EXCEEDED|TIMEOUT|EMPTY|BAD_OUTPUT|BUSY|CANCELLED|UNKNOWN","message":"..."}
 */
@Keep
object LocalCliBridge {

    @Keep
    @JvmStatic
    fun complete(requestJson: String): String {
        val reqObj = try {
            JSONObject(requestJson)
        } catch (e: Throwable) {
            return errorJson(LocalCliRunner.CODE_BAD_OUTPUT, "无效请求 JSON: ${e.message ?: e.javaClass.simpleName}")
        }

        val provider = reqObj.optString("provider", "").trim()
        val prompt = reqObj.optString("prompt", "")
        val timeoutSec = reqObj.optInt("timeoutSec", 60)
        val model = reqObj.optString("model", "").trim()
        val requestId = reqObj.optString("requestId", "").trim()
        val quotaLimitPercent = reqObj.optInt("quotaLimitPercent", 0).coerceIn(0, 100)
        // 未传时按关闭处理（fail-closed）；Python 侧会按 llm.json 的 web_search_enabled（默认 true）显式传入
        val webSearch = reqObj.optBoolean("webSearch", false)

        val image = reqObj.optString("image", "")
        val bot = reqObj.optString("stickerBot", "")
        if (bot.isNotEmpty() && (image.isNotEmpty() || !StickerStore.validBotId(bot))) {
            return errorJson(LocalCliRunner.CODE_BAD_OUTPUT, "无效生图目标")
        }

        // 固定 PROOT_ONLY：忽略任何外部传入的 allowSu
        val result = LocalCliRunner.complete(
            LocalCliRunner.Request(
                provider = provider,
                prompt = prompt,
                timeoutSec = timeoutSec,
                model = model,
                allowSu = false,
                requestId = requestId,
                quotaLimitPercent = quotaLimitPercent,
                webSearch = webSearch && image.isEmpty(),
                image = image,
                stickerBot = bot,
            ),
            mode = LocalCliRunner.BackendMode.PROOT_ONLY,
        )

        return if (result.ok) {
            JSONObject()
                .put("ok", true)
                .put("text", result.text)
                .apply { if (result.stickerId.isNotEmpty()) put("stickerId", result.stickerId) }
                .toString()
        } else {
            errorJson(
                result.code.ifBlank { LocalCliRunner.CODE_UNKNOWN },
                result.message.ifBlank { "本地模型调用失败" },
            )
        }
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()
}
