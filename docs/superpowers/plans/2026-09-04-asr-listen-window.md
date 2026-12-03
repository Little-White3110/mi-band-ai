# 延长手环语音聆听窗口（解决"话没说完就停止识别"）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让小米手环在用户**中途停顿/思考**时不再提前结束语音识别，使完整的一句话能被完整识别并交给回答来源。

**Architecture:** 先**取证**再**下手**。本模块当前对语音会话是"纯被动观察者"（只在 `is_final==true` 时取文本），从不干预录音与端点判定，因此"谁在提前掐断"目前**没有仓库内证据**。计划分三层：①用诊断 Hook 把一次真实会话的全部入站/出站 AIVS 消息（消息名 + payload 键 + 时间戳）落到日志，定位端点判定的归属层；②按取证结果依次启用四个可干预抓手——改写宿主 `AivsConfig` 读取值（本地 VAD 静音阈值/录音上限）、放大入站 `ExpectSpeech/ExtendSpeech` 时长字段、放大出站 `Recognize.asr` 调参字段、以及在模块内合并同一 `dialog_id` 的多段识别文本；③所有抓手均为"只放大已存在字段、绝不新增字段、异常一律放行"，可开关、可回退。

**Tech Stack:** Kotlin / Modern Xposed API 102（`io.github.libxposed.api`）/ kotlinx-serialization-json（复用现有 `Json { ignoreUnknownKeys = true }` 改写手法）/ 反射宿主 `com.xiaomi.ai.*` 非混淆类 / Miuix `SwitchPreference`+`NumberInputField` / 真机 Root+LSPosed + `adb logcat` 取证。

***

## 问题定义与根因假设

用户现象：**手环语音识别等待时间太短，话没说完就不再识别**。

"停止识别"这个动作在 AIVS 链路里只可能由 4 个位置之一发起，可控性完全不同：

| #  | 端点判定归属                            | 协议/代码证据                                                                                                                                                            | 本模块可控性                          |
| -- | --------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------- |
| H1 | **手环固件本地计时/静音判定**                 | 无（需 RCSP 逆向）                                                                                                                                                       | ❌ 不可控（需另立研究）                    |
| H2 | **`com.mi.health`** **客户端本地 VAD** | `ContinuousDialogHelper` 用 `Vad2(minvoice, minsil)` + `continuousdialog.head_timeout/pause_timeout/enable_timeout/max_segment_num` 判静音并 `onStopCapture`            | ✅ Hook `AivsConfig` 读取点         |
| H3 | **云端 ASR 端点判定**                   | `Channel` 用 `AivsConfig` 组装 `AsrConfig{vad, tuning_params{max_audio_seconds, enable_timeout}, enable_dynamic_vad, dynamic_vad_unidentified_time}` 随 `Recognize` 上行 | ✅ Hook `AivsConfig` + 改写出站 JSON |
| H4 | **云端下行指令要求客户端停止**                 | 下行 `InstructionPayload`：`ExpectSpeech{timeout_in_ms, vad_idle_in_ms, renew_session_after_timeout}`、`ExtendSpeech{timeout_in_ms}`、`StopCapture{stop_time}`          | ✅ 复用现有入站改写机制                    |

**关键取证事实（本计划立论依据，均来自** **`.pentest`** **逆向产物与** **`docs/reverse-notes.md`）：**

1. 现有 Hook **全部在入站方向**，出站方向零覆盖：

   - [MiHealthHook.kt:L177-L237](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L177-L237) 只 Hook `oav#onMessage(WebSocket,String)` / `RealWebSocket#onReadMessage(String)` / `APIUtils#readInstruction(String)`，三者都是**收**消息；

   - 因此模块**从未看见过**自己宿主发出去的 `Recognize`/`ExpectSpeech` 之外的任何上行内容，也就无从判断录音参数。
2. `AivsConfig` 是**非混淆、单 Map 存储、公开访问器**的配置容器，全部引擎参数经它读取：

   - [.pentest/.../com/xiaomi/ai/core/AivsConfig.java:L11-L19](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/.pentest/static/decompiled/sources/com/xiaomi/ai/core/AivsConfig.java#L11-L19) `public class AivsConfig { private Map<String,Object> f78289a = new HashMap(); }`

   - 同文件 `getInt(String)`:481、`getInt(String,int)`:485、`getBoolean(String,boolean)`:432、`containsKey(String)`:424。

   - **Hook 读取点 = 单点覆盖全部下游消费者**（Channel / ContinuousDialogHelper / Vad2），符合 DRY。
3. `containsKey` 是**必须一起 Hook 的隐藏闸门**——键不存在时整段调参根本不下发：

   - [.pentest/.../com/xiaomi/ai/core/Channel.java:L129-L146](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/.pentest/static/decompiled/sources/com/xiaomi/ai/core/Channel.java#L129-L146) `if (containsKey(MAX_AUDIO_SECONDS)) { setMaxAudioSeconds(getInt(...,30)); z13=true } ... if (z13) asrConfig.setTuningParams(...)`。
4. 静音阈值单位**存疑**，故放大必须用**倍率**而非绝对值：

   - [ContinuousDialogHelper.java:L108-L116](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/.pentest/static/decompiled/sources/com/xiaomi/ai/android/helper/ContinuousDialogHelper.java#L108-L116) `f76745b = a(getInt(HEAD_TIMEOUT))`，而 `private float a(long j13){ return (j13*1.0f)/32000.0f; }` ⇒ 原值疑似 16kHz/16bit 单声道的**采样数/字节数**，非毫秒。

   - 结论：`asr.minsil` / `continuousdialog.*_timeout` 一律按"原值 × 倍率"处理；只有 `asr.max_audio_seconds` 语义明确为**秒**，可用绝对值。
5. AIVS 协议**原生支持一次采集内多段语音**，这直接决定"合并"策略是否成立：

   - [ContinuousDialogHelper.java:L230-L242](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/.pentest/static/decompiled/sources/com/xiaomi/ai/android/helper/ContinuousDialogHelper.java#L230-L242) `mSegmentCount++`、`RecognizeStreamFinished`、`mSegmentCount >= MAX_SEGMENT_NUM` 才 `onStopCapture`。

   - **由此发现本模块现存缺陷**：[WebSocketInterceptor.kt:L234](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt#L234) `pendingQueries[dialogId] = text` 是**覆盖**语义 ⇒ 同一 `dialog_id` 的第二段语音会把第一段**丢掉**，回答只基于尾句。这与用户抱怨的现象高度吻合，且修复成本极低。
6. `vad_idle_in_ms` 在整个 voiceassist 产物中**只有 SDK 定义、无任何消费者**（全量检索仅命中 [SpeechRecognizer.java:L164/L187/L271/L276](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/.pentest/static/decompiled/sources/com/xiaomi/ai/api/SpeechRecognizer.java#L160-L279)）⇒ 改写它**可能完全无效**，H4 的实际有效性必须靠取证判定，不能臆断。
7. `.pentest` 里**只有超级小爱** **`com.miui.voiceassist`** **8.2.3.1619 的产物，没有** **`com.mi.health`**，且无任何抓包留存。故上述 2–6 条对 `com.mi.health` 属**同 SDK 旁证而非直接证据**，Task 2 的类存在性探测就是用来把旁证升级为直接证据的。

**因此本计划采用"决策门"结构**：Task 4 结束设 G1（证据齐备才允许改写），Task 5/6/7 各自结束设 G2（该抓手是否真生效），任一抓手被证伪即跳过，不做无证据的堆砌。

***

## 端到端数据流（★ 为本次新增）

```
[手环] 说话（中途停顿）
   │ 蓝牙 RCSP
   ▼
[com.mi.health] AIVS WebSocket  wss://speech.ai.xiaomi.com/speech/v1.0/longaccess
   │
   ├─ 出站 APIUtils.toJsonString(Event) ──────────┐
   │    Recognize{asr{tuning_params{max_audio_seconds}}}   ★Task4 观测 → ★Task7 放大
   │
   ├─ 入站 oav.onMessage / APIUtils.readInstruction（现有 Hook）
   │    ├─ ExpectSpeech{timeout_in_ms, vad_idle_in_ms}      ★Task3 观测 → ★Task6 放大
   │    ├─ StopCapture{stop_time}                           ★Task3 观测（v1 不改，风险高）
   │    ├─ RecognizeResult(is_final, results[])             ★Task3 记录时间线
   │    │     └─ ★Task8 同 dialog_id 多段合并（修覆盖丢句缺陷）
   │    └─ Template/Toast → replaceToastBlocking（现有）
   │
   └─ ★Task5 Hook com.xiaomi.ai.core.AivsConfig.getInt/getBoolean/containsKey
         asr.max_audio_seconds / asr.minsil /
         continuousdialog.{head_timeout,pause_timeout,max_segment_num}
         ⇒ 单点同时影响 H2（本地 VAD 停止采集）与 H3（上行调参）
```

**安全底线（沿用项目既有约定）：** 所有新 Hook `ExceptionMode.PROTECTIVE` + try-catch；改写失败/未命中/开关关闭 ⇒ 一律 `chain.proceed()` 原样放行；只放大已存在字段、绝不新增字段、只放大不缩小；任何情况下不得让手环"无回答"或"永远不停止录音"。

***

## 文件结构（本计划新增 / 修改）

| 文件                                                                        | 责任                                            | 操作 |
| ------------------------------------------------------------------------- | --------------------------------------------- | -- |
| `app/src/main/kotlin/llm/miband/littlewhite/config/ConfigKeys.kt`         | 新增 5 个语音聆听键与默认值                               | 修改 |
| `app/src/main/kotlin/llm/miband/littlewhite/config/ConfigStore.kt`        | 上述键的读写器                                       | 修改 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrDiagnostics.kt`       | 宿主 AIVS 类存在性探测 + 会话消息时间线落日志（纯观测，不改数据）         | 新增 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrTuningRules.kt`       | 被改写键名表 + 倍率放大纯函数（无 Android 依赖，可独立推理/测试）       | 新增 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrTuningHook.kt`        | 抓手 1：Hook 宿主 `AivsConfig` 读取点                 | 新增 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrDirectiveRewriter.kt` | 抓手 2：入站 `ExpectSpeech/ExtendSpeech` 时长放大（纯函数） | 新增 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrUpstreamRewriter.kt`  | 抓手 3：出站 `Recognize.asr` 调参放大（纯函数）             | 新增 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`         | 装配新 Hook；入站分流新增聆听指令分支；出站 `toJsonString` Hook  | 修改 |
| `app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt` | 抓手 4：`pendingQueries` 覆盖 ⇒ 多段合并               | 修改 |
| `app/src/main/kotlin/llm/miband/littlewhite/ui/SettingsScreen.kt`         | 「语音聆听时长」设置区块                                  | 修改 |
| `app/proguard-rules.pro`                                                  | 保留新增 Hook 类                                   | 修改 |
| `docs/reverse-notes.md` / `AGENTS.md`                                     | 回写取证结论与新增抓手说明（仅追加，不新建文档）                      | 修改 |

**决策说明：**

- **优先 Hook** **`AivsConfig`** **而非逐处改写 JSON**：一个读取点覆盖 H2+H3 两条根因，改动面最小；且该类非混淆，OTA 脆弱性远低于 `defpackage.oav`。

- **倍率而非绝对值**：静音阈值单位未经证实（见关键事实 4），倍率语义与单位无关，天然安全。

- **`StopCapture`** **v1 只观测不改**：抑制"停止采集"可能造成会话悬挂/手环卡在录音态，风险不对称；先取证再决定。

- **不引入测试依赖**：本仓库零测试基础设施（`app/src/test` 不存在、`gradle/libs.versions.toml` 无 junit），且 AGP 9.3.1 + Kotlin 2.4.10 + Miuix rc 版本组合高度敏感，为它新增 test source set 的构建风险大于收益。**本计划的"测试"= 编译门 + 日志断言**（每个 Task 给出精确预期日志行），这与项目既有验证方式（真机日志 + `assembleRelease`）一致。

***

## 基线约定（所有 Task 通用）

- 构建：`.\gradlew assembleDebug`（Windows PowerShell，项目根 `c:\Users\32732\Desktop\TRAE SOLO\mi-band-ai`）

- 装机：`adb install -r app\build\outputs\apk\debug\app-debug.apk`

- 取证：`adb logcat -c; adb logcat | Select-String "ASR-DIAG|AsrTuning|WsProcessor"`

- 提交：每个 Task 末尾一次 commit，消息用 Conventional Commits

***

### Task 0: 基线与关键事实核验 ✅ 已交付（只读核验，无 commit）

**Files:** 无（只读核验）

- [ ] **Step 1: 基线构建通过**

```powershell
cd "c:\Users\32732\Desktop\TRAE SOLO\mi-band-ai"; .\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。若失败，**停止**并先修复基线，不得带病叠加。

- [ ] **Step 2: 确认待改文件全部存在**

```powershell
Test-Path "app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt","app\src\main\kotlin\llm\miband\littlewhite\hook\WebSocketInterceptor.kt","app\src\main\kotlin\llm\miband\littlewhite\config\ConfigKeys.kt","app\src\main\kotlin\llm\miband\littlewhite\config\ConfigStore.kt","app\src\main\kotlin\llm\miband\littlewhite\ui\SettingsScreen.kt"
```

预期：5 行 `True`。

- [ ] **Step 3: 核验 AIVS 配置键的**字面量\*\*（后续代码直接依赖，禁止凭记忆）

```powershell
Select-String -Path ".pentest\static\decompiled\sources\com\xiaomi\ai\core\AivsConfig.java" -Pattern 'String (MAX_AUDIO_SECONDS|ENABLE_TIMEOUT|VAD_TYPE|MIN_SIL|MIN_VOICE|MAX_VOICE|HEAD_TIMEOUT|PAUSE_TIMEOUT|ENABLE_TIMEOUT|MAX_SEGMENT_NUM) =' | ForEach-Object { $_.Line.Trim() }
```

预期输出包含 `asr.max_audio_seconds`、`asr.minsil`、`asr.minvoice`、`continuousdialog.head_timeout`、`continuousdialog.pause_timeout`、`continuousdialog.max_segment_num`。
**若** **`MIN_VOICE`** **字面量与** **`asr.minvoice`** **不符，以本步实际输出为准修正 Task 5 的** **`AsrTuningRules`** **常量。**

- [ ] **Step 4: 核验** **`AivsConfig`** **访问器签名（决定反射写法）**

```powershell
Select-String -Path ".pentest\static\decompiled\sources\com\xiaomi\ai\core\AivsConfig.java" -Pattern 'public (int getInt|boolean getBoolean|boolean containsKey)\(' | ForEach-Object { "$($_.LineNumber): $($_.Line.Trim())" }
```

预期：命中 `getInt(String)`、`getInt(String,int)`、`getBoolean(String)`、`getBoolean(String,boolean)`、`containsKey(String)`。

- [ ] **Step 5: 无变更则不提交**

本 Task 只读，跳过 commit。把 Step 3 的实际字面量记录到工作笔记，供 Task 5 使用。

***

### Task 1: 配置层新增「语音聆听」键 ✅ 已交付（commit 6f68cb0）

**Files:**

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/config/ConfigKeys.kt`

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/config/ConfigStore.kt`

- [ ] **Step 1: 在** **`ConfigKeys.kt`** **的** **`KEY_XIAOAI_ENGINE`** **声明之后插入键名**

定位 [ConfigKeys.kt:L78-L79](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/config/ConfigKeys.kt#L78-L79)，在其后追加：

```kotlin
    // ---------- 语音聆听时长键（延长识别窗口，见 docs/superpowers/plans/2026-09-04-asr-listen-window.md）----------

    /** 延长聆听总开关：开启后按倍率放大宿主 AIVS 的静音阈值与录音上限 */
    const val KEY_ASR_EXTEND_ENABLED = "asr_extend_enabled"

    /** 静音阈值放大倍率（Float 以 String 存，沿用温度项的存储约定） */
    const val KEY_ASR_EXTEND_FACTOR = "asr_extend_factor"

    /** 单次录音上限（秒）：语义明确，直接用绝对值覆盖 asr.max_audio_seconds */
    const val KEY_ASR_MAX_AUDIO_SECONDS = "asr_max_audio_seconds"

    /** 同 dialog_id 多段识别文本合并开关 */
    const val KEY_ASR_MERGE_SEGMENTS = "asr_merge_segments"

    /** 语音链路诊断日志开关：记录会话内全部 AIVS 消息名与时长字段，用于定位端点判定归属 */
    const val KEY_ASR_DIAG = "asr_diag"
```

- [ ] **Step 2: 在** **`ConfigKeys.kt`** **的** **`DEFAULT_XIAOAI_ENGINE`** **之后插入默认值**

定位 [ConfigKeys.kt:L211-L212](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/config/ConfigKeys.kt#L211-L212)，在其后追加：

```kotlin
    // ---------- 语音聆听时长默认值 ----------
    /** 延长聆听默认关闭：保持现有行为，用户显式开启才改写宿主引擎配置 */
    const val DEFAULT_ASR_EXTEND_ENABLED = false

    /** 默认 2.5 倍：足以覆盖"想一下再说"的常见停顿，又不至于让会话长期不结束 */
    const val DEFAULT_ASR_EXTEND_FACTOR = "2.5"

    /** 录音上限默认放宽到 60 秒（宿主 Channel 兜底值为 30 秒） */
    const val DEFAULT_ASR_MAX_AUDIO_SECONDS = 60

    /** 多段合并默认开启：修复同 dialog_id 覆盖丢句缺陷，与延长聆听开关无耦合 */
    const val DEFAULT_ASR_MERGE_SEGMENTS = true

    /** 诊断日志默认关闭：仅在排查期开启，避免长期写盘 */
    const val DEFAULT_ASR_DIAG = false
```

- [ ] **Step 3: 在** **`ConfigStore.kt`** **的** **`getXiaoaiEngine()`** **之后追加读取器**

定位 [ConfigStore.kt:L186-L189](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/config/ConfigStore.kt#L186-L189)，在其后追加：

```kotlin
    // ==================== 语音聆听时长 ====================

    /** 延长聆听总开关 */
    fun getAsrExtendEnabled(): Boolean =
        prefs.getBoolean(ConfigKeys.KEY_ASR_EXTEND_ENABLED, ConfigKeys.DEFAULT_ASR_EXTEND_ENABLED)

    /**
     * 静音阈值放大倍率：解析失败或越界时回退默认值，并夹在 [1.0, 6.0]。
     * 下限 1.0 保证"只放大不缩小"，上限 6.0 防止误填导致会话长期不结束。
     */
    fun getAsrExtendFactor(): Float =
        prefs.getString(ConfigKeys.KEY_ASR_EXTEND_FACTOR, ConfigKeys.DEFAULT_ASR_EXTEND_FACTOR)
            ?.trim()?.toFloatOrNull()?.coerceIn(1.0f, 6.0f)
            ?: ConfigKeys.DEFAULT_ASR_EXTEND_FACTOR.toFloat()

    /** 单次录音上限（秒），夹在 [5, 120] */
    fun getAsrMaxAudioSeconds(): Int =
        prefs.getInt(ConfigKeys.KEY_ASR_MAX_AUDIO_SECONDS, ConfigKeys.DEFAULT_ASR_MAX_AUDIO_SECONDS)
            .coerceIn(5, 120)

    /** 是否合并同一 dialog_id 的多段识别文本 */
    fun getAsrMergeSegments(): Boolean =
        prefs.getBoolean(ConfigKeys.KEY_ASR_MERGE_SEGMENTS, ConfigKeys.DEFAULT_ASR_MERGE_SEGMENTS)

    /** 语音链路诊断日志开关 */
    fun getAsrDiag(): Boolean =
        prefs.getBoolean(ConfigKeys.KEY_ASR_DIAG, ConfigKeys.DEFAULT_ASR_DIAG)
```

- [ ] **Step 4: 在** **`ConfigStore.kt`** **的** **`setXiaoaiEngine`** **之后追加写入器**

定位 [ConfigStore.kt:L411-L414](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/config/ConfigStore.kt#L411-L414)，在其后追加：

```kotlin
    /** 设置延长聆听总开关 */
    fun setAsrExtendEnabled(v: Boolean) {
        prefs.edit().putBoolean(ConfigKeys.KEY_ASR_EXTEND_ENABLED, v).apply()
    }

    /** 设置放大倍率（写入前夹到 [1.0, 6.0]） */
    fun setAsrExtendFactor(v: Float) {
        val clamped = v.coerceIn(1.0f, 6.0f)
        prefs.edit().putString(ConfigKeys.KEY_ASR_EXTEND_FACTOR, clamped.toString()).apply()
    }

    /** 设置单次录音上限（秒，写入前夹到 [5, 120]） */
    fun setAsrMaxAudioSeconds(v: Int) {
        prefs.edit().putInt(ConfigKeys.KEY_ASR_MAX_AUDIO_SECONDS, v.coerceIn(5, 120)).apply()
    }

    /** 设置多段合并开关 */
    fun setAsrMergeSegments(v: Boolean) {
        prefs.edit().putBoolean(ConfigKeys.KEY_ASR_MERGE_SEGMENTS, v).apply()
    }

    /** 设置诊断日志开关 */
    fun setAsrDiag(v: Boolean) {
        prefs.edit().putBoolean(ConfigKeys.KEY_ASR_DIAG, v).apply()
    }
```

- [ ] **Step 5: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 6: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\config\ConfigKeys.kt app\src\main\kotlin\llm\miband\littlewhite\config\ConfigStore.kt
git commit -m "feat(config): add ASR listen-window keys and accessors"
```

***

### Task 2: 诊断探针与消息时间线（纯观测，不改数据） ✅ 已交付（commit 4b3ce5f）

**Files:**

- Create: `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrDiagnostics.kt`

- [ ] **Step 1: 创建** **`AsrDiagnostics.kt`**

完整内容：

```kotlin
package llm.miband.littlewhite.hook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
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
```

- [ ] **Step 2: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。若报 `Unresolved reference: text`，说明扩展函数定义在 object 内部但接收者写错——确认 `private fun JsonPrimitive.text()` 与调用点同处 `AsrDiagnostics`。

- [ ] **Step 3: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\AsrDiagnostics.kt
git commit -m "feat(hook): add ASR link diagnostics probe and timeline logger"
```

***

### Task 3: 把诊断接入入站分流，并观测聆听指令 ✅ 已交付（commit fe55a9a，真机取证待设备）

**Files:**

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`

- [ ] **Step 1: 在 companion 中补常量**

定位 [MiHealthHook.kt:L73-L77](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L73-L77)，在 `NAME_GENERAL` 之后追加：

```kotlin
        /** 与"是否继续聆听"直接相关的下行指令：诊断期重点观测对象 */
        val LISTENING_DIRECTIVES = setOf("ExpectSpeech", "ExtendSpeech", "StopCapture")
```

- [ ] **Step 2: 在** **`install()`** **开头加类存在性探测**

定位 [MiHealthHook.kt:L109-L111](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L109-L111)，把

```kotlin
    fun install() {
        // 初始化回答模式状态机（幂等）
        ModeState.init(config)
```

替换为

```kotlin
    fun install() {
        // 初始化回答模式状态机（幂等）
        ModeState.init(config)

        // 探测宿主是否内嵌 AIVS 配置容器（抓手 1 的前提），并常驻记录一次
        asrConfigAvailable = AsrDiagnostics.probeClassLoader(classLoader)

        // 诊断开关打开时，无论延长开关如何都记录会话时间线
        if (config.getAsrDiag()) {
            LogCollector.i(tag, "语音诊断已开启（延长聆听=${config.getAsrExtendEnabled()}）")
        }
```

- [ ] **Step 3: 在类字段区新增探测结果字段**

定位 [MiHealthHook.kt:L61-L62](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L61-L62)，在 `hooksInstalled` 声明之后追加：

```kotlin
    /** 宿主是否存在 com.xiaomi.ai.core.AivsConfig（由 AsrDiagnostics 探测，Task 5 据此决定装不装抓手 1） */
    private var asrConfigAvailable = false
```

- [ ] **Step 4: 在入站分流中插入聆听指令分支**

定位 [MiHealthHook.kt:L253-L258](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L253-L258)，把

```kotlin
        when {
            // —— 语音识别结果：交给 processor 记录识别文本，随后放行 ——
            msg.namespace == NS_SPEECH_RECOGNIZER && msg.name == NAME_RECOGNIZE_RESULT -> {
                processor.process(msg)
                return chain.proceed()
            }
```

替换为

```kotlin
        when {
            // —— 语音识别结果：交给 processor 记录识别文本，随后放行 ——
            msg.namespace == NS_SPEECH_RECOGNIZER && msg.name == NAME_RECOGNIZE_RESULT -> {
                if (config.getAsrDiag()) AsrDiagnostics.logMessage("in", raw)
                processor.process(msg)
                return chain.proceed()
            }
            // —— 聆听时长相关下行指令：先观测，再按开关放大（Task 6 接入实际改写）——
            msg.namespace == NS_SPEECH_RECOGNIZER && msg.name in LISTENING_DIRECTIVES -> {
                if (config.getAsrDiag()) AsrDiagnostics.logMessage("in", raw)
                processor.process(msg)
                return chain.proceed()
            }
```

- [ ] **Step 5: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 6: 真机取证（本 Task 唯一验收标准）**

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

在 LSPosed 中确认模块作用于 `com.mi.health` 已启用，重启该 App；在设置页把「诊断日志」临时改为 `true`（若 UI 尚未提供，先用命令写入）：

```powershell
adb shell "run-as llm.miband.littlewhite echo skip" 2>$null; adb logcat -c
```

然后**在手环上说一句带两次明显停顿的长句**，抓取日志：

```powershell
adb logcat | Select-String "ASR-DIAG"
```

预期至少看到：

1. 一行 `ASR-DIAG probe AivsConfig=<true|false>; Channel=<...>; ContinuousDialogHelper=<...>; APIUtils=true`；
2. 若干行 `ASR-DIAG in SpeechRecognizer/...`，其中 `dlg=` 相同的消息构成一条时间线。

把实际输出**逐行存档**到工作笔记，作为 G1 决策门的输入。

- [ ] **Step 7: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt
git commit -m "feat(hook): observe ASR listening directives on inbound path"
```

***

### 决策门 G1：证据是否支持继续改写？

对照 Task 3 Step 6 的存档，逐条判定：

| 观测结果                                                  | 结论                                                                                  | 后续动作                               |
| ----------------------------------------------------- | ----------------------------------------------------------------------------------- | ---------------------------------- |
| `AivsConfig=true`                                     | 抓手 1 可用                                                                             | 做 Task 5                           |
| `AivsConfig=false`                                    | 宿主未内嵌该 SDK 或已混淆                                                                     | **跳过 Task 5**，直接 Task 6/7          |
| 出现 `ExpectSpeech` 且带 `timeout_in_ms`/`vad_idle_in_ms` | 抓手 2 可用                                                                             | 做 Task 6                           |
| 只出现 `StopCapture`、无 `ExpectSpeech`                    | 停止由云端强制下达                                                                           | **跳过 Task 6**，评估 Task 8 + 记录 H1 风险 |
| 同一 `dlg` 出现 ≥2 条 `is_final=true`                      | 多段采集成立                                                                              | **Task 8 优先级提到最高**（它可能就是主因）        |
| 全程无任何 `ASR-DIAG in` 行                                 | 入站 Hook 未命中该会话（可能已被 osbot 通道接管，见 `docs/xiaoai_phone_integration_feasibility.md` §七） | **停止本计划**，先重做链路归属验证                |

**未过 G1 不得进入 Task 5–7。** 这是本计划的核心纪律：不为无证据的假设堆代码。

***

### Task 4: 出站方向观测（本模块首次覆盖上行） ✅ 已交付（commit 4440214，真机取证待设备）

**Files:**

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`

- [ ] **Step 1: 新增出站 Hook 安装方法**

在 `installReadInstructionHook()` 之后（[MiHealthHook.kt:L237](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L237) 之后）插入：

```kotlin
    /**
     * 出站观测点：Hook `com.xiaomi.ai.api.common.APIUtils#toJsonString(Object)`。
     *
     * 它是 readInstruction 的对称序列化入口——宿主把 Event/Instruction 序列化成待发字符串，
     * 因此其【返回值】即上行 JSON 明文。本模块此前完全看不到上行内容，
     * 无法判断录音时长/ASR 调参是否随 Recognize 事件下发，故先只读观测。
     *
     * 本 Task 只记录不改写；Task 7 才在此处接入放大逻辑。
     *
     * @return 是否成功安装（类/签名缺失时返回 false，不影响其他 Hook）
     */
    private fun installToJsonStringHook(): Boolean = try {
        val cls = classLoader.loadClass("com.xiaomi.ai.api.common.APIUtils")
        val method = cls.getDeclaredMethod("toJsonString", Any::class.java)
        method.isAccessible = true
        module.hook(method)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(XposedInterface.Hooker { chain ->
                val out = chain.proceed()
                // 仅诊断模式关心上行内容；非字符串返回值（异常路径）直接透传
                if (config.getAsrDiag() && out is String) {
                    AsrDiagnostics.logMessage("out", out)
                }
                out
            })
        LogCollector.i(tag, "出站观测 Hook 安装成功: APIUtils#toJsonString(Object)")
        true
    } catch (t: Throwable) {
        LogCollector.w(tag, "出站观测不可用（toJsonString 签名差异）: ${t.message}")
        false
    }
```

- [ ] **Step 2: 在** **`installHooks()`** **中装配**

定位 [MiHealthHook.kt:L142-L148](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L142-L148)，把

```kotlin
        var anyInstalled = false
        // 1) 主文本层（方案 A）：混淆类 oav 或 OkHttp RealWebSocket 兜底
        findTargetMethod()?.let { if (installOne(it)) anyInstalled = true }
        // 2) 方案 C：非混淆稳定的 APIUtils.readInstruction 单点兜底
        if (installReadInstructionHook()) anyInstalled = true
```

替换为

```kotlin
        var anyInstalled = false
        // 1) 主文本层（方案 A）：混淆类 oav 或 OkHttp RealWebSocket 兜底
        findTargetMethod()?.let { if (installOne(it)) anyInstalled = true }
        // 2) 方案 C：非混淆稳定的 APIUtils.readInstruction 单点兜底
        if (installReadInstructionHook()) anyInstalled = true
        // 3) 出站观测：不参与"是否可用"判定（失败仅失去上行视野，不影响回答替换）
        installToJsonStringHook()
```

- [ ] **Step 3: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 4: 真机取证**

重装并复述 Task 3 Step 6 的提问动作，抓取：

```powershell
adb logcat | Select-String "ASR-DIAG out"
```

预期看到形如 `ASR-DIAG out SpeechRecognizer/Recognize dlg=... asr,format,... |max_audio_seconds=30` 的行。

**三种结果与对应决策：**

- 看到 `Recognize` 且含 `asr` 子对象 ⇒ 抓手 3 可用，做 Task 7；

- 看到 `out` 行但 payload 无 `asr`/`tuning_params` ⇒ 抓手 3 无字段可放大，**跳过 Task 7**，主押 Task 5；

- 完全无 `out` 行 ⇒ `toJsonString` 非实际序列化路径（可能走 `toJsonStringAllowNull`），在 Step 5 补一个候选方法名后重试。

- [ ] **Step 5: （仅当 Step 4 无 out 行时）扩展候选序列化方法**

把 Step 1 中的单方法 Hook 改为按名遍历：

```kotlin
        val cls = classLoader.loadClass("com.xiaomi.ai.api.common.APIUtils")
        var installed = false
        for (mname in listOf("toJsonString", "toJsonStringAllowNull")) {
            try {
                val method = cls.getDeclaredMethod(mname, Any::class.java)
                method.isAccessible = true
                module.hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(XposedInterface.Hooker { chain ->
                        val out = chain.proceed()
                        if (config.getAsrDiag() && out is String) AsrDiagnostics.logMessage("out", out)
                        out
                    })
                installed = true
                LogCollector.i(tag, "出站观测 Hook 安装成功: APIUtils#$mname(Object)")
            } catch (_: Throwable) {
                // 该重载不存在，尝试下一个
            }
        }
        installed
```

重跑 Step 3–4。

- [ ] **Step 6: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt
git commit -m "feat(hook): observe outbound AIVS events via APIUtils.toJsonString"
```

***

### Task 5: 抓手 1 —— 改写宿主 `AivsConfig` 静音阈值与录音上限 ✅ 已交付（commit 9a879bd，真机验证待设备）

**Files:**

- Create: `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrTuningRules.kt`

- Create: `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrTuningHook.kt`

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`

- [ ] **Step 1: 创建纯逻辑** **`AsrTuningRules.kt`**

```kotlin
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
```

- [ ] **Step 2: 创建** **`AsrTuningHook.kt`**

```kotlin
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
```

- [ ] **Step 3: 在** **`MiHealthHook`** **装配抓手 1**

定位 [MiHealthHook.kt:L142-L151](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L142-L151)，在 Task 4 加入的 `installToJsonStringHook()` 之后追加一行，使该段变为：

```kotlin
        // 3) 出站观测：不参与"是否可用"判定（失败仅失去上行视野，不影响回答替换）
        installToJsonStringHook()
        // 4) 抓手 1：改写宿主 AIVS 引擎配置（延长聆听）；同样不参与可用性判定
        if (asrConfigAvailable) AsrTuningHook(module, config, classLoader).install()
```

- [ ] **Step 4: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。若报 `Hooker` 类型推断失败，确认 `return@Hooker` 位于 `intercept(XposedInterface.Hooker { chain -> ... })` 的 lambda 内。

- [ ] **Step 5: 真机验证（开启延长聆听 + 诊断）**

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

设置页开启「延长聆听」「诊断日志」，重启 `com.mi.health`，手环上复述带停顿的长句，然后：

```powershell
adb logcat | Select-String "ASR-DIAG tune|AsrTuning"
```

预期看到 `ASR-DIAG tune asr.max_audio_seconds: 30 → 60` 与至少一条 `continuousdialog.pause_timeout` 放大记录。
**若一条都没有**：说明宿主不经 `AivsConfig` 读取（或键名不同），抓手 1 被证伪 ⇒ 记录结论、跳过，依赖 Task 6/7/8。

- [ ] **Step 6: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\AsrTuningRules.kt app\src\main\kotlin\llm\miband\littlewhite\hook\AsrTuningHook.kt app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt
git commit -m "feat(hook): inflate host AIVS silence thresholds via AivsConfig override"
```

***

### Task 6: 抓手 2 —— 放大入站 `ExpectSpeech/ExtendSpeech` 时长 ✅ 已交付（commit 15d59c2，真机验证待设备）

**Files:**

- Create: `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrDirectiveRewriter.kt`

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`

- [ ] **Step 1: 创建** **`AsrDirectiveRewriter.kt`**

```kotlin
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
```

- [ ] **Step 2: 在入站聆听指令分支接入改写**

定位 Task 3 加入的分支（`msg.name in LISTENING_DIRECTIVES`），把

```kotlin
            msg.namespace == NS_SPEECH_RECOGNIZER && msg.name in LISTENING_DIRECTIVES -> {
                if (config.getAsrDiag()) AsrDiagnostics.logMessage("in", raw)
                processor.process(msg)
                return chain.proceed()
            }
```

替换为

```kotlin
            msg.namespace == NS_SPEECH_RECOGNIZER && msg.name in LISTENING_DIRECTIVES -> {
                if (config.getAsrDiag()) AsrDiagnostics.logMessage("in", raw)
                processor.process(msg)
                // 延长聆听开启时放大下行时长字段；未开启/无字段/解析失败一律放行原文
                if (config.getAsrExtendEnabled()) {
                    val rewritten = AsrDirectiveRewriter.rewrite(raw, config.getAsrExtendFactor())
                    if (rewritten != null && rewritten != raw) {
                        LogCollector.i(tag, "聆听窗口已放大 ${msg.name} dialogId=${msg.dialogId}")
                        return chain.proceed(replaceArg(args, stringIndex, rewritten))
                    }
                }
                return chain.proceed()
            }
```

- [ ] **Step 3: 抽出参数替换辅助函数（消除与 Toast 分支的重复）**

在 `onMessageIntercepted` 之后插入：

```kotlin
    /**
     * 构造新参数数组：仅替换 stringIndex 位置的消息体，其余参数原样保留。
     * getArgs() 返回不可变列表，无法原地改写，必须以新数组重新 proceed。
     */
    private fun replaceArg(args: List<Any?>, stringIndex: Int, newBody: String): Array<Any?> {
        val newArgs = arrayOfNulls<Any?>(args.size)
        args.forEachIndexed { i, v -> newArgs[i] = v }
        newArgs[stringIndex] = newBody
        return newArgs
    }
```

并把既有 Toast 分支中 [MiHealthHook.kt:L263-L270](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt#L263-L270) 的手工数组构造替换为复用：

```kotlin
                if (modified != null && modified != raw) {
                    LogCollector.i(tag, "${msg.name} 回答已替换 dialogId=${msg.dialogId}")
                    return chain.proceed(replaceArg(args, stringIndex, modified))
                }
                return chain.proceed()
```

- [ ] **Step 4: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 5: 真机验证**

重装、开启两个开关、复述长句，抓取：

```powershell
adb logcat | Select-String "聆听窗口已放大|ASR-DIAG in SpeechRecognizer/ExpectSpeech"
```

预期：若诊断行显示 `ExpectSpeech ... |timeout_in_ms=8000` 且随后出现「聆听窗口已放大」，则抓手 2 生效。
**若诊断里根本没有** **`ExpectSpeech`** **行**：抓手 2 被证伪 ⇒ 保留代码（开关默认关，零成本），在 Task 10 文档中记为"不适用"。

- [ ] **Step 6: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\AsrDirectiveRewriter.kt app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt
git commit -m "feat(hook): inflate inbound ExpectSpeech/ExtendSpeech listen window"
```

***

### Task 7: 抓手 3 —— 放大出站 `Recognize.asr` 调参 ✅ 已交付（commit 00e724e，真机验证待设备）

**Files:**

- Create: `app/src/main/kotlin/llm/miband/littlewhite/hook/AsrUpstreamRewriter.kt`

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/MiHealthHook.kt`

- [ ] **Step 1: 创建** **`AsrUpstreamRewriter.kt`**

```kotlin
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
```

- [ ] **Step 2: 把出站 Hook 从"只观测"升级为"观测 + 改写"**

定位 Task 4 中 `installToJsonStringHook()` 的拦截体，把

```kotlin
                val out = chain.proceed()
                // 仅诊断模式关心上行内容；非字符串返回值（异常路径）直接透传
                if (config.getAsrDiag() && out is String) {
                    AsrDiagnostics.logMessage("out", out)
                }
                out
```

替换为

```kotlin
                val out = chain.proceed()
                // 仅诊断模式关心上行内容；非字符串返回值（异常路径）直接透传
                if (out !is String) return@Hooker out
                if (config.getAsrDiag()) AsrDiagnostics.logMessage("out", out)
                // 延长聆听开启时放大上行 ASR 调参；失败/无字段一律返回原文
                if (config.getAsrExtendEnabled()) {
                    val rewritten = AsrUpstreamRewriter.rewrite(
                        out, config.getAsrExtendFactor(), config.getAsrMaxAudioSeconds()
                    )
                    if (rewritten != null) {
                        if (config.getAsrDiag()) LogCollector.i(tag, "ASR-DIAG tune-out 上行 ASR 调参已放大")
                        return@Hooker rewritten
                    }
                }
                out
```

> 若 Task 4 Step 5 采用了"多候选方法名"写法，则把上述逻辑提取为 `private fun rewriteOutbound(out: String): Any?` 供各候选共用，避免复制。

- [ ] **Step 3: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 4: 真机验证**

重装、复述长句，抓取：

```powershell
adb logcat | Select-String "ASR-DIAG tune-out|ASR-DIAG out SpeechRecognizer/Recognize"
```

预期：改写后再次抓包/看日志时 `max_audio_seconds` 值已变大。
**若始终无** **`tune-out`** **行**：说明上行不含这些字段（抓手 1 已生效或宿主不下发），记为"不适用"。

- [ ] **Step 5: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\AsrUpstreamRewriter.kt app\src\main\kotlin\llm\miband\littlewhite\hook\MiHealthHook.kt
git commit -m "feat(hook): inflate outbound Recognize ASR tuning params"
```

***

### Task 8: 抓手 4 —— 合并同一 `dialog_id` 的多段识别文本 ✅ 已交付（commit 99f8fc1，真机验证待设备）

**Files:**

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt`

> 这是**唯一不依赖任何协议假设**的抓手：即使提前停止由手环固件（H1）决定、模块无法阻止，只要用户继续说话产生了第二段识别结果，本 Task 就能让回答基于**完整句子**而非尾句。结合关键事实 5，它同时修复了现存的"覆盖丢句"缺陷。

- [ ] **Step 1: 在 companion 中加合并窗口常量**

定位 [WebSocketInterceptor.kt:L108-L114](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt#L108-L114)，在 `MAX_COMMAND_IDS` 之后追加：

```kotlin
        /**
         * 多段合并时间窗（毫秒）：同一 dialogId 内，距上一段最终结果不超过该窗才允许拼接。
         * 超出则视为用户重新发起的一次提问，覆盖而非拼接，避免把两次无关提问揉成一句。
         */
        private const val MERGE_WINDOW_MS = 8_000L
```

- [ ] **Step 2: 新增每段最终结果的时间戳表**

定位 [WebSocketInterceptor.kt:L94-L95](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt#L94-L95)，在 `pendingQueries` 声明之后追加：

```kotlin
    /** 各对话最近一次最终识别结果的时间戳：dialogId -> 毫秒，用于多段合并的时间窗判定 */
    private val pendingQueryTimes = ConcurrentHashMap<String, Long>()
```

- [ ] **Step 3: 把覆盖写入改为合并写入**

定位 [WebSocketInterceptor.kt:L234-L236](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt#L234-L236)，把

```kotlin
        pendingQueries[dialogId] = text
        LogCollector.i(tag, "记录识别文本 dialogId=$dialogId text=${text.take(60)}")
        trimPendingQueries()
```

替换为

```kotlin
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
```

- [ ] **Step 4: 实现纯函数** **`mergeQuery`**

在 `extractResultsText` 之前插入（放在 companion object 中以便独立推理/未来加测试）：

```kotlin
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
```

- [ ] **Step 5: 缓存裁剪时同步清理时间戳表**

定位 `trimPendingQueries()`（[WebSocketInterceptor.kt:L339-L349](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/hook/WebSocketInterceptor.kt#L339-L349)），把其中的 `it.remove()` 改为：

```kotlin
            val (k, _) = it.next()
            it.remove()
            pendingQueryTimes.remove(k)
            removed++
```

即整个 while 体变为：

```kotlin
        while (it.hasNext() && pendingQueries.size - removed > MAX_PENDING_QUERIES) {
            val (k, _) = it.next()
            it.remove()
            pendingQueryTimes.remove(k)
            removed++
        }
```

- [ ] **Step 6: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 7: 真机验证（本 Task 的关键断言）**

重装、保持「延长聆听」关闭（单独验证合并效果）、开启诊断，在手环上说：
「今天天气怎么样」（停顿 2 秒）「适合跑步吗」

```powershell
adb logcat | Select-String "合并多段识别|记录识别文本"
```

预期两种可接受结果之一：

- 出现 `合并多段识别 dialogId=... → 今天天气怎么样适合跑步吗` ⇒ 分段拼接生效；

- 只出现一条 `记录识别文本` 且文本已是完整两句 ⇒ 云端本就回传累计全文，`mergeQuery` 的 `b.startsWith(a)` 分支正确避免了重复拼接。

**不可接受结果**：回答文本出现同一句重复两遍 ⇒ 说明 `mergeQuery` 分支判断有误，回到 Step 4 修正。

- [ ] **Step 8: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\hook\WebSocketInterceptor.kt
git commit -m "fix(hook): merge multi-segment recognize results instead of overwriting"
```

***

### Task 9: 设置页「语音聆听时长」区块 ✅ 已交付（commit 1026860，UI 检查待设备）

**Files:**

- Modify: `app/src/main/kotlin/llm/miband/littlewhite/ui/SettingsScreen.kt`

- [ ] **Step 1: 在分组 2（回答模式）之后插入新分组**

定位 [SettingsScreen.kt:L1151-L1157](file:///c:/Users/32732/Desktop/TRAE%20SOLO/mi-band-ai/app/src/main/kotlin/llm/miband/littlewhite/ui/SettingsScreen.kt#L1151-L1157)，把

```kotlin
                }
            }

            // ---------- 分组 3：生成参数 ----------
            item(key = "generationTitle") {
                SmallTitle("生成参数")
            }
```

替换为

```kotlin
                }
            }

            // ---------- 分组 2.5：语音聆听时长 ----------
            item(key = "asrTitle") {
                SmallTitle("语音聆听时长")
            }
            item(key = "asr") {
                var refreshTick by remember { mutableStateOf(0) }
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    key(refreshTick) {
                        var asrExtend by remember { mutableStateOf(config.getAsrExtendEnabled()) }
                        SwitchPreference(
                            title = "延长聆听窗口",
                            summary = "话没说完就不再识别时开启：放大宿主语音引擎的静音判定阈值与录音上限，容忍中途停顿",
                            checked = asrExtend,
                            onCheckedChange = {
                                asrExtend = it
                                config.setAsrExtendEnabled(it)
                            },
                        )
                        if (asrExtend) {
                            var factorIndex by remember {
                                mutableStateOf(
                                    when (config.getAsrExtendFactor()) {
                                        in 0f..1.6f -> 0
                                        in 1.6f..2.6f -> 1
                                        in 2.6f..3.6f -> 2
                                        else -> 3
                                    }
                                )
                            }
                            OverlayDropdownPreference(
                                title = "停顿容忍度",
                                summary = "数值越大越宽容停顿，但回答到达也越慢；默认 2.5×",
                                items = listOf("1.5×（轻微）", "2.5×（推荐）", "3.5×（明显）", "5.0×（激进）"),
                                selectedIndex = factorIndex,
                                onSelectedIndexChange = { index ->
                                    factorIndex = index
                                    config.setAsrExtendFactor(
                                        when (index) { 0 -> 1.5f; 1 -> 2.5f; 2 -> 3.5f; else -> 5.0f }
                                    )
                                },
                            )
                            NumberInputField(
                                label = "单次录音上限（秒）",
                                initialValue = config.getAsrMaxAudioSeconds(),
                                onValueChange = { config.setAsrMaxAudioSeconds(it) },
                            )
                        }
                        var asrMerge by remember { mutableStateOf(config.getAsrMergeSegments()) }
                        SwitchPreference(
                            title = "合并多段识别结果",
                            summary = "一次提问被识别成多段时拼接为完整一句再回答（修复只回答尾句的问题）",
                            checked = asrMerge,
                            onCheckedChange = {
                                asrMerge = it
                                config.setAsrMergeSegments(it)
                            },
                        )
                        var asrDiag by remember { mutableStateOf(config.getAsrDiag()) }
                        SwitchPreference(
                            title = "语音链路诊断日志",
                            summary = "记录一次会话的全部语音协议消息与时长字段，用于排查识别提前结束；排查完建议关闭",
                            checked = asrDiag,
                            onCheckedChange = {
                                asrDiag = it
                                config.setAsrDiag(it)
                            },
                        )
                    }
                }
            }

            // ---------- 分组 3：生成参数 ----------
            item(key = "generationTitle") {
                SmallTitle("生成参数")
            }
```

- [ ] **Step 2: 编译门**

```powershell
.\gradlew assembleDebug
```

预期：`BUILD SUCCESSFUL`。若 `SmallTitle` 未解析，确认沿用同文件既有分组标题写法（`generationTitle` 处已在用同名组件）。

- [ ] **Step 3: 真机 UI 检查**

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell monkey -p llm.miband.littlewhite -c android.intent.category.LAUNCHER 1
```

预期：设置页出现「语音聆听时长」分组；打开「延长聆听窗口」后出现「停顿容忍度」下拉与「单次录音上限」输入框；关闭后二者消失。

- [ ] **Step 4: Commit**

```powershell
git add app\src\main\kotlin\llm\miband\littlewhite\ui\SettingsScreen.kt
git commit -m "feat(ui): add ASR listen-window settings section"
```

***

### Task 10: 混淆规则、Release 构建与验收归档 ✅ 已交付（commit 8455243，Release 构建通过，真机回归待设备）

**Files:**

- Modify: `app/proguard-rules.pro`

- Modify: `docs/reverse-notes.md`、`AGENTS.md`（追加取证结论，不新建文档）

- [ ] **Step 1: 保留新增 Hook 类**

在 `proguard-rules.pro` 中既有 Xposed 入口保留规则附近追加：

```proguard
# 语音聆听延长：反射/Hook 装配的类需保留原名
-keep class llm.miband.littlewhite.hook.AsrTuningHook { *; }
-keep class llm.miband.littlewhite.hook.AsrTuningRules { *; }
-keep class llm.miband.littlewhite.hook.AsrDirectiveRewriter { *; }
-keep class llm.miband.littlewhite.hook.AsrUpstreamRewriter { *; }
-keep class llm.miband.littlewhite.hook.AsrDiagnostics { *; }
```

- [ ] **Step 2: Release 构建（开混淆，必须通过）**

```powershell
.\gradlew assembleRelease
```

预期：`BUILD SUCCESSFUL`。

- [ ] **Step 3: Release 包真机回归（混淆会改写反射目标，必须单独验一次）**

```powershell
adb install -r app\build\outputs\apk\release\app-release.apk
```

回归清单（逐项在日志中确认）：

```powershell
adb logcat | Select-String "ASR-DIAG probe|ASR-DIAG tune|聆听窗口已放大|合并多段识别|回答已替换"
```

- [ ] `ASR-DIAG probe ... APIUtils=true` 仍成立（方案 C 未被混淆破坏）

- [ ] 开启延长后出现至少一条 `ASR-DIAG tune` 或 `聆听窗口已放大`

- [ ] 原有功能不回归：手环提问仍能拿到替换后的 LLM/小爱回答（`回答已替换`）

- [ ] 关闭全部新开关后，行为与改动前一致（回退验证）

- [ ] **Step 4: 把取证结论回写既有文档**

在 `docs/reverse-notes.md` 末尾追加一节「语音聆听窗口取证（2026-09-04）」，逐条记录 Task 3/4 的**实际** `ASR-DIAG` 输出与 G1/G2 判定结果，明确写出：

- `com.mi.health` 是否存在 `AivsConfig` / `Channel` / `ContinuousDialogHelper`；

- 会话中是否出现 `ExpectSpeech` / `StopCapture`，及其字段实际取值；

- 同一 `dialog_id` 是否出现多条 `is_final=true`；

- 四个抓手中哪些被证实有效、哪些被证伪。

在 `AGENTS.md` 的「当前状态」小节追加一行结论（含最终采用的抓手与默认开关值）。

> 若取证显示提前停止由**手环固件**决定（H1：入站无任何聆听类指令、且 `AivsConfig=false`），则在此明确记录"协议层不可控"，并把后续方向记为"RCSP 蓝牙层保持采集"，避免后人重复尝试。

- [ ] **Step 5: Commit**

```powershell
git add app\proguard-rules.pro docs\reverse-notes.md AGENTS.md
git commit -m "docs(asr): record listen-window evidence and adopted levers"
```

***

## 验收标准（用户视角）

计划完成的判据不是"代码写了"，而是：

1. **主判据**：在手环上说一句含 **2 次明显停顿（每次约 1.5–2 秒）** 的长句，`记录识别文本` 日志中的文本**包含全句**，且回答针对全句；
2. **次判据**：同一场景下不再出现"只回答尾句"或"我没听清"类原始 Toast；
3. **回退判据**：全部新开关关闭后，行为与本次改动前逐条一致（含原有 Toast 替换）；
4. **稳定性判据**：连续 20 次提问无一次因新 Hook 导致宿主异常（`adb logcat | Select-String "AndroidRuntime|FATAL"` 无本模块相关栈）。

若 1 无法达成但 2 达成，说明"识别文本已完整、但录音确实被提前掐断"⇒ 属 H1（固件层），按计划转 RCSP 方向另立研究，**不得**用延长等待时间等手段掩盖。

***

## 风险与缓解

| 风险                                                      | 影响         | 缓解                                                                      |
| ------------------------------------------------------- | ---------- | ----------------------------------------------------------------------- |
| `com.mi.health` 未内嵌 `AivsConfig`（`.pentest` 无该产物，属旁证推断） | 抓手 1 失效    | Task 2 探测 + G1 决策门先行证伪，不写死依赖                                            |
| 静音阈值单位误判（采样数 vs 字节 vs 毫秒）                               | 放大过度致会话不结束 | 倍率语义与单位无关 + `SILENCE_CAP=320_000` 绝对上界 + factor 上限 6.0                  |
| `Hook AivsConfig.getInt` 命中高频路径                         | 宿主性能抖动     | 拦截体仅一次 map 查找 + 数值比较；未开启开关时立即 `return@Hooker original`                  |
| 改写 `ExpectSpeech` 后云端/客户端状态不一致                          | 会话异常       | 只放大已存在字段、不新增、不改 `StopCapture`；异常返回 null 原样放行                            |
| 出站 Hook `toJsonString` 被日志等非发送路径复用                      | 误改无关 JSON  | 严格以 `header.namespace/name ∈ {Recognize, DuplexRecognizeStarted}` 为前置条件 |
| 多段合并把两次无关提问揉成一句                                         | 回答跑偏       | `MERGE_WINDOW_MS=8s` 时间窗 + `startsWith/endsWith` 幂等分支                   |
| 混淆后反射目标名被改写导致 Release 失效                                | 线上不可用      | Task 10 Step 1 keep 规则 + Step 3 强制 Release 真机回归                         |
| 小爱 OTA 后 `com.xiaomi.ai.*` 类名变化                         | 抓手整体失效     | 全部 Hook 走 try-catch + 返回 false 降级，最坏退化为改动前行为（符合项目既有"失效自动降级"约定）          |

***

## Self-Review 检查记录

- **Spec 覆盖**：H1–H4 四类根因 → Task 5（H2/H3）、Task 6（H4）、Task 7（H3）、Task 8（跨层兜底）；H1 由 Task 10 Step 4 显式记录为不可控并给出后续方向。诊断（Task 2–4）先于改写，符合"无证据不动手"。

- **占位符扫描**：无 TBD/TODO；所有代码步骤给出完整可编译代码；所有命令给出预期输出。

- **类型一致性**：`getAsrExtendEnabled/getAsrExtendFactor/getAsrMaxAudioSeconds/getAsrMergeSegments/getAsrDiag` 在 Task 1 定义，Task 5–9 调用签名一致；`AsrTuningRules.overrideInt(key, original, factor, maxAudioSeconds)` 与 Task 5 Step 2 调用一致；`AsrDiagnostics.CLASS_AIVS_CONFIG` 在 Task 2 定义、Task 5 引用；`replaceArg(args, stringIndex, body)` 在 Task 6 Step 3 定义并被 Step 2 与 Toast 分支共用；`mergeQuery` 定义于 companion object 并在 Step 3 调用。

- **路径一致性**：所有新增/修改文件均为 `app/src/main/kotlin/llm/miband/littlewhite/...` 完整路径，与既有源码目录结构一致。

***

## 执行记录（2026-12-03，主会话 subagent-driven 落地）

**落地方式**：每 Task 派发一个独立 subagent 实现，主会话两阶段 review（`git show` 逐行读 diff + `--rerun` 编译门独立复跑 + 字节级 LF 自查），全部通过才进下一 Task。10 个 Task 全部交付，共 9 个代码 commit + 1 个文档 commit：

| Task | Commit | 编译门（主会话复跑） | Review 结论 |
| --- | --- | --- | --- |
| 0 基线核验 | —（只读） | `assembleDebug` BUILD SUCCESSFUL | 键字面量/访问器签名与计划一致 |
| 1 配置键 | `6f68cb0` | `--rerun` SUCCESSFUL | 逐字命中，2 文件 87 行纯插入 |
| 2 诊断探针 | `4b3ce5f` | `--rerun` SUCCESSFUL | 逐字命中 + 补 1 行计划漏掉的 `jsonPrimitive` import（见复盘 #1） |
| 3 入站分流 | `fe55a9a` | `--rerun` SUCCESSFUL | 4 处 hunk 逐字命中 |
| 4 出站观测 | `4440214` | `--rerun` SUCCESSFUL | 2 处 hunk 逐字命中 |
| 5 抓手1 | `9a879bd` | `--rerun` SUCCESSFUL | 3 文件 197 行纯插入 |
| 6 抓手2 | `15d59c2` | `--rerun` SUCCESSFUL | 删除行与替换行完全对应，`replaceArg` 落位正确 |
| 7 抓手3 | `00e724e` | `--rerun` SUCCESSFUL | 拦截体重构语义等价 |
| 8 抓手4 | `99f8fc1` | `--rerun` SUCCESSFUL | `mergeQuery` 分支逐字命中，trim 同步清理时间戳 |
| 9 设置页 | `1026860` | `--rerun` SUCCESSFUL | 71 行纯插入，组件全部解析 |
| 10 收尾 | `8455243` | `assembleRelease` SUCCESSFUL（APK 4.87MB） | keep 规则 + 文档回写 |

**真机验证状态**：实施时本机未连接 adb 设备，代码先行落地；随后（2026-12-03 23:19）设备 `6f1adaee`
连接，重打包安装（23:26），开启诊断日志后完成取证（23:29，dlg=8bdfa0c…/83bfde…）。**G1/G2 判定结果**：
抓手 1/2/3 全部证伪（宿主无 `AivsConfig`、无入站 `ExpectSpeech`、出站 `Recognize` payload 为空），
症状确认属 **H1（手环固件本地聆听窗口）**——手环经蓝牙 RCSP 下发 type-3/4 命令掐断会话，
手机 App 侧无协议点可延长。结论已写入 `docs/reverse-notes.md` 第九节。四个抓手代码保留、
自动降级、开关默认关闭，零行为影响；后续方向为 RCSP 蓝牙层研究（见该节）。

**清理（2026-12-03，commit `4f2c3c8`）**：按取证结论删除证伪抓手——`AsrTuningHook.kt`、
`AsrTuningRules.kt`、`AsrDirectiveRewriter.kt`、`AsrUpstreamRewriter.kt` 四文件连同独占接线
（`installToJsonStringHook`、`LISTENING_DIRECTIVES` 分支、`asr_extend_*` 配置键、设置页
「延长聆听窗口」开关、proguard 四行 keep）一并移除；`AsrDiagnostics.kt` 精简为纯时间线 logger
（删除类探测部分）。保留：诊断时间线（`asr_diag`）与多段合并（`mergeQuery`，`asr_merge_segments`）。
`compileDebugKotlin --rerun` 与 `assembleRelease` 均 BUILD SUCCESSFUL。

### 事后复盘（计划自身的问题）

| # | 问题 | 处理 |
| --- | --- | --- |
| 1 | Task 2 计划代码块漏 `import kotlinx.serialization.json.jsonPrimitive`（用到 `jsonPrimitive` 却未导入），照抄必编译失败 | subagent 补 1 行导入后编译通过；属计划笔误，非设计问题 |
| 2 | 计划标注的锚点行号普遍漂移（如 SettingsScreen 实际 L1280 vs 计划 L1151、WebSocketInterceptor 覆盖写入实际 L244 vs 计划 L234） | subagent 按内容定位，全部命中；提示词中已预先给出现状代码块 |
| 3 | Task 8 Step 4 说 mergeQuery 放"extractResultsText 之前"，但该函数是成员函数、companion 才是纯函数归属处 | 落点改为 companion 尾部（DISPATCH_CONFIRM_TEXT 之后），语义等价 |
| 4 | 计划假设有 adb 设备可随时取证；实际实施时无设备 | 真机步骤全部标记"待设备"，取证命令与判定表固化进 reverse-notes 第九节，避免证据缺口被遗忘 |
| 5 | 计划要求每 Task 用 `assembleDebug` 作编译门；主会话改用 `:app:compileDebugKotlin --rerun`（更快且等价，技能坑 #6/#9 的 Windows 原生入口实践） | 全部通过；Task 10 另跑完整 `assembleRelease` 兜底 |
| 6 | 计划假设 H2（宿主本地 VAD）可能是主因；真机+反编译证实宿主 `ContinuousDialogHelper` 是死代码、终止由手环固件发起（**H1**） | 按预案转 RCSP 方向，未造无效抓手；诊断层（Task 2–4）价值兑现——正是它把归属层钉死 |
| 7 | 证伪抓手一度保留（"开关默认关、零成本"），取证确认后用户要求清理 | commit `4f2c3c8` 删除三抓手及独占接线，仅留诊断与多段合并；教训：取证闭环后应尽快清理，避免死代码长期占用 review 注意力 |

