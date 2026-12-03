@file:Suppress("unused")

package llm.miband.littlewhite.hook

import android.content.Context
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
        socket.soTimeout = 10_000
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

    private class AtomicRef<T>(initial: T) {
        @Volatile
        private var value: T = initial
        fun get(): T = value
        fun set(v: T) { value = v }
    }
}
