package com.glasswing.browser2

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.WindowManager
import java.io.ByteArrayOutputStream

/**
 * Screen mirror, v1.4.
 *
 * Fixes vs v1.3:
 *  - validates resultCode == RESULT_OK and data != null BEFORE anything else
 *  - startForeground(..., TYPE_MEDIA_PROJECTION) BEFORE getMediaProjection (Android 14+ rule)
 *  - registerCallback() BEFORE createVirtualDisplay (Android 14+ throws otherwise)
 *  - consent token used exactly once; null intent on sticky restart -> stop, never reuse
 *  - catches SecurityException and reports instead of crashing the app
 *
 * Output: JPEG frames (default 2 fps, 540px wide) POSTed to the existing bridge
 * endpoint {bridge}/screenshot with kind=mirror, so the agent reads the latest
 * frame from GET {bridge}/shot. The dead raw-H.264 TCP :8766 sink is removed.
 */
class MirrorService : Service() {
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var lastSent = 0L
    @Volatile private var uploading = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopMirror(); return START_NOT_STICKY }

        val rc = intent?.getIntExtra(EXTRA_RC, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)

        if (rc != Activity.RESULT_OK || data == null) {
            Log.w(TAG, "mirror: no valid consent (rc=$rc, data=${data != null}); stopping")
            lastError = "no consent"
            stopSelf(); return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY // already mirroring

        try {
            goForeground()                                   // 1. FGS of type mediaProjection first
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(rc, data)         // 2. then the projection (token is single-use)
                ?: throw IllegalStateException("getMediaProjection returned null")
            projection = p
            thread = HandlerThread("gw-mirror").also { it.start() }
            val h = Handler(thread!!.looper)
            p.registerCallback(object : MediaProjection.Callback() {   // 3. callback before VD
                override fun onStop() { Log.d(TAG, "projection stopped by system/user"); stopMirror() }
            }, h)
            startCapture(p, h)                               // 4. virtual display
            isRunning = true; lastError = ""
        } catch (e: SecurityException) {
            Log.e(TAG, "mirror SecurityException: ${e.message}"); lastError = "SecurityException: ${e.message}"
            stopMirror()
        } catch (e: Exception) {
            Log.e(TAG, "mirror failed: ${e.message}"); lastError = e.message ?: e.toString()
            stopMirror()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(p: MediaProjection, h: Handler) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (sw, sh) = if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds; b.width() to b.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm); dm.widthPixels to dm.heightPixels
        }
        val w = TARGET_W
        val hgt = ((sh.toFloat() / sw) * w).toInt() / 2 * 2
        val dpi = resources.displayMetrics.densityDpi
        val r = ImageReader.newInstance(w, hgt, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (uploading || now - lastSent < FRAME_MS) return@setOnImageAvailableListener
                val plane = img.planes[0]
                val rowPad = plane.rowStride - plane.pixelStride * img.width
                val bmp = Bitmap.createBitmap(img.width + rowPad / plane.pixelStride, img.height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(plane.buffer)
                val crop = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
                val bos = ByteArrayOutputStream()
                crop.compress(Bitmap.CompressFormat.JPEG, 60, bos)
                bmp.recycle(); crop.recycle()
                lastSent = now; uploading = true
                val bytes = bos.toByteArray()
                Thread {
                    Reporter.uploadFrame(this, bytes); uploading = false
                }.start()
            } finally { img.close() }
        }, h)
        vd = p.createVirtualDisplay("gw-mirror", w, hgt, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h)
        Log.d(TAG, "mirror started ${w}x$hgt @ ${1000 / FRAME_MS} fps")
    }

    fun stopMirror() {
        isRunning = false
        try { vd?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        vd = null; reader = null; projection = null
        thread?.quitSafely(); thread = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() { if (projection != null) stopMirror(); isRunning = false; super.onDestroy() }

    private fun goForeground() {
        val chId = "gw_mirror"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(chId, "Screen mirror", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 3, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, chId) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setContentTitle("Glasswing mirror").setContentText("Agent can see your screen")
            .setSmallIcon(android.R.drawable.presence_video_online).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIF_ID, n)
    }

    companion object {
        private const val TAG = "GlasswingBrowser"
        const val NOTIF_ID = 2001
        const val EXTRA_RC = "resultCode"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.glasswing.browser2.MIRROR_STOP"
        const val TARGET_W = 540
        const val FRAME_MS = 500L
        @Volatile var isRunning = false
        @Volatile var lastError = ""

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, MirrorService::class.java).putExtra(EXTRA_RC, resultCode).putExtra(EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
