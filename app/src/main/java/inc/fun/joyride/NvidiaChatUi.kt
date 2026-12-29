package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Dialog
import android.app.KeyguardManager
import android.os.PowerManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.NvidiaPhoneTask
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import inc.`fun`.joyride.skydive.VoiceBars
import org.json.JSONArray
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Local/native Joyride treatment for the independent NVIDIA provider.
 * Nothing here creates a screen-sharing session or submits an observed screen.
 * A command is only executed after the user explicitly confirms its description.
 */
internal object NvidiaChatUi {
    private val ink = 0xffe6e6e6.toInt()
    private val muted = 0xffa1a1a6.toInt()
    private val quiet = 0xffc5c5cb.toInt()
    private val blue = 0xff459dff.toInt()
    private val panel = 0xff222225.toInt()
    private val tile = 0xff303034.toInt()
    private val canvas = 0xff111114.toInt()
    private val outline = 0x44ffffff
    private const val fill = ViewGroup.LayoutParams.MATCH_PARENT
    private const val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private const val micPermission = 8112
    private val dialogs = WeakHashMap<Activity, Dialog>()
    private val confirmations = WeakHashMap<Dialog, AlertDialog>()
    private val micCallbacks = WeakHashMap<Activity, (Boolean) -> Unit>()
    fun onMicPermissionResult(a: Activity, code: Int, grants: IntArray): Boolean {
        if (code != micPermission) return false
        micCallbacks.remove(a)?.invoke(grants.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        return true
    }
    private val requestInFlight = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    private fun Context.rounded(color: Int, radius: Int = 24, border: Int? = null) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            border?.let { setStroke(dp(1).coerceAtLeast(1), it) }
        }

    private fun Context.text(value: CharSequence, size: Int = 15, color: Int = ink, weight: Int = 500) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, weight, false)
            setTextColor(color)
            includeFontPadding = false
            setLineSpacing(dp(2).toFloat(), 1f)
            setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED)
        }

    private fun Context.button(label: String, primary: Boolean = false, accent: Boolean = false, action: () -> Unit) =
        object : Button(this) {
            override fun setPressed(pressed: Boolean) {
                super.setPressed(pressed)
                animate().cancel()
                val scale = if (pressed && ValueAnimator.areAnimatorsEnabled()) .97f else 1f
                if (ValueAnimator.areAnimatorsEnabled())
                    animate().scaleX(scale).scaleY(scale).setDuration(if (pressed) 80 else 180).start()
                else { scaleX = 1f; scaleY = 1f }
            }
        }.apply {
            text = label
            isAllCaps = false
            textSize = 15f
            letterSpacing = 0f
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setTextColor(if (primary || accent) Color.BLACK else ink)
            background = rounded(if (accent) blue else if (primary) Color.WHITE else tile, 100)
            stateListAnimator = null
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            includeFontPadding = false
            gravity = Gravity.CENTER
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
        }

    private fun LinearLayout.addGap(dp: Int = 12) {
        addView(Space(context), LinearLayout.LayoutParams(fill, context.dp(dp)))
    }

    fun isOpen(a: Activity) = dialogs[a]?.isShowing == true
    private fun dismissConfirmation(parent: Dialog) { confirmations.remove(parent)?.dismiss() }
    fun close(a: Activity) {
        micCallbacks.remove(a)
        dialogs.remove(a)?.let { parent -> dismissConfirmation(parent); parent.dismiss() }
    }
    /** Memory/key changes invalidate every other provider view, including a
     * floating Activity's visible history, speech and in-flight callback. */
    private fun retireOtherDialogs(current: Activity) {
        dialogs.keys.toList().filter { it !== current }.forEach(::close)
    }

    private fun Activity.freshDialog(): Dialog {
        // One provider surface at a time. A new explicit entry retires the old one.
        close(this)
        val a = this
        val dialog = Dialog(a).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(false)
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        dialogs[a] = dialog
        return dialog
    }

    private fun Activity.showSized(dialog: Dialog, chat: Boolean = false) {
        if (isFinishing || isDestroyed) return
        dialog.show()
        val metrics = windowManager.currentWindowMetrics
        val inset = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        val availableWidth = metrics.bounds.width() - inset.left - inset.right
        val availableHeight = metrics.bounds.height() - inset.top - inset.bottom
        val width = minOf(dp(520), (availableWidth - dp(32)).coerceAtLeast(dp(220)))
        val preferredHeight = (availableHeight * if (chat) .88f else .83f).roundToInt()
        dialog.window?.setLayout(width, preferredHeight.coerceAtLeast(dp(240)))
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun Activity.shell() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = rounded(panel, 24)
        clipToOutline = true
        isFocusableInTouchMode = true
    }

    private fun Activity.header(title: String, subtitle: String, close: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            addView(ImageView(this@header).apply {
                setImageResource(R.drawable.cursor)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = rounded(canvas, 16)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(LinearLayout(this@header).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(4), 0)
                addView(text(title, 23, ink, 600).apply { isAccessibilityHeading = true }, fill, wrap)
                addView(text(subtitle, 12, muted, 500), fill, wrap)
            }, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(button("×", action = close).apply {
                textSize = 24f
                contentDescription = "Close"
                setPadding(0, 0, 0, 0)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }

    private fun Activity.confirm(parent: Dialog, title: String, message: String, actionLabel: String, action: () -> Unit) {
        if (isFinishing || isDestroyed || !parent.isShowing || dialogs[this] !== parent) return
        dismissConfirmation(parent)
        val owner = this
        lateinit var confirmation: AlertDialog
        confirmation = AlertDialog.Builder(owner, R.style.OptionsDialog)
            .setTitle(title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(actionLabel) { _, _ ->
                // A detached/background confirmation must never mutate account state,
                // send a request or execute a phone action.
                if (dialogs[owner] === parent && parent.isShowing && confirmations[parent] === confirmation &&
                    !owner.isFinishing && !owner.isDestroyed && confirmation.window?.decorView?.hasWindowFocus() == true) action()
            }.create()
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(activity: Activity) { if (activity === owner) confirmation.dismiss() }
            override fun onActivityDestroyed(activity: Activity) { if (activity === owner) confirmation.dismiss() }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        }
        confirmations[parent] = confirmation
        owner.application.registerActivityLifecycleCallbacks(lifecycle)
        confirmation.setOnDismissListener {
            if (confirmations[parent] === confirmation) confirmations.remove(parent)
            owner.application.unregisterActivityLifecycleCallbacks(lifecycle)
        }
        confirmation.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        confirmation.show()
        confirmation.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
        confirmation.getButton(AlertDialog.BUTTON_NEGATIVE)?.filterTouchesWhenObscured = true
    }

    private fun languageLabel(value: NvidiaCore.MemoryLanguage) = when (value) {
        NvidiaCore.MemoryLanguage.AUTO -> "Automatic"
        NvidiaCore.MemoryLanguage.HINDI -> "Hindi (हिन्दी)"
        NvidiaCore.MemoryLanguage.ENGLISH -> "English"
        NvidiaCore.MemoryLanguage.HINGLISH -> "Hinglish"
    }
    private fun detailLabel(value: NvidiaCore.MemoryDetail) = when (value) {
        NvidiaCore.MemoryDetail.ADAPTIVE -> "Adaptive"
        NvidiaCore.MemoryDetail.CONCISE -> "Concise"
        NvidiaCore.MemoryDetail.DETAILED -> "Detailed"
    }
    private fun Activity.memoryChoice(description: String, labels: List<String>): Spinner =
        Spinner(this, Spinner.MODE_DROPDOWN).apply {
            contentDescription = description
            minimumHeight = dp(48)
            background = rounded(canvas, 16, outline)
            setPopupBackgroundDrawable(rounded(panel, 14, outline))
            filterTouchesWhenObscured = true
            adapter = object : ArrayAdapter<String>(this@memoryChoice, android.R.layout.simple_spinner_item, labels) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(ink); textSize = 15f
                        text = labels[position] + "  ▾"
                        minimumHeight = this@memoryChoice.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(this@memoryChoice.dp(12), 0, this@memoryChoice.dp(12), 0)
                    }
                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setTextColor(ink); setBackgroundColor(panel); textSize = 15f
                        minimumHeight = this@memoryChoice.dp(48)
                    }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }

    fun settings(a: Activity, onConnected: (() -> Unit)? = null, onClosed: (() -> Unit)? = null): Dialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val dialog = a.freshDialog()
        val body = a.shell()
        var accepted = false
        body.addView(a.header("NVIDIA NIM", "Independent provider · Joyride") { dialog.dismiss() }, fill, wrap)
        body.addGap(16)
        val scroll = ScrollView(a).apply { isFillViewport = false; isVerticalScrollBarEnabled = false }
        val content = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content, fill, wrap)
        body.addView(scroll, LinearLayout.LayoutParams(fill, 0, 1f))
        val badge = a.text("", 14, ink, 600).apply {
            background = a.rounded(canvas, 16)
            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(badge, fill, wrap)
        content.addGap()
        content.addView(a.text("API key", 17, ink, 600).apply { isAccessibilityHeading = true })
        content.addGap(6)
        val input = EditText(a).apply {
            hint = "Paste NVIDIA API key"
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setAutofillHints()
            background = a.rounded(canvas, 18, outline)
            setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12))
            minimumHeight = a.dp(56)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filterTouchesWhenObscured = true
            contentDescription = "NVIDIA API key, password"
        }
        content.addView(input, fill, wrap)
        content.addGap(8)
        content.addView(a.text("The key is encrypted on this device. Saving does not test the network. Replacing or removing a key also clears remembered chat and turns off memory opt-ins. Local language/detail choices stay until Clear memory. Messages you send go to NVIDIA; the phone screen is not sent by text chat.", 13, quiet))
        content.addGap(16)
        lateinit var floating: Switch
        lateinit var clear: Button
        lateinit var cancel: Button
        lateinit var retry: Button
        var reloadMemory: (() -> Unit)? = null
        fun refreshKeyState() {
            val state = NvidiaCore.keyState(a)
            badge.text = when (state) {
                NvidiaCore.KeyState.READY -> "Key saved securely · checked when you send"
                NvidiaCore.KeyState.MISSING -> "No key saved"
                NvidiaCore.KeyState.UNREADABLE -> "Saved key cannot be unlocked/read. Unlock this device and retry. Replace or remove it only if needed."
            }
            clear.visibility = if (state != NvidiaCore.KeyState.MISSING) View.VISIBLE else View.GONE
            retry.visibility = if (state == NvidiaCore.KeyState.UNREADABLE) View.VISIBLE else View.GONE
            floating.visibility = if (state == NvidiaCore.KeyState.READY) View.VISIBLE else View.GONE
            cancel.text = if (state == NvidiaCore.KeyState.READY &&
                (onConnected != null || !NvidiaCore.isNvidiaSelected(a))) "Use saved key" else "Close"
            reloadMemory?.invoke()
        }
        clear = a.button("Remove saved key") {
            a.confirm(dialog, "Remove NVIDIA key?", "This removes the saved key and local remembered chats, and turns off memory and response-preference opt-ins. Local language/detail choices stay until Clear memory. It does not delete data NVIDIA may already have received.", "Remove") {
                try {
                    retireOtherDialogs(a)
                    NvidiaCore.clearKey(a)
                    NvidiaFloatingShortcut.setEnabled(a, false)
                    input.text.clear()
                    floating.isChecked = false
                    refreshKeyState()
                    Toast.makeText(a, "Saved key removed", Toast.LENGTH_SHORT).show()
                } catch (issue: NvidiaCore.SaveIssue) {
                    NvidiaFloatingShortcut.setEnabled(a, false)
                    refreshKeyState()
                    badge.text = issue.message ?: "Could not confirm key removal. Retry explicitly."
                } catch (_: Exception) {
                    NvidiaFloatingShortcut.setEnabled(a, false)
                    refreshKeyState()
                    badge.text = "Could not confirm key removal. Try again."
                }
            }
        }
        content.addView(clear, fill, wrap)
        retry = a.button("Retry saved key") {
            refreshKeyState()
            if (NvidiaCore.hasKey(a) && onConnected != null) {
                accepted = true; dialog.dismiss(); onConnected()
            }
        }
        content.addGap(8)
        content.addView(retry, fill, wrap)
        content.addGap(16)
        floating = Switch(a).apply {
            text = "Floating Ask AI shortcut"
            setTextColor(ink); textSize = 15f
            minimumHeight = a.dp(48)
            isChecked = NvidiaFloatingShortcut.enabled(a)
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { button, checked ->
                if (checked && !NvidiaCore.hasKey(a)) {
                    button.isChecked = false
                    badge.text = "Save a key before enabling the floating shortcut."
                } else {
                    NvidiaFloatingShortcut.setEnabled(a, checked)
                    if (checked && SkydiveWindows.instance == null)
                        badge.text = "Shortcut enabled. Allow Joyride Controls in Android Accessibility to show it."
                }
            }
        }
        content.addView(floating, fill, wrap)
        content.addView(a.text("Use the original Joy cursor in NVIDIA mode. Hold it still for five seconds to open Ask AI. A tap does nothing. It is hidden in ChatGPT mode and on protected screens.", 13, muted))
        content.addGap(20)
        val memoryCard = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = a.rounded(canvas, 18, outline)
            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(14))
        }
        content.addView(memoryCard, fill, wrap)
        memoryCard.addView(a.text("Memory & response preferences", 17, ink, 600).apply { isAccessibilityHeading = true })
        memoryCard.addGap(5)
        memoryCard.addView(a.text("Both options are off by default. Settings are local and tied to this NVIDIA key; no changes apply until you tap Save memory settings.", 13, quiet))
        val memoryStatus = a.text("", 13, muted, 500).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        memoryCard.addGap(8)
        memoryCard.addView(memoryStatus, fill, wrap)
        fun memorySwitch(label: String) = Switch(a).apply {
            text = label
            setTextColor(ink); textSize = 15f
            minimumHeight = a.dp(48)
            filterTouchesWhenObscured = true
        }
        val rememberSwitch = memorySwitch("Remember chat history")
        memoryCard.addView(rememberSwitch, fill, wrap)
        memoryCard.addView(a.text("When enabled, recent saved chats (including previous saved chats) may be sent with a new message to NVIDIA for context. Off means new turns are not saved or reused; old local chats remain until you clear them. Avoid storing passwords or other sensitive details; filtering is best-effort.", 13, quiet))
        memoryCard.addGap(12)
        val prefsSwitch = memorySwitch("Use response preferences")
        memoryCard.addView(prefsSwitch, fill, wrap)
        memoryCard.addView(a.text("Only the selected reply language and detail level will be included with new chat prompts. No device or app inventory is included.", 13, quiet))
        memoryCard.addGap(8)
        val languages = NvidiaCore.MemoryLanguage.entries
        val details = NvidiaCore.MemoryDetail.entries
        memoryCard.addView(a.text("Reply language", 13, muted))
        val languagePicker = a.memoryChoice("Reply language", languages.map(::languageLabel))
        memoryCard.addView(languagePicker, fill, wrap)
        memoryCard.addGap(6)
        memoryCard.addView(a.text("Reply detail", 13, muted))
        val detailPicker = a.memoryChoice("Reply detail", details.map(::detailLabel))
        memoryCard.addView(detailPicker, fill, wrap)
        memoryCard.addGap(8)
        val preview = a.text("", 13, quiet).apply {
            background = a.rounded(tile, 14)
            setPadding(a.dp(10), a.dp(9), a.dp(10), a.dp(9))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        memoryCard.addView(preview, fill, wrap)
        var savedMemory = NvidiaCore.MemoryPreferences()
        var isUpdatingMemory = false
        var memoryReady = false
        lateinit var saveMemory: Button
        fun draftMemory() = NvidiaCore.MemoryPreferences(
            rememberChat = rememberSwitch.isChecked,
            usePreferences = prefsSwitch.isChecked,
            language = languages[languagePicker.selectedItemPosition.coerceIn(0, languages.lastIndex)],
            detail = details[detailPicker.selectedItemPosition.coerceIn(0, details.lastIndex)]
        )
        fun updateMemoryPreview() {
            if (isUpdatingMemory) return
            val draft = draftMemory()
            val changed = draft != savedMemory
            languagePicker.isEnabled = memoryReady && draft.usePreferences
            detailPicker.isEnabled = memoryReady && draft.usePreferences
            saveMemory.isEnabled = memoryReady && changed
            preview.text = (if (changed) "Unsaved preview: " else "Current preferences: ") +
                (if (draft.rememberChat) "Remember chats · " else "Do not remember chats · ") +
                (if (draft.usePreferences) "${languageLabel(draft.language)}, ${detailLabel(draft.detail)}"
                 else "No response preferences sent")
        }
        val selection = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { updateMemoryPreview() }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        fun loadMemoryState(message: String? = null) {
            isUpdatingMemory = true
            memoryReady = NvidiaCore.keyState(a) == NvidiaCore.KeyState.READY
            savedMemory = runCatching { NvidiaCore.memoryPreferences(a) }.getOrDefault(NvidiaCore.MemoryPreferences())
            rememberSwitch.isEnabled = memoryReady
            prefsSwitch.isEnabled = memoryReady
            rememberSwitch.isChecked = savedMemory.rememberChat
            prefsSwitch.isChecked = savedMemory.usePreferences
            languagePicker.setSelection(languages.indexOf(savedMemory.language).coerceAtLeast(0))
            detailPicker.setSelection(details.indexOf(savedMemory.detail).coerceAtLeast(0))
            memoryStatus.text = message ?: if (memoryReady)
                "Saved: Memory ${if (savedMemory.rememberChat) "on" else "off"} · Response preferences ${if (savedMemory.usePreferences) "on" else "off"}"
            else "Save or unlock a NVIDIA key to change these settings. Local memory can still be cleared."
            isUpdatingMemory = false
            updateMemoryPreview()
        }
        fun applyMemory(draft: NvidiaCore.MemoryPreferences) {
            if (!dialog.isShowing || dialogs[a] !== dialog || a.isFinishing || a.isDestroyed) return
            try {
                retireOtherDialogs(a)
                NvidiaCore.saveMemoryPreferences(a, draft)
                loadMemoryState("Memory settings saved locally.")
            } catch (issue: NvidiaCore.MemoryIssue) {
                loadMemoryState(issue.message ?: "Could not save memory settings. Try again.")
            } catch (_: Exception) {
                loadMemoryState("Could not save memory settings. Try again.")
            }
        }
        memoryCard.addGap(10)
        saveMemory = a.button("Save memory settings", accent = true) {
            val draft = draftMemory()
            if (draft.rememberChat && !savedMemory.rememberChat) {
                a.confirm(dialog, "Include previous saved chats?",
                    "Turning memory on lets recent encrypted local chat history, including older retained chats, accompany future text prompts sent to NVIDIA. You can turn memory off later or clear local memory.", "Enable memory") {
                    applyMemory(draft)
                }
            } else applyMemory(draft)
        }
        memoryCard.addView(saveMemory, fill, wrap)
        rememberSwitch.setOnCheckedChangeListener { _, _ -> updateMemoryPreview() }
        prefsSwitch.setOnCheckedChangeListener { _, _ -> updateMemoryPreview() }
        languagePicker.onItemSelectedListener = selection
        detailPicker.onItemSelectedListener = selection
        memoryCard.addGap(14)
        memoryCard.addView(a.button("Clear memory") {
            a.confirm(dialog, "Clear local memory?",
                "Delete remembered chat history and saved response preferences on this device. The API key stays saved. This does not delete messages already sent to NVIDIA or guarantee erasure from device backups or storage hardware.", "Clear memory") {
                try {
                    retireOtherDialogs(a)
                    val result = NvidiaCore.clearMemory(a)
                    loadMemoryState(result.text)
                } catch (issue: NvidiaCore.MemoryIssue) {
                    loadMemoryState(issue.message ?: "Could not clear all local memory. Try again.")
                } catch (_: Exception) {
                    loadMemoryState("Could not clear all local memory. Try again.")
                }
            }
        }, fill, wrap)
        memoryCard.addGap(4)
        memoryCard.addView(a.text("Clear local memory does not remove your API key or delete data from NVIDIA servers.", 13, muted))
        reloadMemory = { loadMemoryState() }
        body.addGap(12)
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        cancel = a.button("Close") {
            if (cancel.text == "Use saved key" && NvidiaCore.hasKey(a)) {
                if (!NvidiaCore.selectProvider(a, true)) {
                    badge.text = "Key is saved. Could not select NVIDIA; try Use saved key again."
                } else {
                    accepted = true; dialog.dismiss()
                    if (onConnected != null) onConnected() else onClosed?.invoke()
                    SkydiveWindows.instance?.let(NvidiaFloatingShortcut::update)
                }
            } else dialog.dismiss()
        }
        row.addView(cancel, LinearLayout.LayoutParams(0, wrap, 1f))
        row.addView(Space(a), LinearLayout.LayoutParams(a.dp(8), a.dp(1)))
        fun saveEnteredKey(entered: String) {
            if (!dialog.isShowing || a.isFinishing || a.isDestroyed) return
            try {
                retireOtherDialogs(a)
                NvidiaCore.saveKey(a, entered)
                input.text.clear()
                accepted = true
                dialog.dismiss()
                Toast.makeText(a, "Key saved — not tested yet", Toast.LENGTH_SHORT).show()
                if (onConnected != null) onConnected() else onClosed?.invoke()
            } catch (issue: NvidiaCore.SaveIssue) {
                refreshKeyState()
                // This exception contains only core-owned curated guidance, never a raw provider error/key.
                badge.text = issue.message ?: "Saved key status changed. Retry before entering a new key."
            } catch (_: Exception) {
                refreshKeyState()
                badge.text = when (NvidiaCore.keyState(a)) {
                    NvidiaCore.KeyState.UNREADABLE -> "Saved key cannot be read. Unlock your device and retry. If still unavailable, explicitly remove the saved key, then save a new one."
                    NvidiaCore.KeyState.READY -> "A saved key is readable, but replacement or provider selection was not confirmed. Use the saved key or retry."
                    NvidiaCore.KeyState.MISSING -> "Could not securely save the key. Check the value and try again."
                }
            }
        }
        val save = a.button("Save key", accent = true) {
            val entered = input.text.toString().trim()
            if (entered.isEmpty()) {
                badge.text = if (NvidiaCore.hasKey(a)) "Paste a replacement key, or use the saved key." else "Enter your API key."
            } else if (NvidiaCore.keyState(a) != NvidiaCore.KeyState.MISSING) {
                a.confirm(dialog, "Replace saved key?", "Replacing the key clears remembered local chat and disables both opt-ins to keep accounts separate. Your local language/detail choices stay editable until Clear memory.", "Replace") {
                    saveEnteredKey(entered)
                }
            } else saveEnteredKey(entered)
        }
        row.addView(save, LinearLayout.LayoutParams(0, wrap, 1f))
        body.addView(row, fill, wrap)
        refreshKeyState()
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { save.performClick(); true } else false
        }
        dialog.setContentView(body)
        dialog.setOnDismissListener {
            dismissConfirmation(dialog)
            input.text.clear()
            if (dialogs[a] === dialog) dialogs.remove(a)
            if (!accepted) onClosed?.invoke()
        }
        a.showSized(dialog)
        body.requestFocus()
        return dialog
    }

    fun open(a: Activity, onClosed: (() -> Unit)? = null): Dialog? {
        if (a.isFinishing || a.isDestroyed) return null
        if (a !is NvidiaOverlayActivity) NvidiaPhoneTask.clearBinding()
        if (!NvidiaCore.hasKey(a)) return settings(a, { open(a, onClosed) }, onClosed)
        val dialog = a.freshDialog()
        val body = a.shell()
        var keepOpen = false
        var phoneMode = false
        var recording = false
        val voice = NvidiaVoiceSession()
        var pending = false
        var voiceRequest = false
        var permissionDeadline = 0L
        var permissionGranted = false
        var confirmedPhoneAction = false
        var lastAnswer: String? = null
        var generation = 0L
        // Snapshot prior local history once. Current turns are rendered in
        // chronological order from this dialog's bounded UI-only cache, rather
        // than mixing durable history and unsaved responses after every reply.
        var priorHistory = runCatching { NvidiaCore.history(a) }.getOrDefault(JSONArray())
        val sessionTurns = NvidiaVisibleTurns()
        val memoryPrefs = runCatching { NvidiaCore.memoryPreferences(a) }.getOrDefault(NvidiaCore.MemoryPreferences())
        val status = a.text("Ready", 13, muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val input = EditText(a).apply {
            hint = "Message Joy"
            setTextColor(ink); setHintTextColor(muted)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minLines = 1
            maxLines = 4
            filters = arrayOf(android.text.InputFilter.LengthFilter(8000))
            background = a.rounded(canvas, 24, outline)
            minimumHeight = a.dp(48)
            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
            filterTouchesWhenObscured = true
            contentDescription = "Message or phone command"
        }
        lateinit var mic: Button
        lateinit var send: Button
        lateinit var listen: Button
        lateinit var chatTab: Button
        lateinit var phoneTab: Button
        lateinit var clearChat: Button
        lateinit var settingsButton: Button
        lateinit var screenshotButton: Button
        lateinit var voicePill: LinearLayout
        val meter = NvidiaRmsMeter(a)
        val feed = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(4))
        }
        val scroll = ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(feed, fill, wrap)
        }
        val summary = a.text("", 13, quiet).apply {
            background = a.rounded(canvas, 16)
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
        }
        fun actualActive() = dialog.isShowing && dialogs[a] === dialog && !a.isDestroyed && !a.isFinishing
        fun activeAndFocused() = actualActive() && dialog.window?.decorView?.hasWindowFocus() == true
        fun safeAudioForeground() = activeAndFocused() && SkydiveForeground.active == null &&
            a.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            a.getSystemService(PowerManager::class.java)?.isInteractive == true
        fun refreshControls() {
            val voiceActive = voice.active || recording
            mic.text = if (voiceActive) "Stop voice" else "Mic"
            mic.contentDescription = if (voiceActive) "Stop voice conversation" else
                if (phoneMode) "Dictate a phone command for confirmation" else "Start voice conversation, spoken messages sent to NVIDIA"
            send.text = if (pending) "Stop" else if (phoneMode) "Review" else "Send"
            send.isEnabled = pending || (!requestInFlight.get() && !voiceActive)
            mic.isEnabled = voiceActive || (!pending && !requestInFlight.get())
            input.isEnabled = !voiceActive && !pending
            voicePill.visibility = if (voiceActive) View.VISIBLE else View.GONE
            if (!recording && voice.phase != NvidiaVoiceSession.Phase.LISTENING) meter.updateRms(Float.NEGATIVE_INFINITY)
            chatTab.isEnabled = !pending
            phoneTab.isEnabled = !pending
            clearChat.isEnabled = !pending && !phoneMode && !voiceActive
            settingsButton.isEnabled = !pending && !voiceActive
            screenshotButton.isEnabled = !pending
            listen.isEnabled = !pending && !voiceActive && !phoneMode && !lastAnswer.isNullOrBlank()
            chatTab.isSelected = !phoneMode
            phoneTab.isSelected = phoneMode
            for ((b, chosen) in listOf(chatTab to !phoneMode, phoneTab to phoneMode)) {
                b.background = a.rounded(if (chosen) Color.WHITE else tile, 100)
                b.setTextColor(if (chosen) Color.BLACK else ink)
            }
            if (phoneMode) {
                summary.text = "Phone commands · one confirmed action at a time. Say or type a supported action, then confirm it. Sensitive or unsupported actions must be done manually. No screen is sent to NVIDIA in this mode."
                input.hint = "e.g. open YouTube"
            } else {
                val memory = if (memoryPrefs.rememberChat)
                    "Memory on: recent saved chats may accompany new messages." else
                    "Memory off: new chat turns are not saved or reused. Up to 10 recent visible turns stay only in this open chat."
                val prefs = if (memoryPrefs.usePreferences)
                    " Preferences: ${languageLabel(memoryPrefs.language)} · ${detailLabel(memoryPrefs.detail)}." else ""
                summary.text = "NVIDIA text chat · $memory$prefs Tap Mic once for voice. Recognized text is sent to NVIDIA. Audio and screen are not sent. Stop anytime; ends on silence, leaving, or after 10 minutes."
                input.hint = "Message Joy"
            }
        }
        fun bubble(who: String, text: String, user: Boolean, model: String? = null): TextView {
            lateinit var contentText: TextView
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (user) Gravity.END else Gravity.START
                setPadding(0, a.dp(4), 0, a.dp(4))
            }
            val message = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                val width = minOf(a.dp(400), (a.resources.displayMetrics.widthPixels * .72f).toInt())
                setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
                background = a.rounded(if (user) 0xff24394e.toInt() else tile, 20)
                addView(a.text(if (model.isNullOrBlank()) who else "$who · $model", 12,
                    if (user) 0xffb8dcff.toInt() else muted, 600).apply {
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                }, fill, wrap)
                addGap(5)
                contentText = a.text(text, 16, ink, 400).apply {
                    setTextIsSelectable(true)
                    maxWidth = width
                    setLineSpacing(a.dp(3).toFloat(), 1f)
                    breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                }
                addView(contentText, wrap, wrap)
            }
            row.addView(message, LinearLayout.LayoutParams(wrap, wrap))
            feed.addView(row, fill, wrap)
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            return contentText
        }
        fun showHistory() {
            feed.removeAllViews()
            lastAnswer = null
            val records = priorHistory
            if (records.length() == 0 && sessionTurns.isEmpty()) {
                val empty = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(a.dp(10), a.dp(32), a.dp(10), a.dp(24))
                    addView(ImageView(a).apply {
                        setImageResource(R.drawable.cursor)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, a.dp(64), a.dp(64))
                    addGap(12)
                    addView(a.text("What can I help with?", 20, ink, 600).apply {
                        gravity = Gravity.CENTER
                    }, fill, wrap)
                    addGap(4)
                    addView(a.text("Start a chat, or choose Phone task for a confirmed device action.", 14, muted).apply {
                        gravity = Gravity.CENTER
                    }, fill, wrap)
                }
                feed.addView(empty, fill, wrap)
                return
            }
            if (records.length() > 0) {
                feed.addView(a.text(
                    if (memoryPrefs.rememberChat) "Previous local chats · memory enabled" else
                        "Previously saved local chats · not included in new messages while memory is off",
                    12, muted
                ), fill, wrap)
            }
            for (i in 0 until records.length()) {
                val item = records.optJSONObject(i) ?: continue
                val role = item.optString("role")
                val value = item.optString("content")
                if (value.isBlank() || (role != "assistant" && role != "user")) continue
                val user = role == "user"
                if (!user) lastAnswer = value
                bubble(if (user) "You" else "Joy", value, user, item.optString("model").takeIf { it.isNotBlank() })
            }
            if (!sessionTurns.isEmpty()) {
                feed.addView(a.text("Current chat", 12, muted), fill, wrap)
                sessionTurns.snapshot().forEach { turn ->
                    bubble("You", turn.prompt, true)
                    val storage = if (turn.remembered) "Remembered locally"
                        else if (memoryPrefs.rememberChat) "History not confirmed saved" else "Current session only"
                    bubble("Joy", turn.answer, false, listOfNotNull(turn.model, storage).joinToString(" · "))
                    lastAnswer = turn.answer
                }
            }
        }
        fun showPhoneHints() {
            feed.removeAllViews()
            val hints = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(a.dp(14), a.dp(14), a.dp(14), a.dp(14))
                background = a.rounded(tile, 20)
                addView(a.text("Ask Joy to do one thing", 19, ink, 600).apply { isAccessibilityHeading = true })
                addGap(6)
                addView(a.text("Type or dictate a supported command, or say “open” and an exact installed app name. The match is local; the app list is never sent. Review the exact action before confirmation; model suggestions are limited separately.", 14, quiet))
                addGap(10)
                for (example in listOf("Open YouTube", "Home", "Scroll down", "Tap Search")) {
                    addView(a.button(example) { input.setText(example); input.setSelection(input.length()) }, fill, wrap)
                    addGap(6)
                }
            }
            feed.addView(hints, fill, wrap)
        }
        fun stopRequest() {
            if (!pending) return
            generation++
            pending = false
            voiceRequest = false
            NvidiaCore.cancel()
            status.text = "Request stopped"
            if (phoneMode) showPhoneHints() else showHistory()
            refreshControls()
        }
        lateinit var speech: NvidiaSpeech
        lateinit var submitSpokenChat: (String, Long) -> Unit
        lateinit var reviewSpokenCommand: (String) -> Unit
        lateinit var requestScreenshot: () -> Unit
        lateinit var startVoice: () -> Unit
        lateinit var sessionExpires: Runnable
        fun clearPermissionRequest() {
            permissionDeadline = 0L; permissionGranted = false; micCallbacks.remove(a)
        }
        fun stopVoice() {
            val cancelVoiceRequest = voice.active && voiceRequest && pending
            voice.stop()
            recording = false
            main.removeCallbacks(sessionExpires)
            speech.stop()
            meter.updateRms(Float.NEGATIVE_INFINITY)
            if (cancelVoiceRequest) stopRequest()
        }
        sessionExpires = Runnable {
            if (voice.active && actualActive()) {
                stopVoice(); status.text = "Voice conversation ended. Tap Mic to start a new session."
                refreshControls()
            }
        }
        speech = NvidiaSpeech(a,
            onTranscript = { transcript ->
                if (safeAudioForeground()) {
                    if ((voice.active || recording) && LocalScreenshotRequest.isExplicit(transcript)) {
                        requestScreenshot()
                    } else if (voice.active) {
                        val token = voice.ticket
                        val stopWords = setOf("stop voice", "stop listening", "माइक बंद करो", "वॉइस बंद करो")
                        if (transcript.trim().lowercase() in stopWords) {
                            stopVoice(); status.text = "Voice conversation stopped"; refreshControls()
                        } else if (voice.transcript(token)) {
                            submitSpokenChat(transcript, token)
                        }
                    } else if (phoneMode && recording) {
                        recording = false
                        input.setText(transcript); input.setSelection(input.length())
                        status.text = "Voice command ready for review."
                        refreshControls()
                        reviewSpokenCommand(transcript)
                    }
                } else { stopVoice(); refreshControls() }
            },
            onStatus = { value ->
                if (actualActive()) { status.text = value; refreshControls() }
            },
            isForeground = ::safeAudioForeground,
            onRms = { rms ->
                if (actualActive() && (recording || voice.phase == NvidiaVoiceSession.Phase.LISTENING)) meter.updateRms(rms)
            },
            onRecognitionFailure = { reason ->
                stopVoice()
                if (actualActive()) { status.text = reason; refreshControls() }
            })
        startVoice = start@{
            clearPermissionRequest()
            if (!safeAudioForeground() || pending || requestInFlight.get() || voice.active || recording) return@start
            if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return@start
            if (phoneMode) recording = true
            else {
                voice.start() ?: return@start
                main.postDelayed(sessionExpires, 10 * 60_000L)
            }
            status.text = "Listening on this device…"
            refreshControls()
            speech.start()
        }
        fun maybeResumeGrantedMic() {
            if (!permissionGranted) return
            if (SystemClock.uptimeMillis() > permissionDeadline || !actualActive()) {
                clearPermissionRequest(); return
            }
            if (safeAudioForeground()) startVoice()
        }
        fun confirmCommand(command: NvidiaPhoneTask.Command, proposedBy: String? = null) {
            if (!activeAndFocused()) return
            if (SkydiveForeground.active != null) {
                status.text = "Stop the active ChatGPT session before a separate NVIDIA phone action."
                return
            }
            val explanation = (proposedBy?.let { "NVIDIA suggestion ($it):\n" } ?: "") +
                NvidiaPhoneTask.describe(command) +
                "\n\nJoyride will perform only this confirmed action. No screen data will be sent to NVIDIA."
            a.confirm(dialog, "Review phone action", explanation, "Confirm") {
                if (!actualActive() || SkydiveForeground.active != null) {
                    status.text = "Another session is active or the chat closed. No action was taken."
                    return@confirm
                }
                // Release the private window before revalidating the original target.
                stopVoice()
                input.text.clear()
                confirmedPhoneAction = true
                if (a is NvidiaOverlayActivity) a.confirmedPhoneAction = true
                dialog.dismiss()
                if (a is NvidiaOverlayActivity && !a.isFinishing) a.finish()
                main.postDelayed({
                    val result = try {
                        runCatching { NvidiaPhoneTask.execute(a.applicationContext, command) }
                            .getOrElse { "Could not perform the confirmed phone command." }
                    } finally { NvidiaPhoneTask.clearBinding() }
                    Toast.makeText(a.applicationContext, result, Toast.LENGTH_LONG).show()
                }, if (a is NvidiaOverlayActivity) 250L else 80L)
            }
        }
        fun proposeCommand(prompt: String) {
            a.confirm(dialog, "Ask NVIDIA for one step?",
                "Only the text of this request is sent to NVIDIA, not the screen or your saved chat. A suggestion never executes itself; you will review the exact action separately.", "Ask NVIDIA") {
                if (!actualActive() || !phoneMode || SkydiveForeground.active != null) return@confirm
                if (!requestInFlight.compareAndSet(false, true)) {
                    status.text = "A request is still finishing. Try again."
                    return@confirm
                }
                val reservation = NvidiaCore.reserveRequest()
                val ticket = ++generation
                pending = true
                status.text = "Waiting for a one-step suggestion…"
                refreshControls()
                thread(name = "NVIDIA command proposal") {
                    val result = runCatching { NvidiaCore.propose(a.applicationContext, prompt, reservation = reservation) }.getOrNull()
                    requestInFlight.set(false)
                    a.runOnUiThread {
                        if (!actualActive() || ticket != generation) {
                            if (actualActive()) refreshControls()
                            return@runOnUiThread
                        }
                        pending = false
                        refreshControls()
                        if (!activeAndFocused()) {
                            status.text = "Suggestion stopped because Ask AI is not focused."
                            return@runOnUiThread
                        }
                        val command = result?.takeIf { it.ok }?.text?.let(NvidiaPhoneTask::parse)
                        if (command == null) {
                            status.text = result?.takeIf { !it.ok }?.text ?: "No safe single-step action was proposed."
                        } else {
                            status.text = "Suggestion ready. Review the exact action."
                            confirmCommand(command, result.model ?: "one step")
                        }
                    }
                }
            }
        }
        fun reviewCommand(prompt: String) {
            if (SkydiveForeground.active != null) {
                status.text = "Stop the active ChatGPT session before a separate NVIDIA phone action."
                return
            }
            // Only actual user input reaches installed-app matching. A generated proposal
            // uses the fixed local parser above; it never sees the installed-app inventory.
            val command = NvidiaPhoneTask.parse(prompt) ?: NvidiaPhoneTask.parseInstalled(a, prompt)
            if (command != null) confirmCommand(command)
            else if (NvidiaPhoneTask.explicitLauncherName(prompt) != null)
                status.text = "No unique installed launcher matches that exact name. Type its displayed app name or open it manually."
            else proposeCommand(prompt)
        }
        reviewSpokenCommand = ::reviewCommand
        fun submitChat(prompt: String, spokenTicket: Long? = null) {
            if (spokenTicket != null && (!safeAudioForeground() || !voice.active || voice.ticket != spokenTicket ||
                    voice.phase != NvidiaVoiceSession.Phase.WAITING_REPLY)) {
                stopVoice(); refreshControls(); return
            }
            if (!requestInFlight.compareAndSet(false, true)) {
                stopVoice(); status.text = "A request is still finishing. Try again."; refreshControls()
                return
            }
            val reservation = NvidiaCore.reserveRequest()
            val ticket = ++generation
            pending = true
            voiceRequest = spokenTicket != null
            input.text.clear()
            if (sessionTurns.isEmpty() && priorHistory.length() == 0) feed.removeAllViews()
            bubble("You", prompt, true)
            status.text = "Waiting for NVIDIA…"
            refreshControls()
            var partialBubble: TextView? = null
            thread(name = "NVIDIA chat") {
                val result = runCatching {
                    NvidiaCore.chat(a.applicationContext, prompt, reservation = reservation, remember = memoryPrefs.rememberChat,
                        onPartial = { cumulative ->
                            a.runOnUiThread {
                                if (actualActive() && ticket == generation && pending) {
                                    // One genuine pending text bubble, replaced on retry
                                    // or final history rebuild. Never read unfinished text.
                                    if (cumulative.isNotEmpty()) {
                                        val message = partialBubble ?: bubble("Joy", cumulative, false).also { partialBubble = it }
                                        message.text = cumulative
                                        (message.parent as? View)?.visibility = View.VISIBLE
                                        status.text = "Receiving NVIDIA reply…"
                                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                                    } else partialBubble?.let { it.text = ""; (it.parent as? View)?.visibility = View.GONE }
                                }
                            }
                        })
                }.getOrNull()
                requestInFlight.set(false)
                a.runOnUiThread {
                    if (!actualActive() || ticket != generation) {
                        if (actualActive()) refreshControls()
                        return@runOnUiThread
                    }
                    pending = false
                    voiceRequest = false
                    if (result == null || !result.ok) {
                        showHistory()
                        if (spokenTicket != null) stopVoice()
                        status.text = result?.text ?: "Could not get a response. Check your connection, model access and limits."
                        if (input.text.isEmpty()) input.setText(prompt)
                    } else {
                        // Core reports a verified durable write. Keep the actual
                        // returned turn in the visible cache independently of storage.
                        val persisted = result.remembered
                        sessionTurns.add(NvidiaVisibleTurn(prompt, result.text, result.model, persisted))
                        showHistory()
                        lastAnswer = result.text
                        status.text = (result.model?.let { "Answered by $it" } ?: "Reply received") +
                            when {
                                persisted -> " · remembered locally"
                                memoryPrefs.rememberChat -> " · history not confirmed saved"
                                else -> " · current chat only"
                            }
                        if (spokenTicket != null) {
                            if (safeAudioForeground() && voice.reply(spokenTicket)) {
                                speech.speak(result.text) { completed ->
                                    if (completed && safeAudioForeground() && voice.spoken(spokenTicket)) {
                                        status.text = "Ready for your next voice message…"
                                        refreshControls()
                                        // Avoid echo and re-check new turn token before opening mic again.
                                        val nextTicket = voice.ticket
                                        main.postDelayed({
                                            if (safeAudioForeground() && voice.isListening(nextTicket)) speech.start()
                                            else if (voice.isListening(nextTicket)) { stopVoice(); refreshControls() }
                                        }, 200L)
                                    } else if (voice.ticket == spokenTicket && voice.active) {
                                        stopVoice(); status.text = "Voice conversation ended. Reply is available as text."
                                        refreshControls()
                                    }
                                }
                            } else { stopVoice(); status.text = "Voice stopped. Reply is available as text." }
                        }
                    }
                    refreshControls()
                }
            }
        }
        submitSpokenChat = { prompt, token -> submitChat(prompt, token) }
        requestScreenshot = capture@{
            if (!activeAndFocused() || pending || SkydiveForeground.active != null) return@capture
            clearPermissionRequest(); stopVoice()
            status.text = "Opening Android screen capture consent…"
            refreshControls()
            status.text = if (LocalScreenshotActivity.open(a))
                "Screen capture uses separate Android consent. Chat and voice remain available."
            else "Could not open screen capture. Chat and voice remain available."
            refreshControls()
        }
        fun sendMessage() {
            if (pending) { stopVoice(); stopRequest(); refreshControls(); return }
            val prompt = input.text.toString().trim()
            if (prompt.isEmpty()) { status.text = "Enter a message first."; return }
            if (LocalScreenshotRequest.isExplicit(prompt)) { requestScreenshot(); return }
            stopVoice()
            if (phoneMode) reviewCommand(prompt) else submitChat(prompt)
        }
        body.addView(a.header("Ask AI", "NVIDIA NIM · Joyride") { dialog.dismiss() }, fill, wrap)
        body.addGap(10)
        val modes = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        chatTab = a.button("Chat") {
            if (!pending) { clearPermissionRequest(); stopVoice(); phoneMode = false; showHistory(); status.text = "Ready"; refreshControls() }
        }
        phoneTab = a.button("Phone task") {
            if (!pending) { clearPermissionRequest(); stopVoice(); phoneMode = true; showPhoneHints(); status.text = "Review a phone action"; refreshControls() }
        }
        modes.addView(chatTab, LinearLayout.LayoutParams(0, wrap, 1f))
        modes.addView(Space(a), LinearLayout.LayoutParams(a.dp(6), a.dp(1)))
        modes.addView(phoneTab, LinearLayout.LayoutParams(0, wrap, 1f))
        body.addView(modes, fill, wrap)
        body.addGap(8)
        body.addView(summary, fill, wrap)
        body.addGap(8)
        body.addView(scroll, LinearLayout.LayoutParams(fill, 0, 1f))
        body.addGap(6)
        body.addView(status, fill, wrap)
        body.addGap(6)
        body.addView(input, fill, wrap)
        body.addGap(8)
        // The stock Joyride voice pill, recreated using real on-device microphone
        // RMS only. The five blue bars reflect the same real level, not invented
        // spectral bands; the red square actually stops this recognizer/TTS.
        voicePill = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = a.rounded(0xff121316.toInt(), 100, outline)
            setPadding(a.dp(16), 0, a.dp(8), 0)
            minimumHeight = a.dp(56)
            addView(meter, LinearLayout.LayoutParams(a.dp(54), a.dp(32)))
            addView(Space(a), LinearLayout.LayoutParams(a.dp(12), a.dp(1)))
            addView(View(a).apply { setBackgroundColor(0x66ffffff) }, LinearLayout.LayoutParams(a.dp(1), a.dp(24)))
            addView(FrameLayout(a).apply {
                contentDescription = "Stop voice conversation"
                isFocusable = true
                isClickable = true
                filterTouchesWhenObscured = true
                addView(View(a).apply {
                    background = a.rounded(0xffff5159.toInt(), 6)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(a.dp(18), a.dp(18), Gravity.CENTER))
                setOnClickListener {
                    stopVoice()
                    status.text = "Voice conversation stopped"
                    refreshControls()
                }
            }, LinearLayout.LayoutParams(a.dp(48), a.dp(48)))
            visibility = View.GONE
        }
        body.addView(voicePill, LinearLayout.LayoutParams(wrap, wrap).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val compose = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        mic = a.button("Mic") {
            if (voice.active || recording) { clearPermissionRequest(); stopVoice(); status.text = "Voice conversation stopped"; refreshControls() }
            else if (!safeAudioForeground()) status.text = "Return to Joyride and stop any ChatGPT session first."
            else if (input.text.isNotBlank()) status.text = "Send or clear your typed draft before starting voice."
            else if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                clearPermissionRequest()
                permissionDeadline = SystemClock.uptimeMillis() + 20_000
                micCallbacks[a] = { granted ->
                    if (granted && actualActive() && SystemClock.uptimeMillis() <= permissionDeadline) {
                        permissionGranted = true
                        maybeResumeGrantedMic()
                    } else {
                        clearPermissionRequest()
                        if (actualActive()) status.text = "Microphone not enabled. You can type or tap Mic again."
                    }
                }
                status.text = "Allow microphone access to start this voice session."
                a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), micPermission)
            } else startVoice()
        }
        listen = a.button("Read aloud") {
            if (SkydiveForeground.active != null) status.text = "Stop the ChatGPT voice session first."
            else lastAnswer?.let { speech.speak(it) }
        }
        send = a.button("Send", accent = true, action = ::sendMessage)
        compose.addView(mic, LinearLayout.LayoutParams(0, wrap, .85f))
        compose.addView(Space(a), LinearLayout.LayoutParams(a.dp(6), a.dp(1)))
        compose.addView(listen, LinearLayout.LayoutParams(0, wrap, 1.1f))
        compose.addView(Space(a), LinearLayout.LayoutParams(a.dp(6), a.dp(1)))
        compose.addView(send, LinearLayout.LayoutParams(0, wrap, 1.1f))
        body.addView(compose, fill, wrap)
        body.addGap(8)
        val tools = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        settingsButton = a.button("Settings") {
            keepOpen = true
            dialog.dismiss()
            settings(a, onConnected = { open(a, onClosed) }, onClosed = {
                if (NvidiaCore.hasKey(a)) open(a, onClosed) else onClosed?.invoke()
            })
        }
        clearChat = a.button("Clear history") {
            a.confirm(dialog, "Clear local chat history?",
                "Remove visible and saved local chat turns from this device. This does not delete messages already sent to NVIDIA or guarantee erasure from device backups or storage hardware. API key and response preferences stay saved.", "Clear") {
                clearPermissionRequest()
                stopVoice()
                generation++
                retireOtherDialogs(a)
                NvidiaCore.cancel()
                sessionTurns.clear()
                lastAnswer = null
                input.text.clear()
                try {
                    NvidiaCore.clearHistory(a)
                    priorHistory = JSONArray()
                    showHistory()
                    status.text = "Local chat history cleared; NVIDIA data is not deleted."
                } catch (issue: NvidiaCore.MemoryIssue) {
                    priorHistory = runCatching { NvidiaCore.history(a) }.getOrDefault(JSONArray())
                    showHistory()
                    status.text = issue.message ?: "Could not confirm complete local history removal."
                } catch (_: Exception) {
                    priorHistory = runCatching { NvidiaCore.history(a) }.getOrDefault(JSONArray())
                    showHistory()
                    status.text = "Visible chat cleared. Could not clear all saved local history; retry."
                }
                refreshControls()
            }
        }
        tools.addView(settingsButton, LinearLayout.LayoutParams(0, wrap, 1f))
        tools.addView(Space(a), LinearLayout.LayoutParams(a.dp(6), a.dp(1)))
        tools.addView(clearChat, LinearLayout.LayoutParams(0, wrap, 1f))
        tools.addView(Space(a), LinearLayout.LayoutParams(a.dp(6), a.dp(1)))
        screenshotButton = a.button("Screenshot", action = requestScreenshot).apply {
            contentDescription = "Take screenshot, requires Android consent"
        }
        tools.addView(screenshotButton, LinearLayout.LayoutParams(0, wrap, 1f))
        body.addView(tools, fill, wrap)
        showHistory()
        refreshControls()
        // If a previous cancelled request is still unwinding, the new dialog
        // remains disabled only until that real request ends.
        val awaitPrevious = object : Runnable {
            override fun run() {
                if (!actualActive() || pending) return
                refreshControls()
                if (requestInFlight.get()) main.postDelayed(this, 160L)
                else if (status.text == "Finishing previous request…") status.text = "Ready"
            }
        }
        if (requestInFlight.get()) status.text = "Finishing previous request…"
        dialog.setContentView(body)
        // Stop recognizer/TTS when the Activity truly backgrounds or closes. Permission
        // requests are user-driven; after permission the user must tap Mic again.
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(activity: Activity) {
                if (activity === a) {
                    val wasVoice = voice.active || recording
                    if (phoneMode && pending) stopRequest()
                    stopVoice()
                    if (wasVoice) status.text = "Voice conversation stopped while away."
                    refreshControls()
                }
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (activity === a) dialog.dismiss()
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                if (activity === a) { clearPermissionRequest(); stopVoice() }
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        }
        a.application.registerActivityLifecycleCallbacks(callbacks)
        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) {
                val wasVoice = voice.active || recording
                if (phoneMode && pending) stopRequest()
                stopVoice()
                if (wasVoice) status.text = "Voice conversation stopped while away."
                refreshControls()
            } else maybeResumeGrantedMic()
        }
        dialog.setOnDismissListener {
            dismissConfirmation(dialog)
            clearPermissionRequest()
            voice.stop()
            sessionTurns.clear()
            priorHistory = JSONArray()
            lastAnswer = null
            main.removeCallbacks(sessionExpires)
            main.removeCallbacks(awaitPrevious)
            dialog.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
            if (pending) {
                generation++
                pending = false
                NvidiaCore.cancel()
            }
            speech.close()
            a.application.unregisterActivityLifecycleCallbacks(callbacks)
            if (dialogs[a] === dialog) dialogs.remove(a)
            if (!confirmedPhoneAction && !keepOpen) NvidiaPhoneTask.clearBinding()
            if (!keepOpen) onClosed?.invoke()
        }
        a.showSized(dialog, chat = true)
        dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        if (requestInFlight.get()) main.post(awaitPrevious)
        body.requestFocus()
        return dialog
    }
}

/**
 * Real level-only meter, styled like Joyride's blue voice pill. Android's local
 * recognizer supplies RMS dB, not PCM bins, so use the existing spring with
 * the same actual level in every bar. Animates only while that level moves.
 */
private class NvidiaRmsMeter(context: Context) : View(context) {
    private val spring = VoiceBars()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff459dff.toInt() }
    private var realLevel = 0f
    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    fun updateRms(db: Float) {
        realLevel = if (db.isFinite()) ((db + 5f) / 15f).coerceIn(0f, 1f) else 0f
        val now = SystemClock.uptimeMillis()
        spring.level(DoubleArray(5) { realLevel.toDouble() }, now)
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val moving = spring.advance(SystemClock.uptimeMillis())
        val animated = ValueAnimator.areAnimatorsEnabled()
        val barWidth = context.dp(4).toFloat()
        val gap = context.dp(3).toFloat()
        val total = barWidth * 5 + gap * 4
        val start = (width - total) / 2f
        for (i in 0 until 5) {
            val value = if (animated) spring.heights[i].coerceIn(0f, 1f) else realLevel
            val barHeight = context.dp(5) + value * context.dp(20)
            val left = start + i * (barWidth + gap)
            val top = (height - barHeight) / 2f
            canvas.drawRoundRect(left, top, left + barWidth, top + barHeight,
                barWidth / 2f, barWidth / 2f, paint)
        }
        if (animated && moving && isShown) postInvalidateOnAnimation()
    }
}

/** Bounded, dialog-owned display cache, never supplied to the transport or written to storage. */
internal data class NvidiaVisibleTurn(val prompt: String, val answer: String, val model: String?, val remembered: Boolean)
internal class NvidiaVisibleTurns(private val maxTurns: Int = 10, private val maxChars: Int = 80_000) {
    private val turns = ArrayDeque<NvidiaVisibleTurn>()
    fun isEmpty() = turns.isEmpty()
    fun snapshot(): List<NvidiaVisibleTurn> = turns.toList()
    fun add(turn: NvidiaVisibleTurn) {
        turns.addLast(turn)
        // Always keep the latest actual reply even if it alone exceeds the soft
        // display limit. Earlier turns are evicted first.
        while (turns.size > maxTurns ||
            (turns.size > 1 && turns.sumOf { it.prompt.length + it.answer.length } > maxChars))
            turns.removeFirst()
    }
    fun clear() = turns.clear()
}
