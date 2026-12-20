package lightning.dsp.interop.fusionmode

import org.junit.Assert.*
import org.junit.Test

class FusionModeExperimentContractTest {
    private fun args(uid: String = "10322", seconds: String = "30") = arrayOf(
        "--manual-routing-test", "--uids=$uid", "--seconds=$seconds", "--acknowledge-audio-interruption")

    @Test fun autoSuspendIsBoundedToIdleFusionWhileScreenIsOffAndResumesOnWake() {
        assertEquals(30_000L, FusionModeAutoSuspendPolicy.IDLE_SCREEN_OFF_TIMEOUT_MILLIS)
        assertTrue(FusionModeAutoSuspendPolicy.shouldArm(true, true, true, false, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(false, true, true, false, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(true, false, true, false, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(true, true, false, false, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(true, true, true, true, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(true, true, true, false, false))
        assertFalse(FusionModeAutoSuspendPolicy.shouldArm(true, true, true, false, true, screenEventsAvailable = false))
        assertTrue(FusionModeAutoSuspendPolicy.shouldResume(true, true, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldResume(true, false, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldResume(false, true, true))
        assertFalse(FusionModeAutoSuspendPolicy.shouldResume(true, true, false))
    }

    @Test fun fusionModeUsesBoundedPeriodAlignedBuffersInsteadOfLargeFixedFloor() {
        assertEquals(240, FusionModeLatencyPolicy.framesPerBurst("240"))
        assertEquals(240, FusionModeLatencyPolicy.framesPerBurst(null))
        assertEquals(120, FusionModeLatencyPolicy.framesPerBurst("1"))
        assertEquals(960, FusionModeLatencyPolicy.framesPerBurst("4096"))
        assertEquals(960, FusionModeLatencyPolicy.stereoPcmBytes(240))
        assertEquals(1920, FusionModeLatencyPolicy.trackBufferBytes(1280, 240))
        assertEquals(8192, FusionModeLatencyPolicy.trackBufferBytes(8192, 240))
        assertEquals(1296, FusionModeLatencyPolicy.playbackBufferFrames(2886))
        assertEquals(960, FusionModeLatencyPolicy.playbackBufferFrames(960))
        assertThrows(IllegalArgumentException::class.java) { FusionModeLatencyPolicy.playbackBufferFrames(0) }
    }

    @Test fun playbackKeepsFrameworkMinimumAndReservesBoundedHeadroom() {
        assertEquals(3840, FusionModeLatencyPolicy.playbackBufferFrames(5000, 3840))
        assertEquals(15360, FusionModeLatencyPolicy.playbackCapacityBytes(1920, 240))
        assertEquals(20000, FusionModeLatencyPolicy.playbackCapacityBytes(20000, 240))
        val tuner = FusionModePlaybackBufferTuner(1296)
        assertEquals(1296, tuner.targetFrames(3840, 0, 0))
        assertEquals(1296, tuner.targetFrames(3840, 0, 1))
        assertEquals(1440, tuner.targetFrames(3840, 1, 2))
        // Bluetooth restoration can replace the native track with a huge queue.
        assertEquals(1440, tuner.targetFrames(16354, 0, 3))
        assertEquals(1440, tuner.targetFrames(16354, 500, 4))
        assertEquals(960, tuner.targetFrames(960, 500, 5))
        assertEquals(1296, FusionModePlaybackBufferTuner(5000).targetFrames(16354, 0))
        val largeRecommendation = FusionModePlaybackBufferTuner(5000)
        assertEquals(1296, largeRecommendation.targetFrames(16354, 0))
        assertEquals(5000, largeRecommendation.targetFrames(16354, 1))
    }

    @Test fun localDspNeverTurnsBluetoothConstructionCapacityIntoAnEffectiveFloor() {
        val floor = FusionModeLatencyPolicy.recoveryFloorFrames(16354, localDsp = true)
        assertEquals(1296, floor)
        assertEquals(16354, FusionModeLatencyPolicy.recoveryFloorFrames(16354, localDsp = false))
        val tuner = FusionModePlaybackBufferTuner(floor)
        assertEquals(1296, tuner.targetFrames(16354, 0, 0))
        assertEquals(1440, tuner.targetFrames(16354, 1, 1))
        assertEquals(1296, tuner.targetFrames(16354, 1, 30_000_000_001))
        // Counter reset and capacity growth during device restoration must not
        // resurrect the obsolete Bluetooth recommendation.
        assertEquals(1296, tuner.targetFrames(32768, 0, 31_000_000_000))
        assertEquals(1440, tuner.targetFrames(32768, 1, 32_000_000_000))
        assertEquals(1296, tuner.targetFrames(32768, 1, 62_000_000_000))
    }

    @Test fun normalModeStartsAt27MsAndAdds3MsPerUnderrunUpTo30Ms() {
        val tuner = FusionModePlaybackBufferTuner(1296)
        assertEquals(1296, tuner.targetFrames(3840, 0, 0))
        assertEquals(1440, tuner.targetFrames(3840, 1, 1))
        assertEquals(1440, tuner.targetFrames(3840, 2, 2))
        assertEquals(1440, tuner.targetFrames(3840, 3, 3))
    }

    @Test fun stabilityModeStartsAt30MsAndGrowsBy20MsUpTo80Ms() {
        val tuner = FusionModePlaybackBufferTuner(1296, stabilityMode = true)
        assertEquals(1440, tuner.targetFrames(3840, 100, 0))
        assertEquals(2400, tuner.targetFrames(3840, 101, 1))
        assertEquals(3360, tuner.targetFrames(3840, 102, 2))
        assertEquals(3840, tuner.targetFrames(3840, 103, 3))
        assertEquals(3840, tuner.targetFrames(3840, 104, 4))
    }

    @Test fun bothModesReduceBy5MsAfter30SecondsWithoutNewUnderruns() {
        val normal = FusionModePlaybackBufferTuner(1296)
        assertEquals(1296, normal.targetFrames(3840, 0, 0))
        assertEquals(1440, normal.targetFrames(3840, 1, 1))
        assertEquals(1440, normal.targetFrames(3840, 2, 2))
        assertEquals(1440, normal.targetFrames(3840, 2, 30_000_000_001))
        assertEquals(1296, normal.targetFrames(3840, 2, 30_000_000_002))
        val stable = FusionModePlaybackBufferTuner(1296, stabilityMode = true)
        assertEquals(1440, stable.targetFrames(3840, 1, 0))
        assertEquals(2400, stable.targetFrames(3840, 2, 1))
        assertEquals(2160, stable.targetFrames(3840, 2, 30_000_000_001))
        assertEquals(1920, stable.targetFrames(3840, 2, 60_000_000_001))
        assertEquals(1680, stable.targetFrames(3840, 2, 90_000_000_001))
        assertEquals(1440, stable.targetFrames(3840, 2, 120_000_000_001))
        assertEquals(1440, stable.targetFrames(3840, 2, 150_000_000_001))
    }

    @Test fun healthyRelayKeepsLowLatencyBufferWithoutAnyIncrease() {
        val tuner = FusionModePlaybackBufferTuner(1296)
        assertEquals(1296, tuner.targetFrames(3840, 0, 0))
        assertEquals(1296, tuner.targetFrames(3840, 0, 120_000_000_000))
    }

    @Test fun audioSchedulingFailureDoesNotPreventRelayFallback() {
        var requested = false
        assertTrue(FusionModeRelayScheduling.requestAudioPriority { requested = true })
        assertTrue(requested)
        assertFalse(FusionModeRelayScheduling.requestAudioPriority { throw SecurityException() })
        assertFalse(FusionModeRelayScheduling.requestAudioPriority { throw IllegalArgumentException() })
    }

    @Test fun periodicDiagnosticsRemainBoundedDuringPlaybackBackpressure() {
        var clock = 0L
        var reports = 0
        var running = true
        val counts = FusionModePcmRelay.run(ShortArray(2), { running }, { 2 }, { _, _, _ -> 0 },
            idle = { clock += 5; if (clock == 25L) running = false }, nowNanos = { clock },
            onProgress = { _, progress, _ -> reports++; assertEquals(2L, progress.readSamples) },
            progressIntervalNanos = 10)
        assertEquals(2, reports)
        assertEquals(FusionModePcmRelay.Counts(2, 0), counts)
    }

    @Test fun explicitAppUidsAreRequiredAndDeduplicated() {
        assertEquals(setOf(10322, 110654), FusionModeExperimentConfig.parse(args("10322,110654,10322")).uids)
        for (uids in listOf("0", "1000", "2000", "99000", "10322,0", "", "-89678", "not-a-uid", "2147483648", List(17) { "10322" }.joinToString(","))) {
            assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parse(args(uids)) }
        }
    }
    @Test fun invocationIsOptInAndTimeBounded() {
        assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parse(emptyArray()) }
        assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parse(args().dropLast(1).toTypedArray()) }
        for (seconds in listOf("0", "4", "91", "2147483647")) {
            assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parse(args(seconds = seconds)) }
        }
    }
    @Test fun partialWritesDrainBeforeNextCaptureAndPreserveSamples() {
        var running = true
        var reads = 0
        val output = mutableListOf<Short>()
        val counts = FusionModePcmRelay.run(ShortArray(4), { running }, { buffer ->
            reads++
            assertEquals(1, reads)
            shortArrayOf(1,2,3,4).copyInto(buffer)
            4
        }, { block, offset, count ->
            val written = minOf(2, count)
            output.addAll(block.slice(offset until offset + written))
            if (output.size == 4) running = false
            written
        }, { fail("No idle expected") })
        assertEquals(listOf<Short>(1,2,3,4), output)
        assertEquals(FusionModePcmRelay.Counts(4,4), counts)
    }
    @Test fun emptyReadsAndBackpressureDoNotSpinOrAllocateMoreAudio() {
        var reads = 0
        var idles = 0
        val result = FusionModePcmRelay.run(ShortArray(2), { idles < 3 }, { reads++; 0 },
            { _,_,_ -> fail("Must not write an empty capture"); 0 }, { idles++ })
        assertEquals(3, reads)
        assertEquals(FusionModePcmRelay.Counts(0,0), result)
    }
    @Test fun negativeCaptureAndPlaybackStatusesFailInsteadOfReplayingStaleAudio() {
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.run(ShortArray(2), { true }, { -6 }, { _,_,_ -> 0 }, {})
        }
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.run(ShortArray(2), { true }, { 2 }, { _,_,_ -> -6 }, {})
        }
    }
    @Test fun cancellationInterruptsBackpressure() {
        var running = true
        var reads = 0
        val counts = FusionModePcmRelay.run(ShortArray(2), { running }, { reads++; 2 },
            { _,_,_ -> 0 }, { running = false })
        assertEquals(1, reads)
        assertEquals(FusionModePcmRelay.Counts(2,0), counts)
    }
    @Test fun stalledPlaybackFailsAndPartialProgressResetsTheDeadline() {
        var clock = 0L
        var writes = 0
        assertThrows(IllegalStateException::class.java) {
            FusionModePcmRelay.run(ShortArray(2), { true }, { 2 }, { _, _, _ ->
                writes++
                if (writes == 2) 1 else 0
            }, { clock += 6 }, { clock }, 10)
        }
        // The second write progresses at t=6; the stall expires at t=18,
        // not t=12 from the start of the block.
        assertEquals(5, writes)
        assertEquals(18L, clock)
    }

    @Test fun ownerCommandsAreBoundedAndRequireCompleteLines() {
        assertEquals("READY", FusionModeControlProtocol.readCommand("READY\n".reader()))
        assertEquals("STOP", FusionModeControlProtocol.readCommand("STOP\n".reader()))
        assertNull(FusionModeControlProtocol.readCommand("READY".reader()))
        assertNull(FusionModeControlProtocol.readCommand(("x".repeat(17) + "\n").reader()))
        assertEquals("x".repeat(200), FusionModeControlProtocol.readCommand(("x".repeat(200) + "\n").reader(), 256))
        assertNull(FusionModeControlProtocol.readCommand(("x".repeat(257) + "\n").reader(), 256))
        assertNull(FusionModeControlProtocol.readCommand("READY\r\n".reader()))
    }

    @Test fun supervisedUidSetIsBoundedSeparatelyFromManualTest() {
        val limit = FusionModeExperimentConfig.MAX_SUPERVISED_UIDS
        val many = (10000 until 10000 + limit).joinToString(",")
        assertEquals(limit, FusionModeExperimentConfig.parseUids("--uids=$many", limit).size)
        assertEquals(651, FusionModeExperimentConfig.parseUids("--uids=" + (10000..10650).joinToString(","), limit).size)
        assertThrows(IllegalArgumentException::class.java) {
            FusionModeExperimentConfig.parseUids("--uids=$many,11024", limit)
        }
    }

    @Test fun exclusionsRequireRootAndFitNativeCriterionLimit() {
        assertEquals(setOf(0, 10001, 10322), FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=0,10001,10322"))
        assertEquals(16, FusionModeExperimentConfig.maxExcludedUids(false))
        assertEquals(13, FusionModeExperimentConfig.maxExcludedUids(true))
        assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=10001") }
        assertThrows(IllegalArgumentException::class.java) {
            FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=0," + (10001..10017).joinToString(","))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=0," + (10001..10013).joinToString(","), true)
        }
    }

    @Test fun pixelAndroid17AudioFlingerEffectChainDumpIsAccepted() {
        val dump = """
            Start begin: 11-11 15:45:34.833
            Output thread 0xb400007c44f8a790, name AudioOut_D, tid 4673, type 0 (MIXER):
              0 Effect Chains
            Output thread 0xb400007c44d60790, name AudioOut_15, tid 4701, type 0 (MIXER):
              1 Effect Chains
                Effect ID 19:
                  UUID: ${FusionModeEffectInventory.EFFECT_UUID}
        """.trimIndent()
        assertEquals(1, FusionModeEffectInventory.count(dump))
        assertEquals(0, FusionModeEffectInventory.count(dump.substringBefore("UUID:")))
    }

    @Test fun unknownOrIncompleteEffectInventoryFailsClosed() {
        assertNull(FusionModeEffectInventory.count("Start begin: today\nAudio service unavailable"))
        assertNull(FusionModeEffectInventory.count("Permission Denial: can't dump AudioFlinger"))
        assertNull(FusionModeEffectInventory.count(""))
    }

    @Test fun legacyFactoryDescriptorDoesNotCountButFrameworkChainDoes() {
        val uuid = FusionModeEffectInventory.EFFECT_UUID
        val catalog = "Libraries loaded:\n  LightningDSP v6\n    UUID: $uuid\n"
        val clients = "Client Allocators:\nNotification Clients:\n"
        val empty = "Output thread:\n  0 Effect Chains\n"
        val sessionZero = "  1 Effect Chains\n    1 effects for session 0\n" +
            "  Effect ID 11:\n    Descriptor:\n    - UUID: $uuid\n"
        assertEquals(0, FusionModeEffectInventory.count(catalog + clients + empty))
        assertEquals(1, FusionModeEffectInventory.count(catalog + clients + sessionZero))
        assertEquals(1, FusionModeEffectInventory.count(catalog + empty))
        assertEquals(2, FusionModeEffectInventory.count(catalog + sessionZero + clients))
    }

}
