package lightning.dsp.volumemanager.backend

import android.media.AudioManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Isolated UID-0 process. Its only input is our private pipe, never a published service. */
object LightningDspVolumeRoot {
    @JvmStatic
    fun main(args: Array<String>) {
        check(android.os.Process.myUid() == 0) { "Root is required" }
        val proc = VolumeRecoveryProc()
        if (args.size == 2 && args[0] == "--verify-cleanup") {
            val nonce = args[1]
            require(VolumeCleanupReceipt.validNonce(nonce))
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (bytes.size() <= VolumeRecoveryJournal.LIMIT) {
                val count = System.`in`.read(buffer)
                if (count < 0) break
                bytes.write(buffer, 0, count)
            }
            val evidence = if (bytes.size() <= VolumeRecoveryJournal.LIMIT)
                VolumeRecoveryJournal.parse(bytes.toString("UTF-8"), nonce) else null
            if (evidence != null && VolumeRecoveryJournal.verify(evidence, proc.boot(), proc::observe) {
                    android.net.LocalServerSocket("com.lightning.dsp.volume-manager.owner")
                }) System.out.println(VolumeRecoveryJournal.proof(nonce))
            return
        }
        val nonce = args.single()
        require(VolumeCleanupReceipt.validNonce(nonce))
        val receipt = java.io.FileOutputStream(java.io.FileDescriptor.err)
        val journal = VolumeRecoveryJournal.Writer(receipt) { receipt.fd.sync() }
        var server: VolumeProcessIdentity? = null
        run(System.`in`, System.out,
            prepareRecovery = { audio ->
                val before = proc.systemServer()
                // Prime AudioManager's cached service Binder while checking the framework epoch.
                audio.activePlaybackConfigurations
                check(before == proc.systemServer()) { "Framework changed while binding audio" }
                journal.append(VolumeRecoveryJournal.header(nonce, proc.boot() ?: error("Boot identity unavailable"),
                    proc.identity(android.os.Process.myPid()), before))
                server = before
            },
            beforePanelMutation = {
                check(server != null && server == proc.identity(server!!.pid)) { "Framework changed before panel mutation" }
            },
            beforePlayerMutation = { configuration, uid ->
                check(server != null && server == proc.identity(server!!.pid)) { "Framework changed before player mutation" }
                val pid = PlaybackPlatformAccess.invokeNoArg(configuration, "getClientPid") as Int
                val identity = proc.identity(pid)
                check(identity.uid == uid) { "Player process identity changed" }
                journal.beforeClient(nonce, identity)
            }) { clean ->
            VolumeCleanupReceipt.write(receipt, nonce, clean) { receipt.fd.sync() }
        }
    }

    /** Explicit owned streams: never redirects global stdout in the Shizuku JVM. */
    internal fun run(source: java.io.InputStream, output: java.io.PrintStream,
                     prepareRecovery: ((AudioManager) -> Unit)? = null,
                     beforePanelMutation: (() -> Unit)? = null,
                     beforePlayerMutation: ((Any, Int) -> Unit)? = null,
                     recordCleanup: (Boolean) -> Unit) {
        val uid = android.os.Process.myUid()
        check(VolumeBridgeIdentity.privileged(uid)) { "Privileged playback identity required" }
        val wakeups = LinkedBlockingQueue<Unit>(1)
        val panelRequests = LinkedBlockingQueue<Unit>(1)
        val latestSettings = AtomicReference<String?>(null)
        val operations = SystemVolumeOperationQueue(capacity = 32)
        val rejectedOperations = LinkedBlockingQueue<Long>(32)
        val stopRequested = AtomicBoolean(false)
        val refreshRequested = AtomicBoolean(false)
        // Neither side can renew a pipe during deep sleep. Count awake time only.
        val hostLease = VolumeHostLease(SystemClock.uptimeMillis())
        val input = source.bufferedReader()
        val reader = Thread {
            try {
                while (true) {
                    val line = input.readLine() ?: break
                    hostLease.renew(SystemClock.uptimeMillis())
                    val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when {
                        json.optBoolean("stop") -> stopRequested.set(true)
                        json.optBoolean("refresh") -> refreshRequested.set(true)
                        json.has("volume_operation") -> {
                            val operation = SystemVolumeOperation.parse(json)
                            if (operation != null && !operations.offer(operation))
                                rejectedOperations.offer(operation.id)
                        }
                        else -> latestSettings.set(line)
                    }
                    wakeups.offer(Unit)
                }
            } finally {
                stopRequested.set(true)
                wakeups.offer(Unit)
            }
        }.apply { isDaemon = true; start() }
        val ownership = VolumeEngineOwnership {
            // Abstract Unix socket is a name-only exclusion guard; no connections,
            // commands or Binder relays are ever accepted on this socket.
            android.net.LocalServerSocket("com.lightning.dsp.volume-manager.owner")
        }
        var audio: AudioManager? = null
        var settings = JSONObject()
        val changedPlayers = mutableMapOf<Int, Any>()
        val pannedPlayers = mutableSetOf<Int>()
        val snapshots = PlaybackSnapshotGate()
        val replayGuard = SystemVolumeOperationReplayGuard()
        val panelBypass = AtomicBoolean(false)
        val panelActive = AtomicBoolean(false)
        val panelEnabled = AtomicBoolean(false)
        val panelOverlayReady = AtomicBoolean(false)
        var panelSurfaceReadyUntil = 0L
        val panelOptedIn = AtomicBoolean(false)
        val panelControllerReady = AtomicBoolean(false)
        val panelEventChannelReady = AtomicBoolean(true)
        val remotePanelAllowed = AtomicBoolean(false)
        var lastHookCheckAt = -VolumePanelSuppressionLease.REFRESH_INTERVAL_MS
        var liveSystemUiHook = false
        var panelController: LightningDspRootVolumeController? = null
        var remoteVolumeController: LightningDspRemoteVolumeController? = null
        var remoteVolumeAttempted = false
        var panelControllerAttempted = false
        var nextPanelControllerAttemptAt = 0L
        var panelError: String? = null
        var callback: AudioManager.AudioPlaybackCallback? = null
        val callbackThread = android.os.HandlerThread("LightningDSP-playback-callback").apply { start() }
        var rootForegroundError: String? = null
        var callbackWarning: String? = null
        var lastPlaybackScanAt = 0L
        var lastPanelLeaseRefreshAt = 0L
        var panelLeaseEnabled = false
        var panelLeaseWritten = false
        try {
            ownership.acquire()
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            if (PlaybackVolumePolicy.requiresHiddenApiExemption(Build.VERSION.SDK_INT)) {
                val runtimeClass = Class.forName("dalvik.system.VMRuntime")
                val runtime = runtimeClass.getDeclaredMethod("getRuntime").invoke(null)
                runtimeClass.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
                    .invoke(runtime, arrayOf("L"))
            }
            val context = PrivilegedVolumeContext.obtain()
            audio = context.getSystemService(AudioManager::class.java)
            prepareRecovery?.invoke(audio)
            callback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    refreshRequested.set(true)
                    wakeups.offer(Unit)
                }
            }
            runCatching { audio.registerAudioPlaybackCallback(callback, android.os.Handler(callbackThread.looper)) }
                .onFailure { callbackWarning = "Playback callback unavailable; using periodic discovery" }
            // No gain/controller operation is permitted until this private handshake
            // is acknowledged by an explicit activate=true command from the host.
            output.println("{\"engine_ready\":true}")
            output.flush()
            while (true) {
                // A disappeared host must not leave a forgotten child attenuating audio.
                // Recovery scans/callbacks do not renew this private-pipe ownership lease.
                if (hostLease.expired(SystemClock.uptimeMillis())) break
                wakeups.poll(500, TimeUnit.MILLISECONDS)
                if (stopRequested.get()) break
                if (panelRequests.poll() != null) {
                    output.println("{\"show_panel\":true}")
                    output.flush()
                    if (output.checkError()) {
                        panelEventChannelReady.set(false)
                        remotePanelAllowed.set(false)
                    }
                }
                var settingsChanged = false
                latestSettings.getAndSet(null)?.let { raw ->
                    val next = runCatching { JSONObject(raw) }.getOrNull()
                    if (next != null) {
                        settings = next
                        settingsChanged = true
                        panelBypass.set(settings.optBoolean("panel_bypass"))
                        panelActive.set(settings.optBoolean("activate"))
                        panelEnabled.set(settings.optBoolean("panel_enabled"))
                        panelSurfaceReadyUntil = settings.optLong("panel_surface_ready_until", 0L)
                        panelOptedIn.set(settings.optBoolean("systemui_panel_opted_in"))
                    }
                }
                val surfaceNow = SystemClock.uptimeMillis()
                panelOverlayReady.set(VolumePanelSuppressionLease.isPanelSurfaceReady(
                    systemUiHookOptedIn = panelOptedIn.get(),
                    reportedReady = settings.optBoolean("panel_overlay_ready"),
                    surfaceReadyUntil = panelSurfaceReadyUntil,
                    uptimeMillis = surfaceNow,
                    rootFallbackReady = settings.optBoolean("panel_root_fallback_ready")
                ))
                // Registration can be replaced by SystemUI after startup. A stale object
                // must not keep the independent SystemUI hook suppressing the stock panel.
                panelControllerReady.set(runCatching { panelController?.ownsRegistration() == true }
                    .getOrDefault(false))
                val hookCheckAt = SystemClock.uptimeMillis()
                if (hookCheckAt - lastHookCheckAt >= VolumePanelSuppressionLease.REFRESH_INTERVAL_MS) {
                    liveSystemUiHook = uid == 0 && panelOptedIn.get() && SystemUiHookIdentity.available(context)
                    lastHookCheckAt = hookCheckAt
                }
                remotePanelAllowed.set(VolumePanelSuppressionLease.shouldSuppressController(
                    panelActive.get(), panelEnabled.get(), panelOverlayReady.get(),
                    panelControllerReady.get() && panelEventChannelReady.get(), panelBypass.get()
                ))
                // The SystemUI hook owns a bounded pending-show path while its embedded
                // surface is rebuilt (for example across keyguard transitions). If attach
                // fails it replays the original stock callback; it does not need a ready
                // surface lease to suppress the one event that requested that rebuild.
                val shouldSuppressSystemUiPanel = VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
                    uid == 0, panelActive.get(), panelEnabled.get(),
                    panelBypass.get(), panelOptedIn.get(), liveSystemUiHook
                )
                val panelLeaseNow = SystemClock.uptimeMillis()
                if (!panelLeaseWritten || shouldSuppressSystemUiPanel != panelLeaseEnabled ||
                    (shouldSuppressSystemUiPanel && panelLeaseNow - lastPanelLeaseRefreshAt >= VolumePanelSuppressionLease.REFRESH_INTERVAL_MS)) {
                    val leaseWrite = runCatching {
                        val properties = Class.forName("android.os.SystemProperties")
                        val set = properties.getDeclaredMethod("set", String::class.java, String::class.java).apply { isAccessible = true }
                        val get = properties.getDeclaredMethod("get", String::class.java, String::class.java).apply { isAccessible = true }
                        val value = VolumePanelSuppressionLease.propertyValue(shouldSuppressSystemUiPanel, panelLeaseNow)
                        set.invoke(null, VolumePanelSuppressionLease.PROPERTY, value)
                        check(get.invoke(null, VolumePanelSuppressionLease.PROPERTY, "0") == value) {
                            "volume-panel lease property was not retained"
                        }
                    }
                    leaseWrite.onFailure {
                        callbackWarning = "SystemUI volume-panel suppression unavailable"
                    }
                    if (leaseWrite.isSuccess) {
                        panelLeaseEnabled = shouldSuppressSystemUiPanel
                        panelLeaseWritten = true
                        lastPanelLeaseRefreshAt = panelLeaseNow
                    }
                }
                if (!settings.optBoolean("activate")) {
                    while (true) {
                        val operation = operations.poll() ?: break
                        output.println(volumeOperationResult(operation.id, false, "Volume manager is not active"))
                        output.flush()
                    }
                    operations.clear()
                    while (true) {
                        val rejected = rejectedOperations.poll() ?: break
                        output.println(volumeOperationResult(rejected, false, "Volume manager is not active"))
                        output.flush()
                    }
                    continue
                }
                while (true) {
                    val rejected = rejectedOperations.poll() ?: break
                    output.println(volumeOperationResult(rejected, false, "Too many pending volume operations"))
                    output.flush()
                }
                while (true) {
                    val operation = operations.poll() ?: break
                    val result = try {
                        check(replayGuard.accept(operation.id)) { "Duplicate volume operation" }
                        val currentAudio = audio ?: error("Audio service unavailable")
                        when (operation.kind) {
                            SystemVolumeOperation.Kind.SET -> {
                                check(!currentAudio.isVolumeFixed) { "System volume is fixed by the device" }
                                check(SystemVolumeOperation.isSupportedStream(operation.stream)) { "Unsupported system stream" }
                                val minimum = if (Build.VERSION.SDK_INT >= 28) currentAudio.getStreamMinVolume(operation.stream) else 0
                                val maximum = currentAudio.getStreamMaxVolume(operation.stream)
                                check(operation.value in minimum..maximum) { "Requested volume is outside stream bounds" }
                                currentAudio.setStreamVolume(operation.stream, operation.value, 0)
                            }
                            SystemVolumeOperation.Kind.ADJUST -> {
                                check(!currentAudio.isVolumeFixed) { "System volume is fixed by the device" }
                                check(operation.value == AudioManager.ADJUST_RAISE || operation.value == AudioManager.ADJUST_LOWER) {
                                    "Unsupported volume direction"
                                }
                                check(operation.stream == AudioManager.USE_DEFAULT_STREAM_TYPE ||
                                    SystemVolumeOperation.isSupportedStream(operation.stream)) { "Unsupported system stream" }
                                currentAudio.adjustSuggestedStreamVolume(operation.value, operation.stream, 0)
                            }
                            SystemVolumeOperation.Kind.RINGER -> {
                                currentAudio.ringerMode = operation.value
                            }
                            SystemVolumeOperation.Kind.INTERRUPTION_FILTER -> {
                                context.getSystemService(android.app.NotificationManager::class.java)
                                    .setInterruptionFilter(operation.value)
                            }
                        }
                        null
                    } catch (error: Exception) {
                        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                    }
                    output.println(volumeOperationResult(operation.id, result == null, result))
                    output.flush()
                }
                val refresh = refreshRequested.getAndSet(false)
                val now = SystemClock.elapsedRealtime()
                if (!settingsChanged && !refresh && now - lastPlaybackScanAt < 500L) continue
                lastPlaybackScanAt = now
                val activityByUid = sortedMapOf<Int, Boolean>()
                var enumerationComplete = true
                var applyError: String? = panelError ?: callbackWarning
                if (uid == 0) {
                    try {
                        @Suppress("DEPRECATION")
                        val foreground = context.getSystemService(android.app.ActivityManager::class.java)
                            .getRunningTasks(1).firstOrNull()?.topActivity?.packageName
                        if (foreground == null) {
                            rootForegroundError = "Foreground app unavailable; volume-button bypass uses accessibility fallback"
                        } else {
                            rootForegroundError = null
                            panelBypass.set(settings.optJSONArray("ignored_packages")?.let { ignored ->
                                (0 until ignored.length()).any { ignored.optString(it) == foreground }
                            } ?: false)
                        }
                    } catch (_: Exception) {
                        rootForegroundError = "Foreground app unavailable; volume-button bypass uses accessibility fallback"
                    }
                }
                if (rootForegroundError != null) {
                    applyError = rootForegroundError
                    // Unknown foreground identity must not swallow excluded apps' keys.
                    if (!settings.optBoolean("foreground_known") && (settings.optJSONArray("ignored_packages")?.length() ?: 0) > 0)
                        panelBypass.set(true)
                }
                if (uid == 0 && settings.optBoolean("panel_enabled")) {
                    // SystemUI installs a fresh IVolumeController when its process starts.
                    // That replaces our root-only bridge. Reclaim the registration with the
                    // new SystemUI binder as its fallback owner so the panel keeps working
                    // even when Vector has not re-injected the hook into this process yet.
                    if (panelController != null && !panelControllerReady.get()) {
                        val displacedController = panelController
                        panelController = null
                        panelControllerAttempted = false
                        nextPanelControllerAttemptAt = SystemClock.elapsedRealtime() + 750L
                        panelError = "SystemUI replaced the volume controller; restoring the LightningDSP panel"
                        runCatching { displacedController?.close() }
                    }
                    if (panelController == null && !panelControllerAttempted &&
                        SystemClock.elapsedRealtime() >= nextPanelControllerAttemptAt) {
                        panelControllerAttempted = true
                        try {
                            beforePanelMutation?.invoke()
                            panelController = LightningDspRootVolumeController.install(audio, shouldSuppressPanel = {
                                VolumePanelSuppressionLease.shouldSuppressController(
                                    panelActive.get(), panelEnabled.get(), panelOverlayReady.get(),
                                    panelControllerReady.get() && panelEventChannelReady.get(),
                                    panelBypass.get()
                                )
                            }, onShowPanel = {
                                panelEventChannelReady.get() && panelOverlayReady.get() &&
                                    !stopRequested.get() && !hostLease.expired(SystemClock.uptimeMillis()) &&
                                    panelRequests.offer(Unit).also { enqueued ->
                                        if (enqueued) wakeups.offer(Unit)
                                    }
                            })
                            panelControllerReady.set(true)
                            panelError = null
                        } catch (error: Exception) {
                            panelControllerReady.set(false)
                            panelError = "Volume panel replacement unavailable: ${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}"
                            applyError = panelError
                            // Don't hammer hidden AudioManager APIs if this firmware rejects
                            // registration. Re-attempt after a bounded pause.
                            panelControllerAttempted = false
                            nextPanelControllerAttemptAt = SystemClock.elapsedRealtime() + 2_000L
                        }
                    }
                    if (panelController != null && !remoteVolumeAttempted &&
                        RemoteVolumeEventPolicy.shouldObserve(Build.MANUFACTURER)) {
                        remoteVolumeAttempted = true
                        // Optional system API: if unsupported, keep the existing local
                        // controller and SystemUI's remote panel untouched.
                        remoteVolumeController = runCatching {
                            LightningDspRemoteVolumeController.install(context, { !remotePanelAllowed.get() || panelBypass.get() }) {
                                output.println("{\"show_panel\":true}")
                                output.flush()
                            }
                        }.getOrNull()
                    }
                } else {
                    panelControllerReady.set(false)
                    remotePanelAllowed.set(false)
                    val remoteCloseError = runCatching { remoteVolumeController?.close() }.exceptionOrNull()
                    if (remoteCloseError == null) {
                        remoteVolumeController = null
                        remoteVolumeAttempted = false
                    }
                    val restoreError = runCatching { panelController?.close() }.exceptionOrNull()
                    if (restoreError == null) {
                        panelController = null
                        panelControllerAttempted = false
                        nextPanelControllerAttemptAt = 0L
                        panelError = if (remoteCloseError == null) null else "Cannot unregister remote volume callback"
                    } else {
                        panelError = "Cannot restore system volume panel: ${restoreError.cause?.javaClass?.simpleName ?: restoreError.javaClass.simpleName}"
                    }
                    applyError = panelError ?: rootForegroundError ?: callbackWarning
                }
                val present = mutableSetOf<Int>()
                for (configuration in audio.activePlaybackConfigurations) {
                    try {
                        val uid = PlaybackPlatformAccess.invokeNoArg(configuration, "getClientUid") as Int
                        // Activity is independent of whether this player exposes a writable
                        // IPlayer handle or audibility. STARTED remains visible at volume zero.
                        val active = PlaybackActivityPolicy.isPlaying(configuration)
                        activityByUid[uid] = activityByUid[uid] == true || active
                        val id = PlaybackPlatformAccess.invokeNoArg(configuration, "getPlayerInterfaceId") as Int
                        val player = PlaybackPlatformAccess.invokeNoArg(configuration, "getIPlayer") ?: continue
                        present += id
                        val proposed = settings.optJSONObject(uid.toString())
                        val rule = proposed?.takeIf {
                            PlaybackVolumePolicy.matchesPackage(it.optString("package"),
                                context.packageManager.getPackagesForUid(uid)?.toList().orEmpty())
                        }
                        if (proposed != null && rule == null) applyError = "Player package identity changed; waiting for catalog refresh"
                        // Touch only explicitly managed players, never all system audio by default.
                        if (rule != null || changedPlayers.containsKey(id)) {
                            try {
                                val volume = rule?.optDouble("volume", 1.0)?.toFloat() ?: 1f
                                val pan = rule?.optDouble("pan", 0.0)?.toFloat() ?: 0f
                                require(volume.isFinite() && volume in 0f..1f)
                                require(pan.isFinite() && pan in -1f..1f)
                                // Persist affected client identity before any multiplier IPC.
                                beforePlayerMutation?.invoke(configuration, uid)
                                // Track before IPC: a failed reply does not prove no side effect.
                                if (rule != null) changedPlayers[id] = player
                                player.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType)
                                    .apply { isAccessible = true }.invoke(player, volume)
                                // Track immediately: a later unsupported pan call must not skip cleanup.
                                if (rule != null) changedPlayers[id] = player
                                if (pan != 0f || id in pannedPlayers) {
                                    if (pan != 0f) pannedPlayers.add(id)
                                    player.javaClass.getMethod("setPan", Float::class.javaPrimitiveType)
                                        .apply { isAccessible = true }.invoke(player, pan)
                                    if (pan != 0f) pannedPlayers.add(id) else pannedPlayers.remove(id)
                                }
                                if (rule != null) changedPlayers[id] = player else changedPlayers.remove(id)
                            } catch (error: Exception) {
                                applyError = "Player control unavailable: ${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}"
                            }
                        }
                    } catch (error: Exception) {
                        enumerationComplete = false
                        applyError = "Player discovery unavailable: ${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}"
                    }
                }
                if (enumerationComplete) {
                    changedPlayers.keys.retainAll(present)
                    pannedPlayers.retainAll(present)
                }
                val players = JSONArray()
                activityByUid.forEach { (uid, active) -> players.put(JSONObject().put("uid", uid).put("active", active)) }
                val response = JSONObject().put("players", players).put("error", applyError ?: JSONObject.NULL).toString()
                when (snapshots.next(response, SystemClock.elapsedRealtime())) {
                    PlaybackSnapshotGate.Update.SNAPSHOT -> output.println(response)
                    PlaybackSnapshotGate.Update.HEARTBEAT -> output.println("{\"heartbeat\":true}")
                    PlaybackSnapshotGate.Update.NONE -> continue
                }
                output.flush()
            }
        } catch (error: Throwable) {
            output.println(JSONObject().put("error", "Privileged playback access unavailable: ${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}"))
            output.flush()
        } finally {
            remotePanelAllowed.set(false)
            panelControllerReady.set(false)
            // Do not leave SystemUI's panel suppressed if this root bridge exits.
            runCatching {
                val properties = Class.forName("android.os.SystemProperties")
                properties.getDeclaredMethod("set", String::class.java, String::class.java)
                    .apply { isAccessible = true }
                    .invoke(null, VolumePanelSuppressionLease.PROPERTY, "0")
            }
            // Remove our multipliers on opt-out, EOF, or a failed bridge. No services are restarted.
            var cleanupConfirmed = true
            changedPlayers.values.forEach { player ->
                if (!PlaybackCleanupPolicy.restore(
                    binderAlive = { (player as? android.os.IInterface)?.asBinder()?.isBinderAlive },
                    operation = {
                        player.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(player, 1f)
                    }
                )) cleanupConfirmed = false
            }
            pannedPlayers.forEach { id ->
                changedPlayers[id]?.let { player ->
                    if (!PlaybackCleanupPolicy.restore(
                        binderAlive = { (player as? android.os.IInterface)?.asBinder()?.isBinderAlive },
                        operation = {
                            player.javaClass.getMethod("setPan", Float::class.javaPrimitiveType)
                                .apply { isAccessible = true }.invoke(player, 0f)
                        }
                    )) cleanupConfirmed = false
                }
            }
            if (runCatching { panelController?.close() }.isFailure) cleanupConfirmed = false
            if (runCatching { remoteVolumeController?.close() }.isFailure) cleanupConfirmed = false
            runCatching { callback?.let { audio?.unregisterAudioPlaybackCallback(it) } }
            callbackThread.quitSafely()
            // Receipt is written through an already-owned FD, never a privileged path.
            // Retain global ownership until the final cleanup proof is durable.
            if (runCatching { recordCleanup(cleanupConfirmed) }.isFailure) cleanupConfirmed = false
            if (runCatching { ownership.close() }.isFailure) cleanupConfirmed = false
            output.println(JSONObject().put("stopped", true).put("cleanup_confirmed", cleanupConfirmed))
            output.flush()
            reader.interrupt()
        }
    }

    private fun volumeOperationResult(id: Long, ok: Boolean, error: String?): String =
        JSONObject().put("volume_operation_result", id).put("ok", ok)
            .put("volume_operation_error", error ?: JSONObject.NULL).toString()
}
