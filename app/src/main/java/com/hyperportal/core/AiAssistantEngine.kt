package com.hyperportal.core

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Stage 2 Async Multimodal AI Engine (OpenAI-compatible Chat Completions API).
 * Supports OpenAI, Gemini OpenAI-compat endpoint, DeepSeek, Doubao, or local Ollama.
 */
object AiAssistantEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()

    private const val SYSTEM_PROMPT = """
你是 HyperPortal 手机任意门的语义意图引擎。用户会拖拽一段聊天文字或一张整屏截图给你。
请你提纯出用户的**真实单一意图和核心实体**（例如“公司在坂田万科，我一会儿先去公司，再去深圳市民中心”，真实目的地是“坂田万科”而非拼接所有地址）。
严格只输出一个 JSON 对象，不要包含 markdown 代码块标记：
{
  "intent": "navigation | travel | media | shopping | food | search | open_ai",
  "entity": "提纯后的核心关键词/地址/商品名/剧名",
  "summary": "一句简短实用的结论或建议（<= 45字）",
  "etaText": "如果是问路耗时则给估算提示，否则 null",
  "recommendedRuleIds": ["从 amap,baidumap,ctrip,fliggy,taobao,jd,pdd,meituan,eleme,bilibili,iqiyi,youku,qqmusic,dragonread,browser,xhs,zhihu 中选1-3个最匹配ID"],
  "quickActionLabel": "主行动按钮文案（如 开始导航 / 搜同款 / 查酒店），可为 null",
  "quickActionUri": "对应直达 Scheme，可为 null"
}
"""

    suspend fun analyze(payload: PortalPayload): Result<AiActionCard> = withContext(Dispatchers.IO) {
        val cfg = PortalPrefs.settings.value
        if (!cfg.aiEnabled || cfg.aiApiKey.isBlank()) {
            return@withContext Result.success(offlineHeuristicCard(payload))
        }

        runCatching {
            val endpoint = cfg.aiBaseUrl.trimEnd('/') + "/chat/completions"
            val userContent: Any = buildUserContent(payload)

            val bodyJson = buildJsonObject {
                put("model", JsonPrimitive(cfg.aiModel.ifBlank { "gpt-4o-mini" }))
                put("temperature", JsonPrimitive(0.2))
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", JsonPrimitive("system"))
                        put("content", JsonPrimitive(SYSTEM_PROMPT.trim()))
                    })
                    add(buildJsonObject {
                        put("role", JsonPrimitive("user"))
                        if (userContent is String) {
                            put("content", JsonPrimitive(userContent))
                        } else {
                            put("content", userContent as JsonArray)
                        }
                    })
                })
            }.toString()

            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${cfg.aiApiKey.trim()}")
                .header("Content-Type", "application/json")
                .post(bodyJson.toRequestBody(mediaTypeJson))
                .build()

            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("AI API HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(raw).jsonObject
                val content = root["choices"]
                    ?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("message")
                    ?.jsonObject?.get("content")
                    ?.jsonPrimitive?.contentOrNull
                    .orEmpty()
                    .trim()
                    .removePrefix("```json")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()

                json.decodeFromString<AiActionCard>(content)
            }
        }
    }

    private fun buildUserContent(payload: PortalPayload): Any {
        val imgFile = payload.imagePath?.let(::File)?.takeIf { it.exists() && it.length() <= 4 * 1024 * 1024 }
        if (imgFile == null) {
            return "来源应用: ${payload.sourcePackage}\n内容: ${payload.text}"
        }
        val b64 = Base64.encodeToString(imgFile.readBytes(), Base64.NO_WRAP)
        return buildJsonArray {
            add(buildJsonObject {
                put("type", JsonPrimitive("text"))
                put(
                    "text",
                    JsonPrimitive("来源应用: ${payload.sourcePackage}。请分析这张图片并给出直达建议。附加文本: ${payload.text}")
                )
            })
            add(buildJsonObject {
                put("type", JsonPrimitive("image_url"))
                put("image_url", buildJsonObject {
                    put("url", JsonPrimitive("data:image/jpeg;base64,$b64"))
                })
            })
        }
    }

    /** Offline fallback so the demo & basic multi-address heuristic work even without an API Key. */
    private fun offlineHeuristicCard(payload: PortalPayload): AiActionCard {
        val text = payload.text.trim()
        // Heuristic for multi-address: "公司在坂田万科，我一会儿先去公司，再去深圳市民中心" -> extract 坂田万科
        val companyMatch = Regex("""公司在([\u4e00-\u9fa5A-Za-z0-9]{2,14})""").find(text)
        if (companyMatch != null && text.contains("先去公司")) {
            val dest = companyMatch.groupValues[1]
            return AiActionCard(
                intent = "navigation",
                entity = dest,
                summary = "已从多地址语义中提纯出优先目的地：$dest",
                etaText = "优先导航：$dest",
                recommendedRuleIds = listOf("amap", "baidumap"),
                quickActionLabel = "高德小窗导航",
                quickActionUri = "androidamap://poi?sourceApplication=HyperPortal&keywords=$dest"
            )
        }
        return AiActionCard(
            intent = "open_ai",
            entity = text.take(24),
            summary = "未配置云端 AI Key，当前已使用本地极速规则引擎完成匹配。",
            recommendedRuleIds = IntentRouter.matchLocal(payload).map { it.rule.id }.take(3)
        )
    }
}
