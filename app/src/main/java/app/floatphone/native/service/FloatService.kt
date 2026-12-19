package app.floatphone.native.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import app.floatphone.native.BuildConfig
import app.floatphone.native.R
import app.floatphone.native.data.AppDatabase
import app.floatphone.native.data.Message
import app.floatphone.native.realtime.RealtimeBus
import app.floatphone.native.realtime.RealtimeConfig
import app.floatphone.native.realtime.RealtimeEvent
import app.floatphone.native.realtime.RealtimeStatus
import app.floatphone.native.realtime.SupabaseRealtimeClient
import app.floatphone.native.util.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 前台服务：常驻通知“小手机运行中”，内部用 WebSocket 订阅 Supabase Realtime。
 * 收到 INSERT 后写入 Room、弹系统通知，并通过 RealtimeBus 通知前台页面。
 *
 * 支持三种外部指令：
 *  - 普通启动（start）：未连接时才建立连接，已连接则不做任何事；
 *  - ACTION_RELOAD：重新读取 settings 表里的 Supabase 配置并重建连接（配置热重载）；
 *  - ACTION_STOP：通知栏「停止」按钮，结束服务。
 */
class FloatService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var database: AppDatabase
    private var realtimeClient: SupabaseRealtimeClient? = null
    private var connectJob: Job? = null

    /** 已处理过的远端消息 id 滑动窗口，避免重连补发导致重复入库/重复通知 */
    private val recentRemoteIds = LinkedHashSet<Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.get(this)
        NotificationHelper.ensureChannels(this)
        startForeground(
            NotificationHelper.SERVICE_NOTIFICATION_ID,
            NotificationHelper.serviceNotification(
                this,
                getString(R.string.service_status_connecting)
            )
        )
        RealtimeBus.setStatus(RealtimeStatus.Connecting)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.d(TAG, "stop requested from notification")
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RELOAD -> {
                Log.d(TAG, "reload realtime config")
                restartRealtime()
            }

            else -> {
                // 首次启动或系统 START_STICKY 重启（intent 为 null）
                if (realtimeClient == null && connectJob?.isActive != true) {
                    restartRealtime()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        connectJob?.cancel()
        connectJob = null
        realtimeClient?.stop()
        realtimeClient = null
        RealtimeBus.setStatus(RealtimeStatus.Idle)
        scope.cancel()
        super.onDestroy()
    }

    /** 断开旧连接并按最新配置重连；配置改动后可随时调用。 */
    private fun restartRealtime() {
        connectJob?.cancel()
        realtimeClient?.stop()
        realtimeClient = null

        RealtimeBus.setStatus(RealtimeStatus.Connecting)
        NotificationHelper.updateServiceNotification(
            this,
            getString(R.string.service_status_connecting)
        )
        connectJob = scope.launch { connectRealtime() }
    }

    private suspend fun connectRealtime() {
        val config = loadConfig()
        if (!config.isConfigured) {
            Log.w(TAG, "supabase config missing")
            RealtimeBus.setStatus(RealtimeStatus.Disconnected("未配置 Supabase"))
            NotificationHelper.updateServiceNotification(
                this,
                getString(R.string.service_status_unconfigured)
            )
            return
        }

        realtimeClient = SupabaseRealtimeClient(config, object : SupabaseRealtimeClient.Listener {
            override fun onConnected() {
                Log.i(TAG, "realtime connected: ${config.topic}")
                RealtimeBus.setStatus(RealtimeStatus.Connected)
                NotificationHelper.updateServiceNotification(
                    this@FloatService,
                    getString(R.string.service_status_connected)
                )
            }

            override fun onDisconnected(reason: String) {
                Log.w(TAG, "realtime disconnected: $reason")
                RealtimeBus.setStatus(RealtimeStatus.Disconnected(reason))
                NotificationHelper.updateServiceNotification(
                    this@FloatService,
                    getString(R.string.service_status_reconnecting)
                )
            }

            override fun onInsert(record: JSONObject) {
                scope.launch { persist(record) }
            }

            override fun onLog(message: String) {
                Log.d(TAG, message)
            }
        }).also { it.start() }
    }

    private suspend fun loadConfig(): RealtimeConfig {
        val dao = database.settingDao()
        return RealtimeConfig(
            baseUrl = dao.get(KEY_SUPABASE_URL)?.takeIf { it.isNotBlank() }
                ?: BuildConfig.SUPABASE_URL,
            apiKey = dao.get(KEY_SUPABASE_ANON_KEY)?.takeIf { it.isNotBlank() }
                ?: BuildConfig.SUPABASE_ANON_KEY,
            schema = dao.get(KEY_SUPABASE_SCHEMA)?.takeIf { it.isNotBlank() }
                ?: BuildConfig.SUPABASE_SCHEMA,
            table = dao.get(KEY_SUPABASE_TABLE)?.takeIf { it.isNotBlank() }
                ?: BuildConfig.SUPABASE_TABLE
        )
    }

    private suspend fun persist(record: JSONObject) {
        val role = record.optString("role").ifBlank { "assistant" }
        val content = record.optString("content")
        if (content.isBlank()) {
            Log.d(TAG, "skip empty message: $record")
            return
        }
        val createdAt = TimeUtils.toEpochMillis(record.opt("created_at"))
        val remoteId = record.optLong("id", 0L)

        // 去重 1：同一条远端消息的 id 只处理一次
        if (remoteId > 0 && !markRemoteIdSeen(remoteId)) {
            Log.d(TAG, "duplicate realtime message ignored: remoteId=$remoteId")
            return
        }

        // 去重 2：无远端 id 时，按 role + content + created_at 判重（例如本地回填过的记录）
        val duplicated = runCatching {
            database.messageDao().countSame(role, content, createdAt) > 0
        }.getOrElse {
            Log.e(TAG, "check duplicate failed", it)
            false
        }
        if (duplicated) {
            Log.d(TAG, "message already stored, skipped: role=$role, createdAt=$createdAt")
            return
        }

        val localId = runCatching {
            database.messageDao().insert(
                Message(role = role, content = content, createdAt = createdAt)
            )
        }.getOrElse {
            Log.e(TAG, "insert message failed", it)
            return
        }

        NotificationHelper.showMessageNotification(this, titleFor(role), content)
        RealtimeBus.emitMessage(
            RealtimeEvent(
                localId = localId,
                remoteId = remoteId,
                role = role,
                content = content,
                createdAt = createdAt
            )
        )
        Log.i(TAG, "message persisted localId=$localId remoteId=$remoteId")
    }

    /** 返回 true 表示首次见到该 id；窗口满时淘汰最旧的一条。 */
    private fun markRemoteIdSeen(remoteId: Long): Boolean = synchronized(recentRemoteIds) {
        if (!recentRemoteIds.add(remoteId)) return@synchronized false
        if (recentRemoteIds.size > MAX_REMEMBERED_REMOTE_IDS) {
            val oldest = recentRemoteIds.first()
            recentRemoteIds.remove(oldest)
        }
        true
    }

    private fun titleFor(role: String): String = when (role) {
        "user" -> getString(R.string.message_title_user)
        "assistant" -> getString(R.string.message_title_assistant)
        else -> role
    }

    companion object {
        private const val TAG = "FloatService"
        private const val MAX_REMEMBERED_REMOTE_IDS = 200

        const val ACTION_STOP = "app.floatphone.native.action.STOP"
        const val ACTION_RELOAD = "app.floatphone.native.action.RELOAD"

        /** 网页 / Activity 使用的 Supabase 配置键（存在 settings 表里）。 */
        const val KEY_SUPABASE_URL = "supabase_url"
        const val KEY_SUPABASE_ANON_KEY = "supabase_anon_key"
        const val KEY_SUPABASE_SCHEMA = "supabase_schema"
        const val KEY_SUPABASE_TABLE = "supabase_table"

        fun start(context: Context) {
            val intent = Intent(context, FloatService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.e(TAG, "start foreground service failed", it) }
        }

        /** 改了 Supabase 配置后调用，服务会在不重启进程的情况下重建 WebSocket。 */
        fun reload(context: Context) {
            val intent = Intent(context, FloatService::class.java).setAction(ACTION_RELOAD)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.e(TAG, "reload foreground service failed", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, FloatService::class.java)) }
        }
    }
}
