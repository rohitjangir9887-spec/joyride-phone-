package inc.`fun`.joyride

import android.app.Dialog
import android.content.Context
import android.view.MenuItem
import android.view.inspector.WindowInspector
import android.widget.ListView
import org.junit.Assume.assumeFalse
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Switch
import android.widget.Spinner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Native provider controls. Test key is synthetic and never used in a network request. */
class NvidiaNativeUiTest {
    private fun View.all(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).all() } else emptyList()
    private fun Dialog.views(): List<View> = requireNotNull(window).decorView.all()
    private fun Dialog.button(label: String) = views().filterIsInstance<Button>()
        .single { it.text.toString() == label }
    private fun Dialog.hasText(label: String) = views().filterIsInstance<TextView>()
        .any { it.text.toString().contains(label, ignoreCase = true) }

    // Optional evidence comes from actual native dialog View.draw, not generated art.
    // Secure FLAG remains enabled. Capture only empty/synthetic test data.
    private fun screenshot(name: String, dialog: Dialog) {
        val driver = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("nimEvidence") != "true") return
        require(name in setOf("settings", "chat", "phone-task"))
        driver.waitForIdleSync()
        lateinit var bitmap: Bitmap
        driver.runOnMainSync {
            val view = requireNotNull(dialog.window).decorView
            check(view.width > 0 && view.height > 0)
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
        }
        // No shell/pipe or screenshot of other apps. On the CI-only debug build
        // adb exec-out run-as can read these three synthetic view renders.
        val directory = File(driver.targetContext.cacheDir, "joyride-nim-previews")
        check(directory.isDirectory || directory.mkdirs())
        try {
            File(directory, "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun secureDirectSaveMaskedSettingsChatAndPhoneModes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val micPermission = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
        val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
        val originalSetup = setup.all
        // Never erase an existing account or history on a developer's physical device.
        // Inspect raw preference presence too: inaccessible/decryption-failed
        // real data must not be mistaken for an empty account.
        assumeFalse(context.getSharedPreferences("account", Context.MODE_PRIVATE).contains("session"))
        assumeFalse(context.getSharedPreferences("nvidia_secure", Context.MODE_PRIVATE).all.isNotEmpty())
        assumeFalse(NvidiaCore.hasKey(context))
        assumeFalse(NvidiaCore.history(context).length() != 0)
        assumeFalse(NvidiaFloatingShortcut.enabled(context))
        NvidiaCore.clearKey(context)
        NvidiaFloatingShortcut.setEnabled(context, false)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var settings: Dialog
                scenario.onActivity { activity ->
                    settings = requireNotNull(NvidiaChatUi.settings(activity))
                    val field = settings.views().filterIsInstance<EditText>().single()
                    assertTrue(field.transformationMethod is PasswordTransformationMethod)
                    assertTrue(field.text.isEmpty())
                    assertNotEquals(0, settings.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
                    assertTrue(settings.hasText("No key saved"))
                    assertFalse(NvidiaFloatingShortcut.enabled(activity))
                }
                screenshot("settings", settings)
                scenario.onActivity { activity ->
                    val field = settings.views().filterIsInstance<EditText>().single()
                    field.setText("nvapi-synthetic-native-ui-test-only-0000")
                    settings.button("Save key").performClick()
                    assertTrue(NvidiaCore.hasKey(activity))
                    assertFalse(settings.isShowing)
                    settings = requireNotNull(NvidiaChatUi.settings(activity))
                    assertTrue(settings.hasText("Key saved securely"))
                    assertTrue(settings.views().filterIsInstance<EditText>().single().text.isEmpty())
                    assertTrue(settings.hasText("clears remembered chat"))
                    assertTrue(settings.hasText("five seconds"))
                    assertTrue(settings.hasText("A tap does nothing"))
                    assertTrue(settings.hasText("Both options are off by default"))
                    assertTrue(settings.hasText("Clear local memory does not remove your API key"))
                    val remember = settings.views().filterIsInstance<Switch>()
                        .single { it.text == "Remember chat history" }
                    val preferences = settings.views().filterIsInstance<Switch>()
                        .single { it.text == "Use response preferences" }
                    assertFalse(remember.isChecked)
                    assertFalse(preferences.isChecked)
                    assertFalse(settings.button("Save memory settings").isEnabled)
                    assertEquals(NvidiaCore.MemoryPreferences(), NvidiaCore.memoryPreferences(activity))
                    // Draft changes are not written or transmitted until explicit Save.
                    remember.isChecked = true
                    assertFalse(NvidiaCore.memoryPreferences(activity).rememberChat)
                    remember.isChecked = false
                    preferences.isChecked = true
                    assertTrue(settings.button("Save memory settings").isEnabled)
                    assertFalse(NvidiaCore.memoryPreferences(activity).usePreferences)
                    val language = settings.views().filterIsInstance<Spinner>()
                        .single { it.contentDescription == "Reply language" }
                    val detail = settings.views().filterIsInstance<Spinner>()
                        .single { it.contentDescription == "Reply detail" }
                    language.setSelection(NvidiaCore.MemoryLanguage.HINDI.ordinal)
                    detail.setSelection(NvidiaCore.MemoryDetail.CONCISE.ordinal)
                }
                // Native Spinner selection can be applied during the next layout.
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals(NvidiaCore.MemoryLanguage.HINDI.ordinal,
                        settings.views().filterIsInstance<Spinner>().single { it.contentDescription == "Reply language" }.selectedItemPosition)
                    assertEquals(NvidiaCore.MemoryDetail.CONCISE.ordinal,
                        settings.views().filterIsInstance<Spinner>().single { it.contentDescription == "Reply detail" }.selectedItemPosition)
                    settings.button("Save memory settings").performClick()
                    assertEquals(NvidiaCore.MemoryPreferences(
                        rememberChat = false, usePreferences = true,
                        language = NvidiaCore.MemoryLanguage.HINDI, detail = NvidiaCore.MemoryDetail.CONCISE
                    ), NvidiaCore.memoryPreferences(activity))
                    assertFalse(settings.button("Save memory settings").isEnabled)
                    assertTrue(settings.button("Clear memory").isEnabled)
                    settings.views().filterIsInstance<Switch>().single { it.text == "Remember chat history" }.isChecked = true
                    settings.button("Save memory settings").performClick()
                    // Confirmation required before any previous saved chats become eligible.
                    assertFalse(NvidiaCore.memoryPreferences(activity).rememberChat)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val confirm = WindowInspector.getGlobalWindowViews().flatMap { it.all() }
                        .filterIsInstance<Button>().single { it.isShown && it.id == android.R.id.button1 && it.text == "Enable memory" }
                    assertTrue(confirm.performClick())
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue(NvidiaCore.memoryPreferences(activity).rememberChat)
                    settings.views().filterIsInstance<Switch>().single { it.text == "Remember chat history" }.isChecked = false
                    settings.button("Save memory settings").performClick()
                    assertFalse(NvidiaCore.memoryPreferences(activity).rememberChat)
                    assertTrue(NvidiaCore.memoryPreferences(activity).usePreferences)
                    settings.dismiss()
                }
                // Reproduce Stop before the asynchronous worker begins, using
                // only a synthetic key. A cancelled reservation cannot submit
                // to the transport or write remembered chat.
                val staleChat = NvidiaCore.reserveRequest()
                NvidiaCore.cancel()
                assertFalse(NvidiaCore.chat(context, "synthetic stopped request", reservation = staleChat).ok)
                val staleProposal = NvidiaCore.reserveRequest()
                NvidiaCore.cancel()
                assertFalse(NvidiaCore.propose(context, "synthetic stopped proposal", reservation = staleProposal).ok)
                assertEquals(0, NvidiaCore.history(context).length())
                lateinit var chat: Dialog
                scenario.onActivity { activity ->
                    chat = requireNotNull(NvidiaChatUi.open(activity))
                    assertNotEquals(0, chat.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
                    assertTrue(chat.hasText("NVIDIA text chat"))
                    assertTrue(chat.button("Chat").isSelected)
                    assertTrue(chat.button("Mic").isEnabled)
                    assertTrue(chat.hasText("Tap Mic once"))
                    assertTrue(chat.hasText("Memory off"))
                    assertTrue(chat.hasText("Hindi (हिन्दी) · Concise"))
                    assertTrue(chat.hasText("Audio and screen are not sent"))
                    assertTrue(chat.button("Screenshot").isEnabled)
                    assertFalse(chat.views().any { it.contentDescription == "Stop voice conversation" && it.isShown })
                    assertFalse(chat.button("Read aloud").isEnabled)
                    assertTrue(chat.button("Send").isEnabled)
                    assertFalse(NvidiaFloatingShortcut.enabled(activity))
                }
                screenshot("chat", chat)
                scenario.onActivity {
                    chat.button("Phone task").performClick()
                    assertTrue(chat.button("Phone task").isSelected)
                    assertTrue(chat.hasText("one confirmed action"))
                    assertTrue(chat.button("Review").isEnabled)
                    assertTrue(chat.views().filterIsInstance<EditText>().single().text.isEmpty())
                    // This visible example action edits only the draft. The test deliberately
                    // does not confirm a real device action or send an NVIDIA request.
                    chat.button("Open YouTube").performClick()
                    assertEquals("Open YouTube", chat.views().filterIsInstance<EditText>().single().text.toString())
                    assertFalse(chat.button("Read aloud").isEnabled)
                }
                screenshot("phone-task", chat)
                scenario.onActivity {
                    chat.dismiss()
                    assertFalse(chat.isShowing)
                    assertEquals(micPermission, context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO))
                    assertNull(inc.`fun`.joyride.skydive.SkydiveForeground.active)
                }
                scenario.onActivity { activity ->
                    settings = requireNotNull(NvidiaChatUi.settings(activity))
                    settings.button("Clear memory").performClick()
                    assertTrue(NvidiaCore.memoryPreferences(activity).usePreferences)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val nodes = WindowInspector.getGlobalWindowViews().flatMap { it.all() }
                    assertTrue(nodes.filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString().contains("does not delete messages already sent to NVIDIA")
                    })
                    val confirm = nodes.filterIsInstance<Button>().single {
                        it.isShown && it.id == android.R.id.button1 && it.text == "Clear memory"
                    }
                    assertTrue(confirm.performClick())
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals(NvidiaCore.MemoryPreferences(), NvidiaCore.memoryPreferences(activity))
                    assertEquals(0, NvidiaCore.history(activity).length())
                    assertTrue(NvidiaCore.hasKey(activity)) // local memory erase preserves the credential
                    assertFalse(settings.button("Save memory settings").isEnabled)
                    settings.dismiss()
                }
            }
        } finally {
            NvidiaFloatingShortcut.setEnabled(context, false)
            NvidiaCore.clearMemory(context)
            NvidiaCore.clearKey(context)
            val editor = setup.edit()
            for (name in listOf("welcomed", "finished", "widget_offer")) {
                editor.remove(name); (originalSetup[name] as? Boolean)?.let { editor.putBoolean(name, it) }
            }
            editor.remove("provider")
            (originalSetup["provider"] as? String)?.let { editor.putString("provider", it) }
            editor.commit()
        }
    }
    @Test fun explicitNvidiaChoiceEntersOriginalHomeAndPersistsWithoutChatGPTLogin() {
        val driver = InstrumentationRegistry.getInstrumentation()
        val context = driver.targetContext
        val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
        val account = context.getSharedPreferences("account", Context.MODE_PRIVATE)
        assumeFalse(account.contains("session"))
        // Inspect raw preference presence too: inaccessible/decryption-failed
        // real data must not be mistaken for an empty account.
        assumeFalse(context.getSharedPreferences("account", Context.MODE_PRIVATE).contains("session"))
        assumeFalse(context.getSharedPreferences("nvidia_secure", Context.MODE_PRIVATE).all.isNotEmpty())
        assumeFalse(NvidiaCore.hasKey(context))
        assumeFalse(NvidiaCore.history(context).length() != 0)
        assumeFalse(NvidiaFloatingShortcut.enabled(context))
        val saved = setup.all
        try {
            setup.edit().putBoolean("welcomed", true).putBoolean("finished", false)
                .putString("provider", "chatgpt").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val option = activity.window.decorView.all().filterIsInstance<TextView>()
                        .single { it.isShown && it.text.toString() == "Continue with NVIDIA NIM" }
                    option.performClick()
                    assertTrue(NvidiaChatUi.isOpen(activity))
                }
                driver.waitForIdleSync()
                scenario.onActivity { activity ->
                    val nodes = WindowInspector.getGlobalWindowViews().flatMap { it.all() }
                    val field = nodes.filterIsInstance<EditText>().single { it.isShown && it.hint == "Paste NVIDIA API key" }
                    field.setText("nvapi-synthetic-provider-mode-test-only-0000")
                    nodes.filterIsInstance<Button>().single { it.isShown && it.text == "Save key" }.performClick()
                    assertEquals("nvidia", setup.getString("provider", null))
                    assertFalse(account.contains("session"))
                    assertTrue(activity.window.decorView.all().any { it is inc.`fun`.joyride.art.HomeView && it.isShown })
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertTrue(activity.window.decorView.all().any { it is inc.`fun`.joyride.art.HomeView && it.isShown })
                    assertTrue(activity.window.decorView.all().filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString().contains("NVIDIA NIM · Key saved")
                    })
                    val start = activity.window.decorView.all().filterIsInstance<Button>()
                        .single { it.isShown && it.text == "Start" }
                    start.performClick()
                    assertTrue(NvidiaChatUi.isOpen(activity))
                    assertNull(inc.`fun`.joyride.skydive.SkydiveForeground.active)
                    NvidiaChatUi.close(activity)
                    activity.window.decorView.all().single {
                        it.isShown && it.contentDescription == "More options"
                    }.performClick()
                }
                driver.waitForIdleSync()
                scenario.onActivity { activity ->
                    val menu = WindowInspector.getGlobalWindowViews().flatMap { it.all() }
                        .filterIsInstance<ListView>().single { it.isShown }
                    val row = (0 until menu.count).single {
                        (menu.getItemAtPosition(it) as MenuItem).title == "Switch to ChatGPT"
                    }
                    menu.performItemClick(menu.getChildAt(row), row, menu.getItemIdAtPosition(row))
                    assertEquals("chatgpt", setup.getString("provider", null))
                    assertFalse(account.contains("session"))
                    assertTrue(activity.window.decorView.all().filterIsInstance<Button>().any {
                        it.isShown && it.text.toString() == "Sign in with ChatGPT"
                    })
                }
            }
        } finally {
            NvidiaCore.clearMemory(context)
            NvidiaCore.clearKey(context)
            NvidiaFloatingShortcut.setEnabled(context, false)
            val editor = setup.edit()
            for (key in listOf("welcomed", "finished", "widget_offer")) {
                editor.remove(key)
                (saved[key] as? Boolean)?.let { editor.putBoolean(key, it) }
            }
            editor.remove("provider")
            (saved["provider"] as? String)?.let { editor.putString("provider", it) }
            editor.commit()
        }
    }

}
