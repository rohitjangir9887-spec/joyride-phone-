package inc.`fun`.joyride

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Rect
import android.animation.ValueAnimator
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Toast
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.NvidiaPhoneTask
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows

/**
 * Separate optional local shortcut, NOT the moving Skydive pointer. Only its
 * visible 48dp square can receive touches; outside it touches pass through.
 * It never exists during ChatGPT remote-control/screen-sharing sessions.
 */
internal object NvidiaFloatingShortcut {
    private val main = Handler(Looper.getMainLooper())
    private var owner: SkydiveWindows? = null
    private var handle: HoldCursor? = null
    private class HoldCursor(
        private val ax: SkydiveWindows,
        private val canLaunch: () -> Boolean,
        private val open: () -> Unit
    ) : ImageButton(ax) {
        private val gate = NvidiaHoldGate()
        private val touchSlop = ViewConfiguration.get(ax).scaledTouchSlop
        private var downAt = 0L
        private var pointer = -1
        private var x0 = 0f
        private var y0 = 0f
        private data class HoldTarget(val window: Int, val app: String, val rotation: Int, val bounds: Rect)
        private var target: HoldTarget? = null
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff459dff.toInt()
            style = Paint.Style.STROKE
            strokeWidth = ax.dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private fun targetIdentity(): HoldTarget? = runCatching {
            val focused = ax.target() ?: return null
            val window = ax.windows.firstOrNull { it.id == focused.id } ?: return null
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            if (bounds.isEmpty) return null
            HoldTarget(focused.id, focused.app, display?.rotation ?: -1, bounds)
        }.getOrNull()
        private val finishHold = Runnable {
            if (pointer != -1 && isAttachedToWindow && target == targetIdentity() &&
                target != null && canLaunch() && gate.complete(SystemClock.uptimeMillis())) {
                cancelHold()
                open()
            } else cancelHold()
        }
        fun cancelHold() {
            removeCallbacks(finishHold)
            gate.cancel()
            pointer = -1; target = null; downAt = 0L; isPressed = false
            invalidate()
        }
        fun revalidate() { if (pointer != -1 && target != targetIdentity()) cancelHold() }
        override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
            val accepted = super.onFilterTouchEventForSecurity(event)
            if (!accepted) cancelHold()
            return accepted
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelHold()
                    if (!canLaunch()) return true
                    target = targetIdentity() ?: return true
                    pointer = event.getPointerId(0)
                    x0 = event.x; y0 = event.y
                    downAt = SystemClock.uptimeMillis()
                    gate.down(downAt)
                    isPressed = true
                    postDelayed(finishHold, 5000L)
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val i = event.findPointerIndex(pointer)
                    if (i < 0 || event.pointerCount != 1 ||
                        kotlin.math.abs(event.getX(i) - x0) > touchSlop ||
                        kotlin.math.abs(event.getY(i) - y0) > touchSlop ||
                        event.getX(i) !in 0f..width.toFloat() || event.getY(i) !in 0f..height.toFloat()) cancelHold()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_OUTSIDE -> cancelHold()
            }
            // Ordinary taps never launch and have no performClick callback.
            return true
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pointer == -1 || !ValueAnimator.areAnimatorsEnabled()) return
            val inset = ax.dp(3).toFloat()
            val fraction = ((SystemClock.uptimeMillis() - downAt) / 5000f).coerceIn(0f, 1f)
            canvas.drawArc(RectF(inset, inset, width - inset, height - inset), -90f, fraction * 360f, false, ring)
            if (fraction < 1f) postInvalidateOnAnimation()
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (oldw != 0 || oldh != 0) cancelHold()
            super.onSizeChanged(w, h, oldw, oldh)
        }
        override fun onConfigurationChanged(newConfig: Configuration) {
            cancelHold(); super.onConfigurationChanged(newConfig)
        }
        override fun onDetachedFromWindow() { cancelHold(); super.onDetachedFromWindow() }
    }
    private fun preferences(context: Context) =
        context.getSharedPreferences("nvidia_ui", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = preferences(context).getBoolean("floating_shortcut_opt_in", false)

    fun setEnabled(context: Context, value: Boolean) {
        // Saving a key and enabling the visible shortcut are deliberately separate choices.
        val permitted = value && NvidiaCore.hasKey(context.applicationContext)
        preferences(context).edit().putBoolean("floating_shortcut_opt_in", permitted).apply()
        SkydiveWindows.instance?.let { ax -> if (permitted) update(ax) else remove(ax) }
    }

    private fun allowed(ax: SkydiveWindows): Boolean {
        if (SkydiveWindows.instance !== ax || !enabled(ax) || !NvidiaCore.isNvidiaSelected(ax) ||
            SkydiveForeground.active != null ||
            ax.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            ax.getSystemService(PowerManager::class.java)?.isInteractive != true) return false
        // Existing target policy rejects Joyride itself, locked/password/permission dialogs
        // and protected Windows. Keep this shortcut off SystemUI panels as well.
        val target = runCatching { ax.target() }.getOrNull() ?: return false
        return target.app != "com.android.systemui"
    }

    /** Service invokes this from existing Accessibility event lifecycle. */
    fun update(ax: SkydiveWindows) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { update(ax) }
            return
        }
        if (!allowed(ax)) {
            remove(ax)
            return
        }
        if (owner === ax && handle?.isAttachedToWindow == true) {
            handle?.revalidate(); return
        }
        owner?.let(::remove)
        if (!NvidiaCore.hasKey(ax)) return
        val wm = ax.getSystemService(WindowManager::class.java) ?: return
        val marker = HoldCursor(ax, { allowed(ax) && NvidiaCore.hasKey(ax) }, { launch(ax) }).apply {
            setImageResource(R.drawable.cursor)
            contentDescription = "Hold the cursor still for five seconds to open NVIDIA Ask AI. Or use the Joyride app."
            tooltipText = "Ask AI · hold for five seconds"
            scaleType = ImageView.ScaleType.FIT_CENTER
            // Match the original SkydivePointer's 44dp cursor image and soft shadow.
            // No duplicate circular mouse or opaque button is visible.
            setPadding(ax.dp(2), ax.dp(2), ax.dp(2), ax.dp(2))
            background = null
            val density = resources.displayMetrics.density
            setLayerType(View.LAYER_TYPE_SOFTWARE, Paint().apply {
                setShadowLayer(2.5f * density, 0f, density, 0xbd10142c.toInt())
            })
            isFocusable = true
            filterTouchesWhenObscured = true
            isClickable = false
            isLongClickable = false
        }
        val params = WindowManager.LayoutParams(ax.dp(48), ax.dp(48),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = ax.dp(8)
            title = "Joyride local Ask AI shortcut"
        }
        try {
            wm.addView(marker, params)
            owner = ax
            handle = marker
        } catch (_: RuntimeException) {
            owner = null
            handle = null
        }
    }

    private fun launch(ax: SkydiveWindows) {
        if (!allowed(ax)) return remove(ax)
        if (!NvidiaCore.hasKey(ax)) {
            setEnabled(ax, false)
            Toast.makeText(ax, "Add a NVIDIA key in Joyride first.", Toast.LENGTH_SHORT).show()
            return
        }
        // Captures only the external package/window identity for post-confirmation
        // revalidation; no screen labels, photos, or input data are captured here.
        runCatching { NvidiaPhoneTask.bindForeground() }
        remove(ax)
        val intent = Intent(ax, NvidiaOverlayActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try { ax.startActivity(intent) }
        catch (_: RuntimeException) {
            NvidiaPhoneTask.clearBinding()
            Toast.makeText(ax, "Could not open the local Ask AI shortcut.", Toast.LENGTH_SHORT).show()
        }
    }

    fun remove(ax: SkydiveWindows) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { remove(ax) }
            return
        }
        if (owner !== ax) return
        val view = handle
        view?.cancelHold()
        handle = null
        owner = null
        if (view?.parent != null) runCatching {
            ax.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }
}

/** Manifest is private/nonexported. Presents only a secure local provider dialog. */
internal class NvidiaOverlayActivity : Activity() {
    internal var confirmedPhoneAction = false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!NvidiaFloatingShortcut.enabled(this) || !NvidiaCore.isNvidiaSelected(this) ||
            !NvidiaCore.hasKey(this) ||
            SkydiveForeground.active != null ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            getSystemService(PowerManager::class.java)?.isInteractive != true) {
            finish()
            return
        }
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) })
        NvidiaChatUi.open(this) { if (!isFinishing) finish() }
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        NvidiaChatUi.onMicPermissionResult(this, code, grants)
    }
    override fun onStop() {
        // Permission prompts can pause but don't force a new command. If the user
        // leaves the floating activity, dismiss it and retire microphone/request.
        if (!isFinishing && !isChangingConfigurations) {
            NvidiaChatUi.close(this)
            finish()
        }
        super.onStop()
    }

    override fun onDestroy() {
        NvidiaChatUi.close(this)
        if (!confirmedPhoneAction) NvidiaPhoneTask.clearBinding()
        super.onDestroy()
        SkydiveWindows.instance?.let { ax -> window.decorView.post { NvidiaFloatingShortcut.update(ax) } }
    }
}

internal class NvidiaHoldGate(private val durationMs: Long = 5000L) {
    private var downAt: Long? = null
    fun down(now: Long) { downAt = now }
    fun cancel() { downAt = null }
    /** A hold is consumable once; short taps and stale timers cannot launch. */
    fun complete(now: Long): Boolean {
        val start = downAt ?: return false
        if (now < start || now - start < durationMs) return false
        cancel()
        return true
    }
}
