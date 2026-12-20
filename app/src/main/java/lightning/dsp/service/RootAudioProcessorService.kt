package lightning.dsp.service

import android.app.NotificationManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.os.Build
import androidx.core.content.getSystemService
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import lightning.dsp.BuildConfig
import lightning.dsp.MainApplication
import lightning.dsp.R
import lightning.dsp.flavor.VolumeManagerLifecycle
import lightning.dsp.interop.LightningDspRemoteEngine
import lightning.dsp.interop.GlobalMixerFallbackController
import lightning.dsp.interop.AAudioCompatibilityOption
import lightning.dsp.interop.AAudioSessionReuseOption
import lightning.dsp.interop.KeepEffectsReadyOption
import lightning.dsp.interop.LightningDspControlClient
import lightning.dsp.interop.fusionmode.FusionModeModeController
import lightning.dsp.model.IEffectSession
import lightning.dsp.model.room.AppBlocklistDatabase
import lightning.dsp.model.room.AppBlocklistRepository
import lightning.dsp.model.room.BlockedApp
import lightning.dsp.session.root.OnRootSessionChangeListener
import lightning.dsp.session.root.RootSessionDumpManager
import lightning.dsp.session.root.SessionDumpAdmission
import lightning.dsp.utils.Constants
import lightning.dsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import lightning.dsp.utils.extensions.ContextExtensions.registerLocalReceiver
import lightning.dsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import lightning.dsp.utils.notifications.StatusNotificationGroup
import lightning.dsp.utils.notifications.Notifications
import lightning.dsp.utils.notifications.ServiceNotificationHelper
import lightning.dsp.utils.preferences.Preferences
import lightning.dsp.utils.sdkAbove
import lightning.dsp.utils.isRoot
import org.koin.android.ext.android.inject
import org.koin.core.component.KoinComponent
import timber.log.Timber

open class RootAudioProcessorService : BaseAudioProcessorService(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener, OnRootSessionChangeListener {

    // System services
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    // Termination flags
    @Volatile private var isServiceDisposing = false

    private val backgroundScope = MainScope()
    private var backgroundStartup: Job? = null
    private val pendingSessionCloseJobs = mutableMapOf<Int, Job>()
    private val sessionCloseGrace = SessionCloseGrace()

    // Enhanced processing
    private var sessionDumpManager: RootSessionDumpManager? = null
    private var mixerFallback: GlobalMixerFallbackController? = null
    private var fusionMode: FusionModeModeController? = null
    private var fusionModeStatus = "Starting; route coverage is unverified."
    // A retirement timeout must keep this lease fenced, not restore other engines.
    private var uncertainMixerLease: AutoCloseable? = null

    // Preferences
    private val preferences: Preferences.App by inject()

    private val dspPreferencesReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Constants.ACTION_PREFERENCES_UPDATED) {
                app.rootSessionDatabase.syncWithPreferences()
                mixerFallback?.preferencesChanged()
            }
        }
    }

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    private val blockedAppObserver = Observer<List<BlockedApp>?> { apps ->
        apps?.map { it.uid }?.toSet()?.let { uids ->
            mixerFallback?.setExcludedUids(uids)
            if (app.isEnhancedProcessing) {
                Timber.d("blockedAppObserver: Excluded UIDs: ${uids.joinToString("; ")}")
                app.rootSessionDatabase.setExcludedUids(uids.toTypedArray())
                sessionDumpManager?.pollOnce(false)
            }
        }
    }


    // App object
    private val app
        get() = application as MainApplication

    override fun onCreate() {
        super.onCreate()
        app.rootSessionDatabase.startUnifiedSessionRetention()
        app.rootSessionDatabase.setKeepEffectsReadyEnabled(
            KeepEffectsReadyOption.requested(applicationContext) && !app.isGlobalMode
        )

        if (isRoot()) backgroundScope.launch(Dispatchers.IO) {
            val compatibilityRestored = AAudioCompatibilityOption.restore(applicationContext)
            val sessionReuseRestored = AAudioSessionReuseOption.restore(applicationContext)
            val focusedSessionRestored = KeepEffectsReadyOption.restore(applicationContext)
            if (!compatibilityRestored || !sessionReuseRestored || !focusedSessionRestored)
                Timber.w("AAudio compatibility request could not be restored")
        }

        // Boot/soft-reboot may leave an output route selected without a fresh MediaRouter event.
        app.profileManager.refreshCurrentDevice()

        // Register shared preferences listener
        preferences.registerOnSharedPreferenceChangeListener(this)
        app.rootSessionDatabase.registerOnSessionChangeListener(this)
        registerLocalReceiver(dspPreferencesReceiver, IntentFilter(Constants.ACTION_PREFERENCES_UPDATED))

        // Get reference to system services
        audioManager = getSystemService<AudioManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!
        if (isRoot()) {
            ensureMixerFallback()
            fusionMode = FusionModeModeController(this, ::acquireMixerExclusive) { message, notifyUser ->
                backgroundScope.launch {
                    fusionModeStatus = message
                    if (app.isFusionMode) {
                        updateServiceNotification()
                        if (notifyUser) android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        // Setup database observer
        blockedApps.observeForever(blockedAppObserver)

        // Launch foreground service
        val notification = if (app.isFusionMode)
            ServiceNotificationHelper.createServiceNotificationFusionMode(this, fusionModeStatus)
        else if (app.rootSessionDatabase.isMixerSessionLeaseHeld())
            ServiceNotificationHelper.createServiceNotificationFusionMode(this, MIXER_CLEANUP_PENDING)
        else if (app.isGlobalMode)
            ServiceNotificationHelper.createServiceNotificationGlobal(this)
        else
            ServiceNotificationHelper.createServiceNotification(this, arrayOf())

        sdkAbove(Build.VERSION_CODES.Q) {
            startForeground(
                Notifications.ID_SERVICE_STATUS,
                notification,
                if (isRoot() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        }.below {
            startForeground(
                Notifications.ID_SERVICE_STATUS,
                notification
            )
        }

        StatusNotificationGroup.serviceStarted(this, Notifications.ID_SERVICE_STATUS)
        app.rootSessionDatabase.onProcessingStateChanged = { updateServiceNotification() }
        app.rootSessionDatabase.onRetentionPolicyChanged = { mixerFallback?.requestCheck() }

        // Preserve power without creating/clearing contexts before factory discovery.
        onSharedPreferenceChanged(preferences.preferences, getString(R.string.key_powered_on))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.d("onStartCommand")
        if (intent == null) {
            if (isRoot()) {
                VolumeManagerLifecycle.onBackgroundEntry(this)
                startBackgroundDiscovery()
            }
            return START_STICKY
        }

        if (intent.action == ACTION_STOP) {
            backgroundStartup?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_START_BACKGROUND && isRoot()) {
            VolumeManagerLifecycle.onBackgroundEntry(this)
            startBackgroundDiscovery()
            return START_REDELIVER_INTENT
        }

        if (isRoot() && app.isFusionMode) {
            // Legacy AudioEffect session intents must not stop or attach to a
            // local relay. Its controller owns startup, status, and cleanup.
            if (intent.action == ACTION_START_ENHANCED_PROCESSING) {
                fusionMode?.request(app.rootSessionDatabase.enabled)
                sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            }
            return START_STICKY
        }

        if(LightningDspRemoteEngine.discoveredPluginState() == LightningDspRemoteEngine.PluginState.Unavailable) {
            Timber.e("onStartCommand: Ignoring command because audio factory has no LightningDSP descriptor")
            if (backgroundStartup?.isActive != true) stopSelf(startId)
            return START_NOT_STICKY
        }

        initializeProcessingIfNeeded()

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START_ENHANCED_PROCESSING -> {
                if(!app.isEnhancedProcessing && !app.isFusionMode) {
                    Timber.e("onStartCommand: ACTION_START_ENHANCED_PROCESSING received, but isEnhancedProcessing is false")
                }
                sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            }
            AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                cancelPendingSessionClose(sessionId)
                if(app.rootSessionDatabase.sessionList.isEmpty())
                    sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))

                val duplicateGlobal = sessionId == 0 &&
                    app.rootSessionDatabase.hasUsableGlobalSession()
                if (!isServiceDisposing && !app.isGlobalMode && app.isEnhancedProcessing && sessionId > 0) {
                    app.rootSessionDatabase.addSessionFromEarlyOpenIntent(intent)
                } else if (!isServiceDisposing && !app.isEnhancedProcessing && !duplicateGlobal) {
                    app.rootSessionDatabase.addSessionByIntent(intent)
                }
            }
            AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                if(!app.isEnhancedProcessing) {
                    val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                    if (sessionId == 0) removeClosedSession(intent)
                    else scheduleSessionClose(intent, sessionId)
                }
            }
        }

        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceDisposing = true
        app.rootSessionDatabase.onProcessingStateChanged = null
        app.rootSessionDatabase.onRetentionPolicyChanged = null
        app.rootSessionDatabase.stopUnifiedSessionRetention()
        val oldSessionDumpManager = sessionDumpManager
        sessionDumpManager = null
        oldSessionDumpManager?.destroy()
        fusionMode?.close()
        fusionMode = null
        mixerFallback?.close()
        mixerFallback = null
        backgroundStartup?.cancel()
        pendingSessionCloseJobs.values.forEach(Job::cancel)
        pendingSessionCloseJobs.clear()
        sessionCloseGrace.clear()
        backgroundScope.cancel()

        // Stop foreground service
        stopForeground(STOP_FOREGROUND_REMOVE)

        // Unregister database observer
        blockedApps.removeObserver(blockedAppObserver)

        // Notify app about service termination and unregister
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        app.rootSessionDatabase.clearSessions()

        preferences.unregisterOnSharedPreferenceChangeListener(this)
        unregisterLocalReceiver(dspPreferencesReceiver)
        app.rootSessionDatabase.unregisterOnSessionChangeListener(this)

        notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
        StatusNotificationGroup.serviceStopped(this, Notifications.ID_SERVICE_STATUS)
    }

    /** Keep the root service and session effect warm across short soundbank/audio-track gaps. */
    private fun scheduleSessionClose(intent: Intent, sessionId: Int) {
        if (sessionId < 0 || isServiceDisposing) return
        cancelPendingSessionClose(sessionId)
        val generation = sessionCloseGrace.schedule(sessionId)
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) {
            delay(SESSION_CLOSE_GRACE_MILLIS)
            if (!sessionCloseGrace.isCurrent(sessionId, generation) || isServiceDisposing) return@launch
            sessionCloseGrace.complete(sessionId, generation)
            pendingSessionCloseJobs.remove(sessionId)
            removeClosedSession(intent)
        }
        pendingSessionCloseJobs[sessionId] = job
        job.start()
    }

    private fun cancelPendingSessionClose(sessionId: Int) {
        if (sessionId < 0) return
        sessionCloseGrace.cancel(sessionId)
        pendingSessionCloseJobs.remove(sessionId)?.cancel()
    }

    private fun removeClosedSession(intent: Intent) {
        app.rootSessionDatabase.removeSessionByIntent(intent)
        if (!app.isFusionMode && app.rootSessionDatabase.sessionList.isEmpty() && mixerFallback?.hasOwnedSessions() != true) {
            stopSelf()
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            getString(R.string.key_audioformat_processing),
            getString(R.string.key_audioformat_processing_app_mixer) -> {
                fusionMode?.request(app.isFusionMode && app.rootSessionDatabase.enabled)
                if (app.isFusionMode) {
                    // Disable previously retained engines immediately while the relay handoff drains.
                    app.rootSessionDatabase.enabled = app.rootSessionDatabase.enabled
                    sessionDumpManager?.destroy()
                    sessionDumpManager = null
                    app.rootSessionDatabase.clearPlaybackActivity()
                    updateServiceNotification()
                    return
                }
                ensureMixerFallback()
                if (isRoot()) backgroundScope.launch(Dispatchers.IO) {
                    KeepEffectsReadyOption.restore(applicationContext)
                }
                app.rootSessionDatabase.setKeepEffectsReadyEnabled(
                    KeepEffectsReadyOption.requested(applicationContext) && !app.isGlobalMode
                )
                if (!app.isGlobalMode) {
                    // The global baseline must never coexist with ordinary Session Mode engines.
                    app.rootSessionDatabase.removeSession(0)
                    if (sessionDumpManager == null) setupEnhancedProcessing()
                } else {
                    sessionDumpManager?.destroy()
                    sessionDumpManager = null
                    app.rootSessionDatabase.clearPlaybackActivity()
                    if (app.isGlobalMode) {
                        // Stop ordinary per-app engines without tearing down a
                        // healthy session-zero baseline. The supplemental
                        // controller independently reconciles its own engines.
                        app.rootSessionDatabase.sessionList.keys.filter { it > 0 }.toList()
                            .forEach(app.rootSessionDatabase::removeSession)
                    }
                }
                mixerFallback?.requestCheck()
                updateServiceNotification()
            }
            getString(R.string.key_audioformat_include_system_sounds) -> {
                if (app.isFusionMode) fusionMode?.request(true)
                else if (!app.isGlobalMode) sessionDumpManager?.pollOnce(true)
            }
            getString(R.string.key_audioformat_keep_effects_ready) -> {
                val enabled = KeepEffectsReadyOption.requested(applicationContext) && !app.isGlobalMode
                app.rootSessionDatabase.setKeepEffectsReadyEnabled(enabled)
                mixerFallback?.requestCheck()
                if (isRoot()) backgroundScope.launch(Dispatchers.IO) {
                    KeepEffectsReadyOption.restore(applicationContext)
                }
                updateServiceNotification()
            }
            getString(R.string.key_audioformat_all_mixers) -> mixerFallback?.requestCheck()
            getString(R.string.key_audioformat_aaudio_compat),
            getString(R.string.key_audioformat_aaudio_reuse_session) -> {
                if (isRoot()) backgroundScope.launch(Dispatchers.IO) {
                    KeepEffectsReadyOption.restore(applicationContext)
                }
            }
            getString(R.string.key_powered_on) -> {
                app.rootSessionDatabase.enabled = sharedPreferences?.getBoolean(key, true) ?: true
                fusionMode?.request(app.isFusionMode && app.rootSessionDatabase.enabled)
                mixerFallback?.requestCheck()
                updateServiceNotification()
            }
            getString(R.string.key_audioformat_enhanced_processing) -> {
                // If switched to enhanced processing while the service was already active...
                if (!app.isGlobalMode) {
                    setupEnhancedProcessing()
                    sessionDumpManager?.pollOnce(true)
                }
                else {
                    sessionDumpManager?.destroy()
                    sessionDumpManager = null
                    app.rootSessionDatabase.clearPlaybackActivity()
                    app.rootSessionDatabase.setExcludedUids(arrayOf())
                    if (app.isGlobalMode) {
                        app.rootSessionDatabase.sessionList.keys.filter { it > 0 }.toList()
                            .forEach(app.rootSessionDatabase::removeSession)
                    } else app.rootSessionDatabase.clearSessions()
                }
            }
        }
    }

    /** Discovery retries are limited to boot/late-load requests, never normal controls. */
    private fun startBackgroundDiscovery() {
        if (app.isFusionMode || backgroundStartup?.isActive == true) return
        backgroundStartup = backgroundScope.launch {
            for (attempt in 0 until BackgroundAudioStartupPolicy.MAX_ATTEMPTS) {
                if (app.isFusionMode) return@launch
                val state = withContext(Dispatchers.IO) {
                    LightningDspRemoteEngine.discoveredPluginState()
                }
                if (app.isFusionMode) return@launch
                if (state == LightningDspRemoteEngine.PluginState.Available) {
                    initializeProcessingIfNeeded()
                    if (BackgroundAudioStartupPolicy.shouldOpenGlobalSession(
                            app.isGlobalMode, app.rootSessionDatabase.hasUsableGlobalSession())) {
                        if (app.rootSessionDatabase.sessionList.containsKey(0))
                            app.rootSessionDatabase.removeSession(0)
                        app.rootSessionDatabase.addSession(0, android.os.Process.myUid(), packageName)
                    }
                    sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
                    return@launch
                }
                if (!BackgroundAudioStartupPolicy.shouldRetry(
                        attempt, state == LightningDspRemoteEngine.PluginState.Unsupported)) break
                delay(BackgroundAudioStartupPolicy.RETRY_INTERVAL_MS)
            }
            // Keep existing contexts and foreground lifecycle intact on discovery failure.
            Timber.w("Background audio startup: descriptor unavailable after bounded discovery")
        }
    }

    private fun initializeProcessingIfNeeded() {
        if (!app.isGlobalMode && !app.isFusionMode && sessionDumpManager == null) setupEnhancedProcessing()
    }

    private fun setupEnhancedProcessing() {
        if (isServiceDisposing || sessionDumpManager != null || app.isGlobalMode || app.isFusionMode) return
        val manager = RootSessionDumpManager(this)
        sessionDumpManager = manager
        manager.setOnSessionDump { dump ->
            if (SessionDumpAdmission.allows(!isServiceDisposing && sessionDumpManager === manager, !app.isGlobalMode)) {
                // A failed observation cannot turn a previously paused session back on.
                if (dump != null) {
                    val scanAllSessions = app.isEnhancedProcessing
                    app.rootSessionDatabase.updateSystemSoundSessions(dump, discover = !scanAllSessions)
                    if (scanAllSessions) app.rootSessionDatabase.update(dump)
                } else app.rootSessionDatabase.markPlaybackUnavailable()
                updateServiceNotification()
                manager.requestPlaybackActivityConfirmation(dump != null && app.rootSessionDatabase.needsPlaybackActivityConfirmation)
            }
        }
        manager.setOnDumpMethodChanged {
            if (SessionDumpAdmission.allows(!isServiceDisposing && sessionDumpManager === manager, !app.isGlobalMode)) {
                manager.requestPlaybackActivityConfirmation(false)
                if (app.isEnhancedProcessing) app.rootSessionDatabase.clearSessions()
            }
        }
        manager.pollOnce(false)
    }

    override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
        mixerFallback?.requestCheck()
        updateServiceNotification()
    }

    private fun ensureMixerFallback() {
        if (!isRoot() || isServiceDisposing || mixerFallback != null || app.isFusionMode ||
            app.rootSessionDatabase.isMixerSessionLeaseHeld()) return
        mixerFallback = GlobalMixerFallbackController(this) {
            !isServiceDisposing && !app.isFusionMode && !app.rootSessionDatabase.isMixerSessionLeaseHeld() &&
                app.rootSessionDatabase.enabled && preferences.get<Boolean>(R.string.key_audioformat_all_mixers) &&
                (!app.isGlobalMode || app.rootSessionDatabase.hasUsableGlobalSession())
        }
    }

    /** Called by the relay worker, never the service main thread. */
    private fun acquireMixerExclusive(): AutoCloseable? = runBlocking {
        val owners = withContext(Dispatchers.Main) {
            if (isServiceDisposing || !app.isFusionMode || !app.rootSessionDatabase.enabled) {
                Timber.w("Fusion Mode handoff refused before retirement: disposing=%s mode=%s processing=%s",
                    isServiceDisposing, app.isFusionMode, app.rootSessionDatabase.enabled)
                return@withContext null
            }
            sessionDumpManager?.destroy()
            sessionDumpManager = null
            val retiring = mixerFallback.also { mixerFallback = null; it?.close() }
            val sessionLease = app.rootSessionDatabase.acquireMixerSessionLease() ?: return@withContext null
            retiring to sessionLease
        } ?: return@runBlocking null
        val (retiring, sessionLease) = owners
        val (lease, retired) = sessionLease
        if ((retiring != null && !retiring.awaitClosed(8_000)) || LightningDspControlClient.isCoverageLeaseActive()) {
            uncertainMixerLease = lease
            Timber.e("Fusion Mode refused: supplemental retirement/coverage lease is still active; admission remains fenced")
            return@runBlocking null
        }
        val drained = withTimeoutOrNull(8_000) {
            while (retired.any { !it.isClosed() }) delay(25)
            true
        } == true
        if (!drained) {
            uncertainMixerLease = lease
            Timber.e("Fusion Mode refused: %d previous session effect(s) did not close; admission remains fenced", retired.count { !it.isClosed() })
            return@runBlocking null
        }
        if (isServiceDisposing || !app.isFusionMode || !app.rootSessionDatabase.enabled) {
            lease.close()
            return@runBlocking null
        }
        AutoCloseable {
            lease.close()
            backgroundScope.launch {
                if (!isServiceDisposing && !app.isFusionMode) {
                    ensureMixerFallback()
                    initializeProcessingIfNeeded()
                    sessionDumpManager?.pollOnce(true)
                    if (app.isGlobalMode && !app.rootSessionDatabase.hasUsableGlobalSession())
                        app.rootSessionDatabase.addSession(0, android.os.Process.myUid(), packageName)
                    mixerFallback?.requestCheck()
                    updateServiceNotification()
                }
            }
        }
    }

    private fun updateServiceNotification() {
        if (app.isFusionMode)
            ServiceNotificationHelper.pushServiceNotificationFusionMode(this, fusionModeStatus)
        else if (app.rootSessionDatabase.isMixerSessionLeaseHeld())
            ServiceNotificationHelper.pushServiceNotificationFusionMode(this, MIXER_CLEANUP_PENDING)
        else if(preferences.get<Boolean>(R.string.key_audioformat_processing))
            ServiceNotificationHelper.pushServiceNotificationGlobal(this)
        else
            ServiceNotificationHelper.pushServiceNotification(this, app.rootSessionDatabase.activeProcessingSessions())
    }

    companion object {
        private const val MIXER_CLEANUP_PENDING = "Previous Fusion Mode cleanup is pending or uncertain; other DSP is held off."
        const val SESSION_CLOSE_GRACE_MILLIS = 10_000L
        const val ACTION_START_ENHANCED_PROCESSING = BuildConfig.APPLICATION_ID + ".root.service.START_ENHANCED"
        const val ACTION_START_BACKGROUND = BuildConfig.APPLICATION_ID + ".root.service.START_BACKGROUND"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".root.service.STOP"

        /** No Activity or synchronous root/plugin probe on the boot receiver thread. */
        fun startBackground(context: Context) {
            val intent = Intent(context,
                me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService::class.java
            ).setAction(ACTION_START_BACKGROUND)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            } catch (ex: Exception) {
                Timber.w(ex, "Background audio startup was not permitted")
            }
        }

        fun startService(context: Context, intent: Intent) {
            Timber.d("startService: intent=$intent")

            // Fusion's local DSP does not need a framework AudioEffect descriptor.
            val localFusionStart = isRoot() && intent.action == ACTION_START_ENHANCED_PROCESSING &&
                (context.applicationContext as MainApplication).isFusionMode
            if(intent.action != ACTION_STOP && !localFusionStart &&
                LightningDspRemoteEngine.isPluginInstalled() == LightningDspRemoteEngine.PluginState.Unavailable) {
                Timber.e("Service launch cancelled. Plugin not installed.")
                return
            }

            try {
                sdkAbove(Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                }.below {
                    context.startService(intent)
                }
            }
            catch (ex: Exception) {
                Timber.e("Failed to start service. Try to disable battery optimizations")
                Timber.e(ex)
            }
        }

        fun startServiceEnhanced(context: Context) {
            try {
                Intent(context, me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService::class.java)
                    .apply { this.action = ACTION_START_ENHANCED_PROCESSING }
                    .run { startService(context, this) }
            }
            catch (ex: Exception) {
                Timber.e("Failed to start service. Try to disable battery optimizations")
                Timber.e(ex)
            }
        }

        fun stopService(context: Context) {
            try {
                Intent(context, me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService::class.java)
                    .apply { this.action = ACTION_STOP }
                    .run { startService(context, this) }
            }
            catch(ex: Exception) {
                Timber.e(ex)
            }
        }

        fun updateGlobalMode(context: Context, enable: Boolean) {
            Timber.d("updateGlobalMode: enable=$enable")

            val action =
                if (enable) AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION
                else AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION
            Intent(context, me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService::class.java)
                .apply { this.action = action }
                .apply { putExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) }
                .run { startService(context, this) }
        }
    }
}
