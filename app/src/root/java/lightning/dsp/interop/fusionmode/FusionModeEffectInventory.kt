package lightning.dsp.interop.fusionmode

/** Parses only dumps with a recognizable AudioFlinger effect-chain section. */
internal object FusionModeEffectInventory {
    const val EFFECT_UUID = "f27317f4-c984-4de6-9a90-545759495bf2"
    private val uuid = Regex(EFFECT_UUID, RegexOption.IGNORE_CASE)
    private val chainHeader = Regex("""(?im)^\s*-?\s*(?:\d+|Orphan) Effect Chains\b""")
    private val effectInstance = Regex("""(?im)^\s*-?\s*Effect ID\s+\d+:""")
    private val catalogHeader = Regex("""(?im)^\h*Libraries loaded:\h*$""")
    private val clientsHeader = Regex("""(?m)^\h*Client Allocators:\h*$""")

    /** Local PCM processing must have no framework insert, including after preparation. */
    fun expectedAfterPreparation(localDsp: Boolean): Int = if (localDsp) 0 else 1

    /** Returns null when the dump is incomplete or its effect layout is unknown. */
    fun count(dump: String): Int? {
        if (!chainHeader.containsMatchIn(dump) ||
            dump.contains("Permission Denial:", ignoreCase = true) ||
            dump.contains("may be deadlocked", ignoreCase = true)) return null

        // Legacy AudioFlinger prints the HAL library catalogue before its client
        // and thread dumps. A registered descriptor there is not an instance.
        // Skip only the recognized, delimited catalogue; count all other UUIDs.
        val start = catalogHeader.find(dump)?.range?.first ?: return uuid.findAll(dump).count()
        val end = clientsHeader.find(dump, start)?.range?.first ?: return uuid.findAll(dump).count()
        val catalog = dump.substring(start, end)
        if (chainHeader.containsMatchIn(catalog) || effectInstance.containsMatchIn(catalog))
            return uuid.findAll(dump).count()
        return uuid.findAll(dump.substring(0, start)).count() +
            uuid.findAll(dump.substring(end)).count()
    }
}
