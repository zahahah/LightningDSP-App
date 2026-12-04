package lightning.dsp

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import com.pluto.Pluto
import com.pluto.plugins.exceptions.PlutoExceptions
import com.pluto.plugins.exceptions.PlutoExceptionsPlugin
import com.pluto.plugins.logger.PlutoLoggerPlugin
import com.pluto.plugins.logger.PlutoTimberTree
import com.pluto.plugins.network.PlutoNetworkPlugin
import com.pluto.plugins.preferences.PlutoSharePreferencesPlugin
import com.pluto.plugins.rooms.db.PlutoRoomsDBWatcher
import com.pluto.plugins.rooms.db.PlutoRoomsDatabasePlugin
import fr.bipi.tressence.file.FileLoggerTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import lightning.dsp.flavor.CrashlyticsImpl
import lightning.dsp.flavor.UpdateManager
import lightning.dsp.model.preference.ThemeMode
import lightning.dsp.model.room.AppBlocklistDatabase
import lightning.dsp.model.room.AppBlocklistRepository
import lightning.dsp.service.NotificationListenerComponentLifecycle
import lightning.dsp.service.RootAudioProcessorService
import lightning.dsp.session.dump.DumpManager
import lightning.dsp.session.root.RootSessionDatabase
import lightning.dsp.utils.Constants
import lightning.dsp.utils.ProfileManager
import lightning.dsp.utils.RoutingObserver
import lightning.dsp.utils.extensions.ContextExtensions.registerLocalReceiver
import lightning.dsp.utils.extensions.PermissionExtensions.hasDumpPermission
import lightning.dsp.utils.isRoot
import lightning.dsp.utils.isRootless
import lightning.dsp.utils.notifications.Notifications
import lightning.dsp.utils.preferences.Preferences
import lightning.dsp.utils.sdkAbove
import lightning.dsp.utils.storage.Cache
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.GlobalContext.startKoin
import org.koin.dsl.module
import org.lsposed.hiddenapibypass.HiddenApiBypass
import timber.log.Timber
import timber.log.Timber.DebugTree
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


open class MainApplication : Application(), SharedPreferences.OnSharedPreferenceChangeListener {
    init {
        sdkAbove(Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("L")
        }
    }

    private val prefs: Preferences.App by inject()
    lateinit var profileManager: ProfileManager

    val rootSessionDatabase by lazy { RootSessionDatabase(this) }
    val isGlobalMode
        get() = !isFusionMode && prefs.get<Boolean>(R.string.key_audioformat_processing)
    val isFusionMode
        get() = isRoot() && prefs.preferences.getBoolean(getString(R.string.key_audioformat_processing_app_mixer), false)
    val isEnhancedProcessing
        get() = !isGlobalMode && !isFusionMode &&
                prefs.get<Boolean>(R.string.key_audioformat_enhanced_processing) && hasDumpPermission()

    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }

    /* Rootless: Media projection auth token */
    var mediaProjectionStartIntent: Intent? = null

    var engineSampleRate = 0f
        private set

    private val receiver by lazy {
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when(intent?.action) {
                    Constants.ACTION_REPORT_SAMPLE_RATE -> {
                        engineSampleRate = intent.getFloatExtra(Constants.EXTRA_SAMPLE_RATE, 0f)
                    }
                    Constants.ACTION_DISCARD_AUTHORIZATION -> {
                        if(isRootless()) {
                            Timber.i("mediaProjectionStartIntent discarded")
                            mediaProjectionStartIntent = null
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        instance = this

        lightning.dsp.utils.logging.DiagnosticMode.initialize(this)
        Timber.plant(lightning.dsp.utils.logging.DiagnosticTree(DebugTree()))

        if(BuildConfig.DEBUG) {
            Timber.plant(PlutoTimberTree())
            enableDebugTools()
        }
        if(!BuildConfig.FOSS_ONLY)
            Timber.plant(lightning.dsp.utils.logging.DiagnosticTree(CrashReportingTree()))

        // Clean up
        Cache.cleanup(this)

        try {
            Timber.plant(
                lightning.dsp.utils.logging.DiagnosticTree(FileLoggerTree.Builder()
                    .withFileName("application.log")
                    .withDirName(this.cacheDir.absolutePath)
                    .withMinPriority(Log.VERBOSE)
                    .withSizeLimit(2 * 1000000)
                    .withFileLimit(1)
                    .appendToFile(false)
                    .build())
            )
        }
        catch (ex: Exception) {
            // Log file creation may fail
            Timber.e(ex)
        }

        Timber.i("====> Application starting up")

        val dumpFile = File(filesDir, "dump.txt")
        if(dumpFile.exists()) {
            dumpFile.delete()
        }

        Notifications.createChannels(this)

        val appModule = module {
            single { RoutingObserver(androidContext()) }
            single { UpdateManager(androidContext()) }
            single { DumpManager(androidContext()) }
            single { Preferences(androidContext()).App() }
            single { Preferences(androidContext()).Var() }
        }

        startKoin {
            androidLogger()
            androidContext(this@MainApplication)
            modules(appModule)
        }

        // Seed the root experience before any service or UI reads these preferences.
        // Existing false values and existing Session/Global selections remain untouched.
        if (isRoot()) {
            fun seed(name: String, defaults: (Map<String, *>) -> Map<String, Boolean>) {
                val store = getSharedPreferences(name, Context.MODE_PRIVATE)
                val missing = defaults(store.all)
                if (missing.isNotEmpty()) store.edit().apply {
                    missing.forEach { (key, value) -> putBoolean(key, value) }
                }.apply()
            }
            seed(Constants.PREF_APP) { existing ->
                val runtime = getSharedPreferences(Constants.PREF_VAR, Context.MODE_PRIVATE)
                val neverOpened = !runtime.contains(getString(R.string.key_is_activity_active)) &&
                    !runtime.contains(getString(R.string.key_snooze_translation_notice))
                lightning.dsp.utils.preferences.RootExperienceDefaults.processing(existing, freshInstall = neverOpened)
            }
            seed("lightningdsp_volume_manager", lightning.dsp.utils.preferences.RootExperienceDefaults::manager)
            seed("lightningdsp_volume_panel", lightning.dsp.utils.preferences.RootExperienceDefaults::panel)
        }

        // Do not let Android keep the notification listener's process alive when no root
        // media-session feature currently needs it.
        NotificationListenerComponentLifecycle.sync(this)

        if (isRoot()) applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!lightning.dsp.interop.DiagnosticModeOption.restore(this@MainApplication))
                Timber.w("Diagnostic mode could not be restored; root diagnostic state is unverified")
        }

        // Depends on Koin
        profileManager = ProfileManager()

        if(!BuildConfig.FOSS_ONLY) {
            // Soft-disable crashlytics in debug mode by default on each launch
            if (BuildConfig.DEBUG) {
                prefs.set(R.string.key_share_crash_reports, false)
            }

            val crashlytics = prefs.get<Boolean>(R.string.key_share_crash_reports)
            Timber.d("Crashlytics enabled? $crashlytics")
            CrashlyticsImpl.setCollectionEnabled(crashlytics)

            CrashlyticsImpl.setCustomKey("buildType", BuildConfig.BUILD_TYPE)
            CrashlyticsImpl.setCustomKey("buildCommit", BuildConfig.COMMIT_SHA)
            CrashlyticsImpl.setCustomKey("flavor", BuildConfig.FLAVOR)
            try {
                CrashlyticsImpl.setCustomKey(
                    "language",
                    resources.configuration.locales.get(0).language
                )
            }
            catch (ex: Exception) {
                // Just in case the locale array is empty
                Timber.e(ex)
            }
        }

        /**
         * Fix for existing users: reset mode selection to AudioService dump once.
         *
         * Reason: AudioPolicyService dumping (previously the default mode) cannot distinguish
         *         between input and output streams and causes false compat alerts when attaching
         *         to a input SID.
         */
        if(!prefs.get<Boolean>(R.string.key_reset_proc_mode_fix_applied)) {
            Timber.i("Applying service dump mode fix once")

            prefs.set(R.string.key_session_detection_method, DumpManager.Method.AudioService.value.toString())
            prefs.set(R.string.key_reset_proc_mode_fix_applied, true)
        }

        onSharedPreferenceChanged(prefs.preferences, getString(R.string.key_appearance_theme_mode))
        prefs.registerOnSharedPreferenceChangeListener(this)

        registerLocalReceiver(receiver, IntentFilter().apply {
            addAction(Constants.ACTION_REPORT_SAMPLE_RATE)
            addAction(Constants.ACTION_DISCARD_AUTHORIZATION)
        })

        try {
            if (isRoot() && isGlobalMode)
                RootAudioProcessorService.updateGlobalMode(applicationContext, true)
        }
        catch(ex: Exception) {
            /* Throws ForegroundServiceStartNotAllowedException on Android 13 if
             * the service cannot be started from this point and battery optimizations were not
             * disabled. BootCompletedReceiver handles auto-start after boot.
             */
            Timber.e("Failed to launch service in Global mode on startup")
            Timber.i(ex)
        }
        super.onCreate()
    }

    override fun onTerminate() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        unregisterReceiver(receiver)
        super.onTerminate()
    }

    override fun onLowMemory() {
        Timber.w("onLowMemory: Running low on memory")
        CrashlyticsImpl.setCustomKey("last_low_memory_event", SimpleDateFormat("yyyyMMdd HHmmss z", Locale.US).format(Date()))
        super.onLowMemory()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (isRoot() && (key == null || key == getString(R.string.key_audioformat_processing) ||
                key == getString(R.string.key_audioformat_processing_app_mixer) ||
                key == getString(R.string.key_audioformat_enhanced_processing))) {
            NotificationListenerComponentLifecycle.sync(this)
        }
        if (isRoot() && key == lightning.dsp.utils.logging.DiagnosticMode.KEY) {
            applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                if (!lightning.dsp.interop.DiagnosticModeOption.restore(this@MainApplication))
                    Timber.w("Diagnostic mode preference changed but root state could not be verified")
            }
        }
        if(key == getString(R.string.key_appearance_theme_mode)) {
            AppCompatDelegate.setDefaultNightMode(
                when (ThemeMode.fromInt(prefs.get<String>(R.string.key_appearance_theme_mode).toIntOrNull() ?: 0)) {
                    ThemeMode.Light -> AppCompatDelegate.MODE_NIGHT_NO
                    ThemeMode.Dark -> AppCompatDelegate.MODE_NIGHT_YES
                    ThemeMode.FollowSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }

    private fun enableDebugTools() {
        // Setup strict mode with death penalty
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .apply {
                    detectCustomSlowCalls()
                    detectNetwork()
                    detectResourceMismatches()
                    penaltyLog()
                    penaltyDeath()
                }
                .build()
        )

        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .apply {
                    detectLeakedRegistrationObjects()
                    detectCleartextNetwork()
                    detectActivityLeaks()
                    detectLeakedClosableObjects()
                    detectLeakedSqlLiteObjects()
                    detectContentUriWithoutPermission()
                    penaltyLog()
                    // penaltyDeath()
                }
                .build()
        )

        Pluto.Installer(this)
            .addPlugin(PlutoNetworkPlugin("network"))
            .addPlugin(PlutoExceptionsPlugin("exceptions"))
            .addPlugin(PlutoLoggerPlugin("logger"))
            .addPlugin(PlutoSharePreferencesPlugin("sharedPref"))
            .addPlugin(PlutoRoomsDatabasePlugin("rooms-db"))
            .install()
        Pluto.showNotch(true)

        PlutoExceptions.setANRHandler { thread, exception ->
            Timber.e(exception, "unhandled ANR handled on thread: %s", thread.name)
        }

        PlutoRoomsDBWatcher.watch("blocked_apps.db", AppBlocklistDatabase::class.java)
    }

    /** A tree which logs important information for crash reporting.  */
    private class CrashReportingTree : DebugTree() {
        private fun priorityAsString(priority: Int): String {
            return when(priority){
                Log.VERBOSE -> "V"
                Log.DEBUG -> "D"
                Log.INFO -> "I"
                Log.WARN -> "W"
                Log.ERROR -> "E"
                Log.ASSERT -> "A"
                else -> "?"
            }
        }

        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            CrashlyticsImpl.log("[${priorityAsString(priority)}] ${tag ?: "???"}: $message")
            t?.takeIf { priority >= Log.WARN }?.let(CrashlyticsImpl::recordException)
        }
    }


    companion object {
        lateinit var instance: MainApplication
            private set
    }
}
