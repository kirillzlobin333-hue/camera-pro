package com.example.camerapro

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class MainActivity : AppCompatActivity(), CameraController.Listener {

    private lateinit var viewFinder: AutoFitSurfaceView
    private lateinit var statusText: TextView
    private lateinit var camera: CameraController
    private lateinit var orientationListener: OrientationEventListener

    private var setup: CameraSetup? = null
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
        camera = CameraController(this, this)

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                deviceOrientation = orientation
            }
        }

        findViewById<View>(R.id.shutterButton).setOnClickListener { camera.takePhoto(deviceOrientation) }
        findViewById<View>(R.id.infoButton).setOnClickListener { showInfo() }

        setup = camera.prepare()
        val s = setup
        if (s == null) {
            showStatus("Камера не найдена на этом устройстве")
        } else {
            viewFinder.setAspectRatio(s.previewSize.width, s.previewSize.height)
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

    private fun showStatus(text: String) {
        statusText.text = text
    }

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
