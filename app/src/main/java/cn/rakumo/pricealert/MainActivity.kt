package cn.rakumo.pricealert

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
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
import androidx.compose.material3.OutlinedButton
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
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<PriceAlertViewModel>()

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
                viewModel.refreshAll()
            }
            PriceAlertApp(
                state = uiState,
                onServerUrlChange = viewModel::updateServerUrlText,
                onServerTokenChange = viewModel::updateServerTokenText,
                onServerEmailChange = viewModel::updateServerEmailText,
                onRefresh = viewModel::refreshAll,
                onEdit = viewModel::editSubscription,
                onNew = viewModel::newSubscription,
                onSave = viewModel::saveEditor,
                onDelete = viewModel::deleteEditingSubscription,
                onCancelEdit = viewModel::cancelEdit,
                onSetEnabled = viewModel::setSubscriptionEnabled,
                onFieldChange = viewModel::updateEditorField,
            )
        }
    }
}

data class ServerSettings(
    val serverUrl: String = "https://api.cjj365.cc",
    val apiToken: String = "",
    val email: String = "",
)

class PriceAlertServerSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("price-alert-server-settings", Context.MODE_PRIVATE)

    fun load(): ServerSettings = ServerSettings(
        serverUrl = prefs.getString(KEY_SERVER_URL, "https://api.cjj365.cc") ?: "https://api.cjj365.cc",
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

data class PriceAlertSubscription(
    val id: Long,
    val venue: String,
    val market: String,
    val symbol: String,
    val streamKind: String,
    val thresholdPercent: Double,
    val windowSeconds: Int,
    val cooldownSeconds: Int,
    val disableAfterAlert: Boolean,
    val enabled: Boolean,
    val marketStatus: String,
    val marketError: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): PriceAlertSubscription = PriceAlertSubscription(
            id = obj.optLong("id"),
            venue = obj.optString("venue", "binance"),
            market = obj.optString("market", "futures_usdm"),
            symbol = obj.optString("symbol", ""),
            streamKind = obj.optString("stream_kind", "mark_price"),
            thresholdPercent = obj.optDouble("threshold_percent", 1.0),
            windowSeconds = obj.optInt("window_seconds", 1800),
            cooldownSeconds = obj.optInt("cooldown_seconds", 180),
            disableAfterAlert = obj.optBoolean("disable_after_alert", false),
            enabled = obj.optBoolean("enabled", true),
            marketStatus = obj.optString("market_status", ""),
            marketError = obj.optString("market_error", ""),
        )
    }
}

data class PriceAlertEvent(
    val symbol: String,
    val direction: String,
    val movePercent: Double,
    val currentPrice: Double,
    val eventTimeMs: Long,
    val notifyStatus: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): PriceAlertEvent = PriceAlertEvent(
            symbol = obj.optString("symbol", ""),
            direction = obj.optString("direction", ""),
            movePercent = obj.optDouble("move_percent", 0.0),
            currentPrice = obj.optDouble("current_price", 0.0),
            eventTimeMs = obj.optLong("event_time_ms", 0L),
            notifyStatus = obj.optString("notify_status", ""),
        )
    }
}

data class PriceAlertEditorState(
    val id: Long? = null,
    val venue: String = "binance",
    val market: String = "futures_usdm",
    val symbol: String = "ETHUSDT",
    val streamKind: String = "mark_price",
    val thresholdPercentText: String = "1.0",
    val windowMinutesText: String = "30",
    val cooldownMinutesText: String = "3",
    val disableAfterAlert: Boolean = false,
    val enabled: Boolean = true,
)

data class PriceAlertStatus(
    val subscriptionCount: Int = 0,
    val enabledSubscriptionCount: Int = 0,
    val planName: String = "",
    val billingStatus: String = "",
    val smsRemaining: Int? = null,
    val emailRemaining: Int? = null,
) {
    companion object {
        fun fromJson(obj: JSONObject): PriceAlertStatus = PriceAlertStatus(
            subscriptionCount = obj.optInt("subscription_count", 0),
            enabledSubscriptionCount = obj.optInt("enabled_subscription_count", 0),
            planName = obj.optString("plan_name", ""),
            billingStatus = obj.optString("billing_status", ""),
            smsRemaining = if (obj.has("sms_remaining")) obj.optInt("sms_remaining") else null,
            emailRemaining = if (obj.has("email_remaining")) obj.optInt("email_remaining") else null,
        )
    }
}

data class PriceAlertUiState(
    val serverUrlText: String = "https://api.cjj365.cc",
    val serverTokenText: String = "",
    val serverEmailText: String = "",
    val message: String = "",
    val loading: Boolean = false,
    val subscriptions: List<PriceAlertSubscription> = emptyList(),
    val recentEvents: List<PriceAlertEvent> = emptyList(),
    val status: PriceAlertStatus = PriceAlertStatus(),
    val editor: PriceAlertEditorState? = null,
)

class PriceAlertViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val settingsStore = PriceAlertServerSettingsStore(appContext)
    private val httpClient = OkHttpClient()

    private val _uiState = MutableStateFlow(
        settingsStore.load().let { settings ->
            PriceAlertUiState(
                serverUrlText = settings.serverUrl,
                serverTokenText = settings.apiToken,
                serverEmailText = settings.email,
            )
        }
    )
    val uiState: StateFlow<PriceAlertUiState> = _uiState

    init {
        GetuiDeviceRegistrar.tryRegister(appContext)
    }

    fun updateServerUrlText(raw: String) {
        _uiState.update { it.copy(serverUrlText = raw) }
        saveServerSettings()
    }

    fun updateServerTokenText(raw: String) {
        _uiState.update { it.copy(serverTokenText = raw) }
        saveServerSettings()
        GetuiDeviceRegistrar.tryRegister(appContext)
    }

    fun updateServerEmailText(raw: String) {
        _uiState.update { it.copy(serverEmailText = raw) }
        saveServerSettings()
    }

    fun refreshAll() {
        if (_uiState.value.serverTokenText.isBlank()) {
            _uiState.update { it.copy(message = "请先填写 Rakumo API Token。") }
            return
        }
        _uiState.update { it.copy(loading = true, message = "正在刷新提醒...") }
        serverRequest("GET", "/apiv1/me/price-alert/subscriptions") { body ->
            val subscriptions = extractArray(body, "subscriptions", "items", "data")
                .map { PriceAlertSubscription.fromJson(it) }
            _uiState.update { it.copy(subscriptions = subscriptions) }
            refreshStatusAndEvents()
        }
    }

    private fun refreshStatusAndEvents() {
        serverRequest("GET", "/apiv1/me/price-alert/status") { body ->
            _uiState.update { it.copy(status = PriceAlertStatus.fromJson(extractObject(body))) }
            serverRequest("GET", "/apiv1/me/price-alert/events?limit=20") { eventsBody ->
                val events = extractArray(eventsBody, "events", "items", "data")
                    .map { PriceAlertEvent.fromJson(it) }
                _uiState.update {
                    it.copy(
                        recentEvents = events,
                        loading = false,
                        message = "已刷新 ${it.subscriptions.size} 个提醒。",
                    )
                }
            }
        }
    }

    fun newSubscription() {
        _uiState.update { it.copy(editor = PriceAlertEditorState(), message = "新建提醒") }
    }

    fun editSubscription(subscription: PriceAlertSubscription) {
        _uiState.update {
            it.copy(
                editor = PriceAlertEditorState(
                    id = subscription.id,
                    venue = subscription.venue,
                    market = subscription.market,
                    symbol = subscription.symbol,
                    streamKind = subscription.streamKind,
                    thresholdPercentText = formatNumber(subscription.thresholdPercent),
                    windowMinutesText = (subscription.windowSeconds / 60).coerceAtLeast(1).toString(),
                    cooldownMinutesText = (subscription.cooldownSeconds / 60).coerceAtLeast(0).toString(),
                    disableAfterAlert = subscription.disableAfterAlert,
                    enabled = subscription.enabled,
                ),
                message = "正在编辑 ${subscription.symbol}",
            )
        }
    }

    fun cancelEdit() {
        _uiState.update { it.copy(editor = null, message = "") }
    }

    fun updateEditorField(transform: (PriceAlertEditorState) -> PriceAlertEditorState) {
        _uiState.update { state ->
            val editor = state.editor ?: return@update state
            state.copy(editor = transform(editor))
        }
    }

    fun saveEditor() {
        val editor = _uiState.value.editor ?: return
        val symbol = editor.symbol.trim().uppercase(Locale.US)
        if (symbol.isBlank()) {
            _uiState.update { it.copy(message = "交易对不能为空。") }
            return
        }
        val threshold = editor.thresholdPercentText.toDoubleOrNull()
        val windowMinutes = editor.windowMinutesText.toIntOrNull()
        val cooldownMinutes = editor.cooldownMinutesText.toIntOrNull()
        if (threshold == null || threshold <= 0.0 || windowMinutes == null || windowMinutes <= 0) {
            _uiState.update { it.copy(message = "请填写有效的涨跌幅和时间窗口。") }
            return
        }
        val body = JSONObject()
            .put("venue", editor.venue.trim().ifBlank { "binance" })
            .put("market", editor.market.trim().ifBlank { "futures_usdm" })
            .put("symbol", symbol)
            .put("stream_kind", editor.streamKind.trim().ifBlank { "mark_price" })
            .put("threshold_percent", threshold)
            .put("window_seconds", windowMinutes * 60)
            .put("cooldown_seconds", (cooldownMinutes ?: 0) * 60)
            .put("disable_after_alert", editor.disableAfterAlert)
            .put("enabled", editor.enabled)

        val id = editor.id
        val method = if (id == null) "POST" else "PUT"
        val path = if (id == null) {
            "/apiv1/me/price-alert/subscriptions"
        } else {
            "/apiv1/me/price-alert/subscriptions/$id"
        }
        _uiState.update { it.copy(loading = true, message = "正在保存提醒...") }
        serverRequest(method, path, body) {
            _uiState.update { it.copy(editor = null, message = "提醒已保存。") }
            refreshAll()
        }
    }

    fun deleteEditingSubscription() {
        val id = _uiState.value.editor?.id ?: return
        _uiState.update { it.copy(loading = true, message = "正在删除提醒...") }
        serverRequest("DELETE", "/apiv1/me/price-alert/subscriptions/$id") {
            _uiState.update { it.copy(editor = null, message = "提醒已删除。") }
            refreshAll()
        }
    }

    fun setSubscriptionEnabled(subscription: PriceAlertSubscription, enabled: Boolean) {
        val suffix = if (enabled) "enable" else "disable"
        _uiState.update { it.copy(loading = true, message = if (enabled) "正在启用提醒..." else "正在停用提醒...") }
        serverRequest("POST", "/apiv1/me/price-alert/subscriptions/${subscription.id}/$suffix") {
            refreshAll()
        }
    }

    private fun serverRequest(
        method: String,
        path: String,
        body: JSONObject = JSONObject(),
        onSuccess: (JSONObject) -> Unit,
    ) {
        val state = _uiState.value
        val baseUrl = state.serverUrlText.trim().trimEnd('/')
        val token = state.serverTokenText.trim()
        if (baseUrl.isBlank()) {
            _uiState.update { it.copy(loading = false, message = "服务器地址不能为空。") }
            return
        }
        val requestBuilder = Request.Builder()
            .url(baseUrl + path)
            .header("Accept", "application/json")
        if (token.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer $token")
        }
        when (method) {
            "POST" -> requestBuilder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            "PUT" -> requestBuilder.put(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            "DELETE" -> requestBuilder.delete()
            else -> requestBuilder.get()
        }
        httpClient.newCall(requestBuilder.build()).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    _uiState.update {
                        it.copy(loading = false, message = "请求失败：${e.message.orEmpty()}")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val raw = it.body?.string().orEmpty()
                        if (!it.isSuccessful) {
                            _uiState.update { current ->
                                current.copy(loading = false, message = "服务器返回 ${it.code}：$raw")
                            }
                            return
                        }
                        val parsed = if (raw.isBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
                        saveServerSettings()
                        GetuiDeviceRegistrar.tryRegister(appContext)
                        onSuccess(parsed)
                    }
                }
            }
        )
    }

    private fun saveServerSettings() {
        val state = _uiState.value
        settingsStore.save(
            ServerSettings(
                serverUrl = state.serverUrlText,
                apiToken = state.serverTokenText,
                email = state.serverEmailText,
            )
        )
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

@Composable
fun PriceAlertApp(
    state: PriceAlertUiState,
    onServerUrlChange: (String) -> Unit,
    onServerTokenChange: (String) -> Unit,
    onServerEmailChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onEdit: (PriceAlertSubscription) -> Unit,
    onNew: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onCancelEdit: () -> Unit,
    onSetEnabled: (PriceAlertSubscription, Boolean) -> Unit,
    onFieldChange: ((PriceAlertEditorState) -> PriceAlertEditorState) -> Unit,
) {
    MaterialTheme {
        Scaffold { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Rakumo 价格提醒", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("价格监控在服务器执行，手机只负责管理提醒和接收 App 推送。")
                SettingsCard(
                    state = state,
                    onServerUrlChange = onServerUrlChange,
                    onServerTokenChange = onServerTokenChange,
                    onServerEmailChange = onServerEmailChange,
                    onRefresh = onRefresh,
                )
                StatusCard(state)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onNew) { Text("新建提醒") }
                    OutlinedButton(onClick = onRefresh, enabled = !state.loading) { Text("刷新") }
                }
                state.editor?.let {
                    EditorCard(
                        editor = it,
                        onFieldChange = onFieldChange,
                        onSave = onSave,
                        onDelete = onDelete,
                        onCancel = onCancelEdit,
                    )
                }
                SubscriptionList(
                    subscriptions = state.subscriptions,
                    onEdit = onEdit,
                    onSetEnabled = onSetEnabled,
                )
                RecentEventsCard(state.recentEvents)
                if (state.message.isNotBlank()) {
                    Text(state.message, color = if (state.loading) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    state: PriceAlertUiState,
    onServerUrlChange: (String) -> Unit,
    onServerTokenChange: (String) -> Unit,
    onServerEmailChange: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("账号连接", fontWeight = FontWeight.Bold)
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = state.serverUrlText,
                onValueChange = onServerUrlChange,
                label = { Text("Rakumo API 地址") },
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = state.serverTokenText,
                onValueChange = onServerTokenChange,
                label = { Text("API Token") },
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = state.serverEmailText,
                onValueChange = onServerEmailChange,
                label = { Text("邮箱（备注）") },
                singleLine = true,
            )
            Button(onClick = onRefresh, enabled = !state.loading) {
                Text(if (state.loading) "处理中..." else "连接并刷新")
            }
        }
    }
}

@Composable
private fun StatusCard(state: PriceAlertUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("当前状态", fontWeight = FontWeight.Bold)
            Text("提醒：${state.status.enabledSubscriptionCount}/${state.status.subscriptionCount} 个已启用")
            state.status.planName.takeIf { it.isNotBlank() }?.let { Text("套餐：$it") }
            state.status.smsRemaining?.let { Text("短信剩余：$it") }
            state.status.emailRemaining?.let { Text("邮件剩余：$it") }
        }
    }
}

@Composable
private fun SubscriptionList(
    subscriptions: List<PriceAlertSubscription>,
    onEdit: (PriceAlertSubscription) -> Unit,
    onSetEnabled: (PriceAlertSubscription, Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("提醒列表", fontWeight = FontWeight.Bold)
        if (subscriptions.isEmpty()) {
            Text("暂无提醒。")
        }
        subscriptions.forEach { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.symbol, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("${marketLabel(item.market)} · ${streamKindLabel(item.streamKind)}")
                            Text("${formatNumber(item.thresholdPercent)}% / ${item.windowSeconds / 60} 分钟")
                            if (item.marketStatus.isNotBlank()) {
                                Text("交易对状态：${marketStatusLabel(item.marketStatus)}${item.marketError.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}")
                            }
                        }
                        Switch(checked = item.enabled, onCheckedChange = { onSetEnabled(item, it) })
                    }
                    TextButton(onClick = { onEdit(item) }) { Text("编辑") }
                }
            }
        }
    }
}

@Composable
private fun EditorCard(
    editor: PriceAlertEditorState,
    onFieldChange: ((PriceAlertEditorState) -> PriceAlertEditorState) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (editor.id == null) "新建提醒" else "编辑提醒", fontWeight = FontWeight.Bold)
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.symbol,
                onValueChange = { value -> onFieldChange { it.copy(symbol = value) } },
                label = { Text("交易对") },
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.market,
                onValueChange = { value -> onFieldChange { it.copy(market = value) } },
                label = { Text("市场：futures_usdm 或 spot") },
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.streamKind,
                onValueChange = { value -> onFieldChange { it.copy(streamKind = value) } },
                label = { Text("价格类型：mark_price 或 ticker") },
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.thresholdPercentText,
                onValueChange = { value -> onFieldChange { it.copy(thresholdPercentText = value) } },
                label = { Text("涨跌幅百分比") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.windowMinutesText,
                onValueChange = { value -> onFieldChange { it.copy(windowMinutesText = value) } },
                label = { Text("时间窗口（分钟）") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
            )
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = editor.cooldownMinutesText,
                onValueChange = { value -> onFieldChange { it.copy(cooldownMinutesText = value) } },
                label = { Text("通知冷却（分钟）") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
            )
            ToggleRow("触发后自动停用", editor.disableAfterAlert) {
                onFieldChange { state -> state.copy(disableAfterAlert = it) }
            }
            ToggleRow("启用提醒", editor.enabled) {
                onFieldChange { state -> state.copy(enabled = it) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSave) { Text("保存") }
                OutlinedButton(onClick = onCancel) { Text("取消") }
                if (editor.id != null) {
                    OutlinedButton(onClick = onDelete) { Text("删除") }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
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
private fun RecentEventsCard(events: List<PriceAlertEvent>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("最近触发", fontWeight = FontWeight.Bold)
            if (events.isEmpty()) {
                Text("暂无触发记录。")
            }
            events.take(10).forEach { event ->
                Text("${event.symbol} ${directionLabel(event.direction)} ${formatNumber(event.movePercent)}%，当前 ${formatNumber(event.currentPrice)} · ${event.notifyStatus}")
            }
        }
    }
    Spacer(Modifier.height(12.dp))
}

private fun extractObject(root: JSONObject): JSONObject =
    root.optJSONObject("data") ?: root

private fun extractArray(root: JSONObject, vararg keys: String): List<JSONObject> {
    val data = root.optJSONObject("data") ?: root
    for (key in keys) {
        val array = data.optJSONArray(key) ?: root.optJSONArray(key)
        if (array != null) {
            return array.toJsonObjects()
        }
    }
    val direct = root.optJSONArray("data")
    if (direct != null) return direct.toJsonObjects()
    return emptyList()
}

private fun JSONArray.toJsonObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { index -> optJSONObject(index) }

private fun formatNumber(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString() else String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')

private fun marketLabel(market: String): String = when (market) {
    "spot" -> "现货"
    "futures_usdm" -> "U 本位合约"
    else -> market
}

private fun streamKindLabel(kind: String): String = when (kind) {
    "mark_price" -> "标记价格"
    "ticker" -> "最新价"
    else -> kind
}

private fun marketStatusLabel(status: String): String = when (status) {
    "valid" -> "有效"
    "pending" -> "等待验证"
    "invalid_symbol" -> "交易对无效"
    else -> status
}

private fun directionLabel(direction: String): String = when (direction) {
    "up" -> "上涨"
    "down" -> "下跌"
    else -> direction
}
