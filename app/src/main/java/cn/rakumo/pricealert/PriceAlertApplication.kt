package cn.rakumo.pricealert

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import com.igexin.sdk.IUserLoggerInterface
import com.igexin.sdk.PushManager

class PriceAlertApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PushManager.getInstance().preInit(this)
        PushManager.getInstance().initialize(this)
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            PushManager.getInstance().setDebugLogger(
                this,
                object : IUserLoggerInterface {
                    override fun log(message: String) {
                        Log.d(TAG, message)
                    }
                },
            )
        }
        GetuiDeviceRegistrar.tryRegister(this)
    }

    companion object {
        private const val TAG = "RakumoGetui"
    }
}
