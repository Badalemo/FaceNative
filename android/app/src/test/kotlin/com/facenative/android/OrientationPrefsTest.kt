package com.facenative.android

import android.view.Surface
import com.facenative.android.core.CallScreenOrientation
import com.facenative.android.core.CameraOrientationMode
import com.facenative.android.core.computeAutoCameraRotationDeg
import com.facenative.android.core.computePipAspectRatio
import com.facenative.android.core.resolveOutgoingRotationDeg
import com.facenative.android.core.rotateClockwiseStep
import com.facenative.android.core.surfaceRotationToDegrees
import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationPrefsTest {

    @Test
    fun mapsSurfaceRotationsToDegrees() {
        assertEquals(0, surfaceRotationToDegrees(Surface.ROTATION_0))
        assertEquals(90, surfaceRotationToDegrees(Surface.ROTATION_90))
        assertEquals(180, surfaceRotationToDegrees(Surface.ROTATION_180))
        assertEquals(270, surfaceRotationToDegrees(Surface.ROTATION_270))
    }

    @Test
    fun computesAutoCameraRotationForGalaxyTabS10Fe() {
        // Front camera sensor=270: landscape ROTATION_90 -> 0 deg upright
        assertEquals(0, computeAutoCameraRotationDeg(270, true, 90))
        assertEquals(180, computeAutoCameraRotationDeg(270, true, 270))
        assertEquals(270, computeAutoCameraRotationDeg(270, true, 0))
        assertEquals(90, computeAutoCameraRotationDeg(270, true, 180))

        // Back camera sensor=90: landscape ROTATION_90 -> 0 deg upright
        assertEquals(0, computeAutoCameraRotationDeg(90, false, 90))
        assertEquals(90, computeAutoCameraRotationDeg(90, false, 0))
        assertEquals(180, computeAutoCameraRotationDeg(90, false, 270))
        assertEquals(270, computeAutoCameraRotationDeg(90, false, 180))
    }

    @Test
    fun resolvesAutoVsManualOverrideAndStepsClockwise() {
        assertEquals(
            0,
            resolveOutgoingRotationDeg(CameraOrientationMode.AUTO, 270, true, 90)
        )
        assertEquals(
            90,
            resolveOutgoingRotationDeg(CameraOrientationMode.DEG_90, 270, true, 90)
        )
        assertEquals(
            270,
            resolveOutgoingRotationDeg(CameraOrientationMode.DEG_270, 90, false, 90)
        )

        assertEquals(CameraOrientationMode.DEG_90, rotateClockwiseStep(0))
        assertEquals(CameraOrientationMode.DEG_180, rotateClockwiseStep(90))
        assertEquals(CameraOrientationMode.DEG_270, rotateClockwiseStep(180))
        assertEquals(CameraOrientationMode.DEG_0, rotateClockwiseStep(270))
    }

    @Test
    fun parsesStorageKeysWithSafeDefaults() {
        assertEquals(CallScreenOrientation.AUTO, CallScreenOrientation.fromKey(null))
        assertEquals(CallScreenOrientation.AUTO, CallScreenOrientation.fromKey("invalid"))
        CallScreenOrientation.entries.forEach {
            assertEquals(it, CallScreenOrientation.fromKey(it.storageKey))
        }

        assertEquals(CameraOrientationMode.AUTO, CameraOrientationMode.fromKey(null))
        assertEquals(CameraOrientationMode.AUTO, CameraOrientationMode.fromKey("invalid"))
        CameraOrientationMode.entries.forEach {
            assertEquals(it, CameraOrientationMode.fromKey(it.storageKey))
        }
    }

    @Test
    fun computesPipAspectRatioWithRotationSwapAndClamping() {
        assertEquals(16 to 9, computePipAspectRatio(0, 0, 0, fallbackLandscape = true))
        assertEquals(9 to 16, computePipAspectRatio(0, 0, 0, fallbackLandscape = false))
        assertEquals(178 to 100, computePipAspectRatio(1280, 720, 0, fallbackLandscape = false))
        assertEquals(100 to 178, computePipAspectRatio(1280, 720, 90, fallbackLandscape = true))
        assertEquals(239 to 100, computePipAspectRatio(4000, 100, 0, fallbackLandscape = true))
        assertEquals(100 to 239, computePipAspectRatio(100, 4000, 0, fallbackLandscape = false))
    }
}
