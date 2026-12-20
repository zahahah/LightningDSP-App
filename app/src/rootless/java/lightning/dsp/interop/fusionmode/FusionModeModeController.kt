package lightning.dsp.interop.fusionmode

import android.content.Context

/** Fusion Mode is root-only. */
internal class FusionModeModeController(context: Context, acquireExclusive: () -> AutoCloseable?, onStatus: (String, Boolean) -> Unit) : AutoCloseable {
    fun request(enable: Boolean) = Unit
    override fun close() = Unit
}
