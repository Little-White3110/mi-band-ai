@file:Suppress("unused")

package llm.miband.littlewhite.hook

import llm.miband.littlewhite.config.ConfigStore
import llm.miband.littlewhite.log.LogCollector
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 手环侧（com.mi.health）向 dsh-Go 派发一次任务的客户端。
 * 走 localhost TCP（127.0.0.1:43998，BandDispatchBridge 服务端）。
 *
 * 协议帧与 Bridge.kt 同构：Int 长度前缀 + UTF-8。
 * C->S：magic 帧 -> secret 帧 -> 命令帧("PING"|"ASK") -> （ASK 时）query 帧。
 * S->C：单帧应答："PONG|v1" / "OK|<sessionId 前 8 位>" / "ERR|<错误码>"。
 *
 * 返回原始应答文本（"OK|..." 表示派发成功），任何异常/失败返回 null，
 * 由调用方降级（回退 LlmClient 或放行原始 Toast）。
 */
object DshGoClient {

    private const val TAG = "DshGoClient"

    /** 连接被拒时的重试次数（覆盖 dsh-Go 刚被拉起的窗口）与间隔 */
    private const val CONNECT_RETRIES = 2
    private const val RETRY_INTERVAL_MS = 300L

    /** 成功派发计数（进程内；跨进程持久统计需 ContentProvider 管道，暂以日志为准） */
    @Volatile
    private var dispatchCount = 0

    fun dispatchCount(): Int = dispatchCount

    /** 配置注入（与 LlmClient.init 同构；进程内幂等） */
    @Volatile
    private var config: ConfigStore? = null

    fun init(cfg: ConfigStore) {
        config = cfg
    }

    /**
     * 派发一次任务（ack 模式：只等「任务已进入 agent 收件箱」，不等 agent 完成）。
     *
     * @param query     用户识别文本
     * @param timeoutMs 连接+握手+派发总超时
     * @return 原始应答（"OK|<id>" 成功；"ERR|<...>" 失败但链路通）；链路失败返回 null
     */
    fun ask(query: String, timeoutMs: Int): String? {
        val cfg = config ?: return null
        return try {
            Socket().use { socket ->
                val t = timeoutMs.coerceAtLeast(1000)
                var lastErr: Throwable? = null
                repeat(CONNECT_RETRIES + 1) { attempt ->
                    try {
                        socket.connect(InetSocketAddress("127.0.0.1", BandDispatchBridge.PORT), t)
                        val reply = askOn(socket, cfg.getDshgoSecret(), "ASK", query, t)
                        if (reply != null && reply.startsWith("OK|")) dispatchCount++
                        return@use reply
                    } catch (e: Throwable) {
                        lastErr = e
                        if (attempt < CONNECT_RETRIES) {
                            LogCollector.i(TAG, "连接 dsh-Go 被拒(${e.message})，${RETRY_INTERVAL_MS}ms 后重试 ${attempt + 1}/$CONNECT_RETRIES")
                            Thread.sleep(RETRY_INTERVAL_MS)
                        }
                    }
                }
                LogCollector.w(TAG, "连接 dsh-Go 失败: ${lastErr?.message}")
                null
            }
        } catch (t: Throwable) {
            LogCollector.e(TAG, "派发异常", t)
            null
        }
    }

    /** 连接已建立后的四帧握手 + 命令；返回应答帧文本或 null */
    private fun askOn(
        socket: Socket,
        secret: String,
        command: String,
        query: String,
        timeoutMs: Int,
    ): String? {
        socket.soTimeout = timeoutMs
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        return try {
            writeFrame(output, BandDispatchBridge.MAGIC)
            writeFrame(output, secret)
            writeFrame(output, command)
            if (command == "ASK" || command == "ASKC") writeFrame(output, query)
            readFrame(input)
        } catch (t: Throwable) {
            LogCollector.w(TAG, "握手/读应答失败: ${t.message}")
            null
        }
    }

    /** 设置页探测：返回 "PONG|v1" / "ERR|..." / null（离线） */
    fun ping(): String? {
        val cfg = config ?: return null
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", BandDispatchBridge.PORT), 2000)
                socket.soTimeout = 2000
                askOn(socket, cfg.getDshgoSecret(), "PING", "", 2000)
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 与鲸娘对话一轮（伙伴小屋）：返回 "OK|<清洗后回复>" / "WAIT|<部分>" / "ERR|<码>" / null（离线）。
     * ERR|LIGHT_KEY 表示轻量模式但 Key 不可读，调用方应走模块侧兜底。
     */
    fun askCompanion(query: String, timeoutMs: Int): String? {
        val cfg = config ?: return null
        return try {
            Socket().use { socket ->
                // 完整路径最坏 ~25s（建会话+派发+轮询+visit），放宽客户端超时
                val t = timeoutMs.coerceAtLeast(2000)
                var lastErr: Throwable? = null
                repeat(CONNECT_RETRIES + 1) { attempt ->
                    try {
                        socket.connect(InetSocketAddress("127.0.0.1", BandDispatchBridge.PORT), t)
                        return@use askOn(socket, cfg.getDshgoSecret(), "ASKC", query, t)
                    } catch (e: Throwable) {
                        lastErr = e
                        if (attempt < CONNECT_RETRIES) {
                            LogCollector.i(TAG, "连接 dsh-Go 被拒(${e.message})，${RETRY_INTERVAL_MS}ms 后重试 ${attempt + 1}/$CONNECT_RETRIES")
                            Thread.sleep(RETRY_INTERVAL_MS)
                        }
                    }
                }
                LogCollector.w(TAG, "连接 dsh-Go 失败: ${lastErr?.message}")
                null
            }
        } catch (t: Throwable) {
            LogCollector.e(TAG, "伙伴对话异常", t)
            null
        }
    }

    /** 鲸娘状态快照：返回 "SNAP|valence=..|energy=..|closeness=..|activity=..|thought=.." / "ERR|..." / null */
    fun companionSnapshot(): String? {
        val cfg = config ?: return null
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", BandDispatchBridge.PORT), 2000)
                socket.soTimeout = 3000
                askOn(socket, cfg.getDshgoSecret(), "CSNAP", "", 3000)
            }
        } catch (t: Throwable) {
            null
        }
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
}
