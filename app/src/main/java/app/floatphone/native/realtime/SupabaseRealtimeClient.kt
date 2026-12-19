package app.floatphone.native.realtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * 极简 Supabase Realtime（Phoenix Channels over WebSocket）客户端。
 *
 * 协议要点：
 *  1. 连接 wss://<project>.supabase.co/realtime/v1/websocket?apikey=...&vsn=1.0.0
 *  2. 发 phx_join，payload.config.postgres_changes 声明订阅的表和事件
 *  3. 每 25s 发一次 heartbeat 保活
 *  4. 收到 event=postgres_changes 时从 payload.data.record 取新行
 * 断线后按 1s、2s、4s…（上限 32s）退避重连。
 */
class SupabaseRealtimeClient(
    private val config: RealtimeConfig,
    private val listener: Listener
) {

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onInsert(record: JSONObject)
        fun onLog(message: String)
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ref = AtomicLong(0L)
    private var socket: WebSocket? = null
    private var heartbeatJob: Job? = null

    @Volatile
    private var joinRef: String? = null

    @Volatile
    private var running = false

    @Volatile
    private var retryCount = 0

    fun start() {
        if (running) return
        running = true
        scope.launch { connectLoop() }
    }

    fun stop() {
        running = false
        heartbeatJob?.cancel()
        runCatching { socket?.close(1000, "client stopped") }
        socket = null
        runCatching { httpClient.dispatcher.executorService.shutdown() }
        scope.cancel()
    }

    private suspend fun connectLoop() {
        while (running && scope.isActive) {
            val closed = CompletableDeferred<String>()
            val request = Request.Builder()
                .url(socketUrl())
                .header("apikey", config.apiKey)
                .build()

            val webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    listener.onLog("websocket opened")
                    webSocket.send(joinMessage())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!closed.isCompleted) closed.complete("closed($code) $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onLog("websocket failure: ${t.message}")
                    if (!closed.isCompleted) {
                        closed.complete(t.message ?: t.javaClass.simpleName)
                    }
                }
            })
            socket = webSocket

            val reason = closed.await()

            heartbeatJob?.cancel()
            joinRef = null
            socket = null
            if (!running) break

            listener.onDisconnected(reason)
            retryCount = min(retryCount + 1, 5)
            val backoff = 1_000L shl (retryCount - 1)
            listener.onLog("reconnecting in ${backoff}ms")
            delay(backoff)
        }
    }

    private fun handleMessage(text: String) {
        val event = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (event.optString("event")) {
            "phx_reply" -> {
                // 只有 join 的 ack 才算连上，心跳 ack 直接忽略
                if (event.optString("ref") != joinRef) return
                val payload = event.optJSONObject("payload")
                if (payload?.optString("status") == "ok") {
                    retryCount = 0
                    startHeartbeat()
                    listener.onConnected()
                } else {
                    listener.onLog("join rejected: ${payload?.optJSONObject("response")}")
                }
            }

            "postgres_changes" -> {
                val record = event.optJSONObject("payload")
                    ?.optJSONObject("data")
                    ?.optJSONObject("record")
                if (record != null) {
                    listener.onInsert(record)
                } else {
                    listener.onLog("postgres_changes without record: $text")
                }
            }

            "system" -> listener.onLog("system event: ${event.optJSONObject("payload")}")
            "phx_error" -> listener.onLog("channel error: $text")
            "phx_close" -> listener.onLog("channel closed: $text")
            else -> Unit
        }
    }

    private fun joinMessage(): String {
        val currentRef = nextRef()
        joinRef = currentRef
        val payload = JSONObject().put(
            "config",
            JSONObject()
                .put("broadcast", JSONObject().put("ack", false).put("self", false))
                .put("presence", JSONObject().put("key", ""))
                .put(
                    "postgres_changes",
                    JSONArray().put(
                        JSONObject()
                            .put("event", "INSERT")
                            .put("schema", config.schema)
                            .put("table", config.table)
                    )
                )
        )
        return JSONObject()
            .put("topic", config.topic)
            .put("event", "phx_join")
            .put("payload", payload)
            .put("ref", currentRef)
            .put("join_ref", currentRef)
            .toString()
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && running) {
                delay(HEARTBEAT_INTERVAL_MS)
                val current = socket ?: break
                runCatching {
                    current.send(
                        JSONObject()
                            .put("topic", "phoenix")
                            .put("event", "heartbeat")
                            .put("payload", JSONObject())
                            .put("ref", nextRef())
                            .toString()
                    )
                }.onFailure { listener.onLog("heartbeat failed: ${it.message}") }
            }
        }
    }

    private fun socketUrl(): String {
        val base = config.baseUrl.trim().trimEnd('/')
        val wsBase = when {
            base.startsWith("wss://", true) || base.startsWith("ws://", true) -> base
            base.startsWith("https://", true) -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://", true) -> "ws://" + base.removePrefix("http://")
            else -> "wss://$base"
        }
        val apiKey = URLEncoder.encode(config.apiKey, "UTF-8")
        return "$wsBase/realtime/v1/websocket?apikey=$apiKey&vsn=1.0.0"
    }

    private fun nextRef(): String = ref.incrementAndGet().toString()

    private companion object {
        const val HEARTBEAT_INTERVAL_MS = 25_000L
    }
}
