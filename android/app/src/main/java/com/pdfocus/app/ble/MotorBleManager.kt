package com.pdfocus.app.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import com.pdfocus.app.protocol.PdProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class ScannedDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice,
    val rawHex: String = "",
    val vendorTag: String = "",
    val packetCount: Int = 1,
    val changeCount: Int = 1,
)

enum class ConnectionPhase {
    DISCONNECTED, SCANNING, CONNECTING, DISCOVERING, HANDSHAKE, READY, CALIBRATING, ERROR
}

data class MotorUiState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val statusMessage: String = "Disconnected",
    val devices: List<ScannedDevice> = emptyList(),
    val connectedName: String? = null,
    val targetPosition: Int = 3600,
    val livePosition: Int? = null,
    val motorVoltageV: Float? = null,
    val txVoltageMv: Int? = null,
    val reversed: Boolean = false,
    val pointA: Int? = null,
    val pointB: Int? = null,
    val marks: List<Int> = emptyList(),
    val deadzone: Int = 15,
    val smoothing: Float = 0.35f,
    val logs: List<String> = emptyList(),
)

@SuppressLint("MissingPermission")
class MotorBleManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MotorUiState())
    val state: StateFlow<MotorUiState> = _state.asStateFlow()

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeAckDeferred: CompletableDeferred<Int>? = null
    private var cccdAckDeferred: CompletableDeferred<Int>? = null
    private var readAckDeferred: CompletableDeferred<ByteArray?>? = null
    private val writeMutex = Mutex()

    private val asciiBuffer = ByteArrayOutputStream()
    private val pendingTarget = AtomicInteger(-1)
    private var streamJob: Job? = null
    private var lastSentPos: Int = 3600
    private var smoothedPos: Float = 3600f

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        _state.update { s -> s.copy(logs = (s.logs + line).takeLast(120)) }
    }

    private val lastScanRaw = mutableMapOf<String, String>()

    private fun detectVendor(rawHex: String): String = when {
        rawHex.contains("FF 01 02 03 05") -> "PDMOVIE"
        rawHex.contains("FF 4C 00") -> "Apple"
        rawHex.contains("FF 06 00") -> "Microsoft"
        rawHex.contains("FF E0 00") -> "Google"
        rawHex.contains("FF 75 00") -> "Samsung"
        else -> ""
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: "(unnamed)"
            val addr = dev.address ?: return
            val rawBytes = result.scanRecord?.bytes
            val trimmed = rawBytes?.dropLastWhile { it == 0.toByte() } ?: emptyList()
            val hex = trimmed.joinToString(" ") { "%02X".format(it) }
            val vendor = detectVendor(hex)
            val changed = lastScanRaw[addr] != hex
            if (changed) {
                lastScanRaw[addr] = hex
                if (result.rssi >= -60) {
                    android.util.Log.d("WHEEL_RAW", "addr=$addr rssi=${result.rssi} name=$name vendor=$vendor len=${trimmed.size} hex=[$hex]")
                }
            }
            _state.update { s ->
                val prev = s.devices.firstOrNull { it.address == addr }
                val entry = ScannedDevice(
                    name = name,
                    address = addr,
                    rssi = result.rssi,
                    device = dev,
                    rawHex = hex,
                    vendorTag = vendor,
                    packetCount = (prev?.packetCount ?: 0) + 1,
                    changeCount = (prev?.changeCount ?: 0) + if (changed) 1 else 0,
                )
                val updated = (s.devices.filterNot { it.address == addr } + entry)
                    .sortedWith(
                        compareByDescending<ScannedDevice> {
                            it.vendorTag == "PDMOVIE" || it.name.contains("REMOTE", true) || it.name.contains("PD ", true)
                        }
                            .thenByDescending { it.changeCount }
                            .thenByDescending { it.packetCount }
                            .thenByDescending { it.rssi }
                    )
                s.copy(devices = updated)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            appendLog("SCAN FAILED: code=$errorCode")
            _state.update { it.copy(phase = ConnectionPhase.ERROR, statusMessage = "Scan failed ($errorCode)") }
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _state.update { it.copy(phase = ConnectionPhase.ERROR, statusMessage = "Bluetooth disabled") }
            return
        }
        stopScan()
        _state.update { it.copy(phase = ConnectionPhase.SCANNING, statusMessage = "Scanning BLE...", devices = emptyList()) }
        appendLog("Start BLE scan")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
    }

    fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        if (_state.value.phase == ConnectionPhase.SCANNING) {
            _state.update { it.copy(phase = ConnectionPhase.DISCONNECTED, statusMessage = "Scan stopped") }
        }
    }

    fun connect(device: ScannedDevice) {
        stopScan()
        disconnect()
        _state.update {
            it.copy(
                phase = ConnectionPhase.CONNECTING,
                statusMessage = "Connecting to ${device.name}...",
                connectedName = device.name,
            )
        }
        appendLog("Connect -> ${device.name} (${device.address})")
        gatt = device.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        streamJob?.cancel()
        streamJob = null
        pendingTarget.set(-1)
        writeChar = null
        notifyChar = null
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        _state.update {
            it.copy(
                phase = ConnectionPhase.DISCONNECTED,
                statusMessage = "Disconnected",
                connectedName = null,
            )
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                appendLog("GATT Connected, discovering services...")
                _state.update { it.copy(phase = ConnectionPhase.DISCOVERING, statusMessage = "Discovering GATT...") }
                g.discoverServices()
            } else {
                appendLog("GATT Disconnected (status=$status, state=$newState)")
                streamJob?.cancel()
                writeChar = null
                notifyChar = null
                _state.update {
                    it.copy(
                        phase = if (status == BluetoothGatt.GATT_SUCCESS) ConnectionPhase.DISCONNECTED else ConnectionPhase.ERROR,
                        statusMessage = if (status == BluetoothGatt.GATT_SUCCESS) "Disconnected" else "Link lost (status=$status)",
                    )
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                appendLog("Service discovery failed: $status")
                _state.update { it.copy(phase = ConnectionPhase.ERROR, statusMessage = "Discovery failed ($status)") }
                return
            }
            for (s in g.services) {
                val sUuid = s.uuid.toString()
                android.util.Log.d("WHEEL_GATT", "SERVICE $sUuid")
                appendLog("SVC ${sUuid.substring(4, 8).uppercase(Locale.ROOT)}")
                for (c in s.characteristics) {
                    val cUuid = c.uuid.toString()
                    val props = buildList {
                        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) add("R")
                        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) add("W")
                        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) add("WNR")
                        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) add("N")
                        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add("I")
                    }.joinToString(",")
                    android.util.Log.d("WHEEL_GATT", "  CHAR $sUuid / $cUuid props=[$props]")
                    appendLog("  CHAR ${cUuid.substring(4, 8).uppercase(Locale.ROOT)} [$props]")
                }
            }
            val svc = g.getService(UUID.fromString(PdProtocol.SERVICE_UUID))
            val wc = svc?.getCharacteristic(UUID.fromString(PdProtocol.WRITE_CHAR_UUID))
            val nc = svc?.getCharacteristic(UUID.fromString(PdProtocol.NOTIFY_CHAR_UUID))
            if (wc == null) {
                appendLog("ERROR: FFF0/FFF2 not found!")
                _state.update { it.copy(phase = ConnectionPhase.ERROR, statusMessage = "FFF0/FFF2 not found on device") }
                return
            }
            writeChar = wc
            notifyChar = nc
            scope.launch { performHandshake(g, nc) }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            readAckDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                readAckDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            cccdAckDeferred?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeAckDeferred?.complete(status)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.let { handleNotify(it) }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleNotify(value)
        }
    }

    private suspend fun writeBytes(data: ByteArray, label: String? = null): Boolean = writeMutex.withLock {
        val g = gatt ?: return false
        val wc = writeChar ?: return false
        val deferred = CompletableDeferred<Int>()
        writeAckDeferred = deferred
        if (label != null) {
            appendLog("TX [$label]: ${data.joinToString(" ") { "%02X".format(it) }}")
        }
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(wc, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            wc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            wc.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(wc)
        }
        if (!ok) return false
        val status = withTimeoutOrNull(2000) { deferred.await() } ?: -1
        return status == BluetoothGatt.GATT_SUCCESS
    }

    private suspend fun performHandshake(g: BluetoothGatt, nc: BluetoothGattCharacteristic?) {
        _state.update { it.copy(phase = ConnectionPhase.HANDSHAKE, statusMessage = "Inspecting GATT & handshake...") }
        // 1. Read all readable characteristics across all services
        for (s in g.services) {
            for (c in s.characteristics) {
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                    val shortC = c.uuid.toString().substring(4, 8).uppercase(Locale.ROOT)
                    val d = CompletableDeferred<ByteArray?>()
                    readAckDeferred = d
                    if (g.readCharacteristic(c)) {
                        val bytes = withTimeoutOrNull(1500) { d.await() }
                        if (bytes != null) {
                            val hex = bytes.joinToString(" ") { "%02X".format(it) }
                            val asc = bytes.map { b -> if (b in 32..126) b.toInt().toChar() else '.' }.joinToString("")
                            android.util.Log.d("WHEEL_GATT", "READ $shortC: len=${bytes.size} hex=[$hex] ascii='$asc'")
                            appendLog("READ $shortC: '$asc' [$hex]")
                        }
                    }
                }
            }
        }
        // 2. Subscribe to ALL notify/indicate characteristics across all services
        for (s in g.services) {
            for (c in s.characteristics) {
                val isNotify = (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                val isIndicate = (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (isNotify || isIndicate) {
                    val shortC = c.uuid.toString().substring(4, 8).uppercase(Locale.ROOT)
                    g.setCharacteristicNotification(c, true)
                    val cccd = c.getDescriptor(UUID.fromString(PdProtocol.CCCD_UUID))
                    if (cccd != null) {
                        val d = CompletableDeferred<Int>()
                        cccdAckDeferred = d
                        val valBytes = if (isNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeDescriptor(cccd, valBytes)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = valBytes
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(cccd)
                        }
                        withTimeoutOrNull(1500) { d.await() }
                        android.util.Log.d("WHEEL_GATT", "SUBSCRIBED to $shortC")
                        appendLog("SUB $shortC")
                    }
                }
            }
        }
        for ((idx, pkt) in PdProtocol.handshake().withIndex()) {
            val ok = writeBytes(pkt, if (idx % 3 == 0) "HS#${idx + 1}" else null)
            if (!ok) {
                appendLog("Handshake failed at step ${idx + 1}")
                _state.update { it.copy(phase = ConnectionPhase.ERROR, statusMessage = "Handshake failed") }
                return
            }
            delay(50)
        }
        // Enable high-speed binary mode (matches REMOTE AIR.app)
        writeBytes(PdProtocol.enableBinaryStream(), "ENABLE_STREAM")
        delay(50)
        writeBytes(PdProtocol.enableBinaryStream())
        delay(50)

        _state.update { it.copy(phase = ConnectionPhase.READY, statusMessage = "Ready") }
        appendLog("Motor READY (binary 25Hz telemetry active)")
        startBinaryLoop()
    }

    private fun startBinaryLoop() {
        streamJob?.cancel()
        streamJob = scope.launch {
            while (isActive && _state.value.phase == ConnectionPhase.READY) {
                val target = pendingTarget.get()
                if (target in PdProtocol.MIN_POS..PdProtocol.MAX_POS) {
                    val s = _state.value
                    val alpha = (1f - s.smoothing).coerceIn(0.1f, 1f)
                    smoothedPos += (target - smoothedPos) * alpha
                    val next = smoothedPos.toInt().coerceIn(PdProtocol.MIN_POS, PdProtocol.MAX_POS)
                    if (kotlin.math.abs(next - lastSentPos) >= s.deadzone || next == target) {
                        lastSentPos = next
                        writeBytes(PdProtocol.streamBinaryPositions(focus = next))
                    } else {
                        writeBytes(PdProtocol.pollBinaryPositions())
                    }
                    if (kotlin.math.abs(target - smoothedPos) < 1f) {
                        pendingTarget.compareAndSet(target, -1)
                    }
                } else {
                    writeBytes(PdProtocol.pollBinaryPositions())
                }
                delay(40) // ~25 Hz
            }
        }
    }

    private fun handleNotify(data: ByteArray) {
        if (data.isNotEmpty() && data.first() == 0x7B.toByte() && data.last() == 0x7D.toByte()) {
            when (val tel = PdProtocol.decodeBinaryFrame(data)) {
                is PdProtocol.Telemetry.LivePositions -> {
                    val ch1 = tel.channels.firstOrNull()
                    if (ch1 != null) _state.update { it.copy(livePosition = ch1) }
                }
                is PdProtocol.Telemetry.Status -> {
                    _state.update { it.copy(motorVoltageV = tel.motorVoltageV, txVoltageMv = tel.txVoltageMv) }
                }
                else -> appendLog("RX BIN: ${data.joinToString(" ") { "%02X".format(it) }}")
            }
            return
        }
        val hex = data.joinToString(" ") { "%02X".format(it) }
        android.util.Log.d("WHEEL_GATT", "RX len=${data.size} hex=[$hex]")
        // Reassemble ASCII lines ending with \n
        asciiBuffer.write(data)
        val raw = asciiBuffer.toByteArray()
        if (raw.contains(0x0A.toByte())) {
            val text = String(raw, Charsets.US_ASCII)
            asciiBuffer.reset()
            for (line in text.split("\n")) {
                if (line.isBlank()) continue
                appendLog("RX ASCII: ${line.trim()}")
                when (val tel = PdProtocol.decodeAsciiLine(line)) {
                    is PdProtocol.Telemetry.ReportedPosition -> _state.update { it.copy(livePosition = tel.position) }
                    is PdProtocol.Telemetry.LivePositions -> tel.channels.firstOrNull()?.let { p ->
                        _state.update { it.copy(livePosition = p) }
                    }
                    is PdProtocol.Telemetry.Status -> _state.update { it.copy(motorVoltageV = tel.motorVoltageV) }
                    else -> Unit
                }
            }
        } else {
            appendLog("RX RAW: [$hex]")
        }
    }

    fun setTargetPosition(pos: Int) {
        val clamped = pos.coerceIn(PdProtocol.MIN_POS, PdProtocol.MAX_POS)
        _state.update { it.copy(targetPosition = clamped) }
        if (_state.value.phase == ConnectionPhase.READY) {
            pendingTarget.set(clamped)
        }
    }

    fun toggleReverseDirection() {
        if (_state.value.phase != ConnectionPhase.READY) return
        val nextRev = !_state.value.reversed
        scope.launch {
            streamJob?.cancelAndJoin()
            val ok = writeBytes(PdProtocol.reverseDirection(nextRev), "REV=$nextRev")
            if (ok) _state.update { it.copy(reversed = nextRev) }
            startBinaryLoop()
        }
    }

    fun setPointA() {
        val pos = _state.value.livePosition ?: _state.value.targetPosition
        _state.update { it.copy(pointA = pos) }
        syncHardwareAb()
    }

    fun setPointB() {
        val pos = _state.value.livePosition ?: _state.value.targetPosition
        _state.update { it.copy(pointB = pos) }
        syncHardwareAb()
    }

    fun clearAbLimits() {
        _state.update { it.copy(pointA = null, pointB = null) }
        if (_state.value.phase != ConnectionPhase.READY) return
        scope.launch {
            streamJob?.cancel()
            writeBytes(PdProtocol.clearAbLimits(), "CLEAR_AB")
            startBinaryLoop()
        }
    }

    private fun syncHardwareAb() {
        val a = _state.value.pointA ?: return
        val b = _state.value.pointB ?: return
        if (_state.value.phase != ConnectionPhase.READY) return
        scope.launch {
            streamJob?.cancel()
            writeBytes(PdProtocol.setAbLimits(a, b), "SET_AB($a..$b)")
            startBinaryLoop()
        }
    }

    fun startCalibration() {
        if (_state.value.phase != ConnectionPhase.READY) return
        scope.launch {
            streamJob?.cancel()
            _state.update { it.copy(phase = ConnectionPhase.CALIBRATING, statusMessage = "Calibrating... wait until motor stops") }
            writeBytes(PdProtocol.calibration(), "CALIBRATE @0FF70")
        }
    }

    fun confirmCalibrationFinished() {
        if (_state.value.phase != ConnectionPhase.CALIBRATING) return
        _state.update { it.copy(phase = ConnectionPhase.READY, statusMessage = "Ready (calibrated)") }
        startBinaryLoop()
    }

    fun addMark() {
        val pos = _state.value.livePosition ?: _state.value.targetPosition
        _state.update { s -> s.copy(marks = (s.marks + pos).distinct().sorted()) }
    }

    fun clearMarks() {
        _state.update { it.copy(marks = emptyList()) }
    }

    fun setDeadzone(dz: Int) {
        _state.update { it.copy(deadzone = dz.coerceIn(0, 150)) }
    }

    fun setSmoothing(sm: Float) {
        _state.update { it.copy(smoothing = sm.coerceIn(0f, 0.85f)) }
    }

    fun destroy() {
        disconnect()
        scope.cancel()
    }
}
