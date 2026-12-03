package llm.miband.littlewhite.hook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import llm.miband.littlewhite.log.LogCollector
import java.util.concurrent.ConcurrentHashMap

/**
 * 环上LLM —— 语音链路诊断（只观测，绝不改写任何数据）
 *
 * 存在理由：本模块此前对语音会话是纯被动观察者，"谁提前掐断录音"在仓库内没有证据
 * （.pentest 只有 voiceassist 产物、无 com.mi.health、无抓包留存）。此文件把一次真实
 * 会话的全部 AIVS 消息压成紧凑的 ASR-DIAG 行落盘，用于判定端点归属层：
 * - 看到 ExpectSpeech/StopCapture ⇒ 云端下行主导（抓手 2 有意义）；
 * - 同一 dialog_id 出现多条 is_final=true ⇒ 多段采集（抓手 4 有意义）；
 * - 宿主存在 AivsConfig ⇒ 客户端本地 VAD 可调（抓手 1 有意义）。
 */
object AsrDiagnostics {

    private const val TAG = "AsrDiag"

    /** 宿主内嵌 AIVS SDK 的类名（非混淆，来自 .pentest 逆向产物） */
    const val CLASS_AIVS_CONFIG = "com.xiaomi.ai.core.AivsConfig"
    const val CLASS_CHANNEL = "com.xiaomi.ai.core.Channel"
    const val CLASS_CONTINUOUS_DIALOG = "com.xiaomi.ai.android.helper.ContinuousDialogHelper"
    const val CLASS_API_UTILS = "com.xiaomi.ai.api.common.APIUtils"

    /** 只关心这些子串命中的 payload 字段，避免整包 JSON 刷爆日志 */
    private val WATCHED = listOf(
        "time", "_ms", "final", "vad", "stop", "segment", "seconds", "timeout", "duration", "offset",
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** 会话首条消息时间戳：dialogId -> 毫秒，用于输出相对时长，判断静音间隔 */
    private val sessionStartMs = ConcurrentHashMap<String, Long>()

    /** 探测宿主 AIVS 类是否存在，结果一次性输出（幂等） */
    @Volatile
    private var probed = false

    /** 探测并记录宿主 AIVS SDK 可用性；返回是否存在 AivsConfig（抓手 1 的前提） */
    fun probeClassLoader(classLoader: ClassLoader): Boolean {
        if (probed) return classExists(classLoader, CLASS_AIVS_CONFIG)
        probed = true
        val report = listOf(
            CLASS_AIVS_CONFIG, CLASS_CHANNEL, CLASS_CONTINUOUS_DIALOG, CLASS_API_UTILS,
        ).joinToString("; ") { "${it.substringAfterLast('.')}=${classExists(classLoader, it)}" }
        LogCollector.i(TAG, "ASR-DIAG probe $report")
        return classExists(classLoader, CLASS_AIVS_CONFIG)
    }

    private fun classExists(classLoader: ClassLoader, name: String): Boolean = try {
        classLoader.loadClass(name); true
    } catch (_: Throwable) {
        false
    }

    /**
     * 记录一条消息（dir 取 "in"/"out"）。
     * 解析失败静默返回，绝不影响调用方的消息放行逻辑。
     */
    fun logMessage(dir: String, rawJson: String) {
        val line = summarize(dir, rawJson) ?: return
        LogCollector.i(TAG, line)
    }

    /** 生成一行紧凑诊断文本；非 AIVS 消息（无 header.namespace）返回 null */
    fun summarize(dir: String, rawJson: String): String? = try {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val header = root["header"] as? JsonObject ?: return null
        val ns = header["namespace"]?.jsonPrimitive?.contentOrNull ?: return null
        val name = header["name"]?.jsonPrimitive?.contentOrNull ?: "?"
        val dialog = header["dialog_id"]?.jsonPrimitive?.contentOrNull ?: "-"
        val payload = root["payload"] as? JsonObject

        val watched = payload?.entries
            ?.filter { e -> WATCHED.any { w -> e.key.contains(w, ignoreCase = true) } }
            ?.joinToString(",") { e -> "${e.key}=${e.value.jsonPrimitiveOrNull()}" }
            ?.takeIf { it.isNotEmpty() }

        val keys = payload?.keys?.sorted()?.joinToString(",")?.takeIf { it.isNotEmpty() }
            ?: "no-payload"

        val base = sessionStartMs.computeIfAbsent("$dir:$dialog") { System.currentTimeMillis() }
        val rel = System.currentTimeMillis() - base

        "ASR-DIAG $dir $ns/$name dlg=$dialog t=+${rel}ms $keys" +
            (watched?.let { " |$it" } ?: "")
    } catch (_: Throwable) {
        null
    }

    /** 安全取原始值：仅 JsonPrimitive 且非字符串时给字面量，字符串截断到 40 字 */
    private fun JsonPrimitive.text(): String = contentOrNull?.take(40) ?: "?"

    private fun Any?.jsonPrimitiveOrNull(): String =
        (this as? JsonPrimitive)?.let { it.text() } ?: "?"
}
