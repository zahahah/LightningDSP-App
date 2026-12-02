package lightning.dsp.volumemanager.backend

import android.content.Context
import com.topjohnwu.superuser.Shell
import lightning.dsp.flavor.RootShellImpl
import java.util.concurrent.Executors

/** Opt-in only after a supported SystemUI volume hook acknowledges its current process. */
object SystemUiVolumePanelOption {
    const val PREFERENCES = "lightningdsp_volume_panel"
    const val KEY = "suppress_systemui_volume_panel"
    const val ENABLED_PROPERTY = "debug.lightningdsp.suppress_volume_panel"
    private const val SYSTEM_UI = "com.android.systemui"
    private val preferenceLock = Any()
    private val defaultExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LDSP-systemui-panel-default").apply { isDaemon = true }
    }

    fun requested(context: Context): Boolean = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY, false)

    /**
     * Enable the replacement by default only after the live SystemUI hook is acknowledged,
     * the root Volume Manager is enabled, and the user has not already made a choice.
     * A missing readiness receipt is not persisted as false, so a later hook start can retry.
     */
    fun enableByDefaultIfReady(context: Context): Boolean = synchronized(preferenceLock) {
        val appContext = context.applicationContext
        val panelPreferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val managerEnabled = appContext.getSharedPreferences(
            "lightningdsp_volume_manager", Context.MODE_PRIVATE
        ).getBoolean("enabled", false)
        val hasSavedChoice = panelPreferences.contains(KEY)
        if (!managerEnabled || hasSavedChoice) return@synchronized false
        val hookReady = SystemUiHookReadiness.currentPid(appContext) > 0
        if (!SystemUiPanelDefaultPolicy.shouldEnable(managerEnabled, hasSavedChoice, hookReady))
            return@synchronized false
        if (!available(appContext)) return@synchronized false
        setLocked(appContext, true)
    }

    fun scheduleDefaultIfReady(context: Context) {
        defaultExecutor.execute { enableByDefaultIfReady(context.applicationContext) }
    }

    /** Root presence allows the generic IVolumeController path to serve unsupported SystemUI variants. */
    fun canConfigure(): Boolean = android.os.Build.VERSION.SDK_INT >= 30 && RootShellImpl.hasRootShell()

    /** A PID match distinguishes an active SystemUI hook from installation or stale state. */
    fun available(context: Context): Boolean {
        val hookPid = SystemUiHookReadiness.currentPid(context)
        if (hookPid <= 0) return false
        if (!RootShellImpl.hasRootShell()) return false
        val result = Shell.cmd("pidof $SYSTEM_UI").exec()
        val systemUiPids = result.out.firstOrNull()?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }
            ?.toSet().orEmpty()
        return result.isSuccess && hookPid in systemUiPids
    }

    /** Persist the choice only after root verifies the volatile runtime flag. */
    fun set(context: Context, enabled: Boolean): Boolean = synchronized(preferenceLock) {
        setLocked(context.applicationContext, enabled)
    }

    private fun setLocked(context: Context, enabled: Boolean): Boolean {
        if (!RootShellImpl.hasRootShell()) return false
        val value = if (enabled) "1" else "0"
        val result = Shell.cmd("setprop $ENABLED_PROPERTY $value", "getprop $ENABLED_PROPERTY").exec()
        if (!result.isSuccess || result.out.lastOrNull()?.trim() != value) return false
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        return true
    }

    fun restore(context: Context) {
        if (requested(context)) set(context, true)
    }
}

internal object SystemUiPanelDefaultPolicy {
    fun shouldEnable(volumeManagerEnabled: Boolean, hasSavedChoice: Boolean, hookReady: Boolean): Boolean =
        volumeManagerEnabled && !hasSavedChoice && hookReady
}
