package lightning.dsp.utils.preferences

/** Seed only missing choices; an upgrade must never replace an existing processing mode. */
internal object RootExperienceDefaults {
    const val INITIAL_MODE_PENDING = "root_initial_mode_pending"

    fun processing(existing: Map<String, *>, freshInstall: Boolean = false): Map<String, Boolean> {
        if (existing.containsKey("audioformat_processing") ||
            existing.containsKey("audioformat_processing_app_mixer")) return emptyMap()

        // Start with Session; only a fresh installation may reconsider that
        // default once its first foreground root/audio check completes.
        return buildMap {
            put("audioformat_processing", false)
            put("audioformat_processing_app_mixer", false)
            if (freshInstall && existing.isEmpty()) put(INITIAL_MODE_PENDING, true)
        }
    }

    fun useInitialFusion(pending: Boolean, sessionSelected: Boolean, missingMetamodule: Boolean): Boolean =
        pending && sessionSelected && missingMetamodule

    fun manager(existing: Map<String, *>): Map<String, Boolean> =
        mapOf("enabled" to true).filterKeys { !existing.containsKey(it) }

    fun panel(existing: Map<String, *>): Map<String, Boolean> =
        mapOf("show_session_dsp_controls" to true, "show_media_controls" to true)
            .filterKeys { !existing.containsKey(it) }
}
