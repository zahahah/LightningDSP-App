package lightning.dsp.interop

import kotlin.math.roundToInt

/** Old profiles keep the unmodified room preset when no intensity is saved. */
internal object ReverbIntensityPolicy {
    fun percent(value: Float): Int = if (value.isFinite()) value.coerceIn(0f, 100f).roundToInt() else 100
}

/** A successfully applied preset is valid only for the exact effect endpoint. */
internal class ReverbPresetState {
    private var endpoint: Any? = null
    private var preset: Int? = null

    fun needsPreset(endpoint: Any, preset: Int): Boolean = this.endpoint !== endpoint || this.preset != preset

    fun markApplied(endpoint: Any, preset: Int) {
        this.endpoint = endpoint
        this.preset = preset
    }
}
