package llm.miband.littlewhite.config

/**
 * 环上LLM 全部配置项的键名与默认值定义（单一来源）。
 *
 * 键名与默认值同时被 Hook 进程（XposedModule 只读侧）和
 * 模块 App 进程（XposedService 读写侧）引用，两处必须保持一致。
 */
object ConfigKeys {

    // ---------- 键名 ----------
    const val KEY_ENABLED = "enabled"
    const val KEY_API_TYPE = "api_type"
    const val KEY_BASE_URL = "base_url"
    const val KEY_API_KEY = "api_key"
    const val KEY_MODEL = "model"
    const val KEY_TEMPERATURE = "temperature"
    const val KEY_TOP_P = "top_p"
    const val KEY_TOP_K = "top_k"
    const val KEY_THINKING_MODE = "thinking_mode"
    const val KEY_SYSTEM_PROMPT = "system_prompt"
    const val KEY_CONTEXT_MODE = "context_mode"
    const val KEY_CONTEXT_WINDOW_MS = "context_window_ms"
    const val KEY_CONTEXT_LENGTH = "context_length"
    const val KEY_TIMEOUT_MS = "timeout_ms"
    const val KEY_MAX_TOKENS = "max_tokens"
    const val KEY_APPEND_API_PATH = "append_api_path"

    /** 思考模式专用的最大生成 Token 数（独立于普通模式的 max_tokens） */
    const val KEY_THINKING_MAX_TOKENS = "thinking_max_tokens"

    /** 思考模式专用的请求超时（毫秒），独立于普通模式的 timeout_ms */
    const val KEY_THINKING_TIMEOUT_MS = "thinking_timeout_ms"

    /** 主题模式：与 Miuix ColorSchemeMode 枚举名对应，String 存储避免依赖 ui 包 */
    const val KEY_THEME_MODE = "theme_mode"

    /** Monet 动态取色种子色（ARGB Int，0 = 跟随系统壁纸） */
    const val KEY_KEY_COLOR = "key_color"

    /** 调色板风格（对应 Miuix ThemePaletteStyle 枚举名） */
    const val KEY_PALETTE_STYLE = "palette_style"

    /** 动态取色规范（Spec2021 / Spec2025，对应 Miuix ThemeColorSpec） */
    const val KEY_COLOR_SPEC = "color_spec"

    /** Monet 动态取色总开关（KSU 风格：TabRow 选 System/Light/Dark，Monet 开关偏移 +3） */
    const val KEY_MIUIX_MONET = "miuix_monet"

    // ---------- 视觉效果键（移植 KernelSU ColorPalette） ----------
    const val KEY_ENABLE_BLUR = "enable_blur"
    const val KEY_FLOATING_BOTTOM_BAR = "enable_floating_bottom_bar"
    const val KEY_FLOATING_BOTTOM_BAR_BLUR = "enable_floating_bottom_bar_blur"
    const val KEY_ENABLE_NAVIGATION_BADGE = "enable_navigation_badge"
    const val KEY_ENABLE_PREDICTIVE_BACK = "enable_predictive_back"
    const val KEY_PAGE_SCALE = "page_scale"

    // ---------- 回答模式键 ----------

    /** 回答模式取值：LLM 接管 */
    const val VALUE_MODE_LLM = "llm"

    /** 回答模式取值：小爱接管 */
    const val VALUE_MODE_XIAOAI = "xiaoai"

    /** 回答模式取值：派发给 dsh-Go 手机 Agent */
    const val VALUE_MODE_DSHGO = "dshgo"

    /** 回答模式取值：与 dsh-Go 伙伴（鲸娘）对话 */
    const val VALUE_MODE_COMPANION = "companion"

    const val KEY_DEFAULT_MODE = "default_mode"
    const val KEY_XIAOAI_MODE_MS = "xiaoai_mode_ms"
    const val KEY_LLM_MODE_MS = "llm_mode_ms"
    const val KEY_CMD_TO_LLM = "cmd_to_llm"
    const val KEY_CMD_TO_XIAOAI = "cmd_to_xiaoai"
    const val KEY_CMD_QUERY_MODE = "cmd_query_mode"
    /** 是否拦截 Template.General（米家/设备类文本），默认关闭 */
    const val KEY_INTERCEPT_GENERAL = "intercept_general"

    /** 是否把手环提问交给手机端超级小爱（osbot）处理；开启后不再使用自配 API */
    const val KEY_USE_PHONE_XIAOAI = "use_phone_xiaoai"

    /** 手端小爱回答引擎："miclaw"(osbot大模型) / "fast"(手机端传统云端) */
    const val KEY_XIAOAI_ENGINE = "xiaoai_engine"

    // ---------- 语音识别键 ----------

    /** 同 dialog_id 多段识别文本合并开关 */
    const val KEY_ASR_MERGE_SEGMENTS = "asr_merge_segments"

    /** 语音链路诊断日志开关：记录会话内全部 AIVS 消息名与时长字段，用于定位端点判定归属 */
    const val KEY_ASR_DIAG = "asr_diag"

    // ---------- dsh-Go Agent 派发 ----------
    /** dsh-Go 派发总开关（默认关闭） */
    const val KEY_DSHGO_ENABLED = "dshgo_enabled"

    /** dsh-Go 桥配对密钥（与 dsh-Go 侧 hook 内置常量一致，防本机其它进程误派发） */
    const val KEY_DSHGO_SECRET = "dshgo_secret"

    /** 切到 Agent 派发后的持续时长（毫秒），0 = 永久 */
    const val KEY_DSHGO_MODE_MS = "dshgo_mode_ms"

    /** 派发指令词库（换行分隔）：命中后把手环提问派发给 dsh-Go 手机 Agent */
    const val KEY_CMD_TO_DSHGO = "cmd_to_dshgo"

    // ---------- dsh-Go 伙伴小屋（鲸娘语音接入） ----------
    /** 伙伴模式总开关（默认关闭） */
    const val KEY_COMPANION_ENABLED = "companion_enabled"

    /** 切到伙伴模式后的持续时长（毫秒），0 = 永久 */
    const val KEY_COMPANION_MODE_MS = "companion_mode_ms"

    /** 对话后向主机记录 visit 事件（心情/亲近度联动，best-effort） */
    const val KEY_COMPANION_VISIT_EVENT = "companion_visit_event"

    /** 手环显示的鲸娘回复最大字数 */
    const val KEY_COMPANION_MAX_CHARS = "companion_max_chars"

    /** 接入伙伴的指令词库（换行分隔） */
    const val KEY_CMD_TO_COMPANION = "cmd_to_companion"

    // ---------- 默认值 ----------
    const val DEFAULT_ENABLED = true

    /** API 类型："openai"（OpenAI 兼容，默认）/"anthropic" */
    const val DEFAULT_API_TYPE = "openai"

    /** 默认 DeepSeek 请求地址，调用时自动补全 /v1/chat/completions */
    const val DEFAULT_BASE_URL = "https://api.deepseek.com"

    /**
     * 是否在 Base URL 后自动拼接 API 路径：
     * true  -> 补全 /v1/chat/completions（OpenAI）或 /v1/messages（Anthropic）；
     * false -> 将 Base URL 视为完整请求地址，直接使用。
     */
    const val DEFAULT_APPEND_API_PATH = true

    /** API Key 明文默认空；存储时加密，读取时解密 */
    const val DEFAULT_API_KEY = ""

    const val DEFAULT_MODEL = "deepseek-v4-flash"

    // 温度 / top_p / top_k 采用「空字符串 = 未设置」约定：
    // 留空时不传该参数给 API，使用 API 自身默认值。
    // 存储统一用 String（如 "0.7"），读取时解析为 Float/Int，空则视为 null。
    const val DEFAULT_TEMPERATURE = "" // 空 = 使用 API 默认温度
    const val DEFAULT_TOP_P = ""       // 空 = 使用 API 默认 top_p
    const val DEFAULT_TOP_K = ""       // 空 = 使用 API 默认 top_k

    /** 思考模式开关（DeepSeek V4 通过请求体 thinking.type 控制；旧模型名已弃用） */
    const val DEFAULT_THINKING_MODE = false

    /** 思考强度键名与默认值（high / max，仅思考模式下生效） */
    const val KEY_REASONING_EFFORT = "reasoning_effort"
    const val DEFAULT_REASONING_EFFORT = "high"

    /** 默认系统提示词：面向手环语音场景的简洁回答约束 */
    const val DEFAULT_SYSTEM_PROMPT =
        "你是一个语音助手，通过小米手环回答用户问题。\n" +
        "由于用户是语音输入，可能会有些许错别字。\n" +
        "回答要简洁，尽量控制在80字以内，不要使用markdown格式。"

    /** 会话模式："single"（连续调用携带上下文，默认）/"independent"（独立会话无上下文） */
    const val DEFAULT_CONTEXT_MODE = "single"

    /** 会话窗口时长（毫秒）：窗口内连续 Toast 视为同一会话 */
    const val DEFAULT_CONTEXT_WINDOW_MS = 60000

    /** 单次请求携带的最大上下文消息条数 */
    const val DEFAULT_CONTEXT_LENGTH = 10

    /** LLM 请求超时（毫秒） */
    const val DEFAULT_TIMEOUT_MS = 8000

    /** 最大生成 Token 数 */
    const val DEFAULT_MAX_TOKENS = 200

    /**
     * 思考模式默认最大生成 Token 数。
     * 推理（reasoning）token 同样计入 max_tokens 总额，普通模式的 200 会被思考过程耗尽，
     * 导致正式答案来不及生成即被截断，故思考模式默认给足预算。
     */
    const val DEFAULT_THINKING_MAX_TOKENS = 2048

    /**
     * 思考模式默认请求超时（毫秒）。思考模式生成更慢，需给足时间；
     * 实际等待窗口由 MiHealthHook 再 clamp 到 MAX_WAIT_MS（15s），避免拖垮 WebSocket 读取线程。
     */
    const val DEFAULT_THINKING_TIMEOUT_MS = 14000

    /** 默认主题模式：system（跟随系统深浅色，无动态取色） */
    const val DEFAULT_THEME_MODE = "system"

    /** 默认种子色：0 表示跟随系统壁纸 */
    const val DEFAULT_KEY_COLOR = 0L

    /** 默认调色板风格 */
    const val DEFAULT_PALETTE_STYLE = "TonalSpot"

    /** 默认动态取色规范 */
    const val DEFAULT_COLOR_SPEC = "Spec2021"

    /** Monet 动态取色总开关默认关闭 */
    const val DEFAULT_MIUIX_MONET = false

    // ---------- 回答模式默认值 ----------
    /** 默认回答模式："llm"（LLM 接管）/"xiaoai"（小爱接管） */
    const val DEFAULT_DEFAULT_MODE = "llm"

    /** 切到小爱后的持续时长（毫秒）：10 分钟 */
    const val DEFAULT_XIAOAI_MODE_MS = 600_000L

    /** 切到 LLM 后的持续时长（毫秒）：0 = 永久（LLM 为默认模式，切回即长期） */
    const val DEFAULT_LLM_MODE_MS = 0L

    /** 切到 LLM 的默认指令词库（换行分隔） */
    const val DEFAULT_CMD_TO_LLM =
        "关闭小爱\n" +
        "切换到LLM\n" +
        "切到LLM\n" +
        "开启AI\n" +
        "换AI回答\n" +
        "用AI回答\n" +
        "开启大模型"

    /** 切到小爱的默认指令词库（换行分隔） */
    const val DEFAULT_CMD_TO_XIAOAI =
        "开启小爱\n" +
        "切换到小爱\n" +
        "切到小爱\n" +
        "关闭AI\n" +
        "换回小爱\n" +
        "用小爱回答\n" +
        "关闭大模型"

    /** 查询当前回答模式的默认提示词（换行分隔） */
    const val DEFAULT_CMD_QUERY_MODE =
        "你是谁\n" +
        "你是什么模式\n" +
        "现在什么模式\n" +
        "你是ai吗\n" +
        "你是AI吗\n" +
        "你是小爱吗\n" +
        "现在谁在回答"

    /** 是否拦截 Template.General（米家/设备类文本）：默认不拦截，保证米家真实执行不受影响 */
    const val DEFAULT_INTERCEPT_GENERAL = false

    /** 用手端小爱回答：默认关闭（保持现有 DeepSeek 行为，用户显式开启才走小爱） */
    const val DEFAULT_USE_PHONE_XIAOAI = false

    /** 手端小爱默认引擎：miclaw（osbot 大模型） */
    const val DEFAULT_XIAOAI_ENGINE = "miclaw"

    // ---------- 语音识别默认值 ----------
    /** 多段合并默认开启：修复同 dialog_id 覆盖丢句缺陷 */
    const val DEFAULT_ASR_MERGE_SEGMENTS = true

    /** 诊断日志默认关闭：仅在排查期开启，避免长期写盘 */
    const val DEFAULT_ASR_DIAG = false

    /** dsh-Go 派发总开关默认关闭（保持现有行为，用户显式开启） */
    const val DEFAULT_DSHGO_ENABLED = false

    /** dsh-Go 桥配对密钥默认值：模块 App 侧与 dsh-Go 侧 hook 内置同一常量 */
    const val DEFAULT_DSHGO_SECRET = "R1ng0nLLM-DSHGO-2026*Secret"

    /** 切到 Agent 派发后的持续时长（毫秒）：10 分钟 */
    const val DEFAULT_DSHGO_MODE_MS = 600_000L

    /** 派发给 dsh-Go 的指令词库（换行分隔） */
    const val DEFAULT_CMD_TO_DSHGO =
        "交给dsh\n" +
        "让agent做\n" +
        "派给手机助手\n" +
        "让手机agent做\n" +
        "交给手机助手\n" +
        "让dsh做"

    /** 伙伴模式总开关默认关闭 */
    const val DEFAULT_COMPANION_ENABLED = false

    /** 切到伙伴模式后的持续时长（毫秒）：10 分钟 */
    const val DEFAULT_COMPANION_MODE_MS = 600_000L

    /** 对话后记录 visit 事件默认开启 */
    const val DEFAULT_COMPANION_VISIT_EVENT = true

    /** 鲸娘回复最大显示字数 */
    const val DEFAULT_COMPANION_MAX_CHARS = 100

    /** 接入伙伴的指令词库（换行分隔） */
    const val DEFAULT_CMD_TO_COMPANION =
        "找鲸娘\n" +
        "和鲸娘聊\n" +
        "问伙伴\n" +
        "和鲸娘说话"

    // ---------- 视觉效果默认值（与 KernelSU 持久化默认一致） ----------
    const val DEFAULT_ENABLE_BLUR = false
    const val DEFAULT_FLOATING_BOTTOM_BAR = false
    const val DEFAULT_FLOATING_BOTTOM_BAR_BLUR = false
    const val DEFAULT_ENABLE_NAVIGATION_BADGE = true
    const val DEFAULT_ENABLE_PREDICTIVE_BACK = false
    const val DEFAULT_PAGE_SCALE = 1.0f
}
