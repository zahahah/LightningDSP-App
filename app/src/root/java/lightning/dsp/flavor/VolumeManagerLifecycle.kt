package lightning.dsp.flavor

import android.content.Context
import lightning.dsp.volumemanager.backend.LightningDspVolumeManager
import lightning.dsp.volumemanager.backend.VolumeManagerStartupPolicy
import lightning.dsp.volumemanager.focus.DisableAudioFocusOption
import lightning.dsp.volumemanager.backend.SystemUiVolumePanelOption
import lightning.dsp.volumemanager.media.BluetoothMediaKeyOption
import timber.log.Timber

/** Resume an enabled mixer on app entry or the authorized boot/late-load service path. */
object VolumeManagerLifecycle {
    fun onForegroundEntry(context: Context) = resume(context, background = false)

    fun onBackgroundEntry(context: Context) = resume(context, background = true)

    private fun resume(context: Context, background: Boolean) {
        val appContext = context.applicationContext
        // The Xposed hook reads a volatile property; restore an opt-in after boot.
        if (DisableAudioFocusOption.requested(appContext)) {
            Thread({ DisableAudioFocusOption.restore(appContext) }, "LDSP-audio-focus-restore").start()
        }
        if (SystemUiVolumePanelOption.requested(appContext)) {
            Thread({ SystemUiVolumePanelOption.restore(appContext) }, "LDSP-systemui-panel-restore").start()
        }
        if (BluetoothMediaKeyOption.requested(appContext)) {
            Thread({ BluetoothMediaKeyOption.restore(appContext) }, "LDSP-bt-media-toggle-restore").start()
        }
        val preferences = appContext
            .getSharedPreferences("lightningdsp_volume_manager", Context.MODE_PRIVATE)
        val enabled = preferences.getBoolean("enabled", false)
        if (!enabled) return
        if (background && !VolumeManagerStartupPolicy.shouldResume(enabled,
                preferences.getBoolean("startup_on_boot", VolumeManagerStartupPolicy.DEFAULT_STARTUP_ON_BOOT))) return

        // An optional mixer failure must not prevent the DSP screen or service from starting.
        runCatching {
            LightningDspVolumeManager.initialize(appContext)
            LightningDspVolumeManager.resume()
        }.onFailure { Timber.e(it, "Could not resume LightningDSP Volume Manager") }
    }
}
