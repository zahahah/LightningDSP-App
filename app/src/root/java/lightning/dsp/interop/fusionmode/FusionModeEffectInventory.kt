package lightning.dsp.interop.fusionmode

/** Parses only dumps with a recognizable AudioFlinger effect-chain section. */
internal object FusionModeEffectInventory {
    const val EFFECT_UUID = "f27317f4-c984-4de6-9a90-545759495bf2"

    /** Local PCM processing must have no framework insert, including after preparation. */
    fun expectedAfterPreparation(localDsp: Boolean): Int = if (localDsp) 0 else 1

    /** Returns null when the dump is incomplete or its effect layout is unknown. */
    fun count(dump: String): Int? {
        val hasEffectInventory = dump.contains("Effect Chains") ||
            dump.contains("AudioFlinger", ignoreCase = true)
        if (!hasEffectInventory) return null
        return Regex(EFFECT_UUID, RegexOption.IGNORE_CASE).findAll(dump).count()
    }
}
