package lightning.dsp.preference

import org.junit.Assert.assertEquals
import org.junit.Test

class MaterialSeekbarValueLabelTest {
    @Test
    fun percentUnitIsLiteralRatherThanAFormatSpecifier() {
        assertEquals("75.0%", formatSeekBarValueLabel(75f, 1, "%"))
    }

    @Test
    fun ordinaryUnitsRemainAppendedToTheFormattedValue() {
        assertEquals("-12.50 dB", formatSeekBarValueLabel(-12.5f, 2, " dB"))
    }
}
