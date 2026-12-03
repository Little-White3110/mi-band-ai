@file:Suppress("unused")

package llm.miband.littlewhite.hook

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import llm.miband.littlewhite.config.ConfigStore
import llm.miband.littlewhite.log.LogCollector
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * dsh-Go（io.github.ccch1mneyyy.dsh_app）进程注入入口 —— 手环语音派发手机 Agent 的服务端侧。
 *
 * 背景：dsh-Go release 构建的 R8 会混淆自有类名（proguard 只保留 phone.background 等
 * 特定包），RuntimeController/DshProcess 均会被改名，故不 hook 混淆类，而是 hook
 * 平台类 java.io.BufferedReader#readLine —— 引擎 stdout 里打印的 token URL 行
 * （`dsh web: http://127.0.0.1:3080/?token=...`）由 dsh-Go 自己的 pump 线程用
 * BufferedReader 读取，捕获该行即可拿到 (baseUrl, token)，全程不依赖任何混淆类名。
 *
 * 拿到 token 后在本进程起一个 localhost TCP 服务（BandDispatchBridge），
 * com.mi.health 侧的 DshGoClient 连上来派发任务：token 换 cookie ->
 * session/create（或复用缓存会话）-> session/prompt，秒级 ack，不等 agent 完成。
 */
class DshGoHook(
    private val module: XposedModule,
    private val config: ConfigStore,
    private val classLoader: ClassLoader,
) {
    private val tag = "DshGoHook"

    fun install() {
        runCatching {
            // 平台类，免疫 R8 混淆；只要 dsh web 还把 token 打印到 stdout 就有效
            val readerClass = Class.forName("java.io.BufferedReader")
            val readLine = readerClass.getDeclaredMethod("readLine")
            module.hook(readLine)
                .setPriority(100)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(XposedInterface.Hooker { chain ->
                    val line = chain.proceed() as? String
                    if (line != null) captureTokenLine(line)
                    line
                })
            LogCollector.i(tag, "BufferedReader.readLine 捕获已安装（dsh-Go 进程）")
        }.onFailure {
            LogCollector.e(tag, "安装 BufferedReader hook 失败", it)
        }
    }

    /**
     * 匹配 dsh-Go 引擎 stdout 的就绪行：`dsh web: http://127.0.0.1:3080/?token=...`。
     * 正则沿用 dsh-Go 自身的 TOKEN_URL 形态。
     */
    private fun captureTokenLine(line: String) {
        val match = TOKEN_URL.find(line) ?: return
        val url = match.value
        val token = TOKEN_PARAM.find(url)?.groupValues?.get(1) ?: return
        val base = runCatching {
            val u = URL(url)
            "http://${u.host}:${u.port}"
        }.getOrNull() ?: return
        BandDispatchBridge.capture(base, token)
    }

    private companion object {
        val TOKEN_URL = Regex("""https?://\S*[?&]token=[A-Za-z0-9._~%+-]+""")
        val TOKEN_PARAM = Regex("""[?&]token=([A-Za-z0-9._~%+-]+)""")
    }
}

/**
 * dsh-Go 进程内的派发桥服务端。
 *
 * 帧协议（与 Bridge.kt 同构）：先写 Int(字节数)，再写该长度 UTF-8 字节。
 * C->S：magic 帧 -> secret 帧 -> 命令帧("PING"|"ASK") -> （ASK 时）query 帧。
 * S->C：单帧应答："PONG|v1" / "OK|<sessionId 前 8 位>" / "ERR|<错误码>"。
 */
object BandDispatchBridge {

    private const val TAG = "BandDispatchBridge"

    /** 监听端口（高位端口，避开 43997 voiceassist 桥） */
    const val PORT = 43998

    /** 握手口令（与服务端/客户端内置同一常量，非安全边界，仅防误连） */
    const val MAGIC = "R1ng0nLLM-DSHGO-BRIDGE-v1"

    private val tokenUrl = AtomicRef<String?>(null)
    private val token = AtomicRef<String?>(null)
    private val cookie = AtomicRef<String?>(null)
    /** 会话缓存：token -> sessionId（引擎重启 token 变化即失效重建） */
    private val sessionCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var server: ServerSocket? = null

    /** 捕获到新 token：记录并确保服务端已启动；token 变化时清 cookie/会话缓存 */
    @Synchronized
    fun capture(baseUrl: String, newToken: String) {
        val old = token.get()
        if (old == newToken && server != null) {
            // 同 token 重复捕获（重启 pump）：仅刷新 baseUrl
            tokenUrl.set(baseUrl)
            return
        }
        LogCollector.i(TAG, "捕获引擎就绪: $baseUrl (token=${newToken.take(6)}…)")
        tokenUrl.set(baseUrl)
        token.set(newToken)
        cookie.set(null)
        sessionCache.clear()
        ensureServer()
    }

    /** 幂等启动 TCP 服务端；端口被同 app 其它进程占用时静默放弃 */
    private fun ensureServer() {
        if (server != null) return
        runCatching {
            val srv = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
            server = srv
            LogCollector.i(TAG, "派发桥服务端已启动 127.0.0.1:$PORT")
            Thread({
                while (!srv.isClosed) {
                    try {
                        val client = srv.accept()
                        Thread({
                            try {
                                handle(client)
                            } catch (t: Throwable) {
                                LogCollector.w(TAG, "连接处理异常: ${t.message}")
                            } finally {
                                runCatching { client.close() }
                            }
                        }, "BandDispatch-Handle").apply { isDaemon = true }.start()
                    } catch (t: Throwable) {
                        if (!srv.isClosed) LogCollector.w(TAG, "accept 异常: ${t.message}")
                    }
                }
            }, "BandDispatch-Accept").apply { isDaemon = true }.start()
        }.onFailure {
            server = null
            LogCollector.w(TAG, "端口 $PORT 绑定失败（可能同 app 其它进程已起服务）: ${it.message}")
        }
    }

    /** 处理一条连接：四帧握手 + 命令分派；任何异常回 ERR 帧而非中断连接 */
    private fun handle(socket: Socket) {
        // ASKC 全链路（建会话+派发+轮询+visit）可能超过 10s，放宽到 30s
        socket.soTimeout = 30_000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        try {
            if (readFrame(input) != MAGIC) return reply(output, "ERR|BAD_FRAME")
            val secret = readFrame(input)
            if (secret != MAGIC_SECRET) {
                LogCollector.w(TAG, "握手密钥不匹配，拒绝连接")
                return reply(output, "ERR|SECRET_REJECTED")
            }
            val command = readFrame(input)
            when (command) {
                "PING" -> reply(output, "PONG|v1")
                "ASK" -> {
                    val query = readFrame(input)
                    if (query.isBlank()) return reply(output, "ERR|BAD_ARGS")
                    reply(output, dispatch(query))
                }
                "ASKC" -> {
                    val query = readFrame(input)
                    if (query.isBlank()) return reply(output, "ERR|BAD_ARGS")
                    reply(output, companionDispatch(query))
                }
                "CSNAP" -> reply(output, companionSnapshot())
                else -> reply(output, "ERR|BAD_FRAME")
            }
        } catch (t: Throwable) {
            runCatching { reply(output, "ERR|IO_ERROR") }
            LogCollector.w(TAG, "连接处理失败: ${t.message}")
        }
    }

    /** 派发一次任务：cookie -> 会话 -> prompt；返回 OK|id 或 ERR|code */
    private fun dispatch(query: String): String {
        val base = tokenUrl.get() ?: return "ERR|NO_TOKEN"
        val tk = token.get() ?: return "ERR|NO_TOKEN"
        return runCatching {
            val cookieHeader = ensureCookie(base, tk)
            val sessionId = ensureSession(base, cookieHeader, tk)
            rpc(base, cookieHeader, "session/prompt", JSONObject().apply {
                put("request", JSONObject().apply {
                    put("requestId", UUID.randomUUID().toString())
                    put("sessionId", sessionId)
                    put("mode", "queue")
                    put("content", JSONArray().put(JSONObject().put("type", "text").put("text", query)))
                })
            })
            "OK|${sessionId.take(8)}"
        }.getOrElse {
            LogCollector.w(TAG, "派发失败: ${it.message}")
            "ERR|PROMPT_FAIL|${it.message?.take(120)}"
        }
    }

    // ==================== 伙伴小屋（鲸娘语音接入） ====================

    /** 伙伴会话缓存：查询到的已有伙伴 sessionId（复用，不自己创建） */
    private val companionSessionCache = ConcurrentHashMap<String, String>()
    private val findCompanionSessionCacheKey = "companion_session"

    /**
     * 与鲸娘对话（通用适配，模式细节全部收敛在 dsh-Go 侧）：
     * 统一走引擎会话路径；引擎未运行（轻量模式常态）时返回 ERR|NO_TOKEN，
     * 由模块侧 LlmClient + 内置鲸娘人设兜底。不读 dsh-Go 的加密存储。
     */
    private fun companionDispatch(query: String): String {
        LogCollector.i(TAG, "伙伴对话入口 query=${query.take(40)}")
        return fullModeDispatch(query).ifEmpty { "ERR|NO_TOKEN" }
    }

    /** 完整路径：查询已有伙伴会话 -> prompt -> 读文件回读 assistant 回复 */
    private fun fullModeDispatch(query: String): String {
        val base = tokenUrl.get() ?: return "ERR|NO_TOKEN"
        val tk = token.get() ?: return "ERR|NO_TOKEN"
        return runCatching {
            val cookieHeader = ensureCookie(base, tk)
            // 查询已有伙伴会话（不自己创建，复用 dsh-Go 伙伴小屋里的会话）
            val sessionId = findCompanionSession(base, cookieHeader)
                ?: return "ERR|NO_COMPANION_SESSION"
            val reqId = UUID.randomUUID().toString()
            rpc(base, cookieHeader, "session/prompt", JSONObject().apply {
                put("request", JSONObject().apply {
                    put("requestId", reqId)
                    put("sessionId", sessionId)
                    put("mode", "queue")
                    put("content", JSONArray().put(JSONObject().put("type", "text").put("text", query)))
                })
            })
            LogCollector.i(TAG, "伙伴 prompt 已提交 session=$sessionId")
            // best-effort 状态联动
            runCatching { visitEvent(base, cookieHeader) }
            // 从文件系统读取 assistant 回复（dsh 引擎把会话事件持久化到文件）
            val reply = readReplyViaProjections(base, cookieHeader, sessionId)
            LogCollector.i(TAG, "伙伴回复 file=${if (reply.isBlank()) "空" else reply.take(40)}")
            when {
                reply.isBlank() -> "WAIT|"
                else -> "OK|${cleanCompanionText(reply)}"
            }
        }.getOrElse {
            LogCollector.w(TAG, "伙伴完整模式失败: ${it.message}")
            "ERR|COMPANION_FAIL|${it.message?.take(100)}"
        }
    }

    /** 通过 session/projections RPC 读取鲸娘回复（turnOutline[].response） */
    private fun readReplyViaProjections(base: String, cookieHeader: String, sessionId: String): String {
        val deadline = System.currentTimeMillis() + 15000L
        var found = ""
        while (System.currentTimeMillis() < deadline && found.isBlank()) {
            found = runCatching {
                val resp = rpc(base, cookieHeader, "session/projections", JSONObject().apply {
                    put("request", JSONObject().apply {
                        put("sessionId", sessionId)
                    })
                })
                val values = resp.optJSONObject("values") ?: return@runCatching ""
                val turnOutline = values.optJSONArray("turnOutline") ?: return@runCatching ""
                for (i in turnOutline.length() - 1 downTo 0) {
                    val turn = turnOutline.optJSONObject(i) ?: continue
                    val response = turn.optString("response")
                    if (response.isNotBlank()) return@runCatching response
                }
                ""
            }.getOrDefault("")
            if (found.isBlank()) {
                try { Thread.sleep(500) } catch (_: Throwable) {}
            }
        }
        return found
    }

    /** 查询已有伙伴会话（不自己创建，复用 dsh-Go 伙伴小屋里的会话） */
    private fun findCompanionSession(base: String, cookieHeader: String): String? {
        companionSessionCache[findCompanionSessionCacheKey]?.let { return it }
        val sid = runCatching {
            LogCollector.i(TAG, "查询 session/list ...")
            // session/list 的 args 是 {_request: {}}（注意下划线前缀）
            val resp = rpc(base, cookieHeader, "session/list", JSONObject().apply {
                put("_request", JSONObject())
            })
            LogCollector.i(TAG, "session/list 响应: ${resp.toString().take(300)}")
            val items = resp.optJSONArray("items") ?: JSONArray()
            LogCollector.i(TAG, "session/list items=${items.length()}")
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val sid = item.optString("sessionId")
                if (sid.isBlank()) continue
                // agentPreset 在 projections.values.agentPreset（不是 projections.agentPreset）
                val projections = item.optJSONObject("projections")
                val values = projections?.optJSONObject("values")
                val preset = values?.optString("agentPreset") ?: ""
                LogCollector.i(TAG, "  session[$i] sid=$sid preset=$preset")
                if (preset == "dsh-go-companion-full" || preset == "dsh-go-companion") {
                    LogCollector.i(TAG, "找到伙伴会话 $sid preset=$preset")
                    return sid
                }
            }
            null
        }.onFailure {
            LogCollector.w(TAG, "session/list 查询失败: ${it.message}")
        }.getOrNull()
        if (sid != null) {
            companionSessionCache[findCompanionSessionCacheKey] = sid
        }
        return sid
    }

    /** best-effort：向主机记录 visit 事件（心情/亲近度联动；失败静默） */
    private fun visitEvent(base: String, cookieHeader: String) {
        runCatching {
            val snap = httpGet(base, "/dsh-go/v1/companion", cookieHeader)
            val snapJson = JSONObject(snap)
            val storeId = snapJson.optString("storeId")
            val revision = snapJson.optInt("revision")
            if (storeId.isBlank() || revision <= 0) return@runCatching
            httpPost(base, "/dsh-go/v1/companion/events", cookieHeader, JSONObject().apply {
                put("storeId", storeId)
                put("expectedRevision", revision)
                put("type", "visit")
            })
            LogCollector.i(TAG, "visit 事件已记录 storeId=${storeId.take(8)}")
        }.onFailure {
            LogCollector.i(TAG, "visit 事件跳过: ${it.message}")
        }
    }

    /** 伙伴状态快照（CSNAP）：引擎会话路径的状态（轻量模式状态由 dsh-Go 侧自管，不读） */
    private fun companionSnapshot(): String {
        val base = tokenUrl.get() ?: return "ERR|NO_TOKEN"
        val tk = token.get() ?: return "ERR|NO_TOKEN"
        return runCatching {
            val cookieHeader = ensureCookie(base, tk)
            val snap = JSONObject(httpGet(base, "/dsh-go/v1/companion", cookieHeader))
            val state = snap.optJSONObject("state") ?: JSONObject()
            val fmt = { key: String, fallback: Double ->
                String.format("%.2f", state.optDouble(key, fallback))
            }
            "SNAP|valence=${fmt("valence", 0.25)}|energy=${fmt("energy", 0.75)}" +
                "|closeness=${fmt("closeness", 0.0)}|activity=${state.optString("activity", "idle")}" +
                "|thought=${state.optString("thought", "")}"
        }.getOrElse {
            LogCollector.w(TAG, "状态快照失败: ${it.message}")
            "ERR|SNAP_FAIL"
        }
    }

    /** 清洗鲸娘回复：剥旁白行、剥舞台标记、折叠空白、截断 */
    private fun cleanCompanionText(text: String, maxChars: Int = 100): String {
        var t = text
        // 旁白行 〔…〕（整行移除）
        t = NARRATION_LINE.replace(t, "")
        // 舞台标记 *…*
        t = STAGE_MARK.replace(t, "")
        // 折叠空白
        t = t.replace(Regex("\\s+"), " ").trim()
        return if (t.length > maxChars) t.substring(0, maxChars) else t
    }

    /** 从事件/消息 JSON 中宽容提取 assistant 文本 */
    private fun extractAssistantText(json: String): String = runCatching {
        val obj = JSONObject(json)
        var text = ""
        val role = obj.optString("role")
        if (role == "assistant") {
            text = obj.optString("text")
                .ifBlank { obj.optString("content") }
                .ifBlank { obj.optString("delta") }
        } else {
            // 事件信封：data 里找
            val data = obj.optJSONObject("data")
            if (data != null && data.optString("role") == "assistant") {
                text = data.optString("text").ifBlank { data.optString("content") }
            }
        }
        text
    }.getOrDefault("")

    /** 通用 GET（带 cookie），返回响应体文本；失败抛异常 */
    private fun httpGet(base: String, path: String, cookieHeader: String): String = runCatching {
        val url = URL("$base$path")
        (url.openConnection() as HttpURLConnection).run {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
            setRequestProperty("Cookie", cookieHeader)
            val code = responseCode
            if (code !in 200..299) error("HTTP $code")
            getInputStream().bufferedReader().use { it.readText() }
        }
    }.getOrThrow()

    /** 通用 POST JSON（带 cookie），返回响应体文本 */
    private fun httpPost(base: String, path: String, cookieHeader: String, body: JSONObject): String = runCatching {
        val url = URL("$base$path")
        (url.openConnection() as HttpURLConnection).run {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 3000
            readTimeout = 3000
            setRequestProperty("Cookie", cookieHeader)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            getOutputStream().use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = responseCode
            if (code !in 200..299) error("HTTP $code")
            getInputStream().bufferedReader().use { it.readText() }
        }
    }.getOrThrow()

    /** token 换 cookie（进程内缓存；401 时清缓存重试一次在 ensureCookie 内处理） */
    private fun ensureCookie(base: String, tk: String): String {
        cookie.get()?.let { return it }
        return mintCookie(base, tk).also {
            if (it.isNotBlank()) cookie.set(it)
        }
    }

    private fun mintCookie(base: String, tk: String): String = runCatching {
        val url = URL("$base/?token=$tk")
        (url.openConnection() as HttpURLConnection).run {
            instanceFollowRedirects = false
            connectTimeout = 3000
            readTimeout = 3000
            val code = responseCode
            if (code != 303 && code != 302) {
                LogCollector.w(TAG, "换 cookie 失败 HTTP $code")
                return@run ""
            }
            val raw = getHeaderField("Set-Cookie") ?: ""
            val first = raw.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq <= 0 || !first.startsWith("dsh-auth-")) {
                LogCollector.w(TAG, "Set-Cookie 形态异常: ${first.take(40)}")
                return@run ""
            }
            first
        }
    }.getOrNull().orEmpty()

    /** 会话缓存（按 token），缺失时 session/create */
    private fun ensureSession(base: String, cookieHeader: String, tk: String): String =
        sessionCache[tk] ?: run {
            // rpc() 已解包 result.value，响应体即 {sessionId: "..."}
            val sid = rpc(base, cookieHeader, "session/create", JSONObject().apply {
                put("request", JSONObject())
            }).optString("sessionId")
                .takeIf { it.isNotBlank() } ?: error("session/create 无 sessionId")
            sessionCache[tk] = sid
            LogCollector.i(TAG, "已创建派发会话 $sid")
            sid
        }

    /**
     * 一次 RPC：POST {base}/api/{method}，信封
     * {type:"client-request",rpcId,method,payload:{args:{...}}}（args 必须是单层纯对象）。
     * 响应 {type:"server-response",result:{ok,value}}；业务失败抛异常由调用方降级。
     */
    private fun rpc(base: String, cookieHeader: String, method: String, payload: JSONObject): JSONObject {
        val body = JSONObject().apply {
            put("type", "client-request")
            put("rpcId", UUID.randomUUID().toString())
            put("method", method)
            put("payload", JSONObject().put("args", payload))
        }.toString()
        val url = URL("$base/api/$method")
        return (url.openConnection() as HttpURLConnection).run {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("Cookie", cookieHeader)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            getOutputStream().use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = responseCode
            val text = if (code in 200..299) {
                getInputStream().bufferedReader().use { it.readText() }
            } else {
                LogCollector.w(TAG, "$method HTTP $code")
                error("$method HTTP $code")
            }
            JSONObject(text).getJSONObject("result").apply {
                if (!optBoolean("ok", false)) {
                    val err = optJSONObject("error")
                    error("$method 业务失败: ${err?.optString("code") ?: "?"} ${err?.optString("message") ?: ""}")
                }
            }.optJSONObject("value") ?: JSONObject()
        }
    }

    private fun reply(output: DataOutputStream, text: String) {
        writeFrame(output, text)
    }

    private fun readFrame(input: DataInputStream): String {
        val len = input.readInt()
        require(len in 0..(4 * 1024 * 1024)) { "帧长度非法: $len" }
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeFrame(out: DataOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    /** 握手密钥：与 mi-band-ai 侧 ConfigKeys.DEFAULT_DSHGO_SECRET 一致 */
    private const val MAGIC_SECRET = "R1ng0nLLM-DSHGO-2026*Secret"

    // 鲸娘旁白行 〔…〕 与舞台标记 *…*
    private val NARRATION_LINE = Regex("""〔[^〕]*〕[^\n]*\n?""")
    private val STAGE_MARK = Regex("""\*[^*\n]+\*""")

    private class AtomicRef<T>(initial: T) {
        @Volatile
        private var value: T = initial
        fun get(): T = value
        fun set(v: T) { value = v }
    }
}
