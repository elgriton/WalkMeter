package com.example.pedometer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class WalkService : Service(), LocationListener, SensorEventListener {
    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private var stepSensor: Sensor? = null
    private var detectorMode = false
    private var baseSteps = -1f
    private var trackedSteps = 0
    private var lastSavedStepCount = 0
    private var route = mutableListOf<TrackPoint>()
    private val telegramExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var telegramSending = false

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        // Prefer the low-power cumulative counter; detector is only the fallback.
        stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        detectorMode = stepSensor == null
        if (stepSensor == null) stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { finishWalk(); return START_NOT_STICKY }
        if (intent?.action == START || WalkStorage.prefs(this).getBoolean("running", false)) beginWalk()
        return START_STICKY
    }

    private fun beginWalk() {
        startForeground(NOTIFICATION_ID, notification())
        route = WalkStorage.points(this).toMutableList()
        trackedSteps = WalkStorage.prefs(this).getInt("steps", 0)
        lastSavedStepCount = trackedSteps
        stepSensor?.let { runCatching { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) } }
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) { finishWalk(); return }
        val interval = WalkStorage.prefs(this).getInt("interval", 60).coerceIn(15, 300) * 1000L
        try {
            val provider = if (fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
            locationManager.requestLocationUpdates(provider, interval, 0f, this, Looper.getMainLooper())
            val cached = locationManager.getLastKnownLocation(provider)
            if (cached != null && System.currentTimeMillis() - cached.time < interval * 2) onLocationChanged(cached)
        } catch (_: SecurityException) { finishWalk() } catch (_: IllegalArgumentException) { finishWalk() }
    }

    override fun onLocationChanged(location: Location) {
        maybeSendTelegramLocation(location)
        val accuracy = location.accuracy
        // Poor fixes are more likely to add noise than useful route detail.
        if (accuracy <= 0f || accuracy > MAX_ACCEPTED_ACCURACY_METERS) return

        if (route.isNotEmpty()) {
            val last = route.last()
            val distance = FloatArray(1)
            Location.distanceBetween(last.lat, last.lon, location.latitude, location.longitude, distance)

            // Require displacement larger than the uncertainty of both GPS fixes.
            val minMovement = maxOf(MIN_MOVEMENT_METERS, maxOf(last.accuracy, accuracy) * ACCURACY_DISTANCE_FACTOR)
            if (distance[0] < minMovement) return

            // A stationary phone can report large GPS jumps. Confirm movement with the step sensor.
            if (stepSensor != null && trackedSteps - lastSavedStepCount < MIN_STEPS_BETWEEN_POINTS) return

            // Reject impossible jumps while keeping the threshold suitable for walking and running.
            val elapsedSeconds = ((location.time - last.time).coerceAtLeast(1_000L)) / 1_000f
            if (distance[0] > elapsedSeconds * MAX_PLAUSIBLE_SPEED_MPS + minMovement) return
        }

        route.add(TrackPoint(location.latitude, location.longitude, location.time, accuracy))
        lastSavedStepCount = trackedSteps
        WalkStorage.savePoints(this, route)
    }

    private fun maybeSendTelegramLocation(location: Location) {
        val prefs = WalkStorage.prefs(this)
        if (!prefs.getBoolean("running", false) || location.accuracy <= 0f || location.accuracy > MAX_ACCEPTED_ACCURACY_METERS) return
        val token = TelegramConfig.token(this)
        val chatId = TelegramConfig.chatId(this)
        if (token.isBlank() || chatId.isBlank()) return

        val now = System.currentTimeMillis()
        if (now - prefs.getLong("telegram_last_sent", 0L) < TELEGRAM_INTERVAL_MS) return
        if (now - prefs.getLong("telegram_last_attempt", 0L) < TELEGRAM_RETRY_DELAY_MS) return
        synchronized(this) {
            if (telegramSending) return
            telegramSending = true
        }
        prefs.edit().putLong("telegram_last_attempt", now).apply()
        val latitude = location.latitude
        val longitude = location.longitude
        val stepCount = trackedSteps
        telegramExecutor.execute {
            val sent = TelegramBotApi.sendLocation(token, chatId, latitude, longitude, stepCount)
            if (sent) prefs.edit().putLong("telegram_last_sent", now).apply()
            telegramSending = false
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (event.sensor.type == Sensor.TYPE_STEP_DETECTOR || detectorMode) {
            trackedSteps++
            WalkStorage.prefs(this).edit().putInt("steps", trackedSteps).apply()
        } else if (event.sensor.type == Sensor.TYPE_STEP_COUNTER) {
            if (baseSteps < 0f) baseSteps = event.values[0] - trackedSteps
            trackedSteps = (event.values[0] - baseSteps).toInt().coerceAtLeast(0)
            WalkStorage.prefs(this).edit().putInt("steps", trackedSteps).apply()
        }
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun finishWalk() {
        runCatching { locationManager.removeUpdates(this) }
        sensorManager.unregisterListener(this)
        val prefs = WalkStorage.prefs(this)
        if (prefs.getBoolean("running", false)) {
            val started = prefs.getLong("started", System.currentTimeMillis())
            WalkStorage.saveWalk(this, Walk(System.currentTimeMillis(), started, System.currentTimeMillis(), prefs.getInt("steps", 0), route.toList()))
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(): Notification {
        val channel = "walk_tracking"
        if (Build.VERSION.SDK_INT >= 26) (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(NotificationChannel(channel, "Запись прогулки", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(this, channel).setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("Идёт запись прогулки").setContentText("Шаги: $trackedSteps · точек маршрута: ${route.size}").setOngoing(true).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { runCatching { locationManager.removeUpdates(this) }; sensorManager.unregisterListener(this); telegramExecutor.shutdown(); super.onDestroy() }

    companion object {
        const val START = "com.example.pedometer.START_WALK"
        const val STOP = "com.example.pedometer.STOP_WALK"
        private const val NOTIFICATION_ID = 34
        private const val MAX_ACCEPTED_ACCURACY_METERS = 35f
        private const val MIN_MOVEMENT_METERS = 12f
        private const val ACCURACY_DISTANCE_FACTOR = 1.25f
        private const val MIN_STEPS_BETWEEN_POINTS = 4
        private const val MAX_PLAUSIBLE_SPEED_MPS = 5f
        private const val TELEGRAM_INTERVAL_MS = 60L * 60L * 1000L
        private const val TELEGRAM_RETRY_DELAY_MS = 10L * 60L * 1000L
    }
}
