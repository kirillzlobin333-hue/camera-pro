package com.example.camerapro

import android.hardware.camera2.CameraMetadata
import java.util.Locale

enum class Mode { AUTO, P, S, M }

/** Текущие настройки пользователя: одна общая копия на всё приложение. */
class Controls {
    var mode = Mode.AUTO
    var shutterNs = 16_666_667L
    var iso = 400
    var ev = 0
    var wb = CameraMetadata.CONTROL_AWB_MODE_AUTO
    var manualFocus = false
    var focusDiopters = 0f
    var zoom = 1f
}

private val SLOW = listOf(16.0, 13.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.2, 2.5, 2.0, 1.6, 1.3, 1.0, 0.8, 0.6, 0.5, 0.4)
private val FAST = listOf(
    3, 4, 5, 6, 8, 10, 13, 15, 20, 25, 30, 40, 50, 60, 80, 100, 125, 160, 200, 250, 320, 400,
    500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000
)

/** Выдержки в секундах, от самой длинной к самой короткой (шаг 1/3 стопа). */
val SHUTTERS: List<Double> = SLOW + FAST.map { 1.0 / it }

val ISOS = listOf(
    50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
    1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 25600
)

fun shutterLabel(t: Double): String = when {
    t >= 0.95 && t == Math.floor(t) -> "${t.toInt()}\""
    t >= 0.35 -> String.format(Locale.US, "%.1f\"", t)
    else -> "1/" + Math.round(1.0 / t)
}

fun wbName(mode: Int): String = when (mode) {
    CameraMetadata.CONTROL_AWB_MODE_AUTO -> "Авто"
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "Солнце"
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Облачно"
    CameraMetadata.CONTROL_AWB_MODE_SHADE -> "Тень"
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "Лампа"
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "Люминесц."
    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "Тёпл. люм."
    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "Сумерки"
    else -> "Режим $mode"
}
