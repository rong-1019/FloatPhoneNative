package app.floatphone.native.realtime

import org.json.JSONObject

/** Supabase Realtime 连接参数。schema/table 决定订阅哪个 Postgres 变更。 */
data class RealtimeConfig(
    val baseUrl: String,
    val apiKey: String,
    val schema: String = "public",
    val table: String = "messages"
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    /** Phoenix 频道 topic，例如 realtime:public:messages */
    val topic: String
        get() = "realtime:$schema:$table"
}

sealed interface RealtimeStatus {
    data object Idle : RealtimeStatus
    data object Connecting : RealtimeStatus
    data object Connected : RealtimeStatus
    data class Disconnected(val reason: String) : RealtimeStatus
}

/** 实时通道收到的消息，会同时写入 Room、弹系统通知、并回传给网页。 */
data class RealtimeEvent(
    val localId: Long,
    val remoteId: Long,
    val role: String,
    val content: String,
    val createdAt: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", localId)
        .put("remote_id", remoteId)
        .put("role", role)
        .put("content", content)
        .put("created_at", createdAt)
        .put("createdAt", createdAt)
        .put("source", "realtime")
}
