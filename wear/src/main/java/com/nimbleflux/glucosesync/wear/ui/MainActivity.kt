package com.nimbleflux.glucosesync.wear.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.*
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.tasks.Tasks
import com.nimbleflux.glucosesync.wear.BuildConfig
import com.nimbleflux.glucosesync.wear.R
import com.nimbleflux.glucosesync.wear.complication.ComplicationIcons
import com.nimbleflux.glucosesync.wear.repository.GlucoseRepository
import com.nimbleflux.glucosesync.wear.repository.WatchGlucoseState
import com.nimbleflux.glucosesync.wear.repository.WatchSettings
import com.nimbleflux.glucosesync.wear.repository.WatchDisplaySettings
import com.nimbleflux.glucosesync.wear.repository.WatchWindowStats
import com.nimbleflux.glucosesync.wear.repository.computeWindowStats
import com.nimbleflux.glucosesync.wear.repository.formatDeltaInUnit
import com.nimbleflux.glucosesync.wear.repository.formatInUnit
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.concurrent.TimeUnit

private val LowColor = Color(0xFF4FC3F7)

/** Screens reachable from the dashboard. Side button goes back one level. */
private enum class WearScreen { Dashboard, Settings, GraphWindow, TirWindow }

class MainActivity : ComponentActivity() {

    private val repo by lazy { GlucoseRepository.getInstance(this) }
    private val watchSettings by lazy { WatchSettings(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by repo.state.collectAsState(initial = WatchGlucoseState())
            val displaySettings by watchSettings.settings.collectAsState()
            var screen by rememberSaveable { mutableStateOf(WearScreen.Dashboard) }

            RequestFreshDataOnResume()
            RequestNotificationPermission()

            if (BuildConfig.DEBUG && state.glucose <= 0.0) {
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(10_000)
                    if (repo.state.value.glucose <= 0.0) {
                        repo.injectDemoData()
                    }
                }
            }

            when (screen) {
                WearScreen.Dashboard -> when {
                    state.glucose > 0.0 && !state.isStale -> GlucoseDashboard(
                        state,
                        displaySettings,
                        onOpenSettings = { screen = WearScreen.Settings },
                        onRefresh = ::requestFreshData
                    )
                    state.glucose > 0.0 && state.isStale -> StaleGlucoseScreen(state, ::requestFreshData)
                    else -> WaitingForDataScreen()
                }
                WearScreen.Settings -> WatchSettingsScreen(
                    settings = displaySettings,
                    onGraphWindowClick = { screen = WearScreen.GraphWindow },
                    onTirWindowClick = { screen = WearScreen.TirWindow },
                    onBack = { screen = WearScreen.Dashboard }
                )
                WearScreen.GraphWindow -> WindowPickerScreen(
                    title = "Graph window",
                    options = WatchSettings.GRAPH_WINDOW_OPTIONS,
                    selectedHours = displaySettings.graphWindowHours,
                    onSelect = { watchSettings.graphWindowHours = it },
                    onBack = { screen = WearScreen.Settings }
                )
                WearScreen.TirWindow -> WindowPickerScreen(
                    title = "TIR window",
                    options = WatchSettings.TIR_WINDOW_OPTIONS,
                    selectedHours = displaySettings.tirWindowHours,
                    onSelect = { watchSettings.tirWindowHours = it },
                    onBack = { screen = WearScreen.Settings }
                )
            }
        }
    }

    @Composable
    private fun RequestFreshDataOnResume() {
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    requestFreshData()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }
    }

    /**
     * Request POST_NOTIFICATIONS once on first launch. The watch declares
     * the permission in the manifest, but on API 33+ it's a runtime
     * permission that's denied by default. Without it, threshold alerts
     * vibrate (VIBRATE is install-time) but the alert notification is
     * silently suppressed by the system — so the user gets a buzz with no
     * visible notification.
     */
    @Composable
    private fun RequestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val context = LocalContext.current
        val launcher = rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
        ) { /* Result is reflected on next alert; nothing to do here. */ }
        LaunchedEffect(Unit) {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun requestFreshData() {
        requestFreshDataWithRetry(maxAttempts = 3)
    }

    private fun requestFreshDataWithRetry(maxAttempts: Int) {
        var attempt = 0
        Thread {
            try {
                Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
                    if (nodes.isEmpty()) return@addOnSuccessListener
                    val messageClient = Wearable.getMessageClient(this)
                    Thread {
                        for (node in nodes) {
                            attempt = 0
                            while (attempt < maxAttempts) {
                                try {
                                    com.google.android.gms.tasks.Tasks.await(
                                        messageClient.sendMessage("/request_glucose", node.id, ByteArray(0)),
                                        5, java.util.concurrent.TimeUnit.SECONDS
                                    )
                                    break
                                } catch (_: Exception) {
                                    attempt++
                                    if (attempt < maxAttempts) Thread.sleep(2000L)
                                }
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) { }
        }.start()
    }
}

@Composable
private fun GlucoseDashboard(
    state: WatchGlucoseState,
    settings: WatchDisplaySettings,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit
) {
    val listState = rememberScalingLazyListState()
    var refreshing by remember { mutableStateOf(false) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    // History is stored for up to 24h; trim to the user's graph window here
    // so the sparkline, its time labels and the Range stat all agree.
    val graphHistory = remember(state.history, settings.graphWindowHours) {
        val cutoff = System.currentTimeMillis() / 1000 - settings.graphWindowHours * 3600L
        state.history.filter { it.first >= cutoff }
    }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (dragOffset > 0f && available.y > 0f) {
                    val consumed = available.y.coerceAtMost(150f - dragOffset)
                    dragOffset += consumed
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (available.y > 0f && !refreshing) {
                    val toConsume = available.y.coerceAtMost(150f - dragOffset)
                    dragOffset += toConsume
                    return Offset(0f, toConsume)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (dragOffset > 80f && !refreshing) {
                    refreshing = true
                    onRefresh()
                }
                dragOffset = 0f
                return Velocity.Zero
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().nestedScroll(nestedScrollConnection)) {
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { translationY = dragOffset * 0.3f },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item { GlucoseHero(state) }

            if (graphHistory.size >= 4) {
                item {
                    Spacer(modifier = Modifier.height(2.dp))
                    WatchSparkline(
                        history = graphHistory,
                        highThreshold = state.highThreshold,
                        lowThreshold = state.lowThreshold,
                        modifier = Modifier
                            .fillMaxWidth(0.92f)
                            .height(60.dp)
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(2.dp))
                StatsRow(state, settings, graphHistory)
            }

            if (state.iob != null || state.basalRate != null || state.lastBolus != null || state.remainingDose != null) {
                item {
                    Spacer(modifier = Modifier.height(4.dp))
                    PumpCard(state)
                }
            }

            if (state.batteryPercent != null) {
                item {
                    Spacer(modifier = Modifier.height(4.dp))
                    BatteryChip(state)
                }
            }

            item {
                Spacer(modifier = Modifier.height(2.dp))
                LastUpdatedText(state.timestamp)
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                Chip(
                    onClick = onOpenSettings,
                    label = {
                        Text(
                            text = "Settings",
                            fontSize = 10.sp,
                            color = MaterialTheme.colors.onSurfaceVariant
                        )
                    },
                    modifier = Modifier.fillMaxWidth(0.92f),
                    colors = ChipDefaults.secondaryChipColors()
                )
            }
        }

        if (dragOffset > 40f || refreshing) {
            LaunchedEffect(refreshing) {
                if (refreshing) {
                    val startedAt = state.timestamp
                    withTimeoutOrNull(10_000) {
                        snapshotFlow { state.timestamp }.first { it > startedAt }
                    }
                    refreshing = false
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp)
                    .background(
                        MaterialTheme.colors.surface.copy(alpha = 0.85f),
                        CircleShape
                    )
                    .padding(6.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    indicatorColor = MaterialTheme.colors.primary
                )
            }
        }

        PositionIndicator(
            scalingLazyListState = listState,
            modifier = Modifier
        )
    }
}

@Composable
private fun GlucoseHero(state: WatchGlucoseState) {
    val inRange = state.glucose in state.lowThreshold..state.highThreshold
    val nearBoundary = !inRange && (
        state.glucose >= state.lowThreshold - 0.5 && state.glucose <= state.lowThreshold ||
        state.glucose <= state.highThreshold + 0.5 && state.glucose >= state.highThreshold
    )
    val color = when {
        inRange -> MaterialTheme.colors.primary
        nearBoundary -> Color(0xFFFF9800)
        state.glucose > state.highThreshold -> MaterialTheme.colors.error
        else -> LowColor
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.Center
        ) {
            if (state.trend.isNotEmpty()) {
                Image(
                    painter = painterResource(ComplicationIcons.trendIconResId(state.trend)),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(color),
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .size(20.dp)
                        .graphicsLayer { translationY = 4f }
                )
            }
            Text(
                text = state.glucose.formatInUnit(state.unit),
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                color = color
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Text(
                text = state.unit,
                fontSize = 11.sp,
                color = MaterialTheme.colors.onSurfaceVariant
            )
            state.delta?.let { delta ->
                Spacer(modifier = Modifier.width(6.dp))
                val deltaColor = when {
                    delta > 0.5 -> MaterialTheme.colors.error
                    delta < -0.5 -> LowColor
                    delta > 0.1 || delta < -0.1 -> Color(0xFFFF9800)
                    else -> MaterialTheme.colors.primary
                }
                Text(
                    text = delta.formatDeltaInUnit(state.unit),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = deltaColor
                )
            }
        }
    }
}

@Composable
private fun StatsRow(
    state: WatchGlucoseState,
    settings: WatchDisplaySettings,
    graphHistory: List<Pair<Long, Double>>
) {
    // TIR and average are computed on the watch over the user's TIR window.
    // When the stored history doesn't span that window (fresh install, or an
    // older phone build that pushes 2h), computeWindowStats falls back to the
    // phone-computed payload values, which are 24h-based.
    val stats = computeWindowStats(
        history = state.history,
        windowHours = settings.tirWindowHours,
        lowThreshold = state.lowThreshold,
        highThreshold = state.highThreshold,
        fallback = WatchWindowStats(state.timeInRange, state.averageGlucose, coveredWindow = false),
        nowSec = System.currentTimeMillis() / 1000
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        stats?.timeInRange?.let { tir ->
            StatChip(
                label = if (stats.coveredWindow) "TIR·${settings.tirWindowHours}h" else "TIR·24h",
                value = String.format("%.0f%%", tir * 100),
                color = when {
                    tir >= 0.7 -> MaterialTheme.colors.primary
                    tir >= 0.5 -> Color(0xFFFF9800)
                    else -> MaterialTheme.colors.error
                }
            )
        }
        stats?.averageGlucose?.let { avg ->
            StatChip(
                label = "Avg",
                value = avg.formatInUnit(state.unit),
                color = MaterialTheme.colors.onSurfaceVariant
            )
        }
        if (graphHistory.isNotEmpty()) {
            val high = graphHistory.maxOf { it.second }
            val low = graphHistory.minOf { it.second }
            StatChip(
                label = "Range",
                value = "${low.formatInUnit(state.unit)} / ${high.formatInUnit(state.unit)}",
                color = MaterialTheme.colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StatChip(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color
        )
        Text(
            text = label,
            fontSize = 9.sp,
            color = MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun PumpCard(state: WatchGlucoseState) {
    val parts = mutableListOf<String>()
    state.iob?.let { parts.add("IOB ${String.format("%.1f", it)}U") }
    state.basalRate?.let { parts.add("Basal ${String.format("%.1f", it)}U/h") }
    state.lastBolus?.let { parts.add("Bolus ${String.format("%.1f", it)}U") }
    state.remainingDose?.let { parts.add("Res ${String.format("%.0f", it)}U") }

    TitleCard(
        onClick = { },
        title = {
            Text(
                text = "Pump",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.primary
            )
        },
        modifier = Modifier.fillMaxWidth(0.92f)
    ) {
        Text(
            text = parts.joinToString("  ·  "),
            fontSize = 11.sp,
            color = MaterialTheme.colors.onSurfaceVariant
        )
    }
}

@Composable
private fun BatteryChip(state: WatchGlucoseState) {
    state.batteryPercent?.let { battery ->
        Chip(
            onClick = { },
            label = {
                Text(
                    text = "Sensor Battery",
                    fontSize = 10.sp,
                    color = MaterialTheme.colors.onSurfaceVariant
                )
            },
            secondaryLabel = {
                Text(
                    text = String.format("%.0f%%", battery * 100),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        battery > 0.5 -> MaterialTheme.colors.primary
                        battery > 0.2 -> Color(0xFFFF9800)
                        else -> MaterialTheme.colors.error
                    }
                )
            },
            modifier = Modifier.fillMaxWidth(0.92f),
            colors = ChipDefaults.secondaryChipColors()
        )
    }
}

@Composable
private fun LastUpdatedText(timestamp: Long) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            tick++
        }
    }
    val now = remember(tick) { System.currentTimeMillis() / 1000 }
    val diffSec = now - timestamp
    val text = when {
        diffSec < 60 -> "Just now"
        diffSec < 3600 -> String.format("%d min ago", diffSec / 60)
        else -> String.format("%d h ago", diffSec / 3600)
    }
    Text(
        text = text,
        fontSize = 10.sp,
        color = MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.5f)
    )
}

@Composable
private fun StaleGlucoseScreen(state: WatchGlucoseState, onRefresh: () -> Unit) {
    var refreshing by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(remember {
                object : NestedScrollConnection {
                    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                        if (!refreshing && available.y > 100f) {
                            refreshing = true
                            onRefresh()
                        }
                        return Velocity.Zero
                    }
                }
            }),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (refreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp).padding(bottom = 8.dp),
                    strokeWidth = 2.dp,
                    indicatorColor = MaterialTheme.colors.primary
                )
                LaunchedEffect(refreshing) {
                    if (!refreshing) return@LaunchedEffect
                    val startedAt = state.timestamp
                    withTimeoutOrNull(10_000) {
                        snapshotFlow { state.timestamp }.first { it > startedAt }
                    }
                    refreshing = false
                }
            }
            Text(
                text = state.glucose.formatInUnit(state.unit),
                fontSize = 28.sp,
                color = MaterialTheme.colors.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.glucose_stale),
                fontSize = 11.sp,
                color = MaterialTheme.colors.error
            )
            Spacer(modifier = Modifier.height(8.dp))
            LastUpdatedText(state.timestamp)
        }
    }
}

@Composable
private fun WaitingForDataScreen() {
    val context = LocalContext.current
    var phoneReachable by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        phoneReachable = withContext(Dispatchers.IO) {
            try {
                val nodes = Tasks.await(
                    Wearable.getNodeClient(context).connectedNodes,
                    5, TimeUnit.SECONDS
                )
                nodes.isNotEmpty()
            } catch (_: Exception) {
                false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_glucosesync),
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier.size(36.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        if (phoneReachable != false) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                indicatorColor = MaterialTheme.colors.primary
            )
            Spacer(modifier = Modifier.height(12.dp))
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }
        Text(
            text = stringResource(
                if (phoneReachable == false) R.string.waiting_no_phone
                else R.string.waiting_for_data
            ),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(
                if (phoneReachable == false) R.string.waiting_no_phone_hint
                else R.string.waiting_for_data_hint
            ),
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun WatchSparkline(
    history: List<Pair<Long, Double>>,
    highThreshold: Double,
    lowThreshold: Double,
    modifier: Modifier = Modifier
) {
    val fillColor = MaterialTheme.colors.primary.copy(alpha = 0.15f)
    val highColor = MaterialTheme.colors.error.copy(alpha = 0.12f)
    val lowColor = MaterialTheme.colors.error.copy(alpha = 0.12f)
    val labelColor = MaterialTheme.colors.onSurfaceVariant
    val neutralColor = MaterialTheme.colors.primary
    val warnColor = Color(0xFFFF9800)
    val alertColor = MaterialTheme.colors.error

    val values = history.map { it.second }
    val minVal = (values.minOrNull() ?: 0.0).coerceAtMost(lowThreshold - 1.0)
    val maxVal = (values.maxOrNull() ?: 22.0).coerceAtLeast(highThreshold + 1.0)
    val range = maxVal - minVal

    val timeLabelPaint = android.graphics.Paint().apply {
        color = (labelColor.red * 255).toInt().shl(16) or (labelColor.green * 255).toInt().shl(8) or (labelColor.blue * 255).toInt() or 0xFF000000.toInt()
        textSize = 8f * android.content.res.Resources.getSystem().displayMetrics.density
        textAlign = android.graphics.Paint.Align.CENTER
        isAntiAlias = true
    }

    val historyDuration = (history.last().first - history.first().first).toDouble()
    val intervalSec = if (history.size > 1) historyDuration / (history.size - 1) else 900.0
    val minutesPerPoint = intervalSec / 60.0
    val fastPerMin = 0.15
    val rapidPerMin = 0.25
    val fastThreshold = fastPerMin * minutesPerPoint
    val rapidThreshold = rapidPerMin * minutesPerPoint

    Canvas(modifier = modifier) {
        val w = size.width
        val labelArea = 14.dp.toPx()
        val h = size.height - labelArea

        fun yForValue(v: Double): Float = h - ((v - minVal) / range * h).toFloat()
        fun xForTimestamp(ts: Long): Float {
            val rel = (ts - history.first().first).toFloat() / historyDuration.toFloat()
            return w * rel.coerceIn(0f, 1f)
        }

        val highY = yForValue(highThreshold)
        drawRect(highColor, Offset(0f, 0f), Size(w, highY))
        val lowY = yForValue(lowThreshold)
        drawRect(lowColor, Offset(0f, lowY), Size(w, h - lowY))

        val fillPath = Path()
        for (i in history.indices) {
            val x = xForTimestamp(history[i].first)
            val y = yForValue(history[i].second)
            if (i == 0) fillPath.moveTo(x, y) else fillPath.lineTo(x, y)
        }
        fillPath.lineTo(xForTimestamp(history.last().first), h)
        fillPath.lineTo(xForTimestamp(history.first().first), h)
        fillPath.close()
        drawPath(fillPath, fillColor)

        for (i in 1 until history.size) {
            val prev = history[i - 1].second
            val curr = history[i].second
            val delta = curr - prev
            val segmentColor = when {
                delta > rapidThreshold -> alertColor
                delta > fastThreshold -> warnColor
                delta < -rapidThreshold -> alertColor
                delta < -fastThreshold -> warnColor
                else -> neutralColor
            }
            drawLine(segmentColor, Offset(xForTimestamp(history[i - 1].first), yForValue(prev)),
                Offset(xForTimestamp(history[i].first), yForValue(curr)), strokeWidth = 2f)
        }

        val lastX = xForTimestamp(history.last().first)
        val lastY = yForValue(history.last().second)
        drawCircle(neutralColor, radius = 3f, center = Offset(lastX, lastY))
        drawCircle(Color.White, radius = 1.5f, center = Offset(lastX, lastY))

        val timeStart = history.first().first
        val timeEnd = history.last().first
        // Adaptive time-label density: roughly one label per 1-2 watch-screen
        // widths across the visible window, whatever its length.
        val stepSec = when {
            historyDuration <= 2 * 3600 -> 900L
            historyDuration <= 4 * 3600 -> 1800L
            historyDuration <= 8 * 3600 -> 3600L
            historyDuration <= 16 * 3600 -> 7200L
            else -> 14400L
        }
        val firstLabel = ((timeStart + stepSec - 1) / stepSec) * stepSec
        var t = firstLabel
        while (t < timeEnd) {
            val x = xForTimestamp(t)
            val cal = Calendar.getInstance().apply { timeInMillis = t * 1000 }
            val label = String.format("%d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
            drawContext.canvas.nativeCanvas.drawText(label, x, h + labelArea - 2.dp.toPx(), timeLabelPaint)
            t += stepSec
        }
    }
}


