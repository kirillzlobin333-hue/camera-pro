package com.example.camerapro

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val AMBER = 0xFFFFB300.toInt()
private const val FOCUS_STEPS = 50

/** Один параметр в меню: название, режимы, где он доступен, и как читать/менять значение. */
private class Param(
    val name: String,
    val modes: Set<Mode>,
    val count: Int,
    val index: () -> Int,
    val set: (Int) -> Unit,
    val label: (Int) -> String
)

private fun focusLabel(i: Int, minFocus: Float): String {
    if (i == 0) return "AF"
    val d = (i - 1).toFloat() / (FOCUS_STEPS - 1) * minFocus
    if (d < 0.1f) return "∞"
    val cm = 100f / d
    return if (cm >= 100f) String.format(Locale.US, "%.1f м", cm / 100f) else String.format(Locale.US, "%.0f см", cm)
}

class MainActivity : AppCompatActivity(), CameraController.Listener {

    private lateinit var viewFinder: AutoFitSurfaceView
    private lateinit var statusText: TextView
    private lateinit var valueLine: TextView
    private lateinit var sliderRow: View
    private lateinit var sliderLabel: TextView
    private lateinit var slider: SeekBar
    private lateinit var camera: CameraController
    private lateinit var orientationListener: OrientationEventListener

    private val controls = Controls()
    private var setup: CameraSetup? = null
    private var params: List<Param> = emptyList()
    private val paramViews = ArrayList<TextView>()
    private val modeViews = ArrayList<TextView>()
    private var selected = -1
    private var surfaceReady = false
    private var resumed = false
    private var deviceOrientation = OrientationEventListener.ORIENTATION_UNKNOWN

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasCameraPermission()) {
            startCameraIfPossible()
        } else {
            showStatus("Нет разрешения на камеру. Включи его в настройках приложения.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        statusText = findViewById(R.id.statusText)
        valueLine = findViewById(R.id.valueLine)
        sliderRow = findViewById(R.id.sliderRow)
        sliderLabel = findViewById(R.id.sliderLabel)
        slider = findViewById(R.id.slider)
        camera = CameraController(this, controls, this)

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                deviceOrientation = orientation
            }
        }

        findViewById<View>(R.id.shutterButton).setOnClickListener {
            showStatus("Снимаю…")
            camera.takePhoto(deviceOrientation)
        }
        findViewById<View>(R.id.infoButton).setOnClickListener { showInfo() }

        setup = camera.prepare()
        val s = setup
        if (s == null) {
            showStatus("Камера не найдена на этом устройстве")
        } else {
            viewFinder.setAspectRatio(s.previewSize.width, s.previewSize.height)
            buildControls(s)
        }

        viewFinder.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                viewFinder.post { startCameraIfPossible() }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                camera.closeCamera()
            }
        })

        val missing = requiredPermissions().filter { !isGranted(it) }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        startCameraIfPossible()
    }

    override fun onPause() {
        resumed = false
        orientationListener.disable()
        camera.closeCamera()
        super.onPause()
    }

    private fun startCameraIfPossible() {
        if (!resumed || !surfaceReady || setup == null || !hasCameraPermission()) return
        val surface = viewFinder.holder.surface
        if (surface != null && surface.isValid) camera.openCamera(surface)
    }

    // ---------- Колбэки камеры ----------

    override fun onCameraStarted() {
        val s = setup ?: return
        showStatus(
            "Камера ${s.cameraId}  •  фото ${s.jpegSize.width}×${s.jpegSize.height}" +
                "  •  превью ${s.previewSize.width}×${s.previewSize.height}"
        )
    }

    override fun onPhotoSaved(uri: Uri) {
        showStatus("Фото сохранено: Pictures/CameraPro")
    }

    override fun onCameraError(message: String) {
        showStatus(message)
    }

    override fun onExposure(ns: Long, iso: Int) {
        valueLine.text = "${controls.mode.name}   ${shutterLabel(ns / 1e9)}   ISO $iso"
    }

    private fun showStatus(text: String) {
        statusText.text = text
    }

    // ---------- Меню ----------

    private fun buildControls(s: CameraSetup) {
        val shutters = if (s.manual) SHUTTERS.filter { it * 1e9 >= s.minNs && it * 1e9 <= s.maxNs } else emptyList()
        val isos = if (s.manual) ISOS.filter { it >= s.minIso && it <= s.maxIso } else emptyList()
        val wbModes = s.awbModes
        val evCount = s.evMax - s.evMin + 1
        val zoomCount = ((s.maxZoom - 1f) * 10f).roundToInt() + 1
        val all = Mode.values().toSet()

        params = listOf(
            Param("ВЫДЕРЖКА", if (shutters.isEmpty()) emptySet() else setOf(Mode.S, Mode.M), shutters.size,
                { shutters.indices.minByOrNull { i -> abs(shutters[i] * 1e9 - controls.shutterNs) } ?: 0 },
                { i -> controls.shutterNs = (shutters[i] * 1e9).toLong() },
                { i -> shutterLabel(shutters[i]) }),
            Param("ISO", if (isos.isEmpty()) emptySet() else setOf(Mode.M), isos.size,
                { isos.indices.minByOrNull { i -> abs(isos[i] - controls.iso) } ?: 0 },
                { i -> controls.iso = isos[i] },
                { i -> isos[i].toString() }),
            Param("ЭКСПО", if (evCount > 1) setOf(Mode.P, Mode.S) else emptySet(), evCount,
                { controls.ev - s.evMin },
                { i -> controls.ev = i + s.evMin },
                { i -> String.format(Locale.US, "%+.1f EV", (i + s.evMin) * s.evStep) }),
            Param("БАЛАНС", if (wbModes.size > 1) setOf(Mode.P, Mode.S, Mode.M) else emptySet(), wbModes.size,
                { wbModes.indexOf(controls.wb).coerceAtLeast(0) },
                { i -> controls.wb = wbModes[i] },
                { i -> wbName(wbModes[i]) }),
            Param("ФОКУС", if (s.minFocus > 0f) setOf(Mode.P, Mode.S, Mode.M) else emptySet(), FOCUS_STEPS + 1,
                {
                    if (controls.manualFocus) {
                        1 + (controls.focusDiopters / s.minFocus * (FOCUS_STEPS - 1)).roundToInt()
                    } else {
                        0
                    }
                },
                { i ->
                    controls.manualFocus = i > 0
                    if (i > 0) controls.focusDiopters = (i - 1).toFloat() / (FOCUS_STEPS - 1) * s.minFocus
                },
                { i -> focusLabel(i, s.minFocus) }),
            Param("ЗУМ", if (zoomCount > 1) all else emptySet(), zoomCount,
                { ((controls.zoom - 1f) * 10f).roundToInt() },
                { i -> controls.zoom = 1f + i / 10f },
                { i -> String.format(Locale.US, "%.1f×", 1f + i / 10f) })
        )

        // Стартовые значения для ручных режимов: 1/60 с и ISO 400
        controls.shutterNs = 16_666_667L
        controls.iso = 400

        val paramRow = findViewById<LinearLayout>(R.id.paramRow)
        params.forEachIndexed { i, p ->
            val v = chip(p.name, 11f)
            v.setOnClickListener { onParamClick(i) }
            paramRow.addView(v)
            paramViews.add(v)
        }
        val modeRow = findViewById<LinearLayout>(R.id.modeRow)
        Mode.values().forEach { m ->
            val v = chip(m.name, 15f)
            v.setOnClickListener { setMode(m) }
            modeRow.addView(v)
            modeViews.add(v)
        }

        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || selected < 0) return
                params[selected].set(progress)
                camera.refresh()
                refreshUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        refreshUi()
    }

    private fun chip(label: String, size: Float): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(0, 14, 0, 14)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun highlight(v: TextView, on: Boolean) {
        v.setBackgroundColor(if (on) AMBER else Color.TRANSPARENT)
        v.setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun onParamClick(i: Int) {
        val p = params[i]
        if (controls.mode !in p.modes || p.count < 2) {
            Toast.makeText(this, "${p.name}: недоступно в режиме ${controls.mode.name}", Toast.LENGTH_SHORT).show()
            return
        }
        selected = if (selected == i) -1 else i
        showSlider()
        refreshUi()
    }

    private fun showSlider() {
        if (selected < 0) {
            sliderRow.visibility = View.GONE
            return
        }
        val p = params[selected]
        slider.max = p.count - 1
        slider.progress = p.index()
        sliderRow.visibility = View.VISIBLE
    }

    private fun setMode(m: Mode) {
        val old = controls.mode
        if (m == old) return
        if ((m == Mode.S || m == Mode.M) && setup?.manual != true) {
            Toast.makeText(this, "Эта камера не поддерживает ручную выдержку", Toast.LENGTH_SHORT).show()
            return
        }
        // При переходе к ручным режимам стартуем с того, что намерила автоматика
        if ((m == Mode.S || m == Mode.M) && (old == Mode.AUTO || old == Mode.P)) {
            camera.metered()?.let { (ns, iso) ->
                controls.shutterNs = ns
                controls.iso = iso
            }
        }
        controls.mode = m
        if (selected >= 0 && m !in params[selected].modes) selected = -1
        showSlider()
        camera.refresh()
        refreshUi()
    }

    private fun refreshUi() {
        params.forEachIndexed { i, p ->
            val v = paramViews[i]
            val active = controls.mode in p.modes && p.count > 1
            v.text = p.name + "\n" + (if (p.count > 0) p.label(p.index()) else "—")
            v.alpha = if (active) 1f else 0.35f
            highlight(v, active && i == selected)
        }
        val manual = setup?.manual == true
        modeViews.forEachIndexed { i, v ->
            val m = Mode.values()[i]
            v.alpha = if ((m == Mode.S || m == Mode.M) && !manual) 0.35f else 1f
            highlight(v, m == controls.mode)
        }
        if (selected >= 0) {
            val p = params[selected]
            sliderLabel.text = p.label(p.index())
        }
    }

    // ---------- Экран «ИНФО» и разрешения ----------

    private fun showInfo() {
        val info = camera.describeCapabilities()
        val textView = TextView(this).apply {
            text = info
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 24)
        }
        val scroll = ScrollView(this)
        scroll.addView(textView)
        MaterialAlertDialogBuilder(this)
            .setTitle("Возможности камер")
            .setView(scroll)
            .setPositiveButton("Копировать") { _, _ -> copyToClipboard(info) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("CameraPro", text))
        Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    private fun requiredPermissions(): List<String> {
        val permissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        // На Android 9 и ниже для сохранения фото нужен доступ к памяти
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return permissions
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean = isGranted(Manifest.permission.CAMERA)
}
