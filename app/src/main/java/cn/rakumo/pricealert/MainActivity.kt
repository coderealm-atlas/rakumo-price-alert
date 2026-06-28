package cn.rakumo.pricealert

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.text.DecimalFormat
import java.io.IOException
import java.util.Locale
import java.util.Timer
import java.util.TimerTask
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<PriceAlertViewModel>()

    override fun onResume() {
        super.onResume()
        viewModel.refreshBatteryOptimizationState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val notificationPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) {}
            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
                PriceAlertApp(
                    state = uiState,
                    onServerUrlChange = viewModel::updateServerUrlText,
                    onServerTokenChange = viewModel::updateServerTokenText,
                    onServerEmailChange = viewModel::updateServerEmailText,
                    onServerCodeChange = viewModel::updateServerCodeText,
                    onServerRequestCode = viewModel::serverRequestLoginCode,
                    onServerVerifyCode = viewModel::serverVerifyLoginCode,
                    onServerLogout = viewModel::serverLogout,
                    onServerRefresh = viewModel::refreshServerState,
                    onServerEnable = viewModel::serverEnable,
                    onServerDisable = viewModel::serverDisable,
                    onServerAck = viewModel::serverAck,
                    onServerTestNotify = viewModel::serverTestNotify,
                    onAlertModeChange = viewModel::updateAlertMode,
                onThresholdChange = viewModel::updateThresholdText,
                onWindowMinutesChange = viewModel::updateWindowMinutesText,
                onReversalChange = viewModel::updateReversalText,
                onSoundChange = viewModel::updateSoundEnabled,
                onVibrationChange = viewModel::updateVibrationEnabled,
                onMonitoringChange = viewModel::setMonitoringEnabled,
                onResetBaseline = viewModel::chooseBackwardApexBaseline,
                onManualBaselineChange = viewModel::updateManualBaselineText,
                onApplyManualBaseline = viewModel::applyManualBaseline,
                onStopAlarm = viewModel::stopAlarm,
                onReconnect = viewModel::reconnect,
                onRequestDisableBatteryOptimization = ::requestDisableBatteryOptimization,
            )
        }
    }

    private fun requestDisableBatteryOptimization() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            viewModel.refreshBatteryOptimizationState()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }
            .onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
    }
}

data class PricePoint(
    val timestampMs: Long,
    val price: Double,
)

enum class AlertMode {
    RollingWindow,
    Baseline,
}

data class AlertSettings(
    val alertMode: AlertMode = AlertMode.RollingWindow,
    val thresholdPercent: Double = 2.0,
    val windowMinutes: Double = 5.0,
    val reversalPercent: Double = 0.3,
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true,
)

data class PriceAlertUiState(
    val settings: AlertSettings = AlertSettings(),
    val thresholdText: String = "2.0",
    val windowMinutesText: String = "5.0",
    val reversalText: String = "0.3",
    val currentPrice: Double? = null,
    val baselinePrice: Double? = null,
    val manualBaselineText: String = "",
    val baselineKind: String = "",
    val selectedApexIndex: Int = -1,
    val apexCandidateCount: Int = 0,
    val movePercent: Double = 0.0,
    val rollingLowPrice: Double? = null,
    val rollingHighPrice: Double? = null,
    val rollingPointCount: Int = 0,
    val monitoringEnabled: Boolean = false,
    val connectionStatus: String = "connecting",
    val lastEventTimeMs: Long? = null,
    val apexCount: Int = 0,
    val lastAlert: String = "",
    val alarmActive: Boolean = false,
    val batteryOptimizationIgnored: Boolean = true,
    val serviceHeartbeatTimeMs: Long? = null,
    val lastRestPollTimeMs: Long? = null,
    val lastWatchdogPollTimeMs: Long? = null,
    val lastReceiverStartTimeMs: Long? = null,
    val lastReceiverFinishTimeMs: Long? = null,
    val lastReceiverError: String = "",
    val lastPriceSource: String = "",
    val serverUrlText: String = "http://127.0.0.1:8787",
    val serverTokenText: String = "",
    val serverEmailText: String = "",
    val serverCodeText: String = "",
    val serverLoggedInEmail: String = "",
    val serverIsAdmin: Boolean = false,
    val serverQuotaRemaining: Int? = null,
    val serverQuotaTotal: Int? = null,
    val serverMessage: String = "",
    val serverEnabled: Boolean? = null,
    val serverLastPrice: Double? = null,
    val serverAlertActive: Boolean = false,
)

class PriceAlertViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val settingsStore = PriceAlertSettingsStore(appContext)
    private val serverSettingsStore = PriceAlertServerSettingsStore(appContext)
    private val httpClient = OkHttpClient()
    private var service: PriceMonitorService? = null
    private var serviceCollectJob: kotlinx.coroutines.Job? = null

    private val _uiState = MutableStateFlow(
        serverSettingsStore.load().let { serverSettings ->
        PriceAlertUiState(
            settings = settingsStore.load(),
            thresholdText = formatEditable(settingsStore.load().thresholdPercent),
            windowMinutesText = formatEditable(settingsStore.load().windowMinutes),
            reversalText = formatEditable(settingsStore.load().reversalPercent),
            serverUrlText = serverSettings.serverUrl,
            serverTokenText = serverSettings.apiToken,
            serverEmailText = serverSettings.email,
        )
        }
    )
    val uiState: StateFlow<PriceAlertUiState> = _uiState

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as PriceMonitorService.LocalBinder).service()
            serviceCollectJob?.cancel()
            serviceCollectJob = viewModelScope.launch {
                service!!.uiState.collectLatest { state ->
                    val current = _uiState.value
                    _uiState.value = state.copy(
                        serverUrlText = current.serverUrlText,
                        serverTokenText = current.serverTokenText,
                        serverEmailText = current.serverEmailText,
                        serverCodeText = current.serverCodeText,
                        serverLoggedInEmail = current.serverLoggedInEmail,
                        serverIsAdmin = current.serverIsAdmin,
                        serverQuotaRemaining = current.serverQuotaRemaining,
                        serverQuotaTotal = current.serverQuotaTotal,
                        serverMessage = current.serverMessage,
                        serverEnabled = current.serverEnabled,
                        serverLastPrice = current.serverLastPrice,
                        serverAlertActive = current.serverAlertActive,
                    )
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            serviceCollectJob?.cancel()
        }
    }

    init {
        startPriceMonitorService(appContext)
        GetuiDeviceRegistrar.tryRegister(appContext)
        appContext.bindService(
            Intent(appContext, PriceMonitorService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
    }

    fun updateThresholdText(raw: String) {
        _uiState.update { current -> current.copy(thresholdText = raw) }
        service?.updateThresholdText(raw)
    }

    fun updateAlertMode(mode: AlertMode) {
        service?.updateAlertMode(mode)
    }

    fun updateWindowMinutesText(raw: String) {
        _uiState.update { current -> current.copy(windowMinutesText = raw) }
        service?.updateWindowMinutesText(raw)
    }

    fun updateReversalText(raw: String) {
        _uiState.update { current -> current.copy(reversalText = raw) }
        service?.updateReversalText(raw)
    }

    fun updateSoundEnabled(enabled: Boolean) {
        service?.updateSoundEnabled(enabled)
    }

    fun updateVibrationEnabled(enabled: Boolean) {
        service?.updateVibrationEnabled(enabled)
    }

    fun setMonitoringEnabled(enabled: Boolean) {
        service?.setMonitoringEnabled(enabled)
    }

    fun chooseBackwardApexBaseline() {
        service?.chooseBackwardApexBaseline()
    }

    fun updateManualBaselineText(raw: String) {
        _uiState.update { it.copy(manualBaselineText = raw) }
        service?.updateManualBaselineText(raw)
    }

    fun applyManualBaseline() {
        service?.applyManualBaseline()
    }

    fun stopAlarm() {
        service?.stopAlarm()
    }

    fun reconnect() {
        service?.reconnect()
    }

    fun updateServerUrlText(raw: String) {
        _uiState.update { it.copy(serverUrlText = raw) }
        saveServerSettings()
    }

    fun updateServerTokenText(raw: String) {
        _uiState.update { it.copy(serverTokenText = raw) }
        saveServerSettings()
    }

    fun updateServerEmailText(raw: String) {
        _uiState.update { it.copy(serverEmailText = raw) }
        saveServerSettings()
    }

    fun updateServerCodeText(raw: String) {
        _uiState.update { it.copy(serverCodeText = raw) }
    }

    fun serverRequestLoginCode() {
        val email = _uiState.value.serverEmailText.trim()
        if (email.isBlank()) {
            _uiState.update { it.copy(serverMessage = "Email is empty") }
            return
        }
        serverRequest(
            method = "POST",
            path = "/api/auth/email/request",
            body = JSONObject().put("email", email),
            includeAuth = false,
            successMessage = "Login code sent",
        )
    }

    fun serverVerifyLoginCode() {
        val state = _uiState.value
        val email = state.serverEmailText.trim()
        val code = state.serverCodeText.trim()
        if (email.isBlank() || code.isBlank()) {
            _uiState.update { it.copy(serverMessage = "Email and code are required") }
            return
        }
        serverRequest(
            method = "POST",
            path = "/api/auth/email/verify",
            body = JSONObject().put("email", email).put("code", code),
            includeAuth = false,
            successMessage = "Logged in",
        )
    }

    fun serverLogout() {
        _uiState.update {
            it.copy(
                serverTokenText = "",
                serverCodeText = "",
                serverLoggedInEmail = "",
                serverIsAdmin = false,
                serverQuotaRemaining = null,
                serverQuotaTotal = null,
                serverMessage = "Logged out",
            )
        }
        saveServerSettings()
    }

    fun refreshServerState() {
        serverRequest("GET", "/api/state")
    }

    fun serverEnable() {
        serverRequest("POST", "/api/enable")
    }

    fun serverDisable() {
        serverRequest("POST", "/api/disable")
    }

    fun serverAck() {
        serverRequest("POST", "/api/ack")
    }

    fun serverTestNotify() {
        serverRequest("POST", "/api/test-notify")
    }

    private fun serverRequest(
        method: String,
        path: String,
        body: JSONObject = JSONObject(),
        includeAuth: Boolean = true,
        successMessage: String = "Server updated",
    ) {
        val state = _uiState.value
        val baseUrl = state.serverUrlText.trim().trimEnd('/')
        if (baseUrl.isBlank()) {
            _uiState.update { it.copy(serverMessage = "Server URL is empty") }
            return
        }
        val builder = Request.Builder().url(baseUrl + path)
        if (includeAuth) state.serverTokenText.trim().takeIf { it.isNotEmpty() }?.let {
            builder.header("Authorization", "Bearer $it")
        }
        if (method == "POST") {
            builder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }
        _uiState.update { it.copy(serverMessage = "Requesting $path...") }
        httpClient.newCall(builder.build()).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    _uiState.update { it.copy(serverMessage = "Server request failed: ${e.message.orEmpty()}") }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val body = it.body?.string().orEmpty()
                        if (!it.isSuccessful) {
                            _uiState.update { current ->
                                current.copy(serverMessage = "Server HTTP ${it.code}: $body")
                            }
                            return
                        }
                        applyServerPayload(body, successMessage)
                    }
                }
            }
        )
    }

    private fun applyServerPayload(body: String, successMessage: String = "Server updated") {
        runCatching {
            val root = JSONObject(body)
            val apiKey = root.optString("api_key", "")
            val me = root.optJSONObject("me")
            val config = root.optJSONObject("config")
            val state = root.optJSONObject("state")
            _uiState.update {
                it.copy(
                    serverTokenText = apiKey.ifBlank { it.serverTokenText },
                    serverCodeText = if (apiKey.isNotBlank()) "" else it.serverCodeText,
                    serverLoggedInEmail = me?.optString("email").orEmpty().ifBlank { it.serverLoggedInEmail },
                    serverIsAdmin = me?.optBoolean("is_admin") ?: it.serverIsAdmin,
                    serverQuotaRemaining = me?.takeIf { obj -> !obj.isNull("notify_quota_remaining") }?.optInt("notify_quota_remaining") ?: it.serverQuotaRemaining,
                    serverQuotaTotal = me?.takeIf { obj -> !obj.isNull("notify_quota_total") }?.optInt("notify_quota_total") ?: it.serverQuotaTotal,
                    serverEnabled = config?.optBoolean("enabled"),
                    serverLastPrice = state?.optDouble("last_price")?.takeUnless { value -> value.isNaN() },
                    serverAlertActive = state?.optBoolean("alert_active") ?: false,
                    serverMessage = state?.optString("last_error").orEmpty().ifBlank { successMessage },
                )
            }
            if (apiKey.isNotBlank() || me != null) {
                saveServerSettings()
                GetuiDeviceRegistrar.tryRegister(appContext)
            }
        }.onFailure { error ->
            _uiState.update { it.copy(serverMessage = "Bad server response: ${error.message.orEmpty()}") }
        }
    }

    private fun saveServerSettings() {
        val state = _uiState.value
        serverSettingsStore.save(
            ServerSettings(
                serverUrl = state.serverUrlText,
                apiToken = state.serverTokenText,
                email = state.serverEmailText,
            )
        )
    }

    fun refreshBatteryOptimizationState() {
        service?.refreshBatteryOptimizationState()
        if (service == null) {
            _uiState.update {
                it.copy(batteryOptimizationIgnored = isBatteryOptimizationIgnored(appContext))
            }
        }
    }

    override fun onCleared() {
        serviceCollectJob?.cancel()
        runCatching { appContext.unbindService(serviceConnection) }
        super.onCleared()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

data class BackwardApex(
    val point: PricePoint,
    val label: String,
) {
    val price: Double get() = point.price
}

enum class WaveDirection {
    Unknown,
    Rising,
    Falling,
}

class WaveApexTracker {
    private var direction: WaveDirection = WaveDirection.Unknown
    private var anchor: PricePoint? = null
    private var currentExtreme: PricePoint? = null
    private val confirmed = ArrayDeque<BackwardApex>()

    fun add(point: PricePoint, reversalPercent: Double, maxAgeMs: Long) {
        val reversalRatio = reversalPercent / 100.0
        val currentAnchor = anchor
        if (currentAnchor == null) {
            anchor = point
            currentExtreme = point
            return
        }

        when (direction) {
            WaveDirection.Unknown -> updateUnknown(point, currentAnchor, reversalRatio)
            WaveDirection.Rising -> updateRising(point, reversalRatio)
            WaveDirection.Falling -> updateFalling(point, reversalRatio)
        }
        prune(point.timestampMs, maxAgeMs)
    }

    fun confirmedApexes(): List<BackwardApex> = confirmed.toList().asReversed()

    private fun updateUnknown(point: PricePoint, currentAnchor: PricePoint, reversalRatio: Double) {
        val currentExtremePoint = currentExtreme ?: currentAnchor
        currentExtreme = when {
            point.price > currentExtremePoint.price -> point
            point.price < currentExtremePoint.price -> point
            else -> currentExtremePoint
        }

        val changeFromAnchor = (point.price - currentAnchor.price) / currentAnchor.price
        if (kotlin.math.abs(changeFromAnchor) < reversalRatio) {
            return
        }

        direction = if (changeFromAnchor > 0.0) WaveDirection.Rising else WaveDirection.Falling
        currentExtreme = point
    }

    private fun updateRising(point: PricePoint, reversalRatio: Double) {
        val high = currentExtreme ?: point
        if (point.price >= high.price) {
            currentExtreme = point
            return
        }

        val drawdown = (high.price - point.price) / high.price
        if (drawdown >= reversalRatio) {
            confirmed.addLast(BackwardApex(high, "confirmed high apex"))
            direction = WaveDirection.Falling
            currentExtreme = point
            anchor = high
        }
    }

    private fun updateFalling(point: PricePoint, reversalRatio: Double) {
        val low = currentExtreme ?: point
        if (point.price <= low.price) {
            currentExtreme = point
            return
        }

        val rebound = (point.price - low.price) / low.price
        if (rebound >= reversalRatio) {
            confirmed.addLast(BackwardApex(low, "confirmed low apex"))
            direction = WaveDirection.Rising
            currentExtreme = point
            anchor = low
        }
    }

    private fun prune(nowMs: Long, maxAgeMs: Long) {
        val cutoff = nowMs - maxAgeMs
        while (confirmed.isNotEmpty() && confirmed.first().point.timestampMs < cutoff) {
            confirmed.removeFirst()
        }
    }
}

data class RollingWindowStats(
    val lowPrice: Double,
    val highPrice: Double,
    val pointCount: Int,
)

data class RollingWindowMove(
    val movePercent: Double,
)

fun computeRollingWindowStats(points: List<PricePoint>): RollingWindowStats? {
    if (points.isEmpty()) {
        return null
    }
    var low = points.first().price
    var high = points.first().price
    for (point in points.drop(1)) {
        if (point.price < low) {
            low = point.price
        }
        if (point.price > high) {
            high = point.price
        }
    }
    return RollingWindowStats(
        lowPrice = low,
        highPrice = high,
        pointCount = points.size,
    )
}

fun computeRollingWindowMove(
    currentPrice: Double,
    lowPrice: Double,
    highPrice: Double,
): RollingWindowMove {
    val upMove = computeMovePercent(currentPrice, lowPrice)
    val downMove = computeMovePercent(currentPrice, highPrice)
    return RollingWindowMove(
        movePercent = if (kotlin.math.abs(upMove) >= kotlin.math.abs(downMove)) {
            upMove
        } else {
            downMove
        },
    )
}

fun computeMovePercent(current: Double?, baseline: Double?): Double {
    if (current == null || baseline == null || baseline == 0.0) {
        return 0.0
    }
    return (current - baseline) / baseline * 100.0
}

class PriceAlertSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("price-alert-settings", Context.MODE_PRIVATE)

    fun load(): AlertSettings = AlertSettings(
        alertMode = runCatching {
            AlertMode.valueOf(prefs.getString(KEY_ALERT_MODE, AlertMode.RollingWindow.name) ?: AlertMode.RollingWindow.name)
        }.getOrDefault(AlertMode.RollingWindow),
        thresholdPercent = prefs.getFloat(KEY_THRESHOLD_PERCENT, 2.0f).toDouble(),
        windowMinutes = prefs.getFloat(KEY_WINDOW_MINUTES, 5.0f).toDouble(),
        reversalPercent = prefs.getFloat(KEY_REVERSAL_PERCENT, 0.3f).toDouble(),
        soundEnabled = prefs.getBoolean(KEY_SOUND_ENABLED, true),
        vibrationEnabled = prefs.getBoolean(KEY_VIBRATION_ENABLED, true),
    )

    fun save(settings: AlertSettings) {
        prefs.edit()
            .putString(KEY_ALERT_MODE, settings.alertMode.name)
            .putFloat(KEY_THRESHOLD_PERCENT, settings.thresholdPercent.toFloat())
            .putFloat(KEY_WINDOW_MINUTES, settings.windowMinutes.toFloat())
            .putFloat(KEY_REVERSAL_PERCENT, settings.reversalPercent.toFloat())
            .putBoolean(KEY_SOUND_ENABLED, settings.soundEnabled)
            .putBoolean(KEY_VIBRATION_ENABLED, settings.vibrationEnabled)
            .apply()
    }

    companion object {
        private const val KEY_THRESHOLD_PERCENT = "threshold_percent"
        private const val KEY_ALERT_MODE = "alert_mode"
        private const val KEY_WINDOW_MINUTES = "window_minutes"
        private const val KEY_REVERSAL_PERCENT = "reversal_percent"
        private const val KEY_SOUND_ENABLED = "sound_enabled"
        private const val KEY_VIBRATION_ENABLED = "vibration_enabled"
    }
}

data class ServerSettings(
    val serverUrl: String = "https://ba.cjj365.cc",
    val apiToken: String = "",
    val email: String = "",
)

class PriceAlertServerSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("price-alert-server-settings", Context.MODE_PRIVATE)

    fun load(): ServerSettings = ServerSettings(
        serverUrl = prefs.getString(KEY_SERVER_URL, "https://ba.cjj365.cc") ?: "https://ba.cjj365.cc",
        apiToken = prefs.getString(KEY_API_TOKEN, "") ?: "",
        email = prefs.getString(KEY_EMAIL, "") ?: "",
    )

    fun save(settings: ServerSettings) {
        prefs.edit()
            .putString(KEY_SERVER_URL, settings.serverUrl)
            .putString(KEY_API_TOKEN, settings.apiToken)
            .putString(KEY_EMAIL, settings.email)
            .apply()
    }

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_EMAIL = "email"
    }
}

class AlertPlayer(
    context: Context,
    private val onStopped: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, 100)
    private var timer: Timer? = null

    fun alert(settings: AlertSettings) {
        stop()
        timer = Timer("ethusdt-alert-player", true).also { timer ->
            timer.scheduleAtFixedRate(
                object : TimerTask() {
                    override fun run() {
                        if (settings.soundEnabled) {
                            toneGenerator.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1_000)
                        }
                        if (settings.vibrationEnabled) {
                            vibrate()
                        }
                    }
                },
                0L,
                1_600L,
            )
            timer.schedule(
                object : TimerTask() {
                    override fun run() {
                        stop()
                    }
                },
                MAX_ALARM_MS,
            )
        }
    }

    fun stop() {
        val hadTimer = timer != null
        timer?.cancel()
        timer = null
        toneGenerator.stopTone()
        if (hadTimer) {
            onStopped()
        }
    }

    fun close() {
        stop()
        toneGenerator.release()
    }

    private fun vibrate() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }
        val pattern = longArrayOf(0L, 450L, 160L, 450L, 160L, 800L)
        val effect = VibrationEffect.createWaveform(pattern, -1)
        vibrator.vibrate(effect)
    }

    companion object {
        private const val MAX_ALARM_MS = 60_000L
    }
}

@Composable
private fun PriceAlertApp(
    state: PriceAlertUiState,
    onServerUrlChange: (String) -> Unit,
    onServerTokenChange: (String) -> Unit,
    onServerEmailChange: (String) -> Unit,
    onServerCodeChange: (String) -> Unit,
    onServerRequestCode: () -> Unit,
    onServerVerifyCode: () -> Unit,
    onServerLogout: () -> Unit,
    onServerRefresh: () -> Unit,
    onServerEnable: () -> Unit,
    onServerDisable: () -> Unit,
    onServerAck: () -> Unit,
    onServerTestNotify: () -> Unit,
    onAlertModeChange: (AlertMode) -> Unit,
    onThresholdChange: (String) -> Unit,
    onWindowMinutesChange: (String) -> Unit,
    onReversalChange: (String) -> Unit,
    onSoundChange: (Boolean) -> Unit,
    onVibrationChange: (Boolean) -> Unit,
    onMonitoringChange: (Boolean) -> Unit,
    onResetBaseline: () -> Unit,
    onManualBaselineChange: (String) -> Unit,
    onApplyManualBaseline: () -> Unit,
    onStopAlarm: () -> Unit,
    onReconnect: () -> Unit,
    onRequestDisableBatteryOptimization: () -> Unit,
) {
    MaterialTheme {
        Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(innerPadding)
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "ETHUSDT Alert",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Binance futures mark price. Turn monitoring on to choose the nearest backward apex as baseline; one alert turns monitoring off.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                PriceCard(state = state)
                ServerControllerCard(
                    state = state,
                    onServerUrlChange = onServerUrlChange,
                    onServerTokenChange = onServerTokenChange,
                    onServerEmailChange = onServerEmailChange,
                    onServerCodeChange = onServerCodeChange,
                    onServerRequestCode = onServerRequestCode,
                    onServerVerifyCode = onServerVerifyCode,
                    onServerLogout = onServerLogout,
                    onServerRefresh = onServerRefresh,
                    onServerEnable = onServerEnable,
                    onServerDisable = onServerDisable,
                    onServerAck = onServerAck,
                    onServerTestNotify = onServerTestNotify,
                )
                MonitorCard(
                    state = state,
                    onMonitoringChange = onMonitoringChange,
                    onResetBaseline = onResetBaseline,
                    onManualBaselineChange = onManualBaselineChange,
                    onApplyManualBaseline = onApplyManualBaseline,
                    onStopAlarm = onStopAlarm,
                )
                SettingsCard(
                    state = state,
                    onAlertModeChange = onAlertModeChange,
                    onThresholdChange = onThresholdChange,
                    onWindowMinutesChange = onWindowMinutesChange,
                    onReversalChange = onReversalChange,
                    onSoundChange = onSoundChange,
                    onVibrationChange = onVibrationChange,
                )
                StatusCard(
                    state = state,
                    onReconnect = onReconnect,
                    onRequestDisableBatteryOptimization = onRequestDisableBatteryOptimization,
                )
            }
        }
    }
}

@Composable
private fun PriceCard(state: PriceAlertUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Current price", style = MaterialTheme.typography.titleMedium)
            Text(
                text = state.currentPrice?.let(::formatPrice) ?: "Waiting for stream...",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            Text("${moveLabel(state)}: ${formatSignedPercent(state.movePercent)}")
        }
    }
}

@Composable
private fun ServerControllerCard(
    state: PriceAlertUiState,
    onServerUrlChange: (String) -> Unit,
    onServerTokenChange: (String) -> Unit,
    onServerEmailChange: (String) -> Unit,
    onServerCodeChange: (String) -> Unit,
    onServerRequestCode: () -> Unit,
    onServerVerifyCode: () -> Unit,
    onServerLogout: () -> Unit,
    onServerRefresh: () -> Unit,
    onServerEnable: () -> Unit,
    onServerDisable: () -> Unit,
    onServerAck: () -> Unit,
    onServerTestNotify: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Server controller", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = state.serverUrlText,
                onValueChange = onServerUrlChange,
                label = { Text("Server URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.serverEmailText,
                onValueChange = onServerEmailChange,
                label = { Text("Email") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.serverCodeText,
                    onValueChange = onServerCodeChange,
                    label = { Text("Login code") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onServerRequestCode, modifier = Modifier.weight(1f)) {
                    Text("Send code")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onServerVerifyCode, modifier = Modifier.weight(1f)) {
                    Text("Login")
                }
                TextButton(onClick = onServerLogout, modifier = Modifier.weight(1f)) {
                    Text("Logout")
                }
            }
            OutlinedTextField(
                value = state.serverTokenText,
                onValueChange = onServerTokenChange,
                label = { Text("API key") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Login: ${state.serverLoggedInEmail.ifBlank { "-" }}${if (state.serverIsAdmin) " (admin)" else ""}")
            Text("Notify quota: ${state.serverQuotaRemaining?.toString() ?: "-"} / ${state.serverQuotaTotal?.toString() ?: "-"}")
            Text("Server monitor: ${state.serverEnabled?.let { if (it) "On" else "Off" } ?: "-"}")
            Text("Server price: ${state.serverLastPrice?.let(::formatPrice) ?: "-"}")
            Text("Server alert: ${if (state.serverAlertActive) "Active" else "None"}")
            if (state.serverMessage.isNotBlank()) {
                Text(
                    text = state.serverMessage,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onServerRefresh, modifier = Modifier.weight(1f)) {
                    Text("Refresh")
                }
                Button(onClick = onServerEnable, modifier = Modifier.weight(1f)) {
                    Text("Enable")
                }
                TextButton(onClick = onServerDisable, modifier = Modifier.weight(1f)) {
                    Text("Disable")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onServerAck, modifier = Modifier.weight(1f)) {
                    Text("Ack")
                }
                TextButton(onClick = onServerTestNotify, modifier = Modifier.weight(1f)) {
                    Text("Test notify")
                }
            }
        }
    }
}

@Composable
private fun MonitorCard(
    state: PriceAlertUiState,
    onMonitoringChange: (Boolean) -> Unit,
    onResetBaseline: () -> Unit,
    onManualBaselineChange: (String) -> Unit,
    onApplyManualBaseline: () -> Unit,
    onStopAlarm: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Monitoring", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (state.monitoringEnabled) "On" else "Off",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.monitoringEnabled,
                    onCheckedChange = onMonitoringChange,
                )
            }

            if (state.settings.alertMode == AlertMode.RollingWindow) {
                Text("Window low: ${state.rollingLowPrice?.let(::formatPrice) ?: "-"}")
                Text("Window high: ${state.rollingHighPrice?.let(::formatPrice) ?: "-"}")
                Text("Window points: ${state.rollingPointCount}")
            } else {
                Text("Baseline: ${state.baselinePrice?.let(::formatPrice) ?: "not selected"}")
                if (state.baselineKind.isNotBlank()) {
                    val position = if (state.selectedApexIndex >= 0 && state.apexCandidateCount > 0) {
                        " (${state.selectedApexIndex + 1} of ${state.apexCandidateCount})"
                    } else {
                        ""
                    }
                    Text("Baseline source: ${state.baselineKind}$position")
                }
                Button(
                    onClick = onResetBaseline,
                    enabled = state.currentPrice != null,
                ) {
                    Text("Choose older backward apex")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = state.manualBaselineText,
                        onValueChange = onManualBaselineChange,
                        label = { Text("Manual apex price") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = onApplyManualBaseline,
                        enabled = state.manualBaselineText.toDoubleOrNull() != null,
                    ) {
                        Text("Use")
                    }
                }
            }
            if (state.lastAlert.isNotBlank()) {
                Text(
                    text = state.lastAlert,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Button(onClick = onStopAlarm) {
                Text("Stop")
            }
        }
    }
}

@Composable
private fun SettingsCard(
    state: PriceAlertUiState,
    onAlertModeChange: (AlertMode) -> Unit,
    onThresholdChange: (String) -> Unit,
    onWindowMinutesChange: (String) -> Unit,
    onReversalChange: (String) -> Unit,
    onSoundChange: (Boolean) -> Unit,
    onVibrationChange: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Settings", style = MaterialTheme.typography.titleMedium)
            Text("Alert mode", style = MaterialTheme.typography.bodyMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.settings.alertMode == AlertMode.RollingWindow) {
                    Button(onClick = { onAlertModeChange(AlertMode.RollingWindow) }, modifier = Modifier.weight(1f)) {
                        Text("Rolling")
                    }
                    TextButton(onClick = { onAlertModeChange(AlertMode.Baseline) }, modifier = Modifier.weight(1f)) {
                        Text("Baseline")
                    }
                } else {
                    TextButton(onClick = { onAlertModeChange(AlertMode.RollingWindow) }, modifier = Modifier.weight(1f)) {
                        Text("Rolling")
                    }
                    Button(onClick = { onAlertModeChange(AlertMode.Baseline) }, modifier = Modifier.weight(1f)) {
                        Text("Baseline")
                    }
                }
            }
            OutlinedTextField(
                value = state.thresholdText,
                onValueChange = onThresholdChange,
                label = { Text("Alert move percent") },
                suffix = { Text("%") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Alert band: ${formatAlertBand(state)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.settings.alertMode == AlertMode.RollingWindow) {
                OutlinedTextField(
                    value = state.windowMinutesText,
                    onValueChange = onWindowMinutesChange,
                    label = { Text("Time window") },
                    suffix = { Text("min") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = state.reversalText,
                    onValueChange = onReversalChange,
                    label = { Text("Wave reversal percent") },
                    suffix = { Text("%") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ToggleRow("Sound", state.settings.soundEnabled, onSoundChange)
            ToggleRow("Vibration", state.settings.vibrationEnabled, onVibrationChange)
        }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatusCard(
    state: PriceAlertUiState,
    onReconnect: () -> Unit,
    onRequestDisableBatteryOptimization: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Stream", style = MaterialTheme.typography.titleMedium)
            Text("Status: ${state.connectionStatus}")
            Text("Confirmed apexes: ${state.apexCount}")
            Text("Last event: ${state.lastEventTimeMs?.toString() ?: "-"}")
            Text("Service heartbeat: ${formatAge(state.serviceHeartbeatTimeMs)}")
            Text("Last REST poll: ${formatAge(state.lastRestPollTimeMs)}")
            Text("Last watchdog: ${formatAge(state.lastWatchdogPollTimeMs)}")
            Text("Receiver start: ${formatAge(state.lastReceiverStartTimeMs)}")
            Text("Receiver finish: ${formatAge(state.lastReceiverFinishTimeMs)}")
            if (state.lastReceiverError.isNotBlank()) {
                Text("Receiver error: ${state.lastReceiverError}")
            }
            Text("Watchdog mode: alarm clock")
            if (state.lastPriceSource.isNotBlank()) {
                Text("Last source: ${state.lastPriceSource}")
            }
            if (!state.batteryOptimizationIgnored) {
                Text(
                    text = "Screen-off alerts can be delayed by Android battery optimization.",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
                Button(onClick = onRequestDisableBatteryOptimization) {
                    Text("Allow background alarm")
                }
            }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = onReconnect) {
                Text("Reconnect")
            }
        }
    }
}

fun formatPrice(value: Double): String = PRICE_FORMAT.format(value)

fun formatPercent(value: Double): String = PERCENT_FORMAT.format(value) + "%"

private fun formatSignedPercent(value: Double): String {
    val prefix = if (value > 0.0) "+" else ""
    return prefix + formatPercent(value)
}

private fun moveLabel(state: PriceAlertUiState): String =
    if (state.settings.alertMode == AlertMode.RollingWindow) {
        "Rolling-window move"
    } else {
        "Move from baseline"
    }

private fun formatAlertBand(state: PriceAlertUiState): String {
    if (state.settings.alertMode == AlertMode.RollingWindow) {
        val low = state.rollingLowPrice
        val high = state.rollingHighPrice
        if (low == null || high == null || low <= 0.0 || high <= 0.0) {
            return "-"
        }
        val ratio = state.settings.thresholdPercent / 100.0
        return "<= ${formatPrice(high * (1.0 - ratio))} or >= ${formatPrice(low * (1.0 + ratio))} USDT"
    }

    val reference = state.baselinePrice ?: state.currentPrice
    if (reference == null || reference <= 0.0) {
        return "-"
    }
    val distance = reference * state.settings.thresholdPercent / 100.0
    return "${formatPrice(reference - distance)} - ${formatPrice(reference + distance)} USDT"
}

fun formatEditable(value: Double): String =
    String.format(Locale.US, "%.1f", value)

private fun formatAge(timestampMs: Long?): String {
    if (timestampMs == null) {
        return "-"
    }
    val ageSeconds = ((System.currentTimeMillis() - timestampMs).coerceAtLeast(0L) / 1000L)
    return "${ageSeconds}s ago"
}

fun isBatteryOptimizationIgnored(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
        return true
    }
    val powerManager = context.getSystemService(PowerManager::class.java)
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

private val PRICE_FORMAT = DecimalFormat("#,##0.00")
private val PERCENT_FORMAT = DecimalFormat("0.00")
