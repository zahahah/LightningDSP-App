package lightning.dsp.interop.fusionmode

import android.annotation.SuppressLint
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Action
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Command
import lightning.dsp.interop.fusionmode.FusionMediaKeyTogglePolicy.Target
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Routes headset keys to eligible media sessions while Fusion is active. The relay does not
 * publish a synthetic player: AVRCP and Android keep addressing the real media sessions.
 *
 * All Binder/session work runs on its own handler thread, never on the PCM pump.
 */
@SuppressLint("LogNotTimber") // This relay runs in app_process, where the app's Timber tree is not planted.
internal class FusionMediaKeySessionBridge(
    baseContext: Context,
    initialRouting: FusionModeSourcePlaybackRouting,
) : AutoCloseable {
    private val context = baseContext.createPackageContext(
        lightning.dsp.BuildConfig.APPLICATION_ID,
        Context.CONTEXT_IGNORE_SECURITY,
    )
    private val routing = AtomicReference(initialRouting)
    private val inventoryRefreshQueued = AtomicBoolean(false)
    private val thread = HandlerThread("Fusion-media-key-bridge")
    @Volatile private var handler: Handler? = null
    private var mediaKeyThread: HandlerThread? = null
    @Volatile private var hasTargets = false
    private var mediaSessionManager: MediaSessionManager? = null
    private var mediaKeyListenerType: Class<*>? = null
    @Volatile private var running = false
    @Volatile private var lastPauseRequestedAt = -1L
    private var packageUids: Map<String, Int> = emptyMap()
    private var lastInventoryAt: Long? = null
    private var controllers: List<MediaController> = emptyList()
    private val playbackHistory = FusionMediaKeyTogglePolicy.State<MediaSession.Token>()
    private val controllerCallbacks = linkedMapOf<MediaSession.Token, MediaController.Callback>()
    private val sessionListener = MediaSessionManager.OnActiveSessionsChangedListener {
        requestRefresh()
    }
    private val refresh = object : Runnable {
        override fun run() {
            if (!running) return
            refreshNow()
            handler?.postDelayed(this, REFRESH_INTERVAL_MILLIS)
        }
    }

    fun start() {
        if (running) return
        thread.start()
        handler = Handler(thread.looper)
        running = true
        handler?.post {
            runCatching {
                initializeMainlineModulesIfNeeded()
                mediaSessionManager = context.getSystemService(MediaSessionManager::class.java)
                    ?: error("MediaSessionManager unavailable")
                installSystemMediaKeyListener()
                mediaSessionManager?.addOnActiveSessionsChangedListener(sessionListener, null, handler)
                refreshNow()
                handler?.postDelayed(refresh, REFRESH_INTERVAL_MILLIS)
            }.onFailure {
                android.util.Log.w(TAG, "Fusion media-key bridge unavailable; native media routing remains unchanged", it)
                running = false
                handler?.removeCallbacks(refresh)
                releaseMediaControls()
                thread.quitSafely()
            }
        }
    }

    /**
     * This helper runs through app_process + ActivityThread.systemMain(), not ActivityThread.main().
     * On Android 12+, main() initializes Mainline service managers before creating its context;
     * systemMain() does not. Without that bootstrap MediaSessionManager crashes because its
     * MediaServiceManager singleton is null, silently leaving Fusion's headset keys on the source.
     */
    private fun initializeMainlineModulesIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val platformInitializer = Class.forName("android.media.MediaFrameworkPlatformInitializer")
        val getMediaServiceManager = platformInitializer.getDeclaredMethod("getMediaServiceManager")
        if (getMediaServiceManager.invoke(null) != null) return

        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("initializeMainlineModules")
            .invoke(null)
        check(getMediaServiceManager.invoke(null) != null) {
            "Android mainline media service manager did not initialize"
        }
    }

    /**
     * Android normally sends headset keys to the last audio UID, which can be Spotify even while
     * Fusion represents several source sessions. This privileged framework listener runs before
     * ordinary media sessions (but after the global-priority phone session), so Fusion can route
     * a single key to its eligible media sessions and consume it without changing SystemUI or using a
     * compatibility hook. The system allows only one such listener per user; if another privileged
     * component already owns it, the service keeps that listener. Do not add a fallback media
     * session: it can get selected as a player even though the relay owns no media.
     */
    private fun installSystemMediaKeyListener() {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) { "System media-key listener unavailable" }
        val manager = checkNotNull(mediaSessionManager)
        try {
            // AOSP falls back to the native target if this listener times out. A separate
            // handler replies without waiting for session queries or transport Binder calls.
            val listenerThread = HandlerThread("Fusion-media-key-input").also { it.start() }
            mediaKeyThread = listenerThread
            val callbackHandler = Handler(listenerThread.looper)
            val listenerType = Class.forName(
                "android.media.session.MediaSessionManager\$OnMediaKeyListener",
            )
            val listener = Proxy.newProxyInstance(
                listenerType.classLoader,
                arrayOf(listenerType),
            ) { proxy, method, args ->
                when (method.name) {
                    "onMediaKey" -> (args?.getOrNull(0) as? KeyEvent)
                        ?.let(::handleMediaKeyEvent) ?: false
                    "toString" -> "LightningDSP Fusion media-key listener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            manager.javaClass.getMethod(
                "setOnMediaKeyListener",
                listenerType,
                Handler::class.java,
            ).invoke(manager, listener, callbackHandler)
            mediaKeyListenerType = listenerType
            android.util.Log.i(TAG, "Fusion media-key listener requested")
        } catch (error: Throwable) {
            throw (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        }
    }

    private fun handleMediaKeyEvent(event: KeyEvent): Boolean {
        if (!running || !hasTargets) return false
        val keyCode = event.keyCode
        val command = FusionMediaKeyTogglePolicy.commandForKey(keyCode) ?: return false
        // AVRCP can send both timestamps as zero. Do not wait for a matching UP before
        // accepting another DOWN. UP and held-key repeats never dispatch a command.
        if (!FusionMediaKeyTogglePolicy.isPress(event.action, event.repeatCount)) return true
        return handler?.post { dispatch(command, keyCode) } == true
    }

    private fun releaseSystemMediaKeyListener() {
        val listenerType = mediaKeyListenerType ?: return
        val manager = mediaSessionManager ?: return
        runCatching {
            manager.javaClass.getMethod(
                "setOnMediaKeyListener",
                listenerType,
                Handler::class.java,
            ).invoke(manager, null, handler)
        }.onFailure {
            android.util.Log.w(TAG, "Could not release Fusion media-key listener", it)
        }
        mediaKeyListenerType = null
    }

    fun updateRouting(excludedUids: Set<Int>, includeSystemSounds: Boolean, userIds: Set<Int>) {
        routing.set(routing.get().copy(
            uids = excludedUids.toSet(),
            includeSystemSounds = includeSystemSounds,
            userIds = userIds.toSet(),
        ))
        requestRefresh()
    }

    /** A short hint, not proof of silence. The PCM pump independently checks the routed sources. */
    fun hasRecentPauseRequest(): Boolean {
        val requestedAt = lastPauseRequestedAt
        return requestedAt >= 0L && SystemClock.elapsedRealtime() - requestedAt < PAUSE_DRAIN_WINDOW_MILLIS
    }

    private fun requestRefresh() {
        handler?.post {
            if (running) refreshNow()
        }
    }

    private fun createControllerCallback(token: MediaSession.Token) =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (running && controllerCallbacks[token] === this) {
                    val target = playbackTarget(token, state)
                    playbackHistory.observe(target, SystemClock.elapsedRealtime())
                    if (!hasTargets && target.isControllable) requestRefresh()
                }
            }

            override fun onSessionDestroyed() = requestRefresh()
        }

    private fun refreshNow(): List<Target<MediaSession.Token>> {
        val manager = mediaSessionManager ?: return emptyList()
        requestPackageInventory()
        val discovered = runCatching { manager.getActiveSessions(null).orEmpty() }
            .getOrElse {
                android.util.Log.w(TAG, "Cannot inspect media sessions for Fusion controls", it)
                hasTargets = false
                return emptyList()
            }
        val currentRouting = routing.get()
        val previous = controllers.associateBy { it.sessionToken }
        val next = discovered.filter { controller ->
            val packageName = controller.packageName
            val uid = packageUids[packageName]
            packageName != context.packageName && uid != null &&
                FusionMediaKeyTogglePolicy.isEligibleMediaController(
                    uid = uid,
                    userIds = currentRouting.userIds,
                    processUid = Process.myUid(),
                    ownerUid = currentRouting.ownerUid,
                )
        }.map { previous[it.sessionToken] ?: it }
        val nextTokens = next.mapTo(hashSetOf()) { it.sessionToken }
        controllers.filter { it.sessionToken !in nextTokens }.forEach { controller ->
            controllerCallbacks.remove(controller.sessionToken)?.let { callback ->
                runCatching { controller.unregisterCallback(callback) }
            }
        }
        playbackHistory.retain(nextTokens)
        val snapshotAt = SystemClock.elapsedRealtime()
        val targets = next.map { controller ->
            val token = controller.sessionToken
            if (token !in controllerCallbacks) {
                val callback = createControllerCallback(token)
                runCatching { controller.registerCallback(callback, handler) }
                    .onSuccess { controllerCallbacks[token] = callback }
            }
            playbackTarget(token, controller.playbackState).also { target ->
                // Reconcile every live snapshot: playback callbacks can lag, especially when
                // several apps are active, so an old pause record must not win the next PLAY.
                playbackHistory.observe(target, snapshotAt, initial = token !in previous)
            }
        }
        controllers = next
        hasTargets = playbackHistory.hasControllableTarget(targets, snapshotAt)
        return targets
    }

    private fun requestPackageInventory() {
        val now = SystemClock.elapsedRealtime()
        if (lastInventoryAt?.let { now - it < PACKAGE_CACHE_MILLIS } == true ||
            !inventoryRefreshQueued.compareAndSet(false, true)) return
        Thread({
            val next = linkedMapOf<String, Int>()
            val ambiguousPackages = linkedSetOf<String>()
            var complete = true
            routing.get().userIds.forEach { userId ->
                val output = queryPackages(userId)
                val parsed = output?.let { FusionMediaPackageUidList.parse(userId, it) }
                if (parsed == null) complete = false else parsed.forEach { (packageName, uid) ->
                    val previous = next.putIfAbsent(packageName, uid)
                    if (previous != null && previous != uid) ambiguousPackages += packageName
                }
            }
            val completedAt = SystemClock.elapsedRealtime()
            handler?.post {
                // Missing package-to-UID data must fail closed; never forward a key to an unverified user or app.
                packageUids = if (complete) next.filterKeys { it !in ambiguousPackages } else emptyMap()
                lastInventoryAt = completedAt
                inventoryRefreshQueued.set(false)
                if (running) refreshNow()
            } ?: inventoryRefreshQueued.set(false)
        }, "Fusion-package-inventory").apply { isDaemon = true; start() }
    }

    private fun queryPackages(userId: Int): String? = runCatching {
        require(userId in 0..21_473)
        val process = ProcessBuilder(
            "/system/bin/cmd", "package", "list", "packages", "-U", "--user", userId.toString(),
        ).redirectErrorStream(true).start()
        val output = FutureTask {
            process.inputStream.bufferedReader().useLines { lines ->
                val result = StringBuilder()
                var count = 0
                for (line in lines) {
                    if (line.length > MAX_PACKAGE_LINE_CHARS || ++count > MAX_PACKAGES ||
                        result.length + line.length + 1 > MAX_PACKAGE_OUTPUT_CHARS) return@useLines null
                    result.append(line).append('\n')
                }
                result.toString()
            }
        }
        Thread(output, "Fusion-package-inventory").apply { isDaemon = true; start() }
        if (!process.waitFor(PACKAGE_QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            output.cancel(true)
            return null
        }
        if (process.exitValue() != 0) return null
        output.get(250, TimeUnit.MILLISECONDS)
    }.getOrNull()

    private fun playbackTarget(token: MediaSession.Token, state: PlaybackState?) = Target(
        token = token,
        state = state?.state,
        actions = state?.actions ?: 0L,
        updatedAtMillis = state?.lastPositionUpdateTime ?: 0L,
    )

    private fun dispatch(command: Command, keyCode: Int) {
        if (!running) return
        val targets = refreshNow()
        val now = SystemClock.elapsedRealtime()
        if (command == Command.NEXT || command == Command.PREVIOUS) {
            val controls = selectedTarget(targets, now)?.let { controller(it.token)?.transportControls }
            runCatching {
                if (command == Command.NEXT) controls?.skipToNext() else controls?.skipToPrevious()
            }
            return
        }

        val decision = playbackHistory.decide(command, targets, now)
        if (lightning.dsp.utils.logging.DiagnosticMode.isEnabled()) {
            System.err.println(
                "Fusion media-key: keyCode=$keyCode command=$command action=${decision?.action ?: "NONE"} " +
                    "playing=${targets.count { it.playing }}",
            )
        }
        if (decision == null) return
        val controls = controller(decision.token)?.transportControls ?: return
        // There is deliberately no fallback to another controller after sending a command.
        runCatching {
            when (decision.action) {
                Action.PAUSE -> {
                    playbackHistory.notePauseAttempt(decision.token, now)
                    controls.pause()
                    lastPauseRequestedAt = SystemClock.elapsedRealtime()
                }
                Action.PLAY -> {
                    lastPauseRequestedAt = -1L
                    controls.play()
                }
            }
        }.onFailure { android.util.Log.w(TAG, "Cannot dispatch Fusion source media control", it) }
    }

    private fun controller(token: MediaSession.Token): MediaController? =
        controllers.firstOrNull { it.sessionToken == token }

    private fun selectedTarget(targets: List<Target<MediaSession.Token>>, now: Long): Target<MediaSession.Token>? =
        targets.firstOrNull { it.playing && it.canPause }
            ?: playbackHistory.mostRecentlyPaused(targets, now)

    private fun releaseMediaControls() {
        releaseSystemMediaKeyListener()
        mediaKeyThread?.quitSafely()
        mediaKeyThread = null
        hasTargets = false
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionListener) }
        controllers.forEach { controller ->
            controllerCallbacks.remove(controller.sessionToken)?.let { callback ->
                runCatching { controller.unregisterCallback(callback) }
            }
        }
        controllers = emptyList()
        playbackHistory.retain(emptySet())
        mediaSessionManager = null
    }

    override fun close() {
        running = false
        val currentHandler = handler
        handler = null
        val cleaned = CountDownLatch(1)
        currentHandler?.post {
            currentHandler.removeCallbacks(refresh)
            releaseMediaControls()
            thread.quitSafely()
            cleaned.countDown()
        } ?: run {
            thread.quitSafely()
            cleaned.countDown()
        }
        runCatching { cleaned.await(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
    }

    private companion object {
        const val TAG = "LightningDSP_FusionKeys"
        const val REFRESH_INTERVAL_MILLIS = 1_000L
        // Allow the sources and their asynchronous playback observer to settle after pause.
        const val PAUSE_DRAIN_WINDOW_MILLIS = 1_500L
        const val PACKAGE_CACHE_MILLIS = 15_000L
        const val PACKAGE_QUERY_TIMEOUT_MILLIS = 3_000L
        const val CLOSE_TIMEOUT_MILLIS = 1_000L
        const val MAX_PACKAGES = 8_192
        const val MAX_PACKAGE_OUTPUT_CHARS = 1_048_576
        const val MAX_PACKAGE_LINE_CHARS = 512
    }
}
