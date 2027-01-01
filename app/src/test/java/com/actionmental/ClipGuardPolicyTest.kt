package com.actionmental

import android.view.KeyEvent
import com.actionmental.core.clip.ClipGuardPolicy
import com.actionmental.core.clip.ClipGuardPolicy.MODE_ALLOWED
import com.actionmental.core.clip.ClipGuardPolicy.MODE_DEFAULT
import com.actionmental.core.clip.ClipGuardPolicy.MODE_IGNORED
import com.actionmental.core.clip.ClipReadLog
import com.actionmental.core.key.KeyCombo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipGuardPolicyTest {

    @Test
    fun enablingDeniesOnlyAppsStillReadableAndLeavesUserDeniedAlone() {
        val plan = ClipGuardPolicy.reconcile(
            enabled = true,
            installed = setOf("a", "b", "user.denied", "allowed"),
            allowed = setOf("allowed"),
            managed = emptySet(),
            modes = mapOf("a" to MODE_DEFAULT, "b" to MODE_ALLOWED, "user.denied" to MODE_IGNORED, "allowed" to MODE_ALLOWED),
        )
        assertEquals(setOf("a", "b"), plan.deny)
        assertEquals(setOf("a", "b"), plan.managed)
        assertTrue(plan.release.isEmpty())
    }

    @Test
    fun appsLeftInDefaultModeAreRestoredToAllow() {
        val modes = mapOf("allowed" to MODE_DEFAULT, "user.denied" to MODE_IGNORED)
        val on = ClipGuardPolicy.reconcile(true, modes.keys, setOf("allowed"), emptySet(), modes)
        assertEquals(setOf("allowed"), on.release)
        assertTrue(on.deny.isEmpty())

        val off = ClipGuardPolicy.reconcile(false, modes.keys, emptySet(), emptySet(), modes)
        assertEquals(setOf("allowed"), off.release)
    }

    @Test
    fun managedAppLeftAllowedByAPasteWindowIsDeniedAgain() {
        val plan = ClipGuardPolicy.reconcile(true, setOf("a"), emptySet(), setOf("a"), mapOf("a" to MODE_ALLOWED))
        assertEquals(setOf("a"), plan.deny)
    }

    @Test
    fun allowingOrDisablingReleasesOnlyWhatTheGuardChanged() {
        val allowed = ClipGuardPolicy.reconcile(true, setOf("a", "b"), setOf("a"), setOf("a", "b"), mapOf("a" to MODE_IGNORED, "b" to MODE_IGNORED))
        assertEquals(setOf("a"), allowed.release)
        assertEquals(setOf("b"), allowed.managed)

        val off = ClipGuardPolicy.reconcile(false, setOf("b", "user.denied"), emptySet(), setOf("b", "gone"), emptyMap())
        assertEquals(setOf("b"), off.release)
        assertTrue(off.managed.isEmpty())
    }

    @Test
    fun onlyPasteChordsAreIntercepted() {
        assertTrue(ClipGuardPolicy.isPaste(KeyCombo(KeyEvent.KEYCODE_V, KeyCombo.MOD_CTRL)))
        assertTrue(ClipGuardPolicy.isPaste(KeyCombo(KeyEvent.KEYCODE_V, KeyCombo.MOD_CTRL or KeyCombo.MOD_SHIFT)))
        assertTrue(ClipGuardPolicy.isPaste(KeyCombo(KeyEvent.KEYCODE_INSERT, KeyCombo.MOD_SHIFT)))
        assertFalse(ClipGuardPolicy.isPaste(KeyCombo(KeyEvent.KEYCODE_V, KeyCombo.MOD_CTRL or KeyCombo.MOD_ALT)))
        assertFalse(ClipGuardPolicy.isPaste(KeyCombo(KeyEvent.KEYCODE_C, KeyCombo.MOD_CTRL)))
    }

    @Test
    fun repeatedReadsFromOneAppNotifyOnceButKeepCounting() {
        var now = 0L
        val log = ClipReadLog { now }
        assertTrue(log.record("a"))
        now += 30_000
        assertFalse(log.record("a"))
        now += ClipGuardPolicy.NOTICE_MERGE_MS
        assertTrue(log.record("a"))
        assertEquals(3, log.snapshot().single().count)
    }
}
