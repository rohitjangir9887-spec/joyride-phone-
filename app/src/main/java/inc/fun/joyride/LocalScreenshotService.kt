package inc.`fun`.joyride

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.WindowManager
import inc.`fun`.joyride.skydive.SkydiveForeground
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A single explicitly consented local still. Never shares a surface/token with the ChatGPT RTC
 * session. No network, audio, screen stream, accessibility screenshot or permission workarounds.
 */
class LocalScreenshotService : Service() {
    companion object {
        internal const val ACTION_CAPTURE = "inc.fun.joyride.localScreenshot.CAPTURE"
        internal const val ACTION_CANCEL = "inc.fun.joyride.localScreenshot.CANCEL"
        internal const val EXTRA_ID = "capture_id"
        internal const val EXTRA_PROJECTION = "capture_consent"
        internal const val CHANNEL = "joyride_local_screenshot"
        internal const val ACTIVE_NOTIFICATION = 42071
        internal const val RESULT_NOTIFICATION = 42072
    }
    private val gate get() = LocalScreenshotSession.gate
    private val main = Handler(Looper.getMainLooper())
    private val ended = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var captureId: String? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var size: CaptureSize? = null
    private var readyAt = 0L
    private var density = 160
    private var receiverRegistered = false
    private val lockReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = stopFromMain("Screen locked. Nothing was saved.")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        if (intent?.action == ACTION_CANCEL) {
            if (id != null && id == captureId) stopFromMain("Capture cancelled.")
            else if (captureId == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        // A second invocation cannot reuse another approved session or capture token.
        if (captureId != null) {
            if (id != null && id != captureId) gate.cancel(id, "Previous screenshot is stopping. Retry once it has stopped.")
            return START_NOT_STICKY
        }
        val permission = intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        if (intent?.action != ACTION_CAPTURE || !validLocalCaptureId(id) || permission == null ||
            !gate.claim(id!!)) {
            id?.let { gate.cancel(it, "No valid screenshot consent.") }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        captureId = id
        if (!allowedNow()) {
            gate.finish(id, false, "Capture blocked while the screen is locked, notifications are off, or ChatGPT screen sharing is active.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Local screenshot", NotificationManager.IMPORTANCE_LOW))
            nm.cancel(RESULT_NOTIFICATION)
            startForeground(ACTIVE_NOTIFICATION, progressNotification(id), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            registerReceiver(lockReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            thread = HandlerThread("joyride-local-still").also { it.start() }
            worker = Handler(thread!!.looper).also { h ->
                // Return to the chosen screen first. No ImageReader / frame capture exists during countdown.
                h.postDelayed({ openProjection(id, permission) }, 1800L)
                h.postDelayed({ complete(false, "No frame arrived. Please try again.") }, 8_000L)
            }
        } catch (_: Exception) {
            complete(false, "Android could not start the local screenshot.")
        }
        return START_NOT_STICKY
    }

    private fun allowedNow(): Boolean =
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true &&
            getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE &&
            getSystemService(PowerManager::class.java)?.isInteractive == true &&
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            SkydiveForeground.active == null

    private fun progressNotification(id: String): Notification {
        val cancel = PendingIntent.getService(this, 42073,
            Intent(this, LocalScreenshotService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor).setContentTitle("Joyride: one local screenshot")
            .setContentText("After a short countdown, capture one frame and stop.")
            .setOnlyAlertOnce(true).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build()).build()
    }

    private fun openProjection(id: String, permission: Intent) {
        if (ended.get() || !gate.isCapturing(id) || !allowedNow()) return complete(false, "Capture not permitted.")
        try {
            val metrics = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val dims = boundedCaptureSize(metrics.width(), metrics.height()) ?: return complete(false, "Invalid capture size.")
            density = resources.displayMetrics.densityDpi.coerceAtLeast(120)
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, permission)
                ?: return complete(false, "Android screen consent was unavailable.")
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { complete(false, "Android stopped the screenshot. Nothing was saved.") }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (Build.VERSION.SDK_INT >= 34 && !ended.get()) resizeIfNeeded(width, height)
                }
            }, worker)
            val next = makeReader(dims)
            reader = next
            size = dims
            readyAt = SystemClock.elapsedRealtime() + 200L
            // Exactly one virtual display per fresh Android consent.
            display = p.createVirtualDisplay("Joyride local still", dims.width, dims.height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, worker)
            if (display == null) complete(false, "Could not open the selected capture surface.")
        } catch (_: Exception) { complete(false, "Android denied or could not provide this screenshot.") }
    }

    private fun makeReader(dims: CaptureSize) = ImageReader.newInstance(dims.width, dims.height, PixelFormat.RGBA_8888, 2).apply {
        setOnImageAvailableListener({ source -> readOne(source) }, worker)
    }

    private fun resizeIfNeeded(w: Int, h: Int) {
        val target = boundedCaptureSize(w, h) ?: return complete(false, "Invalid selected app size.")
        if (target == size || ended.get()) return
        val d = display ?: return
        try {
            val next = makeReader(target)
            val old = reader
            reader = next
            size = target
            readyAt = SystemClock.elapsedRealtime() + 160L
            d.resize(target.width, target.height, density)
            d.surface = next.surface
            old?.setOnImageAvailableListener(null, null)
            old?.close()
        } catch (_: Exception) { complete(false, "Could not fit the selected app window.") }
    }

    private fun readOne(source: ImageReader) {
        val frame = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        // Discard warm-up / resized surfaces without reading their pixels.
        if (source !== reader || ended.get() || SystemClock.elapsedRealtime() < readyAt) {
            frame.close(); return
        }
        val id = captureId
        if (id == null || !gate.isCapturing(id) || !allowedNow()) {
            frame.close(); complete(false, "Capture cancelled or no longer permitted."); return
        }
        var bitmap: Bitmap? = null
        try {
            source.setOnImageAvailableListener(null, null)
            bitmap = singleBitmap(frame)
        } catch (_: Exception) {
            bitmap = null
        } finally { frame.close() }
        if (bitmap == null) return complete(false, "Android supplied a blank or protected screen. Nothing was saved.")
        try {
            if (ended.get() || !gate.isCapturing(id) || !allowedNow()) return complete(false, "Capture cancelled.")
            val ok = LocalScreenshotFiles.write(this, id, bitmap)
            if (ok && (!gate.isCapturing(id) || !allowedNow())) {
                LocalScreenshotFiles.discard(this, id)
                return complete(false, "Capture cancelled.")
            }
            complete(ok, if (ok) "Screenshot ready. Review locally." else "Could not keep the screenshot.")
        } catch (_: Exception) { complete(false, "Could not keep the screenshot.") }
        finally { bitmap.recycle() }
    }

    /** One frame only. Protected pixels stay redacted by Android; uniform black fails closed. */
    private fun singleBitmap(image: Image): Bitmap? {
        if (image.width <= 0 || image.height <= 0 || image.width.toLong() * image.height > 2_100_000L) return null
        val p = image.planes.firstOrNull() ?: return null
        if (p.pixelStride < 4 || p.rowStride < image.width * p.pixelStride) return null
        val b = p.buffer
        val offset = b.position()
        if (offset.toLong() + (image.height - 1L) * p.rowStride + (image.width - 1L) * p.pixelStride + 4 > b.limit()) return null
        val pixels = IntArray(image.width * image.height)
        var visible = false
        try {
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val i = offset + y * p.rowStride + x * p.pixelStride
                val r = b.get(i).toInt() and 255
                val g = b.get(i+1).toInt() and 255
                val bl = b.get(i+2).toInt() and 255
                if (r > 12 || g > 12 || bl > 12) visible = true
                pixels[y * image.width + x] = (255 shl 24) or (r shl 16) or (g shl 8) or bl
            }
            if (!visible) return null
            return Bitmap.createBitmap(pixels, image.width, image.height, Bitmap.Config.ARGB_8888)
        } finally { pixels.fill(0) }
    }

    private fun stopFromMain(notice: String) {
        captureId?.let { gate.cancel(it, notice) }
        val h = worker
        if (h == null) complete(false, notice) else h.post { complete(false, notice) }
    }

    private fun complete(success: Boolean, notice: String) {
        if (!ended.compareAndSet(false, true)) return
        val id = captureId
        val accepted = id != null && gate.finish(id, success, notice)
        if ((!success || !accepted) && id != null) LocalScreenshotFiles.discard(this, id)
        worker?.removeCallbacksAndMessages(null)
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { display?.release() }; display = null
        runCatching { reader?.close() }; reader = null
        runCatching { projection?.stop() }; projection = null
        main.post {
            try {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                if (id != null && receiverRegistered) runCatching { unregisterReceiver(lockReceiver) }
                receiverRegistered = false
                if (id != null && accepted && success &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    runCatching {
                        val review = PendingIntent.getActivity(this, 42074,
                            Intent(this, LocalScreenshotActivity::class.java).putExtra(EXTRA_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                        getSystemService(NotificationManager::class.java)?.notify(RESULT_NOTIFICATION,
                            Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.notification_cursor)
                                .setContentTitle("Joyride: screenshot ready").setContentText("Tap to review locally. Nothing uploaded.")
                                .setAutoCancel(true).setContentIntent(review).setVisibility(Notification.VISIBILITY_PRIVATE).build())
                    }
                }
            } finally { stopSelf() }
        }
        thread?.quitSafely()
    }
    override fun onDestroy() {
        val id = captureId
        if (!ended.get()) {
            id?.let { gate.cancel(it, "Capture stopped.") }
            worker?.post { complete(false, "Capture stopped.") } ?: complete(false, "Capture stopped.")
        }
        super.onDestroy()
    }
}
