package com.pdfocus.app

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.pdfocus.app.ble.ConnectionPhase
import com.pdfocus.app.ble.MotorBleManager
import com.pdfocus.app.ble.WheelBridgeServer
import com.pdfocus.app.lidar.LidarUiState
import com.pdfocus.app.lidar.SONY_EXTENDED_DEPTH_MODE
import com.pdfocus.app.lidar.SONY_REDUCED_DEPTH_SIZES
import com.pdfocus.app.lidar.SonyTofDepthManager
import com.pdfocus.app.protocol.PdProtocol

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: MotorBleManager
    private lateinit var wheelBridge: WheelBridgeServer
    private lateinit var lidarManager: SonyTofDepthManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bleManager = MotorBleManager(applicationContext)
        wheelBridge = WheelBridgeServer(applicationContext) { wheelPos ->
            bleManager.setTargetPosition(wheelPos)
        }
        lidarManager = SonyTofDepthManager(applicationContext)

        if (intent?.getBooleanExtra("auto_bridge", false) == true) {
            wheelBridge.start()
        }
        if (intent?.getBooleanExtra("auto_sweep", false) == true) {
            lidarManager.autoSweepModes = true
        }
        if (intent?.getBooleanExtra("auto_lidar", false) == true) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                    val frameCount = intent.getIntExtra("tof_capture_frames", 0)
                    if (frameCount > 0) {
                        val mode = intent.getIntExtra("tof_capture_mode", SONY_EXTENDED_DEPTH_MODE)
                        val exposureMs = intent.getIntExtra("tof_capture_exposure_ms", 0)
                        val periodMs = intent.getIntExtra("tof_capture_period_ms", 0)
                        val probeTallStream = intent.getBooleanExtra("tof_capture_tall_stream", false)
                        lidarManager.prepareDepthCapture(frameCount, mode, exposureMs, periodMs, probeTallStream)
                    }
                }
                lidarManager.start()
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFFFB300),
                background = Color(0xFF101216),
                surface = Color(0xFF1A1D24),
            )) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PdFocusScreen(bleManager, wheelBridge, lidarManager)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        lidarManager.stop()
        wheelBridge.stop()
        bleManager.destroy()
    }
}

@Composable
fun PdFocusScreen(ble: MotorBleManager, bridge: WheelBridgeServer, lidar: SonyTofDepthManager) {
    val state by ble.state.collectAsState()
    val bridgeState by bridge.state.collectAsState()
    val lidarState by lidar.state.collectAsState()
    var showCalDialog by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var hideApple by remember { mutableStateOf(true) }

    val requiredBlePerms = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    val blePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) ble.startScan()
    }

    val camPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) lidar.start()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header + Telemetry bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text("PD FOCUS + SONY 3D iToF", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFB300))
                Text(state.statusMessage, fontSize = 12.sp, color = Color(0xFF9AA3B2))
            }
            Column(horizontalAlignment = Alignment.End) {
                val voltText = state.motorVoltageV?.let { "%.2f V".format(it) } ?: "-- V"
                Text(voltText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF4ADE80))
                Text(
                    "Live: ${state.livePosition ?: "--"}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFCBD5E1),
                )
            }
        }

        // Sony 3D iToF LiDAR Depth Map Card
        SonyLidarDepthCard(
            lidarState = lidarState,
            onToggle = {
                if (lidarState.active) {
                    lidar.stop()
                } else {
                    camPermLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            onSelectRoi = { nx, ny -> lidar.setRoiNormalized(nx, ny) },
            onSelectMode = { mode -> lidar.setSonyDepthMode(mode) },
            onChangeContrastSpanMm = { mm -> lidar.setContrastSpanMm(mm) },
            onCycleConfFilter = { lidar.cycleConfidenceFilter() },
            onCycleColorMap = { lidar.cycleColorMap() },
            onToggleHoleFill = { lidar.toggleHoleFilling() },
            onToggleTemporal = { lidar.toggleTemporalHold() },
            onToggleRgb = { lidar.toggleDualMaster() },
            onToggleFastCapture = { lidar.toggleFastCapture() },
        )

        // Scan / Disconnect Controls
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            if (state.phase == ConnectionPhase.DISCONNECTED || state.phase == ConnectionPhase.ERROR) {
                Button(
                    onClick = { blePermLauncher.launch(requiredBlePerms) },
                    modifier = Modifier.weight(1f),
                ) { Text("Scan BLE") }
            } else if (state.phase == ConnectionPhase.SCANNING) {
                OutlinedButton(
                    onClick = { ble.stopScan() },
                    modifier = Modifier.weight(1f),
                ) { Text("Stop Scan") }
            } else {
                OutlinedButton(
                    onClick = { ble.disconnect() },
                    modifier = Modifier.weight(1f),
                ) { Text("Disconnect (${state.connectedName ?: ""})") }
            }
            OutlinedButton(onClick = { showLogs = !showLogs }) {
                Text(if (showLogs) "Hide Log" else "Log")
            }
        }

        // Physical Wheel BLE Bridge Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Physical Wheel Bridge", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(
                        "${bridgeState.status}" + (bridgeState.lastWheelPos?.let { " • Pos: $it" } ?: ""),
                        fontSize = 11.sp,
                        color = if (bridgeState.wheelConnected) Color(0xFF4ADE80) else Color(0xFF9AA3B2),
                    )
                }
                FilledTonalButton(onClick = {
                    if (bridgeState.active) bridge.stop() else bridge.start()
                }) {
                    Text(if (bridgeState.active) "Bridge: ON" else "Bridge: OFF")
                }
            }
        }

        // Discovered devices list
        if (state.phase == ConnectionPhase.SCANNING || (state.phase == ConnectionPhase.DISCONNECTED && state.devices.isNotEmpty())) {
            val visibleDevices = if (hideApple) state.devices.filter { it.vendorTag != "Apple" } else state.devices
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Devices (${visibleDevices.size}/${state.devices.size})", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        TextButton(onClick = { hideApple = !hideApple }) {
                            Text(if (hideApple) "Show Apple" else "Hide Apple", fontSize = 12.sp)
                        }
                    }
                    visibleDevices.take(12).forEach { dev ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF12151B), RoundedCornerShape(6.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    val tag = if (dev.vendorTag.isNotEmpty()) " [${dev.vendorTag}]" else ""
                                    Text("${dev.name}$tag", fontWeight = FontWeight.Medium, fontSize = 13.sp, color = if (dev.vendorTag == "PDMOVIE") Color(0xFFFFB300) else Color.White)
                                    Text(
                                        "${dev.address} • ${dev.rssi} dBm • pkts:${dev.packetCount} Δ:${dev.changeCount}",
                                        fontSize = 11.sp,
                                        color = Color(0xFF9AA3B2),
                                    )
                                }
                                Button(
                                    onClick = { ble.connect(dev) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) { Text("Connect", fontSize = 12.sp) }
                            }
                            if (dev.rawHex.isNotEmpty()) {
                                Text(
                                    dev.rawHex,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp,
                                    lineHeight = 11.sp,
                                    color = Color(0xFF64748B),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Calibration lock banner
        if (state.phase == ConnectionPhase.CALIBRATING) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3B2800))) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Calibration in progress (@0FF70)", fontWeight = FontWeight.Bold, color = Color(0xFFFFB300))
                    Text("Motor does not send a completion event. Confirm once physical movement stops.", fontSize = 12.sp)
                    Button(onClick = { ble.confirmCalibrationFinished() }) { Text("Calibration Finished") }
                }
            }
        }

        // Main Focus Control Card
        val ready = state.phase == ConnectionPhase.READY
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Target: ${state.targetPosition}", fontFamily = FontFamily.Monospace, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("Actual: ${state.livePosition ?: "--"}", fontFamily = FontFamily.Monospace, fontSize = 16.sp, color = Color(0xFF38BDF8))
                }

                Slider(
                    value = state.targetPosition.toFloat(),
                    onValueChange = { ble.setTargetPosition(it.toInt()) },
                    valueRange = PdProtocol.MIN_POS.toFloat()..PdProtocol.MAX_POS.toFloat(),
                    enabled = ready,
                )

                // Quick Marks
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { ble.addMark() }, enabled = ready) { Text("+ Mark") }
                    if (state.marks.isNotEmpty()) {
                        OutlinedButton(onClick = { ble.clearMarks() }) { Text("Clear") }
                    }
                }
                if (state.marks.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        state.marks.take(5).forEachIndexed { idx, markPos ->
                            FilledTonalButton(
                                onClick = { ble.setTargetPosition(markPos) },
                                enabled = ready,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text("M${idx + 1}: $markPos", fontSize = 12.sp) }
                        }
                    }
                }
            }
        }

        // Hardware Controls (Reverse, A/B, Calibration)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Hardware Motor Controls", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilledTonalButton(
                        onClick = { ble.toggleReverseDirection() },
                        enabled = ready,
                        modifier = Modifier.weight(1f),
                    ) { Text(if (state.reversed) "Reverse: ON" else "Reverse: OFF") }

                    OutlinedButton(
                        onClick = { showCalDialog = true },
                        enabled = ready,
                        modifier = Modifier.weight(1f),
                    ) { Text("Auto Calibrate") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { ble.setPointA() }, enabled = ready, modifier = Modifier.weight(1f)) {
                        Text("A: ${state.pointA ?: "--"}")
                    }
                    OutlinedButton(onClick = { ble.setPointB() }, enabled = ready, modifier = Modifier.weight(1f)) {
                        Text("B: ${state.pointB ?: "--"}")
                    }
                    OutlinedButton(onClick = { ble.clearAbLimits() }, enabled = ready) {
                        Text("Clear A/B")
                    }
                }
            }
        }

        // Software Response Tuning (Deadzone & Smoothing)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Response Tuning (Software)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text("Deadzone: ${state.deadzone} steps", fontSize = 12.sp, color = Color(0xFF9AA3B2))
                Slider(
                    value = state.deadzone.toFloat(),
                    onValueChange = { ble.setDeadzone(it.toInt()) },
                    valueRange = 0f..150f,
                )
                Text("Smoothing: ${(state.smoothing * 100).toInt()}%", fontSize = 12.sp, color = Color(0xFF9AA3B2))
                Slider(
                    value = state.smoothing,
                    onValueChange = { ble.setSmoothing(it) },
                    valueRange = 0f..0.85f,
                )
            }
        }

        // Diagnostics Log
        if (showLogs) {
            val allLogs = (state.logs + bridgeState.logs + lidarState.logs).takeLast(80).reversed()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .background(Color(0xFF0B0D10), RoundedCornerShape(8.dp))
                    .padding(8.dp),
            ) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(allLogs) { line ->
                        Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color(0xFF94A3B8))
                    }
                }
            }
        }
    }

    if (showCalDialog) {
        AlertDialog(
            onDismissRequest = { showCalDialog = false },
            title = { Text("Start Auto Calibration?") },
            text = { Text("This sends @0FF70 and physically drives the motor across its full stroke. Make sure the lens/gear is safe.") },
            confirmButton = {
                Button(onClick = {
                    showCalDialog = false
                    ble.startCalibration()
                }) { Text("Calibrate") }
            },
            dismissButton = {
                TextButton(onClick = { showCalDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun SonyLidarDepthCard(
    lidarState: LidarUiState,
    onToggle: () -> Unit,
    onSelectRoi: (Float, Float) -> Unit,
    onSelectMode: (Int) -> Unit,
    onChangeContrastSpanMm: (Int) -> Unit,
    onCycleConfFilter: () -> Unit,
    onCycleColorMap: () -> Unit,
    onToggleHoleFill: () -> Unit,
    onToggleTemporal: () -> Unit,
    onToggleRgb: () -> Unit,
    onToggleFastCapture: () -> Unit,
) {
    val bitmap = remember(lidarState.displayWidth, lidarState.displayHeight) {
        Bitmap.createBitmap(lidarState.displayWidth, lidarState.displayHeight, Bitmap.Config.ARGB_8888)
    }
    val imageBitmap = remember(lidarState.frameCount, lidarState.heatmapPixels) {
        if (lidarState.heatmapPixels.size == lidarState.displayWidth * lidarState.displayHeight) {
            bitmap.setPixels(
                lidarState.heatmapPixels,
                0,
                lidarState.displayWidth,
                0,
                0,
                lidarState.displayWidth,
                lidarState.displayHeight,
            )
        }
        bitmap.asImageBitmap()
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Sony 3D iToF LiDAR (Camera 5 • DEPTH16)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color(0xFF38BDF8),
                    )
                    Text(
                        "${lidarState.status} • ${"%.1f".format(lidarState.fps)} fps • cov ${lidarState.coveragePercent}% (hi ${lidarState.highConfPercent}%)",
                        fontSize = 11.sp,
                        color = Color(0xFF9AA3B2),
                    )
                }
                Button(
                    onClick = onToggle,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (lidarState.active) Color(0xFFEF4444) else Color(0xFF38BDF8),
                        contentColor = Color.Black,
                    ),
                ) {
                    Text(if (lidarState.active) "Stop LiDAR" else "Start LiDAR", fontWeight = FontWeight.Bold)
                }
            }

            // Distance & Telemetry Banner
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF10131A), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("ROI DISTANCE", fontSize = 10.sp, color = Color(0xFF9AA3B2), fontWeight = FontWeight.SemiBold)
                    val distText = lidarState.roiDistanceMm?.let { mm ->
                        if (mm >= 1000) "%.2f m (%d mm)".format(mm / 1000f, mm) else "$mm mm"
                    } ?: "-- mm"
                    Text(
                        distText,
                        fontSize = 22.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFFFB300),
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "Visible: ${lidarState.coveragePercent}% • Conf: ${(lidarState.roiConfidence * 100).toInt()}%",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF4ADE80),
                    )
                    val minStr = lidarState.minDistanceMm?.let { "${it}mm" } ?: "--"
                    val maxStr = lidarState.maxDistanceMm?.let { "${it}mm" } ?: "--"
                    Text(
                        "Scene: $minStr .. $maxStr",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF94A3B8),
                    )
                    if (lidarState.masterTofDistanceMm != null) {
                        Text(
                            "Master ToF: ${lidarState.masterTofDistanceMm}mm",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF38BDF8),
                        )
                    }
                }
            }

            // Interactive 3:4 Portrait Depth Heatmap (180x240 native sensor rotated 90°)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0D12)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .aspectRatio(180f / 240f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.dp))
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                if (size.width > 0 && size.height > 0) {
                                    onSelectRoi(
                                        offset.x / size.width.toFloat(),
                                        offset.y / size.height.toFloat(),
                                    )
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                if (size.width > 0 && size.height > 0) {
                                    onSelectRoi(
                                        change.position.x / size.width.toFloat(),
                                        change.position.y / size.height.toFloat(),
                                    )
                                }
                            }
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        // Draw false-color depth map
                        drawImage(
                            image = imageBitmap,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                            filterQuality = FilterQuality.Low,
                        )

                        // Draw rule-of-thirds subtle grid
                        val thirdW = size.width / 3f
                        val thirdH = size.height / 3f
                        val gridColor = Color.White.copy(alpha = 0.14f)
                        drawLine(gridColor, Offset(thirdW, 0f), Offset(thirdW, size.height), strokeWidth = 1f)
                        drawLine(gridColor, Offset(thirdW * 2, 0f), Offset(thirdW * 2, size.height), strokeWidth = 1f)
                        drawLine(gridColor, Offset(0f, thirdH), Offset(size.width, thirdH), strokeWidth = 1f)
                        drawLine(gridColor, Offset(0f, thirdH * 2), Offset(size.width, thirdH * 2), strokeWidth = 1f)

                        // Draw ROI Focus Reticle (tap/drag anywhere to move focus point)
                        val cx = lidarState.roiNormX * size.width
                        val cy = lidarState.roiNormY * size.height
                        val boxRadius = 18.dp.toPx()

                        // Outer shadow ring
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.7f),
                            radius = boxRadius + 2f,
                            center = Offset(cx, cy),
                            style = Stroke(width = 4f),
                        )
                        // Active focus ring
                        drawCircle(
                            color = Color.White,
                            radius = boxRadius,
                            center = Offset(cx, cy),
                            style = Stroke(width = 2.5f),
                        )
                        // Crosshair ticks
                        val tick = 7.dp.toPx()
                        drawLine(Color(0xFFFFB300), Offset(cx - boxRadius - tick, cy), Offset(cx - boxRadius + 4f, cy), strokeWidth = 2.5f)
                        drawLine(Color(0xFFFFB300), Offset(cx + boxRadius - 4f, cy), Offset(cx + boxRadius + tick, cy), strokeWidth = 2.5f)
                        drawLine(Color(0xFFFFB300), Offset(cx, cy - boxRadius - tick), Offset(cx, cy - boxRadius + 4f), strokeWidth = 2.5f)
                        drawLine(Color(0xFFFFB300), Offset(cx, cy + boxRadius - 4f), Offset(cx, cy + boxRadius + tick), strokeWidth = 2.5f)
                        drawCircle(Color(0xFFFFB300), radius = 3f, center = Offset(cx, cy))
                    }
                }
            }

            // Visibility Enhancement Controls (Confidence Filter, Hole Fill, Temporal Persistence, Palette)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = onCycleConfFilter,
                    modifier = Modifier.weight(1f).height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text("Conf: ${lidarState.confidenceFilter.label}", fontSize = 10.sp)
                }
                FilledTonalButton(
                    onClick = onCycleColorMap,
                    modifier = Modifier.weight(1f).height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(lidarState.colorMap.label, fontSize = 10.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onToggleHoleFill,
                    modifier = Modifier.weight(1f).height(30.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (lidarState.holeFillingEnabled) "Hole Fill: ON" else "Hole Fill: OFF", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onToggleTemporal,
                    modifier = Modifier.weight(1f).height(30.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (lidarState.temporalHoldEnabled) "Temporal EMA: ON" else "Temporal EMA: OFF", fontSize = 11.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val extendedRange = lidarState.sonyDepthMode == SONY_EXTENDED_DEPTH_MODE
                OutlinedButton(
                    onClick = { onSelectMode(if (extendedRange) 0 else SONY_EXTENDED_DEPTH_MODE) },
                    modifier = Modifier.weight(1f).height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(if (extendedRange) "Extended range: ON" else "Extended range: OFF", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onToggleRgb,
                    modifier = Modifier.weight(1f).height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(if (lidarState.dualMasterEnabled) "ToF + RGB (experimental)" else "ToF only", fontSize = 11.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Requested Sony mode: ${lidarState.sonyDepthMode}",
                    fontSize = 11.sp,
                    color = Color(0xFFCBD5E1),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { onSelectMode((lidarState.sonyDepthMode - 1).coerceAtLeast(0)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp),
                    ) { Text("- Mode", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = { onSelectMode((lidarState.sonyDepthMode + 1).coerceAtMost(18)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp),
                    ) { Text("+ Mode", fontSize = 11.sp) }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = lidarState.sonyDepthMode == SONY_EXTENDED_DEPTH_MODE,
                    onClick = { onSelectMode(SONY_EXTENDED_DEPTH_MODE) },
                    label = { Text("240×180", fontSize = 11.sp) },
                    modifier = Modifier.weight(1f),
                )
                for ((mode, size) in SONY_REDUCED_DEPTH_SIZES) {
                    FilterChip(
                        selected = lidarState.sonyDepthMode == mode,
                        onClick = { onSelectMode(mode) },
                        label = { Text("${size.width}×${size.height}", fontSize = 11.sp) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            FilterChip(
                selected = lidarState.fastCaptureEnabled,
                onClick = onToggleFastCapture,
                label = { Text("Fast capture (29 fps)", fontSize = 11.sp) },
            )

            if (lidarState.colorMap == com.pdfocus.app.lidar.DepthColorMap.TURBO_FIXED) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Max Visual Depth Range: ${"%.2f".format(lidarState.contrastSpanMm / 1000f)} m (${lidarState.contrastSpanMm} mm)",
                        fontSize = 11.sp,
                        color = Color(0xFFCBD5E1),
                    )
                    Slider(
                        value = lidarState.contrastSpanMm.toFloat(),
                        onValueChange = { onChangeContrastSpanMm(it.toInt()) },
                        valueRange = 500f..5500f,
                    )
                }
            }
        }
    }
}
