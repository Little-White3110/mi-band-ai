package llm.miband.littlewhite.hook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 环上LLM —— 抓手 2：放大云端下行的"聆听窗口"指令
 *
 * ExpectSpeech / ExtendSpeech 是 AIVS 的【下行 InstructionPayload】，携带
 * timeout_in_ms / vad_idle_in_ms，语义即"请准备聆听多久、静音多久算说完"。
 * 它们与 Toast 走同一条入站路径，故可直接复用既有的
 * "改写字符串参数 + chain.proceed(newArgs)" 注入手法（见 MiHealthHook.onMessageIntercepted）。
 *
 * 保守约束（重要）：
 * - 只放大【已存在】的数值字段，绝不新增字段——新增字段会改变宿主解析结果，风险不可控；
 * - 只放大不缩小，且夹在 60 秒内，避免异常值让会话悬挂；
 * - 任何解析异常返回 null，调用方原样放行。
 *
 * 有效性前提：Task 3 的诊断日志必须实际看到这些字段（注意 vad_idle_in_ms 在
 * voiceassist 侧无消费者，可能改了也无效——以真机结果为准）。
 */
object AsrDirectiveRewriter {

    private const val NS_SPEECH = "SpeechRecognizer"

    /** 可安全放大的下行指令：二者语义都是"延长聆听"，不含 StopCapture（抑制停止风险不对称） */
    private val REWRITE_NAMES = setOf("ExpectSpeech", "ExtendSpeech")

    /** 时长字段（单位毫秒，语义明确，可直接用绝对值上限约束） */
    private val TIME_FIELDS = setOf("timeout_in_ms", "vad_idle_in_ms")

    /** 放大后的绝对上限：60 秒 */
    private const val CAP_MS = 60_000

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 尝试放大聆听指令中的时长字段。
     * @return 改写后的 JSON 字符串；无需改写或解析失败返回 null
     */
    fun rewrite(rawJson: String, factor: Float): String? = try {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val header = root["header"] as? JsonObject ?: return null
        if (header.str("namespace") != NS_SPEECH) return null
        if (header.str("name") !in REWRITE_NAMES) return null
        val payload = root["payload"] as? JsonObject ?: return null

        var changed = false
        val newPayload = payload.entries.associate { (k, v) ->
            val prim = v as? JsonPrimitive
            val orig = prim?.takeIf { !it.isString }?.contentOrNull?.toIntOrNull()
            if (k in TIME_FIELDS && orig != null && orig > 0) {
                val scaled = (orig * factor.coerceIn(1.0f, 6.0f)).toInt().coerceIn(orig, CAP_MS)
                if (scaled != orig) {
                    changed = true
                    k to JsonPrimitive(scaled)
                } else {
                    k to v
                }
            } else {
                k to v
            }
        }
        if (!changed) return null
        JsonObject(root.toMutableMap().apply { this["payload"] = JsonObject(newPayload) }).toString()
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
