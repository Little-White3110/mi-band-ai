package llm.miband.littlewhite.hook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 环上LLM —— 抓手 3：放大上行 Recognize 事件里的 ASR 端点调参
 *
 * 宿主用 APIUtils.toJsonString(Event) 把 SpeechRecognizer.Recognize 序列化为待发字符串，
 * 其 payload.asr 即 AsrConfig（含 tuning_params.max_audio_seconds、enable_dynamic_vad、
 * dynamic_vad_unidentified_time）。云端据此决定何时判 is_final，故放大这些值可让
 * 云端 ASR 对停顿更宽容。
 *
 * 与抓手 1 的关系：抓手 1 从源头改配置（Channel 用它组装 AsrConfig），
 * 抓手 3 在序列化产物上兜底改写。二者命中同一目标，抓手 1 生效时本抓手通常空转
 * （字段已被放大，scaleUp 幂等），保留是为了覆盖"宿主不走 AivsConfig 但仍发这些字段"的情形。
 *
 * 约束同抓手 2：只放大已存在的数值字段、只增不减、异常返回 null。
 */
object AsrUpstreamRewriter {

    private const val NS_SPEECH = "SpeechRecognizer"

    /** 携带 asr 调参的上行事件名 */
    private val REWRITE_NAMES = setOf("Recognize", "DuplexRecognizeStarted")

    /**
     * 放大的数值字段（键名足够独特，深度遍历误命中风险可忽略）：
     * - max_audio_seconds：单次录音上限（秒）
     * - dynamic_vad_unidentified_time：动态 VAD 的"未判定"容忍时长
     */
    private val INFLATE_FIELDS = setOf("max_audio_seconds", "dynamic_vad_unidentified_time")

    /** 各字段绝对上限，防止倍率误填导致会话不结束 */
    private val CAPS = mapOf("max_audio_seconds" to 120, "dynamic_vad_unidentified_time" to 60_000)

    private val json = Json { ignoreUnknownKeys = true }

    /** @return 改写后的 JSON；无需改写或解析失败返回 null */
    fun rewrite(rawJson: String, factor: Float, maxAudioSeconds: Int): String? = try {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val header = root["header"] as? JsonObject ?: return null
        if (header.str("namespace") != NS_SPEECH) return null
        if (header.str("name") !in REWRITE_NAMES) return null
        val payload = root["payload"] as? JsonObject ?: return null

        val f = factor.coerceIn(1.0f, 6.0f)
        var changed = false
        val newPayload = inflate(payload, f, maxAudioSeconds) { changed = true }
        if (!changed) return null
        JsonObject(root.toMutableMap().apply { this["payload"] = newPayload }).toString()
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * 递归放大目标数值字段。
     * onHit 回调用于向上层报告"确实发生过改写"，避免无变化时白白重建 JSON。
     */
    private fun inflate(
        el: JsonElement,
        factor: Float,
        maxAudioSeconds: Int,
        onHit: () -> Unit,
    ): JsonElement = when (el) {
        is JsonObject -> JsonObject(
            el.entries.associate { (k, v) ->
                if (k in INFLATE_FIELDS && v is JsonPrimitive && !v.isString) {
                    val orig = v.contentOrNull?.toIntOrNull()
                    val scaled = if (k == "max_audio_seconds") {
                        maxAudioSeconds.coerceIn(orig ?: maxAudioSeconds, CAPS.getValue(k))
                    } else if (orig != null && orig > 0) {
                        (orig * factor).toInt().coerceIn(orig, CAPS.getValue(k))
                    } else {
                        null
                    }
                    if (scaled != null && orig != null && scaled != orig) {
                        onHit()
                        k to JsonPrimitive(scaled)
                    } else {
                        k to v
                    }
                } else {
                    k to inflate(v, factor, maxAudioSeconds, onHit)
                }
            }
        )
        is JsonArray -> JsonArray(el.map { inflate(it, factor, maxAudioSeconds, onHit) })
        else -> el
    }
}
