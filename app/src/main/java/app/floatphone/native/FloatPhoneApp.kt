package app.floatphone.native

import android.app.Application
import app.floatphone.native.service.NotificationHelper

class FloatPhoneApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 提前建好通知渠道，Service 启动时无需等待
        NotificationHelper.ensureChannels(this)
    }
}
