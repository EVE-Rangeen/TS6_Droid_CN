package dev.tsdroid.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val newer = UpdateInfo("v2.3.0-Han", "2.3.0", "Changes", "https://example.org/app.apk", 64L)

    private class FakeIgnored(var value: String? = null) : IgnoredUpdates {
        override fun ignoredVersion(): String? = value
        override fun ignore(versionName: String) { value = versionName }
    }

    @After fun stop() = scope.cancel()

    @Test fun aNewVersionPromptsOnceUntilDismissedAndChecksAgainNextOpen() {
        var requests = 0
        val updates = AppUpdates(scope) {
            requests++
            CheckResult(newer, null)
        }
        updates.check()
        assertEquals(newer, updates.state.value.prompt)
        assertFalse(updates.state.value.downloading)
        updates.check()
        assertEquals(1, requests)
        updates.dismiss()
        assertNull(updates.state.value.prompt)
        updates.check()
        assertEquals(2, requests)
        assertEquals(newer, updates.state.value.prompt)
    }

    @Test fun automaticChecksStayQuietForCurrentVersionAndNetworkErrors() {
        for (reply in listOf(CheckResult(null, null), CheckResult(null, "offline"))) {
            val updates = AppUpdates(scope) { reply }
            updates.check()
            assertEquals(UpdateState(), updates.state.value)
            updates.check(manual = true)
            assertEquals(reply, updates.state.value.result)
            assertNull(updates.state.value.prompt)
        }
    }

    @Test fun ignoringAVersionSilencesItUntilANewerVersionAppears() {
        val store = FakeIgnored()
        val updates = AppUpdates(scope, store) { CheckResult(newer, null) }
        updates.check()
        assertEquals(newer, updates.state.value.prompt)

        updates.ignoreVersion()
        assertNull(updates.state.value.prompt)
        assertEquals("2.3.0", store.value)
        assertEquals("2.3.0", updates.state.value.ignoredVersion)

        // Neither the next automatic check nor a manual one re-opens it.
        updates.check()
        assertNull(updates.state.value.prompt)
        assertEquals("2.3.0", updates.state.value.ignoredVersion)
        updates.check(manual = true)
        assertNull(updates.state.value.prompt)
        assertNull(updates.state.value.result)
        assertEquals("2.3.0", updates.state.value.ignoredVersion)

        // A newer release still prompts.
        val next = UpdateInfo("v2.4.0-Han-Rangeen", "2.4.0-Han-Rangeen", "More", "https://example.org/b.apk", 99L)
        val later = AppUpdates(scope, store) { CheckResult(next, null) }
        later.check()
        assertEquals(next, later.state.value.prompt)
    }

    @Test fun manualCheckSharesAnInFlightAutomaticRequest() {
        val reply = CompletableDeferred<CheckResult>()
        var requests = 0
        val updates = AppUpdates(scope) {
            requests++
            reply.await()
        }
        updates.check()
        updates.check()
        updates.check(manual = true)
        assertTrue(updates.state.value.checking)
        assertEquals(1, requests)
        reply.complete(CheckResult(null, "offline"))
        assertFalse(updates.state.value.checking)
        assertEquals("offline", updates.state.value.result?.error)
        updates.check()
        assertEquals(2, requests)
        assertEquals(UpdateState(), updates.state.value)
    }
}
