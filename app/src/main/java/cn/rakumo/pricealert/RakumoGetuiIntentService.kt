package cn.rakumo.pricealert

import android.content.Context
import android.util.Log
import com.igexin.sdk.GTIntentService
import com.igexin.sdk.PushManager
import com.igexin.sdk.message.GTCmdMessage
import com.igexin.sdk.message.GTNotificationMessage
import com.igexin.sdk.message.GTTransmitMessage

class RakumoGetuiIntentService : GTIntentService() {
    override fun onReceiveServicePid(context: Context, pid: Int) {
        Log.d(TAG, "Getui service pid=$pid")
    }

    override fun onReceiveClientId(context: Context, clientid: String) {
        Log.i(TAG, "Getui cid received")
        GetuiDeviceRegistrar.saveClientId(context, clientid)
        GetuiDeviceRegistrar.tryRegister(context)
    }

    override fun onReceiveOnlineState(context: Context, online: Boolean) {
        GetuiDeviceRegistrar.saveOnlineState(context, online)
        Log.d(TAG, "Getui online=$online")
    }

    override fun onReceiveMessageData(context: Context, msg: GTTransmitMessage) {
        val taskId = msg.taskId
        val messageId = msg.messageId
        if (taskId != null && messageId != null) {
            PushManager.getInstance().sendFeedbackMessage(context, taskId, messageId, 90001)
        }
        Log.i(TAG, "Getui transmission message received")
    }

    override fun onReceiveCommandResult(context: Context, cmdMessage: GTCmdMessage) {
        Log.d(TAG, "Getui command result: $cmdMessage")
    }

    override fun onNotificationMessageArrived(context: Context, message: GTNotificationMessage) {
        Log.i(TAG, "Getui notification arrived: ${message.title}")
    }

    override fun onNotificationMessageClicked(context: Context, message: GTNotificationMessage) {
        Log.i(TAG, "Getui notification clicked: ${message.title}")
    }

    companion object {
        private const val TAG = "RakumoGetui"
    }
}
