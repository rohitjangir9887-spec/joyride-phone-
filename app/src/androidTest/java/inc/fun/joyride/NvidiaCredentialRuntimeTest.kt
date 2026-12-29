package inc.`fun`.joyride

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.KeyStore
import java.security.MessageDigest

/** Disposable synthetic credentials only. Never invokes hosted inference. */
class NvidiaCredentialRuntimeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val vault get() = context.getSharedPreferences("nvidia_secure", Context.MODE_PRIVATE)
    private val setup get() = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val synthetic = "nvapi-synthetic-relaunch-test-only-0000"
    private val alias = "joyride_nvidia_key_v1"
    private val marker get() = context.getSharedPreferences("synthetic_nvidia_cold_test", Context.MODE_PRIVATE)
    private fun ciphertextDigest(): String? = vault.getString("key", null)?.let {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) }
    }
    private fun isolated() {
        assumeFalse(vault.contains("key") || vault.contains("chat_history"))
        assumeFalse(context.getSharedPreferences("account", Context.MODE_PRIVATE).contains("session"))
    }
    private inline fun preservedSettings(body: () -> Unit) {
        isolated()
        val original = setup.getString("provider", null)
        val welcomed = if (setup.contains("welcomed")) setup.getBoolean("welcomed", false) else null
        try { body() } finally {
            NvidiaCore.clearKey(context)
            val edit = setup.edit()
            if (original == null) edit.remove("provider") else edit.putString("provider", original)
            if (welcomed == null) edit.remove("welcomed") else edit.putBoolean("welcomed", welcomed)
            check(edit.commit())
        }
    }
    @Test fun directSaveAndProviderSwitchPreserveEncryptedCredential() = preservedSettings {
        assertEquals(NvidiaCore.KeyState.MISSING, NvidiaCore.keyState(context))
        NvidiaCore.saveKey(context, synthetic)
        val ciphertext = requireNotNull(vault.getString("key", null))
        assertFalse(ciphertext.contains(synthetic))
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertTrue(NvidiaCore.isNvidiaSelected(context))
        assertEquals("nvidia", setup.getString("provider", null))
        assertTrue(NvidiaCore.selectProvider(context, false))
        assertFalse(NvidiaCore.isNvidiaSelected(context))
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertEquals(ciphertext, vault.getString("key", null))
        assertTrue(NvidiaCore.selectProvider(context, true))
        assertTrue(NvidiaCore.isNvidiaSelected(context))
        assertEquals(ciphertext, vault.getString("key", null))
        // Older direct-key saves lacked an explicit mode.
        check(setup.edit().remove("provider").commit())
        assertTrue(NvidiaCore.isNvidiaSelected(context))
    }
    @Test fun absentAliasPreservesEncryptedKeyAndNeverCreatesAnAliasOnRead() = preservedSettings {
        NvidiaCore.saveKey(context, synthetic)
        val encrypted = requireNotNull(vault.getString("key", null))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        assertEquals(NvidiaCore.KeyState.UNREADABLE, NvidiaCore.keyState(context))
        assertFalse(NvidiaCore.hasKey(context))
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
        assertEquals(encrypted, vault.getString("key", null))
        val reservation = NvidiaCore.reserveRequest()
        val result = NvidiaCore.chat(context, "synthetic never transmit", reservation = reservation)
        assertFalse(result.ok)
        assertTrue(result.text.contains("cannot be unlocked"))
        assertEquals(encrypted, vault.getString("key", null))
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
        // Only an explicitly replaced key may recover a missing alias.
        NvidiaCore.saveKey(context, synthetic + "-replacement")
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertNotEquals(encrypted, vault.getString("key", null))
    }
    // Run separately with a force-stop of the target process between the two methods.
    @Test fun writeSyntheticForColdRestart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("joyrideColdKey") == "write")
        isolated()
        NvidiaCore.saveKey(context, synthetic)
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertTrue(NvidiaCore.isNvidiaSelected(context))
        check(marker.edit().putString("syntheticCiphertext", requireNotNull(ciphertextDigest())).commit())
    }
    @Test fun verifySyntheticAfterColdRestart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("joyrideColdKey") == "verify")
        assertFalse(context.getSharedPreferences("account", Context.MODE_PRIVATE).contains("session"))
        val expected = marker.getString("syntheticCiphertext", null)
        assumeTrue(expected != null && expected == ciphertextDigest())
        try {
            assertTrue(vault.contains("key"))
            assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
            assertTrue(NvidiaCore.isNvidiaSelected(context))
            assertEquals("nvidia", setup.getString("provider", null))
            assertTrue(NvidiaCore.selectProvider(context, false))
            assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
            assertTrue(NvidiaCore.selectProvider(context, true))
        } finally {
            NvidiaCore.clearKey(context)
            check(marker.edit().clear().commit())
            check(setup.edit().remove("provider").remove("welcomed").commit())
        }
    }
}
