package app.floatphone.native.realtime

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程内的实时消息总线：
 * - Service 收到 Realtime 消息后 emit，MainActivity 在前台时转交给网页；
 * - status 给 Activity / JS 查询当前连接状态。
 */
object RealtimeBus {

    private val _messages = MutableSharedFlow<RealtimeEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val messages: SharedFlow<RealtimeEvent> = _messages.asSharedFlow()

    private val _status = MutableStateFlow<RealtimeStatus>(RealtimeStatus.Idle)
    val status: StateFlow<RealtimeStatus> = _status.asStateFlow()

    fun emitMessage(event: RealtimeEvent) {
        _messages.tryEmit(event)
    }

    fun setStatus(status: RealtimeStatus) {
        _status.value = status
    }
}
