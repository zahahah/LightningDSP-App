package lightning.dsp.interop.fusionmode

import android.media.session.PlaybackState
import android.view.KeyEvent

/** Decide on one media session using its own PlaybackState, not the relay's AudioTrack state. */
internal object FusionMediaKeyTogglePolicy {
    enum class Command { TOGGLE, PLAY, PAUSE, NEXT, PREVIOUS }
    enum class Action { PLAY, PAUSE }

    data class Dispatch<K>(val action: Action, val token: K)

    data class Target<K>(
        val token: K,
        val state: Int?,
        val actions: Long,
        val updatedAtMillis: Long,
    ) {
        val playing: Boolean get() = when (state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> true
            else -> false
        }
        val canPlay: Boolean get() = actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L
        val canPause: Boolean get() = actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) != 0L
        val isControllable: Boolean get() = if (playing) canPause else state == PlaybackState.STATE_PAUSED && canPlay
    }

    // AVRCP can send PAUSE repeatedly without a user press. Never turn a directional key
    // into its opposite: only an actual toggle key can choose either action.
    fun commandForKey(keyCode: Int): Command? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> Command.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> Command.PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> Command.TOGGLE
        KeyEvent.KEYCODE_MEDIA_NEXT -> Command.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Command.PREVIOUS
        else -> null
    }

    fun isPress(action: Int, repeatCount: Int): Boolean = action == KeyEvent.ACTION_DOWN && repeatCount == 0

    /** DSP exclusions affect audio routing, not which user media sessions transport keys control. */
    fun isEligibleMediaController(
        uid: Int,
        userIds: Set<Int>,
        processUid: Int,
        ownerUid: Int,
    ): Boolean = uid >= 0 && uid != processUid && uid != ownerUid && uid / 100_000 in userIds

    /** Owned by the bridge's session handler. No command history is used to choose what to resume. */
    class State<K>(private val pauseRetryMillis: Long = 600L) {
        private data class Pause(val time: Long, val order: Long)

        private val paused = mutableMapOf<K, Pause>()
        private val lastPauseAttempt = mutableMapOf<K, Long>()
        private var observationOrder = 0L

        fun observe(target: Target<K>, now: Long, initial: Boolean = false) {
            val token = target.token
            if (target.state == PlaybackState.STATE_PAUSED) {
                val updatedAt = target.updatedAtMillis.takeIf { it in 1..now }
                // An app can publish several PAUSED updates (position, metadata, available actions).
                // Only entry into PAUSED makes it the newest pause.
                paused.getOrPut(token) { Pause(updatedAt ?: if (initial) 0L else now, ++observationOrder) }
                val sentAt = lastPauseAttempt[token]
                if (sentAt != null && updatedAt != null && updatedAt >= sentAt) lastPauseAttempt.remove(token)
                return
            }
            if (target.state == PlaybackState.STATE_STOPPED && token in paused) {
                // Some players publish PAUSED and then immediately replace it with STOPPED while
                // retaining ACTION_PLAY. Keep the observed pause ordering so headset PLAY targets
                // that session instead of falling back to an older paused app.
                return
            }
            if (target.state != PlaybackState.STATE_STOPPED || token !in paused) {
                paused.remove(token)
            }
        }

        fun retain(tokens: Set<K>) {
            paused.keys.retainAll(tokens)
            lastPauseAttempt.keys.retainAll(tokens)
        }

        fun notePauseAttempt(token: K, now: Long) {
            lastPauseAttempt[token] = now
            // Keep the intended target resumable if its app transitions straight to STOPPED
            // instead of leaving a PAUSED state in the session stack.
            paused[token] = Pause(now, ++observationOrder)
        }

        fun hasControllableTarget(targets: List<Target<K>>, now: Long): Boolean =
            targets.any { it.isControllable } || mostRecentlyPaused(targets, now) != null

        fun mostRecentlyPaused(targets: List<Target<K>>, now: Long): Target<K>? {
            // A fresh session snapshot sees a pause even when its callback has not run yet.
            val newest = compareBy<Target<K>>(
                { paused[it.token]?.time ?: it.updatedAtMillis.takeIf { time -> time in 1..now } ?: 0L },
                { paused[it.token]?.order ?: 0L },
            )
            return targets.asSequence()
                .filter {
                    (it.state == PlaybackState.STATE_PAUSED ||
                        it.state == PlaybackState.STATE_STOPPED && it.token in paused) && it.canPlay
                }
                .maxWithOrNull(newest)
        }

        fun decide(command: Command, targets: List<Target<K>>, now: Long): Dispatch<K>? {
            val playing = targets.filter { it.playing }
            val playingTokens = playing.mapTo(hashSetOf()) { it.token }
            lastPauseAttempt.keys.retainAll(playingTokens)
            return when {
                command == Command.PAUSE || (command == Command.TOGGLE && playing.isNotEmpty()) -> {
                    // Prefer a playing source not yet tried, even if another source ignored its
                    // pause. Retry a still-playing source only after its acknowledgement window.
                    playing.asSequence()
                        .filter { it.canPause && lastPauseAttempt[it.token]?.let { sent ->
                            now - sent >= pauseRetryMillis
                        } != false }
                        .minByOrNull { lastPauseAttempt[it.token] ?: Long.MIN_VALUE }
                        ?.let { Dispatch(Action.PAUSE, it.token) }
                }
                command == Command.TOGGLE || (command == Command.PLAY && playing.isEmpty()) -> {
                    mostRecentlyPaused(targets, now)?.let { Dispatch(Action.PLAY, it.token) }
                }
                else -> null
            }
        }
    }
}

/** Strict parser for the root package-manager inventory used to keep key forwarding on Fusion UIDs. */
internal object FusionMediaPackageUidList {
    private val linePattern = Regex("package:([A-Za-z0-9_.]+)\\s+uid:(\\d+)")

    fun parse(userId: Int, output: String): Map<String, Int>? {
        if (userId !in 0..21_473 || output.isBlank()) return null
        val packages = linkedMapOf<String, Int>()
        var count = 0
        for (line in output.lineSequence().filter(String::isNotBlank)) {
            if (++count > MAX_PACKAGES) return null
            val match = linePattern.matchEntire(line.trim()) ?: return null
            val packageName = match.groupValues[1]
            val uid = match.groupValues[2].toIntOrNull() ?: return null
            if (uid < 0 || uid / 100_000 != userId) return null
            if (uid % 100_000 in 10_000..19_999) packages[packageName] = uid
        }
        return packages.takeIf { it.isNotEmpty() }
    }

    private const val MAX_PACKAGES = 8_192
}
