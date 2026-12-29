package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.NvidiaPhoneTask
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NvidiaMemoryPolicyTest {
    @Test fun preferencesDefaultOffAndOnlyExplicitFixedChoicesBecomePromptHints() {
        val defaults = NvidiaCore.MemoryPreferences()
        assertFalse(defaults.rememberChat)
        assertFalse(defaults.usePreferences)
        assertEquals("", NvidiaCore.preferenceHint(defaults))
        val local = defaults.copy(language = NvidiaCore.MemoryLanguage.HINDI, detail = NvidiaCore.MemoryDetail.DETAILED)
        assertEquals("", NvidiaCore.preferenceHint(local))
        val opted = local.copy(usePreferences = true)
        val hint = NvidiaCore.preferenceHint(opted)
        assertTrue(hint.contains("Hindi"))
        assertTrue(hint.contains("detailed"))
        assertFalse(hint.contains("app inventory"))
        assertEquals("", NvidiaCore.preferenceHint(defaults.copy(rememberChat = true)))
    }

    @Test fun credentialLikeTurnsNeverBecomeRecallContext() {
        fun user(text: String) = JSONObject().put("role", "user").put("content", text)
        fun assistant(text: String) = JSONObject().put("role", "assistant").put("content", text)
        val raw = JSONArray().put(user("My api_key: synthetic-secret"))
            .put(assistant("Do not remember it")).put(user("Use Hindi when I ask for it"))
            .put(assistant("Okay")).put(user("My OTP is 123456"))
            .put(assistant("Do not share OTP")).put(user("Normal question"))
            .put(assistant("Bearer synthetic-secret-1234567"))
        val safe = NvidiaCore.recallableHistory(raw)
        assertEquals(2, safe.length())
        assertEquals("Use Hindi when I ask for it", safe.getJSONObject(0).getString("content"))
        assertEquals("Okay", safe.getJSONObject(1).getString("content"))
        assertTrue(NvidiaCore.isSensitiveMemory("nvapi-synthetic-key-001234"))
        assertTrue(NvidiaCore.isSensitiveMemory("1234567890123456"))
        assertTrue(NvidiaCore.isSensitiveMemory("पासवर्ड: example"))
        assertFalse(NvidiaCore.isSensitiveMemory("What is an API key?"))
        for (secret in listOf("my password is hunter2", "API key is synthetic-value", "My password hunter2",
            "पासवर्ड है example", "PIN is 4321", "1234 5678 9012 3456", "1234-5678-9012-3456")) {
            assertTrue(secret, NvidiaCore.isSensitiveMemory(secret))
        }
        val phrase = JSONArray().put(user("my password is hunter2")).put(assistant("Please keep private"))
            .put(user("How can I protect my account?")).put(assistant("API key is synthetic-value"))
        assertEquals(0, NvidiaCore.recallableHistory(phrase).length())
        assertFalse(NvidiaCore.isSensitiveMemory("How do I reset a password?"))
    }

    @Test fun localInstalledResolutionMatchesOneExactLabelOnlyAndNeverModelOutput() {
        val notes = NvidiaPhoneTask.InstalledLauncher("Samsung Notes", "com.example.notes", "com.example.notes.Launcher")
        val other = NvidiaPhoneTask.InstalledLauncher("Notes", "com.example.other", "com.example.other.Main")
        assertEquals("samsung notes", NvidiaPhoneTask.explicitLauncherName("open Samsung Notes"))
        assertEquals("my app", NvidiaPhoneTask.explicitLauncherName("open My App"))
        assertNull(NvidiaPhoneTask.explicitLauncherName("open Notes\u202e"))
        assertNull(NvidiaPhoneTask.uniqueLauncher("Notes", listOf(other.copy(label = "Notes\u202e")), "inc.fun.joyride"))
        assertEquals(notes, NvidiaPhoneTask.uniqueLauncher("samsung notes", listOf(notes, other), "inc.fun.joyride"))
        assertNull(NvidiaPhoneTask.uniqueLauncher("note", listOf(notes, other), "inc.fun.joyride"))
        assertNull(NvidiaPhoneTask.uniqueLauncher("Samsung Notes", listOf(notes, notes.copy(pkg = "com.example.copy")), "inc.fun.joyride"))
        assertNull(NvidiaPhoneTask.uniqueLauncher("Samsung Notes", listOf(notes), notes.pkg))
        assertNull(NvidiaPhoneTask.uniqueLauncher("Samsung Notes", listOf(notes.copy(pkg = "com.android.permissioncontroller")), "inc.fun.joyride"))
        assertNull(NvidiaPhoneTask.parse("open Samsung Notes"))
        assertNull(NvidiaCore.parseProposal("""{"command":"open Samsung Notes"}"""))
        for (command in listOf("open https://example.com", "open com.example.notes", "open Notes and send email",
            "open Notes; open Gmail", "open Notes\nopen Gmail", "'open Notes'", "open Notes फिर Gmail")) {
            assertNull(command, NvidiaPhoneTask.explicitLauncherName(command))
        }
    }
}
