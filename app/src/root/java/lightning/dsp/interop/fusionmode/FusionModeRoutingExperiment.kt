package lightning.dsp.interop.fusionmode

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import lightning.dsp.volumemanager.backend.PrivilegedVolumeContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Root app_process relay for the manual experiment and supervised Fusion Mode.
 * Uses LOOP_BACK alone (never LOOP_BACK|RENDER), avoiding intentional duplicate rendering.
 * Unknown/denied platform APIs fail closed. No capture-policy changes or recording files.
 */
object FusionModeRoutingExperiment {
    private const val EFFECT_UUID = FusionModeEffectInventory.EFFECT_UUID
    // AudioFlinger dumps can take longer on slower/vendor-modified devices.
    // This is a startup-only bounded probe; Fusion still fails closed if it
    // cannot verify the complete effect inventory.
    internal const val EFFECT_INVENTORY_DUMP_TIMEOUT_SECONDS = 10
    private const val MAX_EFFECT_INVENTORY_DUMP_BYTES = 2 * 1024 * 1024

    @JvmStatic fun main(args: Array<String>) {
        var exitCode = 0
        try {
            runMain(args)
        } catch (error: Throwable) {
            exitCode = 1
            android.util.Log.e("LightningDSP_FusionMode", "Helper initialization or routing failed", error)
            System.err.println("Fusion Mode helper failed: ${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}")
            println("APP_MIXER:FAILED ${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}")
        } finally {
            System.out.flush()
            System.err.flush()
        }
        // This is a dedicated app_process; Binder threads must not keep an exited
        // relay alive after its cleanup (or an unsuccessful startup).
        kotlin.system.exitProcess(exitCode)
    }

    private fun runMain(args: Array<String>) {
        if (args.isEmpty()) {
            println("Fusion Mode routing helper. See poc/app-mixer-mode/ROUTING-EXPERIMENT.md")
            return
        }
        if (args.size == 3 && args[0] == "--local-dsp-files-preflight") {
            check(Process.myUid() == 0)
            if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper()
            val path = String(Base64.decode(args[2], Base64.URL_SAFE), Charsets.UTF_8)
            FusionModeLocalDsp.verifyFileAccess(PrivilegedVolumeContext.obtain(), args[1].toInt(), path)
            println("APP_MIXER:FILES_OK (read-only; no DSP instance or route created)")
            return
        }
        val directPolicyUpdates = args.size == 12 && args.last() == "--direct-policy-updates"
        val supervised = (args.size == 11 || directPolicyUpdates) &&
            args[7].matches(Regex("--stability-mode=[01]")) &&
            args[8].matches(Regex("--fusion-media-key-toggle=[01]")) && args[9] == "--local-dsp" &&
            args[10].startsWith("--owner-external-b64=") && args[0] == "--supervised" &&
            args[1].startsWith("--exclude-uids=") && args[2].startsWith("--user=") &&
            args[3].startsWith("--owner=") && args[4].startsWith("--owner-pid=") &&
            args[5].startsWith("--owner-start=") && args[6].matches(Regex("--include-system-sounds=[01]"))
        val config = if (supervised) FusionModeExperimentConfig(
            FusionModeExperimentConfig.parseExcludedUids(args[1], args[6].endsWith("=1"),
                FusionModeExperimentConfig.parseUserIds(args[2].removePrefix("--user=")).size, directPolicyUpdates), 90, excludeUids = true,
            directPolicyUpdates = directPolicyUpdates,
            userId = args[3].removePrefix("--owner=").toInt() / 100000,
            userIds = FusionModeExperimentConfig.parseUserIds(args[2].removePrefix("--user=")),
            ownerUid = args[3].removePrefix("--owner=").toInt(),
            includeSystemSounds = args[6].endsWith("=1"), localDsp = true,
            stabilityMode = args[7].endsWith("=1"),
            fusionMediaKeyToggle = args[8].endsWith("=1"),
            ownerExternalFiles = String(Base64.decode(args[10].removePrefix("--owner-external-b64="), Base64.URL_SAFE), Charsets.UTF_8))
        else FusionModeExperimentConfig.parse(args)
        if (supervised) require(config.ownerUid in config.uids && config.ownerUid / 100000 in config.userIds && config.ownerUid % 100000 in 10000..19999)
        check(Process.myUid() == 0) { "A separately authorized root app_process is required" }
        val stop = AtomicBoolean(false)
        if (supervised) {
            val owner = FusionModeOwnerIdentity(args[4].removePrefix("--owner-pid=").toInt(),
                config.ownerUid, args[5].removePrefix("--owner-start=").toLong())
            check(FusionModeOwnerIdentity.read(owner.pid) == owner) { "Fusion Mode owner is no longer valid" }
            FusionModeOwnerWatchdog.start(owner, stop)
        }
        // Do not relax hidden-API enforcement: unavailable APIs abort before routing.
        if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper()
        val context = PrivilegedVolumeContext.obtain()
        try {
            checkNoExistingEffects()
        } catch (error: Throwable) {
            // This preflight runs before AudioPolicy registration. In supervised mode,
            // acknowledge that no route was created so the owner can safely release its
            // exclusive session lease instead of fencing DSP indefinitely.
            if (!supervised) throw error
            println("APP_MIXER:FAILED ${error.message.orEmpty().take(160)}")
            println("APP_MIXER:RELEASED (preflight failed before route registration)")
            System.out.flush()
            return
        }
        val commands = ArrayBlockingQueue<String>(1)
        val updater = AtomicReference<((Set<Int>, Boolean, Set<Int>) -> Boolean)?>(null)
        val idleSuspendRequestId = AtomicLong(0L)
        val idleSuspendDecisionId = AtomicLong(0L)
        val idleSuspendDecisionWasIdle = AtomicBoolean(false)
        val reportedIdleSuspendDecisionId = AtomicLong(0L)
        Thread {
            try {
                val input = System.`in`.bufferedReader()
                if (supervised) {
                    val command = FusionModeControlProtocol.readCommand(input)
                    if (command != "READY" || !commands.offer(command)) return@Thread
                    while (true) {
                        val line = FusionModeControlProtocol.readCommand(input,
                            if (config.directPolicyUpdates) FusionModeExperimentConfig.MAX_DIRECT_POLICY_UPDATE_CHARS else 256) ?: break
                        if (line == "STOP") break
                        if (line.startsWith("SUSPEND_IF_IDLE ")) {
                            val id = line.removePrefix("SUSPEND_IF_IDLE ").toLongOrNull()
                            if (id == null || id <= 0) break
                            idleSuspendRequestId.set(id)
                            continue
                        }
                        if (line.startsWith("CANCEL_SUSPEND ")) {
                            val id = line.removePrefix("CANCEL_SUSPEND ").toLongOrNull()
                            if (id == null || id <= 0) break
                            idleSuspendRequestId.compareAndSet(id, 0L)
                            continue
                        }
                        val parts = line.split(' ', limit = 5)
                        if (parts.size !in 4..5 || parts[0] != "UPDATE" || parts[1].toLongOrNull() == null || parts[2] !in setOf("0", "1")) break
                        val ok = runCatching {
                            val includeSystemSounds = parts[2] == "1"
                            val users = if (parts.size == 5) FusionModeExperimentConfig.parseUserIds(parts[4]) else config.userIds
                            require(config.userId in users)
                            val excluded = FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=${parts[3]}", includeSystemSounds, users.size, config.directPolicyUpdates)
                            require(config.ownerUid in excluded)
                            updater.get()?.invoke(excluded, includeSystemSounds, users) == true
                        }.getOrDefault(false)
                        println("APP_MIXER:${if (ok) "UPDATED" else "UPDATE_FAILED"} ${parts[1]}")
                        System.out.flush()
                    }
                } else {
                    while (input.read() >= 0) { /* manual owner pipe */ }
                }
            } finally { stop.set(true); commands.offer("STOP") }
        }.apply { name = "FusionMode-owner-pipe"; isDaemon = true; start() }
        run(context, config, stop, updater, idleSuspendRequestId, idleSuspendDecisionId,
            idleSuspendDecisionWasIdle, reportedIdleSuspendDecisionId, if (supervised) { session ->
            println("APP_MIXER:SESSION $session")
            System.out.flush()
            check(commands.poll(10, TimeUnit.SECONDS) == "READY" && !stop.get()) {
                "Owner did not confirm DSP readiness"
            }
        } else null)
    }

    private fun run(context: Context, config: FusionModeExperimentConfig, stop: AtomicBoolean,
                    updater: AtomicReference<((Set<Int>, Boolean, Set<Int>) -> Boolean)?>,
                    idleSuspendRequestId: AtomicLong, idleSuspendDecisionId: AtomicLong,
                    idleSuspendDecisionWasIdle: AtomicBoolean, reportedIdleSuspendDecisionId: AtomicLong,
                    prepareExternalEffect: ((Int) -> Unit)?) {
        val audio = context.getSystemService(AudioManager::class.java)
        val sourcePlaybackObserver = FusionModeSourcePlaybackObserver(audio, config)
        val policyType = Class.forName("android.media.audiopolicy.AudioPolicy")
        val mixType = Class.forName("android.media.audiopolicy.AudioMix")
        val ruleType = Class.forName("android.media.audiopolicy.AudioMixingRule")
        // Resolve synchronous rollback before allowing any routing mutation.
        val unregister = AudioManager::class.java.getMethod("unregisterAudioPolicy", policyType)
        val register = AudioManager::class.java.getMethod("registerAudioPolicy", policyType)
        val createSink = policyType.getMethod("createAudioRecordSink", mixType)
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val relayFrames = FusionModeLatencyPolicy.framesPerBurst(
            audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
        val ruleBuilderType = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val uidRule = ruleType.getField("RULE_MATCH_UID").getInt(null)
        fun buildRule(uids: Set<Int>, includeSystemSounds: Boolean = config.includeSystemSounds, users: Set<Int> = config.userIds): Any {
        val ruleBuilder = ruleBuilderType.getConstructor().newInstance()
        // Some apps report PCM as UNKNOWN. Optional notification/sonification usage
        // matching covers notification tones and keyboard/system clicks, not calls or alarms.
        for (usage in FusionModeSourceUsages.matching(includeSystemSounds)) {
            ruleBuilderType.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
                .invoke(ruleBuilder, AudioAttributes.Builder().setUsage(usage).build(),
                    ruleType.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null))
        }
        if (config.excludeUids) {
            val userRule = ruleType.getField("RULE_MATCH_USERID").getInt(null)
            for (user in users.sorted()) ruleBuilderType.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                .invoke(ruleBuilder, userRule, user)
        }
        for (uid in uids.sorted()) {
            val method = if (config.excludeUids) "excludeMixRule" else "addMixRule"
            ruleBuilderType.getMethod(method, Int::class.javaPrimitiveType, Any::class.java)
                .invoke(ruleBuilder, uidRule, uid)
        }
        return ruleBuilderType.getMethod("build").invoke(ruleBuilder)
        }
        // Until the API 37 direct-AIDL update is accepted, never register a broad
        // rule with a partial list of exclusions. Int.MAX_VALUE is not an app UID.
        val rule = if (config.directPolicyUpdates) {
            val builder = ruleBuilderType.getConstructor().newInstance()
            ruleBuilderType.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                .invoke(builder, uidRule, Int.MAX_VALUE)
            ruleBuilderType.getMethod("build").invoke(builder)
        } else buildRule(config.uids)
        val mixBuilderType = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixBuilder = mixBuilderType.getConstructor(ruleType).newInstance(rule)
        mixBuilderType.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
        mixBuilderType.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(mixBuilder, mixType.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
        val mix: Any = checkNotNull(mixBuilderType.getMethod("build").invoke(mixBuilder))
        val policyBuilderType = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val policyBuilder = policyBuilderType.getConstructor(Context::class.java).newInstance(context)
        policyBuilderType.getMethod("addMix", mixType).invoke(policyBuilder, mix)
        val policy = policyBuilderType.getMethod("build").invoke(policyBuilder)
        var registrationAttempted = false
        var recorder: AudioRecord? = null
        var player: AudioTrack? = null
        var effect: AudioEffect? = null
        var localDsp: FusionModeLocalDsp? = null
        var mediaKeyBridge: FusionMediaKeySessionBridge? = null
        val playbackIdleState = AtomicReference<Boolean?>(null)
        val playbackStateReporterRunning = AtomicBoolean(false)
        var playbackStateReporter: Thread? = null
        val routeLock = Any()
        try {
            check(!stop.get()) { "Owner pipe closed before routing" }
            if (config.localDsp) localDsp = FusionModeLocalDsp.open(context, config.ownerUid, stop, relayFrames * FusionModeLatencyPolicy.CHANNELS, config.ownerExternalFiles)
            // Build the return path first, but do not start playback or enable DSP yet.
            val minimumBytes = AudioTrack.getMinBufferSize(48000,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimumBytes > 0) { "PCM playback configuration unavailable: $minimumBytes" }
            val bytes = FusionModeLatencyPolicy.playbackCapacityBytes(minimumBytes, relayFrames)
            player = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                // Local DSP has no framework insert and may request FAST. The
                // legacy framework-effect backend must retain normal playback.
                .setPerformanceMode(if (config.localDsp) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
                .setBufferSizeInBytes(bytes).build()
            check(player.state == AudioTrack.STATE_INITIALIZED && player.audioSessionId > 0)
            val minimumFrames = (minimumBytes + 3) / 4
            val recoveryFloor = FusionModeLatencyPolicy.recoveryFloorFrames(minimumFrames, config.localDsp)
            val bufferTuner = FusionModePlaybackBufferTuner(recoveryFloor, config.stabilityMode)
            var lastRequestedBuffer = -1
            var lastAcceptedBuffer = -1
            var lastBufferCapacity = -1
            fun tunePlaybackBuffer() {
                val target = bufferTuner.targetFrames(player.bufferCapacityInFrames, player.underrunCount)
                val capacity = player.bufferCapacityInFrames
                val current = player.bufferSizeInFrames
                // A valid platform clamp is not a failure: do not reconfigure the
                // same accepted size every second. A route/track restoration can
                // change capacity or size and must still trigger a fresh request.
                if (lastRequestedBuffer != target || lastBufferCapacity != capacity ||
                    lastAcceptedBuffer != current) {
                    val actual = player.setBufferSizeInFrames(target)
                    if (actual > 0) {
                        lastRequestedBuffer = target
                        lastAcceptedBuffer = actual
                        lastBufferCapacity = capacity
                    }
                    if (lightning.dsp.utils.logging.DiagnosticMode.isEnabled()) System.err.println("Fusion Mode playback buffer: mode=${if (config.stabilityMode) "stability" else "normal"} constructionMinimum=$minimumFrames recoveryFloor=$recoveryFloor requested=$target actual=$actual capacity=${player.bufferCapacityInFrames}")
                }
            }
            // Capacity remains conservatively sized. The effective queue is tuned separately;
            // AudioTrack clamps unsupported sizes and underruns restore safe headroom.
            runCatching { tunePlaybackBuffer() }
            if (prepareExternalEffect == null) effect = createDiagnosticEffect(player.audioSessionId)
            else prepareExternalEffect(player.audioSessionId)
            checkNoExistingEffects(expectedCount = FusionModeEffectInventory.expectedAfterPreparation(config.localDsp))
            check(!stop.get()) { "Owner pipe closed before routing" }
            // The supervisor treats all exits before this marker as pre-route failures,
            // where releasing the external effect and exclusive lease is safe.
            println("APP_MIXER:ROUTING")
            System.out.flush()
            registrationAttempted = true
            val result = register.invoke(audio, policy) as Int
            check(result == 0 /* AudioManager.SUCCESS, hidden in SDK stubs */) { "AudioPolicy registration denied: $result" }
            recorder = createSink.invoke(policy, mix) as AudioRecord
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Remote submix recorder unavailable" }
            var deadline = Long.MAX_VALUE
            val source = recorder
            val target = player
            if (!FusionModeRelayScheduling.requestAudioPriority {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                }) System.err.println("Fusion Mode relay: audio scheduling unavailable; retaining default priority")
            var lastDiagnostic = System.nanoTime()
            var diagnosticReadGap = 0L
            val fixedDspCapture = localDsp?.let { dsp ->
                FusionModeFixedDspCapture(relayFrames * FusionModeLatencyPolicy.CHANNELS, dsp::process)
            }
            var diagnosticEnabled = lightning.dsp.utils.logging.DiagnosticMode.isEnabled()
            val timing = FusionModeDspTiming()
            val captureTimestamp = AudioTimestamp()
            if (lightning.dsp.utils.logging.DiagnosticMode.isEnabled()) System.err.println("Fusion Mode relay: backend=${if (config.localDsp) "local-dsp" else "framework"} performanceMode=${target.performanceMode} sampleRate=${target.sampleRate}")
            fun reportIdleSuspendDecisionIfNew() {
                val decisionId = idleSuspendDecisionId.get()
                val reported = reportedIdleSuspendDecisionId.get()
                if (decisionId > reported && reportedIdleSuspendDecisionId.compareAndSet(reported, decisionId)) {
                    println("APP_MIXER:SUSPEND_DECISION $decisionId ${if (idleSuspendDecisionWasIdle.get()) "IDLE" else "ACTIVE"}")
                    System.out.flush()
                }
            }
            playbackStateReporterRunning.set(true)
            playbackStateReporter = Thread {
                var lastState: Boolean? = null
                while (playbackStateReporterRunning.get()) {
                    reportIdleSuspendDecisionIfNew()
                    val idle = playbackIdleState.get()
                    if (idle != null && idle != lastState) {
                        println(if (idle) "APP_MIXER:PLAYBACK_IDLE" else "APP_MIXER:PLAYBACK_ACTIVE")
                        System.out.flush()
                        lastState = idle
                    }
                    try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; name = "FusionMode-playback-state"; start() }
            val counts = FusionModePcmRelay.runBuffered(ShortArray(relayFrames * FusionModeLatencyPolicy.CHANNELS),
                shouldContinue = { !stop.get() && SystemClock.elapsedRealtime() < deadline },
                read = { input ->
                    if (fixedDspCapture == null) source.read(input, 0, input.size, AudioRecord.READ_NON_BLOCKING)
                    else fixedDspCapture.read(input, if (diagnosticEnabled) timing else null) { capture, offset, count ->
                        source.read(capture, offset, count, AudioRecord.READ_NON_BLOCKING)
                    }
                },
                write = { block, offset, count -> target.write(block, offset, count, AudioTrack.WRITE_NON_BLOCKING) },
                idle = { Thread.sleep(2) },
                beforePump = {
                    check(!stop.get()) { "Owner pipe closed before relay startup" }
                    fun startCapture() {
                        source.startRecording()
                        check(source.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    }
                    // Keep the legacy ordering for the manual framework insert.
                    // Local Fusion only starts the return track when there's PCM to write.
                    if (!config.localDsp) startCapture()
                    effect?.let { check(it.setEnabled(true) == AudioEffect.SUCCESS && it.enabled && it.hasControl()) }
                    if (config.localDsp) {
                        sourcePlaybackObserver.start()
                        if (config.fusionMediaKeyToggle) {
                            mediaKeyBridge = runCatching {
                                FusionMediaKeySessionBridge(
                                    context,
                                    FusionModeSourcePlaybackRouting(
                                        config.ownerUid, config.userIds, config.uids, config.excludeUids,
                                        config.includeSystemSounds,
                                    ),
                                ).also { it.start() }
                            }.onFailure {
                                android.util.Log.w("LightningDSP_FusionKeys",
                                    "Could not initialize Fusion media-key bridge; relay continues without it", it)
                            }.getOrNull()
                        }
                        startCapture()
                    } else target.play()
                    if (config.directPolicyUpdates) {
                        val address = mixType.getMethod("getRegistration").invoke(mix) as String
                        check(address.isNotBlank()) { "Owned mix registration is unavailable" }
                        fun replace(excluded: Set<Int>, systemSounds: Boolean, users: Set<Int>): Boolean {
                            val accepted = synchronized(routeLock) {
                                !stop.get() && FusionModePolicyMixAidl.replace(mix, address, config.ownerUid,
                                    excluded.sorted().toIntArray(), systemSounds, users.sorted().toIntArray())
                            }
                            if (accepted) {
                                sourcePlaybackObserver.update(excluded, systemSounds, users)
                                mediaKeyBridge?.updateRouting(excluded, systemSounds, users)
                            }
                            return accepted
                        }
                        check(replace(config.uids, config.includeSystemSounds, config.userIds)) {
                            "Fusion policy rules were not accepted by AudioPolicyService"
                        }
                        updater.set(::replace)
                    } else if (config.excludeUids) updater.set { excluded, includeSystemSounds, users ->
                        val update = policyType.getMethod("updateMixingRules", List::class.java)
                        val updates = listOf(android.util.Pair(mix, buildRule(excluded, includeSystemSounds, users)))
                        val accepted = (update.invoke(policy, updates) as Int) == 0
                        if (accepted) {
                            sourcePlaybackObserver.update(excluded, includeSystemSounds, users)
                            mediaKeyBridge?.updateRouting(excluded, includeSystemSounds, users)
                        }
                        accepted
                    }
                    println("APP_MIXER:RUNNING session=${target.audioSessionId} uidCount=${config.uids.size} effect=${if (config.localDsp) "local" else if (prepareExternalEffect == null) "diagnostic" else "external"}; coverage NOT verified")
                    System.out.flush()
                    // The owner pipe bounds supervised runs; the manual probe has a deadline.
                    deadline = if (prepareExternalEffect == null)
                        SystemClock.elapsedRealtime() + config.seconds * 1000L else Long.MAX_VALUE
                },
                progressIntervalNanos = 1_000_000_000L,
                onProgress = { now, progress, readGap ->
                    // Shared-memory AudioTrack metrics; no dumpsys/Binder topology
                    // query or parameter synchronization on the PCM hot path.
                    runCatching { tunePlaybackBuffer() }
                    val enabledNow = lightning.dsp.utils.logging.DiagnosticMode.isEnabled()
                    if (enabledNow != diagnosticEnabled) {
                        timing.reset()
                        diagnosticEnabled = enabledNow
                        lastDiagnostic = now
                    }
                    diagnosticReadGap = maxOf(diagnosticReadGap, readGap)
                    if (diagnosticEnabled && now - lastDiagnostic >= 5_000_000_000L) {
                        val queuedSamples = progress.readSamples - progress.writtenSamples -
                            progress.discardedSilentSamples - progress.discardedPostPauseSamples
                        System.err.println("Fusion Mode relay: read=${progress.readSamples} written=${progress.writtenSamples} sourcePlaybackActive=${sourcePlaybackObserver.hasActiveSource()?.toString() ?: "unknown"} sourcePcmActive=${fixedDspCapture?.lastInputHadSignal ?: "unknown"} outputPlaying=${target.playState == AudioTrack.PLAYSTATE_PLAYING} silentSkipped=${progress.discardedSilentSamples} postPauseSkipped=${progress.discardedPostPauseSamples} queuedFrames=${queuedSamples / 2} maxReadGapMs=${diagnosticReadGap / 1_000_000} underruns=${target.underrunCount} buffer=${target.bufferSizeInFrames} capacity=${target.bufferCapacityInFrames}")
                        // Poll once per diagnostic window, never inside capture or DSP.
                        val consumedFrames = (progress.readSamples + (fixedDspCapture?.pendingSamples ?: 0)) / 2
                        val captureAgeUs = runCatching {
                            if (source.getTimestamp(captureTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) null
                            else FusionModeCaptureAge.estimateUs(consumedFrames, captureTimestamp.framePosition,
                                captureTimestamp.nanoTime, System.nanoTime(), source.sampleRate)
                        }.getOrNull()
                        val queuedUs = queuedSamples / 2 * 1_000_000L / target.sampleRate
                        System.err.println("Fusion Mode timing: captureEstimateUs=${captureAgeUs ?: "unavailable"} maxAssemblyUs=${timing.maxAssemblyNanos / 1000} maxDspUs=${timing.maxDspNanos / 1000} dspBlocks=${timing.blocks} queuedAudioUs=$queuedUs")
                        timing.resetWindow()
                        lastDiagnostic = now
                        diagnosticReadGap = 0L
                    }
                },
                idlePlaybackTimeoutNanos = FusionModeLatencyPolicy.PLAYBACK_TRACK_IDLE_TIMEOUT_NANOS,
                hasActivePcm = { _, _ -> fixedDspCapture?.lastInputHadSignal ?: true },
                hasPlaybackTail = FusionModePcmRelay::hasSignalAboveSilenceFloor,
                hasActiveSourcePlayback = sourcePlaybackObserver::hasActiveSource,
                shouldDrainAfterPause = {
                    fixedDspCapture?.lastInputWasDigitalSilence == true &&
                        mediaKeyBridge?.hasRecentPauseRequest() == true
                },
                startPlaybackIdle = config.localDsp,
                onPlaybackIdle = {
                    // The app-side queue is already drained. MODE_STREAM stop lets
                    // Android finish PCM already accepted by AudioTrack instead of
                    // freezing it for replay on the next start.
                    if (target.playState == AudioTrack.PLAYSTATE_PLAYING) target.stop()
                    if (diagnosticEnabled) System.err.println("Fusion Mode relay: stopped output track after draining queued PCM")
                },
                onPlaybackResume = {
                    if (target.playState != AudioTrack.PLAYSTATE_PLAYING) target.play()
                    if (diagnosticEnabled) System.err.println("Fusion Mode relay: resumed output track for active routed source playback")
                },
                onPlaybackStateChanged = playbackIdleState::set,
                shouldSuspendWhenIdle = { idleSuspendRequestId.get().takeIf { it > 0L } },
                onIdleSuspendDecision = { id, idle ->
                    if (idleSuspendRequestId.compareAndSet(id, 0L)) {
                        idleSuspendDecisionWasIdle.set(idle)
                        idleSuspendDecisionId.set(id)
                    }
                })
            reportIdleSuspendDecisionIfNew()
            println("APP_MIXER:STOP samplesRead=${counts.readSamples} samplesWritten=${counts.writtenSamples} silentSamplesSkipped=${counts.discardedSilentSamples} postPauseSamplesSkipped=${counts.discardedPostPauseSamples}; counters are NOT coverage proof")
        } finally {
            stop.set(true)
            playbackStateReporterRunning.set(false)
            playbackStateReporter?.interrupt()
            runCatching { playbackStateReporter?.join(250) }
            updater.set(null)
            // Every cleanup is attempted independently; rollback is never skipped after an error.
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) { try { action() } catch (e: Throwable) {
                if (cleanupFailure == null) cleanupFailure = e else cleanupFailure?.addSuppressed(e)
            } }
            cleanup { mediaKeyBridge?.close() }
            cleanup { sourcePlaybackObserver.close() }
            cleanup { player?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() } }
            cleanup { recorder?.let { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() } }
            cleanup { effect?.let { check(it.setEnabled(false) == AudioEffect.SUCCESS) { "Effect disable failed" } } }
            cleanup { effect?.release() }
            cleanup { recorder?.release() }
            cleanup { player?.release() }
            if (registrationAttempted) cleanup {
                if (config.directPolicyUpdates) synchronized(routeLock) {
                    unregister.invoke(audio, policy)
                } else unregister.invoke(audio, policy)
            }
            cleanup { localDsp?.close() }
            if (cleanupFailure != null) throw IllegalStateException("APP_MIXER:CLEANUP_FAILED; verify policy/output state", cleanupFailure)
            println("APP_MIXER:RELEASED (verify dumps to confirm baseline restoration)")
            System.out.flush()
        }
    }

    private fun createDiagnosticEffect(session: Int): AudioEffect {
        val effect = AudioEffect::class.java.getConstructor(UUID::class.java, UUID::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(UUID.fromString("f98765f4-c321-5de6-9a45-123459495ab2"), UUID.fromString(EFFECT_UUID), 0, session)
        try {
            check(effect.setEnabled(false) == AudioEffect.SUCCESS && effect.hasControl())
            val setParameter = AudioEffect::class.java.getMethod("setParameter", ByteArray::class.java, ByteArray::class.java)
            fun parameter(id: Int, bytes: ByteArray) {
                val key = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(id).array()
                check(setParameter.invoke(effect, key, bytes) == AudioEffect.SUCCESS) { "Diagnostic DSP parameter rejected: $id" }
            }
            for (id in intArrayOf(1200,1201,1202,1203,1204,1205,1206,1208,1210,1212,1213)) {
                parameter(id, ByteBuffer.allocate(2).order(ByteOrder.nativeOrder()).putShort(0).array())
            }
            parameter(1500, ByteBuffer.allocate(12).order(ByteOrder.nativeOrder())
                .putFloat(-0.1f).putFloat(60f).putFloat(-6f).array())
            return effect
        } catch (e: Throwable) { effect.release(); throw e }
    }

    private fun checkNoExistingEffects(expectedCount: Int = 0) {
        val process = ProcessBuilder("/system/bin/timeout", EFFECT_INVENTORY_DUMP_TIMEOUT_SECONDS.toString(),
            "/system/bin/dumpsys", "media.audio_flinger")
            .redirectErrorStream(true).start()
        val bytes = process.inputStream.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val block = ByteArray(8192)
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                if (output.size() + count > MAX_EFFECT_INVENTORY_DUMP_BYTES) {
                    process.destroyForcibly()
                    error("Effect inventory exceeded its safety bound")
                }
                output.write(block, 0, count)
            }
            output.toByteArray()
        }
        val exitCode = process.waitFor()
        check(exitCode == 0 && bytes.size <= MAX_EFFECT_INVENTORY_DUMP_BYTES) {
            "Complete effect inventory unavailable (dumpsys exit=$exitCode)"
        }
        val dump = bytes.toString(Charsets.UTF_8)
        val count = FusionModeEffectInventory.count(dump)
            ?: error("AudioFlinger effect inventory layout unknown")
        check(count == expectedCount) { "Framework DSP inventory mismatch: expected=$expectedCount found=$count; duplicate processing is not permitted" }
    }
}
