package za.co.teambeast.phoneguard

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

data class PanicSettings(
    val whatsappNumbers: List<String>,
    val telegramChatIds: List<String>,
    val blockScreenshots: Boolean
)

object PanicContactsStore {
    private const val PREFS = "panic_prefs"
    private const val KEY_WA = "wa_"
    private const val KEY_TG = "tg_"
    private const val KEY_SECURE = "block_screenshots"

    fun load(context: Context): PanicSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return PanicSettings(
            whatsappNumbers = (0 until 3).map { p.getString("$KEY_WA$it", "").orEmpty() },
            telegramChatIds = (0 until 3).map { p.getString("$KEY_TG$it", "").orEmpty() },
            blockScreenshots = p.getBoolean(KEY_SECURE, true)
        )
    }

    fun save(context: Context, settings: PanicSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            (0 until 3).forEach { i ->
                putString("$KEY_WA$i", settings.whatsappNumbers.getOrElse(i) { "" }.trim())
                putString("$KEY_TG$i", settings.telegramChatIds.getOrElse(i) { "" }.trim())
            }
            putBoolean(KEY_SECURE, settings.blockScreenshots)
            apply()
        }
    }

    fun normalizeZaPhone(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length == 10 && digits.startsWith("0") -> "27" + digits.drop(1)
            digits.startsWith("27") && digits.length >= 11 -> digits
            else -> digits
        }
    }
}

data class PanicSession(val viewToken: String, val writeKey: String, val liveUrl: String)

object PanicApiClient {
    private const val BASE_URL = "https://teambeast-robert.cloud"

    fun startPanic(
        lat: Double?,
        lng: Double?,
        accuracy: Float?,
        wifiInfo: String,
        bluetoothInfo: String,
        telegramChatIds: List<String>
    ): PanicSession {
        val body = JSONObject().apply {
            if (lat != null && lng != null) {
                put("lat", lat)
                put("lng", lng)
            }
            if (accuracy != null) put("accuracy", accuracy.toDouble())
            put("wifiInfo", wifiInfo)
            put("bluetoothInfo", bluetoothInfo)
            put("telegramChatIds", JSONArray(telegramChatIds.filter { it.isNotBlank() }.take(3)))
        }
        val resp = postJson("$BASE_URL/panic/v1/start", body, null)
        return PanicSession(resp.getString("viewToken"), resp.getString("writeKey"), resp.getString("liveUrl"))
    }

    fun updateLocation(
        session: PanicSession,
        lat: Double,
        lng: Double,
        accuracy: Float,
        wifiInfo: String,
        bluetoothInfo: String
    ) {
        val body = JSONObject().apply {
            put("token", session.viewToken)
            put("lat", lat)
            put("lng", lng)
            put("accuracy", accuracy.toDouble())
            put("wifiInfo", wifiInfo)
            put("bluetoothInfo", bluetoothInfo)
        }
        postJson("$BASE_URL/panic/v1/update", body, session.writeKey)
    }

    fun uploadFrame(session: PanicSession, jpegBytes: ByteArray) {
        val conn = (URL("$BASE_URL/panic/v1/frame/${session.viewToken}").openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 6_000
            readTimeout = 6_000
            setRequestProperty("Content-Type", "image/jpeg")
            setRequestProperty("X-Write-Key", session.writeKey)
        }
        try {
            conn.outputStream.use { it.write(jpegBytes) }
            if (conn.responseCode !in 200..299) error("Frame HTTP ${conn.responseCode}")
        } finally {
            conn.disconnect()
        }
    }

    fun stopPanic(session: PanicSession) {
        postJson("$BASE_URL/panic/v1/stop", JSONObject().apply { put("token", session.viewToken) }, session.writeKey)
    }

    private fun postJson(url: String, body: JSONObject, writeKey: String?): JSONObject {
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Content-Type", "application/json")
            if (!writeKey.isNullOrBlank()) setRequestProperty("X-Write-Key", writeKey)
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) error("HTTP $code: $text")
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}

data class PanicRuntimeState(
    val isActive: Boolean = false,
    val liveUrl: String? = null,
    val framesSent: Int = 0,
    val lastLat: Double? = null,
    val lastLng: Double? = null,
    val statusNote: String = "Standby"
)

class PanicForegroundService : LifecycleService() {

    companion object {
        const val ACTION_START = "za.co.teambeast.phoneguard.START_PANIC"
        const val ACTION_STOP = "za.co.teambeast.phoneguard.STOP_PANIC"
        private const val CHANNEL_ID = "teambeast_panic_channel"
        private const val NOTIF_ID = 911
        private val BLE_SOS_UUID = UUID.fromString("7e4b0911-5a00-4b22-9110-7e4b00000911")

        private val _state = MutableStateFlow(PanicRuntimeState())
        val state: StateFlow<PanicRuntimeState> = _state.asStateFlow()

        fun start(context: Context) {
            val i = Intent(context, PanicForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            val i = Intent(context, PanicForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(i)
        }
    }

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var activeSession: PanicSession? = null
    private var lastFrameSentAt = 0L
    private var lastLocSentAt = 0L
    private var bleAdvertiser: BluetoothLeAdvertiser? = null
    private var bleCallback: AdvertiseCallback? = null
    private val locationListener = LocationListener { loc -> onNewLocation(loc) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> stopPanicAndSelf()
            ACTION_START -> beginPanic()
        }
        return START_NOT_STICKY
    }

    private fun beginPanic() {
        if (activeSession != null) return
        ensureNotificationChannel()
        val notif = buildNotification("Starting emergency stream...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }

        _state.value = PanicRuntimeState(isActive = true, statusNote = "Connecting to server...")
        val settings = PanicContactsStore.load(this)
        val initialLoc = getBestLastKnownLocation()
        val (wifi, bt) = readSafetyContext()

        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                PanicApiClient.startPanic(
                    lat = initialLoc?.latitude,
                    lng = initialLoc?.longitude,
                    accuracy = initialLoc?.accuracy,
                    wifiInfo = wifi,
                    bluetoothInfo = bt,
                    telegramChatIds = settings.telegramChatIds
                )
            }.onSuccess { session ->
                activeSession = session
                _state.value = _state.value.copy(
                    liveUrl = session.liveUrl,
                    lastLat = initialLoc?.latitude,
                    lastLng = initialLoc?.longitude,
                    statusNote = "Live — responders notified"
                )
                updateNotification("Live stream active • Tap to open")
            }.onFailure { err ->
                _state.value = PanicRuntimeState(isActive = false, statusNote = "Server error: ${err.message ?: "offline"}")
                stopSelf()
            }
        }

        startLocationUpdates()
        startCameraAnalysis()
        startBleSosBeacon()
    }

    private fun onNewLocation(loc: Location) {
        val now = SystemClock.elapsedRealtime()
        _state.value = _state.value.copy(lastLat = loc.latitude, lastLng = loc.longitude)
        val session = activeSession ?: return
        if (now - lastLocSentAt < 4_000L) return
        lastLocSentAt = now
        val (wifi, bt) = readSafetyContext()
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                PanicApiClient.updateLocation(session, loc.latitude, loc.longitude, loc.accuracy, wifi, bt)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 3_000L, 2f, locationListener)
            } else {
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3_000L, 2f, locationListener)
                }
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5_000L, 5f, locationListener)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(): Location? {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return null
        val lm = getSystemService(LocationManager::class.java) ?: return null
        return lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }

    private fun startCameraAnalysis() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
            val resSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { image ->
                try {
                    val session = activeSession
                    val now = SystemClock.elapsedRealtime()
                    if (session != null && now - lastFrameSentAt >= 1_500L) {
                        lastFrameSentAt = now
                        val bmp = image.toBitmap()
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                        bmp.recycle()
                        runCatching {
                            PanicApiClient.uploadFrame(session, baos.toByteArray())
                            _state.value = _state.value.copy(framesSent = _state.value.framesSent + 1)
                        }
                    }
                } finally {
                    image.close()
                }
            }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startBleSosBeacon() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
        ) return
        runCatching {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
            if (!adapter.isEnabled) return
            val advertiser = adapter.bluetoothLeAdvertiser ?: return
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .build()
            val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(BLE_SOS_UUID)).build()
            val cb = object : AdvertiseCallback() {}
            advertiser.startAdvertising(settings, data, cb)
            bleAdvertiser = advertiser
            bleCallback = cb
        }
    }

    @SuppressLint("MissingPermission")
    private fun readSafetyContext(): Pair<String, String> {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val wifiLabel = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) (caps.transportInfo as? WifiInfo)?.ssid?.trim('"') else null
                if (!ssid.isNullOrBlank() && ssid != "<unknown ssid>") "Wi-Fi ($ssid)" else "Wi-Fi connected"
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            else -> "Connected"
        }
        val btLabel = runCatching {
            val hasBt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!hasBt) "Permission not granted" else {
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter?.isEnabled == true) "On (${adapter.bondedDevices?.size ?: 0} paired)" else "Off"
            }
        }.getOrDefault("Unknown")
        return wifiLabel to btLabel
    }

    private fun stopPanicAndSelf() {
        val session = activeSession
        activeSession = null
        lifecycleScope.launch(Dispatchers.IO) {
            if (session != null) runCatching { PanicApiClient.stopPanic(session) }
        }
        _state.value = PanicRuntimeState(isActive = false, statusNote = "Emergency ended")
        stopSelf()
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(locationListener) }
        runCatching { ProcessCameraProvider.getInstance(this).get().unbindAll() }
        runCatching { bleCallback?.let { bleAdvertiser?.stopAdvertising(it) } }
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Panic Emergency Stream", NotificationManager.IMPORTANCE_HIGH)
        )
    }
@SuppressLint("MissingPermission")
    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(this, 1, Intent(this, PanicForegroundService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("TeamBeast Guard Panic")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop Panic", stopIntent)
            .build()
    }
}
