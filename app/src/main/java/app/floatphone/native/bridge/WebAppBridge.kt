package app.floatphone.native.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import app.floatphone.native.BuildConfig
import app.floatphone.native.data.Message
import app.floatphone.native.data.MessageDao
import app.floatphone.native.data.Setting
import app.floatphone.native.data.SettingDao
import app.floatphone.native.realtime.RealtimeBus
import app.floatphone.native.realtime.RealtimeStatus
import app.floatphone.native.service.NotificationHelper
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 暴露给网页的原生桥，注入名称为 window.FloatNative。
 *
 * 约定：所有方法返回 JSON 字符串，形如 {"ok":true,...} 或 {"ok":false,"error":"..."}，
 * 只有 isIgnoringBatteryOptimizations() 直接返回 Boolean。
 * 所有写库操作都在 JavaBridge 线程上用 runBlocking 执行，保证 JS 能拿到同步返回值。
 */
class WebAppBridge(
    private val context: Context,
    private val messageDao: MessageDao,
    private val settingDao: SettingDao,
    private val allowedHost: String,
    private val pageUrlProvider: () -> String?,
    private val emitToWeb: (String) -> Unit,
    private val requestNotificationPermission: () -> Unit,
    private val startRealtime: () -> Unit,
    private val stopRealtime: () -> Unit,
    private val reloadRealtime: () -> Unit
) {

    // ---------------------------------------------------------------- 基础

    @JavascriptInterface
    fun ping(): String = success {
        JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("host", currentHost() ?: "")
    }

    @JavascriptInterface
    fun getDeviceInfo(): String = success {
        JSONObject()
            .put("platform", "android")
            .put("sdk", Build.VERSION.SDK_INT)
            .put("release", Build.VERSION.RELEASE)
            .put("brand", Build.BRAND)
            .put("model", Build.MODEL)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("packageName", context.packageName)
            .put("notificationsAllowed", NotificationHelper.canPostNotifications(context))
    }

    // ---------------------------------------------------------------- 消息

    @JavascriptInterface
    fun saveMessage(role: String, content: String): String =
        saveMessageWithTime(role, content, System.currentTimeMillis())

    /** created_at 自定义入口，方便网页用服务端时间戳回填历史消息。 */
    @JavascriptInterface
    fun saveMessageWithTime(role: String, content: String, createdAt: Long): String = success {
        require(role.isNotBlank()) { "role 不能为空" }
        require(content.isNotBlank()) { "content 不能为空" }
        val id = runBlocking {
            messageDao.insert(
                Message(role = role.take(32), content = content, createdAt = createdAt)
            )
        }
        JSONObject().put("id", id)
    }

    /** 取最近 limit 条消息，返回时间正序数组。 */
    @JavascriptInterface
    fun getMessages(limit: Int): String = success {
        val size = limit.coerceIn(1, 500)
        val list = runBlocking { messageDao.latest(size) }.asReversed()
        JSONObject()
            .put("count", list.size)
            .put("data", list.toJsonArray())
    }

    /** 增量拉取：id 大于 lastId 的消息。 */
    @JavascriptInterface
    fun getMessagesAfter(lastId: Long, limit: Int): String = success {
        val list = runBlocking { messageDao.after(lastId, limit.coerceIn(1, 500)) }
        JSONObject()
            .put("count", list.size)
            .put("data", list.toJsonArray())
    }

    @JavascriptInterface
    fun countMessages(): String = success {
        JSONObject().put("count", runBlocking { messageDao.count() })
    }

    @JavascriptInterface
    fun deleteMessage(id: Long): String = success {
        JSONObject().put("deleted", runBlocking { messageDao.deleteById(id) })
    }

    @JavascriptInterface
    fun clearMessages(): String = success {
        runBlocking { messageDao.clear() }
        JSONObject().put("cleared", true)
    }

    // ---------------------------------------------------------------- 设置

    @JavascriptInterface
    fun setSetting(key: String, value: String): String = success {
        require(key.isNotBlank()) { "key 不能为空" }
        runBlocking { settingDao.put(Setting(key, value)) }
        // supabase_* 属于连接配置，写入后立即让 Service 重建 WebSocket
        val reloaded = key.startsWith(SUPABASE_KEY_PREFIX)
        if (reloaded) reloadRealtime()
        JSONObject().put("key", key).put("reloaded", reloaded)
    }

    @JavascriptInterface
    fun getSetting(key: String): String = success {
        val value = runBlocking { settingDao.get(key) }
        JSONObject()
            .put("key", key)
            .put("found", value != null)
            .put("value", value ?: "")
    }

    @JavascriptInterface
    fun getAllSettings(): String = success {
        val obj = JSONObject()
        runBlocking { settingDao.all() }.forEach { obj.put(it.key, it.value) }
        JSONObject().put("data", obj)
    }

    @JavascriptInterface
    fun removeSetting(key: String): String = success {
        runBlocking { settingDao.remove(key) }
        val reloaded = key.startsWith(SUPABASE_KEY_PREFIX)
        if (reloaded) reloadRealtime()
        JSONObject().put("key", key).put("removed", true).put("reloaded", reloaded)
    }

    // ---------------------------------------------------------------- 通知 / 服务

    @JavascriptInterface
    fun postNotification(title: String, body: String): String = success {
        NotificationHelper.showMessageNotification(
            context,
            title.ifBlank { "小手机" },
            body
        )
        JSONObject().put("shown", true)
    }

    @JavascriptInterface
    fun requestNotificationPermission(): String = success {
        requestNotificationPermission()
        JSONObject().put("requested", true)
    }

    @JavascriptInterface
    fun startRealtimeService(): String = success {
        startRealtime()
        JSONObject().put("started", true)
    }

    @JavascriptInterface
    fun stopRealtimeService(): String = success {
        stopRealtime()
        JSONObject().put("stopped", true)
    }

    /** 配置改动后重建 WebSocket，不需要杀进程或等系统回收服务。 */
    @JavascriptInterface
    fun reloadRealtimeService(): String = success {
        reloadRealtime()
        JSONObject().put("reloaded", true)
    }

    @JavascriptInterface
    fun getRealtimeStatus(): String = success {
        val json = JSONObject()
        when (val status = RealtimeBus.status.value) {
            is RealtimeStatus.Connected -> json.put("state", "connected")
            is RealtimeStatus.Connecting -> json.put("state", "connecting")
            is RealtimeStatus.Disconnected -> json
                .put("state", "disconnected")
                .put("reason", status.reason)

            is RealtimeStatus.Idle -> json.put("state", "idle")
        }
        json
    }

    /** 主动把一条消息推回网页（例如网页刚恢复前台，需要补发最近一条）。 */
    @JavascriptInterface
    fun pushToWeb(messageJson: String): String = success {
        emitToWeb(messageJson)
        JSONObject().put("pushed", true)
    }

    // ---------------------------------------------------------------- 电池 / 权限

    @JavascriptInterface
    fun isIgnoringBatteryOptimizations(): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    @JavascriptInterface
    fun openBatteryOptimizationSettings(): String = success {
        val requestIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { context.startActivity(requestIntent) }.isSuccess
        if (!opened) {
            openAppSettingsInternal()
        }
        JSONObject().put("opened", true)
    }

    /** 打开应用详情页，用于手动允许“后台活动 / 自启动”。 */
    @JavascriptInterface
    fun openAppSettings(): String = success {
        openAppSettingsInternal()
        JSONObject().put("opened", true)
    }

    // ---------------------------------------------------------------- 内部实现

    private fun openAppSettingsInternal() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun success(block: () -> JSONObject): String {
        if (!isTrustedPage()) {
            return errorJson("当前页面不在白名单 $allowedHost 内，已拒绝调用")
        }
        return runCatching { block().put("ok", true).toString() }
            .getOrElse { errorJson(it.message ?: it.javaClass.simpleName) }
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    private fun isTrustedPage(): Boolean {
        val host = currentHost() ?: return false
        return host == allowedHost || host.endsWith(".$allowedHost")
    }

    private fun currentHost(): String? =
        runCatching { pageUrlProvider()?.let { Uri.parse(it).host } }.getOrNull()

    private fun List<Message>.toJsonArray(): JSONArray {
        val array = JSONArray()
        forEach { message ->
            array.put(
                JSONObject()
                    .put("id", message.id)
                    .put("role", message.role)
                    .put("content", message.content)
                    .put("created_at", message.createdAt)
                    .put("createdAt", message.createdAt)
            )
        }
        return array
    }

    companion object {
        /** window.FloatNative */
        const val JS_NAME = "FloatNative"

        /** 这些前缀的设置项变更后需要重建实时连接 */
        private const val SUPABASE_KEY_PREFIX = "supabase_"
    }
}
