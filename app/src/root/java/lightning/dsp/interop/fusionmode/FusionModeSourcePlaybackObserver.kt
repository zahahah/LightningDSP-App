package lightning.dsp.interop.fusionmode

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import lightning.dsp.utils.logging.DiagnosticMode
import lightning.dsp.volumemanager.backend.PlaybackActivityPolicy
import lightning.dsp.volumemanager.backend.PlaybackPlatformAccess

/** Reports whether any app routed into Fusion currently owns a started player. */
internal class FusionModeSourcePlaybackObserver(
    private val audio: AudioManager,
    config: FusionModeExperimentConfig,
) : AutoCloseable {
    private val routing = AtomicReference(FusionModeSourcePlaybackRouting(
        config.ownerUid, config.userIds.toSet(), config.uids.toSet(),
        config.excludeUids, config.includeSystemSounds,
    ))
    private val activeSource = AtomicReference<Boolean?>(null)
    private val callbackThread = HandlerThread("Fusion-source-playback")
    private val refreshQueued = AtomicBoolean(false)
    @Volatile private var handler: Handler? = null
    private var registered = false
    private var lastSnapshotAvailable: Boolean? = null  // Worker thread only.

    private val refresh = object : Runnable {
        override fun run() {
            val worker = handler ?: return
            refreshQueued.set(false)
            val state = runCatching {
                FusionModeSourcePlaybackPolicy.hasActiveRoutedSource(
                    audio.activePlaybackConfigurations.map { config ->
                        val uid = runCatching {
                            PlaybackPlatformAccess.invokeNoArg(config, "getClientUid") as Int
                        }.getOrNull()
                        val started = runCatching { PlaybackActivityPolicy.isPlaying(config) }.getOrNull()
                        FusionModeSourcePlayer(uid, config.audioAttributes.usage, started)
                    }, routing.get(), Process.myUid(),
                )
            }.getOrNull()
            activeSource.set(state)
            val available = state != null
            if (available != lastSnapshotAvailable) {
                lastSnapshotAvailable = available
                if (available && DiagnosticMode.isEnabled()) {
                    System.err.println("Fusion Mode relay: source player observer ready")
                } else if (!available) {
                    System.err.println("Fusion Mode relay: source player state unavailable; PCM activity fallback active")
                }
            }
            // Reconcile a missed/late callback without polling from the PCM thread.
            worker.removeCallbacks(poll)
            worker.postDelayed(poll, 750L)
        }
    }
    private val poll = Runnable { requestRefresh() }

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            // A queued callback may describe the state before a route change.
            // Treat it as a signal to take a fresh snapshot on this worker.
            requestRefresh()
        }
    }

    /** Null means the platform data could not be read; the relay may use PCM as a fallback. */
    fun hasActiveSource(): Boolean? = activeSource.get()

    fun start() {
        if (runCatching { PlaybackPlatformAccess.allowAudioPlaybackConfigurationIntrospection() }.isFailure) {
            System.err.println("Fusion Mode relay: source player introspection unavailable; trying platform access as-is")
        }
        callbackThread.start()
        val worker = Handler(callbackThread.looper)
        handler = worker
        // Periodic snapshots still work if the firmware rejects callback registration.
        registered = runCatching { audio.registerAudioPlaybackCallback(callback, worker) }.isSuccess
        requestRefresh()
    }

    fun update(excludedUids: Set<Int>, includeSystemSounds: Boolean, userIds: Set<Int>) {
        routing.set(routing.get().copy(
            uids = excludedUids.toSet(), includeSystemSounds = includeSystemSounds, userIds = userIds.toSet(),
        ))
        requestRefresh()
    }

    private fun requestRefresh() {
        val worker = handler ?: return
        if (refreshQueued.compareAndSet(false, true)) worker.postDelayed(refresh, 25L)
    }

    override fun close() {
        val worker = handler
        handler = null
        worker?.removeCallbacks(refresh)
        worker?.removeCallbacks(poll)
        if (registered) runCatching { audio.unregisterAudioPlaybackCallback(callback) }
        callbackThread.quitSafely()
    }
}

internal data class FusionModeSourcePlaybackRouting(
    val ownerUid: Int,
    val userIds: Set<Int>,
    val uids: Set<Int>,
    val excludeUids: Boolean,
    val includeSystemSounds: Boolean,
)

internal data class FusionModeSourcePlayer(val uid: Int?, val usage: Int, val started: Boolean?)

/** Share usage matching between AudioPolicy and playback discovery. */
internal object FusionModeSourceUsages {
    private val media = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
    private val withSystemSounds = media + setOf(
        AudioAttributes.USAGE_NOTIFICATION, AudioAttributes.USAGE_NOTIFICATION_EVENT,
        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
    )

    fun matching(includeSystemSounds: Boolean): Set<Int> = if (includeSystemSounds) withSystemSounds else media
}

/** Aggregate player state, not a single selected media session, controls Fusion's return track. */
internal object FusionModeSourcePlaybackPolicy {
    fun hasActiveRoutedSource(
        players: List<FusionModeSourcePlayer>,
        routing: FusionModeSourcePlaybackRouting,
        processUid: Int,
    ): Boolean? {
        val usages = FusionModeSourceUsages.matching(routing.includeSystemSounds)
        var unknown = false
        for ((uid, usage, started) in players) {
            if (usage !in usages || started == false) continue
            // Public/anonymized configurations carry an invalid UID, not UID 0.
            if (uid == null || uid < 0) {
                unknown = true
                continue
            }
            if (uid == 0 || uid == processUid || uid == routing.ownerUid) continue
            if (uid / 100_000 !in routing.userIds) continue
            if ((uid in routing.uids) == routing.excludeUids) continue
            if (started == true) return true
            unknown = true
        }
        return if (unknown) null else false
    }
}
