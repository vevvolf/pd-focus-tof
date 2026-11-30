package com.pdfocus.app.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.pdfocus.app.protocol.PdProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class WheelBridgeState(
    val active: Boolean = false,
    val wheelConnected: Boolean = false,
    val wheelAddress: String? = null,
    val lastWheelPos: Int? = null,
    val status: String = "Bridge OFF",
    val logs: List<String> = emptyList(),
)

/**
 * BLE Peripheral + GATT Server that mirrors the PDMOVIE Motor Mini advertisement
 * (Name="REMOTE AIR", Service=0x6958, MfgData=01 02 03 05) and GATT tree (0xFFF0)
 * so the physical Bluetooth thumb wheel can connect to the Android phone.
 */
@SuppressLint("MissingPermission")
class WheelBridgeServer(
    private val context: Context,
    private val onWheelPosition: (Int) -> Unit,
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter

    private val _state = MutableStateFlow(WheelBridgeState())
    val state: StateFlow<WheelBridgeState> = _state.asStateFlow()

    private var gattServer: BluetoothGattServer? = null
    private var fff1Char: BluetoothGattCharacteristic? = null
    private var connectedWheel: BluetoothDevice? = null
    private var savedAdapterName: String? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    private fun log(msg: String) {
        android.util.Log.d("WHEEL_BRIDGE", msg)
        val line = "[${timeFmt.format(Date())}] [BRIDGE] $msg"
        _state.update { s -> s.copy(logs = (s.logs + line).takeLast(80)) }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            log("Advertising started: REMOTE AIR | svc=6958 | mfg=01 02 03 05")
            _state.update { it.copy(active = true, status = "Waiting for wheel...") }
        }

        override fun onStartFailure(errorCode: Int) {
            log("Advertise FAILED: code=$errorCode")
            _state.update { it.copy(active = false, status = "Advertise failed ($errorCode)") }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedWheel = device
                log("WHEEL CONNECTED: ${device.address} (status=$status)")
                _state.update {
                    it.copy(
                        wheelConnected = true,
                        wheelAddress = device.address,
                        status = "Wheel connected (${device.address})",
                    )
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedWheel?.address == device.address) connectedWheel = null
                log("WHEEL DISCONNECTED: ${device.address} (status=$status)")
                _state.update {
                    it.copy(
                        wheelConnected = false,
                        wheelAddress = null,
                        status = if (it.active) "Waiting for wheel..." else "Bridge OFF",
                    )
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val hex = value?.joinToString(" ") { "%02X".format(it) } ?: ""
            log("WHEEL DESC WRITE ${descriptor.characteristic.uuid.toString().substring(4, 8)}/${descriptor.uuid.toString().substring(4, 8)}: [$hex]")
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val shortUuid = characteristic.uuid.toString().substring(4, 8).uppercase(Locale.ROOT)
            val reply = when (shortUuid) {
                "2A29" -> "PDMOVIE".toByteArray()
                "2A24" -> "REMOTE AIR".toByteArray()
                "2A25" -> "20220510".toByteArray()
                "2A27" -> "VXP3.0".toByteArray()
                "2A26" -> "VXP1.5".toByteArray()
                "2A28" -> "v5.0".toByteArray()
                "FFF2" -> byteArrayOf(0x7B, 0x30, 0x80.toByte(), 0xB0.toByte(), 0x7D)
                else -> ByteArray(0)
            }
            log("WHEEL READ $shortUuid -> ${reply.size}B")
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, reply)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            val data = value ?: return
            val shortUuid = characteristic.uuid.toString().substring(4, 8).uppercase(Locale.ROOT)
            handleWheelWrite(device, shortUuid, data)
        }
    }

    private fun notifyWheel(device: BluetoothDevice, payload: ByteArray) {
        val c = fff1Char ?: return
        val srv = gattServer ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            srv.notifyCharacteristicChanged(device, c, false, payload)
        } else {
            @Suppress("DEPRECATION")
            c.value = payload
            @Suppress("DEPRECATION")
            srv.notifyCharacteristicChanged(device, c, false)
        }
    }

    private var rxCount = 0

    private fun handleWheelWrite(device: BluetoothDevice, shortUuid: String, data: ByteArray) {
        rxCount++
        val hex = data.joinToString(" ") { "%02X".format(it) }
        val ascii = data.map { b ->
            when {
                b == 0x0A.toByte() -> "\\n"
                b == 0x0D.toByte() -> "\\r"
                b in 32..126 -> b.toInt().toChar().toString()
                else -> "."
            }
        }.joinToString("")

        // Log first 20 packets + any non-0xFE/0x80 packet + every 15th stream packet
        val isStream = data.size >= 3 && data[0] == 0x7B.toByte() && (data[2] == 0xFE.toByte() || data[2] == 0x80.toByte())
        if (!isStream || rxCount <= 15 || rxCount % 15 == 0) {
            log("WHEEL RX($shortUuid) #$rxCount: [$hex] '$ascii'")
        }

        // Decode binary 0xFE position from wheel -> forward to motor!
        if (data.size == 17 && data[0] == 0x7B.toByte() && data[2] == 0xFE.toByte()) {
            val tel = PdProtocol.decodeBinaryFrame(data)
            if (tel is PdProtocol.Telemetry.LivePositions) {
                val pos = tel.channels.firstOrNull()
                if (pos != null) {
                    _state.update { it.copy(lastWheelPos = pos) }
                    onWheelPosition(pos)
                }
            }
            // Reply with 0x81 status frame so wheel stays happy
            notifyWheel(device, byteArrayOf(0x7B, 0x30, 0x81.toByte(), 0x80.toByte(), 0x81.toByte(), 0xD8.toByte(), 0x9E.toByte(), 0x91.toByte(), 0x86.toByte(), 0xE1.toByte(), 0x7D))
            return
        }

        // Reply to 0x80 poll with 0xFE current pos
        if (data.size == 5 && data[0] == 0x7B.toByte() && data[2] == 0x80.toByte()) {
            val pos = _state.value.lastWheelPos ?: 3600
            notifyWheel(device, PdProtocol.streamBinaryPositions(focus = pos))
            return
        }

        // Reply to ASCII handshake / position commands
        val text = String(data, Charsets.US_ASCII)
        when {
            text.startsWith("@000") -> notifyWheel(device, "#00516\r\n".toByteArray(Charsets.US_ASCII))
            text.startsWith("@13F") -> {
                val full = "#A7E100E100E100E100E100E100E10\r\n".toByteArray(Charsets.US_ASCII)
                notifyWheel(device, full.copyOfRange(0, 20))
                notifyWheel(device, full.copyOfRange(20, full.size))
            }
            text.startsWith("@100") && text.length >= 10 -> {
                val lo = text.substring(4, 6).toIntOrNull(16)
                val hi = text.substring(6, 8).toIntOrNull(16)
                if (lo != null && hi != null) {
                    val pos = (lo or (hi shl 8)).coerceIn(PdProtocol.MIN_POS, PdProtocol.MAX_POS)
                    _state.update { it.copy(lastWheelPos = pos) }
                    onWheelPosition(pos)
                }
            }
        }
    }

    fun start() {
        stop()
        val adp = adapter ?: run {
            _state.update { it.copy(status = "Bluetooth adapter unavailable") }
            return
        }
        val advertiser = adp.bluetoothLeAdvertiser ?: run {
            _state.update { it.copy(status = "BLE Advertising not supported") }
            return
        }

        savedAdapterName = adp.name
        runCatching { adp.name = "REMOTE AIR" }

        val srv = btManager.openGattServer(context, gattCallback)
        gattServer = srv

        // Add Device Information Service 0x180A
        val dis = BluetoothGattService(UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        for (u in listOf("2a29", "2a24", "2a25", "2a27", "2a26", "2a28")) {
            dis.addCharacteristic(
                BluetoothGattCharacteristic(
                    UUID.fromString("0000$u-0000-1000-8000-00805f9b34fb"),
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                )
            )
        }
        srv.addService(dis)

        // Add PDMOVIE Service 0xFFF0
        val fff0 = BluetoothGattService(UUID.fromString(PdProtocol.SERVICE_UUID), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val c1 = BluetoothGattCharacteristic(
            UUID.fromString(PdProtocol.NOTIFY_CHAR_UUID),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        c1.addDescriptor(
            BluetoothGattDescriptor(
                UUID.fromString(PdProtocol.CCCD_UUID),
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            )
        )
        fff1Char = c1
        fff0.addCharacteristic(c1)

        val c2 = BluetoothGattCharacteristic(
            UUID.fromString(PdProtocol.WRITE_CHAR_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        fff0.addCharacteristic(c2)

        val c3 = BluetoothGattCharacteristic(
            UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb"),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        c3.addDescriptor(
            BluetoothGattDescriptor(
                UUID.fromString(PdProtocol.CCCD_UUID),
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            )
        )
        fff0.addCharacteristic(c3)
        srv.addService(fff0)

        // Exact mirror of Motor Mini advertisement: Service 6958 + MfgData [01 02 03 05] + Name "REMOTE AIR"
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val advData = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(UUID.fromString("00006958-0000-1000-8000-00805f9b34fb")))
            .addManufacturerData(0x0201, byteArrayOf(0x03, 0x05))
            .addServiceData(
                ParcelUuid(UUID.fromString("0000fccf-0000-1000-8000-00805f9b34fb")),
                byteArrayOf(0x83.toByte(), 0xCF.toByte(), 0x06, 0xE3.toByte()),
            )
            .setIncludeTxPowerLevel(false)
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        advertiser.startAdvertising(settings, advData, scanResp, advertiseCallback)
    }

    fun stop() {
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        runCatching { gattServer?.close() }
        gattServer = null
        fff1Char = null
        connectedWheel = null
        savedAdapterName?.let { runCatching { adapter?.name = it } }
        savedAdapterName = null
        _state.update { it.copy(active = false, wheelConnected = false, wheelAddress = null, status = "Bridge OFF") }
    }
}
