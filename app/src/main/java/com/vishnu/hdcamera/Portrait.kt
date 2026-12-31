package com.vishnu.hdcamera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.android.gms.tasks.Tasks

/** Background blur for phones without a built-in bokeh mode. Call off the main thread. */
object Portrait {
    fun apply(src: Bitmap, strength: Int): Bitmap {
        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
        try {
            val small = scale(src, 1024)
            val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)))
            val mw = mask.width
            val mh = mask.height
            val buf = mask.buffer
            buf.rewind()
            val conf = FloatArray(mw * mh) { buf.float }

            // Blur = shrink, then smooth enlarge
            var blurred = src
            val target = maxOf(src.width, src.height) / strength
            while (maxOf(blurred.width, blurred.height) / 2 > target) {
                blurred = scale(blurred, maxOf(blurred.width, blurred.height) / 2)
            }
            blurred = scale(blurred, target)

            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Canvas(out).drawBitmap(
                blurred, null,
                android.graphics.Rect(0, 0, src.width, src.height),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )

            val w = src.width
            val sharp = IntArray(w)
            val soft = IntArray(w)
            for (y in 0 until src.height) {
                src.getPixels(sharp, 0, w, 0, y, w, 1)
                out.getPixels(soft, 0, w, 0, y, w, 1)
                val my = y * mh / src.height
                for (x in 0 until w) {
                    val a = conf[my * mw + x * mw / w].coerceIn(0f, 1f)
                    val s = sharp[x]
                    val b = soft[x]
                    val r = (((s shr 16) and 255) * a + ((b shr 16) and 255) * (1 - a)).toInt()
                    val g = (((s shr 8) and 255) * a + ((b shr 8) and 255) * (1 - a)).toInt()
                    val bl = ((s and 255) * a + (b and 255) * (1 - a)).toInt()
                    soft[x] = (255 shl 24) or (r shl 16) or (g shl 8) or bl
                }
                out.setPixels(soft, 0, w, 0, y, w, 1)
            }
            return out
        } finally {
            segmenter.close()
        }
    }

    fun scale(b: Bitmap, longSide: Int): Bitmap {
        val f = longSide.toFloat() / maxOf(b.width, b.height)
        if (f >= 1f) return b
        return Bitmap.createScaledBitmap(
            b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true
        )
    }
}
