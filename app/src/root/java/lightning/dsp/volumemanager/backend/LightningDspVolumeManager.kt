package lightning.dsp.volumemanager.backend

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import lightning.dsp.volumemanager.surface.VolumePanelSurfaceClient
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import lightning.dsp.volumemanager.ui.LightningVolumeOverlay
import lightning.dsp.MainApplication
import lightning.dsp.R
import lightning.dsp.service.NotificationListenerComponentLifecycle
import me.timschneeberger.rootlessjamesdsp.service.NotificationListenerService
import lightning.dsp.utils.Constants
import lightning.dsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import lightning.dsp.session.shared.SessionDspControlPreferences
import lightning.dsp.session.shared.SESSION_DSP_ENABLED_PREFIX
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import timber.log.Timber

/** Persisted opt-in and serialized ownership of the private root playback process. */
enum class VolumeAccessMode { ROOT, SHIZUKU }

object LightningDspVolumeManager {
    private lateinit var context: Context
    private lateinit var preferences: SharedPreferences
    private lateinit var panelPreferences: SharedPreferences
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "LightningDSP-volume-control").apply { isDaemon = true }
    }
    private val mutableState = MutableLiveData(VolumeManagerState())
    val state: LiveData<VolumeManagerState> = mutableState
    @Volatile private var process: Process? = null
    private var session: VolumePipeSession? = null
    @Volatile private var commandSession: VolumePipeSession? = null
    private var serviceOwner: Any? = null
    private var restartPending = false
    private val connectionRecovery = VolumeConnectionRecovery()
    private var reconnectWatch: ScheduledFuture<*>? = null
    private var cleanupUncertain = false
    private var cleanupRecoveryWatch: ScheduledFuture<*>? = null
    private var cleanupInspector: Process? = null
    private val cleanupLedger by lazy {
        VolumeCleanupLedger(
            dirtyNonce = {
                if (preferences.getBoolean("cleanup_uncertain", false)) preferences.getString("cleanup_receipt_nonce", "") ?: ""
                else null
            },
            dirtyBootId = { preferences.getString("cleanup_boot_id", null) },
            currentBootId = { runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull() },
            persist = { nonce, bootId ->
                preferences.edit().putBoolean("cleanup_uncertain", nonce != null)
                    .putString("cleanup_receipt_nonce", nonce)
                    .putString("cleanup_boot_id", bootId).commit()
            },
            readReceipt = { nonce -> readCleanupReceipt(nonce) },
            verifyPreviousOwner = { nonce, journal -> verifyPreviousPlaybackOwner(nonce, journal) }
        )
    }
    private var applications: List<ApplicationInfo> = emptyList()
    private var labels: Map<String, String> = emptyMap()
    private var uidCounts: Map<Int, Int> = emptyMap()
    private var activeUids: Set<Int> = emptySet()
    private var seenUids: Set<Int> = emptySet()
    private var connected = false
    private var error: String? = null
    @Volatile private var systemVolumeError: String? = null
    private val recentPlayback = RecentPlaybackHistory()
    private var recentPackages: List<String> = emptyList()
    private val mediaRetention = PausedMediaRetention()
    private val dspControlRowRetention = DspControlRowRetention()
    private val mediaControllers = linkedMapOf<String, MutableList<MediaController>>()
    private var currentMediaTokens: Set<MediaSession.Token> = emptySet()
    private val mediaCallbackHandler = Handler(Looper.getMainLooper())
    private var mediaSessionManager: MediaSessionManager? = null
    private var mediaSessionListenerRegistered = false
    private var mediaExpiryWatch: ScheduledFuture<*>? = null
    private val explicitMediaPauseRequests = ExplicitMediaPauseRequests<MediaSession.Token>()
    private val mediaSessionListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        worker.execute { updateMediaControllers(controllers.orEmpty()) }
    }
    private val mediaControllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
            worker.execute { refreshMediaState() }
        }
        override fun onSessionDestroyed() {
            worker.execute { refreshMediaSessions() }
        }
    }
    private val panelPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SHOW_MEDIA_CONTROLS_KEY || key == null) worker.execute { configureMediaControls() }
        if (key == SystemUiVolumePanelOption.KEY || key == null) worker.execute {
            if (SystemUiVolumePanelOption.requested(context)) VolumePanelSurfaceClient.prepare(context)
            else VolumePanelSurfaceClient.hide(context)
            sendSettings()
        }
        if (key == null || key.startsWith(SESSION_DSP_ENABLED_PREFIX) || key == "process_work_profile_audio")
            worker.execute { publish(force = true) }
    }
    private var systemVolumeOperationId = 0L
    private var generation = 0
    private var lastResponseAt = 0L
    private var heartbeatWatch: ScheduledFuture<*>? = null
    private var lastPublished: VolumeManagerState? = null
    private var foregroundPackage: String? = null
    private val operationSequence = java.util.concurrent.atomic.AtomicLong(
        SystemClock.elapsedRealtime().coerceAtLeast(1L) * 1_000L
    )
    @Volatile private var overlayReady = false
    val isOverlayReady: Boolean get() = overlayReady
    private var overlayError: String? = null

    fun onSurfaceReadinessChanged() {
        if (::panelPreferences.isInitialized) worker.execute { sendSettings() }
    }

    /** Recheck a late SystemUI scope only while the enabled root manager already owns its worker. */
    fun onSystemUiHookReady() {
        worker.execute {
            if (!::preferences.isInitialized) return@execute
            if (!isEnabled || process == null) return@execute
            SystemUiVolumePanelOption.scheduleDefaultIfReady(context)
        }
    }

    fun reportOverlayUnavailable(reason: String) {
        worker.execute {
            overlayReady = false; overlayError = reason
            sendSettings(); publish()
        }
    }

    fun reportOverlayAvailable() {
        worker.execute {
            overlayReady = true; overlayError = null
            sendSettings(); publish()
        }
    }
    val isEnabled: Boolean get() = ::preferences.isInitialized && preferences.getBoolean("enabled", false)
    val showMediaControls: Boolean get() = ::panelPreferences.isInitialized &&
        panelPreferences.getBoolean(SHOW_MEDIA_CONTROLS_KEY, false)

    fun setShowMediaControls(enabled: Boolean) {
        check(::panelPreferences.isInitialized)
        panelPreferences.edit().putBoolean(SHOW_MEDIA_CONTROLS_KEY, enabled).apply()
        worker.execute { configureMediaControls() }
    }

    fun setAppDspEnabled(packageName: String, enabled: Boolean) {
        check(::panelPreferences.isInitialized)
        val application = applications.firstOrNull { identityKey(it) == packageName } ?: return
        dspControlRowRetention.retain(packageName, SystemClock.elapsedRealtime())
        val userId = SessionDspControlPreferences.userIdForUid(application.uid)
        val currentUserId = SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())
        panelPreferences.edit().putBoolean(
            SessionDspControlPreferences.preferenceKey(application.packageName, userId, currentUserId), enabled
        ).apply()
        runCatching {
            (context.applicationContext as MainApplication).rootSessionDatabase
                .setPackageDspEnabled(application.packageName, enabled, application.uid)
        }
        context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
        worker.execute { publish(force = true) }
        worker.schedule({ publish() }, DspControlRowRetention.DURATION_MILLIS + 50L, TimeUnit.MILLISECONDS)
    }

    /** Master opt-in for work-profile Session DSP; Global mode cannot apply a per-user gate. */
    fun setProcessWorkProfileAudio(enabled: Boolean) {
        check(::panelPreferences.isInitialized)
        panelPreferences.edit().putBoolean("process_work_profile_audio", enabled).apply()
        runCatching {
            val app = context.applicationContext as MainApplication
            if (!app.isGlobalMode && !app.isFusionMode) app.rootSessionDatabase.syncWithPreferences()
        }
        context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
        worker.execute { publish(force = true) }
    }

    fun toggleMediaPlayback(packageName: String) {
        worker.execute {
            if (!showMediaControls) return@execute
            val controller = mediaControllers[packageName]?.maxByOrNull { candidate ->
                val state = candidate.playbackState
                if (MediaPlaybackControlPolicy.controls(state?.state, state?.actions).playing) 1 else 0
            } ?: return@execute
            val state = controller.playbackState
            val controls = MediaPlaybackControlPolicy.controls(state?.state, state?.actions)
            runCatching {
                if (controls.playing && controls.canPause) {
                    val requestedAt = SystemClock.elapsedRealtime()
                    explicitMediaPauseRequests.request(controller.sessionToken, requestedAt)
                    mediaRetention.retainAfterPauseButton(packageName, requestedAt)
                    publish(force = true)
                    runCatching { controller.transportControls.pause() }
                        .onFailure {
                            explicitMediaPauseRequests.remove(controller.sessionToken)
                            mediaRetention.remove(packageName)
                            publish(force = true)
                            throw it
                        }
                } else if (!controls.playing && controls.canPlay) {
                    explicitMediaPauseRequests.remove(controller.sessionToken)
                    controller.transportControls.play()
                }
            }.onFailure { Timber.w(it, "Media transport action failed") }
        }
    }

    // Root is the only exposed backend in LightningDSP. Keep the Shizuku binding,
    // permission lifecycle and stored choice intact for a future opt-in surface.
    // Ignore an older saved Shizuku choice so hiding the chooser cannot strand users.
    val accessMode: VolumeAccessMode get() = VolumeAccessMode.ROOT

    fun setAccessMode(mode: VolumeAccessMode) {
        preferences.edit().putString("access_mode", mode.name).apply()
        worker.execute {
            cancelReconnect(resetBudget = true)
            val owner = serviceOwner
            closeProcess()
            restartPending = isEnabled && owner != null
            if (process == null && restartPending) { restartPending = false; attach(owner!!, requireCurrentOwner = true) }
            publish()
        }
    }

    /** User-initiated only. The returned cancellation removes listeners without retaining a UI. */
    fun requestShizukuPermission(onFinished: (() -> Unit)? = null): () -> Unit {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var resultListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener
        lateinit var deadListener: rikka.shizuku.Shizuku.OnBinderDeadListener
        fun complete() {
            if (!completed.compareAndSet(false, true)) return
            rikka.shizuku.Shizuku.removeRequestPermissionResultListener(resultListener)
            rikka.shizuku.Shizuku.removeBinderDeadListener(deadListener)
            onFinished?.invoke()
        }
        resultListener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == 7392) handler.post { complete() }
        }
        deadListener = rikka.shizuku.Shizuku.OnBinderDeadListener { handler.post { complete() } }
        handler.post {
            if (!completed.get()) {
                runCatching {
                    check(rikka.shizuku.Shizuku.pingBinder()) { "Shizuku is not running" }
                    if (rikka.shizuku.Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        complete()
                    } else {
                        rikka.shizuku.Shizuku.addRequestPermissionResultListener(resultListener)
                        rikka.shizuku.Shizuku.addBinderDeadListener(deadListener)
                        rikka.shizuku.Shizuku.requestPermission(7392)
                    }
                }.onFailure { failure ->
                    complete()
                    worker.execute { error = failure.message; publish() }
                }
            }
        }
        return {
            if (android.os.Looper.myLooper() == handler.looper) complete()
            else handler.post { complete() }
        }
    }

    val perAppEnabled: Boolean get() = ::preferences.isInitialized && preferences.getBoolean("per_app_enabled", true)

    fun setPerAppEnabled(enabled: Boolean) {
        check(::preferences.isInitialized)
        preferences.edit().putBoolean("per_app_enabled", enabled).apply()
        worker.execute { sendSettings(); publish() }
    }

    val startupOnBoot: Boolean get() = ::preferences.isInitialized &&
        preferences.getBoolean("startup_on_boot", VolumeManagerStartupPolicy.DEFAULT_STARTUP_ON_BOOT)

    fun setStartupOnBoot(enabled: Boolean) {
        check(::preferences.isInitialized)
        preferences.edit().putBoolean("startup_on_boot", enabled).apply()
    }

    @Synchronized
    fun initialize(context: Context) {
        if (::preferences.isInitialized) return
        this.context = context.applicationContext
        preferences = this.context.getSharedPreferences("lightningdsp_volume_manager", Context.MODE_PRIVATE)
        panelPreferences = this.context.getSharedPreferences("lightningdsp_volume_panel", Context.MODE_PRIVATE)
        panelPreferences.registerOnSharedPreferenceChangeListener(panelPreferenceListener)
        VolumePanelSurfaceClient.prepare(this.context)
        mediaSessionManager = this.context.getSystemService(MediaSessionManager::class.java)
        writeProfileSettings(VolumeProfiles.initialize(preferences.all))
        cleanupUncertain = preferences.getBoolean("cleanup_uncertain", false)
        ContextCompat.registerReceiver(this.context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                worker.execute { publish(force = true) }
            }
        }, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_NOT_EXPORTED)
        runCatching {
            this.context.getSystemService(AppOpsManager::class.java).startWatchingMode(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, this.context.packageName
            ) { _, packageName ->
                if (packageName == this.context.packageName) worker.execute { sendSettings() }
            }
        } // The heartbeat also rechecks permission if firmware denies app-op observation.
        ContextCompat.registerReceiver(this.context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { refresh() }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this.context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { refresh() }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_MANAGED_PROFILE_ADDED)
            addAction(Intent.ACTION_MANAGED_PROFILE_REMOVED)
            addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        worker.execute { configureMediaControls() }
        rikka.shizuku.Shizuku.addRequestPermissionResultListener { code, _ ->
            worker.execute {
                if (code == 7392 && accessMode == VolumeAccessMode.SHIZUKU && isEnabled)
                    serviceOwner?.let { attach(it, requireCurrentOwner = true) }
            }
        }
        refresh()
    }

    /** Call from app startup or an authorized boot receiver, not from a static initializer. */
    fun resume() {
        check(::preferences.isInitialized)
        worker.execute { configureMediaControls() }
        if (isEnabled) startService()
    }

    fun setEnabled(enabled: Boolean) {
        check(::preferences.isInitialized)
        preferences.edit().putBoolean("enabled", enabled).apply()
        if (!enabled) worker.execute { overlayReady = false; overlayError = null }
        if (enabled) {
            startService()
            worker.execute { if (isEnabled) SystemUiVolumePanelOption.scheduleDefaultIfReady(context) }
        } else {
            detach()
            context.stopService(Intent(context, LightningDspVolumeService::class.java))
        }
        refresh()
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(context, Intent(context, LightningDspVolumeService::class.java))
        } catch (exception: Exception) {
            worker.execute {
                error = context.getString(R.string.ldsp_vm_start_failed, exception.javaClass.simpleName)
                publish()
            }
        }
    }

    fun refresh() {
        worker.execute {
            applications = installedApplications()
            uidCounts = applications.groupingBy { it.uid }.eachCount()
            labels = applications.associate { application ->
                identityKey(application) to runCatching { application.loadLabel(context.packageManager).toString() }
                    .getOrDefault(application.packageName)
            }
            publish()
            sendSettings()
        }
    }

    /** Uses only profiles exposed by LauncherApps, so device policy remains authoritative. */
    private fun installedApplications(): List<ApplicationInfo> {
        @Suppress("DEPRECATION")
        val personal = context.packageManager.getInstalledApplications(0)
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return personal
        val currentUserId = SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())
        val work = launcherApps.profiles.asSequence()
            .flatMap { profile ->
                runCatching { launcherApps.getActivityList(null, profile).asSequence().map { it.applicationInfo } }
                    .getOrElse { emptySequence() }
            }.filter { SessionDspControlPreferences.userIdForUid(it.uid) != currentUserId }
        return (personal.asSequence() + work).distinctBy { it.uid to it.packageName }.toList()
    }

    private fun identityKey(application: ApplicationInfo): String =
        SessionDspControlPreferences.identityKey(
            application.packageName,
            SessionDspControlPreferences.userIdForUid(application.uid),
            SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())
        )

    /** Backup reads follow pending per-app writes on the same worker. No runtime ownership is exported. */
    fun snapshotSettings(): java.util.concurrent.Future<Map<String, *>> {
        check(::preferences.isInitialized)
        return worker.submit(java.util.concurrent.Callable { preferences.all })
    }

    /** Apply validated portable preferences without replacing the local process-cleanup ledger. */
    fun restoreSettings(writePreferences: () -> Unit): java.util.concurrent.Future<*> {
        check(::preferences.isInitialized)
        return worker.submit {
            try {
                writePreferences()
                writeProfileSettings(VolumeProfiles.initialize(preferences.all))
            } finally {
                // A disk failure can still update SharedPreferences in memory. Reconcile the
                // effective state even when a partial restore is reported as failed.
                LightningVolumeOverlay.hide()
                // Reuse the normal opt-in/start/stop path; never bypass guarded cleanup.
                // setEnabled also refreshes package-to-UID mapping and live playback rules.
                setEnabled(isEnabled)
                runCatching {
                    val app = context.applicationContext as MainApplication
                    if (!app.isGlobalMode && !app.isFusionMode) app.rootSessionDatabase.syncWithPreferences()
                }
            }
        }
    }

    fun createProfile(name: String): java.util.concurrent.Future<String> {
        check(::preferences.isInitialized)
        return worker.submit(java.util.concurrent.Callable {
            val (id, values) = VolumeProfiles.create(preferences.all, name)
            writeProfileSettings(values)
            sendSettings(); publish()
            id
        })
    }

    fun selectProfile(id: String): java.util.concurrent.Future<*> {
        check(::preferences.isInitialized)
        return worker.submit {
            writeProfileSettings(VolumeProfiles.select(preferences.all, id))
            sendSettings(); publish()
        }
    }

    fun renameProfile(id: String, name: String): java.util.concurrent.Future<*> {
        check(::preferences.isInitialized)
        return worker.submit {
            writeProfileSettings(VolumeProfiles.rename(preferences.all, id, name))
            publish()
        }
    }

    private fun writeProfileSettings(values: Map<String, Any>) {
        val edit = preferences.edit()
        preferences.all.keys.filter { VolumeProfiles.isSetting(it) || VolumeProfiles.isRule(it) }
            .forEach(edit::remove)
        values.forEach { (key, value) -> when (value) {
            is String -> edit.putString(key, value)
            is Float -> edit.putFloat(key, value)
            is Boolean -> edit.putBoolean(key, value)
        } }
        edit.apply()
    }

    fun setAppVolume(packageName: String, volume: Float) {
        update(packageName, "volume", PlaybackVolumePolicy.volume(volume))
    }

    fun setAppMuted(packageName: String, muted: Boolean) = update(packageName, "muted", muted)

    fun setAppPan(packageName: String, pan: Float) {
        update(packageName, "pan", PlaybackVolumePolicy.pan(pan))
    }

    /** Optional accessibility metadata supplements privileged task discovery. */
    fun setForegroundPackage(packageName: String?) {
        worker.execute {
            if (foregroundPackage == packageName) return@execute
            foregroundPackage = packageName
            sendSettings()
        }
    }

    fun setAppVolumeButtonsIgnored(packageName: String, ignored: Boolean) = update(packageName, "ignore_buttons", ignored)

    /** Changes the actual media stream, never an additional player gain stage. */
    fun setMasterVolume(volume: Float) {
        val normalized = PlaybackVolumePolicy.volume(volume)
        if (::context.isInitialized) {
            val audio = context.getSystemService(AudioManager::class.java)
            setSystemStreamVolume(AudioManager.STREAM_MUSIC,
                (normalized * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).toInt())
        }
    }

    /** Uses the already-authorized helper first, with the regular platform call as fallback. */
    fun setSystemStreamVolume(stream: Int, index: Int): Boolean {
        if (!::context.isInitialized) return false
        if (!SystemVolumeOperation.isSupportedStream(stream)) return false
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio.isVolumeFixed) return false
        val bounds = runCatching {
            val minimum = if (android.os.Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
            minimum to audio.getStreamMaxVolume(stream)
        }.getOrNull() ?: return false
        val operation = runCatching {
            SystemVolumeOperation.set(nextOperationId(), stream, index, bounds.first, bounds.second)
        }.getOrNull() ?: return false
        val activeSession = commandSession
        if (activeSession?.sideEffectsAuthorized == true) return activeSession.offerVolumeOperation(operation)
        return try {
            audio.setStreamVolume(stream, index, 0)
            systemVolumeError = null
            worker.execute { publish() }
            true
        } catch (exception: Exception) {
            systemVolumeError = context.getString(R.string.ldsp_vm_system_volume_change_failed, exception.javaClass.simpleName)
            worker.execute { publish() }
            false
        }
    }

    /** Returns false rather than consuming a hardware volume key when no route accepts it. */
    fun adjustSystemVolume(direction: Int): Boolean {
        if (!::context.isInitialized) return false
        if (context.getSystemService(AudioManager::class.java).isVolumeFixed) return false
        val operation = runCatching {
            SystemVolumeOperation.adjust(nextOperationId(), direction)
        }.getOrNull() ?: return false
        val activeSession = commandSession
        if (activeSession?.sideEffectsAuthorized == true) return activeSession.offerVolumeOperation(operation)
        return try {
            context.getSystemService(AudioManager::class.java)
                .adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, 0)
            systemVolumeError = null
            worker.execute { publish() }
            true
        } catch (exception: Exception) {
            systemVolumeError = context.getString(R.string.ldsp_vm_system_volume_adjust_failed, exception.javaClass.simpleName)
            worker.execute { publish() }
            false
        }
    }

    /** Modes controls use the owned privileged pipe without granting persistent app access. */
    fun setSystemRingerMode(mode: Int): Boolean {
        if (!::context.isInitialized) return false
        val operation = runCatching { SystemVolumeOperation.ringer(nextOperationId(), mode) }.getOrNull() ?: return false
        return submitSystemModeOperation(operation) {
            context.getSystemService(AudioManager::class.java).ringerMode = mode
        }
    }

    fun setSystemInterruptionFilter(filter: Int): Boolean {
        if (!::context.isInitialized) return false
        val operation = runCatching { SystemVolumeOperation.interruptionFilter(nextOperationId(), filter) }.getOrNull() ?: return false
        return submitSystemModeOperation(operation) {
            val notifications = context.getSystemService(android.app.NotificationManager::class.java)
            check(notifications.isNotificationPolicyAccessGranted) { "Privileged volume manager or Modes access is required" }
            notifications.setInterruptionFilter(filter)
        }
    }

    /** True means queued on the privileged route, not proof that Android applied it. */
    private fun submitSystemModeOperation(operation: SystemVolumeOperation, fallback: () -> Unit): Boolean {
        val activeSession = commandSession
        if (activeSession?.sideEffectsAuthorized == true) {
            val queued = activeSession.offerVolumeOperation(operation)
            if (!queued) {
                systemVolumeError = context.getString(R.string.ldsp_vm_mode_queue_failed)
                worker.execute { publish() }
            }
            return queued
        }
        return try {
            fallback()
            systemVolumeError = null
            worker.execute { publish() }
            true
        } catch (exception: Exception) {
            systemVolumeError = context.getString(R.string.ldsp_vm_mode_change_failed, exception.message ?: exception.javaClass.simpleName)
            worker.execute { publish() }
            false
        }
    }

    private fun nextOperationId(): Long = operationSequence.incrementAndGet().coerceAtLeast(1L)

    private fun handleVolumeOperationResult(response: JSONObject) {
        val operationId = response.optLong("volume_operation_result", -1L)
        if (operationId <= 0L) return
        systemVolumeOperationId = operationId
        systemVolumeError = if (response.optBoolean("ok")) null else
            response.optString("volume_operation_error").ifEmpty { context.getString(R.string.ldsp_vm_system_volume_rejected) }
        publish()
    }

    private fun update(packageName: String, name: String, value: Any) {
        worker.execute {
            val application = applications.find { identityKey(it) == packageName } ?: return@execute
            // Android player ownership is UID-scoped. Do not guess between shared-UID apps.
            if (name in setOf("volume", "muted", "pan") && uidCounts[application.uid] != 1) {
                error = context.getString(R.string.ldsp_vm_shared_uid)
                publish()
                return@execute
            }
            val edit = preferences.edit()
            when (value) {
                is Float -> edit.putFloat("$name:$packageName", value)
                is Boolean -> edit.putBoolean("$name:$packageName", value)
            }
            if (name in setOf("volume", "muted", "pan")) {
                val selected = preferences.getString(VolumeProfiles.SELECTED, VolumeProfiles.DEFAULT_ID)!!
                val key = VolumeProfiles.profileKey(selected, "$name:$packageName")
                when (value) {
                    is Float -> edit.putFloat(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                }
            }
            edit.apply()
            sendSettings()
            publish()
        }
    }

    internal fun attach(owner: Any, requireCurrentOwner: Boolean = false) {
        worker.execute {
            if (requireCurrentOwner && serviceOwner !== owner) return@execute
            if (!requireCurrentOwner) cancelReconnect(resetBudget = true)
            serviceOwner = owner
            if (!isEnabled) return@execute
            if (cleanupUncertain && !recoverCleanup()) {
                error = context.getString(R.string.ldsp_vm_waiting_for_route_cleanup)
                scheduleCleanupRecovery()
                publish()
                return@execute
            }
            if (process != null) { restartPending = session?.phase == VolumePipeSession.Phase.STOPPING; return@execute }
            error = null
            val epoch = ++generation
            try {
                val apk = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
                val nonce = newCleanupNonce()
                val receipt = prepareCleanupReceipt(nonce)
                val command = "CLASSPATH=$apk exec /system/bin/app_process /system/bin lightning.dsp.volumemanager.backend.LightningDspVolumeRoot $nonce"
                val child = if (accessMode == VolumeAccessMode.ROOT)
                    ProcessBuilder("su", "-c", command).redirectError(receipt).start()
                else {
                    check(rikka.shizuku.Shizuku.pingBinder()) { "Shizuku is not running" }
                    check(rikka.shizuku.Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) { "Authorize Shizuku to use per-app volume control" }
                    VolumeShizukuProcess(context, receipt, nonce)
                }
                process = child
                val responsesDrained = java.util.concurrent.CountDownLatch(1)
                session = VolumePipeSession(child, onExited = {
                    responsesDrained.await(1, TimeUnit.SECONDS)
                    worker.execute {
                        if (process === child) {
                            cleanupUncertain = session?.cleanupUncertain == true
                            if (!cleanupUncertain) {
                                // An acknowledged cleanup (or never-authorized child) is safe.
                                cleanupUncertain = !cleanupLedger.confirmLiveCleanup()
                            } else recoverCleanup()
                            if (cleanupUncertain) {
                                error = context.getString(R.string.ldsp_vm_waiting_for_route_cleanup)
                                scheduleCleanupRecovery()
                            } else runCatching { receipt.delete() }
                            generation++
                            process = null; session = null; commandSession = null
                            connected = false; activeUids = emptySet()
                            connectionRecovery.disconnected()
                            heartbeatWatch?.cancel(false); heartbeatWatch = null
                            publish()
                            if (restartPending && isEnabled && !cleanupUncertain) {
                                restartPending = false
                                serviceOwner?.let { attach(it, requireCurrentOwner = true) }
                            } else scheduleReconnect()
                        }
                    }
                }, onWriteFailure = { failure -> worker.execute {
                    if (process === child) {
                        error = context.getString(R.string.ldsp_vm_playback_connection_failed, failure.javaClass.simpleName)
                        closeProcess(); publish()
                    }
                } })
                // Drain stderr, but never forward privileged framework logs into app state.
                Thread({ child.errorStream.use { stream -> val buffer = ByteArray(4096); while (stream.read(buffer) != -1) { /* discard */ } } }, "LightningDSP-volume-errors")
                    .apply { isDaemon = true; start() }
                Thread({
                    try {
                        child.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                val response = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                                if (response.optBoolean("stopped")) {
                                    // Teardown replies remain valid after command generation is invalidated.
                                    if (process === child) session?.confirmCleanup(response.optBoolean("cleanup_confirmed"))
                                    return@forEach
                                }
                                worker.execute {
                                    if (epoch != generation || process !== child) return@execute
                                    lastResponseAt = SystemClock.uptimeMillis()
                                    if (connected) connectionRecovery.healthyResponse(lastResponseAt)
                                    if (response.optBoolean("engine_ready")) {
                                        if (!isEnabled || serviceOwner == null) return@execute
                                        // Record possible side effects durably before permitting any.
                                        // A dead app cannot run its exit callback to write this later.
                                        if (!cleanupLedger.authorize(nonce)) {
                                            error = context.getString(R.string.ldsp_vm_route_save_failed)
                                            closeProcess(); publish(); return@execute
                                        }
                                        session?.authorizeSideEffects()
                                        commandSession = session
                                        sendSettings()
                                        return@execute
                                    }
                                    if (response.optBoolean("heartbeat")) {
                                        // Recheck overlay permission even on firmware without app-op callbacks.
                                        sendSettings()
                                        return@execute
                                    }
                                    if (response.optBoolean("show_panel")) {
                                        if (isEnabled) {
                                            // The hook preference alone is not proof that the SystemUI
                                            // surface is alive. Fall back to the root-powered overlay
                                            // until SystemUI has a fresh readiness receipt.
                                            if (Settings.canDrawOverlays(context)) LightningVolumeOverlay.show(context)
                                        }
                                        return@execute
                                    }
                                    if (response.has("volume_operation_result")) {
                                        handleVolumeOperationResult(response)
                                        return@execute
                                    }
                                    val players = response.optJSONArray("players")
                                    val wasConnected = connected
                                    connected = players != null
                                    if (connected && !wasConnected)
                                        SystemUiVolumePanelOption.scheduleDefaultIfReady(context)
                                    if (connected) connectionRecovery.healthyResponse(lastResponseAt)
                                    else connectionRecovery.disconnected()
                                    error = if (response.isNull("error")) null else response.optString("error").ifEmpty { null }
                                    if (players != null) {
                                        val observed = (0 until players.length()).map { players.getJSONObject(it).getInt("uid") }.toSet()
                                        seenUids = seenUids + observed
                                        val edit = preferences.edit()
                                        applications.filter { it.uid in observed }.forEach { edit.putBoolean("had_player:${it.packageName}", true) }
                                        edit.apply()
                                    }
                                    activeUids = if (players == null) emptySet() else (0 until players.length())
                                        .map { players.getJSONObject(it) }.filter { it.optBoolean("active") }
                                        .map { it.getInt("uid") }.toSet()
                                    if (players != null) {
                                        recentPackages = recentPlayback.update(
                                            applications.filter { it.uid in activeUids }.map { it.packageName },
                                            applications.map { it.packageName }.toSet())
                                    }
                                    publish()
                                }
                            }
                        }
                    } finally {
                        responsesDrained.countDown()
                        worker.execute {
                            if (epoch == generation && process === child) {
                                closeProcess()
                                connected = false
                                activeUids = emptySet()
                                error = error ?: "Privileged playback process disconnected"
                                publish()
                            }
                        }
                    }
                }, "LightningDSP-volume-playback").apply { isDaemon = true; start() }
                sendSettings()
                lastResponseAt = SystemClock.uptimeMillis()
                heartbeatWatch = worker.scheduleWithFixedDelay({
                    // Renewal must not depend on root snapshot/heartbeat suppression.
                    if (epoch == generation && process != null) sendSettings()
                    val timeout = if (connected) 15_000 else 30_000
                    if (epoch == generation && process != null && SystemClock.uptimeMillis() - lastResponseAt >= timeout) {
                        closeProcess()
                        error = error ?: "Privileged playback access timed out"
                        publish()
                    }
                }, 5, 5, TimeUnit.SECONDS)
            } catch (exception: Exception) {
                Timber.w(exception, "Volume Manager privileged playback attach failed")
                if (exception is VolumeShizukuStartException && exception.cleanupUncertain) {
                    cleanupUncertain = true
                    preferences.edit().putBoolean("cleanup_uncertain", true).apply()
                }
                closeProcess()
                error = if (accessMode == VolumeAccessMode.ROOT && exception is java.io.IOException &&
                    exception.message?.contains("Cannot run program \"su\"") == true) {
                    "Root shell is unavailable to LightningDSP. Check app authorization and root visibility in KernelSU/Magisk, then reopen Volume Manager."
                } else {
                    "Cannot obtain ${accessMode.name.lowercase()} playback access: ${exception.message ?: exception.javaClass.simpleName}"
                }
                publish()
                if (process == null) {
                    if (cleanupUncertain) scheduleCleanupRecovery() else scheduleReconnect()
                }
            }
        }
    }

    internal fun detach(owner: Any? = null) {
        worker.execute {
            if (owner != null && serviceOwner !== owner) { return@execute }
            serviceOwner = null
            restartPending = false
            cancelReconnect(resetBudget = true)
            cleanupRecoveryWatch?.cancel(false)
            cleanupRecoveryWatch = null
            closeProcess()
            error = null
            publish()
        }
    }

    private fun newCleanupNonce(): String = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun cleanupReceiptFile(nonce: String): java.io.File {
        require(VolumeCleanupReceipt.validNonce(nonce))
        return java.io.File(java.io.File(context.noBackupFilesDir, "volume-cleanup"), "$nonce.receipt")
    }

    private fun prepareCleanupReceipt(nonce: String): java.io.File {
        val file = cleanupReceiptFile(nonce)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        android.system.Os.chmod(file.parentFile!!.absolutePath, 448) // 0700
        check(file.createNewFile())
        android.system.Os.chmod(file.absolutePath, 384) // 0600, opened by app before privileges
        return file
    }

    private fun readCleanupReceipt(nonce: String): String? = runCatching {
        val file = cleanupReceiptFile(nonce)
        if (!file.isFile) return@runCatching null
        java.io.RandomAccessFile(file, "r").use { input ->
            // A journal must be read from its header; a bounded tail is not complete evidence.
            if (input.length() > VolumeRecoveryJournal.LIMIT) return@runCatching null
            val bytes = ByteArray(input.length().toInt())
            input.readFully(bytes)
            bytes.toString(Charsets.UTF_8)
        }
    }.getOrNull()

    private fun verifyPreviousPlaybackOwner(nonce: String, journal: String): Boolean = runCatching {
        if (accessMode != VolumeAccessMode.ROOT || !VolumeCleanupReceipt.validNonce(nonce)) return@runCatching false
        // A blocked su/teardown must not accumulate inspectors or authorization prompts.
        if (cleanupInspector?.isAlive == true) return@runCatching false
        cleanupInspector = null
        val apk = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        // The timeout is restricted to this read-only verifier, never an Android service.
        val command = "CLASSPATH=$apk /system/bin/timeout 5 /system/bin/app_process /system/bin lightning.dsp.volumemanager.backend.LightningDspVolumeRoot --verify-cleanup $nonce"
        val inspector = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        cleanupInspector = inspector
        VolumeCleanupInspector.inspect(inspector, journal, VolumeRecoveryJournal.proof(nonce))
    }.getOrDefault(false)

    private fun recoverCleanup(): Boolean {
        if (!cleanupUncertain) return true
        if (!cleanupLedger.recover()) return false
        cleanupUncertain = false
        error = null
        cleanupRecoveryWatch?.cancel(false)
        cleanupRecoveryWatch = null
        return true
    }

    private fun scheduleCleanupRecovery() {
        if (cleanupRecoveryWatch != null || !isEnabled || serviceOwner == null) return
        cleanupRecoveryWatch = worker.scheduleWithFixedDelay({
            if (!isEnabled || serviceOwner == null) {
                cleanupRecoveryWatch?.cancel(false); cleanupRecoveryWatch = null
            } else if (process == null && recoverCleanup()) {
                publish()
                scheduleReconnect()
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    private fun cancelReconnect(resetBudget: Boolean) {
        reconnectWatch?.cancel(false)
        reconnectWatch = null
        if (resetBudget) connectionRecovery.reset()
    }

    private fun scheduleReconnect() {
        if (reconnectWatch != null || process != null) return
        val owner = serviceOwner
        val delay = connectionRecovery.nextDelayMillis(isEnabled, owner != null, !cleanupUncertain) ?: return
        Timber.i("Volume Manager playback connection retry scheduled in %d ms", delay)
        reconnectWatch = worker.schedule({
            reconnectWatch = null
            if (isEnabled && serviceOwner === owner && process == null && !cleanupUncertain)
                owner?.let { attach(it, requireCurrentOwner = true) }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun closeProcess() {
        generation++
        connectionRecovery.disconnected()
        heartbeatWatch?.cancel(false)
        heartbeatWatch = null
        commandSession = null
        session?.stop()
        connected = false
        activeUids = emptySet()
    }

    private fun sendSettings() {
        val output = session ?: return
        val ignored = org.json.JSONArray()
        val currentUserId = SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())
        applications.filter {
            SessionDspControlPreferences.userIdForUid(it.uid) == currentUserId &&
                preferences.getBoolean("ignore_buttons:${identityKey(it)}", false)
        }.forEach { ignored.put(it.packageName) }
        val systemUiPanelOptedIn = SystemUiVolumePanelOption.requested(context)
        val surfaceReadyUntil = VolumePanelSurfaceClient.readyUntil(context)
        val rootPanelFallbackReady = isEnabled && Settings.canDrawOverlays(context)
        val rules = JSONObject().put("activate", output.sideEffectsAuthorized)
            .put("foreground_known", foregroundPackage != null)
            .put("ignored_packages", ignored)
            .put("panel_enabled", isEnabled && (systemUiPanelOptedIn || Settings.canDrawOverlays(context)))
            .put("systemui_panel_opted_in", systemUiPanelOptedIn)
            .put("panel_overlay_ready", isEnabled && (
                (systemUiPanelOptedIn && surfaceReadyUntil > SystemClock.uptimeMillis()) ||
                    rootPanelFallbackReady
                ))
            .put("panel_root_fallback_ready", rootPanelFallbackReady)
            .put("panel_surface_ready_until", surfaceReadyUntil)
            .put("panel_bypass", foregroundPackage?.let { preferences.getBoolean("ignore_buttons:$it", false) } ?: false)
        applications.filter { application -> isEnabled && perAppEnabled && PlaybackVolumePolicy.canControl(uidCounts[application.uid] ?: 0) }.forEach { application ->
            val name = identityKey(application)
            val muted = preferences.getBoolean("muted:$name", false)
            val volume = preferences.getFloat("volume:$name", 1f).coerceIn(0f, 1f)
            val pan = preferences.getFloat("pan:$name", 0f).coerceIn(-1f, 1f)
            if (muted || volume != 1f || pan != 0f) {
                rules.put(application.uid.toString(), JSONObject()
                    .put("package", application.packageName).put("volume", PlaybackVolumePolicy.multiplier(perAppEnabled, muted, volume)).put("pan", pan))
            }
        }
        output.offer(rules.toString())
    }

    private fun publish(force: Boolean = false) {
        val media = mediaStatusByPackage()
        val now = SystemClock.elapsedRealtime()
        val apps = applications.map { application ->
            val name = identityKey(application)
            val workProfile = SessionDspControlPreferences.userIdForUid(application.uid) !=
                SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())
            val mediaStatus = media[name]
            AppVolume(application.packageName, labels[name] ?: application.packageName,
                application.uid, application.uid in activeUids,
                preferences.getFloat("volume:$name", 1f), preferences.getBoolean("muted:$name", false),
                preferences.getFloat("pan:$name", 0f), application.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                preferences.getBoolean("ignore_buttons:$name", false), uidCounts[application.uid] == 1,
                preferences.getBoolean("had_player:$name", false) || application.uid in seenUids,
                mediaStatus?.visible == true, mediaStatus?.playing == true,
                mediaRetention.contains(application.packageName, now),
                panelPreferences.getBoolean(
                    SessionDspControlPreferences.preferenceKey(application.packageName,
                        SessionDspControlPreferences.userIdForUid(application.uid), SessionDspControlPreferences.userIdForUid(android.os.Process.myUid())),
                    SessionDspControlPreferences.defaultEnabled()),
                identityKey = name,
                workProfile = workProfile,
                workProfileDspAllowed = !workProfile || panelPreferences.getBoolean("process_work_profile_audio", true),
                dspToggleRetained = dspControlRowRetention.contains(name, now))
        }.sortedWith(compareByDescending<AppVolume> { it.active }.thenBy { it.label.lowercase() })
        val audio = context.getSystemService(AudioManager::class.java)
        val mediaVolume = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }.getOrDefault(1f)
        val next = VolumeManagerState(isEnabled, connected, error ?: overlayError, apps, mediaVolume,
            perAppEnabled, overlayReady, systemVolumeError, systemVolumeOperationId,
            VolumeProfiles.list(preferences.all), preferences.getString(VolumeProfiles.SELECTED, VolumeProfiles.DEFAULT_ID)!!,
            (recentPackages + mediaRetention.retained(now)).distinct())
        if (force || next != lastPublished) {
            lastPublished = next
            mutableState.postValue(next)
        }
    }

    private var mediaAccessGrantAttempted = false

    private fun configureMediaControls() {
        if (!::panelPreferences.isInitialized) return
        NotificationListenerComponentLifecycle.sync(context)
        var hasNotificationAccess = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        // The default-enabled controls need the same narrowly scoped grant as the settings switch.
        // Run off the UI thread, at most once per process; never grant when controls are disabled.
        if (showMediaControls && !hasNotificationAccess && !mediaAccessGrantAttempted) {
            mediaAccessGrantAttempted = true
            hasNotificationAccess = runCatching {
                NotificationListenerAccessGrant.grant(android.os.Process.myUid() / 100000,
                    { NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) },
                    { lightning.dsp.flavor.RootShellImpl.hasRootShell() },
                    { lightning.dsp.flavor.RootShellImpl.cmd(it) })
            }.getOrElse { Timber.w(it, "Could not grant notification access for media controls"); false }
        }
        if (!showMediaControls || !hasNotificationAccess || mediaSessionManager == null) {
            if (mediaSessionListenerRegistered) {
                runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(mediaSessionListener) }
                mediaSessionListenerRegistered = false
            }
            mediaControllers.values.flatten().forEach { runCatching { it.unregisterCallback(mediaControllerCallback) } }
            mediaControllers.clear()
            currentMediaTokens = emptySet()
            mediaRetention.clear()
            explicitMediaPauseRequests.clear()
            mediaExpiryWatch?.cancel(false)
            mediaExpiryWatch = null
            publish(force = true)
            return
        }
        if (!mediaSessionListenerRegistered) {
            runCatching {
                mediaSessionManager?.addOnActiveSessionsChangedListener(
                    mediaSessionListener, ComponentName(context, NotificationListenerService::class.java), mediaCallbackHandler
                )
                mediaSessionListenerRegistered = mediaSessionManager != null
            }.onFailure { Timber.w(it, "Cannot observe media sessions; play/pause controls remain unavailable") }
        }
        refreshMediaSessions()
        if (mediaExpiryWatch == null) {
            mediaExpiryWatch = worker.scheduleWithFixedDelay({
                if (showMediaControls) {
                    pruneExpiredMediaControllers()
                    publish()
                } else configureMediaControls()
            }, 1, 1, TimeUnit.SECONDS)
        }
    }

    private fun refreshMediaSessions() {
        if (!showMediaControls) return
        val controllers = runCatching {
            mediaSessionManager?.getActiveSessions(ComponentName(context, NotificationListenerService::class.java)).orEmpty()
        }.getOrElse {
            Timber.w(it, "Cannot query media sessions; play/pause controls remain unavailable")
            emptyList()
        }
        updateMediaControllers(controllers)
    }

    private fun updateMediaControllers(controllers: List<MediaController>) {
        if (!showMediaControls) return
        // Fusion publishes an internal transport session under the app package. It is a bridge
        // for headset buttons, not a media player row in the app volume manager.
        val visibleControllers = controllers.filterNot { it.packageName == context.packageName }
        val incoming = visibleControllers.groupBy { it.packageName }
        currentMediaTokens = visibleControllers.map { it.sessionToken }.toSet()
        val now = SystemClock.elapsedRealtime()
        val packages = (mediaControllers.keys + incoming.keys).toSet()
        packages.forEach { packageName ->
            val next = incoming[packageName].orEmpty().toMutableList()
            val old = mediaControllers[packageName].orEmpty()
            next.forEach { controller ->
                if (old.none { it.sessionToken == controller.sessionToken })
                    controller.registerCallback(mediaControllerCallback, mediaCallbackHandler)
            }
            old.filter { existing -> next.none { it.sessionToken == existing.sessionToken } }.forEach { removed ->
                retainIfPausedByManager(packageName, removed, now)
                val retainedForManagerPause = mediaRetention.contains(packageName, now)
                if (!retainedForManagerPause || next.isNotEmpty()) {
                    runCatching { removed.unregisterCallback(mediaControllerCallback) }
                } else {
                    next.add(removed)
                }
            }
            if (next.isEmpty()) mediaControllers.remove(packageName) else mediaControllers[packageName] = next
        }
        refreshMediaState()
    }

    private fun refreshMediaState() {
        if (!showMediaControls) return
        val now = SystemClock.elapsedRealtime()
        explicitMediaPauseRequests.prune(now)
        mediaControllers.forEach { (packageName, controllers) ->
            controllers.forEach { controller -> retainIfPausedByManager(packageName, controller, now) }
        }
        clearRetentionAfterPlaybackResumes(now)
        publish(force = true)
    }

    private fun retainIfPausedByManager(packageName: String, controller: MediaController, now: Long): Boolean {
        if (controller.playbackState?.state != android.media.session.PlaybackState.STATE_PAUSED) return false
        val requestedAt = explicitMediaPauseRequests.consumeRequestTimeIfRecent(controller.sessionToken, now) ?: return false
        mediaRetention.retainAfterPauseButton(packageName, requestedAt)
        return true
    }

    private fun pruneExpiredMediaControllers() {
        val now = SystemClock.elapsedRealtime()
        explicitMediaPauseRequests.prune(now)
        clearRetentionAfterPlaybackResumes(now)
        mediaControllers.keys.toList().forEach { packageName ->
            if (mediaRetention.contains(packageName, now)) return@forEach
            val sessions = mediaControllers[packageName].orEmpty()
            val stale = sessions.filter { it.sessionToken !in currentMediaTokens }
            stale.forEach { runCatching { it.unregisterCallback(mediaControllerCallback) } }
            val retained = sessions - stale.toSet()
            if (retained.isEmpty()) mediaControllers.remove(packageName) else mediaControllers[packageName] = retained.toMutableList()
        }
    }

    private fun clearRetentionAfterPlaybackResumes(now: Long) {
        mediaControllers.forEach { (packageName, controllers) ->
            val pauseStillPending = controllers.any { controller ->
                explicitMediaPauseRequests.isRecent(controller.sessionToken, now)
            }
            val currentlyPlaying = controllers.any { controller ->
                MediaPlaybackControlPolicy.controls(controller.playbackState?.state, controller.playbackState?.actions).playing
            }
            if (currentlyPlaying && !pauseStillPending) mediaRetention.remove(packageName)
        }
    }

    private fun mediaStatusByPackage(): Map<String, MediaPlaybackControlPolicy.Controls> =
        if (!showMediaControls) emptyMap() else mediaControllers.mapNotNull { (packageName, controllers) ->
            controllers.map { controller ->
                MediaPlaybackControlPolicy.controls(controller.playbackState?.state, controller.playbackState?.actions)
            }.filter { it.visible && (it.playing || mediaRetention.contains(packageName, SystemClock.elapsedRealtime())) }
                .maxByOrNull { if (it.playing) 1 else 0 }
                ?.let { packageName to it }
        }.toMap()
}

/** Boot follows the enabled mixer by default, but never overrides an explicit opt-out. */
internal object VolumeManagerStartupPolicy {
    const val DEFAULT_STARTUP_ON_BOOT = true

    fun shouldResume(enabled: Boolean, startupOnBoot: Boolean = DEFAULT_STARTUP_ON_BOOT): Boolean =
        enabled && startupOnBoot
}

data class AppVolume(
    val packageName: String,
    val label: String,
    val uid: Int,
    val active: Boolean,
    val volume: Float,
    val muted: Boolean,
    val pan: Float,
    val systemApp: Boolean = false,
    val volumeButtonsIgnored: Boolean = false,
    val controllable: Boolean = true,
    val hadPlayer: Boolean = false,
    val mediaControlVisible: Boolean = false,
    val mediaPlaying: Boolean = false,
    val retainedPausedMedia: Boolean = false,
    val dspEnabled: Boolean = true,
    val identityKey: String = packageName,
    val workProfile: Boolean = false,
    val workProfileDspAllowed: Boolean = true,
    val dspToggleRetained: Boolean = false,
)

data class VolumeManagerState(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val error: String? = null,
    val apps: List<AppVolume> = emptyList(),
    val masterVolume: Float = 1f,
    val perAppEnabled: Boolean = true,
    val overlayReady: Boolean = false,
    val systemVolumeError: String? = null,
    val systemVolumeOperationId: Long = 0L,
    val profiles: List<VolumeProfile> = listOf(VolumeProfile(VolumeProfiles.DEFAULT_ID, "Profile 1")),
    val selectedProfileId: String = VolumeProfiles.DEFAULT_ID,
    val recentPackages: List<String> = emptyList()
)

internal const val SHOW_MEDIA_CONTROLS_KEY = "show_media_controls"
