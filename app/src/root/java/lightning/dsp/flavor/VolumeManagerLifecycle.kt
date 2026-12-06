package lightning.dsp.flavor

import android.content.Context
import lightning.dsp.volumemanager.backend.LightningDspVolumeManager
import lightning.dsp.volumemanager.backend.VolumeManagerStartupPolicy
import lightning.dsp.volumemanager.focus.DisableAudioFocusOption
import lightning.dsp.volumemanager.backend.SystemUiVolumePanelOption
import lightning.dsp.volumemanager.backend.TempRootHookRecovery
import timber.log.Timber

/** Resume an enabled mixer on app entry or the authorized boot/late-load service path. */
object VolumeManagerLifecycle {
    fun onForegroundEntry(context: Context) = resume(context, background = false)

    fun onBackgroundEntry(context: Context) = resume(context, background = true)

    private fun resume(context: Context, background: Boolean) {
        val appContext = context.applicationContext
        val preferences = appContext
            .getSharedPreferences("lightningdsp_volume_manager", Context.MODE_PRIVATE)
        val enabled = preferences.getBoolean("enabled", false)
        val restoreAudioFocus = DisableAudioFocusOption.requested(appContext)
        val restoreSystemUiPanel = SystemUiVolumePanelOption.requested(appContext)
        val recoverHooks = TempRootHookRecovery.automaticRecoveryEnabled(appContext)
        val seedSystemUiPanel = !background && enabled
        // The Xposed hooks read volatile properties; restore explicit choices after boot.
        if (restoreAudioFocus || restoreSystemUiPanel || seedSystemUiPanel || recoverHooks) {
            Thread({
                if (restoreAudioFocus) DisableAudioFocusOption.restore(appContext)
                val defaultEnabled = seedSystemUiPanel &&
                    SystemUiVolumePanelOption.enableByDefaultIfReady(appContext)
                if (!defaultEnabled && restoreSystemUiPanel) SystemUiVolumePanelOption.restore(appContext)
                if (recoverHooks) {
                    val result = TempRootHookRecovery.recoverAutomatically(appContext)
                    if (result != null) Timber.i("Temporary-root hook recovery: %s", result)
                }
            }, "LDSP-hook-settings-restore").start()
        }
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
