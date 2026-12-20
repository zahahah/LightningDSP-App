package lightning.dsp.interop.fusionmode

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.PowerManager
import androidx.core.content.ContextCompat
import lightning.dsp.session.shared.SESSION_DSP_ENABLED_PREFIX
import lightning.dsp.R
import lightning.dsp.utils.Constants
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import timber.log.Timber

/** Serial, root-only owner. All I/O and waits stay off the main thread. */
internal class FusionModeModeController(
    context: Context,
    private val acquireExclusive: () -> AutoCloseable?,
    private val onStatus: (String, Boolean) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val panel = app.getSharedPreferences("lightningdsp_volume_panel", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val directPolicyUpdates = FusionModePolicyMixAidl.isAvailable()
    private val launcher = FusionModeProcessLauncher(app, directPolicyUpdates)
    private val inventory = FusionModeUidInventory(app, directPolicyUpdates)
    private val appPrefs = app.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE)
    private val autoSuspendKey = app.getString(R.string.key_audioformat_fusion_auto_suspend)
    private val powerManager = app.getSystemService(PowerManager::class.java)
    private var screenInteractive = powerManager?.isInteractive ?: true
    private var relayPlaybackIdle: Boolean? = null
    private var suspendedForIdle = false
    private var activeRelayGeneration = 0L
    private var idleSuspendTask: ScheduledFuture<*>? = null
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val interactive = when (intent.action) {
                Intent.ACTION_SCREEN_ON -> true
                Intent.ACTION_SCREEN_OFF -> false
                else -> return
            }
            runCatching { executor.execute { onScreenInteractivityChanged(interactive) } }
        }
    }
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
    private fun status(value: String, notifyUser: Boolean = true) {
        if (value != lastStatus) { lastStatus = value; onStatus(value, notifyUser) }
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
        } == true }, directPolicyUpdates = directPolicyUpdates,
        onPlaybackIdleStateChanged = { generation, idle ->
            runCatching {
                executor.execute {
                    if (generation == activeRelayGeneration) onRelayPlaybackStateChanged(idle)
                }
            }
        }) { clean ->
        runCatching {
            executor.execute {
                if (requested && !suspendedForIdle && !supervisor.isActive()) {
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
            autoSuspendKey -> runCatching { executor.execute { onAutoSuspendPreferenceChanged() } }
        }
    }

    init {
        panel.registerOnSharedPreferenceChangeListener(listener)
        appPrefs.registerOnSharedPreferenceChangeListener(appListener)
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val registration = runCatching {
            ContextCompat.registerReceiver(app, screenReceiver, screenFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        screenReceiverRegistered = registration.isSuccess
        if (!screenReceiverRegistered) {
            Timber.w("Fusion idle auto-suspend disabled because screen events could not be observed")
        }
        executor.scheduleWithFixedDelay({ if (requested) reconcile(false) }, 2, 2, TimeUnit.SECONDS)
    }

    fun request(enable: Boolean) {
        runCatching {
            executor.execute {
                if (requested != enable) {
                    requested = enable
                    cancelIdleSuspend()
                    suspendedForIdle = false
                    relayPlaybackIdle = null
                }
                reconcile(false)
            }
        }
    }

    private fun reconcile(renew: Boolean, notifyUser: Boolean = true) {
        if (disposed) return
        if (suspendedForIdle) {
            val autoSuspend = appPrefs.getBoolean(autoSuspendKey, true)
            if (requested && modeAndPowerWanted() && autoSuspend && !screenInteractive) {
                status(app.getString(R.string.fusion_auto_suspended), notifyUser = false)
                return
            }
            suspendedForIdle = false
        }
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
                status(app.getString(R.string.fusion_cleanup_uncertain), notifyUser)
                return
            }
            if (requested && standbyLease == null) standbyLease = runCatching(acquireExclusive).getOrNull()
            if (requested) {
                Timber.w("Fusion Mode unavailable: incomplete inventory or too many UID exclusions")
                status(if (standbyLease == null)
                    app.getString(R.string.fusion_handoff_unavailable)
                else app.getString(R.string.fusion_inventory_unavailable), notifyUser)
            } else status(app.getString(R.string.fusion_stop_requested), notifyUser)
            return
        }
        if (running && !renew && selected == next && selectedSystemSounds == nextSystemSounds &&
            selectedUsers == nextUsers && selectedWorkProfileIncluded == nextWorkProfileIncluded &&
            selectedStabilityMode == requestedStabilityMode && selectedMediaKeyToggle == requestedMediaKeyToggle) {
            status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded), notifyUser)
            return
        }
        if (running && !renew) {
            if (supervisor.updateRules(next, nextSystemSounds, nextUsers)) {
                selected = next
                selectedSystemSounds = nextSystemSounds
                selectedUsers = nextUsers
                selectedWorkProfileIncluded = nextWorkProfileIncluded
                status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded,
                    updated = true), notifyUser)
            } else {
                running = false
                Timber.w("Fusion Mode rule update failed: %s", supervisor.lastFailureReason)
                status(app.getString(R.string.fusion_rules_update_failed), notifyUser)
            }
            return
        }
        runCatching { standbyLease?.close() }
        standbyLease = null
        // A restarted relay needs a fresh idle report and a full timeout; never
        // let an old relay's deadline carry over into the new helper.
        cancelIdleSuspend()
        relayPlaybackIdle = null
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
            activeRelayGeneration = supervisor.currentGeneration()
            if (!running) {
                val reason = supervisor.lastFailureReason ?: "an existing relay or exclusive owner is still active"
                Timber.w("Fusion Mode startup failed: %s; original route is not claimed", reason)
                status(app.getString(R.string.fusion_start_failed, reason), notifyUser)
            } else status(activeStatus(systemSoundFallback, requested && panel.getBoolean("process_work_profile_audio", true) && !nextWorkProfileIncluded,
                started = true), notifyUser)
        }
    }

    private fun onScreenInteractivityChanged(interactive: Boolean) {
        if (disposed || screenInteractive == interactive) return
        screenInteractive = interactive
        if (interactive) {
            cancelIdleSuspend()
            if (FusionModeAutoSuspendPolicy.shouldResume(requested && modeAndPowerWanted(), true, suspendedForIdle)) {
                suspendedForIdle = false
                reconcile(renew = false, notifyUser = false)
            }
        } else scheduleIdleSuspendIfEligible()
    }

    private fun onRelayPlaybackStateChanged(idle: Boolean) {
        if (disposed) return
        relayPlaybackIdle = idle
        if (idle) scheduleIdleSuspendIfEligible() else cancelIdleSuspend()
    }

    private fun onAutoSuspendPreferenceChanged() {
        val enabled = appPrefs.getBoolean(autoSuspendKey, true)
        if (!enabled) {
            cancelIdleSuspend()
            if (suspendedForIdle) {
                suspendedForIdle = false
                reconcile(renew = false, notifyUser = false)
            }
        } else scheduleIdleSuspendIfEligible()
    }

    private fun scheduleIdleSuspendIfEligible() {
        val eligible = FusionModeAutoSuspendPolicy.shouldArm(
            enabled = appPrefs.getBoolean(autoSuspendKey, true),
            fusionRequested = requested && modeAndPowerWanted(),
            relayRunning = running && supervisor.isActive(),
            screenInteractive = screenInteractive,
            playbackIdle = relayPlaybackIdle == true,
            screenEventsAvailable = screenReceiverRegistered,
        )
        if (!eligible) {
            cancelIdleSuspend()
            return
        }
        if (idleSuspendTask?.isDone == false) return
        idleSuspendTask = executor.schedule({
            idleSuspendTask = null
            screenInteractive = powerManager?.isInteractive ?: true
            if (FusionModeAutoSuspendPolicy.shouldArm(
                    enabled = appPrefs.getBoolean(autoSuspendKey, true),
                    fusionRequested = requested && modeAndPowerWanted(),
                    relayRunning = running && supervisor.isActive(),
                    screenInteractive = screenInteractive,
                    playbackIdle = relayPlaybackIdle == true,
                    screenEventsAvailable = screenReceiverRegistered,
                )) suspendFusionForIdle()
        }, FusionModeAutoSuspendPolicy.IDLE_SCREEN_OFF_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
    }

    private fun cancelIdleSuspend() {
        idleSuspendTask?.cancel(false)
        idleSuspendTask = null
    }

    private fun suspendFusionForIdle() {
        if (disposed || !FusionModeAutoSuspendPolicy.shouldArm(
                enabled = appPrefs.getBoolean(autoSuspendKey, true),
                fusionRequested = requested && modeAndPowerWanted(),
                relayRunning = running && supervisor.isActive(),
                screenInteractive = screenInteractive,
                playbackIdle = relayPlaybackIdle == true,
                screenEventsAvailable = screenReceiverRegistered,
            )) return
        // The helper checks for recent PCM/source activity and drains its queue
        // once more before agreeing. This closes the timer-to-audio race.
        suspendedForIdle = true
        when (supervisor.suspendIfPlaybackIdle()) {
            false -> {
                suspendedForIdle = false
                relayPlaybackIdle = false
                return
            }
            null -> {
                suspendedForIdle = false
                if (supervisor.isActive()) {
                    relayPlaybackIdle = true
                    scheduleIdleSuspendIfEligible()
                }
                Timber.w("Fusion idle auto-suspend was not confirmed; keeping the relay active")
                return
            }
            true -> Unit
        }
        // Close the whole owner, not only AudioTrack: the active AudioRecord on
        // the loopback mix is also part of Fusion's idle power footprint.
        supervisor.close()
        if (supervisor.hasOwner()) {
            suspendedForIdle = false
            running = supervisor.isActive()
            status(app.getString(R.string.fusion_cleanup_uncertain), notifyUser = false)
            return
        }
        running = false
        relayPlaybackIdle = null
        screenInteractive = powerManager?.isInteractive ?: true
        if (screenInteractive || !requested || !modeAndPowerWanted() || !appPrefs.getBoolean(autoSuspendKey, true)) {
            // If the screen woke or the option/mode changed during confirmation,
            // immediately restore the requested Fusion route instead of leaving it suspended.
            suspendedForIdle = false
            if (requested && modeAndPowerWanted()) reconcile(renew = false, notifyUser = false)
            return
        }
        status(app.getString(R.string.fusion_auto_suspended), notifyUser = false)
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
        if (screenReceiverRegistered) runCatching { app.unregisterReceiver(screenReceiver) }
        runCatching {
            executor.execute {
                disposed = true
                requested = false
                cancelIdleSuspend()
                supervisor.close()
                runCatching { standbyLease?.close() }
                standbyLease = null
                executor.shutdownNow()
            }
        }
    }
}
