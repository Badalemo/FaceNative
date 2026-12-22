package com.facenative.android.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.Surface
import com.facenative.android.media.RemoteVideoLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Saves the video frame now on [surface] to Pictures/FaceNative. This stays on this device: it is
 * not Apple's Live Photo exchange, and the other person is not told.
 */
internal suspend fun saveCallPhoto(context: Context, surface: Surface, layout: RemoteVideoLayout): Boolean {
    if (!surface.isValid || layout.width <= 0 || layout.height <= 0) return false
    val frame = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
    val copied = suspendCancellableCoroutine { done ->
        try {
            PixelCopy.request(surface, frame, { done.resume(it == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) { // the surface went away in between
            done.resume(false)
        }
    }
    if (!copied) return false
    return withContext(Dispatchers.IO) {
        val turn = Matrix().apply { postRotate(layout.rotationDeg.toFloat()) }
        val upright = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, turn, true)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "FaceNative_$stamp.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FaceNative")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            ?: return@withContext false
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { upright.compress(Bitmap.CompressFormat.JPEG, 95, it) } == true &&
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) > 0
        }.getOrDefault(false)
        if (!written) runCatching { resolver.delete(uri, null, null) }
        written
    }
}
