@file:Suppress("unused")

package llm.miband.littlewhite.hook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import llm.miband.littlewhite.config.ConfigStore
import llm.miband.littlewhite.log.LogCollector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 环上LLM —— WebSocket 消息拦截层
 *
 * 与具体的 Hook 点解耦：
 * - [WsMessage] 描述一条已完成解码/解密的原始 JSON 消息；
 * - [WebSocketInterceptor] 是可插拔的拦截器接口，不同 Hook 点（方案 A 底层
 *   oav.onMessage / 方案 B Instruction 层 / 方案 C APIUtils.readInstruction）
 *   各自实现该接口，统一产出 [WsMessage] 交给 [WebSocketMessageProcessor] 处理；
 * - [WebSocketMessageProcessor] 承载核心业务逻辑：识别 RecognizeResult（记录
 *   用户语音文本）与 Toast（触发 LLM 替换回答），与具体 Hook 点彻底解耦。
 */

/** 一条待处理的 WebSocket 消息（已完成解码/解密的原始 JSON 字符串） */
data class WsMessage(
    val rawJson: String,          // 原始 JSON 字符串
    val dialogId: String?,        // header.dialog_id
    val namespace: String?,       // header.namespace
    val name: String?,            // header.name
) {
    companion object {
        /** 伴生对象自持 Json 实例（默认配置，兼容未知字段） */
        private val json = Json { ignoreUnknownKeys = true }

        /** 解析原始 JSON 的 header 生成 WsMessage；解析失败返回空字段实例（不影响透传） */
        fun parse(rawJson: String): WsMessage {
            return try {
                val root = json.parseToJsonElement(rawJson).jsonObject
                val header = root["header"]?.jsonObject
                WsMessage(
                    rawJson = rawJson,
                    dialogId = header?.get("dialog_id")?.jsonPrimitive?.contentOrNull,
                    namespace = header?.get("namespace")?.jsonPrimitive?.contentOrNull,
                    name = header?.get("name")?.jsonPrimitive?.contentOrNull,
                )
            } catch (_: Throwable) {
                WsMessage(rawJson, null, null, null)
            }
        }
    }
}

/** WebSocket 拦截器接口：不同 Hook 点提供不同实现，产出 WsMessage 交由 processor 处理 */
interface WebSocketInterceptor {
    fun onMessage(ws: WsMessage)
}

/** 语音指令命中后的处理意图：切换模式 / 仅查询当前模式 */
enum class AnswerCommand(val mode: AnswerMode?) {
    /** 切到 LLM */
    SWITCH_LLM(AnswerMode.LLM),
    /** 切到小爱 */
    SWITCH_XIAOAI(AnswerMode.XIAOAI),
    /** 切到 Agent 派发（dsh-Go） */
    SWITCH_DSHGO(AnswerMode.DSH_GO),
    /** 切到伙伴（鲸娘）对话 */
    SWITCH_COMPANION(AnswerMode.COMPANION),
    /** 仅查询当前回答模式（不切换） */
    QUERY_MODE(null);
}

/**
 * 消息处理器：识别 RecognizeResult（记录识别文本）与 Toast（调用 LLM 替换），其他透传。
 *
 * 处理策略：
 * - RecognizeResult：把「dialogId -> 用户识别文本」存入内存缓存 [pendingQueries]；
 *   同时启动后台任务把识别文本交给 LLM 预取回答（预取结果经 [registerReplacementCallback]
 *   回传，供具体 Hook 实现按需注入）。消息本身始终放行（设备侧正常显示识别过程）。
 * - Toast：通常此时 [pendingQueries] 已存在对应 dialogId 的识别文本。处理器启动后台任务
 *   调用 [LlmClient.ask] 生成替换文本，完成后通过替换回调回传；Toast 原消息先放行作为兜底
 *   （具体替换注入由 Hook 实现决定，如 MiHealthHook 在进入 App 前改写 JSON 的 payload.text）。
 * - 其他消息：放行。
 */
class WebSocketMessageProcessor(private val config: ConfigStore) {

    private val tag = "WsProcessor"

    init {
        // 注入 dsh-Go 派发客户端的密钥配置（进程内幂等）
        DshGoClient.init(config)
    }

    /** 全局 Json 实例：解析失败不抛出，兼容未知字段 */
    private val json = Json { ignoreUnknownKeys = true }

    /** 识别文本缓存：dialogId -> 用户语音识别文本（最终结果） */
    private val pendingQueries = ConcurrentHashMap<String, String>()

    /** 各对话最近一次最终识别结果的时间戳：dialogId -> 毫秒，用于多段合并的时间窗判定 */
    private val pendingQueryTimes = ConcurrentHashMap<String, Long>()

    /** 指令命中缓存的对话：dialogId -> 命中的处理意图（供该对话 Toast 替换为确认/查询文案） */
    private val commandDialogIds = ConcurrentHashMap<String, AnswerCommand>()

    /** 替换回调集合：LLM 回答生成后回调 (dialogId, 替换文本) */
    private val replacementCallbacks = java.util.concurrent.CopyOnWriteArrayList<(String, String) -> Unit>()

    /** 后台单线程池：串行执行 LLM 请求，避免并发改写会话历史导致乱序 */
    private val llmExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RingOnLLM-WsProcessor").apply { isDaemon = true }
    }

    companion object {
        /* 识别文本缓存大小上限：超出后清理最旧条目，防止内存膨胀 */
        private const val MAX_PENDING_QUERIES = 100

        /** 指令命中缓存大小上限：超出后清理最旧条目，防止残留膨胀 */
        private const val MAX_COMMAND_IDS = 50

        /**
         * 多段合并时间窗（毫秒）：同一 dialogId 内，距上一段最终结果不超过该窗才允许拼接。
         * 超出则视为用户重新发起的一次提问，覆盖而非拼接，避免把两次无关提问揉成一句。
         */
        private const val MERGE_WINDOW_MS = 8_000L
        private const val TAG = "WsProcessor"

        // 消息命名空间/名称常量（与小米 AI 协议一致）
        private const val NS_SPEECH_RECOGNIZER = "SpeechRecognizer"
        private const val NAME_RECOGNIZE_RESULT = "RecognizeResult"
        private const val NS_TEMPLATE = "Template"
        private const val NAME_TOAST = "Toast"
        private const val NAME_GENERAL = "General"

        /** Agent 派发成功后的手环确认文案 */
        private const val DISPATCH_CONFIRM_TEXT = "已派发给手机 Agent，完成后会提醒你"

        /**
         * 合并同一对话的两段最终识别文本。
         *
         * 云端行为存在两种可能（取决于 asr.partial_result 与分段实现），故按语义分支处理：
         * - 新值以旧值开头 ⇒ 云端回传的是【累计全文】，直接取新值（否则会重复拼接）；
         * - 旧值以新值开头 / 旧值以新值结尾 ⇒ 乱序或重复分片，保留旧值（幂等）；
         * - 其余 ⇒ 视为【独立分段】，按顺序拼接。
         * 双 Hook 点（方案 A + 方案 C）命中同一条消息时结果不变，天然幂等。
         */
        fun mergeQuery(old: String?, fresh: String): String {
            if (old.isNullOrBlank()) return fresh
            val a = old.trim()
            val b = fresh.trim()
            if (a.isEmpty()) return b
            return when {
                a == b -> a
                b.startsWith(a) -> b
                a.startsWith(b) -> a
                a.endsWith(b) -> a
                else -> a + b
            }
        }
    }

    // ==================== 替换回调 ====================

    /**
     * 注册替换回调：LLM 为 Toast 生成替换文本后触发 (dialogId, newText)。
     * 由具体 Hook 实现决定如何注入（如改写 oav.onMessage 的 str 参数）。
     */
    fun registerReplacementCallback(cb: (dialogId: String, newText: String) -> Unit) {
        replacementCallbacks.add(cb)
    }

    /**
     * 注销替换回调：供一次性回调（阻塞等待 LLM 结果的场景）用完即删，避免泄漏。
     */
    fun unregisterReplacementCallback(cb: (dialogId: String, newText: String) -> Unit) {
        replacementCallbacks.remove(cb)
    }

    // ==================== 核心处理 ====================

    /**
     * 处理一条 WebSocket 消息。
     *
     * @return true 表示应放行（透传/替换后放行），false 表示应丢弃
     */
    fun process(msg: WsMessage): Boolean {
        // 解析失败等容错场景一律放行，绝不影响宿主消息流转
        val root = parseRoot(msg.rawJson) ?: return true

        return try {
            when {
                // —— 语音识别结果：记录用户语音文本 ——
                msg.namespace == NS_SPEECH_RECOGNIZER && msg.name == NAME_RECOGNIZE_RESULT -> {
                    handleRecognizeResult(msg, root)
                    true // 放行原消息，设备侧正常显示识别过程
                }
                // —— 小爱回答 Toast：触发 LLM 替换 ——
                msg.namespace == NS_TEMPLATE && msg.name == NAME_TOAST -> {
                    handleToast(msg, root)
                    true // 始终放行（先放行原始 Toast，LLM 结果经回调注入）
                }
                // —— Template.General（米家/设备类文本）：仅在开关开启时触发替换，默认放行 ——
                msg.namespace == NS_TEMPLATE && msg.name == NAME_GENERAL -> {
                    if (config.getInterceptGeneral()) {
                        handleToast(msg, root)
                    } else {
                        LogCollector.i(tag, "未开启拦截 General，General 透传 dialogId=${msg.dialogId}")
                    }
                    true
                }
                // —— 其他消息：透传 ——
                else -> true
            }
        } catch (t: Throwable) {
            // 任何解析/处理异常都不外抛，保证不干扰宿主消息流转
            LogCollector.w(tag, "处理消息异常，放行原消息: ${t.message}")
            true
        }
    }

    /** 读取某 dialogId 的识别文本（供 Hook 实现同步获取用户问题） */
    fun getPendingQuery(dialogId: String?): String? =
        dialogId?.let { pendingQueries[it] }

    /** 消费某 dialogId 的指令命中标记（用于该对话 Toast 替换为确认/查询文案）。
     * 使用 remove 语义：方案 A 与方案 C 双命中同一条 Toast 时只消费一次。
     */
    fun consumeCommand(dialogId: String?): AnswerCommand? =
        dialogId?.let { commandDialogIds.remove(it) }

    // ==================== 内部实现 ====================

    /** 解析 JSON 根对象；失败返回 null（上层据此放行） */
    private fun parseRoot(rawJson: String): JsonObject? = try {
        json.parseToJsonElement(rawJson).jsonObject
    } catch (t: Throwable) {
        LogCollector.w(tag, "解析 WebSocket 消息失败，放行原消息: ${t.message}")
        null
    }

    /** 安全取对象：非 JsonObject 时返回 null（避免 jsonObject 强转抛异常） */
    private fun asJsonObject(element: JsonElement?): JsonObject? =
        if (element is JsonObject) element else null

    /** 安全取字符串字段：非 JsonPrimitive 时返回 null */
    private fun asText(element: JsonElement?): String? =
        if (element is JsonPrimitive) element.contentOrNull else null

    /** 处理 RecognizeResult：先做指令匹配，未命中再读取识别文本写入缓存 */
    private fun handleRecognizeResult(msg: WsMessage, root: JsonObject) {
        val dialogId = msg.dialogId ?: return
        val payload = asJsonObject(root["payload"]) ?: return
        // 仅记录最终识别结果（is_final==true），中间结果跳过
        val isFinal = asText(payload["is_final"])?.toBooleanStrictOrNull() ?: false
        if (!isFinal) return

        val text = extractResultsText(root) ?: return
        if (text.isBlank()) return

        // —— 指令匹配分支：命中"切换到小爱/LLM"执行切换；命中查询词则仅记标记（不切换）。
        //    命中后不写入识别文本 ——
        val cmd = matchCommand(text)
        if (cmd != null) {
            // 仅切换类指令才改变模式；查询类只记录意图
            cmd.mode?.let { ModeState.switchTo(it) }
            commandDialogIds[dialogId] = cmd
            trimCommandIds()
            LogCollector.i(tag, "指令命中 dialogId=$dialogId text=${text.take(60)} → ${cmd}")
            return
        }

        // 多段合并：一次采集内用户停顿后继续说，云端会就同一 dialogId 多次下达 is_final。
        // 旧实现直接覆盖会丢掉前段（只回答尾句），此处按语义判断累计/重复/分段并拼接。
        val now = System.currentTimeMillis()
        val prev = pendingQueries[dialogId]
        val prevAt = pendingQueryTimes[dialogId]
        val merged = if (config.getAsrMergeSegments() && prevAt != null && now - prevAt <= MERGE_WINDOW_MS) {
            mergeQuery(prev, text)
        } else {
            text
        }
        pendingQueries[dialogId] = merged
        pendingQueryTimes[dialogId] = now
        if (merged != text) {
            LogCollector.i(tag, "合并多段识别 dialogId=$dialogId → ${merged.take(80)}")
        }
        LogCollector.i(tag, "记录识别文本 dialogId=$dialogId text=${merged.take(60)}")
        trimPendingQueries()
    }

    /**
     * 包含式指令匹配：识别文本包含词库中任一指令词即命中（忽略大小写）。
     * 优先级：切到小爱 > 切到 LLM > 查询当前模式；均未命中返回 null。
     */
    private fun matchCommand(text: String): AnswerCommand? {
        val lower = text.lowercase()
        if (config.getCmdToXiaoai().any { lower.contains(it.lowercase()) }) {
            return AnswerCommand.SWITCH_XIAOAI
        }
        if (config.getCmdToCompanion().any { lower.contains(it.lowercase()) }) {
            return AnswerCommand.SWITCH_COMPANION
        }
        if (config.getCmdToDshgo().any { lower.contains(it.lowercase()) }) {
            return AnswerCommand.SWITCH_DSHGO
        }
        if (config.getCmdToLlm().any { lower.contains(it.lowercase()) }) {
            return AnswerCommand.SWITCH_LLM
        }
        if (config.getCmdQueryMode().any { lower.contains(it.lowercase()) }) {
            return AnswerCommand.QUERY_MODE
        }
        return null
    }

    /** 指令命中缓存裁剪：超过上限时移除最旧条目 */
    private fun trimCommandIds() {
        if (commandDialogIds.size <= MAX_COMMAND_IDS) return
        val it = commandDialogIds.entries.iterator()
        var removed = 0
        while (it.hasNext() && commandDialogIds.size - removed > MAX_COMMAND_IDS) {
            it.next()
            it.remove()
            removed++
        }
    }

    /**
     * 从 payload.results[0] 提取识别文本：
     * 优先 origin_text，其次 getText，再兜底 text。
     */
    private fun extractResultsText(root: JsonObject): String? {
        val payload = asJsonObject(root["payload"]) ?: return null
        val results = payload["results"] as? JsonArray ?: return null
        val first = results.firstOrNull()?.let { asJsonObject(it) } ?: return null
        for (key in listOf("origin_text", "getText", "text")) {
            val v = asText(first[key])
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    /** 处理 Toast：启动后台 LLM 任务，结果经替换回调回传 */
    private fun handleToast(msg: WsMessage, root: JsonObject) {
        val dialogId = msg.dialogId ?: return
        // 未启用 / 未配置 Key / 无对应识别文本 —— 无需替换，直接放行
        if (!config.isEnabled()) {
            LogCollector.i(tag, "模块未启用，Toast 透传 dialogId=$dialogId")
            return
        }
        // 用手端小爱回答时无需自配 API Key；仅 DeepSeek 模式要求 Key
        if (!config.getUsePhoneXiaoai() && config.getApiKey().isBlank()) {
            LogCollector.w(tag, "API Key 为空，Toast 透传 dialogId=$dialogId")
            return
        }
        val queryText = pendingQueries[dialogId]
        if (queryText.isNullOrBlank()) {
            LogCollector.w(tag, "无对应识别文本，Toast 透传 dialogId=$dialogId")
            return
        }

        // 后台单线程执行 LLM 请求（LlmClient.ask 为同步网络调用，勿在主线程执行）
        llmExecutor.execute {
            try {
                LogCollector.i(tag, "调用回答来源 dialogId=$dialogId query=${queryText.take(60)}")
                // 回答来源：伙伴(鲸娘) / Agent 派发(dsh-Go) / 手端小爱(miclaw/fast) / 自配 LLM(DeepSeek)
                val answer = when {
                    // 伙伴模式：与鲸娘对话（ack 模式，回复回传手环）
                    ModeState.resolveMode() == AnswerMode.COMPANION && config.getCompanionEnabled() -> {
                        val reply = DshGoClient.askCompanion(queryText, 20000)
                        when {
                            // 鲸娘回复：OK|<清洗后文本>；部分：WAIT|<部分>
                            reply != null && (reply.startsWith("OK|") || reply.startsWith("WAIT|")) -> {
                                val text = reply.removePrefix("OK|").removePrefix("WAIT|")
                                if (reply.startsWith("WAIT|")) "$text…" else text
                            }
                            // 未找到伙伴会话：提示先在 dsh-Go 伙伴小屋开一个对话
                            reply == "ERR|NO_COMPANION_SESSION" -> {
                                LogCollector.w(tag, "未找到伙伴会话，请在 dsh-Go 伙伴小屋先开一个对话")
                                "先在 dsh-Go 伙伴小屋开一个对话，再对我说"
                            }
                            // 其它失败（引擎未运行等）：有 Key 回退 LLM，否则放行原始
                            config.getApiKey().isNotBlank() -> {
                                LogCollector.w(tag, "伙伴对话失败，回退 LLM: ${reply ?: "链路不通"}")
                                LlmClient.ask(dialogId, queryText)
                            }
                            else -> {
                                LogCollector.w(tag, "伙伴对话失败且无 API Key，保留原始 Toast: ${reply ?: "链路不通"}")
                                null
                            }
                        }
                    }
                    // Agent 派发模式：派给 dsh-Go 手机 Agent（ack 模式，秒级确认）
                    ModeState.resolveMode() == AnswerMode.DSH_GO && config.getDshgoEnabled() -> {
                        val reply = DshGoClient.ask(queryText, 5000)
                        if (reply != null && reply.startsWith("OK|")) {
                            LogCollector.i(tag, "已派发给 dsh-Go Agent (${reply.substring(3).take(8)})")
                            DISPATCH_CONFIRM_TEXT
                        } else if (config.getApiKey().isNotBlank()) {
                            LogCollector.w(tag, "Agent 派发失败，回退 LLM: ${reply ?: "链路不通"}")
                            LlmClient.ask(dialogId, queryText)
                        } else {
                            LogCollector.w(tag, "Agent 派发失败且无 API Key，保留原始 Toast: ${reply ?: "链路不通"}")
                            null
                        }
                    }
                    config.getUsePhoneXiaoai() -> {
                        val timeout = config.getTimeoutMs().toInt().coerceIn(3_000, 20_000)
                        val engine = config.getXiaoaiEngine()
                        var a = XiaoaiAgentClient.ask(queryText, engine, timeout)
                        // miclaw 失败自动回退 fast（fast 仍失败则 a=null，放行原始 Toast）
                        if (a == null && engine != "fast") {
                            LogCollector.i(tag, "miclaw 无回答，回退 fast dialogId=$dialogId")
                            a = XiaoaiAgentClient.ask(queryText, "fast", timeout)
                        }
                        a
                    }
                    else -> LlmClient.ask(dialogId, queryText)
                }
                if (!answer.isNullOrBlank()) {
                    for (cb in replacementCallbacks) {
                        try {
                            cb(dialogId, answer)
                        } catch (t: Throwable) {
                            LogCollector.e(tag, "替换回调执行失败", t)
                        }
                    }
                } else {
                    LogCollector.w(tag, "LLM 未返回回答，保留原始 Toast dialogId=$dialogId")
                }
            } catch (t: Throwable) {
                LogCollector.e(tag, "LLM 调用异常，保留原始 Toast", t)
            }
        }
    }

    /** 缓存裁剪：超过上限时移除最旧条目（ConcurrentHashMap 无序，取任意条目删除到上限内） */
    private fun trimPendingQueries() {
        if (pendingQueries.size <= MAX_PENDING_QUERIES) return
        val it = pendingQueries.entries.iterator()
        var removed = 0
        while (it.hasNext() && pendingQueries.size - removed > MAX_PENDING_QUERIES) {
            val (k, _) = it.next()
            it.remove()
            pendingQueryTimes.remove(k)
            removed++
        }
        LogCollector.w(tag, "识别文本缓存超过上限，已裁剪 $removed 条")
    }
}
