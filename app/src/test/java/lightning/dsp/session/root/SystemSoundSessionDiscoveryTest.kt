package lightning.dsp.session.root

import lightning.dsp.model.AudioSessionDumpEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemSoundSessionDiscoveryTest {
    @Test fun admitsOnlyPositiveEligibleSystemSoundSessions() {
        val sessions = mapOf(
            0 to entry(1000, "android", "USAGE_NOTIFICATION"),
            11 to entry(1000, "android", "USAGE_NOTIFICATION"),
            12 to entry(1000, "android", "USAGE_NOTIFICATION_EVENT"),
            13 to entry(1000, "android", "USAGE_ASSISTANCE_SONIFICATION"),
            14 to entry(1000, "android", "USAGE_MEDIA"),
            15 to entry(1000, "android", "USAGE_ALARM"),
        )

        val result = SystemSoundSessionDiscovery().reconcile(
            sessions, enabled = true, attached = emptyMap(), nowMillis = 0,
        )

        assertEquals(setOf(11, 12, 13), result.attach.keys)
        assertTrue(result.retire.isEmpty())
    }

    @Test fun inactiveSystemSoundTrackRemainsEligibleForPreAttachment() {
        val idle = entry(1000, "android", "USAGE_ASSISTANCE_SONIFICATION").copy(playbackActive = false)

        val candidates = SystemSoundSessionDiscovery().candidates(mapOf(21 to idle), enabled = true)

        assertEquals(mapOf(21 to idle), candidates)
    }

    @Test fun disabledOptionRetiresOnlySessionsOwnedByThisDiscovery() {
        val discovery = SystemSoundSessionDiscovery()
        val owner = SystemSoundSessionDiscovery.Owner(1000, "android")
        discovery.remember(11, owner.uid, owner.packageName)

        val result = discovery.reconcile(
            sessions = mapOf(11 to entry(owner.uid, owner.packageName, "USAGE_NOTIFICATION")),
            enabled = false,
            attached = mapOf(11 to owner),
            nowMillis = 0,
        )

        assertEquals(mapOf(11 to owner), result.retire)
        assertTrue(result.attach.isEmpty())
    }

    @Test fun reusedSessionIdRetiresOldOwnerBeforeAttachingNewSoundOwner() {
        val discovery = SystemSoundSessionDiscovery()
        val oldOwner = SystemSoundSessionDiscovery.Owner(1000, "android")
        val newOwner = SystemSoundSessionDiscovery.Owner(1001, "com.android.systemui")
        discovery.remember(11, oldOwner.uid, oldOwner.packageName)

        val result = discovery.reconcile(
            sessions = mapOf(11 to entry(newOwner.uid, newOwner.packageName, "USAGE_NOTIFICATION_EVENT")),
            enabled = true,
            attached = mapOf(11 to oldOwner),
            nowMillis = 0,
        )

        assertEquals(mapOf(11 to oldOwner), result.retire)
        assertEquals(setOf(11), result.attach.keys)
    }

    @Test fun idlePreAttachmentExpiresAndDoesNotReattachUntilPlaybackIsObserved() {
        val discovery = SystemSoundSessionDiscovery()
        val owner = SystemSoundSessionDiscovery.Owner(1000, "android")
        val idle = entry(owner.uid, owner.packageName, "USAGE_ASSISTANCE_SONIFICATION")
            .copy(playbackActive = null)

        val initial = discovery.reconcile(mapOf(21 to idle), true, emptyMap(), nowMillis = 0)
        assertEquals(setOf(21), initial.attach.keys)
        discovery.remember(21, owner.uid, owner.packageName)

        val beforeExpiry = discovery.reconcile(
            mapOf(21 to idle), true, mapOf(21 to owner), nowMillis = 9_999,
        )
        assertTrue(beforeExpiry.retire.isEmpty())
        assertTrue(beforeExpiry.attach.isEmpty())

        val expired = discovery.reconcile(
            mapOf(21 to idle), true, mapOf(21 to owner), nowMillis = 10_000,
        )
        assertEquals(mapOf(21 to owner), expired.retire)
        assertTrue(expired.attach.isEmpty())
        discovery.forget(21, owner.uid, owner.packageName)

        val stillIdle = discovery.reconcile(mapOf(21 to idle), true, emptyMap(), nowMillis = 15_000)
        assertTrue(stillIdle.attach.isEmpty())
        assertTrue(stillIdle.retire.isEmpty())

        val active = discovery.reconcile(
            mapOf(21 to idle.copy(playbackActive = true)), true, emptyMap(), nowMillis = 15_001,
        )
        assertEquals(setOf(21), active.attach.keys)
    }

    @Test fun resumedSonificationClearsExpiredInactivityInTheSameObservation() {
        val discovery = SystemSoundSessionDiscovery()
        val activity = SessionPlaybackActivity()
        val active = entry(1000, "android", "USAGE_ASSISTANCE_SONIFICATION")
        val idle = mapOf(21 to active.copy(playbackActive = false))
        activity.update(idle, now = 0)
        discovery.reconcile(idle, true, emptyMap(), nowMillis = 0)
        activity.update(idle, now = 10_000)
        discovery.reconcile(idle, true, emptyMap(), nowMillis = 10_000)

        val resumed = mapOf(21 to active)
        val candidates = discovery.reconcile(resumed, true, emptyMap(), nowMillis = 10_001)
        assertEquals(resumed, candidates.attach)
        assertFalse(activity.shouldProcess(21, active.uid, active.packageName))

        activity.update(resumed, now = 10_001)
        assertTrue(activity.shouldProcess(21, active.uid, active.packageName))
    }

    private fun entry(uid: Int, packageName: String, usage: String) =
        AudioSessionDumpEntry(uid, packageName, usage, "CONTENT_TYPE_SONIFICATION", true)
}
