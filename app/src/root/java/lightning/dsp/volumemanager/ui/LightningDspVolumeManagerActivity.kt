package lightning.dsp.volumemanager.ui
import lightning.dsp.utils.WorkProfileAppsPolicy

import android.content.Intent
import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.lifecycle.lifecycleScope
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lightning.dsp.flavor.RootShellImpl
import lightning.dsp.volumemanager.backend.OverlayPermissionGrant
import lightning.dsp.volumemanager.backend.NotificationListenerAccessGrant
import lightning.dsp.service.NotificationListenerComponentLifecycle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import lightning.dsp.R
import lightning.dsp.activity.BaseActivity
import lightning.dsp.activity.MainActivity
import lightning.dsp.volumemanager.backend.LightningDspVolumeManager
import lightning.dsp.MainApplication
import lightning.dsp.volumemanager.backend.SHOW_MEDIA_CONTROLS_KEY
import lightning.dsp.volumemanager.backend.TempRootHookRecovery
import lightning.dsp.volumemanager.backend.SystemUiVolumePanelOption
import lightning.dsp.volumemanager.focus.DisableAudioFocusOption
import me.timschneeberger.rootlessjamesdsp.service.NotificationListenerService

/** Root-only, native LightningDSP entry point for the integrated per-app mixer. */
class LightningDspVolumeManagerActivity : BaseActivity() {
    private var volumeState by mutableStateOf(lightning.dsp.volumemanager.backend.VolumeManagerState())
    private var enableAfterOverlayPermission = false
    private var overlayGrantPending = false
    private var overlayRequestGeneration = 0
    private var hookRecovery by mutableStateOf(TempRootHookRecovery.Status())
    private var hookRecoveryRefresh: kotlinx.coroutines.Job? = null
    private var recoverySettingsUpdater: ((Boolean) -> Unit)? = null
    private var hookRecoveryActionInProgress = false

    private fun refreshHookRecovery(
        updateSettings: ((Boolean) -> Unit)? = null,
    ) {
        if (updateSettings != null) recoverySettingsUpdater = updateSettings
        hookRecoveryRefresh?.cancel()
        hookRecoveryRefresh = lifecycleScope.launch {
            val prefs = getSharedPreferences(LightningVolumePanel.PREFERENCES, MODE_PRIVATE)
            val manual = prefs.getBoolean(TempRootHookRecovery.MANUAL, false)
            val show = prefs.getBoolean(TempRootHookRecovery.SHOW_RECOVERY, true)
            val status = withContext(Dispatchers.IO) {
                TempRootHookRecovery.read(applicationContext, manual && show)
            }
            hookRecovery = if (show) status else TempRootHookRecovery.Status(confirmed = status.confirmed)
            recoverySettingsUpdater?.invoke(status.confirmed)
        }
    }

    private fun requestHookRecoveryAction() {
        if (hookRecoveryActionInProgress) return
        lifecycleScope.launch {
            val prefs = getSharedPreferences(LightningVolumePanel.PREFERENCES, MODE_PRIVATE)
            val show = prefs.getBoolean(TempRootHookRecovery.SHOW_RECOVERY, true)
            val manual = prefs.getBoolean(TempRootHookRecovery.MANUAL, false)
            val latest = withContext(Dispatchers.IO) {
                TempRootHookRecovery.read(applicationContext, manual && show)
            }
            hookRecovery = if (show) latest else TempRootHookRecovery.Status(confirmed = latest.confirmed)
            if (!show) return@launch
            val action = latest.action ?: return@launch
            val title = if (latest.panelPending && latest.focusPending)
                R.string.ldsp_vm_temp_root_soft_reboot_both
            else R.string.ldsp_vm_temp_root_soft_reboot
            MaterialAlertDialogBuilder(this@LightningDspVolumeManagerActivity)
                .setTitle(title)
                .setMessage(R.string.ldsp_vm_temp_root_soft_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(title) { _, _ ->
                    if (hookRecoveryActionInProgress) return@setPositiveButton
                    hookRecoveryActionInProgress = true
                    lifecycleScope.launch {
                        val result = try {
                            withContext(Dispatchers.IO) {
                                TempRootHookRecovery.recoverManually(applicationContext, latest)
                            }
                        } finally {
                            hookRecoveryActionInProgress = false
                        }
                        val message = when (result) {
                            TempRootHookRecovery.RecoveryResult.STARTED -> R.string.ldsp_vm_temp_root_soft_reboot_started
                            TempRootHookRecovery.RecoveryResult.UNSUPPORTED -> R.string.ldsp_vm_temp_root_soft_reboot_unsupported
                            TempRootHookRecovery.RecoveryResult.ROOT_UNAVAILABLE -> R.string.ldsp_vm_temp_root_recovery_no_root
                            TempRootHookRecovery.RecoveryResult.FAILED -> R.string.ldsp_vm_temp_root_recovery_failed
                        }
                        Toast.makeText(this@LightningDspVolumeManagerActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
                .show()
        }
    }

    internal class NavigationState : ViewModel() {
        val policy = VolumeManagerNavigationPolicy()
        private var cancelPermissionRequest: (() -> Unit)? = null

        fun requestShizukuPermission() {
            cancelPermissionRequest?.invoke()
            policy.externalFlow = true
            // Capture only the pure policy, never this Activity or its ViewModel.
            val requestPolicy = policy
            cancelPermissionRequest = LightningDspVolumeManager.requestShizukuPermission {
                requestPolicy.externalFlowFinished()
            }
        }

        override fun onCleared() {
            cancelPermissionRequest?.invoke()
            super.onCleared()
        }
    }
    private val navigationState by viewModels<NavigationState>()
    private val navigation get() = navigationState.policy

    override fun onStop() {
        navigation.stopped(isChangingConfigurations, isFinishing)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // A newly restored process returns to main. A configuration recreation keeps
        // the live policy in the ViewModel, including its temporary permission flow.
        outState.putBoolean("volume_return_main", !navigation.externalFlow)
        outState.putBoolean("volume_external_flow", navigation.externalFlow)
        outState.putBoolean("volume_enable_after_overlay", enableAfterOverlayPermission)
        super.onSaveInstanceState(outState)
    }

    private fun closeMixer() {
        if (isTaskRoot || navigation.returnToMain) {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }

    private fun openPermissionSettings(intent: Intent) {
        navigation.externalFlow = true
        try {
            startActivity(intent)
        } catch (failure: RuntimeException) {
            navigation.externalFlow = false
            throw failure
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        navigation.restore(
            returnToMain = savedInstanceState?.getBoolean("volume_return_main") ?: false,
            externalFlow = savedInstanceState?.getBoolean("volume_external_flow") ?: false
        )
        enableAfterOverlayPermission = savedInstanceState?.getBoolean("volume_enable_after_overlay") ?: false
        LightningDspVolumeManager.initialize(applicationContext)
        LightningDspVolumeManager.state.observe(this) { volumeState = it }
        setContent {
            LightningVolumeManagerScreen(
                state = volumeState,
                compact = false,
                onSettings = ::showSettings,
                onShowOverlay = ::showOverlayOrRequestPermission,
                onClose = ::closeMixer,
                onManagerEnabledChange = {
                    setManagerEnabled(it)
                    refreshHookRecovery()
                },
                hookRecovery = hookRecovery,
                onHookRecovery = ::requestHookRecoveryAction,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (navigation.returnToMain) {
            closeMixer()
            return
        }
        navigation.externalFlow = false
        if (enableAfterOverlayPermission && !overlayGrantPending) {
            enableAfterOverlayPermission = false
            if (Settings.canDrawOverlays(this)) {
                setManagerEnabled(true)
            } else {
                Toast.makeText(this, R.string.ldsp_vm_overlay_permission, Toast.LENGTH_LONG).show()
            }
        }
        // An explicit return from root/overlay settings is a safe retry point.
        LightningDspVolumeManager.resume()
        LightningDspVolumeManager.refresh()
        refreshHookRecovery()
    }

    private fun requestOverlayAccess(onGranted: () -> Unit) {
        if (Settings.canDrawOverlays(this)) {
            onGranted()
            return
        }
        if (overlayGrantPending) return
        overlayGrantPending = true
        val generation = ++overlayRequestGeneration
        val app = applicationContext
        lifecycleScope.launch {
            try {
                val granted = withContext(Dispatchers.IO) {
                    runCatching {
                        OverlayPermissionGrant.grant(packageName, Process.myUid() / 100000,
                            { Settings.canDrawOverlays(app) },
                            { RootShellImpl.hasRootShell() },
                            { RootShellImpl.cmd(it) })
                    }.getOrDefault(false)
                }
                if (generation != overlayRequestGeneration) return@launch
                if (granted && Settings.canDrawOverlays(app)) {
                    onGranted()
                } else {
                    Toast.makeText(this@LightningDspVolumeManagerActivity,
                        R.string.ldsp_vm_overlay_permission, Toast.LENGTH_LONG).show()
                    openPermissionSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                }
            } finally {
                overlayGrantPending = false
            }
        }
    }

    private fun setManagerEnabled(enabled: Boolean) {
        if (!enabled) {
            overlayRequestGeneration++
            enableAfterOverlayPermission = false
        }
        if (enabled && !Settings.canDrawOverlays(this)) {
            enableAfterOverlayPermission = true
            requestOverlayAccess {
                enableAfterOverlayPermission = false
                setManagerEnabled(true)
            }
            return
        }
        LightningDspVolumeManager.setEnabled(enabled)
        if (enabled) LightningVolumeOverlay.show(this) else LightningVolumeOverlay.hide()
    }

    private fun showOverlayOrRequestPermission() {
        requestOverlayAccess { LightningVolumeOverlay.show(this) }
    }

    private fun showSettings() {
        // Scope the mixer accent to this menu, retaining day/night surface colors.
        val settingsContext = ContextThemeWrapper(this, R.style.ThemeOverlay_LightningDSP_VolumeSettings)
        val preferences = getSharedPreferences(LightningVolumePanel.PREFERENCES, MODE_PRIVATE)
        val controls = LinearLayout(settingsContext).apply {
            orientation = LinearLayout.VERTICAL
            val density = resources.displayMetrics.density
            setPadding((24 * density).toInt(), (8 * density).toInt(),
                (24 * density).toInt(), (8 * density).toInt())
        }
        fun addSection(title: Int) {
            controls.addView(TextView(settingsContext).apply {
                setText(title)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                setPadding(0, (20 * resources.displayMetrics.density).toInt(), 0, 0)
                ViewCompat.setAccessibilityHeading(this, true)
            })
        }
        addSection(R.string.ldsp_vm_settings_behavior)
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_per_app)
            isChecked = LightningDspVolumeManager.perAppEnabled
            setOnCheckedChangeListener { _, checked -> LightningDspVolumeManager.setPerAppEnabled(checked) }
        })
        val startupSwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_startup)
            isChecked = LightningDspVolumeManager.startupOnBoot
            setOnCheckedChangeListener { _, checked -> LightningDspVolumeManager.setStartupOnBoot(checked) }
        }
        controls.addView(startupSwitch)
        val recoveryOptions = LinearLayout(settingsContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        var tempRootConfirmed = hookRecovery.confirmed
        var manualSettingsSwitch: MaterialSwitch? = null
        fun updateRecoverySettings(confirmed: Boolean) {
            tempRootConfirmed = confirmed
            startupSwitch.setText(if (confirmed) R.string.ldsp_vm_startup_after_root else R.string.ldsp_vm_startup)
            recoveryOptions.visibility = if (confirmed || preferences.getBoolean(TempRootHookRecovery.MANUAL, false))
                View.VISIBLE else View.GONE
            manualSettingsSwitch?.apply {
                val checked = confirmed || preferences.getBoolean(TempRootHookRecovery.MANUAL, false)
                if (isChecked != checked) isChecked = checked
                isEnabled = !confirmed
            }
        }
        recoveryOptions.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_temp_root_show_recovery)
            isChecked = preferences.getBoolean(TempRootHookRecovery.SHOW_RECOVERY, true)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(TempRootHookRecovery.SHOW_RECOVERY, checked).apply()
                refreshHookRecovery(::updateRecoverySettings)
            }
        })
        val autoRecoverySwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_temp_root_automatic_recovery)
            isChecked = preferences.getBoolean(TempRootHookRecovery.AUTOMATIC_RECOVERY, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(TempRootHookRecovery.AUTOMATIC_RECOVERY, checked).apply()
                refreshHookRecovery(::updateRecoverySettings)
            }
        }
        recoveryOptions.addView(autoRecoverySwitch)
        val autoRecoverySummary = TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_temp_root_automatic_recovery_summary)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        recoveryOptions.addView(autoRecoverySummary)
        controls.addView(recoveryOptions)
        recoverySettingsUpdater = ::updateRecoverySettings
        updateRecoverySettings(tempRootConfirmed)
        refreshHookRecovery(::updateRecoverySettings)
        addSection(R.string.ldsp_vm_settings_app_controls)
        var revertingSystemUiPanelSwitch = false
        val systemUiPanelStatus = TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_systemui_panel_unavailable)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        val systemUiPanelSwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_suppress_systemui_panel)
            isChecked = SystemUiVolumePanelOption.requested(applicationContext)
            setOnCheckedChangeListener { _, checked ->
                if (revertingSystemUiPanelSwitch) return@setOnCheckedChangeListener
                isEnabled = false
                Thread({
                    val success = SystemUiVolumePanelOption.set(applicationContext, checked)
                    val hookAvailable = SystemUiVolumePanelOption.available(applicationContext)
                    val canConfigure = SystemUiVolumePanelOption.canConfigure()
                    runOnUiThread {
                        if (!success) {
                            revertingSystemUiPanelSwitch = true
                            isChecked = SystemUiVolumePanelOption.requested(applicationContext)
                            revertingSystemUiPanelSwitch = false
                            Toast.makeText(this@LightningDspVolumeManagerActivity,
                                R.string.ldsp_vm_systemui_panel_toggle_failed, Toast.LENGTH_LONG).show()
                        }
                        isEnabled = canConfigure || SystemUiVolumePanelOption.requested(applicationContext)
                        systemUiPanelStatus.setText(if (hookAvailable) R.string.ldsp_vm_systemui_panel_ready
                            else R.string.ldsp_vm_systemui_panel_unavailable)
                        systemUiPanelStatus.visibility = if (success && checked && hookAvailable) View.GONE else View.VISIBLE
                        refreshHookRecovery(::updateRecoverySettings)
                    }
                }, "LDSP-systemui-panel-toggle").start()
            }
        }
        controls.addView(systemUiPanelSwitch)
        controls.addView(systemUiPanelStatus)
        Thread({
            val hookAvailable = SystemUiVolumePanelOption.available(applicationContext)
            val canConfigure = SystemUiVolumePanelOption.canConfigure()
            val requested = SystemUiVolumePanelOption.requested(applicationContext)
            runOnUiThread {
                revertingSystemUiPanelSwitch = true
                systemUiPanelSwitch.isChecked = requested
                revertingSystemUiPanelSwitch = false
                systemUiPanelSwitch.isEnabled = canConfigure || requested
                systemUiPanelStatus.setText(if (hookAvailable) R.string.ldsp_vm_systemui_panel_ready
                    else R.string.ldsp_vm_systemui_panel_unavailable)
                systemUiPanelStatus.visibility = if (hookAvailable && requested) View.GONE else View.VISIBLE
            }
        }, "LDSP-systemui-panel-check").start()
        var revertingAudioFocusSwitch = false
        val audioFocusStatus = TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_audio_focus_checking)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        var updateAudioFocusRecoveryButton: ((Boolean, Boolean, Boolean) -> Unit)? = null
        val audioFocusSwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_disable_audio_focus)
            isEnabled = false
            setOnCheckedChangeListener { _, checked ->
                if (revertingAudioFocusSwitch) return@setOnCheckedChangeListener
                isEnabled = false
                Thread({
                    val success = DisableAudioFocusOption.set(applicationContext, checked)
                    val rootAvailable = DisableAudioFocusOption.canConfigure()
                    val hookAvailable = DisableAudioFocusOption.available()
                    runOnUiThread {
                        if (!success) {
                            revertingAudioFocusSwitch = true
                            isChecked = DisableAudioFocusOption.requested(applicationContext)
                            revertingAudioFocusSwitch = false
                            Toast.makeText(this@LightningDspVolumeManagerActivity,
                                R.string.ldsp_vm_audio_focus_root_failed, Toast.LENGTH_LONG).show()
                        }
                        isEnabled = rootAvailable
                        audioFocusStatus.setText(if (hookAvailable) R.string.ldsp_vm_audio_focus_ready
                            else R.string.ldsp_vm_audio_focus_unavailable)
                        audioFocusStatus.visibility = if (success && checked && hookAvailable) View.GONE else View.VISIBLE
                        updateAudioFocusRecoveryButton?.invoke(
                            rootAvailable,
                            DisableAudioFocusOption.requested(applicationContext),
                            hookAvailable,
                        )
                        refreshHookRecovery(::updateRecoverySettings)
                    }
                }, "LDSP-audio-focus-toggle").start()
            }
        }
        val audioFocusSoftRebootButton = MaterialButton(settingsContext).apply {
            setText(R.string.ldsp_vm_audio_focus_soft_reboot)
            visibility = View.GONE
            setOnClickListener {
                MaterialAlertDialogBuilder(this@LightningDspVolumeManagerActivity)
                    .setTitle(R.string.ldsp_vm_audio_focus_soft_reboot_title)
                    .setMessage(R.string.ldsp_vm_audio_focus_soft_reboot_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.ldsp_vm_temp_root_soft_reboot) { _, _ ->
                        lifecycleScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                TempRootHookRecovery.requestSoftRebootForHookActivation()
                            }
                            val message = when (result) {
                                TempRootHookRecovery.RecoveryResult.STARTED -> R.string.ldsp_vm_temp_root_soft_reboot_started
                                TempRootHookRecovery.RecoveryResult.UNSUPPORTED -> R.string.ldsp_vm_temp_root_soft_reboot_unsupported
                                TempRootHookRecovery.RecoveryResult.ROOT_UNAVAILABLE -> R.string.ldsp_vm_temp_root_recovery_no_root
                                TempRootHookRecovery.RecoveryResult.FAILED -> R.string.ldsp_vm_temp_root_recovery_failed
                            }
                            Toast.makeText(this@LightningDspVolumeManagerActivity, message, Toast.LENGTH_LONG).show()
                        }
                    }
                    .show()
            }
        }
        updateAudioFocusRecoveryButton = { rootAvailable, requested, hookAvailable ->
            audioFocusSoftRebootButton.visibility = if (rootAvailable && requested && !hookAvailable)
                View.VISIBLE else View.GONE
        }
        controls.addView(audioFocusSwitch)
        controls.addView(audioFocusStatus)
        controls.addView(audioFocusSoftRebootButton)
        Thread({
            val available = DisableAudioFocusOption.available()
            val active = available && DisableAudioFocusOption.active()
            val rootAvailable = DisableAudioFocusOption.canConfigure()
            val requested = DisableAudioFocusOption.requested(applicationContext)
            runOnUiThread {
                revertingAudioFocusSwitch = true
                audioFocusSwitch.isChecked = requested
                revertingAudioFocusSwitch = false
                audioFocusSwitch.isEnabled = rootAvailable
                audioFocusStatus.setText(if (available) R.string.ldsp_vm_audio_focus_ready
                    else R.string.ldsp_vm_audio_focus_unavailable)
                audioFocusStatus.visibility = if (active) View.GONE else View.VISIBLE
                audioFocusSoftRebootButton.visibility = if (rootAvailable && requested && !available)
                    View.VISIBLE else View.GONE
            }
        }, "LDSP-audio-focus-check").start()
        val sessionMode = !(application as MainApplication).isGlobalMode
        val appDspSwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_app_dsp_power)
            // Keep discoverable in Global Mode without enabling unsupported per-app control.
            visibility = View.VISIBLE
            isChecked = preferences.getBoolean("show_session_dsp_controls", false)
            isEnabled = sessionMode
        }
        val appDspSummary = TextView(settingsContext).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        val alwaysShowAppDspSwitch = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_app_dsp_power_always)
            isChecked = preferences.getBoolean("always_show_session_dsp_controls", true)
        }
        val alwaysShowAppDspSummary = TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_app_dsp_power_always_summary)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        fun refreshAppDspSettingVisibility() {
            appDspSummary.setText(when {
                !sessionMode -> R.string.ldsp_vm_app_dsp_power_global_summary
                appDspSwitch.isChecked -> R.string.ldsp_vm_app_dsp_power_enabled_summary
                else -> R.string.ldsp_vm_app_dsp_power_summary
            })
            alwaysShowAppDspSummary.setText(if (alwaysShowAppDspSwitch.isChecked)
                R.string.ldsp_vm_app_dsp_power_always_summary else R.string.ldsp_vm_app_dsp_power_on_demand_summary)
            val showAlwaysSetting = sessionMode && appDspSwitch.isChecked
            alwaysShowAppDspSwitch.visibility = if (showAlwaysSetting) View.VISIBLE else View.GONE
            alwaysShowAppDspSummary.visibility = if (showAlwaysSetting) View.VISIBLE else View.GONE
        }
        appDspSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.edit().putBoolean("show_session_dsp_controls", checked).apply()
            refreshAppDspSettingVisibility()
        }
        alwaysShowAppDspSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.edit().putBoolean("always_show_session_dsp_controls", checked).apply()
            refreshAppDspSettingVisibility()
        }
        controls.addView(appDspSwitch)
        controls.addView(appDspSummary)
        controls.addView(alwaysShowAppDspSwitch)
        controls.addView(alwaysShowAppDspSummary)
        refreshAppDspSettingVisibility()

        var mediaPermissionPending = false
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_media_play_pause)
            isChecked = preferences.getBoolean(SHOW_MEDIA_CONTROLS_KEY, false)
            setOnCheckedChangeListener { _, checked ->
                if (!checked) {
                    LightningDspVolumeManager.setShowMediaControls(false)
                    return@setOnCheckedChangeListener
                }
                if (mediaPermissionPending) return@setOnCheckedChangeListener
                mediaPermissionPending = true
                isEnabled = false
                lifecycleScope.launch {
                    try {
                        val accessGranted = withContext(Dispatchers.IO) {
                            NotificationListenerComponentLifecycle.enableForMediaControlsRequest(
                                this@LightningDspVolumeManagerActivity)
                            NotificationListenerAccessGrant.grant(
                                Process.myUid() / 100000,
                                { NotificationManagerCompat.getEnabledListenerPackages(this@LightningDspVolumeManagerActivity)
                                    .contains(packageName) },
                                { RootShellImpl.hasRootShell() },
                                { RootShellImpl.cmd(it) },
                            )
                        }
                        if (accessGranted) {
                            LightningDspVolumeManager.setShowMediaControls(true)
                        } else {
                            NotificationListenerComponentLifecycle.sync(this@LightningDspVolumeManagerActivity)
                            isChecked = false
                            Toast.makeText(this@LightningDspVolumeManagerActivity,
                                R.string.ldsp_vm_media_play_pause_access_failed, Toast.LENGTH_LONG).show()
                            openPermissionSettings(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                    ComponentName(packageName, NotificationListenerService::class.java.name).flattenToString()))
                        }
                    } finally {
                        mediaPermissionPending = false
                        isEnabled = true
                    }
                }
            }
        })
        controls.addView(TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_media_play_pause_summary)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        })
        val hasWorkProfile = WorkProfileAppsPolicy.hasAccessibleWorkProfile(this)
        if (hasWorkProfile) {
            controls.addView(MaterialSwitch(settingsContext).apply {
                setText(R.string.ldsp_vm_show_work_profile_apps)
                isChecked = preferences.getBoolean(
                    "show_work_profile_apps", WorkProfileVisibilityPolicy.DEFAULT_SHOW_WORK_APPS)
                setOnCheckedChangeListener { _, checked ->
                    preferences.edit().putBoolean("show_work_profile_apps", checked).apply()
                }
            })
            controls.addView(TextView(settingsContext).apply {
                setText(R.string.ldsp_vm_show_work_profile_apps_summary)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            })
        }
        addSection(R.string.ldsp_vm_settings_app_list)
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_hide_system_apps)
            isChecked = preferences.getBoolean("hide_system_apps", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("hide_system_apps", checked).apply()
            }
        })
        addSection(R.string.ldsp_vm_settings_dsp_card)
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_show_dsp)
            isChecked = preferences.getBoolean("show_dsp_card", true)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("show_dsp_card", checked).apply()
            }
        })
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_hide_inactive_dsp)
            isChecked = preferences.getBoolean("hide_inactive_dsp_card", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("hide_inactive_dsp_card", checked).apply()
            }
        })
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_monochrome_dsp_bar)
            isChecked = preferences.getBoolean("dsp_bar_monochrome", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("dsp_bar_monochrome", checked).apply()
            }
        })
        addSection(R.string.ldsp_vm_settings_floating_controls)
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_group_system_streams)
            isChecked = preferences.getBoolean("group_system_streams", true)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("group_system_streams", checked).apply()
            }
        })
        controls.addView(MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_media_icon_tap_expand)
            isChecked = preferences.getBoolean(MediaGroupExpansionPolicy.PREFERENCE_KEY, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(MediaGroupExpansionPolicy.PREFERENCE_KEY, checked).apply()
            }
        })
        controls.addView(MaterialButton(settingsContext).apply {
            setText(R.string.ldsp_vm_grant_overlay)
            setOnClickListener {
                requestOverlayAccess { LightningDspVolumeManager.refresh() }
            }
        })
        controls.addView(TextView(settingsContext).apply {
            setText(R.string.ldsp_vm_floating_theme_section)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setPadding(0, (20 * resources.displayMetrics.density).toInt(), 0, 0)
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val floatingThemeButton = MaterialButton(settingsContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * resources.displayMetrics.density).toInt()
            }
        }
        fun updateFloatingThemeLabel(theme: LightningVolumePanelTheme) {
            floatingThemeButton.setText(theme.labelRes)
        }
        updateFloatingThemeLabel(LightningVolumePanelTheme.fromPreference(
            preferences.getString(LightningVolumePanelTheme.PREFERENCE_KEY, null)
        ))
        floatingThemeButton.setOnClickListener {
            val themes = LightningVolumePanelTheme.entries.toTypedArray()
            val selected = LightningVolumePanelTheme.fromPreference(
                preferences.getString(LightningVolumePanelTheme.PREFERENCE_KEY, null)
            )
            MaterialAlertDialogBuilder(settingsContext)
                .setTitle(R.string.ldsp_vm_floating_theme_title)
                .setSingleChoiceItems(themes.map { getString(it.labelRes) }.toTypedArray(), themes.indexOf(selected)) { dialog, index ->
                    val theme = themes[index]
                    preferences.edit().putString(LightningVolumePanelTheme.PREFERENCE_KEY, theme.preferenceValue).apply()
                    updateFloatingThemeLabel(theme)
                    dialog.dismiss()
                }.show()
        }
        controls.addView(floatingThemeButton)
        val manualSettingsSwitchView = MaterialSwitch(settingsContext).apply {
            setText(R.string.ldsp_vm_temp_root_manual)
            isChecked = tempRootConfirmed || preferences.getBoolean(TempRootHookRecovery.MANUAL, false)
            isEnabled = !tempRootConfirmed
            setOnCheckedChangeListener { _, checked ->
                if (tempRootConfirmed) return@setOnCheckedChangeListener
                preferences.edit().putBoolean(TempRootHookRecovery.MANUAL, checked).apply()
                updateRecoverySettings(tempRootConfirmed)
                refreshHookRecovery(::updateRecoverySettings)
            }
        }
        manualSettingsSwitch = manualSettingsSwitchView
        controls.addView(manualSettingsSwitchView)
        val scrollingControls = ScrollView(settingsContext).apply { addView(controls) }
        val dialog = MaterialAlertDialogBuilder(settingsContext)
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0)
            .setBackgroundInsetTop(0).setBackgroundInsetBottom(0)
            .setTitle(R.string.ldsp_vm_settings)
            .setView(scrollingControls)
            .setPositiveButton(android.R.string.ok, null).create()
        dialog.setOnShowListener {
            val appContent = findViewById<View>(android.R.id.content)
            val window = dialog.window ?: return@setOnShowListener
            // Use the actual app content area, not the physical screen (split-screen/insets).
            val targetWidth = (appContent.width * 0.94f).toInt().coerceAtLeast(1)
            val maximumHeight = (appContent.height * 0.80f).toInt().coerceAtLeast(1)
            window.setGravity(Gravity.CENTER)
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            window.decorView.doOnLayout { decor ->
                if (decor.height > maximumHeight) {
                    // Keep title/actions outside the scroll area so OK stays reachable.
                    val fixedHeight = (decor.height - scrollingControls.height).coerceAtLeast(0)
                    scrollingControls.layoutParams = scrollingControls.layoutParams.apply {
                        height = (maximumHeight - fixedHeight).coerceAtLeast(1)
                    }
                    window.setLayout(targetWidth, maximumHeight)
                }
            }
        }
        dialog.setOnDismissListener { recoverySettingsUpdater = null }
        dialog.show()
    }

}
