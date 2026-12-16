package com.glasswing.browser2

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.View
import java.io.ByteArrayOutputStream

/**
 * On-demand screenshot of the current screen/window.
 * Uses PixelCopy on API 26+ against the decor view; falls back to a view draw.
 */
object ScreenCapture {
    fun capture(activity: Activity): String {
        val root: View = activity.window.decorView
        val w = root.width.takeIf { it > 0 } ?: 1080
        val h = root.height.takeIf { it > 0 } ?: 1920
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val latch = java.util.concurrent.CountDownLatch(1)
            try {
                PixelCopy.request(activity.window, bmp, { res ->
                    latch.countDown()
                }, Handler(Looper.getMainLooper()))
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) {
                fallback(root, bmp)
            }
        } else {
            fallback(root, bmp)
        }
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        bmp.recycle()
        return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    private fun fallback(root: View, bmp: Bitmap) {
        val c = Canvas(bmp)
        root.draw(c)
    }
}
