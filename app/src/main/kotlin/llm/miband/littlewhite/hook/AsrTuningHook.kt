package llm.miband.littlewhite.hook

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import llm.miband.littlewhite.config.ConfigStore
import llm.miband.littlewhite.log.LogCollector

/**
 * 环上LLM —— 抓手 1：改写宿主 AIVS 引擎配置（延长聆听）
 *
 * 目标类 `com.xiaomi.ai.core.AivsConfig`：非混淆、内部单个 Map<String,Object> 存全部引擎参数，
 * 所有消费者（Channel 组装上行 AsrConfig、ContinuousDialogHelper 的本地 VAD 静音阈值、
 * Vad2 的 minvoice/minsil）都经 getInt/getBoolean/containsKey 读取。
 * Hook 读取点即可【单点覆盖全部下游】，比逐处改写 JSON 更 DRY、且不受 defpackage 混淆名 OTA 影响。
 *
 * 三个 Hook 缺一不可：
 * - getInt(String,int)：数值覆盖的实际出口（getInt(String) 内部委托给它，同样被拦截）；
 * - containsKey(String)：Channel 用它做闸门，键不存在则整段 tuning_params 不下发；
 * - getBoolean(String,boolean)：预留（v1 不改任何布尔键，见 overrideBoolean 注释）。
 *
 * 失败/未命中/开关关闭一律返回原值，绝不干扰宿主。
 */
class AsrTuningHook(
    private val module: XposedModule,
    private val config: ConfigStore,
    private val classLoader: ClassLoader,
) {

    private val tag = "AsrTuning"

    /**
     * 安装配置改写 Hook。
     * @return 是否至少装上一个方法；宿主无该类时返回 false（由 G1 决策门预判过）
     */
    fun install(): Boolean {
        if (!config.getAsrExtendEnabled()) {
            LogCollector.i(tag, "延长聆听未开启，跳过 AivsConfig 改写")
            return false
        }
        val cls = try {
            classLoader.loadClass(AsrDiagnostics.CLASS_AIVS_CONFIG)
        } catch (_: Throwable) {
            LogCollector.w(tag, "宿主无 ${AsrDiagnostics.CLASS_AIVS_CONFIG}，抓手1 不可用")
            return false
        }
        var ok = false
        if (hookGetInt(cls)) ok = true
        if (hookContainsKey(cls)) ok = true
        if (hookGetBoolean(cls)) ok = true
        LogCollector.i(tag, "AivsConfig 改写 Hook 结果=$ok factor=${config.getAsrExtendFactor()}")
        return ok
    }

    /** Hook getInt(String,int)：命中目标键时以放大值替换原返回值 */
    private fun hookGetInt(cls: Class<*>): Boolean = try {
        val method = cls.getDeclaredMethod(
            "getInt", String::class.java, Int::class.javaPrimitiveType
        )
        module.hook(method)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(XposedInterface.Hooker { chain ->
                val key = chain.getArgs().getOrNull(0) as? String
                val original = chain.proceed() as? Int ?: 0
                if (!config.getAsrExtendEnabled()) return@Hooker original
                val overridden = AsrTuningRules.overrideInt(
                    key, original, config.getAsrExtendFactor(), config.getAsrMaxAudioSeconds()
                )
                if (overridden != null && overridden != original) {
                    if (config.getAsrDiag()) LogCollector.i(tag, "ASR-DIAG tune $key: $original → $overridden")
                    overridden
                } else {
                    original
                }
            })
        true
    } catch (t: Throwable) {
        LogCollector.w(tag, "Hook AivsConfig.getInt 失败: ${t.message}")
        false
    }

    /** Hook containsKey(String)：对需要下发调参的键强制放行，解开 Channel 的下发闸门 */
    private fun hookContainsKey(cls: Class<*>): Boolean = try {
        val method = cls.getDeclaredMethod("containsKey", String::class.java)
        module.hook(method)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(XposedInterface.Hooker { chain ->
                val key = chain.getArgs().getOrNull(0) as? String
                val original = chain.proceed() as? Boolean ?: false
                if (config.getAsrExtendEnabled() && AsrTuningRules.shouldForcePresent(key)) true else original
            })
        true
    } catch (t: Throwable) {
        LogCollector.w(tag, "Hook AivsConfig.containsKey 失败: ${t.message}")
        false
    }

    /**
     * Hook getBoolean(String,boolean)：v1 恒返回原值，仅建立观测点。
     *
     * 为什么暂不改 `continuousdialog.enable_timeout`：该键为 false 时
     * ContinuousDialogHelper 的三处 onStopCapture 分支全部失效（见其 L220/L225/L238 的
     * `mEnableTimeout &&` 前置条件），确实能"永不因静音停止"，但同样可能让手环长期卡在
     * 录音态、且何时结束完全交给云端——风险不对称。留作 G2 判定抓手 1 不足时的下一步实验。
     */
    private fun hookGetBoolean(cls: Class<*>): Boolean = try {
        val method = cls.getDeclaredMethod(
            "getBoolean", String::class.java, Boolean::class.javaPrimitiveType
        )
        module.hook(method)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(XposedInterface.Hooker { chain ->
                val key = chain.getArgs().getOrNull(0) as? String
                val original = chain.proceed() as? Boolean ?: false
                // 诊断模式下把关键布尔值落日志，供后续实验决策
                if (config.getAsrDiag() && key != null && key.startsWith("continuousdialog.")) {
                    LogCollector.i(tag, "ASR-DIAG tune-bool $key=$original")
                }
                original
            })
        true
    } catch (t: Throwable) {
        LogCollector.w(tag, "Hook AivsConfig.getBoolean 失败: ${t.message}")
        false
    }
}
