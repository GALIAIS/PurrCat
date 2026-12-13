package com.galiais.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Read bounds first so a small compressed image cannot allocate its full camera resolution. */
internal fun decodePreviewBitmap(bytes: ByteArray, maxDimension: Int = 2048): Bitmap? =
    decodeBounded(maxDimension) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }

internal fun decodePreviewFile(file: java.io.File, maxDimension: Int): Bitmap? =
    decodeBounded(maxDimension) { BitmapFactory.decodeFile(file.absolutePath, it) }

internal fun decodePreviewDescriptor(fd: java.io.FileDescriptor, maxDimension: Int): Bitmap? =
    decodeBounded(maxDimension) { BitmapFactory.decodeFileDescriptor(fd, null, it) }

private inline fun decodeBounded(maxDimension: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = previewSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
    return decode(BitmapFactory.Options().apply { inSampleSize = sample })
}

internal fun previewSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    val limit = maxDimension.coerceAtLeast(1)
    val edge = maxOf(width, height).toLong()
    var sample = 1
    while (sample < (1 shl 30) && edge > limit.toLong() * sample) sample *= 2
    // Keep full resolution for normal screenshots and cap large originals at 8 MP.
    while (sample < (1 shl 30) &&
        ((width.toLong() + sample - 1) / sample) * ((height.toLong() + sample - 1) / sample) > 8L * 1024 * 1024
    ) sample *= 2
    return sample
}
