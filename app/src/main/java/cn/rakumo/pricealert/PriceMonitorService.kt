package cn.rakumo.pricealert

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.IOException
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

class PriceMonitorService : Service() {
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var settingsStore: PriceAlertSettingsStore
    private lateinit var runtimeStore: PriceMonitorRuntimeStore
    private lateinit var alertPlayer: AlertPlayer
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val waveTracker = WaveApexTracker()
    private val rollingPrices = ArrayDeque<PricePoint>()
    private var webSocket: WebSocket? = null
    private var reconnectJob: kotlinx.coroutines.Job? = null
    private var restFallbackJob: kotlinx.coroutines.Job? = null
    private var monitorPollJob: kotlinx.coroutines.Job? = null
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var intentionallyClosed = false
    private var selectedApexIndex = -1
    private var manualBaselineDraftDirty = false
    private var rollingMonitoringStartedAtMs: Long? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val _uiState = MutableStateFlow(PriceAlertUiState())
    val uiState: StateFlow<PriceAlertUiState> = _uiState

    inner class LocalBinder : Binder() {
        fun service(): PriceMonitorService = this@PriceMonitorService
    }

    override fun onCreate() {
        super.onCreate()
        settingsStore = PriceAlertSettingsStore(this)
        runtimeStore = PriceMonitorRuntimeStore(this)
        val settings = settingsStore.load()
        val runtime = runtimeStore.load()
        rollingPrices.addAll(runtime.priceHistory)
        rollingMonitoringStartedAtMs = if (runtime.monitoringEnabled && settings.alertMode == AlertMode.RollingWindow) {
            System.currentTimeMillis()
        } else {
            runtime.rollingMonitoringStartedAtMs
        }
        _uiState.value = PriceAlertUiState(
            settings = settings,
            thresholdText = formatEditable(settings.thresholdPercent),
            windowMinutesText = formatEditable(settings.windowMinutes),
            reversalText = formatEditable(settings.reversalPercent),
            baselinePrice = runtime.baselinePrice,
            manualBaselineText = runtime.manualBaselineText,
            baselineKind = runtime.baselineKind,
            monitoringEnabled = runtime.monitoringEnabled,
            batteryOptimizationIgnored = isBatteryOptimizationIgnored(this),
            lastReceiverStartTimeMs = runtime.lastReceiverStartTimeMs,
            lastReceiverFinishTimeMs = runtime.lastReceiverFinishTimeMs,
            lastReceiverError = runtime.lastReceiverError,
        )
        alertPlayer = AlertPlayer(this) {
            _uiState.update { it.copy(alarmActive = false) }
            persistRuntimeState()
            syncDeviceLocks()
            updateForegroundNotification()
            updateAlarmNotification()
        }
        ensureNotificationChannel()
        runCatching {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        startHeartbeat()
        syncDeviceLocks()
        if (_uiState.value.monitoringEnabled) {
            startMonitorPoll()
            scheduleWatchdogPoll()
        }
        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALARM -> stopAlarm()
            ACTION_WATCHDOG_POLL -> handleWatchdogPoll()
            ACTION_TRIGGER_ALARM -> triggerAlarmFromBackground(
                intent.getStringExtra(EXTRA_ALERT_MESSAGE).orEmpty()
            )
        }
        if (_uiState.value.monitoringEnabled) {
            scheduleWatchdogPoll()
        }
        updateForegroundNotification()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun updateThresholdText(raw: String) {
        _uiState.update { current -> current.copy(thresholdText = raw) }
        val parsed = raw.toDoubleOrNull()
        if (parsed != null && parsed > 0.0) {
            updateSettings { it.copy(thresholdPercent = parsed) }
        }
    }

    fun updateAlertMode(mode: AlertMode) {
        updateSettings { it.copy(alertMode = mode) }
    }

    fun updateWindowMinutesText(raw: String) {
        _uiState.update { current -> current.copy(windowMinutesText = raw) }
        val parsed = raw.toDoubleOrNull()
        if (parsed != null && parsed > 0.0) {
            updateSettings { it.copy(windowMinutes = parsed.coerceAtMost(MAX_WINDOW_MINUTES)) }
        }
    }

    fun updateReversalText(raw: String) {
        _uiState.update { current -> current.copy(reversalText = raw) }
        val parsed = raw.toDoubleOrNull()
        if (parsed != null && parsed > 0.0) {
            updateSettings { it.copy(reversalPercent = parsed) }
        }
    }

    fun updateSoundEnabled(enabled: Boolean) {
        updateSettings { it.copy(soundEnabled = enabled) }
    }

    fun updateVibrationEnabled(enabled: Boolean) {
        updateSettings { it.copy(vibrationEnabled = enabled) }
    }

    fun setMonitoringEnabled(enabled: Boolean) {
        if (enabled) {
            if (_uiState.value.settings.alertMode == AlertMode.RollingWindow) {
                rollingMonitoringStartedAtMs = _uiState.value.lastEventTimeMs ?: System.currentTimeMillis()
            } else {
                if (manualBaselineDraftDirty) {
                    applyManualBaseline(notify = false)
                } else {
                    chooseCurrentPriceBaseline()
                }
            }
            _uiState.update { it.copy(monitoringEnabled = true, lastAlert = "") }
        } else {
            _uiState.update { it.copy(monitoringEnabled = false) }
            rollingMonitoringStartedAtMs = null
        }
        persistRuntimeState()
        syncDeviceLocks()
        if (enabled) {
            startMonitorPoll()
            scheduleWatchdogPoll()
        } else {
            stopMonitorPoll()
            cancelWatchdogPoll()
        }
        updateForegroundNotification()
    }

    private fun chooseCurrentPriceBaseline() {
        selectedApexIndex = -1
        _uiState.update { current ->
            current.copy(
                baselinePrice = current.currentPrice,
                baselineKind = if (current.currentPrice == null) "waiting for current price" else "current price",
                selectedApexIndex = -1,
                movePercent = 0.0,
            )
        }
    }

    fun chooseBackwardApexBaseline() {
        manualBaselineDraftDirty = false
        val candidates = waveTracker.confirmedApexes()
        selectedApexIndex = if (candidates.isEmpty()) {
            -1
        } else {
            val nextIndex = selectedApexIndex + 1
            if (nextIndex >= candidates.size) 0 else nextIndex
        }
        val baseline = candidates.getOrNull(selectedApexIndex)
        _uiState.update { current ->
            current.copy(
                baselinePrice = baseline?.price ?: current.currentPrice,
                baselineKind = baseline?.label ?: "latest price",
                selectedApexIndex = selectedApexIndex,
                apexCandidateCount = candidates.size,
                movePercent = computeMovePercent(current.currentPrice, baseline?.price ?: current.currentPrice),
            )
        }
        persistRuntimeState()
        updateForegroundNotification()
    }

    fun updateManualBaselineText(raw: String) {
        _uiState.update { it.copy(manualBaselineText = raw) }
        manualBaselineDraftDirty = true
        persistRuntimeState()
    }

    fun applyManualBaseline() {
        applyManualBaseline(notify = true)
    }

    private fun applyManualBaseline(notify: Boolean) {
        val manualBaseline = _uiState.value.manualBaselineText.toDoubleOrNull()
        if (manualBaseline == null || manualBaseline <= 0.0) {
            return
        }
        manualBaselineDraftDirty = false
        selectedApexIndex = -1
        _uiState.update { current ->
            current.copy(
                baselinePrice = manualBaseline,
                baselineKind = MANUAL_BASELINE_KIND,
                selectedApexIndex = -1,
                movePercent = computeMovePercent(current.currentPrice, manualBaseline),
            )
        }
        if (notify) {
            persistRuntimeState()
            updateForegroundNotification()
        }
    }

    fun stopAlarm() {
        alertPlayer.stop()
        _uiState.update { it.copy(alarmActive = false, monitoringEnabled = false) }
        rollingMonitoringStartedAtMs = null
        persistRuntimeState()
        stopMonitorPoll()
        cancelWatchdogPoll()
        syncDeviceLocks()
        updateForegroundNotification()
        updateAlarmNotification()
    }

    private fun handleWatchdogPoll() {
        if (!_uiState.value.monitoringEnabled) {
            stopMonitorPoll()
            cancelWatchdogPoll()
            return
        }
        _uiState.update {
            it.copy(
                lastWatchdogPollTimeMs = System.currentTimeMillis(),
                lastPriceSource = "watchdog",
            )
        }
        fetchRestMarkPrice("watchdog REST poll")
        scheduleWatchdogPoll()
    }

    private fun triggerAlarmFromBackground(message: String) {
        val alertText = message.ifBlank { "ETHUSDT price alert triggered by background monitor." }
        _uiState.update {
            it.copy(
                monitoringEnabled = false,
                alarmActive = true,
                lastAlert = alertText,
                connectionStatus = "background alarm triggered",
                lastPriceSource = "background watchdog",
            )
        }
        rollingMonitoringStartedAtMs = null
        persistRuntimeState()
        alertPlayer.alert(_uiState.value.settings)
        syncDeviceLocks()
        updateForegroundNotification()
        updateAlarmNotification()
    }

    fun reconnect() {
        intentionallyClosed = false
        webSocket?.cancel()
        connect()
    }

    fun refreshBatteryOptimizationState() {
        _uiState.update { it.copy(batteryOptimizationIgnored = isBatteryOptimizationIgnored(this)) }
    }

    private fun connect() {
        _uiState.update { it.copy(connectionStatus = "connecting") }
        updateForegroundNotification()
        val request = Request.Builder()
            .url(MARK_PRICE_WS_URL)
            .build()
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _uiState.update { it.copy(connectionStatus = "connected") }
                    stopRestFallback()
                    updateForegroundNotification()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handlePriceMessage(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _uiState.update { it.copy(connectionStatus = "websocket error, using REST fallback: ${t.message.orEmpty()}") }
                    startRestFallback()
                    scheduleReconnect()
                    updateForegroundNotification()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    _uiState.update { it.copy(connectionStatus = "closed: $code") }
                    if (!intentionallyClosed) {
                        startRestFallback()
                        scheduleReconnect()
                    }
                    updateForegroundNotification()
                }
            }
        )
    }

    private fun scheduleReconnect() {
        if (intentionallyClosed || reconnectJob?.isActive == true) {
            return
        }
        reconnectJob = serviceScope.launch {
            delay(2_000)
            connect()
        }
    }

    private fun handlePriceMessage(text: String) {
        val payload = JSONObject(text)
        val data = payload.optJSONObject("data") ?: payload
        if (data.optString("e") != "markPriceUpdate") {
            return
        }
        val price = data.optString("p").toDoubleOrNull() ?: return
        val timestampMs = data.optLong("E", System.currentTimeMillis())
        recordPrice(price, timestampMs, "connected")
    }

    private fun recordPrice(price: Double, timestampMs: Long, connectionStatus: String) {
        val point = PricePoint(timestampMs = timestampMs, price = price)
        rollingPrices.addLast(point)
        pruneRollingPrices(timestampMs)
        waveTracker.add(
            point = point,
            reversalPercent = _uiState.value.settings.reversalPercent,
            maxAgeMs = HISTORY_WINDOW_MS,
        )

        var alertTriggered = false
        _uiState.update { current ->
            val windowStats = rollingWindowStats(timestampMs, current.settings.windowMinutes, rollingMonitoringStartedAtMs)
            val rollingMove = windowStats?.let { computeRollingWindowMove(price, it.lowPrice, it.highPrice) }
            val baseline = current.baselinePrice
            val baselineMovePercent = computeMovePercent(price, baseline)
            val activeMove = if (current.settings.alertMode == AlertMode.RollingWindow) {
                rollingMove?.movePercent ?: 0.0
            } else {
                baselineMovePercent
            }
            val shouldAlert = current.monitoringEnabled && when (current.settings.alertMode) {
                AlertMode.RollingWindow ->
                    rollingMove != null &&
                        kotlin.math.abs(rollingMove.movePercent) >= current.settings.thresholdPercent
                AlertMode.Baseline ->
                    baseline != null &&
                        kotlin.math.abs(baselineMovePercent) >= current.settings.thresholdPercent
            }

            if (shouldAlert) {
                alertTriggered = true
                alertPlayer.alert(current.settings)
                val direction = if (activeMove >= 0.0) "up" else "down"
                rollingMonitoringStartedAtMs = null
                current.copy(
                    currentPrice = price,
                    movePercent = activeMove,
                    monitoringEnabled = false,
                    connectionStatus = connectionStatus,
                    lastEventTimeMs = timestampMs,
                    apexCount = waveTracker.confirmedApexes().size,
                    rollingLowPrice = windowStats?.lowPrice,
                    rollingHighPrice = windowStats?.highPrice,
                    rollingPointCount = windowStats?.pointCount ?: 0,
                    lastAlert = alertMessage(current.settings.alertMode, direction, activeMove, baseline, price),
                    alarmActive = true,
                )
            } else {
                current.copy(
                    currentPrice = price,
                    movePercent = activeMove,
                    connectionStatus = connectionStatus,
                    lastEventTimeMs = timestampMs,
                    apexCount = waveTracker.confirmedApexes().size,
                    rollingLowPrice = windowStats?.lowPrice,
                    rollingHighPrice = windowStats?.highPrice,
                    rollingPointCount = windowStats?.pointCount ?: 0,
                )
            }
        }
        if (alertTriggered) {
            persistRuntimeState()
        } else if (connectionStatus != "connected") {
            persistRuntimeState()
        }
        syncDeviceLocks()
        updateForegroundNotification()
        updateAlarmNotification()
    }

    private fun pruneRollingPrices(nowMs: Long) {
        val cutoff = nowMs - HISTORY_WINDOW_MS
        while (rollingPrices.isNotEmpty() && rollingPrices.first().timestampMs < cutoff) {
            rollingPrices.removeFirst()
        }
    }

    private fun rollingWindowStats(
        nowMs: Long,
        windowMinutes: Double,
        monitoringStartedAtMs: Long?,
    ): RollingWindowStats? {
        val windowMs = (windowMinutes * 60_000.0).toLong().coerceAtLeast(1L)
        val cutoff = maxOf(nowMs - windowMs, monitoringStartedAtMs ?: Long.MIN_VALUE)
        val points = rollingPrices.asSequence().filter { it.timestampMs >= cutoff }.toList()
        return computeRollingWindowStats(points)
    }

    private fun alertMessage(
        mode: AlertMode,
        direction: String,
        movePercent: Double,
        baseline: Double?,
        price: Double,
    ): String =
        if (mode == AlertMode.RollingWindow) {
            val windowText = formatEditable(_uiState.value.settings.windowMinutes)
            "ETHUSDT moved $direction ${formatPercent(kotlin.math.abs(movePercent))} within ${windowText}m to ${formatPrice(price)}. Monitoring turned off."
        } else {
            "ETHUSDT moved $direction ${formatPercent(kotlin.math.abs(movePercent))} from baseline ${baseline?.let(::formatPrice) ?: "-"} to ${formatPrice(price)}. Monitoring turned off."
        }

    private fun startRestFallback() {
        if (restFallbackJob?.isActive == true) {
            return
        }
        restFallbackJob = serviceScope.launch {
            while (!intentionallyClosed) {
                fetchRestMarkPrice("REST fallback; websocket reconnecting")
                delay(3_000)
            }
        }
    }

    private fun stopRestFallback() {
        restFallbackJob?.cancel()
        restFallbackJob = null
    }

    private fun startMonitorPoll() {
        if (monitorPollJob?.isActive == true) {
            return
        }
        monitorPollJob = serviceScope.launch {
            while (!intentionallyClosed && _uiState.value.monitoringEnabled) {
                fetchRestMarkPrice("monitoring REST poll")
                delay(MONITOR_REST_POLL_MS)
            }
        }
    }

    private fun stopMonitorPoll() {
        monitorPollJob?.cancel()
        monitorPollJob = null
    }

    private fun fetchRestMarkPrice(connectionStatus: String) {
        _uiState.update {
            it.copy(
                lastRestPollTimeMs = System.currentTimeMillis(),
                lastPriceSource = connectionStatus,
            )
        }
        val request = Request.Builder()
            .url(MARK_PRICE_REST_URL)
            .build()
        client.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    _uiState.update {
                        it.copy(connectionStatus = "$connectionStatus failed: ${e.message.orEmpty()}")
                    }
                    updateForegroundNotification()
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            _uiState.update { state ->
                                state.copy(connectionStatus = "$connectionStatus HTTP ${it.code}")
                            }
                            updateForegroundNotification()
                            return
                        }
                        val data = JSONObject(it.body?.string().orEmpty())
                        val price = data.optString("markPrice").toDoubleOrNull() ?: return
                        val timestampMs = data.optLong("time", System.currentTimeMillis())
                        recordPrice(price, timestampMs, connectionStatus)
                    }
                }
            }
        )
    }

    private fun scheduleWatchdogPoll() {
        schedulePriceWatchdog(this)
    }

    private fun cancelWatchdogPoll() {
        cancelPriceWatchdog(this)
    }

    private fun updateSettings(transform: (AlertSettings) -> AlertSettings) {
        _uiState.update { current ->
            val updated = transform(current.settings)
            settingsStore.save(updated)
            current.copy(settings = updated)
        }
        persistRuntimeState()
        updateForegroundNotification()
    }

    private fun persistRuntimeState() {
        val state = _uiState.value
        runtimeStore.save(
            PriceMonitorRuntimeState(
                monitoringEnabled = state.monitoringEnabled,
                baselinePrice = state.baselinePrice,
                baselineKind = state.baselineKind,
                manualBaselineText = state.manualBaselineText,
                rollingMonitoringStartedAtMs = rollingMonitoringStartedAtMs,
                priceHistory = rollingPrices.toList(),
                lastReceiverStartTimeMs = state.lastReceiverStartTimeMs,
                lastReceiverFinishTimeMs = state.lastReceiverFinishTimeMs,
                lastReceiverError = state.lastReceiverError,
            )
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "ETHUSDT price monitor",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    ALARM_CHANNEL_ID,
                    "ETHUSDT price alarms",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Urgent price movement alarms"
                    enableVibration(true)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val state = _uiState.value
        val launchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAlarmIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PriceMonitorService::class.java).setAction(ACTION_STOP_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val priceText = state.currentPrice?.let(::formatPrice) ?: "waiting"
        val statusText = when {
            state.alarmActive -> "Alarm active"
            state.monitoringEnabled -> "Monitoring from ${state.baselinePrice?.let(::formatPrice) ?: "baseline"}"
            else -> "Stream running"
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("ETHUSDT $priceText")
            .setContentText(statusText)
            .setContentIntent(launchIntent)
            .setOngoing(true)
            .setShowWhen(false)

        if (state.alarmActive) {
            builder.addAction(android.R.drawable.ic_media_pause, "Stop alarm", stopAlarmIntent)
        }
        return builder.build()
    }

    private fun buildAlarmNotification(): Notification {
        val state = _uiState.value
        val launchIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAlarmIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, PriceMonitorService::class.java).setAction(ACTION_STOP_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val priceText = state.currentPrice?.let(::formatPrice) ?: "price moved"
        val detail = state.lastAlert.ifBlank { "ETHUSDT price alert triggered." }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, ALARM_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("ETHUSDT alert: $priceText")
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(launchIntent)
            .setFullScreenIntent(launchIntent, true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setPriority(Notification.PRIORITY_MAX)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setDefaults(Notification.DEFAULT_ALL)
            .addAction(android.R.drawable.ic_media_pause, "Stop alarm", stopAlarmIntent)
        return builder.build()
    }

    private fun updateForegroundNotification() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun updateAlarmNotification() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            if (_uiState.value.alarmActive) {
                manager.notify(ALARM_NOTIFICATION_ID, buildAlarmNotification())
            } else {
                manager.cancel(ALARM_NOTIFICATION_ID)
            }
        }
    }

    private fun startHeartbeat() {
        if (heartbeatJob?.isActive == true) {
            return
        }
        heartbeatJob = serviceScope.launch {
            while (!intentionallyClosed) {
                _uiState.update {
                    it.copy(serviceHeartbeatTimeMs = System.currentTimeMillis())
                }
                delay(1_000)
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun syncDeviceLocks() {
        val state = _uiState.value
        val shouldHold = state.monitoringEnabled || state.alarmActive
        if (shouldHold) {
            if (wakeLock?.isHeld != true) {
                runCatching {
                    val powerManager = getSystemService(PowerManager::class.java)
                    wakeLock = powerManager
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:price-monitor")
                        .apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                }
            }
            if (wifiLock?.isHeld != true) {
                runCatching {
                    val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
                    val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wifiManager
                        .createWifiLock(wifiMode, "$packageName:price-monitor-wifi")
                        .apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                }
            }
        } else {
            releaseDeviceLocks()
        }
    }

    private fun releaseDeviceLocks() {
        wakeLock?.let { lock ->
            runCatching {
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
        wakeLock = null
        wifiLock?.let { lock ->
            runCatching {
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
        wifiLock = null
    }

    override fun onDestroy() {
        intentionallyClosed = true
        if (!_uiState.value.monitoringEnabled && !_uiState.value.alarmActive) {
            cancelWatchdogPoll()
        }
        stopHeartbeat()
        stopMonitorPoll()
        stopRestFallback()
        reconnectJob?.cancel()
        webSocket?.close(1000, "service destroyed")
        alertPlayer.close()
        releaseDeviceLocks()
        client.dispatcher.executorService.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (_uiState.value.monitoringEnabled || _uiState.value.alarmActive) {
            startPriceMonitorService(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        private const val HISTORY_WINDOW_MS = 2L * 60L * 60L * 1000L
        private const val MAX_WINDOW_MINUTES = 120.0
        private const val MARK_PRICE_WS_URL = "wss://fstream.binance.com/market/ws/ethusdt@markPrice@1s"
        private const val MARK_PRICE_REST_URL = "https://fapi.binance.com/fapi/v1/premiumIndex?symbol=ETHUSDT"
        private const val CHANNEL_ID = "ethusdt_price_monitor"
        const val ALARM_CHANNEL_ID = "ethusdt_price_alarm_v1"
        private const val NOTIFICATION_ID = 1001
        const val ALARM_NOTIFICATION_ID = 1002
        const val ACTION_STOP_ALARM = "cn.rakumo.pricealert.STOP_ALARM"
        const val ACTION_TRIGGER_ALARM = "cn.rakumo.pricealert.TRIGGER_ALARM"
        const val ACTION_WATCHDOG_POLL = "cn.rakumo.pricealert.WATCHDOG_POLL"
        const val EXTRA_ALERT_MESSAGE = "alert_message"
        private const val MANUAL_BASELINE_KIND = "manual apex"
        private const val MONITOR_REST_POLL_MS = 5_000L
        const val WATCHDOG_POLL_MS = 10_000L
    }
}

fun schedulePriceWatchdog(context: Context) {
    val manager = context.getSystemService(AlarmManager::class.java)
    val triggerAt = System.currentTimeMillis() + PriceMonitorService.WATCHDOG_POLL_MS
    val operation = priceWatchdogIntent(context)
    val showIntent = PendingIntent.getActivity(
        context,
        5,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    runCatching {
        manager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAt, showIntent),
            operation,
        )
    }.onFailure {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
            }
        } else {
            runCatching {
                manager.set(AlarmManager.RTC_WAKEUP, triggerAt, operation)
            }
        }
    }
}

fun cancelPriceWatchdog(context: Context) {
    runCatching {
        context.getSystemService(AlarmManager::class.java).cancel(priceWatchdogIntent(context))
    }
}

private fun priceWatchdogIntent(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
        context,
        4,
        Intent(context, PriceWatchdogReceiver::class.java).setAction(PriceMonitorService.ACTION_WATCHDOG_POLL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

class PriceWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == PriceMonitorService.ACTION_WATCHDOG_POLL) {
            val pendingResult = goAsync()
            Thread({
                try {
                    runBackgroundPriceCheck(context.applicationContext)
                } finally {
                    pendingResult.finish()
                }
            }, "ethusdt-background-price-check").start()
        }
    }

    private fun runBackgroundPriceCheck(context: Context) {
        val wakeLock = runCatching {
            context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:price-watchdog-receiver")
                .apply {
                    setReferenceCounted(false)
                    acquire(20_000L)
                }
        }.getOrNull()
        val runtimeStore = PriceMonitorRuntimeStore(context)
        try {
            val receiverStart = System.currentTimeMillis()
            val initialRuntime = runtimeStore.load()
            runtimeStore.save(
                initialRuntime.copy(
                    lastReceiverStartTimeMs = receiverStart,
                    lastReceiverError = "",
                )
            )
            if (!initialRuntime.monitoringEnabled) {
                cancelPriceWatchdog(context)
                runtimeStore.save(initialRuntime.copy(lastReceiverFinishTimeMs = System.currentTimeMillis()))
                return
            }

            val settings = PriceAlertSettingsStore(context).load()
            val snapshot = runCatching { fetchMarkPriceSnapshot() }.getOrElse { error ->
                val failedRuntime = runtimeStore.load()
                runtimeStore.save(
                    failedRuntime.copy(
                        lastReceiverFinishTimeMs = System.currentTimeMillis(),
                        lastReceiverError = error.message.orEmpty(),
                    )
                )
                schedulePriceWatchdog(context)
                runCatching {
                    startPriceMonitorService(context, PriceMonitorService.ACTION_WATCHDOG_POLL)
                }
                return
            }

            val runtime = runtimeStore.load()
            val outcome = evaluateBackgroundPrice(
                settings = settings,
                runtime = runtime,
                pricePoint = PricePoint(snapshot.timestampMs, snapshot.price),
            )
            runtimeStore.save(
                outcome.runtime.copy(
                    lastReceiverFinishTimeMs = System.currentTimeMillis(),
                    lastReceiverError = "",
                )
            )

            if (outcome.alertMessage == null) {
                schedulePriceWatchdog(context)
                runCatching {
                    startPriceMonitorService(context, PriceMonitorService.ACTION_WATCHDOG_POLL)
                }
                return
            }

            cancelPriceWatchdog(context)
            showBackgroundAlarmNotification(context, outcome.alertMessage)
            runCatching {
                startPriceMonitorService(
                    context = context,
                    action = PriceMonitorService.ACTION_TRIGGER_ALARM,
                    alertMessage = outcome.alertMessage,
                )
            }
        } finally {
            wakeLock?.let { lock ->
                runCatching {
                    if (lock.isHeld) {
                        lock.release()
                    }
                }
            }
        }
    }

    private fun fetchMarkPriceSnapshot(): MarkPriceSnapshot {
        val client = OkHttpClient.Builder()
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/premiumIndex?symbol=ETHUSDT")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val data = JSONObject(response.body?.string().orEmpty())
            val price = data.optString("markPrice").toDoubleOrNull()
                ?: throw IOException("missing markPrice")
            val timestampMs = data.optLong("time", System.currentTimeMillis())
            return MarkPriceSnapshot(price = price, timestampMs = timestampMs)
        }
    }
}

fun showBackgroundAlarmNotification(context: Context, message: String) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    PriceMonitorService.ALARM_CHANNEL_ID,
                    "ETHUSDT price alarms",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Urgent price movement alarms"
                    enableVibration(true)
                }
            )
        }
    }
    val launchIntent = PendingIntent.getActivity(
        context,
        20,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val stopIntent = PendingIntent.getService(
        context,
        21,
        Intent(context, PriceMonitorService::class.java).setAction(PriceMonitorService.ACTION_STOP_ALARM),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Notification.Builder(context, PriceMonitorService.ALARM_CHANNEL_ID)
    } else {
        @Suppress("DEPRECATION")
        Notification.Builder(context)
    }
    val notification = builder
        .setSmallIcon(android.R.drawable.ic_dialog_alert)
        .setContentTitle("ETHUSDT alert")
        .setContentText(message)
        .setStyle(Notification.BigTextStyle().bigText(message))
        .setContentIntent(launchIntent)
        .setFullScreenIntent(launchIntent, true)
        .setCategory(Notification.CATEGORY_ALARM)
        .setPriority(Notification.PRIORITY_MAX)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(true)
        .setAutoCancel(false)
        .setOnlyAlertOnce(false)
        .setDefaults(Notification.DEFAULT_ALL)
        .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
        .build()
    runCatching {
        context.getSystemService(NotificationManager::class.java)
            .notify(PriceMonitorService.ALARM_NOTIFICATION_ID, notification)
    }
}

data class MarkPriceSnapshot(
    val price: Double,
    val timestampMs: Long,
)

data class BackgroundPriceOutcome(
    val runtime: PriceMonitorRuntimeState,
    val alertMessage: String?,
)

fun evaluateBackgroundPrice(
    settings: AlertSettings,
    runtime: PriceMonitorRuntimeState,
    pricePoint: PricePoint,
): BackgroundPriceOutcome {
    val history = (runtime.priceHistory + pricePoint)
        .filter { it.timestampMs >= pricePoint.timestampMs - 2L * 60L * 60L * 1000L }
    val rollingStartedAt = runtime.rollingMonitoringStartedAtMs
    val alertMessage = when (settings.alertMode) {
        AlertMode.RollingWindow -> {
            val windowMs = (settings.windowMinutes * 60_000.0).toLong().coerceAtLeast(1L)
            val cutoff = maxOf(pricePoint.timestampMs - windowMs, rollingStartedAt ?: Long.MIN_VALUE)
            val windowStats = computeRollingWindowStats(history.filter { it.timestampMs >= cutoff })
            val move = windowStats?.let {
                computeRollingWindowMove(pricePoint.price, it.lowPrice, it.highPrice).movePercent
            }
            if (move != null && kotlin.math.abs(move) >= settings.thresholdPercent) {
                val direction = if (move >= 0.0) "up" else "down"
                "ETHUSDT moved $direction ${formatPercent(kotlin.math.abs(move))} within ${formatEditable(settings.windowMinutes)}m to ${formatPrice(pricePoint.price)}. Monitoring turned off."
            } else {
                null
            }
        }
        AlertMode.Baseline -> {
            val baseline = runtime.baselinePrice ?: pricePoint.price
            val move = computeMovePercent(pricePoint.price, baseline)
            if (runtime.baselinePrice != null && kotlin.math.abs(move) >= settings.thresholdPercent) {
                val direction = if (move >= 0.0) "up" else "down"
                "ETHUSDT moved $direction ${formatPercent(kotlin.math.abs(move))} from baseline ${formatPrice(baseline)} to ${formatPrice(pricePoint.price)}. Monitoring turned off."
            } else {
                null
            }
        }
    }

    return BackgroundPriceOutcome(
        runtime = runtime.copy(
            monitoringEnabled = alertMessage == null && runtime.monitoringEnabled,
            baselinePrice = runtime.baselinePrice ?: if (settings.alertMode == AlertMode.Baseline) pricePoint.price else null,
            baselineKind = runtime.baselineKind.ifBlank {
                if (settings.alertMode == AlertMode.Baseline) "background current price" else ""
            },
            rollingMonitoringStartedAtMs = if (alertMessage == null) rollingStartedAt else null,
            priceHistory = history,
        ),
        alertMessage = alertMessage,
    )
}

data class PriceMonitorRuntimeState(
    val monitoringEnabled: Boolean = false,
    val baselinePrice: Double? = null,
    val baselineKind: String = "",
    val manualBaselineText: String = "",
    val rollingMonitoringStartedAtMs: Long? = null,
    val priceHistory: List<PricePoint> = emptyList(),
    val lastReceiverStartTimeMs: Long? = null,
    val lastReceiverFinishTimeMs: Long? = null,
    val lastReceiverError: String = "",
)

class PriceMonitorRuntimeStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("price-monitor-runtime", Context.MODE_PRIVATE)

    fun load(): PriceMonitorRuntimeState {
        val baselinePrice = if (prefs.contains(KEY_BASELINE_PRICE)) {
            Double.fromBits(prefs.getLong(KEY_BASELINE_PRICE, 0L))
        } else {
            null
        }
        val rollingStartedAt = if (prefs.contains(KEY_ROLLING_STARTED_AT_MS)) {
            prefs.getLong(KEY_ROLLING_STARTED_AT_MS, 0L).takeIf { it > 0L }
        } else {
            null
        }
        return PriceMonitorRuntimeState(
            monitoringEnabled = prefs.getBoolean(KEY_MONITORING_ENABLED, false),
            baselinePrice = baselinePrice,
            baselineKind = prefs.getString(KEY_BASELINE_KIND, "") ?: "",
            manualBaselineText = prefs.getString(KEY_MANUAL_BASELINE_TEXT, "") ?: "",
            rollingMonitoringStartedAtMs = rollingStartedAt,
            priceHistory = loadPriceHistory(),
            lastReceiverStartTimeMs = prefs.getLong(KEY_LAST_RECEIVER_START_MS, 0L).takeIf { it > 0L },
            lastReceiverFinishTimeMs = prefs.getLong(KEY_LAST_RECEIVER_FINISH_MS, 0L).takeIf { it > 0L },
            lastReceiverError = prefs.getString(KEY_LAST_RECEIVER_ERROR, "") ?: "",
        )
    }

    fun save(state: PriceMonitorRuntimeState) {
        prefs.edit()
            .putBoolean(KEY_MONITORING_ENABLED, state.monitoringEnabled)
            .putString(KEY_BASELINE_KIND, state.baselineKind)
            .putString(KEY_MANUAL_BASELINE_TEXT, state.manualBaselineText)
            .putString(KEY_PRICE_HISTORY_JSON, serializePriceHistory(state.priceHistory))
            .putLong(KEY_LAST_RECEIVER_START_MS, state.lastReceiverStartTimeMs ?: 0L)
            .putLong(KEY_LAST_RECEIVER_FINISH_MS, state.lastReceiverFinishTimeMs ?: 0L)
            .putString(KEY_LAST_RECEIVER_ERROR, state.lastReceiverError)
            .apply {
                if (state.baselinePrice == null) {
                    remove(KEY_BASELINE_PRICE)
                } else {
                    putLong(KEY_BASELINE_PRICE, state.baselinePrice.toBits())
                }
                if (state.rollingMonitoringStartedAtMs == null) {
                    remove(KEY_ROLLING_STARTED_AT_MS)
                } else {
                    putLong(KEY_ROLLING_STARTED_AT_MS, state.rollingMonitoringStartedAtMs)
                }
            }
            .apply()
    }

    private fun loadPriceHistory(): List<PricePoint> {
        val raw = prefs.getString(KEY_PRICE_HISTORY_JSON, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val timestampMs = item.optLong("t", 0L)
                    val price = item.optDouble("p", Double.NaN)
                    if (timestampMs > 0L && !price.isNaN()) {
                        add(PricePoint(timestampMs, price))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializePriceHistory(history: List<PricePoint>): String {
        val array = JSONArray()
        for (point in history.takeLast(MAX_STORED_PRICE_POINTS)) {
            array.put(
                JSONObject()
                    .put("t", point.timestampMs)
                    .put("p", point.price)
            )
        }
        return array.toString()
    }

    companion object {
        private const val KEY_MONITORING_ENABLED = "monitoring_enabled"
        private const val KEY_BASELINE_PRICE = "baseline_price"
        private const val KEY_BASELINE_KIND = "baseline_kind"
        private const val KEY_MANUAL_BASELINE_TEXT = "manual_baseline_text"
        private const val KEY_ROLLING_STARTED_AT_MS = "rolling_started_at_ms"
        private const val KEY_PRICE_HISTORY_JSON = "price_history_json"
        private const val KEY_LAST_RECEIVER_START_MS = "last_receiver_start_ms"
        private const val KEY_LAST_RECEIVER_FINISH_MS = "last_receiver_finish_ms"
        private const val KEY_LAST_RECEIVER_ERROR = "last_receiver_error"
        private const val MAX_STORED_PRICE_POINTS = 1_500
    }
}

fun startPriceMonitorService(
    context: Context,
    action: String? = null,
    alertMessage: String? = null,
) {
    val intent = Intent(context, PriceMonitorService::class.java).also {
        if (action != null) {
            it.action = action
        }
        if (alertMessage != null) {
            it.putExtra(PriceMonitorService.EXTRA_ALERT_MESSAGE, alertMessage)
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
    } else {
        context.startService(intent)
    }
}
