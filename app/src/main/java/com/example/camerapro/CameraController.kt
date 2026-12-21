package com.example.camerapro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class CameraSetup(
    val cameraId: String,
    val isFront: Boolean,
    val sensorOrientation: Int,
    val continuousAf: Boolean,
    val previewSize: Size,
    val jpegSize: Size,
    val manual: Boolean,
    val minIso: Int,
    val maxIso: Int,
    val minNs: Long,
    val maxNs: Long,
    val maxFrameNs: Long,
    val evMin: Int,
    val evMax: Int,
    val evStep: Float,
    val awbModes: List<Int>,
    val minFocus: Float,
    val maxZoom: Float,
    val activeRect: Rect?
)

private fun Size.area(): Long = width.toLong() * height.toLong()
private fun biggest(list: List<Size>): Size? = list.maxByOrNull { it.area() }
private fun sameRatio(s: Size, ratio: Float): Boolean = abs(s.width.toFloat() / s.height - ratio) < 0.02f
private fun num(v: Float): String = String.format(Locale.US, "%.1f", v)

private fun exposure(ns: Long): String =
    if (ns >= 500_000_000L) num(ns / 1_000_000_000f) + " с" else "1/" + (1_000_000_000.0 / ns).roundToLong()

private fun sizeText(sizes: Array<Size>): String {
    val s = sizes.maxByOrNull { it.area() } ?: return "нет"
    return "${s.width}×${s.height} (${num(s.area() / 1_000_000f)} Мп)"
}

private fun facing(v: Int?): String = when (v) {
    CameraMetadata.LENS_FACING_BACK -> "задняя"
    CameraMetadata.LENS_FACING_FRONT -> "фронтальная"
    CameraMetadata.LENS_FACING_EXTERNAL -> "внешняя"
    else -> "?"
}

private fun level(v: Int?): String = when (v) {
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
    else -> "?"
}

private fun capabilities(c: CameraCharacteristics): String {
    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return "нет данных"
    val names = caps.toList().mapNotNull {
        when (it) {
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "ручной сенсор"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "ручная обработка"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "серия"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "мульти-камера"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "глубина"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "монохром"
            else -> null
        }
    }
    return if (names.isEmpty()) "только базовые" else names.joinToString(", ")
}

private fun errorText(code: Int): String = when (code) {
    CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "Камеру использует другое приложение"
    CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "Открыто слишком много камер"
    CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "Камера отключена политикой устройства"
    CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "Сбой камеры"
    CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "Сбой службы камеры"
    else -> "Ошибка камеры, код $code"
}

/** Вся работа с Camera2: выбор камеры, превью, съёмка JPEG. Публичные методы вызывать из главного потока. */
class CameraController(
    context: Context,
    private val controls: Controls,
    private val listener: Listener
) {

    interface Listener {
        fun onCameraStarted()
        fun onPhotoSaved(uri: Uri)
        fun onCameraError(message: String)
        fun onExposure(ns: Long, iso: Int)
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    var setup: CameraSetup? = null
        private set

    private var thread: HandlerThread? = null
    private var bgHandler: Handler? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var generation = 0
    @Volatile private var started = false
    @Volatile private var capturing = false

    // Последний результат автоэкспозиции (нужен для режима S и для старта режима M)
    @Volatile private var aeNs = 0L
    @Volatile private var aeIso = 0
    @Volatile private var lastReport = 0L

    /** Выбирает камеру и размеры. Разрешение на камеру для этого не нужно. */
    fun prepare(): CameraSetup? {
        try {
            val id = findBackCameraId() ?: return null
            val chars = manager.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val jpegs = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: return null
            val jpeg = biggest(jpegs.filter { sameRatio(it, 4f / 3f) }.ifEmpty { jpegs }) ?: return null
            val previews = (map.getOutputSizes(SurfaceHolder::class.java)
                ?: map.getOutputSizes(SurfaceTexture::class.java))?.toList() ?: return null
            // Превью не больше 1920x1080: с максимальным JPEG такая связка гарантирована всем камерам
            val fitting = previews.filter { it.width <= 1920 && it.height <= 1080 }
            val preview = biggest(fitting.filter { sameRatio(it, jpeg.width.toFloat() / jpeg.height) })
                ?: biggest(fitting)
                ?: previews.minByOrNull { it.area() }
                ?: return null
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
            } else {
                chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            }
            return CameraSetup(
                cameraId = id,
                isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                continuousAf = afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true,
                previewSize = preview,
                jpegSize = jpeg,
                manual = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
                    isoRange != null && expRange != null,
                minIso = isoRange?.lower ?: 100,
                maxIso = isoRange?.upper ?: 100,
                minNs = expRange?.lower ?: 0L,
                maxNs = expRange?.upper ?: 0L,
                maxFrameNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L,
                evMin = evRange?.lower ?: 0,
                evMax = evRange?.upper ?: 0,
                evStep = evStep?.toFloat() ?: 0f,
                awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList()
                    ?: listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO),
                minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                maxZoom = zoom ?: 1f,
                activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ).also { setup = it }
        } catch (e: Exception) {
            return null
        }
    }

    private fun findBackCameraId(): String? {
        var first: String? = null
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            // служебные камеры (глубина и т.п.) пропускаем
            if (caps != null && !caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
            if (first == null) first = id
            if (c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK) return id
        }
        return first
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surface: Surface) {
        val s = setup
        if (s == null) {
            listener.onCameraError("Камера не найдена")
            return
        }
        if (started) return
        started = true
        val gen = ++generation
        val t = HandlerThread("CameraBackground").also { it.start() }
        val h = Handler(t.looper)
        thread = t
        bgHandler = h
        try {
            val r = ImageReader.newInstance(s.jpegSize.width, s.jpegSize.height, ImageFormat.JPEG, 2)
            r.setOnImageAvailableListener({ onImage(it) }, h)
            reader = r
            manager.openCamera(s.cameraId, stateCallback(gen, surface), h)
        } catch (e: Exception) {
            fail(gen, "Не удалось открыть камеру: ${e.message}")
        }
    }

    fun closeCamera() {
        val (s, d) = synchronized(lock) {
            generation++
            started = false
            capturing = false
            val pair = Pair(session, cameraDevice)
            session = null
            cameraDevice = null
            previewSurface = null
            pair
        }
        try { s?.close() } catch (e: Exception) { }
        try { d?.close() } catch (e: Exception) { }
        val t = thread
        t?.quitSafely()
        try { t?.join() } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        thread = null
        bgHandler = null
        reader?.close()
        reader = null
    }

    // Выполняет block, только если камеру за это время не закрыли
    private inline fun accept(gen: Int, block: () -> Unit): Boolean = synchronized(lock) {
        if (gen != generation) {
            false
        } else {
            block()
            true
        }
    }

    private fun fail(gen: Int, message: String) {
        mainHandler.post {
            if (gen == generation) {
                closeCamera()
                listener.onCameraError(message)
            }
        }
    }

    private fun stateCallback(gen: Int, surface: Surface) = object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) {
            val ok = accept(gen) { cameraDevice = d }
            if (!ok) {
                d.close()
                return
            }
            startSession(d, surface, gen)
        }

        override fun onDisconnected(d: CameraDevice) {
            d.close()
            fail(gen, "Камера отключена")
        }

        override fun onError(d: CameraDevice, error: Int) {
            d.close()
            fail(gen, errorText(error))
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice, surface: Surface, gen: Int) {
        val r = reader
        if (r == null || !surface.isValid) {
            fail(gen, "Поверхность превью недоступна")
            return
        }
        try {
            d.createCaptureSession(listOf(surface, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    val ok = accept(gen) { session = s }
                    if (!ok) {
                        s.close()
                        return
                    }
                    startPreview(d, s, surface, gen)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail(gen, "Не удалось настроить камеру")
                }
            }, bgHandler)
        } catch (e: Exception) {
            fail(gen, "Не удалось создать сессию: ${e.message}")
        }
    }

    private fun startPreview(d: CameraDevice, s: CameraCaptureSession, surface: Surface, gen: Int) {
        previewSurface = surface
        if (pushPreview(d, s, surface)) {
            mainHandler.post { if (gen == generation) listener.onCameraStarted() }
        } else {
            fail(gen, "Не удалось запустить превью")
        }
    }

    // Каждый раз собираем запрос заново, чтобы старые настройки не «залипали»
    private fun pushPreview(d: CameraDevice, s: CameraCaptureSession, surface: Surface): Boolean {
        return try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(surface)
            applyControls(b, controls, false)
            s.setRepeatingRequest(b.build(), previewCallback, bgHandler)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Применить текущие настройки к превью (вызывать после любого изменения Controls). */
    fun refresh() {
        val d = cameraDevice
        val s = session
        val surface = previewSurface
        if (d != null && s != null && surface != null) pushPreview(d, s, surface)
    }

    /** Экспозиция, которую намерила автоматика: (выдержка в нс, ISO). */
    fun metered(): Pair<Long, Int>? = if (aeNs > 0L && aeIso > 0) Pair(aeNs, aeIso) else null

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val ns = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            val c = controls
            if (c.mode != Mode.M) {
                aeNs = ns
                aeIso = iso
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastReport < 250L) return
            lastReport = now
            val shownNs = if (c.mode == Mode.S || c.mode == Mode.M) c.shutterNs else ns
            val shownIso = when (c.mode) {
                Mode.M -> c.iso
                Mode.S -> isoForShutter(c.shutterNs)
                else -> iso
            }
            mainHandler.post { listener.onExposure(shownNs, shownIso) }
        }
    }

    // Режим S: сохраняем яркость автомата, меняя ISO под выбранную выдержку
    private fun isoForShutter(ns: Long): Int {
        val s = setup ?: return 100
        if (aeNs <= 0L || aeIso <= 0 || ns <= 0L) return s.minIso
        return (aeIso.toDouble() * aeNs / ns).roundToInt().coerceIn(s.minIso, s.maxIso)
    }

    private fun manual(b: CaptureRequest.Builder, ns: Long, iso: Int) {
        val s = setup ?: return
        val t = ns.coerceIn(s.minNs, s.maxNs)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(s.minIso, s.maxIso))
        if (t > 33_000_000L && s.maxFrameNs > 0L) {
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, minOf(t, s.maxFrameNs))
        }
    }

    private fun applyControls(b: CaptureRequest.Builder, c: Controls, still: Boolean) {
        val s = setup ?: return
        val auto = c.mode == Mode.AUTO

        // Фокус
        if (!auto && c.manualFocus && s.minFocus > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, c.focusDiopters.coerceIn(0f, s.minFocus))
        } else if (s.continuousAf) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // Баланс белого
        if (!auto && c.wb != CameraMetadata.CONTROL_AWB_MODE_AUTO && s.awbModes.contains(c.wb)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, c.wb)
        }

        // Зум
        if (c.zoom > 1.001f) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, c.zoom)
            } else {
                s.activeRect?.let { r ->
                    val w = (r.width() / c.zoom).toInt()
                    val h = (r.height() / c.zoom).toInt()
                    b.set(
                        CaptureRequest.SCALER_CROP_REGION,
                        Rect(r.centerX() - w / 2, r.centerY() - h / 2, r.centerX() + w / 2, r.centerY() + h / 2)
                    )
                }
            }
        }

        // Экспозиция
        when (c.mode) {
            Mode.AUTO -> {}
            Mode.P -> b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.ev)
            Mode.S -> {
                if (!s.manual) return
                if (still) {
                    manual(b, c.shutterNs, isoForShutter(c.shutterNs))
                } else {
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.ev)
                }
            }
            Mode.M -> {
                if (!s.manual) return
                val cap = 333_000_000L
                if (still || c.shutterNs <= cap) {
                    manual(b, c.shutterNs, c.iso)
                } else {
                    // Превью не тормозим: берём 1/3 с и добираем яркость ISO
                    manual(b, cap, (c.iso * c.shutterNs.toDouble() / cap).roundToInt())
                }
            }
        }
    }

    fun takePhoto(deviceOrientation: Int) {
        val d = cameraDevice
        val s = session
        val r = reader
        val st = setup
        if (d == null || s == null || r == null || st == null || capturing) return
        capturing = true
        val gen = generation
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(r.surface)
            applyControls(b, controls, true)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(st, deviceOrientation))
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    sess: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    capturing = false
                    mainHandler.post { if (gen == generation) listener.onCameraError("Снимок не получился") }
                }
            }, bgHandler)
        } catch (e: Exception) {
            capturing = false
            listener.onCameraError("Не удалось сделать снимок: ${e.message}")
        }
    }

    // Формула из документации Camera2: поворот сенсора + положение телефона
    private fun jpegOrientation(st: CameraSetup, deviceOrientation: Int): Int {
        if (deviceOrientation == OrientationEventListener.ORIENTATION_UNKNOWN) return st.sensorOrientation
        var rotation = (deviceOrientation + 45) / 90 * 90
        if (st.isFront) rotation = -rotation
        return (st.sensorOrientation + rotation + 360) % 360
    }

    // Вызывается в фоновом потоке, когда JPEG готов
    private fun onImage(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (e: Exception) { null }
        if (image == null) {
            capturing = false
            return
        }
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val uri = PhotoSaver.saveJpeg(appContext, bytes)
            mainHandler.post {
                if (uri != null) listener.onPhotoSaved(uri) else listener.onCameraError("Не удалось сохранить фото")
            }
        } finally {
            image.close()
            capturing = false
        }
    }

    /** Отчёт о камерах устройства для экрана «ИНФО». */
    fun describeCapabilities(): String = buildString {
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                val mark = if (id == setup?.cameraId) " <- используется" else ""
                appendLine()
                appendLine("Камера $id$mark")
                appendLine("  ${facing(c.get(CameraCharacteristics.LENS_FACING))}, уровень ${level(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}")
                appendLine("  возможности: ${capabilities(c)}")
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { appendLine("  ISO: ${it.lower}–${it.upper}") }
                c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    appendLine("  выдержка: ${exposure(it.lower)} … ${exposure(it.upper)}")
                }
                val evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                val evStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
                if (evRange != null && evStep != null) {
                    val step = evStep.toFloat()
                    appendLine("  EV: ${num(evRange.lower * step)} … ${num(evRange.upper * step)}")
                }
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let {
                    appendLine("  фокусное, мм: " + it.joinToString { f -> num(f) })
                }
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.let {
                    appendLine("  диафрагма: f/" + it.joinToString { f -> num(f) })
                }
                c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let {
                    appendLine("  сенсор: ${num(it.width)}×${num(it.height)} мм")
                }
                val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                if (minFocus != null) {
                    appendLine(if (minFocus > 0f) "  ближайший фокус: ${num(100f / minFocus)} см" else "  фокус: фиксированный")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                        appendLine("  зум: ${num(it.lower)}×…${num(it.upper)}×")
                    }
                } else {
                    c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.let {
                        appendLine("  цифровой зум до: ${num(it)}×")
                    }
                }
                appendLine("  вспышка: " + if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) "есть" else "нет")
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let { map ->
                    map.getOutputSizes(ImageFormat.JPEG)?.let { appendLine("  JPEG макс.: " + sizeText(it)) }
                    map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.let { appendLine("  JPEG высокое разр.: " + sizeText(it)) }
                    map.getOutputSizes(ImageFormat.RAW_SENSOR)?.let { appendLine("  RAW: " + sizeText(it)) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && c.physicalCameraIds.isNotEmpty()) {
                    appendLine("  физические камеры: " + c.physicalCameraIds.sorted().joinToString(", "))
                }
            }
        } catch (e: Exception) {
            appendLine("Ошибка чтения данных: ${e.message}")
        }
    }
}
