package lightning.dsp.interop.fusionmode

import android.media.session.PlaybackState
import android.view.KeyEvent
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Action
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Command
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Dispatch
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.State
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FusionMediaKeyTogglePolicyTest {
    private fun playing(token: String, actions: Long = PLAY_PAUSE) =
        Target(token, PlaybackState.STATE_PLAYING, actions, 0)

    private fun paused(token: String, updated: Long, actions: Long = PLAY_PAUSE) =
        Target(token, PlaybackState.STATE_PAUSED, actions, updated)

    private fun stopped(token: String, updated: Long, actions: Long = PLAY_PAUSE) =
        Target(token, PlaybackState.STATE_STOPPED, actions, updated)

    @Test fun onlyToggleKeysToggleAndOnlyNewDownsDispatch() {
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            assertEquals(Command.TOGGLE, FusionMediaKeyTogglePolicy.commandForKey(key))
        }
        assertEquals(Command.PLAY, FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(Command.PAUSE, FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals(Command.NEXT, FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(Command.PREVIOUS, FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertNull(FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_VOLUME_UP))

        assertEquals(2, listOf(
            KeyEvent.ACTION_DOWN to 0,
            KeyEvent.ACTION_DOWN to 1,
            KeyEvent.ACTION_UP to 0,
            KeyEvent.ACTION_DOWN to 0,
        ).count { (action, repeats) -> FusionMediaKeyTogglePolicy.isPress(action, repeats) })
    }

    @Test fun twoPlayingAppsRequireTwoPausePressesAndTheNextResumesTheLastOne() {
        val state = State<String>()
        val headsetButton = FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)!!
        assertEquals(Dispatch(Action.PAUSE, "spotify"),
            state.decide(headsetButton, listOf(playing("spotify"), playing("youtube")), 10))
        state.notePauseAttempt("spotify", 10)
        assertEquals(Dispatch(Action.PAUSE, "youtube"),
            state.decide(headsetButton, listOf(paused("spotify", 15), playing("youtube")), 20))
        state.notePauseAttempt("youtube", 20)
        assertEquals(Dispatch(Action.PLAY, "youtube"),
            state.decide(headsetButton, listOf(paused("spotify", 15), paused("youtube", 25)), 30))
    }

    @Test fun periodicAvrcpPauseEventsNeverResumeMediaButAnExplicitPlayDoes() {
        val state = State<String>()
        val pause = FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PAUSE)!!
        val play = FusionMediaKeyTogglePolicy.commandForKey(KeyEvent.KEYCODE_MEDIA_PLAY)!!
        assertEquals(Dispatch(Action.PAUSE, "spotify"),
            state.decide(pause, listOf(playing("spotify"), paused("youtube", 1)), 10))
        state.notePauseAttempt("spotify", 10)
        val allPaused = listOf(paused("spotify", 15), paused("youtube", 1))
        repeat(30) { index ->
            assertNull(state.decide(pause, allPaused, 2_010L + index * 2_000L))
        }
        assertEquals(Dispatch(Action.PLAY, "spotify"), state.decide(play, allPaused, 62_010))
    }

    @Test fun aSinglePlayerCanResumeOnTheFirstPressEvenBeforeItsPauseCallback() {
        val state = State<String>()
        assertEquals(Dispatch(Action.PAUSE, "spotify"),
            state.decide(Command.TOGGLE, listOf(playing("spotify")), 10))
        state.notePauseAttempt("spotify", 10)
        assertEquals(Dispatch(Action.PLAY, "spotify"),
            state.decide(Command.TOGGLE, listOf(paused("spotify", 11)), 12))
    }

    @Test fun aPauseStillInFlightCannotStarveOtherPlayersOrTriggerAnEarlyResume() {
        val state = State<String>(pauseRetryMillis = 50)
        val both = listOf(playing("spotify"), playing("youtube"))
        state.notePauseAttempt("spotify", 10)
        assertEquals(Dispatch(Action.PAUSE, "youtube"), state.decide(Command.TOGGLE, both, 20))
        // Even an expired or ignored pause must not put Spotify ahead of an untried YouTube.
        assertEquals(Dispatch(Action.PAUSE, "youtube"), state.decide(Command.TOGGLE, both, 70))

        state.notePauseAttempt("spotify", 80)
        assertNull(state.decide(Command.TOGGLE, listOf(playing("spotify"), paused("youtube", 78)), 90))
        assertEquals(Dispatch(Action.PAUSE, "spotify"),
            state.decide(Command.TOGGLE, listOf(playing("spotify"), paused("youtube", 78)), 130))
    }

    @Test fun manualPauseAfterHeadsetPausesWinsOverSpotifyEvenWithDelayedCallbacks() {
        val state = State<String>()
        state.observe(paused("spotify", 10), 12)
        state.observe(paused("youtube", 20), 22)
        state.observe(playing("youtube"), 30)

        // YouTube was manually paused; the live snapshot is already newer than its callback.
        state.observe(paused("spotify", 33), 34) // This is an update to an existing pause.
        assertEquals(Dispatch(Action.PLAY, "youtube"),
            state.decide(Command.TOGGLE, listOf(paused("spotify", 33), paused("youtube", 32)), 35))
    }

    @Test fun latestSessionSnapshotWinsWhenItsPauseCallbackHasNotArrived() {
        val state = State<String>()
        state.observe(paused("spotify", 10), 12, initial = true)
        state.observe(playing("youtube"), 20, initial = true)

        // The live snapshot sees YouTube's manual pause before MediaController's callback.
        state.observe(paused("youtube", 30), 31)

        assertEquals(Dispatch(Action.PLAY, "youtube"),
            state.decide(Command.PLAY, listOf(paused("spotify", 10), paused("youtube", 30)), 32))
    }

    @Test fun lastPausedSessionRemainsResumableWhenPlayerImmediatelyPublishesStopped() {
        val state = State<String>()
        state.observe(paused("spotify", 10), 12)
        state.observe(paused("youtube", 20), 22)
        state.observe(stopped("youtube", 23), 24)

        val targets = listOf(paused("spotify", 10), stopped("youtube", 23))
        assertTrue(state.hasControllableTarget(targets, 25))
        assertEquals(Dispatch(Action.PLAY, "youtube"), state.decide(Command.PLAY, targets, 25))
    }

    @Test fun requestedPauseCanResumeEvenIfPlayerSkipsObservablePausedState() {
        val state = State<String>()
        state.notePauseAttempt("youtube", 20)
        val targets = listOf(stopped("youtube", 21))

        assertTrue(state.hasControllableTarget(targets, 22))
        assertEquals(Dispatch(Action.PLAY, "youtube"), state.decide(Command.PLAY, targets, 22))
    }

    @Test fun unrelatedStoppedSessionIsNotPromotedToPauseHistory() {
        val state = State<String>()
        val targets = listOf(stopped("youtube", 20))

        assertFalse(state.hasControllableTarget(targets, 21))
        assertNull(state.decide(Command.PLAY, targets, 21))
    }

    @Test fun aLateOlderPauseCallbackCannotOutrankANewerManualPause() {
        val state = State<String>()
        state.observe(paused("youtube", 120), 125)
        state.observe(paused("spotify", 100), 130)
        assertEquals(Dispatch(Action.PLAY, "youtube"),
            state.decide(Command.TOGGLE, listOf(paused("spotify", 100), paused("youtube", 120)), 140))
    }

    @Test fun missingTimestampUsesTheObservedPauseRatherThanSessionPriority() {
        val state = State<String>()
        state.observe(paused("spotify", 10), 15)
        state.observe(playing("youtube"), 20)
        state.observe(paused("youtube", 0), 25)
        assertEquals(Dispatch(Action.PLAY, "youtube"),
            state.decide(Command.TOGGLE, listOf(paused("spotify", 10), paused("youtube", 0)), 30))
    }

    @Test fun removedSessionCannotRetainItsOldPauseOrPendingRequest() {
        val state = State<String>()
        state.observe(paused("youtube", 25), 26)
        state.notePauseAttempt("youtube", 28)
        state.retain(setOf("spotify"))
        assertEquals(Dispatch(Action.PAUSE, "youtube"),
            state.decide(Command.TOGGLE, listOf(playing("youtube")), 30))
        assertEquals(Dispatch(Action.PLAY, "spotify"),
            state.decide(Command.TOGGLE, listOf(paused("youtube", 15), paused("spotify", 20)), 35))
    }

    @Test fun explicitTransportCallbacksDoNotFlipTheirCommand() {
        val state = State<String>()
        val onePlaying = listOf(playing("youtube"), paused("spotify", 10))
        val allPaused = listOf(paused("youtube", 20), paused("spotify", 10))
        assertNull(state.decide(Command.PLAY, onePlaying, 30))
        assertNull(state.decide(Command.PAUSE, allPaused, 30))
        assertEquals(Dispatch(Action.PAUSE, "youtube"), state.decide(Command.PAUSE, onePlaying, 30))
        assertEquals(Dispatch(Action.PLAY, "youtube"), state.decide(Command.PLAY, allPaused, 30))
    }

    @Test fun unsupportedTransportDoesNotPlayAnotherAppWhileAPlayerIsStillPlaying() {
        val state = State<String>()
        assertNull(state.decide(Command.TOGGLE, listOf(
            playing("youtube", actions = PlaybackState.ACTION_PLAY),
            paused("spotify", 10),
        ), 30))
        assertNull(state.decide(Command.TOGGLE, listOf(
            Target("youtube", PlaybackState.STATE_STOPPED, PLAY_PAUSE, 10),
            paused("spotify", 20, actions = PlaybackState.ACTION_PAUSE),
        ), 30))
    }

    @Test fun dspExcludedAppsRemainEligibleForMediaTransportWithinSelectedUsers() {
        val excludedYoutubeUid = 10_594
        val routing = FusionModeSourcePlaybackRouting(
            ownerUid = 10_111,
            userIds = setOf(0),
            uids = setOf(excludedYoutubeUid),
            excludeUids = true,
            includeSystemSounds = false,
        )

        assertTrue(excludedYoutubeUid in routing.uids)
        assertTrue(FusionMediaKeyTogglePolicy.isEligibleMediaController(
            uid = excludedYoutubeUid, userIds = routing.userIds, processUid = 0, ownerUid = routing.ownerUid,
        ))
        assertFalse(FusionMediaKeyTogglePolicy.isEligibleMediaController(
            uid = 1_010_594, userIds = routing.userIds, processUid = 0, ownerUid = routing.ownerUid,
        ))
    }

    @Test fun packageUidInventoryFailsClosedOnMalformedOrCrossUserEntries() {
        assertEquals(mapOf("com.example.player" to 10_123), FusionMediaPackageUidList.parse(
            0, "package:com.example.player uid:10123\npackage:android uid:1000\n"))
        assertNull(FusionMediaPackageUidList.parse(10, "package:com.example.player uid:10123\n"))
        assertNull(FusionMediaPackageUidList.parse(0, "package:com.example.player uid:unknown\n"))
    }

    companion object {
        private const val PLAY_PAUSE = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
    }
}
