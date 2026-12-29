package inc.`fun`.joyride

import android.Manifest
import android.app.UiAutomation
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Real system permission UI on an isolated CI emulator. Never accept projection or inspect private data. */
class LocalScreenshotConsentTest {
    private fun View.all(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).all() } else emptyList()

    private fun writeEvidence(dir: File, name: String, image: Bitmap) {
        require(name in setOf("screenshot-consent", "screenshot-denied"))
        check(dir.isDirectory || dir.mkdirs())
        try {
            File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }

    @Test fun screenConsentDeniedNeverCaptures() {
        val driver = InstrumentationRegistry.getInstrumentation()
        val evidence = InstrumentationRegistry.getArguments().getString("nimEvidence") == "true"
        val emulator = Build.FINGERPRINT.contains("generic", true) || Build.MODEL.contains("sdk", true) ||
            Build.HARDWARE.contains("ranchu", true) || Build.HARDWARE.contains("goldfish", true)
        // This exercise is only intended for explicitly requested CI evidence on a synthetic emulator.
        assumeTrue(evidence && emulator)
        val context = driver.targetContext
        assumeTrue(!context.getSharedPreferences("account", android.content.Context.MODE_PRIVATE).contains("session"))
        assumeTrue(LocalScreenshotFiles.latest(context) == null)
        val oldPermission = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val ui = driver.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val folder = File(context.cacheDir, "joyride-nim-previews")
        try {
            if (!oldPermission) ui.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            ActivityScenario.launch(LocalScreenshotActivity::class.java).use { scenario ->
                driver.waitForIdleSync()
                var focused = false
                val focusDeadline = SystemClock.elapsedRealtime() + 5_000
                while (!focused && SystemClock.elapsedRealtime() < focusDeadline) {
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused) SystemClock.sleep(100)
                }
                assertTrue("Screenshot entry did not gain window focus", focused)
                scenario.onActivity { activity ->
                    assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
                    val choose = activity.window.decorView.all().filterIsInstance<Button>()
                        .single { it.text.toString() == "Choose app or screen (Android permission)" }
                    assertTrue(choose.performClick())
                }
                val deadline = SystemClock.elapsedRealtime() + 12_000
                var seen = false
                while (SystemClock.elapsedRealtime() < deadline && !seen) {
                    val root = runCatching { ui.rootInActiveWindow }.getOrNull()
                    val packageName = root?.packageName?.toString()
                    if (packageName != null && packageName != context.packageName &&
                        (packageName.contains("systemui", ignoreCase = true) || packageName.contains("permissioncontroller", ignoreCase = true))) {
                        seen = true
                    } else SystemClock.sleep(150)
                }
                assertTrue("Actual Android MediaProjection permission surface was not visible", seen)
                assertEquals(LocalCapturePhase.AWAITING_CONSENT, LocalScreenshotSession.gate.state?.phase)
                val consentImage = requireNotNull(ui.takeScreenshot()) { "Could not capture the actual synthetic Android consent UI" }
                writeEvidence(folder, "screenshot-consent", consentImage)
                // Never tap Share/Start. Explicitly deny via system Back.
                val now = SystemClock.uptimeMillis()
                ui.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
                ui.injectInputEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
                val cancelDeadline = SystemClock.elapsedRealtime() + 10_000
                while (LocalScreenshotSession.gate.state?.phase != LocalCapturePhase.CANCELLED &&
                    SystemClock.elapsedRealtime() < cancelDeadline) SystemClock.sleep(100)
                assertEquals(LocalCapturePhase.CANCELLED, LocalScreenshotSession.gate.state?.phase)
                assertNull("Nothing may be captured after denial", LocalScreenshotFiles.latest(context))
                driver.waitForIdleSync()
                scenario.onActivity { activity ->
                    val v = activity.window.decorView
                    val bm = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                    v.draw(Canvas(bm))
                    writeEvidence(folder, "screenshot-denied", bm)
                }
            }
        } finally {
            if (!oldPermission) runCatching { ui.revokeRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS) }
        }
    }
}
