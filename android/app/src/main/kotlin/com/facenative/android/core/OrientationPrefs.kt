package com.facenative.android.core

import android.content.Context
import android.view.Surface
import kotlin.math.roundToInt

enum class CallScreenOrientation(val storageKey: String, val label: String) {
    AUTO("auto", "Auto"),
    LANDSCAPE("landscape", "Landscape"),
    PORTRAIT("portrait", "Portrait");

    companion object {
        fun fromKey(key: String?): CallScreenOrientation =
            entries.firstOrNull { it.storageKey == key } ?: AUTO
    }
}

enum class CameraOrientationMode(
    val storageKey: String,
    val label: String,
    val fixedDegrees: Int?
) {
    AUTO("auto", "Auto", null),
    DEG_0("0", "0°", 0),
    DEG_90("90", "90°", 90),
    DEG_180("180", "180°", 180),
    DEG_270("270", "270°", 270);

    companion object {
        fun fromKey(key: String?): CameraOrientationMode =
            entries.firstOrNull { it.storageKey == key } ?: AUTO

        fun fromDegrees(deg: Int): CameraOrientationMode {
            val norm = ((deg % 360) + 360) % 360
            return when (((norm + 45) / 90) % 4) {
                0 -> DEG_0
                1 -> DEG_90
                2 -> DEG_180
                else -> DEG_270
            }
        }
    }
}

data class OrientationSettings(
    val screen: CallScreenOrientation = CallScreenOrientation.AUTO,
    val camera: CameraOrientationMode = CameraOrientationMode.AUTO
)

internal fun surfaceRotationToDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
    Surface.ROTATION_90 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_270 -> 270
    else -> 0
}

internal fun computeAutoCameraRotationDeg(
    sensorOrientation: Int,
    isFrontCamera: Boolean,
    displayRotationDeg: Int
): Int {
    val raw = if (isFrontCamera) {
        sensorOrientation + displayRotationDeg
    } else {
        sensorOrientation - displayRotationDeg
    }
    return ((raw % 360) + 360) % 360
}

internal fun resolveOutgoingRotationDeg(
    mode: CameraOrientationMode,
    sensorOrientation: Int,
    isFrontCamera: Boolean,
    displayRotationDeg: Int
): Int = mode.fixedDegrees
    ?: computeAutoCameraRotationDeg(sensorOrientation, isFrontCamera, displayRotationDeg)

internal fun rotateClockwiseStep(currentEffectiveDeg: Int): CameraOrientationMode =
    CameraOrientationMode.fromDegrees(currentEffectiveDeg + 90)

internal fun computePipAspectRatio(
    videoW: Int,
    videoH: Int,
    rotationDeg: Int,
    fallbackLandscape: Boolean
): Pair<Int, Int> {
    if (videoW <= 0 || videoH <= 0) {
        return if (fallbackLandscape) 16 to 9 else 9 to 16
    }
    val normRot = ((rotationDeg % 360) + 360) % 360
    val swapped = normRot == 90 || normRot == 270
    val effW = (if (swapped) videoH else videoW).toFloat()
    val effH = (if (swapped) videoW else videoH).toFloat()
    val minRatio = 100f / 239f
    val maxRatio = 239f / 100f
    val clamped = (effW / effH).coerceIn(minRatio, maxRatio)
    return if (clamped >= 1f) {
        (clamped * 100f).roundToInt() to 100
    } else {
        100 to (100f / clamped).roundToInt()
    }
}

class OrientationPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): OrientationSettings = OrientationSettings(
        screen = CallScreenOrientation.fromKey(prefs.getString(KEY_SCREEN, null)),
        camera = CameraOrientationMode.fromKey(prefs.getString(KEY_CAMERA, null))
    )

    fun save(settings: OrientationSettings) {
        prefs.edit()
            .putString(KEY_SCREEN, settings.screen.storageKey)
            .putString(KEY_CAMERA, settings.camera.storageKey)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "facenative_prefs"
        private const val KEY_SCREEN = "call_screen_orientation"
        private const val KEY_CAMERA = "camera_orientation_mode"
    }
}
