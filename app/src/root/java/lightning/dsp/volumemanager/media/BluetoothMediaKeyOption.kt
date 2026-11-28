package lightning.dsp.volumemanager.media

import android.content.Context
import com.topjohnwu.superuser.Shell
import lightning.dsp.flavor.RootShellImpl

/** Opt-in compatibility for Bluetooth controls observed to report PAUSE for a toggle press. */
object BluetoothMediaKeyOption {
    const val PREFERENCES = "lightningdsp_volume_panel"
    const val KEY = "bluetooth_media_toggle"
    const val PROPERTY = "debug.lightningdsp.bluetooth_media_toggle"
    private const val READY = "debug.lightningdsp.bluetooth_media_toggle_hook_pid"

    fun requested(context: Context): Boolean = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY, false)

    fun canConfigure(): Boolean = RootShellImpl.hasRootShell()

    fun available(): Boolean {
        if (!canConfigure()) return false
        val result = Shell.cmd("getprop $READY", "pidof system_server").exec()
        val marker = result.out.getOrNull(0)?.trim()
        val server = result.out.getOrNull(1)?.trim()
        return result.isSuccess && !marker.isNullOrEmpty() && marker == server
    }

    fun active(): Boolean {
        if (!available()) return false
        val result = Shell.cmd("getprop $PROPERTY").exec()
        return result.isSuccess && result.out.lastOrNull()?.trim() == "1"
    }

    /** Enabling requires the live System Framework hook; disabling always remains available. */
    fun set(context: Context, enabled: Boolean): Boolean {
        if (!RootShellImpl.hasRootShell() || (enabled && !available())) return false
        val value = if (enabled) "1" else "0"
        val result = Shell.cmd("setprop $PROPERTY $value", "getprop $PROPERTY").exec()
        if (!result.isSuccess || result.out.lastOrNull()?.trim() != value) return false
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
        return true
    }

    fun restore(context: Context) {
        if (requested(context)) set(context, true)
    }
}
