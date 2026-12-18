package com.drivemount.app.ui.player

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** নোটিফিকেশন/লক-স্ক্রিন কার্ডের ব্যাকগ্রাউন্ড ছবি তৈরি */
internal object NotificationArt {
    private const val MAX_SIDE = 800

    /** ভিডিওর ১০% জায়গার একটি frame */
    suspend fun videoFrame(url: String): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(url, HashMap())
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                r.getFrameAtTime(ms * 100L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                runCatching { r.release() }
            }
        }.getOrNull()
    }

    suspend fun jpeg(src: Bitmap): ByteArray = withContext(Dispatchers.Default) {
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(src.width, src.height))
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
        } else src
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }
}
