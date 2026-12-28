# 环上LLM (mi-band-ai)

> 在小米运动健康 App 中拦截小爱 WebSocket 消息，将手环上的回答替换为你选择的来源——外部大模型（默认 DeepSeek），或**手机端超级小爱本身**（零外部 API）。

一个纯 LSPosed（Xposed）Android 模块，注入小米运动健康 App（`com.mi.health`）进程内，让手环上的语音助手从"小爱同学"无缝切换为更强的回答——无需代理、无需证书、无需后台服务。

# 本项目由ai编写，使用本项目即代表你同意并接受存在的风险，使用过程中所产生的任何后果由使用者自行承担。

## ✨ 灵感来源

本项目思路源自酷安用户分享的方案：通过本地 MITM 代理拦截小爱明文流量并转发给 DeepSeek。

[🔗 原帖：手环接入大模型](https://www.coolapk.com/feed/72763393?s=ZDUzZTY1YzY0MGI3NDRnNmE5OGM3YWJ6a1661)

原方案（Termux + mitmproxy）操作繁琐、无法自启、影响全局流量。本模块以 LSPosed 方案在 App 进程内完成注入，开箱即用。

## 🎁 鸣谢

设置页 UI 基于小米 HyperOS 设计语言的 Miuix 构建

[🔗 compose-miuix-ui/miuix](https://github.com/compose-miuix-ui/miuix)

## 🧠 工作原理

1. Hook 小米运动健康 App 的 WebSocket 消息层（多道容错：混淆的 LiteCryptWsClient 主文本层 + OkHttp RealWebSocket 兜底 + 非混淆 APIUtils 稳定兜底）；
2. 拦截小爱语音识别结果 `SpeechRecognizer/RecognizeResult`，缓存为待回答的提问；
3. 当小爱返回 `Template/Toast` 时，将提问转发给「回答来源」获取回答；
4. 改写 Toast 消息的 `payload.text`——**手环上显示的是新回答**，而非小爱原回答。

**回答来源三选一**（设置页开关控制）：

| 来源 | 说明 | 前提 |
|---|---|---|
| **外部 LLM**（默认） | 转发给 DeepSeek 等 OpenAI/Anthropic 兼容服务 | 自备 API Key |
| **手机端小爱 · miclaw** | 经跨进程桥调用手机端超级小爱的 osbot 大模型 | 小米账号已登录（大模型鉴权） |
| **手机端小爱 · fast** | 反射手机端小爱快速模式对话管线，流式捕获回答 | 手机端装有超级小爱，**零外部 API** |

```
你说话 ──▶ 手环 ──▶ 小米运动健康(App) ──▶ 小爱WebSocket(被Hook拦截)
                                              │
              ┌───────────────────────────────┴──────────────────┐
   外部LLM(DeepSeek)   或   经 localhost TCP 桥 ──▶ 手机端超级小爱(miclaw/fast)
              └───────────────────────────────┬──────────────────┘
                修改Toast回复 ◀── 回答回传 ◀────┘
```

## ✨ 特性

- **纯 LSPosed 注入**：无代理、无证书、无后台服务，不干扰宿主
- **回答来源可选**：外部 LLM / 手机端小爱大模型(miclaw) / 手机端小爱快速模式(fast)，`miclaw→fast→原始` 自动回退
- **接入手机端小爱（零外部 API）**：跨进程桥把"手环提问"交给手机端超级小爱处理，fast 档已真机验证**后台可用**
- **双协议路由**：OpenAI 兼容（含 DeepSeek 思考模式）/ Anthropic 双支持，Base URL 可自定义
- **会话记忆**：60s 窗口内连续提问自动续接上下文，也可切换为独立会话
- **多路容错 Hook**：任一拦截层成功即可工作，异常一律放行原消息
- **Miuix 精致设置页**：主题模式 / Monet 动态取色 / 毛玻璃 / 悬浮导航栏，复刻 KernelSU Manager
- **日志**：仅 Debug 提供诊断和日志导出。分享前请检查内容。Release 不保存语音问题摘要。
- **配置实时生效**：跨进程 Remote Preferences，改设置无需重启手环

## 📦 使用前提

| 条件      | 说明                                           |
| ------- | -------------------------------------------- |
| 系统      | 已 Root，且安装 LSPosed（现代 Xposed API ≥ 102）      |
| 手机 App  | 小米运动健康 `com.mi.health`（连接手环/手表的 App）         |
| 手环/手表   | 支持小爱语音助手                                     |
| 手机端小爱（可选） | 超级小爱 `com.miui.voiceassist`，用于 miclaw/fast 档 |
| LLM API（可选） | 任选一家 OpenAI 兼容 / Anthropic 兼容服务（默认 DeepSeek） |

## 🚀 安装使用

1. 在 [Releases](https://github.com/Little-White3110/mi-band-ai/releases) 下载最新 APK（或按下方指引自行构建）；
2. 安装后在 LSPosed 管理器中启用模块，勾选作用域 `小米运动健康`（若要用手端小爱，再勾选 `超级小爱`），重启对应 App；
3. 打开"环上LLM"设置页：
   - **外部 LLM 档**：填入 API Key 与模型参数（默认 DeepSeek），保持「用手端小爱」关闭；
   - **手机端小爱档**：打开「用手端小爱回答」，选引擎 `miclaw(大模型)` 或 `fast(快速)`；
4. 对手环说"小爱同学 + 你的问题"，手环上即为所选来源的回答。

> fast 档说明：手机端小爱的对话管线在**主进程存活**时工作（唤醒一次小爱即可）；同一问题若被重复触发，句末即返回，无需等待完整长回答。

## 🔧 自行构建

要求：JDK 17、Android SDK（platform 37）。

```bash
# Debug 构建（未混淆，可直接安装）
./gradlew assembleDebug

# Release 构建（开启混淆）
./gradlew assembleRelease

# 构建产物输出位置
# app/build/outputs/apk/{debug,release}/
```

### CI/CD

仓库已配置 GitHub Actions 流水线（`.github/workflows/build-apk.yml`）：

- 每次 push / PR 自动构建 Debug + Release APK 并上传为 Artifact；
- 推送 `v*` 标签时只发布验证通过的签名 Release APK。未配置签名时，发布步骤会停止。

## 📁 项目结构

```
mi-band-ai/
├── app/
│   └── src/main/kotlin/llm/miband/littlewhite/
│       ├── MainModule.kt              # Xposed 模块入口（按包名分发两宿主）
│       ├── SettingsActivity.kt        # 设置页 Compose Activity
│       ├── config/                    # 配置键/存储/预设/跨进程统计
│       ├── hook/                      # Hook 核心
│       │   ├── LlmClient.kt           # 外部 LLM（OpenAI/Anthropic）
│       │   ├── MiHealthHook.kt        # com.mi.health WebSocket Hook
│       │   ├── WebSocketInterceptor.kt# 消息处理 + 回答来源回退链
│       │   ├── Bridge.kt              # 跨进程 localhost TCP 桥
│       │   ├── VoiceAssistHook.kt     # 手机端小爱注入入口（server + fast 捕获）
│       │   ├── XiaoaiAgentServer.kt   # miclaw(osbot)/fast 分派 + server
│       │   ├── XiaoaiAgentClient.kt   # 手环侧经桥请求回答
│       │   └── FastXiaoaiEngine.kt    # fast 档注入 + 流式聚合 + 回显过滤 + 清洗
│       ├── log/LogCollector.kt        # 分别在 debug 和 release 源集实现
│       └── ui/                        # Miuix 设置页（4 Tab + 主题页）
├── docs/
│   ├── feasibility_report.md          # KernelSU/LSPosed 方案可行性分析
│   ├── lsposed-dev-guide.md           # LSPosed 模块开发指南
│   ├── reverse-notes.md               # com.mi.health v3.58.0 逆向笔记
│   └── xiaoai_phone_integration_feasibility.md  # 接入手机端小爱可行性分析
└── example/                           # 原 MITM 方案留存（仅参考）
```

## 📄 协议

本项目基于 [MIT License](LICENSE) 开源。

> ⚠️ 免责声明：本项目仅供学习研究，请勿用于任何可能违反小米服务条款的用途。使用造成的一切后果由使用者自行承担。

### OpenCode Go 与第三方接口

在配置页选择外部 LLM，先备份当前设置，再点「使用 OpenCode Go」。这会清空当前密钥并切换到 Go 订阅地址。填写对应工作区的密钥，在关于页测试连接。默认模型为 `deepseek-v4.1-flash`。每段会话使用随机标识，通过 [Go 要求的请求头](https://opencode.ai/docs/console/go/) 传给 OpenCode，不使用设备标识。不会自动回退到普通计费。

自动拼接支持服务根地址、带 `/v1` 的前缀和完整 Chat Completions 或 Messages 地址。特殊路径可关闭拼接。请填写最终 HTTPS 地址，客户端不跟随重定向。切换到其他服务前清空原密钥。API 预设在设置进程使用 Android Keystore 加密，旧预设在读取后迁移。当前生效的跨进程配置仍沿用原有存储机制，授权宿主能读取当前密钥。

Android 13 及以上可在「设置主题」打开「悬浮底部栏」后选择「柔光玻璃底栏」。关闭柔光可恢复原来的玻璃样式。

### Release 签名

本地构建可通过环境变量 `RELEASE_STORE_FILE`（绝对路径）、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 提供签名。未设置文件路径时输出未签名包。切勿将密钥库放入仓库。

标签发布需在 GitHub Actions Secrets 设置 `RELEASE_STORE_BASE64`（密钥库文件的 Base64）以及上述两个密码和别名。仅标签发布任务读取签名信息。更换签名会影响已安装版本的覆盖升级。
