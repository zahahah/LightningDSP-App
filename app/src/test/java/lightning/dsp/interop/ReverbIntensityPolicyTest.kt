package lightning.dsp.interop

import org.junit.Assert.*
import org.junit.Test

class ReverbIntensityPolicyTest {
    @Test fun intensityIsFiniteBoundedAndUsesWholePercent() {
        assertEquals(100, ReverbIntensityPolicy.percent(Float.NaN))
        assertEquals(100, ReverbIntensityPolicy.percent(Float.POSITIVE_INFINITY))
        assertEquals(100, ReverbIntensityPolicy.percent(Float.NEGATIVE_INFINITY))
        assertEquals(0, ReverbIntensityPolicy.percent(-5f))
        assertEquals(0, ReverbIntensityPolicy.percent(0f))
        assertEquals(51, ReverbIntensityPolicy.percent(50.6f))
        assertEquals(100, ReverbIntensityPolicy.percent(100f))
        assertEquals(100, ReverbIntensityPolicy.percent(120f))
    }

    @Test fun mixUpdatesDoNotResetThePresetButNewEndpointsDo() {
        val state = ReverbPresetState()
        val first = Any()
        val replacement = Any()
        assertTrue(state.needsPreset(first, 15))
        // Failed calls must not be marked as applied, so a retry remains eligible.
        assertTrue(state.needsPreset(first, 15))
        state.markApplied(first, 15)
        assertFalse(state.needsPreset(first, 15))
        assertTrue(state.needsPreset(first, 16))
        assertTrue(state.needsPreset(replacement, 15))
        state.markApplied(replacement, 15)
        assertFalse(state.needsPreset(replacement, 15))
    }
}
