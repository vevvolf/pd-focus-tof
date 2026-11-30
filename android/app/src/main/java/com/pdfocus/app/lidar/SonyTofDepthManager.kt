package com.pdfocus.app.lidar

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val SONY_EXTENDED_DEPTH_MODE = 9
internal val SONY_REDUCED_DEPTH_SIZES = mapOf(10 to Size(80, 60), 11 to Size(48, 36))
private const val SONY_FAST_PERIOD_NS = 34_000_000L
private const val SONY_DEFAULT_PERIOD_NS = 200_000_000L

enum class ConfidenceFilter(val label: String) {
    /** Show all measured pixels (confidence 0..7), just like Sony's ServiceMenu Tof3dCameraFragment */
    ALL("Sony compatible"),
    PACKED("DEPTH16 (experimental)"),
    /** Filter out only the lowest confidence tier (1) */
    MEDIUM_PLUS("Med+ (0,2..7)"),
    /** Strict high confidence only (top-3-bit == 0) */
    HIGH_ONLY("High (100%)"),
}

enum class DepthColorMap(val label: String) {
    TURBO_AUTO("Turbo (Auto Contrast)"),
    TURBO_FIXED("Turbo (Fixed)"),
    SONY_GRAY("Sony Grayscale"),
}

data class LidarUiState(
    val active: Boolean = false,
    val status: String = "Idle (Sony 3D iToF Camera 5)",
    val cameraId: String? = null,
    val width: Int = 240,
    val height: Int = 180,
    val fps: Float = 0f,
    val frameCount: Int = 0,
    /** Normalized target point in rotated portrait space [0..1, 0..1] */
    val roiNormX: Float = 0.5f,
    val roiNormY: Float = 0.5f,
    /** Measured distance in mm around the reticle. */
    val roiDistanceMm: Int? = null,
    val roiConfidence: Float = 0f,
    val minDistanceMm: Int? = null,
    val maxDistanceMm: Int? = null,
    /** Strict 100%-confidence pixel percentage */
    val highConfPercent: Int = 0,
    /** Total visible pixel percentage after confidence filter + spatial hole-filling */
    val coveragePercent: Int = 0,
    /** Confidence filter mode */
    val confidenceFilter: ConfidenceFilter = ConfidenceFilter.ALL,
    /** Spatial hole filling + 3x3 bilateral/median smoothing */
    val holeFillingEnabled: Boolean = true,
    /** Temporal EMA smoothing across frames to prevent flicker in low-reflectivity zones */
    val temporalHoldEnabled: Boolean = true,
    /** Heatmap color palette & contrast stretch */
    val colorMap: DepthColorMap = DepthColorMap.TURBO_AUTO,
    /** Contrast scale factor (0.5x = ultra high contrast for subtle relief, 1.0x = auto scene span, 2.0x = wide range) */
    val contrastSpanMm: Int = 5000,
    /** Requested Sony iToF vendor mode. Zero is the normal capture mode. */
    val sonyDepthMode: Int = 0,
    val fastCaptureEnabled: Boolean = false,
    /**
     * Simultaneous Dual-Camera Master/Slave mode:
     * Only enable if explicitly requested; opening Camera 2 alongside Camera 5 can preempt
     * Camera 5's VCSEL laser driver on Xperia 1 IV.
     */
    val dualMasterEnabled: Boolean = false,
    val masterTofDistanceMm: Int? = null,
    val masterTofRect: String? = null,
    /** ARGB8888 pixels for the rotated portrait depth map. */
    val displayWidth: Int = 180,
    val displayHeight: Int = 240,
    val heatmapPixels: IntArray = IntArray(0),
    val logs: List<String> = emptyList(),
)

/**
 * Native Camera2 DEPTH16 manager for Sony Xperia 1 IV 3D iToF sensor (`cameraId = "5"`).
 *
 * Incorporates findings from Sony's native `com.sonymobile.smtofrgbc` (`Tof3dCameraFragment`):
 * 1. Sets `CONTROL_AF_MODE = OFF (0)` and `CONTROL_AE_MODE = OFF (0)` so the Camera2 HAL
 *    doesn't stall in `aeState = SEARCHING` (~5 fps) and instead runs at full iToF speed.
 * 2. Applies `com.sonymobile.depth.mode` as a session parameter where supported.
 * 3. Decodes all 8 confidence levels (`top 3 bits = (sample ushr 13) & 0x7`) and `depthMm = sample & 0x1FFF`
 *    instead of discarding non-zero confidence bits into black pixels, plus optional spatial hole-filling
 *    and temporal EMA persistence so dark/distant surfaces remain visible.
 */
class SonyTofDepthManager(private val context: Context) {
    private val TAG = "SonyTofDepth"
    private val depthModeKeyName = "com.sonymobile.depth.mode"
    private val depthExposureKeyName = "com.sonymobile.depth.exposureTime"
    private val depthPeriodKeyName = "com.sonymobile.depth.frameDuration"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val _state = MutableStateFlow(LidarUiState())
    val state: StateFlow<LidarUiState> = _state.asStateFlow()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var configuredDepthMode: Int? = null
    private var configuredFastCapture = false
    private var imageReader: ImageReader? = null
    private var depthCapture: DepthFrameCapture? = null
    private var diagnosticExposureNs: Long? = null
    private var diagnosticPeriodNs: Long? = null
    private var probeTallDepthStream = false

    // Master RGB Camera 0 (or 2) for long-range ToF trigger (`com.sonymobile.statistics.tofMeasureMode = 1`)
    private var masterCameraDevice: CameraDevice? = null
    private var masterCaptureSession: CameraCaptureSession? = null
    private var masterDummyReader: ImageReader? = null
    private var masterFramesReceived = false

    private var lastFpsTimestampMs = 0L
    private var framesSinceLastFps = 0
    private var lastUiEmitMs = 0L
    private var lastDepthLogMs = 0L
    var autoSweepModes = false

    // Reusable buffers (240x180 = 43,200 pixels) to avoid GC pauses
    private val rawDepthMm = IntArray(240 * 180)
    private val rawConfPercent = IntArray(240 * 180)
    private val scratchDepthMm = IntArray(240 * 180)
    private val filteredDepthMm = IntArray(240 * 180)
    private val temporalDepthMm = IntArray(240 * 180)
    private val farCandidateMm = IntArray(240 * 180)
    private val farCandidateAge = IntArray(240 * 180)
    private val temporalAge = IntArray(240 * 180)
    private val portraitPixels = IntArray(180 * 240)
    private val confHistogram = IntArray(8)

    // Smooth auto-contrast bounds (in mm)
    private var autoNearMm = 200f
    private var autoFarMm = 2500f

    private fun log(msg: String) {
        Log.i(TAG, msg)
        _state.update { s ->
            s.copy(logs = (s.logs + msg).takeLast(60))
        }
    }

    fun setRoiNormalized(nx: Float, ny: Float) {
        _state.update {
            it.copy(
                roiNormX = nx.coerceIn(0.05f, 0.95f),
                roiNormY = ny.coerceIn(0.05f, 0.95f),
            )
        }
    }

    internal fun prepareDepthCapture(
        frameCount: Int,
        requestedMode: Int,
        exposureMs: Int,
        periodMs: Int,
        probeTallStream: Boolean,
    ) {
        if (_state.value.active) return
        val mode = requestedMode.coerceIn(0, 18)
        val maxFrames = if (probeTallStream) 5 else 120
        depthCapture = DepthFrameCapture(context.cacheDir, mode, frameCount.coerceIn(1, maxFrames))
        diagnosticExposureNs = exposureMs.takeIf { it > 0 }?.times(1_000_000L)
        diagnosticPeriodNs = periodMs.takeIf { it > 0 }?.times(1_000_000L)
        probeTallDepthStream = probeTallStream
        _state.update { it.copy(sonyDepthMode = mode, holeFillingEnabled = false, temporalHoldEnabled = false) }
    }

    fun setContrastSpanMm(spanMm: Int) {
        _state.update { it.copy(contrastSpanMm = spanMm.coerceIn(500, 6000)) }
    }

    fun setSonyDepthMode(mode: Int) {
        val clamped = mode.coerceIn(0, 18)
        if (_state.value.sonyDepthMode == clamped) return
        _state.update { it.copy(sonyDepthMode = clamped) }
        log("Switching Sony iToF mode -> $clamped")
        refreshDepthSession()
    }

    fun toggleFastCapture() {
        _state.update { it.copy(fastCaptureEnabled = !it.fastCaptureEnabled) }
        refreshDepthSession()
    }

    private fun refreshDepthSession() {
        val handler = cameraHandler ?: return
        handler.post {
            val camera = cameraDevice ?: return@post
            val reader = imageReader ?: return@post
            val requested = _state.value
            if (cameraHandler == handler && captureSession != null &&
                (configuredDepthMode != requested.sonyDepthMode || configuredFastCapture != requested.fastCaptureEnabled)
            ) {
                createDepthSession(camera, reader, handler)
            }
        }
    }

    fun cycleConfidenceFilter() {
        val next = when (_state.value.confidenceFilter) {
            ConfidenceFilter.ALL -> ConfidenceFilter.PACKED
            ConfidenceFilter.PACKED -> ConfidenceFilter.MEDIUM_PLUS
            ConfidenceFilter.MEDIUM_PLUS -> ConfidenceFilter.HIGH_ONLY
            ConfidenceFilter.HIGH_ONLY -> ConfidenceFilter.ALL
        }
        _state.update { it.copy(confidenceFilter = next) }
        log("Confidence filter -> ${next.label}")
    }

    fun cycleColorMap() {
        val next = when (_state.value.colorMap) {
            DepthColorMap.TURBO_AUTO -> DepthColorMap.TURBO_FIXED
            DepthColorMap.TURBO_FIXED -> DepthColorMap.SONY_GRAY
            DepthColorMap.SONY_GRAY -> DepthColorMap.TURBO_AUTO
        }
        _state.update { it.copy(colorMap = next) }
        log("Color map -> ${next.label}")
    }

    fun toggleHoleFilling() {
        _state.update { it.copy(holeFillingEnabled = !it.holeFillingEnabled) }
    }

    fun toggleTemporalHold() {
        _state.update { it.copy(temporalHoldEnabled = !it.temporalHoldEnabled) }
        cameraHandler?.post { clearDepthHistory() }
    }

    private fun clearDepthHistory() {
        farCandidateMm.fill(0)
        farCandidateAge.fill(0)
        temporalDepthMm.fill(0)
        temporalAge.fill(0)
    }

    fun toggleDualMaster() {
        val next = !_state.value.dualMasterEnabled
        _state.update { it.copy(dualMasterEnabled = next, masterTofDistanceMm = null, masterTofRect = null) }
        log("Dual Master RGB+iToF -> $next")
        if (_state.value.active) {
            val h = cameraHandler ?: return
            h.post {
                if (cameraHandler != h || _state.value.dualMasterEnabled != next) return@post
                if (next && configuredDepthMode != null) {
                    startMasterRgbCamera(h)
                } else if (!next) {
                    stopMasterRgbCamera()
                }
            }
        }
    }

    fun findDepthCameraId(): String? {
        val candidateIds = (cameraManager.cameraIdList.toList() + listOf("5", "2", "3", "4", "6")).distinct()
        for (id in candidateIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val hasDepth = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val depthSizes = map?.getOutputSizes(ImageFormat.DEPTH16)
                if (hasDepth || !depthSizes.isNullOrEmpty()) {
                    return id
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (_state.value.active) return
        val camId = findDepthCameraId() ?: "5"
        val streamHeight = if (probeTallDepthStream) 3644 else 180
        if (probeTallDepthStream) {
            val sizes = runCatching {
                cameraManager.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.DEPTH16)
            }.getOrNull().orEmpty()
            log("Camera $camId public DEPTH16 output sizes: ${sizes.joinToString()}")
            if (sizes.none { it.width == 240 && it.height == streamHeight }) {
                depthSessionFailed("Camera $camId does not advertise 240x$streamHeight as DEPTH16")
                return
            }
        }
        log("Starting Sony iToF depth stream on cameraId=$camId")

        clearDepthHistory()
        lastFpsTimestampMs = 0L
        framesSinceLastFps = 0
        lastUiEmitMs = 0L

        val thread = HandlerThread("SonyTofCameraThread").also { it.start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val reader = try {
            ImageReader.newInstance(240, streamHeight, ImageFormat.DEPTH16, 4)
        } catch (error: IllegalArgumentException) {
            depthSessionFailed("Could not open a 240x$streamHeight depth reader: ${error.message}")
            return
        }
        reader.setOnImageAvailableListener({ ir ->
            val image = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val mode = configuredDepthMode ?: return@setOnImageAvailableListener
                if (imageReader != ir || !_state.value.active) return@setOnImageAvailableListener
                val plane = image.planes[0]
                val capture = depthCapture
                if (capture != null && mode == capture.mode) {
                    if (capture.record(image.timestamp, image.width, image.height, plane.buffer, plane.rowStride, plane.pixelStride)) {
                        depthCapture = null
                        capture.save()
                        log("Saved ${capture.frameCount} raw depth frames in ${DepthFrameCapture.FILE_NAME}")
                    }
                }
                if (image.height == 180) {
                    processDepth16Image(image.width, image.height, plane.buffer, plane.rowStride, plane.pixelStride, mode)
                }
            } catch (t: Throwable) {
                log("Frame parse err: ${t.message}")
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        _state.update {
            it.copy(
                active = true,
                cameraId = camId,
                status = "Opening iToF Camera $camId...",
                frameCount = 0,
            )
        }

        try {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cameraHandler != handler) {
                        camera.close()
                        return
                    }
                    log("Camera $camId opened")
                    cameraDevice = camera
                    createDepthSession(camera, reader, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraHandler != handler) return
                    log("Camera $camId disconnected")
                    depthSessionFailed("Camera $camId disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraHandler != handler) return
                    log("Camera $camId error=$error")
                    depthSessionFailed("Camera error ($error)")
                }
            }, handler)
        } catch (e: Exception) {
            log("openCamera($camId) failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.update { it.copy(status = "Open failed: ${e.message}", active = false) }
            stopInternal()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMasterRgbCamera(handler: Handler) {
        if (masterDummyReader != null) return
        // Note: In dumpsys media.camera, Camera 2 (24mm main physical sensor SEM12BC4) has
        // com.sonymobile.statistics.info.availableTofMeasureMode = [0, 1] and maxTofAreaCount = [1],
        // whereas Camera 0 has availableTofMeasureMode = [0]. Let's try Camera 2 first, fallback to Camera 0!
        val masterId = try {
            cameraManager.getCameraCharacteristics("2")
            "2"
        } catch (_: Exception) {
            "0"
        }
        log("Opening Master RGB Camera $masterId with tofMeasureMode=1...")
        val dummyReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        dummyReader.setOnImageAvailableListener({ ir ->
            try { ir.acquireLatestImage()?.close() } catch (_: Exception) {}
        }, handler)
        masterDummyReader = dummyReader

        try {
            cameraManager.openCamera(masterId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (masterDummyReader != dummyReader) {
                        camera.close()
                        return
                    }
                    log("Master RGB Camera $masterId opened")
                    masterCameraDevice = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(dummyReader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (masterDummyReader != dummyReader) {
                                        session.close()
                                        return
                                    }
                                    log("Master RGB Camera $masterId session configured")
                                    masterCaptureSession = session
                                    startMasterRepeatingRequest(camera, session, dummyReader.surface, handler)
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    session.close()
                                    if (masterDummyReader != dummyReader) return
                                    log("Master RGB Camera $masterId session configure FAILED")
                                    stopMasterRgbCamera()
                                }
                            },
                            handler
                        )
                    } catch (e: Exception) {
                        log("Master RGB createCaptureSession err: ${e.message}")
                        stopMasterRgbCamera()
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (masterDummyReader != dummyReader) return
                    log("Master RGB Camera $masterId disconnected")
                    stopMasterRgbCamera()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (masterDummyReader != dummyReader) return
                    log("Master RGB Camera $masterId error=$error")
                    stopMasterRgbCamera()
                }
            }, handler)
        } catch (e: Exception) {
            log("openCamera(master=$masterId) failed: ${e.message}")
            stopMasterRgbCamera()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun startMasterRepeatingRequest(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface,
        handler: Handler,
    ) {
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
            }
            // Apply com.sonymobile.statistics.tofMeasureMode = 1 (Byte or Integer)
            applySonyVendorByteTag(reqBuilder, "com.sonymobile.statistics.tofMeasureMode", 1.toByte())

            val resultAreaKey: CaptureResult.Key<IntArray>? = try {
                val ctor = CaptureResult.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
                ctor.isAccessible = true
                ctor.newInstance("com.sonymobile.statistics.tofMeasureArea", IntArray::class.java) as CaptureResult.Key<IntArray>
            } catch (e: Exception) {
                log("tofMeasureArea key err: ${e.message}")
                null
            }

            session.setRepeatingRequest(reqBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (masterCaptureSession != session) return
                    if (!masterFramesReceived) {
                        masterFramesReceived = true
                        log("Master RGB first capture result")
                    }
                    if (resultAreaKey != null) {
                        val area = try { result.get(resultAreaKey) } catch (_: Exception) { null }
                        if (area != null && area.size >= 5) {
                            val distMm = area[4]
                            val rectStr = "[${area[0]},${area[1]}..${area[2]},${area[3]}]"
                            _state.update { s ->
                                s.copy(
                                    masterTofDistanceMm = if (distMm > 0) distMm else s.masterTofDistanceMm,
                                    masterTofRect = rectStr,
                                )
                            }
                            if (_state.value.frameCount % 15 == 0) {
                                log("Master ToF Area: dist=${distMm}mm rect=$rectStr raw=${area.joinToString(",")}")
                            }
                        }
                    }
                }
            }, handler)
            log("Master RGB repeating request started (tofMeasureMode=1)")
        } catch (e: Exception) {
            log("startMasterRepeatingRequest err: ${e.message}")
            stopMasterRgbCamera()
        }
    }

    private fun stopMasterRgbCamera() {
        masterFramesReceived = false
        try { masterCaptureSession?.close() } catch (_: Exception) {}
        masterCaptureSession = null
        try { masterCameraDevice?.close() } catch (_: Exception) {}
        masterCameraDevice = null
        try { masterDummyReader?.close() } catch (_: Exception) {}
        masterDummyReader = null
    }

    private fun buildDepthCaptureRequest(
        camera: CameraDevice,
        surface: Surface,
        mode: Int,
        characteristics: CameraCharacteristics,
        fastCapture: Boolean,
    ): CaptureRequest {
        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        }
        if (characteristics.availableCaptureRequestKeys.orEmpty().any { it.name == depthModeKeyName }) {
            applySonyVendorByteTag(reqBuilder, depthModeKeyName, mode.toByte())
        }
        diagnosticExposureNs?.let { applyDiagnosticExposure(reqBuilder, characteristics, it) }
        val requestedPeriod = diagnosticPeriodNs ?: when {
            fastCapture -> SONY_FAST_PERIOD_NS
            configuredFastCapture -> SONY_DEFAULT_PERIOD_NS
            else -> null
        }
        requestedPeriod?.let { applyDiagnosticPeriod(reqBuilder, characteristics, it) }
        return reqBuilder.build()
    }

    private fun applyDiagnosticExposure(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        nanoseconds: Long,
    ) {
        val rangeKey = characteristics.keys.find { it.name == "com.sonymobile.depth.exposureTimeRange" }
        val range = rangeKey?.let { runCatching { characteristics.get(it) as? LongArray }.getOrNull() }
        val limits = range?.takeIf { it.size == 2 }?.let { it[0]..it[1] }
        applyDiagnosticTime(builder, characteristics, depthExposureKeyName, nanoseconds, limits)
    }

    private fun applyDiagnosticPeriod(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        nanoseconds: Long,
    ) {
        val maximumKey = characteristics.keys.find { it.name == "com.sonymobile.depth.maxFrameDurations" }
        val limits = runCatching {
            val maximum = (maximumKey?.let { characteristics.get(it) } as? LongArray)?.maxOrNull()
            val size = Size(240, if (probeTallDepthStream) 3644 else 180)
            val minimum = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputMinFrameDuration(ImageFormat.DEPTH16, size)
            if (minimum != null && minimum > 0 && maximum != null) minimum..maximum else null
        }.getOrNull()
        applyDiagnosticTime(builder, characteristics, depthPeriodKeyName, nanoseconds, limits)
    }

    @Suppress("UNCHECKED_CAST")
    private fun applyDiagnosticTime(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        name: String,
        nanoseconds: Long,
        limits: LongRange?,
    ) {
        val key = characteristics.availableCaptureRequestKeys.orEmpty().find { it.name == name }
        try {
            if (key == null || limits == null || nanoseconds !in limits) {
                log("Diagnostic $name unavailable for ${nanoseconds / 1_000_000} ms")
                return
            }
            builder.set(key as CaptureRequest.Key<LongArray>, longArrayOf(nanoseconds))
            log("Requested $name ${nanoseconds / 1_000_000} ms")
        } catch (error: Exception) {
            log("Diagnostic $name rejected: ${error.message}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun applySonyVendorByteTag(builder: CaptureRequest.Builder, keyName: String, value: Byte) {
        try {
            val ctor = CaptureRequest.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
            ctor.isAccessible = true
            val key = ctor.newInstance(keyName, Byte::class.javaPrimitiveType) as CaptureRequest.Key<Byte>
            builder.set(key, value)
            log("Set vendor tag $keyName = $value (Byte)")
            return
        } catch (e: Exception) {
            log("Byte vendor tag $keyName err: ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val ctor = CaptureRequest.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
            ctor.isAccessible = true
            val key = ctor.newInstance(keyName, Int::class.javaPrimitiveType) as CaptureRequest.Key<Int>
            builder.set(key, value.toInt())
            log("Set vendor tag $keyName = ${value.toInt()} (Int)")
        } catch (e: Exception) {
            log("Int vendor tag $keyName err: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun createDepthSession(camera: CameraDevice, reader: ImageReader, handler: Handler) {
        val requested = _state.value
        val mode = requested.sonyDepthMode
        val fastCapture = requested.fastCaptureEnabled
        configuredDepthMode = null
        clearDepthHistory()
        lastFpsTimestampMs = 0L
        framesSinceLastFps = 0
        lastDepthLogMs = 0L
        _state.update {
            it.copy(
                status = "Configuring iToF mode $mode…",
                fps = 0f,
                roiDistanceMm = null,
                roiConfidence = 0f,
                minDistanceMm = null,
                maxDistanceMm = null,
                highConfPercent = 0,
                coveragePercent = 0,
                heatmapPixels = IntArray(0),
            )
        }
        try {
            captureSession?.close()
            captureSession = null

            val characteristics = cameraManager.getCameraCharacteristics(camera.id)
            val request = buildDepthCaptureRequest(camera, reader.surface, mode, characteristics, fastCapture)
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraHandler != handler) {
                        session.close()
                        return
                    }
                    captureSession = session
                    val current = _state.value
                    if (current.sonyDepthMode != mode || current.fastCaptureEnabled != fastCapture) {
                        createDepthSession(camera, reader, handler)
                        return
                    }
                    val stream = "${reader.width}x${reader.height}"
                    log("Depth CaptureSession configured (requested mode=$mode, $stream DEPTH16)")
                    try {
                        reader.acquireLatestImage()?.close()
                        startDepthRepeatingRequest(session, request, characteristics, mode, handler)
                        configuredDepthMode = mode
                        configuredFastCapture = fastCapture
                        val shownSize = if (reader.height == 180) SONY_REDUCED_DEPTH_SIZES[mode] else null
                        _state.update { it.copy(status = "3D iToF Active (${shownSize ?: stream})") }
                        if (_state.value.dualMasterEnabled) startMasterRgbCamera(handler)
                    } catch (e: Exception) {
                        depthSessionFailed("Starting depth capture failed: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (cameraHandler == handler) depthSessionFailed("Depth session failed (mode=$mode)")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val hasModeSessionKey = characteristics.availableSessionKeys.orEmpty().any { it.name == depthModeKeyName }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(reader.surface)),
                    { handler.post(it) },
                    callback,
                )
                if (hasModeSessionKey) config.sessionParameters = request
                log("Configuring depth session requestedMode=$mode modeSessionKey=$hasModeSessionKey")
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(reader.surface), callback, handler)
            }
        } catch (e: Exception) {
            depthSessionFailed("Creating depth session failed: ${e.message}")
        }
    }

    private fun depthSessionFailed(reason: String) {
        stopInternal()
        _state.update { it.copy(status = reason, active = false, fps = 0f) }
        log(reason)
    }

    private fun startDepthRepeatingRequest(
        session: CameraCaptureSession,
        request: CaptureRequest,
        characteristics: CameraCharacteristics,
        mode: Int,
        handler: Handler,
    ) {
        val vendorKeys = characteristics.availableCaptureResultKeys.orEmpty().filter { it.name.startsWith("com.sonymobile.depth.") }
        session.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
            private var reported = false

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (reported || captureSession != session) return
                reported = true
                val metadata = vendorKeys.joinToString(" ") { key ->
                    val value = when (val raw = runCatching { result.get(key) }.getOrNull()) {
                        is ByteArray -> raw.contentToString()
                        is IntArray -> raw.contentToString()
                        is LongArray -> raw.contentToString()
                        else -> raw?.toString() ?: "unavailable"
                    }
                    "${key.name.substringAfterLast('.')}=$value"
                }
                log("Depth capture result requestedMode=$mode ${metadata.ifEmpty { "vendor metadata unavailable" }}")
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure,
            ) {
                if (captureSession == session) log("CaptureFailed mode=$mode reason=${failure.reason}")
            }
        }, handler)
    }

    private fun processDepth16Image(
        streamWidth: Int,
        streamHeight: Int,
        buffer: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        mode: Int,
    ) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val cap = buffer.remaining()
        val curState = _state.value
        val filter = curState.confidenceFilter
        // Sony writes these lower-resolution maps consecutively from the start of the 240×180 plane.
        val logicalSize = SONY_REDUCED_DEPTH_SIZES[mode]
        val w = logicalSize?.width ?: streamWidth
        val h = logicalSize?.height ?: streamHeight
        val pixelCount = w * h

        confHistogram.fill(0)
        var highConfCount = 0
        var rawAcceptedCount = 0

        // Pass 1: Decode 16-bit DEPTH16 samples & apply confidence policy
        // Look at both:
        // - Standard Android DEPTH16 13-bit mask: depthMm13 = sample & 0x1FFF
        // - Raw 16-bit unsigned value (as used in Sony's Tof3dCameraFragment where sample <= 32000)
        var sentinelCount = 0
        var farLegacy = 0
        var farPackedOnly = 0
        var zeroDepthCount = 0
        var maxConf0Mm = 0
        var maxConfNonZeroMm = 0
        for (y in 0 until (pixelCount + streamWidth - 1) / streamWidth) {
            val rowOffset = y * rowStride
            val rowIdx = y * streamWidth
            for (x in 0 until min(streamWidth, pixelCount - rowIdx)) {
                val byteIndex = rowOffset + x * pixelStride
                val idx = rowIdx + x
                rawDepthMm[idx] = 0
                rawConfPercent[idx] = 0
                if (byteIndex + 1 >= cap) continue
                val sample = buffer.getShort(byteIndex).toInt() and 0xFFFF
                val depthMm = sample and 0x1FFF
                val confCode = (sample ushr 13) and 0x07
                confHistogram[confCode]++
                if (depthMm == 0) zeroDepthCount++
                if (sample in 32000..32002) sentinelCount++

                val confPct = when (confCode) {
                    0 -> 100
                    1 -> 0
                    else -> ((confCode - 1) * 100) / 7
                }

                rawConfPercent[idx] = confPct

                val plausible = depthMm in 60..7200
                val legacyValid = plausible && sample <= 32000
                if (plausible) {
                    if (confCode == 0) maxConf0Mm = max(maxConf0Mm, depthMm)
                    else maxConfNonZeroMm = max(maxConfNonZeroMm, depthMm)
                }
                if (depthMm in 1401..5000) {
                    if (legacyValid) farLegacy++ else farPackedOnly++
                }
                val depthInRange = if (filter == ConfidenceFilter.PACKED) plausible else legacyValid
                if (depthInRange && confCode == 0) {
                    highConfCount++
                }

                val accepted = depthInRange && when (filter) {
                    ConfidenceFilter.ALL, ConfidenceFilter.PACKED -> true
                    ConfidenceFilter.MEDIUM_PLUS -> confCode != 1
                    ConfidenceFilter.HIGH_ONLY -> confCode == 0
                }

                // Confirm experimental upper-word returns using two direct observations.
                // A missing return may separate the observations by up to two frames.
                val needsConfirmation = accepted && !legacyValid && depthMm > 1400 &&
                    curState.temporalHoldEnabled
                val confirmed = !needsConfirmation || (farCandidateMm[idx] > 0 &&
                    kotlin.math.abs(depthMm - farCandidateMm[idx]) <= 150)
                if (needsConfirmation) {
                    farCandidateMm[idx] = depthMm
                    farCandidateAge[idx] = 0
                } else if (accepted || filter != ConfidenceFilter.PACKED ||
                    !curState.temporalHoldEnabled || farCandidateAge[idx] >= 2) {
                    farCandidateMm[idx] = 0
                } else {
                    farCandidateAge[idx]++
                }
                rawDepthMm[idx] = if (accepted && confirmed) depthMm else 0
                if (rawDepthMm[idx] > 0) rawAcceptedCount++
            }
        }

        // Pass 2: Multi-pass spatial hole-filling + edge-preserving smoothing
        // (fills dark dead zones and low-reflectivity gaps from nearby valid laser returns)
        val resolutionRatio = streamWidth / w
        if (curState.holeFillingEnabled) {
            fillAndSmoothPass(rawDepthMm, scratchDepthMm, w, h, radius = max(1, 3 / resolutionRatio))
            fillAndSmoothPass(scratchDepthMm, filteredDepthMm, w, h, radius = max(1, 4 / resolutionRatio))
        } else {
            System.arraycopy(rawDepthMm, 0, filteredDepthMm, 0, w * h)
        }

        // Pass 3: Temporal EMA persistence (holds pixels for up to 24 frames if laser return drops momentarily,
        // and smooths depth jitter with alpha=0.45)
        var visibleCount = 0
        var minMm = Int.MAX_VALUE
        var maxMm = 0

        val useTemporal = curState.temporalHoldEnabled
        for (i in 0 until (w * h)) {
            val curD = filteredDepthMm[i]
            val outD: Int
            if (useTemporal) {
                val prevD = temporalDepthMm[i]
                if (curD > 0) {
                    outD = if (prevD > 0 && kotlin.math.abs(curD - prevD) < 350) {
                        ((prevD * 55 + curD * 45) / 100)
                    } else {
                        curD
                    }
                    temporalDepthMm[i] = outD
                    temporalAge[i] = 0
                } else if (prevD > 0 && temporalAge[i] < 24) {
                    temporalAge[i] = temporalAge[i] + 1
                    outD = prevD
                } else {
                    temporalDepthMm[i] = 0
                    outD = 0
                }
            } else {
                outD = curD
            }

            filteredDepthMm[i] = outD
            if (outD > 0) {
                visibleCount++
                if (outD < minMm) minMm = outD
                if (outD > maxMm) maxMm = outD
            }
        }

        // Update dynamic contrast stretch range smoothly so scene details pop clearly
        if (minMm < maxMm) {
            val targetNear = max(80f, minMm.toFloat() - 30f)
            val targetFar = max(targetNear + 400f, min(6000f, maxMm.toFloat() + 100f))
            autoNearMm = autoNearMm * 0.8f + targetNear * 0.2f
            autoFarMm = autoFarMm * 0.8f + targetFar * 0.2f
        }

        // FPS tracking
        val now = System.currentTimeMillis()
        framesSinceLastFps++
        var currentFps = curState.fps
        if (lastFpsTimestampMs == 0L) {
            lastFpsTimestampMs = now
        } else if (now - lastFpsTimestampMs >= 500L) {
            currentFps = (framesSinceLastFps * 1000f) / (now - lastFpsTimestampMs)
            framesSinceLastFps = 0
            lastFpsTimestampMs = now
        }

        val uiIntervalMs = if (configuredFastCapture) 30L else 48L
        if (curState.frameCount > 0 && (now - lastUiEmitMs) < uiIntervalMs) {
            return
        }
        lastUiEmitMs = now

        // Pass 4: Rotate 90° CW into portrait and colorize.
        // Also dim low-confidence pixels slightly instead of turning them black, so user sees full structure
        val dispW = h
        val dispH = w
        val nearSpan = when (curState.colorMap) {
            DepthColorMap.TURBO_AUTO -> autoNearMm
            DepthColorMap.TURBO_FIXED -> 150f
            DepthColorMap.SONY_GRAY -> autoNearMm
        }
        val farSpan = when (curState.colorMap) {
            DepthColorMap.TURBO_AUTO -> autoFarMm
            DepthColorMap.TURBO_FIXED -> curState.contrastSpanMm.toFloat()
            DepthColorMap.SONY_GRAY -> autoFarMm
        }

        for (rawY in 0 until h) {
            val dispX = (h - 1) - rawY
            val rowOff = rawY * w
            for (rawX in 0 until w) {
                val dispY = rawX
                val idx = rowOff + rawX
                val dMm = filteredDepthMm[idx]
                val confPct = rawConfPercent[idx]
                val dispIdx = dispY * dispW + dispX
                portraitPixels[dispIdx] = when (curState.colorMap) {
                    DepthColorMap.SONY_GRAY -> depthMmToSonyGrayArgb(dMm, nearSpan, farSpan)
                    else -> depthMmToHeatmapArgb(dMm, nearSpan, farSpan, confPct)
                }
            }
        }

        // Keep the sampling window close to the original 9×9 angular footprint.
        val roiRadius = 4 / resolutionRatio
        val centerDispX = (curState.roiNormX * (dispW - 1)).roundToInt().coerceIn(roiRadius, dispW - 1 - roiRadius)
        val centerDispY = (curState.roiNormY * (dispH - 1)).roundToInt().coerceIn(roiRadius, dispH - 1 - roiRadius)

        val roiSamples = ArrayList<Int>(81)
        var roiConfSum = 0
        var roiConfCount = 0

        for (dy in -roiRadius..roiRadius) {
            for (dx in -roiRadius..roiRadius) {
                val px = centerDispX + dx
                val py = centerDispY + dy
                val rX = py
                val rY = (h - 1) - px
                val rIdx = rY * w + rX
                val d = filteredDepthMm[rIdx]
                if (d in 50..7800) {
                    roiSamples.add(d)
                    roiConfSum += rawConfPercent[rIdx]
                    roiConfCount++
                }
            }
        }

        val roiMedianMm = if (roiSamples.isNotEmpty()) {
            roiSamples.sort()
            roiSamples[roiSamples.size / 2]
        } else null

        val roiAvgConf = if (roiConfCount > 0) (roiConfSum.toFloat() / roiConfCount / 100f) else 0f
        val highConfPct = ((highConfCount * 100f) / (w * h)).roundToInt()
        val coveragePct = ((visibleCount * 100f) / (w * h)).roundToInt()
        val copyPixels = portraitPixels.copyOf(pixelCount)

        if (now - lastDepthLogMs >= 1000L) {
            lastDepthLogMs = now
            val histStr = confHistogram.mapIndexed { i, c -> "c$i:${(c * 100) / (w * h)}%" }.joinToString(" ")
            val rgb = when {
                masterFramesReceived -> "active"
                masterDummyReader != null -> "opening"
                curState.dualMasterEnabled -> "unavailable"
                else -> "off"
            }
            val roi = summarizeRawRoi(buffer, rowStride, pixelStride, streamWidth, w, h, centerDispX, centerDispY, roiRadius)
            log("m=$mode rgb=$rgb filter=$filter fill=${curState.holeFillingEnabled} temporal=$useTemporal cov=$coveragePct% hi=$highConfPct% maxC0=${maxConf0Mm}mm maxCnZ=${maxConfNonZeroMm}mm zero=$zeroDepthCount sentinel=$sentinelCount farLegacy=$farLegacy farPackedOnly=$farPackedOnly accepted=$rawAcceptedCount $roi [$histStr]")
        }

        _state.update { s ->
            s.copy(
                frameCount = s.frameCount + 1,
                width = w,
                height = h,
                displayWidth = dispW,
                displayHeight = dispH,
                fps = currentFps,
                roiDistanceMm = roiMedianMm,
                roiConfidence = roiAvgConf,
                minDistanceMm = if (minMm < Int.MAX_VALUE) minMm else null,
                maxDistanceMm = if (maxMm > 0) maxMm else null,
                highConfPercent = highConfPct,
                coveragePercent = coveragePct,
                heatmapPixels = copyPixels,
            )
        }
    }

    private fun summarizeRawRoi(
        buffer: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        streamWidth: Int,
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
    ): String {
        val legacy = ArrayList<Int>(81)
        val packedOnly = ArrayList<Int>(81)
        for (x in centerX - radius..centerX + radius) {
            val rowStart = (height - 1 - x) * width
            for (y in centerY - radius..centerY + radius) {
                val index = rowStart + y
                val offset = (index / streamWidth) * rowStride + (index % streamWidth) * pixelStride
                if (offset + 1 >= buffer.remaining()) continue
                val word = buffer.getShort(offset).toInt() and 0xFFFF
                val depth = word and 0x1FFF
                if (depth !in 60..7200) continue
                if (word <= 32000) legacy.add(depth) else packedOnly.add(depth)
            }
        }
        legacy.sort()
        packedOnly.sort()
        return "roiLegacy=${legacy.getOrNull(legacy.size / 2) ?: 0}mm/${legacy.size} roiPackedOnly=${packedOnly.getOrNull(packedOnly.size / 2) ?: 0}mm/${packedOnly.size}"
    }

    private fun fillAndSmoothPass(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
        for (y in 0 until h) {
            val rowIdx = y * w
            for (x in 0 until w) {
                val idx = rowIdx + x
                val d = src[idx]
                if (d > 0) {
                    var sum = d * 3
                    var weight = 3
                    if (x > 0) {
                        val n = src[idx - 1]
                        if (n > 0 && kotlin.math.abs(n - d) < 220) { sum += n; weight++ }
                    }
                    if (x + 1 < w) {
                        val n = src[idx + 1]
                        if (n > 0 && kotlin.math.abs(n - d) < 220) { sum += n; weight++ }
                    }
                    if (y > 0) {
                        val n = src[idx - w]
                        if (n > 0 && kotlin.math.abs(n - d) < 220) { sum += n; weight++ }
                    }
                    if (y + 1 < h) {
                        val n = src[idx + w]
                        if (n > 0 && kotlin.math.abs(n - d) < 220) { sum += n; weight++ }
                    }
                    dst[idx] = sum / weight
                } else {
                    var sum = 0
                    var weight = 0
                    val yMin = max(0, y - radius)
                    val yMax = min(h - 1, y + radius)
                    val xMin = max(0, x - radius)
                    val xMax = min(w - 1, x + radius)
                    for (ny in yMin..yMax) {
                        val nRow = ny * w
                        val dy = kotlin.math.abs(ny - y)
                        for (nx in xMin..xMax) {
                            val nd = src[nRow + nx]
                            if (nd > 0) {
                                val dist = dy + kotlin.math.abs(nx - x)
                                val wgt = max(1, (radius * 2 + 1) - dist)
                                sum += nd * wgt
                                weight += wgt
                            }
                        }
                    }
                    dst[idx] = if (weight >= 2) (sum / weight) else 0
                }
            }
        }
    }

    /**
     * Sony ServiceMenu Tof3dCameraFragment style grayscale (near = bright white, far = dark gray).
     */
    private fun depthMmToSonyGrayArgb(depthMm: Int, minMm: Float, maxMm: Float): Int {
        if (depthMm <= 0) return 0xFF0A0C10.toInt()
        val t = ((depthMm - minMm) / max(100f, maxMm - minMm)).coerceIn(0f, 1f)
        val lum = (255f * (1f - t * 0.88f)).toInt().coerceIn(20, 255)
        return (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
    }

    /**
     * High-visibility Turbo false-color heatmap.
     * Even low-confidence or interpolated pixels are rendered (at 70..100% brightness) instead of black,
     * so background walls, dark objects, and edges stay clearly visible.
     */
    private fun depthMmToHeatmapArgb(depthMm: Int, minMm: Float, maxMm: Float, confPct: Int): Int {
        if (depthMm <= 0) {
            return 0xFF0E1117.toInt()
        }
        val span = max(200f, maxMm - minMm)
        val t = ((depthMm - minMm) / span).coerceIn(0f, 1f)
        var r: Int
        var g: Int
        var b: Int
        when {
            t < 0.25f -> {
                val k = t / 0.25f
                r = 255
                g = (55 + 200 * k).toInt()
                b = 25
            }
            t < 0.5f -> {
                val k = (t - 0.25f) / 0.25f
                r = (255 * (1f - k)).toInt()
                g = 255
                b = (25 + 215 * k).toInt()
            }
            t < 0.75f -> {
                val k = (t - 0.5f) / 0.25f
                r = 15
                g = (255 * (1f - k * 0.65f)).toInt()
                b = 245
            }
            else -> {
                val k = (t - 0.75f) / 0.25f
                r = (110 * k).toInt()
                g = (89 * (1f - k * 0.7f)).toInt()
                b = (245 - 65 * k).toInt()
            }
        }
        // Subtle brightness modulation by confidence (72% .. 100%) so high-confidence objects pop
        // while low-confidence background remains clearly visible instead of going black.
        val brightness = (72 + (confPct.coerceIn(0, 100) * 28) / 100)
        r = (r * brightness) / 100
        g = (g * brightness) / 100
        b = (b * brightness) / 100
        return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    fun stop() {
        stopInternal()
        _state.update {
            it.copy(
                active = false,
                status = "Stopped",
                fps = 0f,
            )
        }
        log("Sony iToF depth stream stopped")
    }

    private fun stopInternal() {
        depthCapture = null
        diagnosticExposureNs = null
        diagnosticPeriodNs = null
        probeTallDepthStream = false
        configuredDepthMode = null
        configuredFastCapture = false
        stopMasterRgbCamera()
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { cameraThread?.quitSafely() } catch (_: Exception) {}
        cameraThread = null
        cameraHandler = null
    }
}
