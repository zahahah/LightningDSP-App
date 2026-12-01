package lightning.dsp.session.root

import lightning.dsp.model.AudioSessionDumpEntry

/**
 * Narrow discovery used when Session Mode's general media-session scanner is off.
 * It only admits eligible system-sound usages and never the global output session.
 */
internal class SystemSoundSessionDiscovery {
    private val owned = mutableMapOf<Int, Owner>()
    private val idleSince = mutableMapOf<Int, TimedOwner>()
    private val suppressed = mutableMapOf<Int, Owner>()

    internal data class Owner(val uid: Int, val packageName: String)
    private data class TimedOwner(val owner: Owner, val sinceMillis: Long)

    internal data class Reconciliation(
        val retire: Map<Int, Owner>,
        val attach: Map<Int, AudioSessionDumpEntry>,
    )

    fun candidates(
        sessions: Map<Int, AudioSessionDumpEntry>,
        enabled: Boolean,
    ): Map<Int, AudioSessionDumpEntry> = if (enabled) sessions.filter { (id, entry) ->
        id > 0 && entry.uid >= 0 && entry.packageName.isNotBlank() &&
            AudioSessionDumpEntry.isSystemSoundUsage(entry.usage)
    } else emptyMap()

    fun reconcile(
        sessions: Map<Int, AudioSessionDumpEntry>,
        enabled: Boolean,
        attached: Map<Int, Owner>,
        nowMillis: Long,
        graceMillis: Long = PREATTACH_GRACE_MILLIS,
    ): Reconciliation {
        val candidates = candidates(sessions, enabled)
        val candidateOwners = candidates.mapValues { (_, entry) -> Owner(entry.uid, entry.packageName) }

        idleSince.keys.toList().forEach { id ->
            if (candidateOwners[id] != idleSince[id]?.owner) idleSince.remove(id)
        }
        suppressed.keys.toList().forEach { id ->
            if (candidateOwners[id] != suppressed[id] || candidates[id]?.playbackActive == true)
                suppressed.remove(id)
        }
        candidates.forEach { (id, entry) ->
            val owner = candidateOwners.getValue(id)
            if (entry.playbackActive == true) {
                idleSince.remove(id)
                suppressed.remove(id)
            } else if (suppressed[id] != owner) {
                val previous = idleSince[id]?.takeIf { it.owner == owner }
                val since = previous?.sinceMillis ?: nowMillis
                idleSince[id] = TimedOwner(owner, since)
                if (nowMillis >= since && nowMillis - since >= graceMillis) {
                    idleSince.remove(id)
                    suppressed[id] = owner
                }
            }
        }

        val retire = owned.filter { (id, owner) ->
            candidateOwners[id] != owner || attached[id] != owner || suppressed[id] == owner
        }
        retire.keys.forEach(owned::remove)

        val attach = candidates.filter { (id, entry) ->
            val owner = candidateOwners.getValue(id)
            suppressed[id] != owner && (attached[id] == null ||
                (id in retire && attached[id] != owner))
        }
        return Reconciliation(retire, attach)
    }

    fun remember(id: Int, uid: Int, packageName: String) {
        if (id > 0 && uid >= 0 && packageName.isNotBlank()) owned[id] = Owner(uid, packageName)
    }

    fun forget(id: Int, uid: Int, packageName: String) {
        if (owned[id] == Owner(uid, packageName)) owned.remove(id)
    }

    fun relinquish() {
        owned.clear()
        idleSince.clear()
        suppressed.clear()
    }

    fun clear() = relinquish()

    companion object {
        /** Bound pre-attachment for transient sounds without treating an idle track as playback. */
        const val PREATTACH_GRACE_MILLIS = 10_000L
    }
}
