package llm.miband.littlewhite.hook

/**
 * 环上LLM —— AIVS 引擎配置改写规则（纯函数，无 Android/Hook 依赖，便于独立推理）
 *
 * 键名来源：.pentest 逆向产物 com/xiaomi/ai/core/AivsConfig.java 的 Asr / ContinuousDialog 常量，
 * 已在 Task 0 Step 3 用 Select-String 核验字面量。
 *
 * 为什么用倍率而不是绝对值：continuousdialog.head_timeout / pause_timeout 与 asr.minsil
 * 的单位在宿主侧未证实（ContinuousDialogHelper 以 value/32000.0f 换算成秒，疑似 16kHz/16bit
 * 单声道的采样数或字节数）。倍率语义与单位无关，天然安全。
 * 唯一语义明确的是 asr.max_audio_seconds（单位=秒，Channel 兜底 30），故用绝对值。
 */
object AsrTuningRules {

    const val MAX_AUDIO_SECONDS = "asr.max_audio_seconds"
    const val MIN_SIL = "asr.minsil"
    const val MIN_VOICE = "asr.minvoice"
    const val CD_HEAD_TIMEOUT = "continuousdialog.head_timeout"
    const val CD_PAUSE_TIMEOUT = "continuousdialog.pause_timeout"
    const val CD_MAX_SEGMENT_NUM = "continuousdialog.max_segment_num"

    /**
     * 需要强制 containsKey=true 的键。
     * Channel 里 `if (containsKey(MAX_AUDIO_SECONDS)) { ...; z13=true }` 后才 setTuningParams，
     * 键不存在时整段调参不下发 ⇒ 只 Hook getInt 不够，必须放行 containsKey。
     */
    private val FORCED_PRESENT = setOf(MAX_AUDIO_SECONDS)

    /** 静音阈值放大后的安全上限（≈20 秒 @16kHz）：防止误填倍率导致会话长期不结束 */
    private const val SILENCE_CAP = 320_000

    /** 一次采集允许的最大分段数上限：再多分段无意义且抬高回答延迟 */
    private const val SEGMENT_CAP = 20

    /** 参与改写的全部键名（供诊断日志过滤） */
    val TUNABLE_KEYS = setOf(
        MAX_AUDIO_SECONDS, MIN_SIL, MIN_VOICE,
        CD_HEAD_TIMEOUT, CD_PAUSE_TIMEOUT, CD_MAX_SEGMENT_NUM,
    )

    /**
     * 计算某键的覆盖值；返回 null 表示不改写（未知键、原值非正、或开关未启用由调用方处理）。
     *
     * @param factor 放大倍率，调用方已夹到 [1.0, 6.0]
     * @param maxAudioSeconds 录音上限秒数，调用方已夹到 [5, 120]
     */
    fun overrideInt(key: String?, original: Int, factor: Float, maxAudioSeconds: Int): Int? = when (key) {
        // 单位明确（秒）：直接给绝对值，但仍不得低于宿主原值，避免"延长"反而缩短
        MAX_AUDIO_SECONDS -> maxAudioSeconds.coerceAtLeast(original)
        // 静音判定时长：倍率放大，只增不减
        MIN_SIL, CD_HEAD_TIMEOUT, CD_PAUSE_TIMEOUT ->
            if (original > 0) scaleUp(original, factor) else null
        // 最短语音时长：放大它会要求"说够长才算说话"，与延长聆听目标相反，故不动
        MIN_VOICE -> null
        // 允许更多分段：一次提问中途停顿次数上限翻倍
        CD_MAX_SEGMENT_NUM -> if (original > 0) (original * 2).coerceAtMost(SEGMENT_CAP) else null
        else -> null
    }

    /** 该键是否需要强制视为存在（配合 Channel 的 containsKey 闸门） */
    fun shouldForcePresent(key: String?): Boolean = key in FORCED_PRESENT

    /** 放大并夹在 [original, SILENCE_CAP]：保证只放大不缩小，且有绝对安全上界 */
    private fun scaleUp(original: Int, factor: Float): Int =
        (original * factor).toInt().coerceIn(original, SILENCE_CAP)
}
