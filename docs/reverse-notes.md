# 小米运动健康 App (com.mi.health v3.58.0) 逆向分析笔记

> 生成时间: 2026-09-02
> 目标: 定位 WebSocket 客户端实现，为 LSPosed Hook 做准备

## 一、包名与版本确认

| 项目 | 值 |
|------|-----|
| 包名 | `com.mi.health` |
| versionName | 3.58.0 |
| versionCode | 358000 |
| minSdkVersion | 26 |
| targetSdkVersion | 35 |
| compileSdkVersion | 35 |
| usesCleartextTraffic | true |

## 二、OkHttp 版本

**版本: 4.10.0**

- 确认方式: `strings` 搜索 classes4.dex 发现 `okhttp/4.10.0`
- OkHttp 完整打包在 APK 中（classes4.dex），非引用外部库
- 代码风格为 Kotlin 风格（`$Companion`、`$connect$1` 等），符合 OkHttp 4.x 特征
- 关键类路径: `okhttp3/internal/ws/RealWebSocket`、`okhttp3/OkHttpClient$Builder` 等

## 三、WebSocket 客户端实现

### 3.1 架构概览

```
┌─────────────────────────────────────────────────────────────┐
│                   App 层                                     │
│  BluetoothAivsService / HuamiAivsService                     │
│  (com.xiaomi.fitness.aivs.*)                                 │
│         │                                                    │
│         ▼                                                    │
│  Engine SDK (com.xiaomi.ai.android.core.Engine)              │
│         │                                                    │
│  ┌──────┴──────┐                                             │
│  │ ConnectionCapabilityImpl  │                                │
│  └──────┬──────┘                                             │
│         │                                                    │
│  ┌──────▼──────────────────────────────────────────────┐     │
│  │  defpackage.nav (WSChannel)  ← 继承 c84             │     │
│  │  - 管理连接生命周期                                  │     │
│  │  - 选择 ws/wss/xmd 协议                              │     │
│  │  - 处理认证头                                        │     │
│  └──────┬──────────────────────────────────────────────┘     │
│         │ 创建 oav 实例并调用 oav.d(url, headers)              │
│  ┌──────▼──────────────────────────────────────────────┐     │
│  │  defpackage.oav (LiteCryptWsClient)                 │     │
│  │  extends okhttp3.WebSocketListener                  │     │
│  │  - 实际的 WebSocket 连接管理                         │     │
│  │  - 消息加密/解密 (zwf 加密器)                         │     │
│  │  - 心跳和重连逻辑                                    │     │
│  └─────────────────────────────────────────────────────┘     │
│         │                                                    │
│         ▼                                                    │
│  okhttp3.OkHttpClient.newWebSocket()                         │
│  + okhttp3.internal.ws.RealWebSocket                        │
└─────────────────────────────────────────────────────────────┘
```

### 3.2 混淆类名映射

| 混淆类名 | 日志标签 | 真实用途 | 所在 DEX |
|---------|---------|---------|---------|
| `defpackage.oav` | `LiteCryptWsClient` | WebSocket 客户端（继承 WebSocketListener） | classes8.dex |
| `defpackage.nav` | `WSChannel` | WebSocket 通道封装 | classes8.dex |
| `defpackage.pwu` | — | 服务端 URL 配置 | classes8.dex |
| `defpackage.c84` | — | 通道基类（nav 的父类） | classes8.dex |
| `defpackage.z11` | — | AivsConfig 配置类 | classes8.dex |
| `defpackage.zwf` | — | 加密器（LiteCrypt） | classes8.dex |
| `defpackage.jne` | — | Instruction + 原始 JSON 包装 | classes8.dex |

### 3.3 oav (LiteCryptWsClient) 关键方法签名

```java
// ---- WebSocketListener 回调 ----
public void onOpen(WebSocket webSocket, Response response)
    // 连接建立成功，发送初始化事件（GlobalConfig）
    // 通过 nav.getListener().onConnected(nav) 通知上层

public void onMessage(WebSocket webSocket, String str)
    // 收到文本消息（核心入口）
    // 1. 解密（如果 zwf 加密器存在）
    // 2. APIUtils.readInstruction(str) → 解析为 Instruction
    // 3. 包装为 jne(instruction, rawJson)
    // 4. nav.getListener().onInstruction(nav, jne) 分发

public void onMessage(WebSocket webSocket, ByteString byteString)
    // 收到二进制消息
    // 解密后 → nav.getListener().onBinaryMessage(nav, byteArray)

public void onClosed(WebSocket webSocket, int i, String str)
public void onClosing(WebSocket webSocket, int i, String str)
public void onFailure(WebSocket webSocket, Throwable th, Response response)

// ---- 发送方法 ----
public boolean c(String str)          // 发送文本消息（加密后发送）
public boolean f(byte[] bArr)         // 发送二进制消息
public boolean d(String str, Map)     // 连接（阻塞模式，带超时等待）
public void a()                       // 关闭连接
```

### 3.4 WebSocket URL 配置

**类**: `defpackage.pwu` 中的 `o()` 方法

```java
// 生产环境 (aivs.env == 0)
wss://speech.ai.xiaomi.com/speech/v1.0/longaccess

// 预览环境 (aivs.env == 1)
wss://speech-preview.ai.xiaomi.com/speech/v1.0/longaccess

// Staging 环境 (aivs.env == 2)
ws://speech-staging.ai.xiaomi.com/speech/v1.0/longaccess

// Preview4Test 环境 (aivs.env == 3)
wss://preview4test-access-speech.ai.xiaomi.com/speech/v1.0/longaccess

// 海外环境 (connection.enable_abroad_url == true)
wss://tw.speech.ai.xiaomi.com/speech/v1.0/longaccess

// 也支持自定义 external_connect_url 覆盖
```

**注意**: `buildConfig()` 方法中 `connection.enable_lite_crypt = false`，且 `buildConfig()` 中 `aivs.env` 默认为 0（生产环境），所以实际连接的是 `wss://speech.ai.xiaomi.com/speech/v1.0/longaccess`。

### 3.5 消息处理链

```
oav.onMessage(WebSocket, String)
  │
  ├─ 解密 (zwf.liteCrypt 解密 → l82.f(zwfVar.l(2, ...), 10))
  │
  ├─ APIUtils.readInstruction(str) → Instruction<?>
  │
  ├─ 包装为 jne(instruction, rawJson)
  │
  ├─ nav.getListener().onInstruction(nav, jne)
  │
  ├─ (通过 Engine SDK 分发到 InstructionCapability)
  │
  ├─ BluetoothInstructionCapabilityImpl (蓝牙设备)
  │   ├── processSpeechRecognizer(instruction)     ← RecognizeResult
  │   │   ├── SpeechRecognizer.RecognizeResult → payload.getResults()
  │   │   └── recognizeResultItem.getText() → 识别文本
  │   ├── processTemplateToast(instruction)        ← Toast 回答文本
  │   │   └── Template.Toast.getText() → 回答文本
  │   └── processTemplateGeneral(instruction)      ← General 回答文本
  │       └── Template.General.getText() → 回答文本
  │
  └── HuamiInstructionCapabilityImpl (华米设备)
      ├── processSpeechRecognizer(instruction)     ← RecognizeResult
      └── 内联处理 Template.Toast (line 398-406)
```

### 3.6 RecognizeResult 处理

**Bluetooth 实现** (`BluetoothInstructionCapabilityImpl.java`):
- 方法: `processSpeechRecognizer(Instruction<?> instruction)` (line 856)
- 从 `SpeechRecognizer.RecognizeResult` 获取 `results` 列表
- 遍历 `results` 获取 `recognizeResultItem.getText()` → 识别文本
- 检查 `recognizeResult.isFinal()` 区分最终/中间结果
- 最终结果通过 `sendAivsInstruction(m21Var)` 发送到设备

**Huami 实现** (`HuamiInstructionCapabilityImpl.java`):
- 方法: `processSpeechRecognizer(Instruction<?> instruction)` (line 166)
- 类似处理逻辑

### 3.7 Toast 回答文本处理

**Bluetooth 实现** (`BluetoothInstructionCapabilityImpl.java`):
- 方法: `processTemplateToast(Instruction<?> instruction)` (line 1274)
- `Template.Toast.getText()` → 回答文本
- 解码后 → `sendAivsInstruction(m21Var)` 发给设备

**Huami 实现** (`HuamiInstructionCapabilityImpl.java`):
- 在 `processTemplateGeneral` 中处理 (line 398-406)
- `Template.General.getText()` 结合 `Template.Toast.getText()` 作为回答文本
- 通过 `sendVoiceCaption(text)` 发送到设备

## 四、SSL Pinning 情况

### 4.1 network_security_config.xml

**文件**: `res/8GD.xml` (资源 ID: `0x7f190015`)

```xml
<network-security-config>
    <base-config cleartextTrafficPermitted="false" />
    <domain-config cleartextTrafficPermitted="true">
        <!-- 允许明文流量的域名白名单，包括: -->
        <domain includeSubdomains="true">access.speech.ai.xiaomi.com</domain>
        <domain includeSubdomains="true">preview4test.access.speech.ai.xiaomi.com</domain>
        <domain includeSubdomains="true">account.xiaomi.com</domain>
        <!-- ... 其他域名 ... -->
    </domain-config>
    <debug-overrides>
        <trust-anchors>
            <certificates src="system" />
            <certificates src="user" />    <!-- 调试模式下信任用户证书，可抓包 -->
        </trust-anchors>
    </debug-overrides>
</network-security-config>
```

**结论: 无证书 Pinning (SSL Pinning 未启用)**

- `network_security_config.xml` 中仅配置了 `trust-anchors`，没有 `pin-set`
- OkHttp 的 `CertificatePinner` 类存在（库自带），但 App 代码未使用
- debug-overrides 信任用户证书，可通过抓包工具（如 Charles/mitmproxy）拦截 HTTPS 流量

## 五、小爱语音模块相关类

### 5.1 核心类

| 类名 | 说明 |
|------|------|
| `com.xiaomi.fitness.aivs.base.BaseAivsService` | 语音服务抽象基类 |
| `com.xiaomi.fitness.aivs.bluetooth.BluetoothAivsService` | 蓝牙设备语音服务实现 |
| `com.xiaomi.fitness.aivs.huami.HuamiAivsService` | 华米设备语音服务实现 |
| `com.xiaomi.fitness.aivs.base.BaseAivsSpeechRecognizerManager` | 语音识别管理器基类 |
| `com.xiaomi.fitness.aivs.bluetooth.BluetoothSpeechRecognizerManager` | 蓝牙语音识别管理器 |
| `com.xiaomi.fitness.aivs.huami.HuamiSpeechRecognizerManager` | 华米语音识别管理器 |
| `com.xiaomi.fitness.aivs.base.BaseEventSession` | 音频事件会话（数据采集线程） |
| `com.xiaomi.fitness.aivs.capability.ConnectionCapabilityImpl` | 连接能力实现 |
| `com.xiaomi.fitness.aivs.capability.ErrorCapabilityImpl` | 错误处理能力实现 |
| `com.xiaomi.fitness.aivs.init.AivsComponent` | AIVS 组件初始化入口 |
| `com.xiaomi.fitness.aivs.bluetooth.BluetoothInstructionCapabilityImpl` | 蓝牙指令处理（含 RecognizeResult / Toast 处理） |
| `com.xiaomi.fitness.aivs.huami.HuamiInstructionCapabilityImpl` | 华米指令处理（含 RecognizeResult / Toast 处理） |
| `com.xiaomi.fitness.aivs.request.AivsRequest` | AIVS 网络请求 |
| `com.xiaomi.fitness.aivs.util.AivsPreferenceSupport` | AIVS 偏好存储 |

### 5.2 SDK 类

| 类名 | 说明 |
|------|------|
| `com.xiaomi.ai.android.core.Engine` | 小米 AI SDK 引擎核心 |
| `com.xiaomi.ai.api.SpeechRecognizer` | 语音识别 API（含 RecognizeResult、ExpectSpeech 等内部类） |
| `com.xiaomi.ai.api.Template` | 模板 API（含 Toast、General、PlayInfo 等内部类） |
| `com.xiaomi.ai.api.common.APIUtils` | 消息工具类（`readInstruction` 解析 JSON） |
| `com.xiaomi.ai.api.Settings` | 设置 API（含 ConnectionChallenge 等） |
| `com.xiaomi.ai.api.AIApiConstants` | API 常量定义 |

## 六、LSPosed Hook 建议

### 方案 A: Hook WebSocket 消息入口（推荐）

**目标**: `defpackage.oav` (LiteCryptWsClient)

```java
// Hook onMessage 文本消息
// 参数: (WebSocket, String)
// 在 onMessage 处理前获取原始 JSON 消息
// 注意: 消息可能经过 LiteCrypt 加密，需确认 connection.enable_lite_crypt 状态
```

**优点**: 在消息进入 Engine SDK 前拦截，可以看到所有消息
**缺点**: 消息可能被 LiteCrypt 加密; 需要处理解密逻辑

### 方案 B: Hook Instruction 处理层（推荐）

**目标**: `BluetoothInstructionCapabilityImpl` 的 `processSpeechRecognizer` 和 `processTemplateToast`

```java
// Hook RecognizeResult 处理
// 方法: processSpeechRecognizer(Instruction<?>)
// target: com.xiaomi.fitness.aivs.bluetooth.BluetoothInstructionCapabilityImpl
// 参数: Instruction → 从 payload 获取 RecognizeResult → results → getText()

// Hook Toast 回答文本处理
// 方法: processTemplateToast(Instruction<?>)
// target: com.xiaomi.fitness.aivs.bluetooth.BluetoothInstructionCapabilityImpl
// 参数: Instruction → payload → Template.Toast → getText()
```

**优点**: 消息已解密，直接获取结构化数据
**缺点**: 需要区分蓝牙/华米两种实现

### 方案 C: Hook APIUtils.readInstruction（通用）

**目标**: `com.xiaomi.ai.api.common.APIUtils.readInstruction(String)`

```java
// 参数: String json
// 返回值: Instruction<?>
// 在返回前检查 instruction.getFullName() 判断消息类型
```

**优点**: 单点 Hook，覆盖所有消息类型
**缺点**: 需要自行解析 JSON 判断类型

### 消息结构验证

**RecognizeResult 消息**:
```json
{
  "header": {
    "namespace": "SpeechRecognizer",
    "name": "RecognizeResult",
    "dialog_id": "..."
  },
  "payload": {
    "is_final": true,
    "results": [{"origin_text": "..."}]
  }
}
```

**Toast 消息**:
```json
{
  "header": {
    "namespace": "Template",
    "name": "Toast",
    "dialog_id": "..."
  },
  "payload": {
    "text": "回答内容"
  }
}
```

## 七、反编译命令记录

```bash
# 1. 解包 APK
jar xf device_mihealth.apk

# 2. 提取 DEX 字符串（用于快速搜索关键词）
dexdump -s classes.dex > classes.strings.txt

# 3. 使用 jadx 反编译特定 DEX（需设置 JADX_CONFIG_DIR 避免沙箱冲突）
set JADX_CONFIG_DIR=temp\jadx_config
set JADX_CACHE_DIR=temp\jadx_cache
jadx --no-res --threads-count 4 -d temp\jadx_classes8 classes8.dex

# 4. 查看 AndroidManifest 和资源文件
aapt2 dump badging device_mihealth.apk
aapt2 dump xmltree device_mihealth.apk --file AndroidManifest.xml

# 5. 查找 network_security_config
aapt2 dump resources device_mihealth.apk | findstr "network_security_config"
aapt2 dump xmltree device_mihealth.apk --file res/8GD.xml
```

## 八、注意事项

1. 所有关键类名都被混淆（`defpackage` 包），但日志标签揭示了真实名称
2. 蓝牙设备（如小米手表）使用 `BluetoothAivsService`，华米设备（如 Amazfit）使用 `HuamiAivsService`
3. WebSocket 使用 `wss://speech.ai.xiaomi.com/speech/v1.0/longaccess`（生产环境）
4. 加密模式 `connection.enable_lite_crypt` 默认为 `false`（明文传输）
5. 认证使用 OAuth 2.0 + client_id/client_secret 模式
6. 应用通过 `debug-overrides` 信任用户证书，HTTPS 抓包不需要额外配置

## 九、语音聆听窗口取证（2026-09-04）

> 实施计划：`docs/superpowers/plans/2026-09-04-asr-listen-window.md`（10 个 Task 全部落地，commit 区间
> `6f68cb0..1026860`）。**真机取证已于 2026-12-03 23:29 完成**（设备 `6f1adaee`，dlg=8bdfa0c…/83bfde…），
> 结论：症状属 **H1（手环固件本地聆听窗口）**，手机 App 侧协议点全部证伪，详见本节末「真机取证结果」。
> 实施过程（2026-12-03 白天）曾因未连接设备而延后真机步骤，先记录工程证据如下。

### 已完成的工程证据

1. **AIVS 键字面量核验**（Task 0，对 `.pentest` 产物 `com/xiaomi/ai/core/AivsConfig.java` 实跑
   Select-String）：`asr.max_audio_seconds`、`asr.minsil`、`asr.minvoice`、`asr.maxvoice`、
   `continuousdialog.head_timeout`、`continuousdialog.pause_timeout`、`continuousdialog.max_segment_num`、
   `continuousdialog.enable_timeout` 全部存在，与 `AsrTuningRules.kt` 常量一致。
2. **访问器签名核验**（Task 0）：`AivsConfig` 存在 `getInt(String)`、`getInt(String,int)`、
   `getBoolean(String)`、`getBoolean(String,boolean)`、`containsKey(String)`，
   `AsrTuningHook` 的三个反射 Hook（getInt/containsKey/getBoolean）签名匹配。
3. **编译门**：每个 Task 交付后主会话以 `.\gradlew :app:compileDebugKotlin --rerun` 独立复跑，
   全部 `BUILD SUCCESSFUL`；Task 10 另跑 `assembleRelease`（含混淆）验证 keep 规则。
4. **配置默认值**（`ConfigKeys.kt`）：`asr_extend_enabled=false`、`asr_extend_factor="2.5"`、
   `asr_max_audio_seconds=60`、`asr_merge_segments=true`、`asr_diag=false`——
   全部新开关默认不改变现有行为。

### 真机取证执行记录（G1/G2 决策门，2026-12-03 已完成，结论见本节末）

按计划，宿主 `com.mi.health` 是否内嵌 `AivsConfig`/`Channel`/`ContinuousDialogHelper`、
会话中是否出现 `ExpectSpeech`/`StopCapture`、同一 `dialog_id` 是否出现多条 `is_final=true`，
须由真机取证判定。执行步骤：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
# 设置页开启「语音链路诊断日志」，重启 com.mi.health
adb logcat | Select-String "ASR-DIAG"
```

判定表（引自计划决策门 G1/G2）：

| 观测结果 | 结论 | 动作 |
| --- | --- | --- |
| `AivsConfig=true` | 抓手 1 可用 | Task 5 已交付（代码在，开关关闭时零影响） |
| `AivsConfig=false` | 宿主未内嵌该 SDK 或已混淆 | 抓手 1 自动降级（`AsrTuningHook.install()` 返回 false），依赖 Task 6/7/8 |
| 出现 `ExpectSpeech` 带时长字段 | 抓手 2 可用 | Task 6 已交付；日志出现「聆听窗口已放大」即生效 |
| 只出现 `StopCapture`、无 `ExpectSpeech` | 停止由云端强制下达 | 抓手 2 空转（开关默认关），主押抓手 4 |
| 同一 `dlg` ≥2 条 `is_final=true` | 多段采集成立 | 抓手 4（`asr_merge_segments` 默认开启）即主修复 |
| 全程无 `ASR-DIAG in` 行 | 入站 Hook 未命中该会话 | 停止本计划，先重做链路归属验证 |

### 四个抓手的落地清单

> **清理记录（2026-12-03，commit `4f2c3c8`）**：抓手 1/2/3 已被真机证伪，代码连同独占接线
> （`installToJsonStringHook`、`LISTENING_DIRECTIVES` 分支、`asr_extend_*` 配置键、设置页
> 「延长聆听窗口」开关）一并删除；`AsrDiagnostics` 精简为纯会话时间线logger；仅保留
> 抓手 4（多段合并，默认开启）与诊断日志开关。下表保留取证判定结论，文件列仅存历史。

| 抓手 | 文件 | 开关 | 真机验证状态 |
| --- | --- | --- | --- |
| 1 改写宿主 AivsConfig 静音阈值/录音上限 | `AsrTuningHook.kt` / `AsrTuningRules.kt` | `asr_extend_enabled` | **证伪**（`AivsConfig=false`，宿主容器为混淆类 `f21` 且消费者死代码） |
| 2 放大入站 ExpectSpeech/ExtendSpeech 时长 | `AsrDirectiveRewriter.kt` | `asr_extend_enabled` | **证伪**（全程无入站 ExpectSpeech） |
| 3 放大出站 Recognize.asr 调参 | `AsrUpstreamRewriter.kt` | `asr_extend_enabled` | **证伪**（出站 Recognize payload 为空） |
| 4 合并同 dialog_id 多段识别文本 | `WebSocketInterceptor.kt`（`mergeQuery`） | `asr_merge_segments`（默认开） | 未触发（两轮会话均单段）；保留为兜底 |

若取证显示提前停止由手环固件决定（H1：入站无任何聆听类指令、且 `AivsConfig=false`），
则协议层不可控，后续方向记为"RCSP 蓝牙层保持采集"，不得用延长等待时间掩盖。

### 真机取证结果（2026-12-03 23:29 补记，dlg=8bdfa0c…/83bfde…）

**probe 输出（多次一致）**：
```
ASR-DIAG probe AivsConfig=false; Channel=false; ContinuousDialogHelper=true; APIUtils=true
```
宿主 `com.mi.health` **未内嵌** `AivsConfig`/`Channel`；`ContinuousDialogHelper` 类存在但经全量源码
检索**无任何构造点（死代码）**——手环蓝牙链路根本不经过它。宿主的 AIVS 配置容器实为混淆类
`defpackage.f21`（单 Map、同键名：`continuousdialog.head_timeout=3`、`pause_timeout=3`、
`max_segment_num=2`、`asr.minsil=50`），但其唯一消费者是死代码，无链路意义。

**会话时间线（dlg=8bdfa0c…，健康对照）**：
```
t=+0ms     out Recognize（payload 空，无 asr 调参可放大）
t=+0ms     in  RecognizeResult is_final=false（流式中间结果）
t=+2692ms  in  RecognizeResult is_final=false
t=+3128ms  in  RecognizeResult is_final=true   ← 云端判"说完了"
t=+3111ms  out StopCapture                      ← 客户端上报
t=+3141ms  Toast 回答已替换 ✓
```
停止识别由**云端 ASR 端点判定**发起（is_final），客户端忠实上报。回答替换链路正常。

**会话时间线（dlg=83bfde…，症状现场）**：
```
t=+0ms     in  RecognizeResult is_final=false（仅碎片）
（2.3 秒后）out ClearSession + Cancel + RecognizeStreamFinished ← 无最终结果、无回答
```
反编译定位终止发起者：`BluetoothSpeechRecognizerManager.receiveAudioCommand`——**手环经蓝牙
RCSP 下发命令**，type=3 → `stopAudioInput`、type=4 → `ClearSession`+`interrupt`+`dialogFinish`，
手机只是忠实中继。`BaseAivsSpeechRecognizerManager`/`BluetoothAivsService` 均无手机侧静音/VAD/
超时逻辑（仅一个 `asr.enable_new_vad` 配置开关，无消费者路径）。

**G1/G2 最终判定**：

| 抓手 | 判定 | 依据 |
| --- | --- | --- |
| 1 AivsConfig 改写 | 证伪 | `AivsConfig=false`；宿主配置容器是混淆类 `f21`，且其唯一消费者 `ContinuousDialogHelper` 是死代码 |
| 2 入站 ExpectSpeech 放大 | 证伪（不适用） | 全程零条入站 ExpectSpeech/ExtendSpeech |
| 3 出站 Recognize.asr 放大 | 证伪 | 出站 Recognize payload 为空（`no-payload`），无 asr/tuning_params 字段 |
| 4 多段合并 | 保留（未触发） | 两轮会话均 0–1 条 is_final=true；仍是不依赖协议假设的兜底，默认开启 |

**结论：症状属 H1（手环固件本地聆听窗口）**——手环在用户停顿时按自身固件计时，超时即下发
type-3/4 命令掐断会话，手机 App 侧（本模块作用域）无任何可延长该窗口的协议点。预案成立：
转 RCSP 蓝牙层研究（手环固件/协议逆向），**不得**以手机侧手段掩盖。本模块既有能力
（回答替换、诊断时间线、多段合并兜底）不受影响。