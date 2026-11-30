package lightning.dsp.interop.appmixer

import android.media.AudioAttributes
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMixerSourcePlaybackPolicyTest {
    private fun player(uid: Int, started: Boolean, usage: Int = AudioAttributes.USAGE_MEDIA) =
        AppMixerSourcePlayer(uid, usage, started)

    private val routedAllExcept = AppMixerSourcePlaybackRouting(
        ownerUid = 10_657,
        userIds = setOf(0, 10),
        uids = setOf(0, 10_657, 10_343),
        excludeUids = true,
        includeSystemSounds = false,
    )

    @Test fun anyIncludedAppKeepsFusionActiveWhenSeveralPlayersExist() {
        val players = listOf(
            player(0, true), // The root-owned Fusion return track must not keep itself alive.
            player(10_343, true), // Excluded app plays outside Fusion.
            player(10_322, false), // One included app is paused.
            player(10_418, true), // A second included app is still playing.
        )

        assertTrue(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(players, routedAllExcept, processUid = 0)!!)
    }

    @Test fun noIncludedStartedPlayerMeansRelayCanBecomeIdle() {
        val players = listOf(
            player(0, true),
            player(10_322, false),
            player(10_343, true),
        )

        assertFalse(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(players, routedAllExcept, processUid = 0)!!)
    }

    @Test fun workProfilePlayerCountsOnlyWhenItsUserIsRouted() {
        val workPlayer = player(1_010_034, true)

        assertTrue(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(workPlayer), routedAllExcept, processUid = 0)!!)
        assertFalse(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(workPlayer), routedAllExcept.copy(userIds = setOf(0)), processUid = 0)!!)
    }

    @Test fun explicitIncludeUidModeDoesNotTreatUnselectedAppsAsFusionSources() {
        val selectedOnly = routedAllExcept.copy(uids = setOf(10_322), excludeUids = false)

        assertTrue(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(player(10_322, true)), selectedOnly, processUid = 0)!!)
        assertFalse(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(player(10_418, true)), selectedOnly, processUid = 0)!!)
    }

    @Test fun inaccessiblePlaybackConfigurationFallsBackToPcmActivity() {
        assertNull(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(AppMixerSourcePlayer(10_322, AudioAttributes.USAGE_MEDIA, null)),
            routedAllExcept, processUid = 0))
        assertEquals(false, AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            emptyList(), routedAllExcept, processUid = 0))
    }

    @Test fun anonymizedUidIsUnknownAndCannotHideAnotherKnownActivePlayer() {
        val anonymized = player(-1, true)
        assertNull(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(anonymized), routedAllExcept, processUid = 0))
        assertTrue(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(anonymized, player(10_322, true)), routedAllExcept, processUid = 0)!!)
    }

    @Test fun optionalSystemSoundsMatchPolicyButAlarmsDoNotKeepFusionActive() {
        val tone = player(1_000, true, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
        val alarm = player(10_322, true, AudioAttributes.USAGE_ALARM)
        val withSystemSounds = routedAllExcept.copy(includeSystemSounds = true)
        assertFalse(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(tone, alarm), routedAllExcept, processUid = 0)!!)
        assertTrue(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(tone, alarm), withSystemSounds, processUid = 0)!!)
        assertFalse(AppMixerSourcePlaybackPolicy.hasActiveRoutedSource(
            listOf(alarm), withSystemSounds, processUid = 0)!!)
    }

    @Test fun sourceObserverEnablesOnlyPlaybackConfigurationIntrospectionBeforeRegistering() {
        val app = sequenceOf(File("."), File("app"))
            .first { File(it, "src/root/java/lightning/dsp/interop/appmixer/AppMixerSourcePlaybackObserver.kt").isFile }
        val observer = File(app,
            "src/root/java/lightning/dsp/interop/appmixer/AppMixerSourcePlaybackObserver.kt").readText()
        val access = File(app,
            "src/root/java/lightning/dsp/volumemanager/backend/PlaybackPlatformAccess.kt").readText()

        assertTrue(observer.indexOf("PlaybackPlatformAccess.allowAudioPlaybackConfigurationIntrospection()") <
            observer.indexOf("audio.registerAudioPlaybackCallback(callback"))
        assertTrue(access.contains("Landroid/media/AudioPlaybackConfiguration;"))
        assertFalse(access.contains("arrayOf(\"L\")"))
    }
}
