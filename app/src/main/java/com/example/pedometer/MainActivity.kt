package com.example.pedometer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import com.example.pedometer.ui.theme.PedometerTheme
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Calendar
import java.util.TimeZone

data class TrackPoint(val lat: Double, val lon: Double, val time: Long, val accuracy: Float = 0f)
data class Walk(val id: Long, val started: Long, val ended: Long, val steps: Int, val points: List<TrackPoint>)

object WalkStorage {
    private const val PREFS = "walk_storage"
    private const val HISTORY = "history"
    private const val ACTIVE = "active"
    private const val COUNT = "steps"
    private const val INTERVAL = "interval"
    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun history(c: Context): List<Walk> = runCatching {
        val a = JSONArray(prefs(c).getString(HISTORY, "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val p = o.getJSONArray("points")
            Walk(o.getLong("id"), o.getLong("started"), o.getLong("ended"), o.getInt("steps"),
                (0 until p.length()).map { j -> p.getJSONObject(j).let { TrackPoint(it.getDouble("lat"), it.getDouble("lon"), it.getLong("time"), it.optDouble("accuracy", 0.0).toFloat()) } })
        }.reversed()
    }.getOrDefault(emptyList())
    fun points(c: Context): List<TrackPoint> = runCatching {
        val a = JSONArray(prefs(c).getString(ACTIVE, "[]")); (0 until a.length()).map { a.getJSONObject(it).let { o -> TrackPoint(o.getDouble("lat"), o.getDouble("lon"), o.getLong("time"), o.optDouble("accuracy", 0.0).toFloat()) } }
    }.getOrDefault(emptyList())
    fun savePoints(c: Context, points: List<TrackPoint>) { prefs(c).edit().putString(ACTIVE, JSONArray().also { a -> points.forEach { a.put(JSONObject().put("lat", it.lat).put("lon", it.lon).put("time", it.time).put("accuracy", it.accuracy)) } }.toString()).apply() }
    fun saveWalk(c: Context, walk: Walk) {
        val a = JSONArray(); (listOf(walk) + history(c).reversed()).take(100).forEach { w ->
            val p = JSONArray(); w.points.forEach { p.put(JSONObject().put("lat", it.lat).put("lon", it.lon).put("time", it.time).put("accuracy", it.accuracy)) }
            a.put(JSONObject().put("id", w.id).put("started", w.started).put("ended", w.ended).put("steps", w.steps).put("points", p))
        }
        prefs(c).edit().putString(HISTORY, a.toString()).putString(ACTIVE, "[]").putBoolean("running", false).apply()
    }
}

class MainActivity : ComponentActivity() {
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true || result[Manifest.permission.ACCESS_COARSE_LOCATION] == true) startWalkService()
    }
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { PedometerTheme { PedometerScreen(::requestAndStart, ::stopWalk) } } }
    private fun requestAndStart() {
        val required = mutableListOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 29) required.add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= 33) required.add(Manifest.permission.POST_NOTIFICATIONS)
        permissions.launch(required.toTypedArray())
    }
    private fun startWalkService() { WalkStorage.prefs(this).edit().putBoolean("running", true).putLong("started", System.currentTimeMillis()).putInt("steps", 0).putLong("telegram_last_sent", 0L).putLong("telegram_last_attempt", 0L).apply(); WalkStorage.savePoints(this, emptyList()); val i = Intent(this, WalkService::class.java).setAction(WalkService.START); if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i) }
    private fun stopWalk() { startService(Intent(this, WalkService::class.java).setAction(WalkService.STOP)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PedometerScreen(startWalk: () -> Unit, stopWalk: () -> Unit) {
    val context = LocalContext.current
    var running by remember { mutableStateOf(WalkStorage.prefs(context).getBoolean("running", false)) }
    var steps by remember { mutableIntStateOf(WalkStorage.prefs(context).getInt("steps", 0)) }
    var points by remember { mutableStateOf(WalkStorage.points(context)) }
    var walks by remember { mutableStateOf(WalkStorage.history(context)) }
    var interval by remember { mutableIntStateOf(WalkStorage.prefs(context).getInt("interval", 60)) }
    var dailyGoal by remember { mutableIntStateOf(WalkStorage.prefs(context).getInt("daily_goal", 6000)) }
    var showSettings by remember { mutableStateOf(false) }
    var telegramToken by remember { mutableStateOf("") }
    var telegramChatId by remember { mutableStateOf("") }
    var telegramSaveError by remember { mutableStateOf<String?>(null) }
    var showCalendar by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<List<TrackPoint>?>(null) }
    var selectedDate by remember { mutableLongStateOf(startOfLocalDay(System.currentTimeMillis())) }
    val (dayStart, nextDayStart) = remember(selectedDate) { localDayBounds(selectedDate) }
    val todayStart = remember { startOfLocalDay(System.currentTimeMillis()) }
    val dayWalks = walks.filter { it.started >= dayStart && it.started < nextDayStart }
    val activeStarted = WalkStorage.prefs(context).getLong("started", 0L)
    val daySteps = dayWalks.sumOf { it.steps } + if (running && activeStarted >= dayStart && activeStarted < nextDayStart) steps else 0
    val datePickerState = rememberDatePickerState(initialSelectedDateMillis = localDateToUtcMillis(selectedDate))
    val sensorManager = remember { context.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager }
    val hasStepSensor = remember { sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_DETECTOR) != null || sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_COUNTER) != null }
    val hasActivityPermission = Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(running) { while (true) { running = WalkStorage.prefs(context).getBoolean("running", false); steps = WalkStorage.prefs(context).getInt("steps", 0); points = WalkStorage.points(context); walks = WalkStorage.history(context); kotlinx.coroutines.delay(1500) } }
    val mapPoints = selected ?: if (dayStart == todayStart && points.isNotEmpty()) points else dayWalks.lastOrNull()?.points.orEmpty()
    val progress = (daySteps.toFloat() / dailyGoal.coerceAtLeast(1)).coerceIn(0f, 1f)
    val ringTrackColor = MaterialTheme.colorScheme.primaryContainer
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Шагомер", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.headlineSmall) },
                actions = { IconButton(onClick = { telegramToken = TelegramConfig.token(context); telegramChatId = TelegramConfig.chatId(context); telegramSaveError = null; showSettings = true }) { Text("⚙", fontSize = 25.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp)
        ) {
            item {
                Box(Modifier.padding(top = 2.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(230.dp)) {
                        val stroke = 13.dp.toPx()
                        drawArc(ringTrackColor, -90f, 360f, false, style = Stroke(stroke, cap = StrokeCap.Round))
                        if (progress > 0f) drawArc(Color(0xFF62B94D), -90f, 360f * progress, false, style = Stroke(stroke, cap = StrokeCap.Round))
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("$daySteps", style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
                        Text("шагов за день", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("из ${"%,d".format(Locale.forLanguageTag("ru-RU"), dailyGoal)}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.fillMaxWidth().height(62.dp).clip(RoundedCornerShape(32.dp))
                            .background(Brush.horizontalGradient(listOf(Color(0xFF70C34A), Color(0xFF43A73E))))
                            .clickable { if (running) stopWalk() else startWalk() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (running) "■" else "▶", color = Color.White, fontSize = 20.sp)
                            Spacer(Modifier.width(12.dp))
                            Text(if (running) "Завершить прогулку" else "Начать прогулку", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (running) Text("В этой прогулке: $steps шагов · ${points.size} точек", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!hasStepSensor) Text("В телефоне не найден датчик шагов", color = MaterialTheme.colorScheme.error)
                    else if (!hasActivityPermission) Text("Разрешите доступ к физической активности", color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    IconButton(onClick = { selectedDate = localDayBounds(selectedDate - 1).first; selected = null }) { Text("‹", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    IconButton(onClick = { datePickerState.selectedDateMillis = localDateToUtcMillis(selectedDate); showCalendar = true }) { Text("▦", fontSize = 21.sp, color = MaterialTheme.colorScheme.primary) }
                    Text(SimpleDateFormat("d MMM yyyy", Locale.forLanguageTag("ru-RU")).format(Date(selectedDate)), modifier = Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { if (dayStart < todayStart) { selectedDate = localDayBounds(nextDayStart).first; selected = null } }, enabled = dayStart < todayStart) { Text("›", fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            item { Text("Маршрут", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            item {
                if (mapPoints.isEmpty()) {
                    Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth().height(190.dp)) {
                        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Text("⌖", fontSize = 38.sp, color = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.height(8.dp))
                            Text("Маршрут появится здесь", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Начните прогулку, чтобы записать путь", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                        }
                    }
                } else {
                    Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().height(230.dp)) { OSMMap(mapPoints, Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp))) }
                    Text("© OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors", Modifier.fillMaxWidth().padding(start = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { Text("Прогулки за ${if (dayStart == todayStart) "сегодня" else "день"}", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            if (dayWalks.isEmpty()) item { Text("За этот день прогулок нет.", Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(dayWalks) { walk ->
                Card(onClick = { selected = walk.points }, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("⌁", color = MaterialTheme.colorScheme.primary, fontSize = 30.sp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(SimpleDateFormat("HH:mm", Locale.forLanguageTag("ru-RU")).format(Date(walk.started)), fontWeight = FontWeight.SemiBold)
                            Text("${walk.steps} шагов · ${walk.points.size} точек · ${duration(walk.started, walk.ended)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    if (showCalendar) DatePickerDialog(
        onDismissRequest = { showCalendar = false },
        confirmButton = { TextButton(onClick = { datePickerState.selectedDateMillis?.let { selectedDate = pickerDateToLocalStart(it); selected = null }; showCalendar = false }) { Text("Выбрать") } },
        dismissButton = { TextButton(onClick = { showCalendar = false }) { Text("Отмена") } }
    ) { DatePicker(state = datePickerState, showModeToggle = false) }
    if (showSettings) AlertDialog(
        onDismissRequest = { showSettings = false },
        title = { Text("Настройки") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                Text("Telegram: сообщения с геопозицией", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = telegramToken,
                    onValueChange = { telegramToken = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Токен бота") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = telegramChatId,
                    onValueChange = { telegramChatId = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("ID чата или @username") },
                    singleLine = true
                )
                Text("Первая ссылка отправится после получения точной GPS-точки, затем — раз в час активной прогулки. Сначала откройте чат с ботом и нажмите Start.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                Text("Токен хранится в защищённом хранилище телефона. Геопозиция отправляется Telegram только во время прогулки.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                telegramSaveError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text("Дневная цель шагов")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { dailyGoal = (dailyGoal - 500).coerceAtLeast(500); WalkStorage.prefs(context).edit().putInt("daily_goal", dailyGoal).apply() }) { Text("−") }
                    Text("  ${"%,d".format(Locale.forLanguageTag("ru-RU"), dailyGoal)}  ", style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(onClick = { dailyGoal = (dailyGoal + 500).coerceAtMost(50000); WalkStorage.prefs(context).edit().putInt("daily_goal", dailyGoal).apply() }) { Text("+") }
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text("Интервал между запросами координат")
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { interval = (interval - 15).coerceAtLeast(15); WalkStorage.prefs(context).edit().putInt("interval", interval).apply() }) { Text("−") }
                    Text("  $interval сек  ", style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(onClick = { interval = (interval + 15).coerceAtMost(300); WalkStorage.prefs(context).edit().putInt("interval", interval).apply() }) { Text("+") }
                }
                Text("Редкие обновления экономят заряд, но путь будет менее подробным.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (TelegramConfig.save(context, telegramToken, telegramChatId)) {
                    WalkStorage.prefs(context).edit().putLong("telegram_last_sent", 0L).putLong("telegram_last_attempt", 0L).apply()
                    telegramSaveError = null
                    showSettings = false
                } else telegramSaveError = "Не удалось защищённо сохранить настройки Telegram. Попробуйте ещё раз."
            }) { Text("Сохранить") }
        }
    )
}

private fun duration(start: Long, end: Long): String { val mins = ((end - start) / 60000).coerceAtLeast(0); return "${mins / 60} ч ${mins % 60} мин" }

private fun walksWord(count: Int): String {
    val lastTwo = count % 100
    val last = count % 10
    return when {
        lastTwo in 11..14 -> "прогулок"
        last == 1 -> "прогулка"
        last in 2..4 -> "прогулки"
        else -> "прогулок"
    }
}

private fun startOfLocalDay(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun localDayBounds(timestamp: Long): Pair<Long, Long> {
    val day = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val start = day.timeInMillis
    day.add(Calendar.DAY_OF_MONTH, 1)
    return start to day.timeInMillis
}

private fun localDateToUtcMillis(localDayStart: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = localDayStart }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear(); set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
    }.timeInMillis
}

private fun pickerDateToLocalStart(utcMillis: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMillis }
    return Calendar.getInstance().apply {
        clear(); set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
    }.timeInMillis
}

@Composable
private fun OSMMap(points: List<TrackPoint>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var mapLibre by remember { mutableStateOf<MapLibreMap?>(null) }
    var mapStyle by remember { mutableStateOf<Style?>(null) }
    var userMovedMap by remember { mutableStateOf(false) }
    val mapView = remember(context) {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(Bundle())
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_POINTER_DOWN -> view.parent?.requestDisallowInterceptTouchEvent(true)
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            getMapAsync { map ->
                mapLibre = map
                map.uiSettings.isScrollGesturesEnabled = true
                map.uiSettings.isZoomGesturesEnabled = true
                map.uiSettings.isDoubleTapGesturesEnabled = true
                map.uiSettings.isRotateGesturesEnabled = false
                map.uiSettings.isTiltGesturesEnabled = false
                map.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) userMovedMap = true
                }
                map.setStyle(Style.Builder().fromUri(MAP_STYLE_URL)) { style ->
                    style.addSource(GeoJsonSource(ROUTE_SOURCE_ID, FeatureCollection.fromFeatures(emptyArray())))
                    style.addLayer(LineLayer(ROUTE_LINE_ID, ROUTE_SOURCE_ID).withProperties(lineColor("#13795b"), lineWidth(5f)))
                    style.addLayer(CircleLayer(ROUTE_POINTS_ID, ROUTE_SOURCE_ID).withProperties(circleColor("#13795b"), circleRadius(6f)))
                    mapStyle = style
                }
            }
        }
    }
    DisposableEffect(mapView) {
        mapView.onStart()
        mapView.onResume()
        onDispose { mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }
    LaunchedEffect(points, mapLibre, mapStyle) {
        val map = mapLibre
        val style = mapStyle
        if (map != null && style != null) {
            val features = buildList {
                if (points.size >= 2) add(Feature.fromGeometry(LineString.fromLngLats(points.map { Point.fromLngLat(it.lon, it.lat) })))
                points.lastOrNull()?.let { add(Feature.fromGeometry(Point.fromLngLat(it.lon, it.lat))) }
            }.toTypedArray()
            style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE_ID)?.setGeoJson(FeatureCollection.fromFeatures(features))
            points.lastOrNull()?.takeIf { !userMovedMap }?.let { last ->
                map.cameraPosition = CameraPosition.Builder().target(LatLng(last.lat, last.lon)).zoom(16.0).build()
            }
        }
    }
    Box(modifier) {
        AndroidView(modifier = Modifier.matchParentSize(), factory = { mapView })
        Column(Modifier.align(Alignment.CenterEnd).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallFloatingActionButton(onClick = { userMovedMap = true; mapLibre?.animateCamera(CameraUpdateFactory.zoomIn()) }) { Text("+", fontSize = 22.sp) }
            SmallFloatingActionButton(onClick = { userMovedMap = true; mapLibre?.animateCamera(CameraUpdateFactory.zoomOut()) }) { Text("−", fontSize = 22.sp) }
            SmallFloatingActionButton(onClick = {
                userMovedMap = false
                points.lastOrNull()?.let { last -> mapLibre?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(last.lat, last.lon), 16.0)) }
            }) { Text("⌖", fontSize = 20.sp) }
        }
    }
}

private const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
private const val ROUTE_SOURCE_ID = "walk-route-source"
private const val ROUTE_LINE_ID = "walk-route-line"
private const val ROUTE_POINTS_ID = "walk-route-points"
