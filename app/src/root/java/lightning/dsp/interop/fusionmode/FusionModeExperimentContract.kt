package lightning.dsp.interop.fusionmode

/** Explicit, bounded manual experiment. Nothing in the app automatically invokes this entry point. */
internal data class FusionModeExperimentConfig(
    val uids: Set<Int>,
    val seconds: Int,
    val excludeUids: Boolean = false,
    val userId: Int = 0,
    val ownerUid: Int = -1,
    val includeSystemSounds: Boolean = false,
    val localDsp: Boolean = false,
    val stabilityMode: Boolean = false,
    val ownerExternalFiles: String = "",
    val userIds: Set<Int> = setOf(userId),
    val directPolicyUpdates: Boolean = false,
    val fusionMediaKeyToggle: Boolean = false,
) {
    companion object {
        const val MAX_SUPERVISED_UIDS = 1024
        // Media, game, and unknown are always matched; system sounds add notification,
        // notification-event, and sonification usages. Every allowed user shares the 20-rule cap.
        const val MAX_EXCLUDED_UIDS = 16
        // Transport safety bounds for the API 37 direct-AIDL path, not a policy limit.
        const val MAX_DIRECT_POLICY_EXCLUSIONS = 8192
        const val MAX_DIRECT_POLICY_UPDATE_CHARS = 100_000
        fun maxExcludedUids(includeSystemSounds: Boolean, userCount: Int = 1): Int {
            require(userCount in 1..8)
            return 20 - userCount - 3 - if (includeSystemSounds) 3 else 0
        }

        fun parseUserIds(value: String): Set<Int> {
            val users = value.split(',').map { it.toInt() }
            require(users.size in 1..8 && users.distinct().size == users.size && users.all { it in 0..21473 })
            return users.toSet()
        }

        fun parseExcludedUids(argument: String, includeSystemSounds: Boolean = false, userCount: Int = 1,
                              directPolicyUpdates: Boolean = false): Set<Int> {
            require(argument.startsWith("--exclude-uids=") && userCount in 1..8)
            val limit = if (directPolicyUpdates) MAX_DIRECT_POLICY_EXCLUSIONS else maxExcludedUids(includeSystemSounds, userCount)
            require(argument.length <= if (directPolicyUpdates) MAX_DIRECT_POLICY_UPDATE_CHARS else 256)
            val values = argument.removePrefix("--exclude-uids=").split(',').map { it.toInt() }
            require(values.size in 1..limit && values.distinct().size == values.size &&
                0 in values && values.all {
                it == 0 || (it >= 0 && it % 100000 in 10000..19999)
            }) { "Invalid or excessive UID exclusions" }
            return values.toSet()
        }
        fun parse(args: Array<String>): FusionModeExperimentConfig {
            require(args.size == 4 && args[0] == "--manual-routing-test" &&
                args[3] == "--acknowledge-audio-interruption") { "Explicit manual routing acknowledgement required" }
            require(args[1].startsWith("--uids=") && args[2].startsWith("--seconds="))
            val values = parseUids(args[1], 16)
            val seconds = args[2].removePrefix("--seconds=").toInt()
            require(seconds in 5..90) { "Experiment duration must be between 5 and 90 seconds" }
            return FusionModeExperimentConfig(values, seconds)
        }

        fun parseUids(argument: String, limit: Int): Set<Int> {
            require(argument.startsWith("--uids=") && limit in 1..MAX_SUPERVISED_UIDS)
            val values = argument.removePrefix("--uids=").split(',').map { it.toInt() }
            require(values.size in 1..limit && values.all { it >= 0 && it % 100000 in 10000..19999 }) {
                "Only bounded explicit application UIDs are accepted"
            }
            return values.toSet()
        }
    }
}

/** Guard for the Fusion-only idle suspension lifecycle. */
internal object FusionModeAutoSuspendPolicy {
    const val IDLE_SCREEN_OFF_TIMEOUT_MILLIS = 30_000L

    fun shouldArm(enabled: Boolean, fusionRequested: Boolean, relayRunning: Boolean,
                  screenInteractive: Boolean, playbackIdle: Boolean,
                  screenEventsAvailable: Boolean = true): Boolean =
        enabled && fusionRequested && relayRunning && !screenInteractive && playbackIdle && screenEventsAvailable

    fun shouldResume(fusionRequested: Boolean, screenInteractive: Boolean,
                     suspendedForIdle: Boolean): Boolean =
        fusionRequested && screenInteractive && suspendedForIdle
}

/** One fixed-size buffer; partial writes are drained before reading the next block. */
internal object FusionModePcmRelay {
    // A few PCM16 counts are below -78 dBFS and can come from DSP quantization noise.
    const val SILENCE_SAMPLE_FLOOR = 4
    /** Non-blocking capture/playback pump. Spare capacity is not a prefill target.
     * Backpressure is capped at four quanta. An explicit pause may drain without feeding more DSP-only tail. */
    fun runBuffered(
        buffer: ShortArray,
        shouldContinue: () -> Boolean,
        read: (ShortArray) -> Int,
        write: (ShortArray, Int, Int) -> Int,
        idle: () -> Unit,
        nowNanos: () -> Long = System::nanoTime,
        maxWriteStallNanos: Long = 2_000_000_000L,
        onProgress: (Long, Counts, Long) -> Unit = { _, _, _ -> },
        progressIntervalNanos: Long = 5_000_000_000L,
        beforePump: () -> Unit = {},
        idlePlaybackTimeoutNanos: Long = Long.MAX_VALUE,
        hasActivePcm: (ShortArray, Int) -> Boolean = { _, _ -> true },
        hasActiveSourcePlayback: () -> Boolean? = { null },
        onPlaybackIdle: () -> Unit = {},
        onPlaybackResume: () -> Unit = {},
        onPlaybackStateChanged: (Boolean) -> Unit = {},
        shouldSuspendWhenIdle: () -> Long? = { null },
        onIdleSuspendDecision: (Long, Boolean) -> Unit = { _, _ -> },
        suspendConfirmationNanos: Long = 100_000_000L,
        startPlaybackIdle: Boolean = false,
        hasPlaybackTail: (ShortArray, Int) -> Boolean = { _, _ -> false },
        shouldDrainAfterPause: () -> Boolean = { false },
    ): Counts {
        require(buffer.isNotEmpty() && buffer.size <= 65536)
        require(maxWriteStallNanos > 0 && progressIntervalNanos > 0 && idlePlaybackTimeoutNanos > 0 &&
            suspendConfirmationNanos >= 0)
        val queue = ShortArray(buffer.size * 4)
        var head = 0
        var queued = 0
        var readSamples = 0L
        var writtenSamples = 0L
        var discardedSilentSamples = 0L
        var discardedPostPauseSamples = 0L
        // Allocate the ring before the caller starts capture. Otherwise the
        // first PCM can queue up while the relay is still being prepared.
        beforePump()
        var lastReport = nowNanos()
        var lastActivity = lastReport
        var playbackIdle = startPlaybackIdle
        var suspendStateIdle = startPlaybackIdle
        onPlaybackStateChanged(playbackIdle)
        var drainingAfterPause = false
        var lastRead = lastReport
        var lastWriteProgress = lastReport
        var maxReadGap = 0L
        var evaluatedSuspendId = 0L
        var confirmingSuspendId = 0L
        var suspendConfirmStartedNanos = 0L
        while (shouldContinue()) {
            var progressed = false
            // Unlike the serial pump, a partial/zero write does not prevent the
            // next capture read while bounded spare capacity remains.
            if (queue.size - queued >= buffer.size) {
                val now = nowNanos()
                maxReadGap = maxOf(maxReadGap, now - lastRead)
                lastRead = now
                val count = read(buffer)
                check(count in 0..buffer.size) { "Mixer capture failed: $count" }
                if (count > 0) {
                    readSamples += count
                    // Capture can lead the asynchronous player observer. In particular, do
                    // not drop the first block from a short sound just because it says idle.
                    val platformActive = hasActiveSourcePlayback()
                    val sourceActive = platformActive == true || hasActivePcm(buffer, count)
                    drainingAfterPause = !playbackIdle && platformActive == false &&
                        !sourceActive && shouldDrainAfterPause()
                    val tailActive = !drainingAfterPause && !playbackIdle && !sourceActive &&
                        hasPlaybackTail(buffer, count)
                    if (sourceActive || tailActive) lastActivity = now
                    if (drainingAfterPause) {
                        // The entire dry block is silent. Keep already queued PCM in order,
                        // but don't let a new DSP-only tail keep transport marked as playing.
                        discardedPostPauseSamples += count
                    } else if (sourceActive || (!playbackIdle && now - lastActivity < idlePlaybackTimeoutNanos)) {
                        if (playbackIdle) {
                            onPlaybackResume()
                            playbackIdle = false
                            suspendStateIdle = false
                            onPlaybackStateChanged(false)
                        }
                        if (queued == 0) lastWriteProgress = now
                        val tail = (head + queued) % queue.size
                        val first = minOf(count, queue.size - tail)
                        buffer.copyInto(queue, tail, 0, first)
                        buffer.copyInto(queue, 0, first, count)
                        queued += count
                        progressed = true
                    } else {
                        // Stop feeding silence before waiting for the queue to empty.
                        // The capture clock can otherwise refill every slot we drain.
                        discardedSilentSamples += count
                    }
                }
            }
            if (!shouldContinue()) break
            if (queued > 0) {
                val count = minOf(queued, queue.size - head, buffer.size)
                val written = write(queue, head, count)
                check(written in 0..count) { "Mixer playback failed: $written" }
                if (written > 0) {
                    head = (head + written) % queue.size
                    queued -= written
                    writtenSamples += written
                    lastWriteProgress = nowNanos()
                    progressed = true
                } else check(nowNanos() - lastWriteProgress < maxWriteStallNanos) {
                    "Mixer playback stalled"
                }
            }
            val now = nowNanos()
            val platformActive = hasActiveSourcePlayback()
            if (platformActive == true) {
                lastActivity = now
                // Playback discovery can become active before PCM arrives. Mark
                // suspension eligibility active without starting AudioTrack early.
                if (suspendStateIdle) {
                    suspendStateIdle = false
                    onPlaybackStateChanged(false)
                }
            }
            if (drainingAfterPause && (platformActive != false || !shouldDrainAfterPause())) {
                drainingAfterPause = false
            }
            if (!playbackIdle && queued == 0 &&
                (drainingAfterPause || now - lastActivity >= idlePlaybackTimeoutNanos)) {
                onPlaybackIdle()
                playbackIdle = true
                suspendStateIdle = true
                onPlaybackStateChanged(true)
                drainingAfterPause = false
            }
            if (playbackIdle && !suspendStateIdle && queued == 0 && platformActive != true &&
                now - lastActivity >= idlePlaybackTimeoutNanos) {
                suspendStateIdle = true
                onPlaybackStateChanged(true)
            }
            val suspendId = shouldSuspendWhenIdle()
            if (suspendId != null && suspendId > evaluatedSuspendId) {
                val sufficientlyIdle = playbackIdle && queued == 0 && platformActive != true &&
                    now - lastActivity >= idlePlaybackTimeoutNanos
                if (!sufficientlyIdle) {
                    evaluatedSuspendId = suspendId
                    confirmingSuspendId = 0L
                    onIdleSuspendDecision(suspendId, false)
                } else if (confirmingSuspendId != suspendId) {
                    confirmingSuspendId = suspendId
                    suspendConfirmStartedNanos = now
                } else if (now - suspendConfirmStartedNanos >= suspendConfirmationNanos) {
                    evaluatedSuspendId = suspendId
                    onIdleSuspendDecision(suspendId, true)
                    return Counts(readSamples, writtenSamples, discardedSilentSamples, discardedPostPauseSamples)
                }
            }
            if (now - lastReport >= progressIntervalNanos) {
                onProgress(now, Counts(readSamples, writtenSamples, discardedSilentSamples, discardedPostPauseSamples),
                    maxOf(maxReadGap, now - lastRead))
                lastReport = now
                maxReadGap = 0L
            }
            if (!progressed) idle()
        }
        return Counts(readSamples, writtenSamples, discardedSilentSamples, discardedPostPauseSamples)
    }
    /** Ignore only PCM16 quantization-level noise; quiet audio and DSP tails remain active. */
    fun hasSignalAboveSilenceFloor(buffer: ShortArray, count: Int): Boolean {
        require(count in 0..buffer.size)
        for (index in 0 until count) {
            val sample = buffer[index].toInt()
            if (sample > SILENCE_SAMPLE_FLOOR || sample < -SILENCE_SAMPLE_FLOOR) return true
        }
        return false
    }
    data class Counts(
        val readSamples: Long,
        val writtenSamples: Long,
        val discardedSilentSamples: Long = 0,
        val discardedPostPauseSamples: Long = 0,
    )
    fun run(
        buffer: ShortArray,
        shouldContinue: () -> Boolean,
        read: (ShortArray) -> Int,
        write: (ShortArray, Int, Int) -> Int,
        idle: () -> Unit,
        nowNanos: () -> Long = System::nanoTime,
        maxWriteStallNanos: Long = 2_000_000_000L,
        onProgress: (Long, Counts, Long) -> Unit = { _, _, _ -> },
        progressIntervalNanos: Long = 5_000_000_000L,
    ): Counts {
        require(buffer.isNotEmpty())
        require(maxWriteStallNanos > 0 && progressIntervalNanos > 0)
        var readSamples = 0L
        var writtenSamples = 0L
        var lastReport = nowNanos()
        var lastRead = lastReport
        var maxReadGap = 0L
        fun progress() {
            val now = nowNanos()
            if (now - lastReport >= progressIntervalNanos) {
                onProgress(now, Counts(readSamples, writtenSamples), maxOf(maxReadGap, now - lastRead))
                lastReport = now
                maxReadGap = 0L
            }
        }
        while (shouldContinue()) {
            val readTime = nowNanos()
            maxReadGap = maxOf(maxReadGap, readTime - lastRead)
            lastRead = readTime
            progress()
            val count = read(buffer)
            check(count in 0..buffer.size) { "Mixer capture failed: $count" }
            if (count == 0) { idle(); continue }
            readSamples += count
            var offset = 0
            var lastProgress = nowNanos()
            while (offset < count && shouldContinue()) {
                val written = write(buffer, offset, count - offset)
                check(written in 0..(count - offset)) { "Mixer playback failed: $written" }
                if (written == 0) {
                    check(nowNanos() - lastProgress < maxWriteStallNanos) { "Mixer playback stalled" }
                    progress()
                    idle()
                } else {
                    offset += written
                    writtenSamples += written
                    lastProgress = nowNanos()
                }
            }
        }
        return Counts(readSamples, writtenSamples)
    }
}

/** Keep the relay quantum aligned with the device's output period instead of buffering 40+ ms. */
internal object FusionModeLatencyPolicy {
    const val CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val DEFAULT_FRAMES_PER_BURST = 240 // 5 ms at 48 kHz
    const val MIN_FRAMES_PER_BURST = 120
    const val MAX_FRAMES_PER_BURST = 960
    const val TARGET_PLAYBACK_BUFFER_FRAMES = 1296 // 27 ms at 48 kHz; platform may clamp
    const val STABILITY_MIN_PLAYBACK_BUFFER_FRAMES = 1440 // 30 ms at 48 kHz
    const val PLAYBACK_BUFFER_RECOVERY_STEP_FRAMES = 144 // 3 ms at 48 kHz
    const val STABILITY_PLAYBACK_BUFFER_RECOVERY_STEP_FRAMES = 960 // 20 ms at 48 kHz
    const val PLAYBACK_BUFFER_DOWNSHIFT_STEP_FRAMES = 240 // 5 ms at 48 kHz
    const val PLAYBACK_BUFFER_STABLE_NANOS = 30_000_000_000L
    const val MAX_EFFECTIVE_PLAYBACK_BUFFER_FRAMES = 1440 // 30 ms target ceiling for normal Fusion
    const val MAX_STABILITY_PLAYBACK_BUFFER_FRAMES = 3840 // 80 ms target ceiling for Stability Mode
    const val PLAYBACK_BUFFER_CAPACITY_FRAMES = 3840 // 80 ms reserved capacity, not queued audio
    const val PLAYBACK_TRACK_IDLE_TIMEOUT_NANOS = 500_000_000L

    fun maxEffectivePlaybackBufferFrames(stabilityMode: Boolean): Int =
        if (stabilityMode) MAX_STABILITY_PLAYBACK_BUFFER_FRAMES else MAX_EFFECTIVE_PLAYBACK_BUFFER_FRAMES

    fun playbackBufferRecoveryStepFrames(stabilityMode: Boolean): Int =
        if (stabilityMode) STABILITY_PLAYBACK_BUFFER_RECOVERY_STEP_FRAMES else PLAYBACK_BUFFER_RECOVERY_STEP_FRAMES

    fun playbackBufferFrames(capacityFrames: Int, minimumFrames: Int = 1): Int {
        require(capacityFrames > 0 && minimumFrames > 0)
        return minOf(capacityFrames, maxOf(minimumFrames, TARGET_PLAYBACK_BUFFER_FRAMES))
    }

    /** Creation recommendations (especially Bluetooth) must not become the local
     * DSP track's effective queue floor. The platform still clamps each request. */
    fun recoveryFloorFrames(constructionMinimumFrames: Int, localDsp: Boolean): Int {
        require(constructionMinimumFrames > 0)
        return if (localDsp) TARGET_PLAYBACK_BUFFER_FRAMES else constructionMinimumFrames
    }

    /** Reserve bounded headroom, not a growing queue. The effective size starts smaller. */
    fun playbackCapacityBytes(minimumBytes: Int, framesPerBurst: Int): Int =
        maxOf(trackBufferBytes(minimumBytes, framesPerBurst),
            PLAYBACK_BUFFER_CAPACITY_FRAMES * CHANNELS * BYTES_PER_SAMPLE)

    fun framesPerBurst(outputFramesPerBuffer: String?): Int =
        outputFramesPerBuffer?.toIntOrNull()?.coerceIn(MIN_FRAMES_PER_BURST, MAX_FRAMES_PER_BURST)
            ?: DEFAULT_FRAMES_PER_BURST

    fun stereoPcmBytes(frames: Int): Int {
        require(frames in 1..(MAX_FRAMES_PER_BURST * 2))
        return frames * CHANNELS * BYTES_PER_SAMPLE
    }

    fun trackBufferBytes(minimumBytes: Int, framesPerBurst: Int): Int {
        require(minimumBytes > 0)
        // Two periods give AudioTrack a scheduling margin without the old fixed 8 KiB floor.
        return maxOf(minimumBytes, stereoPcmBytes(framesPerBurst * 2))
    }
}

/** Bounded pipe framing; EOF, malformed and overlong commands all fail closed. */
internal object FusionModeControlProtocol {
    fun readCommand(input: java.io.Reader, maxLength: Int = 16): String? {
        val command = StringBuilder()
        while (true) {
            val char = input.read()
            if (char < 0) return null
            if (char == '\n'.code) return command.toString()
            if (char == '\r'.code || command.length == maxLength) return null
            command.append(char.toChar())
        }
    }
}

/** Follow shared-memory underrun counters and reapply the bound after a route restores the track. */
internal class FusionModePlaybackBufferTuner(
    private val minimumFrames: Int,
    private val stabilityMode: Boolean = false,
) {
    private var previousUnderruns: Int? = null
    private var lastAdjustmentNanos: Long? = null
    // getMinBufferSize sizes construction capacity, not a mandatory effective floor.
    // Let AudioTrack clamp the request; add headroom gradually after underruns.
    private var target = initialTarget()

    init { require(minimumFrames > 0) }

    fun targetFrames(capacity: Int, underruns: Int, nowNanos: Long = System.nanoTime()): Int {
        require(capacity > 0 && underruns >= 0)
        val previous = previousUnderruns
        if (previous != null && underruns > previous) {
            // Add headroom in small steps. The separately reserved track capacity is
            // not itself queued audio. A platform-required minimum may exceed
            // this target and is reported by the effective size returned from
            // AudioTrack.setBufferSizeInFrames().
            val ceiling = maxOf(minimumFrames,
                FusionModeLatencyPolicy.maxEffectivePlaybackBufferFrames(stabilityMode)).toLong()
            val base = maxOf(target, recoveryTarget()).toLong()
            // Apply one headroom step per observed poll, rather than multiplying
            // by a large cumulative-counter jump after route changes.
            val increase = FusionModeLatencyPolicy.playbackBufferRecoveryStepFrames(stabilityMode).toLong()
            target = minOf(ceiling, base + increase).toInt()
            lastAdjustmentNanos = nowNanos
        } else if (lastAdjustmentNanos?.let { nowNanos - it >= FusionModeLatencyPolicy.PLAYBACK_BUFFER_STABLE_NANOS } == true) {
            // After 30 seconds without a new underrun, release one step of
            // headroom. If that probe fails, the next underrun raises it again.
            target = maxOf(
                recoveryTarget(),
                target - FusionModeLatencyPolicy.PLAYBACK_BUFFER_DOWNSHIFT_STEP_FRAMES,
            )
            lastAdjustmentNanos = nowNanos
        }
        // A counter reset can occur when AudioTrack restores itself; keep the safe
        // bounded margin but do not mistake the reset for thousands of new xruns.
        previousUnderruns = underruns
        return minOf(capacity, target)
    }

    private fun initialTarget() = if (stabilityMode) {
        FusionModeLatencyPolicy.STABILITY_MIN_PLAYBACK_BUFFER_FRAMES
    } else {
        FusionModeLatencyPolicy.TARGET_PLAYBACK_BUFFER_FRAMES
    }

    private fun recoveryTarget() = maxOf(minimumFrames, initialTarget())
}

internal object FusionModeRelayScheduling {
    fun requestAudioPriority(promote: () -> Unit): Boolean = try {
        promote()
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}
