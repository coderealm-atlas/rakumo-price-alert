package cn.rakumo.pricealert

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.IOException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

object GetuiDeviceRegistrar {
    private const val TAG = "RakumoGetui"
    private const val PREFS = "rakumo-getui-device"
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_ONLINE = "online"
    private const val KEY_LAST_REGISTERED_CLIENT_ID = "last_registered_client_id"
    private const val KEY_LAST_REGISTERED_TOKEN = "last_registered_token"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient()

    fun saveClientId(context: Context, clientId: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLIENT_ID, clientId)
            .apply()
    }

    fun saveOnlineState(context: Context, online: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ONLINE, online)
            .apply()
    }

    fun tryRegister(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val clientId = prefs.getString(KEY_CLIENT_ID, "").orEmpty()
        if (clientId.isBlank()) return

        val settings = PriceAlertServerSettingsStore(appContext).load()
        val baseUrl = settings.serverUrl.trim().trimEnd('/')
        val token = settings.apiToken.trim()
        if (baseUrl.isBlank() || token.isBlank()) return

        if (
            prefs.getString(KEY_LAST_REGISTERED_CLIENT_ID, "") == clientId &&
            prefs.getString(KEY_LAST_REGISTERED_TOKEN, "") == token
        ) {
            return
        }

        val body = JSONObject()
            .put("provider", "getui")
            .put("platform", "android")
            .put("package_name", appContext.packageName)
            .put("client_id", clientId)
            .put("manufacturer", Build.MANUFACTURER.orEmpty())
            .put("model", Build.MODEL.orEmpty())
            .put("sdk_int", Build.VERSION.SDK_INT)

        val request = Request.Builder()
            .url("$baseUrl/api/push-devices")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.w(TAG, "Getui device registration failed: ${e.message.orEmpty()}")
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            Log.w(TAG, "Getui device registration HTTP ${it.code}")
                            return
                        }
                    }
                    prefs.edit()
                        .putString(KEY_LAST_REGISTERED_CLIENT_ID, clientId)
                        .putString(KEY_LAST_REGISTERED_TOKEN, token)
                        .apply()
                    Log.i(TAG, "Getui device registered")
                }
            },
        )
    }
}
