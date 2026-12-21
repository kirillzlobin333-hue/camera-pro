package com.example.camerapro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** Выбранная камера и размеры буферов. */
class CameraSetup(
    val cameraId: String,
    val isFront: Boolean,
    val sensorOrientation: Int,
    val continuousAf: Boolean,
    val previewSize: Size,
    val jpegSize: Size
)

private fun Size.area(): Long = width.toLong() * height.toLong()

/**
 * Вся работа с Camera2: выбор камеры, превью и съёмка JPEG.
 * Публичные методы вызываются из главного потока.
 */
class CameraController(
    context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onCameraStarted()
        fun onPhotoSaved(uri: Uri)
        fun onCameraError(message: String)
    }

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    /** Выбранная камера. Заполняется в prepare(). */
    var setup: CameraSetup? = null
        private set

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var imageReader: ImageReader? = null

    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null

    // generation меняется при каждом открытии/закрытии, чтобы «устаревшие» колбэки камеры ничего не ломали
    @Volatile private var generation = 0
    @Volatile private var isStarted = false
    @Volatile private var isCapturing = false

    // ---------- Выбор камеры и размеров (разрешение на камеру для этого не нужно) ----------

    fun prepare(): CameraSetup? {
        return try {
            val id = findBackCameraId() ?: return null
            val chars = cameraManager.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val jpegSize = chooseJpegSize(map) ?: return null
            val previewSize = choosePreviewSize(map, jpegSize)
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            val result = CameraSetup(
                cameraId = id,
                isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                continuousAf = afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true,
                previewSize = previewSize,
                jpegSize = jpegSize
            )
            setup = result
            result
        } catch (e: CameraAccessException) {
            null
        }
    }

    private fun findBackCameraId(): String? {
        var fallback: String? = null
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (!isColorCamera(chars)) continue
            if (fallback == null) fallback = id
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK) return id
        }
        return fallback
    }

    // Отсеиваем служебные камеры (глубина и т.п.)
    private fun isColorCamera(chars: CameraCharacteristics): Boolean {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return true
        return caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
    }

    private fun chooseJpegSize(map: StreamConfigurationMap): Size? {
        val sizes = map.getOutputSizes(ImageFormat.JPEG) ?: return null
        val ratio = 4f / 3f
        val fourByThree = sizes.filter { abs(it.width.toFloat() / it.height - ratio) < 0.02f }
        return fourByThree.ifEmpty { sizes.toList() }.maxByOrNull { it.area() }
    }

    private fun choosePreviewSize(map: StreamConfigurationMap, jpegSize: Size): Size {
        val sizes = map.getOutputSizes(SurfaceHolder::class.java)
            ?: map.getOutputSizes(SurfaceTexture::class.java)
            ?: return Size(1280, 720)
        val ratio = jpegSize.width.toFloat() / jpegSize.height
        // Превью не больше 1920x1080: такая связка с максимальным JPEG гарантирована для всех камер
        val fitting = sizes.filter { it.width <= 1920 && it.height <= 1080 }
        val sameRatio = fitting.filter { abs(it.width.toFloat() / it.height - ratio) < 0.02f }
        return sameRatio.ifEmpty { fitting }.maxByOrNull { it.area() }
            ?: sizes.minByOrNull { it.area() }
            ?: Size(1280, 720)
    }

    // ---------- Открытие и закрытие камеры ----------

    @SuppressLint("MissingPermission")
    fun openCamera(previewSurface: Surface) {
        val current = setup
        if (current == null) {
            listener.onCameraError("Камера не найдена")
            return
        }
        if (isStarted) return
        isStarted = true
        val gen = ++generation
        startBackgroundThread()
        val handler = backgroundHandler
        try {
            val reader = ImageReader.newInstance(
                current.jpegSize.width, current.jpegSize.height, ImageFormat.JPEG, 2
            )
            reader.setOnImageAvailableListener({ r -> handleImage(r) }, handler)
            imageReader = reader
            cameraManager.openCamera(current.cameraId, deviceCallback(gen, previewSurface), handler)
        } catch (e: Exception) {
            fail(gen, "Не удалось открыть камеру: ${e.message}")
        }
    }

    fun closeCamera() {
        val (session, device) = synchronized(lock) {
            generation++
            isStarted = false
            isCapturing = false
            val pair = Pair(captureSession, cameraDevice)
            captureSession = null
            cameraDevice = null
            pair
        }
        try {
            session?.close()
        } catch (e: Exception) {
            // сессия уже закрыта
        }
        try {
            device?.close()
        } catch (e: Exception) {
            // камера уже закрыта
        }
        // Сначала останавливаем поток (дописываются начатые снимки), потом закрываем ImageReader
        stopBackgroundThread()
        imageReader?.close()
        imageReader = null
    }

    private fun deviceCallback(gen: Int, previewSurface: Surface): CameraDevice.StateCallback =
        object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                synchronized(lock) {
                    if (gen != generation) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                }
                startSession(device, previewSurface, gen)
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                fail(gen, "Камера отключена")
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                fail(gen, "Ошибка камеры, код $error")
            }
        }

    @Suppress("DEPRECATION")
    private fun startSession(device: CameraDevice, previewSurface: Surface, gen: Int) {
        val reader = imageReader
        if (reader == null || !previewSurface.isValid) {
            fail(gen, "Поверхность превью недоступна")
            return
        }
        try {
            device.createCaptureSession(
                listOf(previewSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(lock) {
                            if (gen != generation) {
                                session.close()
                                return
                            }
                            captureSession = session
                        }
                        startPreview(device, session, previewSurface, gen)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        fail(gen, "Не удалось настроить камеру")
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            fail(gen, "Не удалось создать сессию камеры: ${e.message}")
        }
    }

    private fun startPreview(
        device: CameraDevice,
        session: CameraCaptureSession,
        previewSurface: Surface,
        gen: Int
    ) {
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(previewSurface)
            if (setup?.continuousAf == true) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
            mainHandler.post {
                if (gen == generation) listener.onCameraStarted()
            }
        } catch (e: Exception) {
            fail(gen, "Не удалось запустить превью: ${e.message}")
        }
    }

    // Ошибку всегда показываем из главного потока и закрываем камеру
    private fun fail(gen: Int, message: String) {
        mainHandler.post {
            if (gen == generation) {
                closeCamera()
                listener.onCameraError(message)
            }
        }
    }

    private fun startBackgroundThread() {
        val thread = HandlerThread("CameraBackground")
        thread.start()
        backgroundThread = thread
        backgroundHandler = Handler(thread.looper)
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread ?: return
        thread.quitSafely()
        try {
            thread.join()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        backgroundThread = null
        backgroundHandler = null
    }

    // ---------- Съёмка ----------

    fun takePhoto(deviceOrientation: Int) {
        val device = cameraDevice
        val session = captureSession
        val reader = imageReader
        val current = setup
        if (device == null || session == null || reader == null || current == null) return
        if (isCapturing) return
        isCapturing = true
        val gen = generation
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            if (current.continuousAf) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(current, deviceOrientation))
            builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    isCapturing = false
                    mainHandler.post {
                        if (gen == generation) listener.onCameraError("Снимок не получился")
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            isCapturing = false
            listener.onCameraError("Не удалось сделать снимок: ${e.message}")
        }
    }

    // Формула из документации Camera2: учитываем поворот сенсора и положение устройства
    private fun jpegOrientation(s: CameraSetup, deviceOrientation: Int): Int {
        if (deviceOrientation == OrientationEventListener.ORIENTATION_UNKNOWN) return s.sensorOrientation
        var rotation = (deviceOrientation + 45) / 90 * 90
        if (s.isFront) rotation = -rotation
        return (s.sensorOrientation + rotation + 360) % 360
    }

    // Вызывается в фоновом потоке, когда JPEG готов
    private fun handleImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            isCapturing = false
            return
        }
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val uri = PhotoSaver.saveJpeg(appContext, bytes)
            mainHandler.post {
                if (uri != null) {
                    listener.onPhotoSaved(uri)
                } else {
                    listener.onCameraError("Не удалось сохранить фото")
                }
            }
        } finally {
            image.close()
            isCapturing = false
        }
    }

    // ---------- Сведения о камерах для экрана «ИНФО» ----------

    fun describeCapabilities(): String = buildString {
        try {
            for (id in cameraManager.cameraIdList) {
                val c = cameraManager.getCameraCharacteristics(id)
                val used = if (id == setup?.cameraId) "  ← используется" else ""
                appendLine("Камера $id$used")
                appendLine("  сторона: " + facingName(c.get(CameraCharacteristics.LENS_FACING)))
                appendLine("  уровень Camera2: " + levelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)))
                appendLine("  возможности: " + capabilitiesLine(c))

                val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                if (iso != null) appendLine("  ISO: ${iso.lower}–${iso.upper}")

                val exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                if (exposure != null) {
                    appendLine("  выдержка: ${formatExposure(exposure.lower)} … ${formatExposure(exposure.upper)}")
                }

                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                if (focal != null) appendLine("  фокусное, мм: " + focal.joinToString { fmt(it) })

                val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                if (aperture != null) appendLine("  диафрагма: f/" + aperture.joinToString { fmt(it) })

                val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                if (minFocus != null) {
                    if (minFocus == 0f) {
                        appendLine("  фокус: фиксированный")
                    } else {
                        appendLine("  ближайший фокус: ${fmt(100f / minFocus)} см")
                    }
                }

                val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (sensor != null) appendLine("  сенсор: ${fmt(sensor.width)}×${fmt(sensor.height)} мм")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    if (zoom != null) appendLine("  зум: ${fmt(zoom.lower)}×…${fmt(zoom.upper)}×")
                } else {
                    val zoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    if (zoom != null) appendLine("  цифровой зум до: ${fmt(zoom)}×")
                }

                val map = c.get(Came
