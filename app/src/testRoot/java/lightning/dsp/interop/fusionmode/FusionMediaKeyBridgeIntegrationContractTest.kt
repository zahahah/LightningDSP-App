package lightning.dsp.interop.fusionmode

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FusionMediaKeyBridgeIntegrationContractTest {
    private fun read(path: String): String {
        val root = sequenceOf(File("."), File("app")).first {
            File(it, "src/root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt").isFile
        }
        return File(root, "src/$path").readText()
    }

    @Test fun mediaToggleIsFusionOnlyAndEnabledByDefaultForExistingAndNewPreferences() {
        val xml = read("main/res/xml/app_audio_format_preferences.xml")
        val defaults = read("main/res/values/defaults.xml")
        val fragment = read("main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt")
        val controller = read("root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt")
        val launcher = read("root/java/lightning/dsp/interop/fusionmode/FusionModeProcessLauncher.kt")
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")

        assertTrue(xml.contains("@string/key_audioformat_fusion_media_key_toggle"))
        assertTrue(defaults.contains("default_audioformat_fusion_media_key_toggle\" translatable=\"false\">true"))
        assertTrue(fragment.contains("fusionMediaKeyToggle?.isVisible = isRoot() && mixerEnabled"))
        assertTrue(controller.contains("appPrefs.getBoolean(mediaKeyToggleKey, true)"))
        assertTrue(launcher.contains("--fusion-media-key-toggle="))
        assertTrue(helper.contains("fusionMediaKeyToggle = args[8].endsWith(\"=1\")"))
    }

    @Test fun bridgeRunsOnlyInLocalFusionRelayAndDoesNotUseVectorHooks() {
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        val bridge = read("root/java/lightning/dsp/interop/fusionmode/FusionMediaKeySessionBridge.kt")
        val volumeManager = read("root/java/lightning/dsp/volumemanager/backend/LightningDspVolumeManager.kt")

        assertTrue(helper.contains("if (config.fusionMediaKeyToggle)"))
        assertTrue(helper.contains("FusionMediaKeySessionBridge("))
        assertTrue(bridge.contains("controls.pause()"))
        assertTrue(bridge.contains("controls.play()"))
        assertTrue(bridge.contains("createControllerCallback(token)"))
        assertTrue(bridge.contains("installSystemMediaKeyListener()"))
        assertTrue(bridge.contains("setOnMediaKeyListener"))
        assertTrue(bridge.contains("releaseSystemMediaKeyListener()"))
        assertTrue(bridge.contains("isEligibleMediaController("))
        assertTrue(!bridge.contains("isIncludedSource(uid, currentRouting)"))
        assertTrue(volumeManager.contains("val visibleControllers = controllers.filterNot { it.packageName == context.packageName }"))
        assertTrue(!bridge.contains("Xposed"))
        assertTrue(!bridge.contains("LSPosed"))
        assertTrue(!bridge.contains("Vector"))
    }

    @Test fun rawKeysUseOneDispatchPathWithoutBlockingTheFrameworkListener() {
        val bridge = read("root/java/lightning/dsp/interop/fusionmode/FusionMediaKeySessionBridge.kt")
        val listener = bridge.substringAfter("private fun handleMediaKeyEvent")
            .substringBefore("private fun releaseSystemMediaKeyListener")
        val dispatch = bridge.substringAfter("private fun dispatch")
            .substringBefore("private fun controller")

        assertTrue(bridge.contains("val callbackHandler = Handler(listenerThread.looper)"))
        assertTrue(bridge.contains("?.let(::handleMediaKeyEvent)"))
        assertTrue(listener.contains("FusionMediaKeyTogglePolicy.isPress(event.action, event.repeatCount)"))
        assertTrue(listener.contains("handler?.post { dispatch(command, keyCode) }"))
        assertTrue(!listener.contains("refreshNow()"))
        assertTrue(dispatch.contains("val decision = playbackHistory.decide(command, targets, now)"))
        assertTrue(dispatch.contains("controller(decision.token)?.transportControls"))
        assertTrue(!bridge.contains("activeSourceUidsProvider"))
    }

    @Test fun keyBridgeDoesNotPublishACompetingPlaybackSession() {
        val bridge = read("root/java/lightning/dsp/interop/fusionmode/FusionMediaKeySessionBridge.kt")
        assertFalse(bridge.contains("MediaSession(context"))
        assertFalse(bridge.contains("setPlaybackState("))
        assertFalse(bridge.contains("setMetadata("))
    }

    @Test fun standaloneRootProcessInitializesMediaFrameworkBeforeCreatingItsSessionManager() {
        val bridge = read("root/java/lightning/dsp/interop/fusionmode/FusionMediaKeySessionBridge.kt")
        val initialize = bridge.indexOf("initializeMainlineModulesIfNeeded()")
        val getManager = bridge.indexOf("getSystemService(MediaSessionManager::class.java)")

        assertTrue(initialize >= 0 && getManager > initialize)
        assertTrue(bridge.contains("MediaFrameworkPlatformInitializer"))
        assertTrue(bridge.contains("initializeMainlineModules"))
    }

    @Test fun everyFreshSessionSnapshotReconcilesThePauseHistory() {
        val bridge = read("root/java/lightning/dsp/interop/fusionmode/FusionMediaKeySessionBridge.kt")
        val refresh = bridge.substringAfter("private fun refreshNow()")
            .substringBefore("private fun requestPackageInventory()")

        assertTrue(refresh.contains("playbackHistory.observe(target"))
        assertTrue(refresh.contains("initial = token !in previous"))
        assertFalse(refresh.contains("if (token !in previous) playbackHistory.observe"))
    }
}
