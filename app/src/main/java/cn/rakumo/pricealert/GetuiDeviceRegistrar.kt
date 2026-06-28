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
    private const val KEY_LAST_REGISTERED_AT_MS = "last_registered_at_ms"
    private const val KEY_LAST_HTTP_CODE = "last_http_code"
    private const val KEY_LAST_ERROR = "last_error"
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

    fun status(context: Context): GetuiRegistrationStatus {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val settings = PriceAlertServerSettingsStore(appContext).load()
        val clientId = prefs.getString(KEY_CLIENT_ID, "").orEmpty()
        val token = settings.apiToken.trim()
        val lastRegisteredClientId = prefs.getString(KEY_LAST_REGISTERED_CLIENT_ID, "").orEmpty()
        val lastRegisteredToken = prefs.getString(KEY_LAST_REGISTERED_TOKEN, "").orEmpty()
        return GetuiRegistrationStatus(
            clientId = clientId,
            online = prefs.getBoolean(KEY_ONLINE, false),
            hasApiToken = token.isNotBlank(),
            registeredWithRakumo = clientId.isNotBlank() &&
                token.isNotBlank() &&
                lastRegisteredClientId == clientId &&
                lastRegisteredToken == token,
            lastRegisteredAtMs = prefs.getLong(KEY_LAST_REGISTERED_AT_MS, 0L),
            lastHttpCode = prefs.getInt(KEY_LAST_HTTP_CODE, 0),
            lastError = prefs.getString(KEY_LAST_ERROR, "").orEmpty(),
        )
    }

    fun tryRegister(
        context: Context,
        force: Boolean = false,
        onFinished: ((GetuiRegistrationStatus) -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val clientId = prefs.getString(KEY_CLIENT_ID, "").orEmpty()
        if (clientId.isBlank()) {
            onFinished?.invoke(status(appContext))
            return
        }

        val settings = PriceAlertServerSettingsStore(appContext).load()
        val baseUrl = settings.serverUrl.trim().trimEnd('/')
        val token = settings.apiToken.trim()
        if (baseUrl.isBlank() || token.isBlank()) {
            onFinished?.invoke(status(appContext))
            return
        }

        if (!force &&
            prefs.getString(KEY_LAST_REGISTERED_CLIENT_ID, "") == clientId &&
            prefs.getString(KEY_LAST_REGISTERED_TOKEN, "") == token
        ) {
            onFinished?.invoke(status(appContext))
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
            .url("$baseUrl/apiv1/me/price-alert/push-devices")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    prefs.edit()
                        .putInt(KEY_LAST_HTTP_CODE, 0)
                        .putString(KEY_LAST_ERROR, e.message.orEmpty().ifBlank { e.javaClass.simpleName })
                        .apply()
                    Log.w(TAG, "Getui device registration failed: ${e.message.orEmpty()}")
                    onFinished?.invoke(status(appContext))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            prefs.edit()
                                .putInt(KEY_LAST_HTTP_CODE, it.code)
                                .putString(KEY_LAST_ERROR, it.body?.string().orEmpty().take(200))
                                .apply()
                            Log.w(TAG, "Getui device registration HTTP ${it.code}")
                            onFinished?.invoke(status(appContext))
                            return
                        }
                    }
                    prefs.edit()
                        .putString(KEY_LAST_REGISTERED_CLIENT_ID, clientId)
                        .putString(KEY_LAST_REGISTERED_TOKEN, token)
                        .putLong(KEY_LAST_REGISTERED_AT_MS, System.currentTimeMillis())
                        .putInt(KEY_LAST_HTTP_CODE, 200)
                        .putString(KEY_LAST_ERROR, "")
                        .apply()
                    Log.i(TAG, "Getui device registered")
                    onFinished?.invoke(status(appContext))
                }
            },
        )
    }
}

data class GetuiRegistrationStatus(
    val clientId: String = "",
    val online: Boolean = false,
    val hasApiToken: Boolean = false,
    val registeredWithRakumo: Boolean = false,
    val lastRegisteredAtMs: Long = 0L,
    val lastHttpCode: Int = 0,
    val lastError: String = "",
)
