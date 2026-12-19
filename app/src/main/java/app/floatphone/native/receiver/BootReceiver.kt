package app.floatphone.native.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.floatphone.native.service.FloatService

/**
 * 开机 / 应用更新后恢复前台服务，避免重启手机后后台消息通道彻底消失。
 * 说明：BOOT_COMPLETED 属于 Android 12+ 允许从后台启动前台服务的豁免场景；
 * 用户主动在通知栏点「停止」只会结束当前这一次运行，下次开机仍会恢复。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.d(TAG, "boot event: ${intent.action}, starting FloatService")
                FloatService.start(context)
            }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
