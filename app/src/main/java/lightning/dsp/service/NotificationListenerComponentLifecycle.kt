package lightning.dsp.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import lightning.dsp.MainApplication
import lightning.dsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.service.NotificationListenerService
import timber.log.Timber

/**
 * The system rebinds enabled notification listeners after a force-stop. Keep this component
 * enabled only when Session Mode or the Volume Manager's media controls need session access.
 */
internal object NotificationListenerComponentLifecycle {
    private const val PANEL_PREFERENCES = "lightningdsp_volume_panel"
    private const val SHOW_MEDIA_CONTROLS = "show_media_controls"

    fun sync(context: Context) {
        val app = context.applicationContext as? MainApplication ?: return
        val isRootBuild = isRoot()
        if (!isRootBuild) return
        val isFusion = app.isAppMixerMode
        val isGlobal = app.isGlobalMode
        val showMediaControls = context.getSharedPreferences(PANEL_PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(SHOW_MEDIA_CONTROLS, false)
        apply(context, NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = isRootBuild,
            isGlobalMode = isGlobal,
            isFusionMode = isFusion,
            showMediaControls = showMediaControls,
        ))
    }

    /** Called before granting listener access after the user explicitly enables media controls. */
    fun enableForMediaControlsRequest(context: Context) = apply(context, enabled = true)

    private fun apply(context: Context, enabled: Boolean) {
        val component = ComponentName(context, NotificationListenerService::class.java)
        val packageManager = context.packageManager
        val current = packageManager.getComponentEnabledSetting(component)
        val desired = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val alreadyMatches = if (enabled) {
            current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
                current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else current == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (alreadyMatches) return
        runCatching {
            packageManager.setComponentEnabledSetting(
                component,
                desired,
                PackageManager.DONT_KILL_APP,
            )
            Timber.i("Notification listener component ${if (enabled) "enabled" else "disabled"} for current media features")
        }.onFailure { Timber.w(it, "Could not update notification listener component state") }
    }
}
