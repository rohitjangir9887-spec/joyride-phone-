package inc.`fun`.joyride

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import java.io.ByteArrayOutputStream
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import androidx.core.content.FileProvider
import inc.`fun`.joyride.skydive.SkydiveForeground
import java.io.File

/** Private, explicit local screenshot consent and review UI. Never requests a screen from a model. */
class LocalScreenshotActivity : Activity() {
    companion object {
        private const val SCREEN_CONSENT = 4401
        private const val NOTIFICATIONS = 4402
        fun open(activity: Activity): Boolean {
            if (activity.isFinishing || activity.isDestroyed) return false
            if (SkydiveForeground.active != null) {
                Toast.makeText(activity, "Stop ChatGPT screen sharing before taking a local screenshot.", Toast.LENGTH_LONG).show()
                return false
            }
            return runCatching { activity.startActivity(Intent(activity, LocalScreenshotActivity::class.java)); true }
                .getOrElse { Toast.makeText(activity, "Could not open screenshot controls.", Toast.LENGTH_SHORT).show(); false }
        }
    }
    private val gate get() = LocalScreenshotSession.gate
    private val main = Handler(Looper.getMainLooper())
    private var awaitingId: String? = null
    private var captureId: String? = null
    private var previewId: String? = null
    private var bitmap: Bitmap? = null
    private var imageView: ImageView? = null
    private var statusView: TextView? = null
    private var lastState: LocalCaptureState? = null
    private var saving = false
    private var analysis: NvidiaCore.Reservation? = null
    private var analysisResult = ""
    private var preparingVision = false
    private var reviewedBytes: ByteArray? = null
    private var reviewedDialog: AlertDialog? = null
    private var showing = false
    private val checkCapture = object : Runnable {
        override fun run() {
            if (!showing || isFinishing || isDestroyed) return
            val s = gate.state
            if (s != lastState && s?.id == captureId) {
                lastState = s
                if (s?.phase == LocalCapturePhase.COMPLETE) previewId = s.id
                render()
            }
            if (s != null && s.id == captureId && s.phase in setOf(LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)) main.postDelayed(this, 300L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        title = "Local screenshot"
        LocalScreenshotFiles.discardExpired(this)
        val received = intent.getStringExtra(LocalScreenshotService.EXTRA_ID)
        captureId = gate.state?.takeIf { it.phase in setOf(LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING) }?.id
        previewId = received?.takeIf { LocalScreenshotFiles.file(this, it) != null }
            ?: LocalScreenshotFiles.latest(this)
        render()
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i); setIntent(i)
        val received = i.getStringExtra(LocalScreenshotService.EXTRA_ID)
        if (LocalScreenshotFiles.file(this, received) != null) { previewId = received; render() }
    }
    override fun onResume() {
        super.onResume()
        showing = true
        render()
        main.removeCallbacks(checkCapture)
        checkCapture.run()
    }
    override fun onStop() {
        stopAnalysis()
        super.onStop()
    }
    override fun onPause() {
        showing = false
        abandonVisionReview()
        stopAnalysis()
        main.removeCallbacks(checkCapture)
        super.onPause()
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density + .5f).toInt()
    private fun text(s: String, size: Float = 15f) = TextView(this).apply {
        setTextColor(Color.WHITE); textSize = size; text = s
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; minHeight = dp(48); filterTouchesWhenObscured = true; setOnClickListener { action() }
    }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    private fun releaseBitmap() {
        imageView?.setImageDrawable(null); imageView = null
        bitmap?.recycle(); bitmap = null
    }
    private fun render() {
        releaseBitmap()
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        fun add(v: android.view.View) { body.addView(v, LinearLayout.LayoutParams(-1, -2)) }
        add(text("Single screenshot", 23f))
        add(text("Android screen-sharing permission is required each time. Joyride waits briefly, captures one frame of the selected app or display, and stops. Protected app windows may be blank. No continuous recording or automatic upload.", 14f))
        val current = gate.state
        val busy = current != null && current.id == captureId && current.phase in setOf(LocalCapturePhase.AWAITING_CONSENT, LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)
        val status = text(if (busy) "One screenshot pending. Use Cancel to stop." else current?.takeIf { it.id == captureId }?.notice.orEmpty(), 14f)
        statusView = status
        if (status.text.isNotBlank()) add(status)
        if (busy) {
            add(button("Cancel capture") { cancelCapture() })
        } else {
            add(button("Choose app or screen (Android permission)") { chooseScreen() }.apply { isEnabled = analysis == null && !saving })
        }
        val file = LocalScreenshotFiles.file(this, previewId)
        if (file != null && !busy) {
            if (captureId != previewId) add(text("Previous unsaved local preview", 16f)) else add(text("Review captured image", 16f))
            bitmap = BitmapFactory.decodeFile(file.absolutePath)
            val image = ImageView(this).apply {
                contentDescription = "Local screenshot preview"
                adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
            }
            imageView = image
            if (bitmap != null) add(image)
            add(text("Temporary private preview: reviewable for one hour. Expired files are removed next time this screen opens; Android may clear cache sooner. Save or share only if you choose.", 13f))
            add(button("Save to Photos") { savePreview(file) }.apply { isEnabled = !saving && analysis == null })
            add(button("Share image…") { sharePreview(file) }.apply { isEnabled = analysis == null })
            if (analysis == null) {
                add(button("Analyze reviewed image with NVIDIA…") { reviewForNvidia(file) })
            } else {
                add(text(if (preparingVision) "Checking NVIDIA vision model; no image uploaded…" else "Analyzing this reviewed frame only…", 14f))
                add(button("Stop NVIDIA analysis") { stopAnalysis(); render() })
            }
            if (analysisResult.isNotBlank()) add(text(analysisResult, 15f))
            add(button("Discard local preview") {
                val id = previewId
                AlertDialog.Builder(this).setTitle("Discard local screenshot?")
                    .setMessage("Any copy you explicitly saved or shared is unaffected.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Discard") { _, _ ->
                        if (id != null) LocalScreenshotFiles.discard(this, id)
                        previewId = null; analysisResult = ""; render()
                    }.show()
            }.apply { isEnabled = analysis == null && !saving })
        } else if (!busy && LocalScreenshotFiles.latest(this) != null) {
            add(button("Review previous local screenshot") { previewId = LocalScreenshotFiles.latest(this); render() })
        }
        add(button("Close") { cancelCapture(); finish() })
        scroll.addView(body)
        setContentView(scroll)
    }

    private fun chooseScreen() {
        if (!showing || !hasWindowFocus()) return
        if (SkydiveForeground.active != null) { toast("Stop the active screen-sharing session first."); return }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this).setTitle("Screenshot notification")
                .setMessage("Allow notifications so you can see, stop and review the single screenshot while the selected screen is shown. No capture starts from this permission.")
                .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
                }.show()
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        if (manager == null || !manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(LocalScreenshotService.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            AlertDialog.Builder(this).setTitle("Enable visible capture controls")
                .setMessage("Joyride needs the local screenshot notification for Cancel and Review. No screenshot is started.")
                .setNegativeButton("Cancel", null).setPositiveButton("Notification settings") { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                }.show()
            return
        }
        val id = gate.reserve() ?: run { toast("Another screenshot request is pending."); return }
        awaitingId = id; captureId = id; previewId = null; analysisResult = ""
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            if (manager == null) error("MediaProjection unavailable")
            // User choice is preserved: Android 14+ may offer a single app, or full display.
            startActivityForResult(manager.createScreenCaptureIntent(), SCREEN_CONSENT)
        } catch (_: Exception) {
            gate.cancel(id, "Android screen selection is unavailable.")
            awaitingId = null; render()
        }
    }
    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == NOTIFICATIONS) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) toast("Notifications enabled. Choose the screen when ready.")
            else toast("Screenshot not started. Notifications are required for a visible local capture.")
            render()
        }
    }
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN_CONSENT) return
        val id = awaitingId ?: return
        awaitingId = null
        if (result != RESULT_OK || data == null || SkydiveForeground.active != null || !gate.approve(id)) {
            gate.cancel(id, "Android consent was declined or capture is unavailable.")
            render(); return
        }
        try {
            startForegroundService(Intent(this, LocalScreenshotService::class.java)
                .setAction(LocalScreenshotService.ACTION_CAPTURE)
                .putExtra(LocalScreenshotService.EXTRA_ID, id).putExtra(LocalScreenshotService.EXTRA_PROJECTION, data))
            toast("One screenshot in a moment. Tap the Joyride notification to review or cancel.")
            // Android grants the selected app/display; leave the review UI before sampling it.
            moveTaskToBack(true)
        } catch (_: Exception) {
            gate.cancel(id, "Could not start Android screenshot. Retry.")
            render()
        }
    }

    private fun cancelCapture() {
        val id = captureId ?: return
        val s = gate.state
        if (s?.id != id || s.phase !in setOf(LocalCapturePhase.AWAITING_CONSENT, LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)) return
        gate.cancel(id, "Capture cancelled.")
        awaitingId = null
        if (s.phase == LocalCapturePhase.CAPTURING) runCatching {
            startService(Intent(this, LocalScreenshotService::class.java).setAction(LocalScreenshotService.ACTION_CANCEL)
                .putExtra(LocalScreenshotService.EXTRA_ID, id))
        }
        if (!isFinishing && !isDestroyed) render()
    }
    private fun savePreview(source: File) {
        if (saving) return
        if (LocalScreenshotFiles.file(this, previewId) != source) { toast("Temporary preview expired."); render(); return }
        saving = true
        statusView?.text = "Saving the reviewed image…"
        Thread {
            val ok = runCatching { LocalScreenshotFiles.saveToPhotos(applicationContext, source) != null }.getOrDefault(false)
            main.post {
                saving = false
                if (!isDestroyed) {
                    render()
                    toast(if (ok) "Saved to Pictures/Joyride." else "Could not save screenshot.")
                }
            }
        }.start()
    }
    private fun sharePreview(source: File) {
        if (LocalScreenshotFiles.file(this, previewId) != source) { toast("Temporary preview expired."); render(); return }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.localScreenshotFiles", source)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"; putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Reviewed screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share reviewed screenshot"))
        } catch (_: Exception) { toast("Could not open the Android share chooser.") }
    }

    /** First review step only prepares an account-listed official model. The image is not uploaded. */
    private fun reviewForNvidia(source: File) {
        if (!showing || analysis != null || reviewedDialog != null || saving || SkydiveForeground.active != null) return
        if (!NvidiaCore.hasKey(this)) { toast("Configure your NVIDIA key in the existing NVIDIA settings first."); return }
        val id = previewId ?: return
        if (LocalScreenshotFiles.file(this, id) != source) return
        val question = EditText(this).apply {
            hint = "What should NVIDIA analyze?"
            setText("Describe this screenshot.")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(800))
            minLines = 2
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(text("Check your NVIDIA account's model catalog to choose a supported vision model. This step does not send the image. You will then review the exact compressed screenshot, question and model before any image upload.", 14f))
            addView(question, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Prepare image analysis")
            .setView(panel).setNegativeButton("Cancel", null)
            .setPositiveButton("Check model (no image upload)", null).create()
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        reviewedDialog = dialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (showing && dialog.window?.decorView?.hasWindowFocus() == true && dialog.isShowing &&
                    reviewedDialog === dialog && previewId == id && LocalScreenshotFiles.file(this@LocalScreenshotActivity, id) == source) {
                    question.text.toString().trim().takeIf { it.isNotBlank() }?.let {
                        dialog.dismiss()
                        prepareReviewedImage(source, id, it)
                    }
                }
            }
        }
        dialog.setOnDismissListener { if (reviewedDialog === dialog) reviewedDialog = null }
    }

    private fun prepareReviewedImage(source: File, id: String, question: String) {
        if (analysis != null || !showing || !NvidiaCore.hasKey(this) || SkydiveForeground.active != null) return
        val reservation = NvidiaCore.reserveRequest()
        analysis = reservation
        preparingVision = true
        analysisResult = ""
        render()
        Thread {
            var bytes: ByteArray? = null
            var approved: NvidiaCore.VisionApproval? = null
            var notice = "Could not prepare the reviewed image."
            try {
                bytes = reviewedJpeg(source)
                if (bytes != null) {
                    val prepared = NvidiaCore.prepareVision(applicationContext, bytes, reservation)
                    approved = prepared.approval
                    notice = prepared.text
                }
            } catch (_: Exception) { notice = "Could not check an available NVIDIA vision model." }
            val jpeg = bytes
            main.post {
                if (analysis !== reservation || isDestroyed || isFinishing || !showing || previewId != id) {
                    jpeg?.fill(0)
                    NvidiaCore.cancelImage(reservation)
                    return@post
                }
                analysis = null
                preparingVision = false
                NvidiaCore.cancelImage(reservation)
                val approval = approved
                if (approval == null || jpeg == null) {
                    jpeg?.fill(0)
                    analysisResult = notice
                    render()
                } else {
                    render()
                    showExactImageConsent(id, question, jpeg, approval)
                }
            }
        }.start()
    }

    /** Second, explicit human approval binds exact bytes, prompt and exact account-listed model. */
    private fun showExactImageConsent(id: String, question: String, jpeg: ByteArray, approval: NvidiaCore.VisionApproval) {
        if (!showing || previewId != id || SkydiveForeground.active != null) { jpeg.fill(0); return }
        val exactPreview = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (exactPreview == null) { jpeg.fill(0); toast("Could not display the exact compressed screenshot."); return }
        reviewedBytes = jpeg
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(text("Destination: NVIDIA NIM\nModel: ${approval.modelId}", 15f))
            addView(text("Question: $question", 14f))
            addView(text("Review this exact compressed image. Only this JPEG and your question are sent if you approve. No continuous screen, no chat history, no automatic fallback or resend.", 14f))
            addView(ImageView(this@LocalScreenshotActivity).apply {
                contentDescription = "Exact approved JPEG preview"
                setImageBitmap(exactPreview); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(-1, dp(230)))
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        val dialog = AlertDialog.Builder(this).setTitle("Approve sending this image?")
            .setView(scroll).setNegativeButton("Cancel", null)
            .setPositiveButton("Send this image to NVIDIA", null).create()
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        reviewedDialog = dialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (showing && !isFinishing && !isDestroyed && dialog.isShowing &&
                    dialog.window?.decorView?.hasWindowFocus() == true && reviewedDialog === dialog &&
                    reviewedBytes === jpeg && previewId == id && analysis == null &&
                    SkydiveForeground.active == null && NvidiaCore.hasKey(this@LocalScreenshotActivity)) {
                    reviewedBytes = null // transfer ownership to this one explicitly approved worker
                    dialog.dismiss()
                    analyzeApprovedImage(question, jpeg, approval)
                } else {
                    dialog.dismiss()
                }
            }
        }
        dialog.setOnDismissListener {
            if (reviewedDialog === dialog) reviewedDialog = null
            if (reviewedBytes === jpeg) { reviewedBytes = null; jpeg.fill(0) }
            exactPreview.recycle()
        }
    }

    private fun analyzeApprovedImage(question: String, jpeg: ByteArray, approval: NvidiaCore.VisionApproval) {
        val reservation = NvidiaCore.reserveRequest() // synchronously at explicit human Send
        analysis = reservation
        preparingVision = false
        analysisResult = ""
        render()
        Thread {
            val result = try {
                NvidiaCore.analyzeImage(applicationContext, question, jpeg, reservation, approval, explicitConsent = true)
            } catch (_: Exception) { NvidiaCore.Result(false, "NVIDIA image analysis did not complete.") }
            finally { jpeg.fill(0) }
            main.post {
                if (analysis !== reservation || isDestroyed || isFinishing || !showing) {
                    NvidiaCore.cancelImage(reservation); return@post
                }
                analysis = null
                NvidiaCore.cancelImage(reservation)
                analysisResult = (result.model?.let { "NVIDIA · $it\n" } ?: "NVIDIA NIM\n") + result.text
                render()
            }
        }.start()
    }

    private fun abandonVisionReview() {
        val dialog = reviewedDialog
        reviewedDialog = null
        reviewedBytes?.fill(0)
        reviewedBytes = null
        dialog?.dismiss()
    }

    private fun stopAnalysis() {
        val reservation = analysis ?: return
        analysis = null; preparingVision = false
        NvidiaCore.cancelImage(reservation)
        analysisResult = "Image analysis stopped."
    }

    private class WipeOutput : ByteArrayOutputStream() {
        fun wipe() { buf.fill(0); reset() }
    }

    /** No crop, no other screenshot. Only compress the same already-reviewed local still. */
    private fun reviewedJpeg(source: File): ByteArray? {
        val image = BitmapFactory.decodeFile(source.absolutePath) ?: return null
        var frame = image
        try {
            val scale = minOf(1f, 1600f / maxOf(image.width, image.height))
            if (scale < 1f) frame = Bitmap.createScaledBitmap(image,
                (image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), true)
            for (q in listOf(86, 72, 58, 44, 30)) {
                val output = WipeOutput()
                try {
                    if (frame.compress(Bitmap.CompressFormat.JPEG, q, output) && output.size() in 4..900_000) return output.toByteArray()
                } finally { output.wipe() }
            }
            return null
        } finally { if (frame !== image) frame.recycle(); image.recycle() }
    }

    @Deprecated("Android back handling")
    override fun onBackPressed() { cancelCapture(); super.onBackPressed() }
    override fun onDestroy() {
        awaitingId?.let { gate.cancel(it, "Screenshot consent cancelled.") }
        awaitingId = null
        main.removeCallbacks(checkCapture)
        abandonVisionReview()
        stopAnalysis()
        releaseBitmap()
        super.onDestroy()
    }
}
