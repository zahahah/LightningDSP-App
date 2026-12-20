package lightning.dsp.interop.fusionmode

import org.junit.Assert.*
import org.junit.Test

class FusionModeBufferedRelayTest {
    @Test fun relayStartsOnceBeforeReadingAndWritingPcm() {
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4),
            shouldContinue = { "write" !in events },
            read = { events += "read"; 4 },
            write = { _, _, count -> events += "write"; count },
            idle = { fail("No idle expected") },
            beforePump = { events += "start" })
        assertEquals(listOf("start", "read", "write"), events)
        assertEquals(FusionModePcmRelay.Counts(4, 4), counts)
    }
    @Test fun blockedWritesDoNotImmediatelyStopCaptureAndQueueIsBounded() {
        var reads = 0
        var idles = 0
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { idles < 3 },
            { reads++; 4 }, { _, _, _ -> 0 }, { idles++ })
        assertEquals(4, reads)
        assertEquals(FusionModePcmRelay.Counts(16, 0), counts)
    }

    @Test fun wraparoundAndPartialWritesPreserveExactSampleOrder() {
        var captured = 0
        val output = mutableListOf<Short>()
        var writes = 0
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { output.size < 60 }, { block ->
            val count = minOf(4, 60 - captured)
            for (i in 0 until count) block[i] = (captured + i).toShort()
            captured += count
            count
        }, { block, offset, count ->
            writes++
            val size = if (writes % 4 == 0) 0 else minOf(count, 3)
            for (i in 0 until size) output.add(block[offset + i])
            size
        }, {})
        assertEquals((0 until 60).map { it.toShort() }, output)
        assertEquals(FusionModePcmRelay.Counts(60, 60), counts)
    }

    @Test fun emptyInputSleepsWithoutWritingOrFabricatingAudio() {
        var idles = 0
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { idles < 3 }, { 0 },
            { _, _, _ -> fail("No PCM to write"); 0 }, { idles++ })
        assertEquals(FusionModePcmRelay.Counts(0, 0), counts)
    }

    @Test fun playbackPausesOnlyAfterQueueDrainsAndResumesBeforeWritingNewAudio() {
        var now = 0L
        var reads = 0
        var writes = 0
        var running = true
        val events = mutableListOf<String>()
        val playbackStates = mutableListOf<Boolean>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { running }, { buffer ->
            when (reads++) {
                0 -> { buffer.fill(0); 4 }
                4 -> { buffer[0] = 5; buffer[1] = 6; 2 }
                else -> 0
            }
        }, { _, _, count ->
            writes++
            events += "write:$count"
            now += 200
            if (writes == 3) running = false
            if (writes < 3) 2 else count
        }, { now += 100 }, { now },
            idlePlaybackTimeoutNanos = 300,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            beforePump = { events += "start" },
            onPlaybackIdle = { events += "pause" },
            onPlaybackResume = { events += "resume" },
            onPlaybackStateChanged = playbackStates::add)

        assertEquals(FusionModePcmRelay.Counts(6, 6), counts)
        assertEquals(listOf("start", "write:4", "write:2", "pause", "resume", "write:2"), events)
        assertEquals(listOf(false, true, false), playbackStates)
    }

    @Test fun initiallyIdleRelayReportsIdleAfterStartupWithoutWritingSilence() {
        var reads = 0
        val states = mutableListOf<Boolean>()
        FusionModePcmRelay.runBuffered(ShortArray(4), { reads < 2 }, { reads++; 4 },
            { _, _, _ -> fail("Idle PCM must not be written"); 0 }, {},
            hasActivePcm = { _, _ -> false }, startPlaybackIdle = true,
            onPlaybackStateChanged = states::add)
        assertEquals(listOf(true), states)
    }

    @Test fun idleSuspendRequestNeedsASecondConfirmationInterval() {
        var now = 0L
        var decision: Boolean? = null
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { decision == null }, { 0 },
            { _, _, _ -> fail("Idle PCM must not be written"); 0 },
            { now += 50_000_000L }, nowNanos = { ++now }, idlePlaybackTimeoutNanos = 1L,
            startPlaybackIdle = true,
            shouldSuspendWhenIdle = { if (decision == null) 1L else null },
            onIdleSuspendDecision = { _, idle -> decision = idle },
            suspendConfirmationNanos = 100_000_000L)
        assertEquals(true, decision)
        assertEquals(FusionModePcmRelay.Counts(0, 0), counts)
    }

    @Test fun audioArrivingAtIdleSuspendBoundaryCancelsSuspensionAndIsWritten() {
        var now = 0L
        var reads = 0
        var decision: Boolean? = null
        var requestActive = false
        val output = mutableListOf<Short>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { decision == null }, { block ->
            if (reads++ < 2) 0 else { block.fill(12); 4 }
        }, { block, offset, count ->
            repeat(count) { output += block[offset + it] }
            count
        }, { now += 50_000_000L }, nowNanos = { now }, idlePlaybackTimeoutNanos = 10_000_000L,
            onPlaybackStateChanged = { if (it) requestActive = true },
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            // The helper keeps an accepted request pending until the relay answers,
            // even if PCM arrives and changes the relay back to active.
            shouldSuspendWhenIdle = { if (requestActive) 7L else null },
            onIdleSuspendDecision = { _, idle -> decision = idle },
            suspendConfirmationNanos = 100_000_000L)
        assertEquals(false, decision)
        assertEquals(listOf(12.toShort(), 12.toShort(), 12.toShort(), 12.toShort()), output)
        assertEquals(FusionModePcmRelay.Counts(4, 4), counts)
    }

    @Test fun routedPlaybackReportedActiveBeforePcmPreventsIdleSuspension() {
        var now = 0L
        var decision: Boolean? = null
        val states = mutableListOf<Boolean>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { decision == null }, { 0 },
            { _, _, _ -> fail("No PCM has arrived yet"); 0 },
            { now += 50_000_000L }, nowNanos = { now }, idlePlaybackTimeoutNanos = 10_000_000L,
            startPlaybackIdle = true, hasActiveSourcePlayback = { true },
            onPlaybackStateChanged = states::add,
            shouldSuspendWhenIdle = { 1L },
            onIdleSuspendDecision = { _, idle -> decision = idle })
        assertEquals(false, decision)
        assertEquals(listOf(true, false), states)
        assertEquals(FusionModePcmRelay.Counts(0, 0), counts)
    }

    @Test fun shortCaptureGapsDoNotPausePlayback() {
        var now = 0L
        var reads = 0
        var running = true
        var pauses = 0
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { running }, { buffer ->
            if (reads++ == 0) { buffer.fill(0); 2 } else 0
        }, { _, _, count -> count }, { now += 100; if (now >= 200) running = false }, { now },
            idlePlaybackTimeoutNanos = 300,
            onPlaybackIdle = { pauses++ })

        assertEquals(FusionModePcmRelay.Counts(2, 2), counts)
        assertEquals(0, pauses)
    }

    @Test fun zeroValuedPcmFramesDoNotKeepThePlaybackTrackActive() {
        var now = 0L
        var reads = 0
        var pauses = 0
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 3 }, { buffer ->
            reads++
            buffer.fill(0)
            2
        }, { _, _, count -> now += 200; count }, {}, { now },
            idlePlaybackTimeoutNanos = 300,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            onPlaybackIdle = { pauses++ })

        assertEquals(FusionModePcmRelay.Counts(6, 4, 2), counts)
        assertEquals(1, pauses)
    }

    @Test fun silentBlocksAreNotQueuedWhilePausedAndResumeBeforeActivePcmWrite() {
        var now = 0L
        var reads = 0
        var writes = 0
        var idles = 0
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { writes < 2 && idles < 8 }, { buffer ->
            when (reads++) {
                0 -> { buffer[0] = 5; buffer[1] = 6; 2 }
                1 -> { buffer.fill(0); 2 }
                else -> { buffer[0] = 7; buffer[1] = 8; 2 }
            }
        }, { _, _, count ->
            writes++
            events += "write"
            now += if (writes == 1) 400 else 10
            count
        }, { idles++; now += 100 }, { now },
            idlePlaybackTimeoutNanos = 300,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            beforePump = { events += "start" },
            onPlaybackIdle = { events += "pause" },
            onPlaybackResume = { events += "resume" })

        assertEquals(FusionModePcmRelay.Counts(6, 4, 2), counts)
        assertEquals(listOf("start", "write", "pause", "resume", "write"), events)
    }

    @Test fun silenceFloorIgnoresOnlyQuantizationLevelSamples() {
        assertFalse(FusionModePcmRelay.hasSignalAboveSilenceFloor(shortArrayOf(0, 1, -2, 4, -4), 5))
        assertTrue(FusionModePcmRelay.hasSignalAboveSilenceFloor(shortArrayOf(0, 5), 2))
        assertTrue(FusionModePcmRelay.hasSignalAboveSilenceFloor(shortArrayOf(-5), 1))
        assertFalse(FusionModePcmRelay.hasSignalAboveSilenceFloor(shortArrayOf(100, 100), 0))
    }

    @Test fun continuouslyCapturedSilenceCannotPreventPartialWritesFromDraining() {
        var now = 0L
        var reads = 0
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 10 }, { buffer ->
            reads++
            now += 100
            buffer.fill(0)
            2
        }, { _, _, _ ->
            events += "write"
            1
        }, {}, { now },
            idlePlaybackTimeoutNanos = 250,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            hasActiveSourcePlayback = { false },
            onPlaybackIdle = { events += "stop" })

        assertEquals(FusionModePcmRelay.Counts(20, 6, 14), counts)
        assertEquals(List(6) { "write" } + "stop", events)
    }

    @Test fun emptyOrSilentStartupDoesNotAdvertisePlaybackBeforeFirstSourcePcm() {
        var reads = 0
        var sourceActive = false
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 5 }, { buffer ->
            when (reads++) {
                0 -> { buffer.fill(0); 2 }
                1, 2 -> { sourceActive = true; 0 }
                3 -> { buffer.fill(8); 2 }
                else -> 0
            }
        }, { _, _, count ->
            events += "write"
            count
        }, {}, { 0L },
            startPlaybackIdle = true,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            hasActiveSourcePlayback = { sourceActive },
            onPlaybackResume = { events += "start after read $reads" })

        assertEquals(FusionModePcmRelay.Counts(4, 2, 2), counts)
        assertEquals(listOf("start after read 4", "write"), events)
    }

    @Test fun newCaptureResumesEvenBeforeAStaleObserverSeesTheSource() {
        var reads = 0
        var resumes = 0
        val output = mutableListOf<Short>()
        FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 3 }, { buffer ->
            when (reads++) {
                0 -> { buffer.fill(0); 2 }
                1 -> { buffer.fill(120); 2 }
                else -> 0
            }
        }, { buffer, offset, count ->
            assertEquals(1, resumes)
            for (i in 0 until count) output += buffer[offset + i]
            count
        }, {}, { 0L },
            startPlaybackIdle = true,
            hasActivePcm = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            hasActiveSourcePlayback = { false },
            onPlaybackResume = { resumes++ })

        assertEquals(listOf<Short>(120, 120), output)
    }

    @Test fun dspTailAndMutedStartedPlayerBothKeepTheOutputAlive() {
        var now = 0L
        var reads = 0
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 10 }, { buffer ->
            reads++
            now += 100
            // Input is silent; the DSP still emits a tail after the source stops.
            buffer.fill(if (reads in 5..7) 120 else 0)
            2
        }, { buffer, offset, count ->
            events += "write ${buffer[offset]}"
            count
        }, {}, { now },
            idlePlaybackTimeoutNanos = 250,
            hasActivePcm = { _, _ -> false },
            hasPlaybackTail = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            hasActiveSourcePlayback = { reads <= 4 },
            onPlaybackIdle = { events += "stop" })

        assertEquals(FusionModePcmRelay.Counts(20, 18, 2), counts)
        assertEquals(listOf("write 0", "write 0", "write 0", "write 0",
            "write 120", "write 120", "write 120", "write 0", "write 0", "stop"), events)
    }

    @Test fun headsetPauseDrainsAcceptedPcmButDoesNotKeepPlayingSyntheticTail() {
        var reads = 0
        val events = mutableListOf<String>()
        val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 5 }, { block ->
            reads++
            when (reads) {
                1 -> { block[0] = 11; block[1] = 12; 2 }
                4 -> { block[0] = 21; block[1] = 22; 2 }
                5 -> 0
                else -> { block.fill(120); 2 } // Only DSP tail; the dry block is silent.
            }
        }, { block, offset, count ->
            val consumed = if (reads <= 2) 1 else count
            repeat(consumed) { events += "sample ${block[offset + it]}" }
            consumed
        }, {}, { 0L },
            hasActivePcm = { _, _ -> reads == 1 || reads == 4 },
            hasPlaybackTail = FusionModePcmRelay::hasSignalAboveSilenceFloor,
            hasActiveSourcePlayback = { reads == 1 },
            shouldDrainAfterPause = { reads in 2..3 },
            onPlaybackIdle = { events += "stop" },
            onPlaybackResume = { events += "start" })

        assertEquals(FusionModePcmRelay.Counts(8, 4, 2, 2), counts)
        assertEquals(listOf("sample 11", "sample 12", "stop", "start", "sample 21", "sample 22"), events)
    }

    @Test fun pauseRequestDoesNotStopWhileAnotherPlayerIsActiveOrSourceStateIsUnknown() {
        for (platformActive in listOf(true, null)) {
            var reads = 0
            val counts = FusionModePcmRelay.runBuffered(ShortArray(2), { reads < 3 }, { block ->
                block.fill(120)
                if (++reads < 3) 2 else 0
            }, { _, _, count -> count }, {}, { 0L },
                hasActivePcm = { _, _ -> false },
                hasPlaybackTail = FusionModePcmRelay::hasSignalAboveSilenceFloor,
                hasActiveSourcePlayback = { platformActive },
                shouldDrainAfterPause = { true },
                onPlaybackIdle = { fail("The absence of sources was not confirmed") })
            assertEquals(FusionModePcmRelay.Counts(4, 4), counts)
        }
    }

    @Test fun stalledOutputStillTimesOutAndCancellationDoesNotWaitForDrain() {
        var now = 0L
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.runBuffered(ShortArray(4), { true }, { 4 }, { _, _, _ -> 0 },
                { now += 5 }, { now }, 10)
        }
        var running = true
        val counts = FusionModePcmRelay.runBuffered(ShortArray(4), { running },
            { running = false; 4 }, { _, _, _ -> fail("Cancelled"); 0 }, {})
        assertEquals(FusionModePcmRelay.Counts(4, 0), counts)
    }

    @Test fun negativeReadOrWriteFailsClosed() {
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.runBuffered(ShortArray(4), { true }, { -6 }, { _, _, _ -> 0 }, {})
        }
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.runBuffered(ShortArray(4), { true }, { 4 }, { _, _, _ -> -6 }, {})
        }
    }

    @Test fun diagnosticLinesAreBoundedAndRecoverAfterOversizedInput() {
        val lines = mutableListOf<String>()
        FusionModeProcessStreamDrainer.drain(("x".repeat(2000) + "\nokay\n").byteInputStream(), lines::add)
        assertEquals(listOf("okay"), lines)
    }
}
