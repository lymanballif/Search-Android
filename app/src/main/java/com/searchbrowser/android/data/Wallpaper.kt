// The platform ExifInterface's known bugs are in releases below this app's minSdk (26).
@file:Suppress("ExifInterface")

package com.searchbrowser.android.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Local wallpaper behind New Tab matching Wallpaper.swift.
 */
object Wallpaper {
    var image by mutableStateOf<Bitmap?>(null)
        private set

    private val file: File get() = Store.file("wallpaper.jpg")

    fun init() {
        val f = file
        if (!f.exists()) return
        Store.ioScope.launch {
            val bmp = BitmapFactory.decodeFile(f.absolutePath)
            withContext(Dispatchers.Main) { image = bmp }
        }
    }

    fun setFromUri(context: Context, uri: Uri) {
        Store.ioScope.launch {
            val dm = context.resources.displayMetrics
            val longest = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1440)
            val scaled = runCatching { decodeScaled(context, uri, longest) }.getOrNull() ?: return@launch
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            Store.writeAtomic(file, baos.toByteArray())
            withContext(Dispatchers.Main) { image = scaled }
        }
    }

    /**
     * Decodes the picked image no larger than [longest] pixels on its long side and upright,
     * without ever holding the full-size photo in memory.
     */
    private fun decodeScaled(context: Context, uri: Uri, longest: Int): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= longest) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val sampled = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val ratio = minOf(1f, longest.toFloat() / maxOf(sampled.width, sampled.height))
        val matrix = Matrix().apply {
            if (ratio < 1f) postScale(ratio, ratio)
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
            }
        }
        if (matrix.isIdentity) return sampled
        val out = Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, true)
        if (out !== sampled) sampled.recycle()
        return out
    }

    fun remove() {
        image = null
        Store.ioScope.launch { file.delete() }
    }
}
