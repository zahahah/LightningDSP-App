package lightning.dsp.interop.fusionmode

import android.content.Context
import android.content.SharedPreferences
import lightning.dsp.session.shared.SESSION_DSP_ENABLED_PREFIX
import lightning.dsp.R
import lightning.dsp.utils.Constants
import java.util.concurrent.Executors
import timber.log.Timber

/** Serial, root-only owner. All I/O and waits stay off the main thread. */
internal class FusionModeModeController(
    context: Context,
    private val acquireExclusive: () -> AutoCloseable?,
    private val onStatus: (String) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val panel = app.getSharedPreferences("lightningdsp_volume_panel", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val directPolicyUpdates = FusionModePolicyMixAidl.isAvailable()
    private val launcher = FusionModeProcessLauncher(app, directPolicyUpdates)
    private val inventory = FusionModeUidInventory(app, directPolicyUpdates)
    private val appPrefs = app.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE)
    private fun modeAndPowerWanted(): Boolean =
        appPrefs.getBoolean(app.getString(R.string.key_audioformat_processing_app_mixer), false) &&
            appPrefs.getBoolean(app.getString(R.string.key_powered_on), true)
    private val effect = FusionModeEffectPreparer(app, ::modeAndPowerWanted)
    private var requested = false
    private var running = false
    private var selected = emptySet<Int>()
    private var selectedSystemSounds = true
    private var selectedStabilityMode = false
    private var selectedMediaKeyToggle = true
    private var selectedUsers = setOf(android.os.Process.myUid() / 100000)
    private var selectedWorkProfileIncluded = false
    private var disposed = false
    private var standbyLease: AutoCloseable? = null
    private var lastStatus: String? = null
    private fun status(value: String) {
        if (value != lastStatus) { lastStatus = value; onStatus(value) }
    }
    private val stabilityModeKey = app.getString(R.string.key_audioformat_fusion_stability_mode)
    private val mediaKeyToggleKey = app.getString(R.string.key_audioformat_fusion_media_key_toggle)
    private val supervisor: FusionModeSupervisor = FusionModeSupervisor({
        launcher.launch(selected, selectedSystemSounds, selectedUsers,
            appPrefs.getBoolean(stabilityModeKey, false),
            appPrefs.getBoolean(mediaKeyToggleKey, true))
    }, acquireExclusive, effect::prepare,
        { modeAndPowerWanted() && inventory.readRoute(selectedSystemSounds)?.let {
            it.userIds == selectedUsers && it.excludedUids == selected &&
                it.includesSystemSounds == selectedSystemSounds && it.workProfileIncluded == selectedWorkProfileIncluded
        } == true }, directPolicyUpdates = directPolicyUpdates) { clean ->
        runCatching {
            executor.execute {
                if (requested && !supervisor.isActive()) {
                    running = false
                    status(if (clean) app.getString(R.string.fusion_relay_stopped)
                        else app.getString(R.string.fusion_relay_stopped_cleanup))
                }
            }
        }
    }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith(SESSION_DSP_ENABLED_PREFIX) || key == "process_work_profile_audio") runCatching { executor.execute { reconcile(false) } }
    }
    private val appListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            app.getString(R.string.key_audioformat_include_system_sounds) ->
                runCatching { executor.execute { reconcile(false) } }
            mediaKeyToggleKey -> runCatching { executor.execute { if (requested) reconcile(renew = true) } }
            stabilityModeKey -> runCatching { executor.execute { if (requested) reconcile(renew = true) } }
        }
    }

    init {
        panel.registerOnSharedPreferenceChangeListener(listener)
        appPrefs.registerOnSharedPreferenceChangeListener(appListener)
        executor.scheduleWithFixedDelay({ if (requested) reconcile(false) }, 2, 2, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun request(enable: Boolean) {
        runCatching { executor.execute { requested = enable; reconcile(false) } }
    }

    private fun reconcile(renew: Boolean) {
        if (disposed) return
        val requestedSystemSounds = appPrefs.getBoolean(app.getString(R.string.key_audioformat_include_system_sounds), false)
        val requestedStabilityMode = appPrefs.getBoolean(stabilityModeKey, false)
        val requestedMediaKeyToggle = appPrefs.getBoolean(mediaKeyToggleKey, true)
        val route = if (requested) inventory.readRoute(requestedSystemSounds) else null
        val next = if (requested) route?.excludedUids else emptySet()
        val nextUsers = route?.userIds ?: setOf(android.os.Process.myUid() / 100000)
        val nextSystemSounds = route?.includesSystemSounds ?: requestedSystemSounds
        val nextWorkProfileIncluded = route?.workProfileIncluded ?: false
        val systemSoundFallback = requested && requestedSystemSounds && route != null && !route.includesSystemSounds
        if (next == null || next.isEmpty()) {
            supervisor.close()
            running = false
            selected = emptySet()
            if (!requested) { runCatching { standbyLease?.close() }; standbyLease = null }
            if (supervisor.hasOwner()) {
                status(app.getString(R.string.fusion_cleanup_uncertain))
                return
            }
            if (requested && standbyLease == null) standbyLease = runCatching(acquireExclusive).getOrNull()
            if (requested) {
                Timber.w("Fusion Mode unavailable: incomplete inventory or too many UID exclusions")
                status(if (standbyLease == null)
                    app.getString(R.string.fusion_handoff_unavailable)
                else app.getString(R.string.fusion_inventory_unavailable))
            } else status(app.getString(R.string.fusion_stop_requested))
            return
        }
        if (running && !renew && selected == next && selectedSystemSounds == nextSystemSounds &&
            selectedUsers == nextUsers && selectedWorkProfileIncluded == nextWorkProfileIncluded &&
            selectedStabilityMode == requestedStabilityMode && selectedMediaKeyToggle == requestedMediaKeyToggle) {
            status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded))
            return
        }
        if (running && !renew) {
            if (supervisor.updateRules(next, nextSystemSounds, nextUsers)) {
                selected = next
                selectedSystemSounds = nextSystemSounds
                selectedUsers = nextUsers
                selectedWorkProfileIncluded = nextWorkProfileIncluded
                status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded,
                    updated = true))
            } else {
                running = false
                Timber.w("Fusion Mode rule update failed: %s", supervisor.lastFailureReason)
                status(app.getString(R.string.fusion_rules_update_failed))
            }
            return
        }
        runCatching { standbyLease?.close() }
        standbyLease = null
        if (running) supervisor.close()
        running = false
        selected = next
        selectedSystemSounds = nextSystemSounds
        selectedStabilityMode = requestedStabilityMode
        selectedMediaKeyToggle = requestedMediaKeyToggle
        selectedUsers = nextUsers
        selectedWorkProfileIncluded = nextWorkProfileIncluded
        if (requested) {
            running = supervisor.start()
            if (!running) {
                val reason = supervisor.lastFailureReason ?: "an existing relay or exclusive owner is still active"
                Timber.w("Fusion Mode startup failed: %s; original route is not claimed", reason)
                status(app.getString(R.string.fusion_start_failed, reason))
            } else status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded,
                started = true))
        }
    }

    private fun activeStatus(systemSoundFallback: Boolean, workProfileFallback: Boolean,
        updated: Boolean = false, started: Boolean = false): String {
        val prefix = when {
            started -> app.getString(R.string.fusion_started)
            updated -> app.getString(R.string.fusion_updated)
            else -> app.getString(R.string.fusion_active)
        }
        val limitations = buildList {
            if (workProfileFallback) add(app.getString(R.string.fusion_work_profile_excluded))
            if (systemSoundFallback) add(app.getString(R.string.fusion_system_sounds_excluded))
        }
        return if (limitations.isEmpty()) app.getString(R.string.notification_fusion_relay_working)
        else (listOf(prefix) + limitations).joinToString(" ")
    }

    override fun close() {
        panel.unregisterOnSharedPreferenceChangeListener(listener)
        appPrefs.unregisterOnSharedPreferenceChangeListener(appListener)
        runCatching {
            executor.execute {
                disposed = true
                requested = false
                supervisor.close()
                runCatching { standbyLease?.close() }
                standbyLease = null
                executor.shutdownNow()
            }
        }
    }
}
