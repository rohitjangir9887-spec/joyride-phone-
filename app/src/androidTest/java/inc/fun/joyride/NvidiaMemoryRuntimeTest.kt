package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey

/** Synthetic disposable Android Keystore tests. No personal key, account or network. */
class NvidiaMemoryRuntimeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val vault get() = context.getSharedPreferences("nvidia_secure", Context.MODE_PRIVATE)
    private val setup get() = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val credentialAlias = "joyride_nvidia_key_v1"
    private val chatAlias = "joyride_nvidia_chat_memory_v2"
    private val preferencesAlias = "joyride_nvidia_preferences_memory_v1"
    private val synthetic = "nvapi-synthetic-local-memory-test-0000"
    private fun isolated() {
        assumeFalse(vault.all.isNotEmpty())
        assumeFalse(context.getSharedPreferences("account", Context.MODE_PRIVATE).contains("session"))
    }
    private inline fun syntheticFixture(body: () -> Unit) {
        isolated()
        val previousProvider = setup.getString("provider", null)
        val previousWelcome = if (setup.contains("welcomed")) setup.getBoolean("welcomed", false) else null
        try {
            NvidiaCore.saveKey(context, synthetic)
            body()
        } finally {
            runCatching { NvidiaCore.clearMemory(context) }
            NvidiaCore.clearKey(context)
            val edit = setup.edit()
            if (previousProvider == null) edit.remove("provider") else edit.putString("provider", previousProvider)
            if (previousWelcome == null) edit.remove("welcomed") else edit.putBoolean("welcomed", previousWelcome)
            check(edit.commit())
        }
    }
    private fun history(): JSONArray = JSONArray()
        .put(JSONObject().put("role", "user").put("content", "synthetic local memory"))
        .put(JSONObject().put("role", "assistant").put("content", "synthetic reply"))
    private fun seedLegacyHistory() {
        // Reproduce prior version storage with the synthetic credential's existing key.
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(credentialAlias, null) as SecretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val bytes = cipher.iv + cipher.doFinal(history().toString().toByteArray(Charsets.UTF_8))
        check(vault.edit().putString("chat_history", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }
    private fun hasAlias(alias: String) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)

    @Test fun oldHistoryDisplayedButNewContextDefaultsOffAndOptInUsesDedicatedKeys() = syntheticFixture {
        seedLegacyHistory()
        assertEquals(2, NvidiaCore.history(context).length())
        assertEquals(NvidiaCore.MemoryPreferences(), NvidiaCore.memoryPreferences(context))
        assertTrue(vault.contains("chat_history"))
        assertFalse(hasAlias(chatAlias))
        assertTrue(runCatching { NvidiaCore.saveRememberedHistory(context, history()) }.isFailure)
        assertFalse(hasAlias(chatAlias))
        val preferences = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.HINDI, NvidiaCore.MemoryDetail.CONCISE)
        NvidiaCore.saveMemoryPreferences(context, preferences)
        assertEquals(preferences, NvidiaCore.memoryPreferences(context))
        assertTrue(hasAlias(preferencesAlias))
        assertTrue(vault.contains("chat_history")) // opt-in alone never silently migrates
        NvidiaCore.saveRememberedHistory(context, history())
        assertTrue(hasAlias(chatAlias))
        assertTrue(vault.contains("chat_history_v2"))
        assertFalse(vault.contains("chat_history"))
        assertEquals("synthetic local memory", NvidiaCore.history(context).getJSONObject(0).getString("content"))
        val keyCiphertext = vault.getString("key", null)
        val oldReservation = NvidiaCore.reserveRequest()
        val result = NvidiaCore.clearMemory(context)
        assertTrue(result.text.contains("API key retained"))
        assertFalse(NvidiaCore.chat(context, "stopped synthetic prompt", reservation = oldReservation).ok)
        assertFalse(hasAlias(chatAlias)); assertFalse(hasAlias(preferencesAlias))
        assertTrue(hasAlias(credentialAlias))
        assertEquals(keyCiphertext, vault.getString("key", null))
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertEquals(0, NvidiaCore.history(context).length())
        assertEquals(NvidiaCore.MemoryPreferences(), NvidiaCore.memoryPreferences(context))
        assertFalse(vault.contains("local_memory_preferences_v1"))
        assertFalse(vault.contains("local_memory_consent_v1"))
    }

    @Test fun keyReplacementDisablesAccountOptInsAndClearMemoryRemovesLegacyWithoutDeletingKey() = syntheticFixture {
        val selected = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.HINGLISH, NvidiaCore.MemoryDetail.DETAILED)
        NvidiaCore.saveMemoryPreferences(context, selected)
        NvidiaCore.saveRememberedHistory(context, history())
        NvidiaCore.saveKey(context, synthetic + "-second")
        val prefs = NvidiaCore.memoryPreferences(context)
        assertFalse(prefs.rememberChat); assertFalse(prefs.usePreferences)
        assertEquals(selected.language, prefs.language)
        assertEquals(selected.detail, prefs.detail)
        assertFalse(vault.contains("chat_history_v2"))
        assertFalse(hasAlias(chatAlias))
        seedLegacyHistory()
        val keyCiphertext = vault.getString("key", null)
        val result = NvidiaCore.clearMemory(context)
        assertTrue(result.legacyRemoved)
        assertFalse(vault.contains("chat_history"))
        assertTrue(hasAlias(credentialAlias))
        assertEquals(keyCiphertext, vault.getString("key", null))
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
    }

    @Test fun accountReplacementAndReturnNeverRevivesOldOptIn() = syntheticFixture {
        val enabled = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.HINDI, NvidiaCore.MemoryDetail.CONCISE)
        val disabled = enabled.copy(rememberChat = false, usePreferences = false)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        val initialConsent = vault.getString("local_memory_consent_v1", null)
        assertNotNull(initialConsent)
        // Same existing key, without Remove, is only a re-save, not an account replacement.
        NvidiaCore.saveKey(context, synthetic)
        assertEquals(enabled, NvidiaCore.memoryPreferences(context))
        assertEquals(initialConsent, vault.getString("local_memory_consent_v1", null))
        NvidiaCore.saveKey(context, synthetic + "-second")
        assertFalse(vault.contains("local_memory_consent_v1"))
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        NvidiaCore.saveKey(context, synthetic)
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        assertFalse(vault.contains("local_memory_consent_v1"))
        assertTrue(runCatching { NvidiaCore.saveRememberedHistory(context, history()) }.isFailure)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        assertEquals(enabled, NvidiaCore.memoryPreferences(context))
        assertNotEquals(initialConsent, vault.getString("local_memory_consent_v1", null))
    }

    @Test fun removeAndReadmitSameKeyRequiresFreshOptIn() = syntheticFixture {
        val enabled = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.HINGLISH, NvidiaCore.MemoryDetail.DETAILED)
        val disabled = enabled.copy(rememberChat = false, usePreferences = false)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        val old = NvidiaCore.reserveRequest()
        NvidiaCore.clearKey(context)
        assertFalse(vault.contains("local_memory_consent_v1"))
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        assertEquals(NvidiaCore.KeyState.MISSING, NvidiaCore.keyState(context))
        NvidiaCore.saveKey(context, synthetic)
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        assertFalse(NvidiaCore.chat(context, "canceled local memory", reservation = old).ok)
        assertTrue(runCatching { NvidiaCore.saveRememberedHistory(context, history()) }.isFailure)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        assertEquals(enabled, NvidiaCore.memoryPreferences(context))
    }

    @Test fun lostConsentGateFailsClosedWithoutDroppingLocalChoices() = syntheticFixture {
        val enabled = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.HINDI, NvidiaCore.MemoryDetail.DETAILED)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        val record = vault.getString("local_memory_preferences_v1", null)
        check(vault.edit().remove("local_memory_consent_v1").commit())
        assertEquals(record, vault.getString("local_memory_preferences_v1", null))
        assertEquals(enabled.copy(rememberChat = false, usePreferences = false), NvidiaCore.memoryPreferences(context))
        assertTrue(runCatching { NvidiaCore.saveRememberedHistory(context, history()) }.isFailure)
    }

    @Test fun historyOptOutAndClearHistoryDoNotEraseEditablePreferences() = syntheticFixture {
        val enabled = NvidiaCore.MemoryPreferences(true, true, NvidiaCore.MemoryLanguage.ENGLISH, NvidiaCore.MemoryDetail.ADAPTIVE)
        NvidiaCore.saveMemoryPreferences(context, enabled)
        NvidiaCore.saveRememberedHistory(context, history())
        val disabled = enabled.copy(rememberChat = false)
        NvidiaCore.saveMemoryPreferences(context, disabled)
        assertTrue(runCatching { NvidiaCore.saveRememberedHistory(context, history()) }.isFailure)
        assertEquals(2, NvidiaCore.history(context).length())
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        NvidiaCore.clearHistory(context)
        assertFalse(hasAlias(chatAlias))
        assertTrue(hasAlias(preferencesAlias))
        assertEquals(disabled, NvidiaCore.memoryPreferences(context))
        assertEquals(NvidiaCore.KeyState.READY, NvidiaCore.keyState(context))
        assertEquals(0, NvidiaCore.history(context).length())
    }
}
