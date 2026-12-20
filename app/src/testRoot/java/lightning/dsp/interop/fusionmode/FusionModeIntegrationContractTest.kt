package lightning.dsp.interop.fusionmode

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Cross-file guards complement fake-process tests; they do not prove device audio. */
class FusionModeIntegrationContractTest {
    private fun read(path: String) = sequenceOf(File("src/$path"), File("app/src/$path"))
        .first { it.isFile }.readText()

    @Test fun serviceRetiresOtherOwnersBeforeAcquiringRelaySessionLease() {
        val source = read("main/java/lightning/dsp/service/RootAudioProcessorService.kt")
        val acquire = source.substringAfter("private fun acquireMixerExclusive()")
            .substringBefore("private fun updateServiceNotification()")
        assertTrue(acquire.indexOf("it?.close()") < acquire.indexOf("retiring.awaitClosed(8_000)"))
        assertTrue(acquire.indexOf("it?.close()") < acquire.indexOf("acquireMixerSessionLease()"))
        assertTrue(acquire.indexOf("acquireMixerSessionLease()") < acquire.indexOf("retiring.awaitClosed(8_000)"))
        assertTrue(acquire.indexOf("retiring.awaitClosed(8_000)") < acquire.indexOf("retired.any { !it.isClosed() }"))
        assertTrue(acquire.contains("uncertainMixerLease = lease"))
        assertTrue(source.contains("else if (app.rootSessionDatabase.isMixerSessionLeaseHeld())"))
        assertTrue(source.contains("Previous Fusion Mode cleanup is pending or uncertain"))
    }

    @Test fun thirdModeSharesExistingAppPowerAndExcludesNormalEngineAdmission() {
        val settings = read("main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt")
        val database = read("main/java/lightning/dsp/session/root/RootSessionDatabase.kt")
        val inventory = read("root/java/lightning/dsp/interop/fusionmode/FusionModeUidInventory.kt")
        assertTrue(settings.contains(".putBoolean(mixerKey, mixerEnabled).apply()"))
        assertTrue(settings.contains("sessionMode?.isChecked = !globalEnabled && !mixerEnabled"))
        assertTrue(database.contains("!app.isFusionMode && id !in supplementalSessionReservations"))
        assertTrue(database.contains("!app.isFusionMode && (id <= 0 ||"))
        assertTrue(inventory.contains("SessionDspControlPreferences.preferenceKey(name, uid / 100000, currentUser), true"))
    }

    @Test fun persistedPoweredFusionModeStartsProcessorWhenMainActivityOpens() {
        val activity = read("main/java/lightning/dsp/activity/MainActivity.kt")
        assertTrue(activity.contains("app.isEnhancedProcessing ||"))
        assertTrue(activity.contains("app.isFusionMode && prefsApp.get(R.string.key_powered_on)"))
        assertTrue(activity.contains("RootAudioProcessorService.startServiceEnhanced(this)"))
    }

    @Test fun localFusionControlsAndServiceDoNotDependOnHalDiscovery() {
        val activity = read("main/java/lightning/dsp/activity/MainActivity.kt")
        val reconcile = activity.substringAfter("private fun reconcileRootEffect()")
            .substringBefore("private fun restoreRootControls()")
        val toggle = activity.substringAfter("private fun toggleRootPowerAfterAvailabilityCheck()")
            .substringBefore("private fun showLibraryLoadError()")
        assertTrue(reconcile.indexOf("if (app.isFusionMode)") in 0 until reconcile.indexOf("probeAsync"))
        assertTrue(toggle.indexOf("RootShellImpl.getShell") in 0 until toggle.indexOf("probeAsync"))
        val service = read("main/java/lightning/dsp/service/RootAudioProcessorService.kt")
        assertTrue(service.contains("intent.action != ACTION_STOP && !localFusionStart"))
        val start = service.substringAfter("override fun onStartCommand(")
        assertTrue(start.indexOf("if (isRoot() && app.isFusionMode)") in
            0 until start.indexOf("LightningDspRemoteEngine.discoveredPluginState()"))
    }

    @Test fun repeatedPanelShowAndHideDoNotRelayoutAgain() {
        val host = read("root/java/lightning/dsp/volumemanager/surface/SystemUiVolumeSurfaceHost.java")
        val reveal = host.substringAfter("private void reveal()").substringBefore("private void interaction()")
        val hide = host.substringAfter("private void hide()").substringBefore("private void fail()")
        assertTrue(reveal.indexOf("if (visible)") in 0 until reveal.indexOf("windows.updateViewLayout"))
        assertTrue(hide.indexOf("if (!visible) return;") in 0 until hide.indexOf("windows.updateViewLayout"))
    }

    @Test fun relayAcknowledgementDoesNotContainUnboundedUidList() {
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        val acknowledgement = helper.lineSequence().first { it.contains("APP_MIXER:RUNNING session=") }
        assertTrue(acknowledgement.contains("uidCount="))
        assertFalse(acknowledgement.contains("joinToString"))
        assertTrue(helper.contains("kotlin.system.exitProcess(exitCode)"))
    }

    @Test fun supervisedRouteDoesNotPeriodicallyExpireOrRestart() {
        val controller = read("root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt")
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        assertFalse(controller.contains("reconcile(true)"))
        assertTrue(helper.contains("if (prepareExternalEffect == null)"))
        assertTrue(helper.contains("else Long.MAX_VALUE"))
    }

    @Test fun fusionModeDoesNotAbandonSlowDspPreparationAndReportsEndpointState() {
        val preparer = read("root/java/lightning/dsp/interop/fusionmode/FusionModeEffectPreparer.kt")
        val engine = read("main/java/lightning/dsp/interop/LightningDspRemoteEngine.kt")
        assertTrue(preparer.contains("PREPARATION_TIMEOUT_MS = 20L * 1_000L"))
        assertTrue(preparer.contains("DSP state preparation timed out"))
        assertTrue(preparer.contains("DSP state preparation was rejected"))
        assertTrue(engine.contains("sessionPreparationStatus()"))
        assertTrue(engine.contains("append(\" control=\").append(canControlEndpoint())"))
        assertTrue(preparer.contains("power=\${runCatching(shouldEnable)"))
    }

    @Test fun localBackendRequiresZeroFrameworkEffectsAfterPreparation() {
        assertEquals(0, FusionModeEffectInventory.expectedAfterPreparation(localDsp = true))
        assertEquals(1, FusionModeEffectInventory.expectedAfterPreparation(localDsp = false))
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        assertTrue(helper.contains("checkNoExistingEffects(expectedCount = FusionModeEffectInventory.expectedAfterPreparation(config.localDsp))"))
        assertTrue(helper.contains("check(count == expectedCount)"))
        assertFalse(helper.contains("allowOwnDiagnostic = true"))
    }

    @Test fun slowAudioFlingerInventoryProbeHasLongerBoundAndStillFailsClosed() {
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        assertTrue(helper.contains("EFFECT_INVENTORY_DUMP_TIMEOUT_SECONDS = 10"))
        assertTrue(helper.contains("EFFECT_INVENTORY_DUMP_TIMEOUT_SECONDS.toString()"))
        assertTrue(helper.contains("Complete effect inventory unavailable (dumpsys exit=\$exitCode)"))
        assertTrue(helper.contains("check(count == expectedCount)"))
    }

    @Test fun systemSoundCoverageIsOptionalAndModeScoped() {
        val settings = read("main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt")
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        val sourceUsages = read("root/java/lightning/dsp/interop/fusionmode/FusionModeSourcePlaybackObserver.kt")
        val database = read("main/java/lightning/dsp/session/root/RootSessionDatabase.kt")
        assertTrue(settings.contains("isVisible = isRoot() && (!globalEnabled || mixerEnabled)"))
        assertTrue(settings.contains("key_audioformat_include_system_sounds"))
        assertTrue(helper.contains("FusionModeSourceUsages.matching(includeSystemSounds)"))
        assertTrue(sourceUsages.contains("AudioAttributes.USAGE_NOTIFICATION"))
        assertTrue(sourceUsages.contains("AudioAttributes.USAGE_NOTIFICATION_EVENT"))
        assertTrue(sourceUsages.contains("AudioAttributes.USAGE_ASSISTANCE_SONIFICATION"))
        assertTrue(sourceUsages.contains("if (includeSystemSounds)"))
        assertTrue(database.contains("!app.isGlobalMode && app.getSharedPreferences"))
    }

    @Test fun localDspCanRequestLowLatencyWithoutDuplicatingFrameworkEffects() {
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        val track = helper.substringAfter("player = AudioTrack.Builder()")
            .substringBefore("check(player.state == AudioTrack.STATE_INITIALIZED")
        assertTrue(track.contains("AudioTrack.PERFORMANCE_MODE_NONE"))
        assertTrue(track.contains("if (config.localDsp) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY"))
        assertTrue(helper.indexOf("FusionModeLocalDsp.open(") < helper.indexOf("player = AudioTrack.Builder()"))
        assertTrue(helper.contains("FusionModeFixedDspCapture(relayFrames * FusionModeLatencyPolicy.CHANNELS, dsp::process)"))
        val pumpStartup = helper.substringAfter("beforePump = {").substringBefore("progressIntervalNanos")
        assertTrue(pumpStartup.contains("source.startRecording()"))
        val localStartup = pumpStartup.substringAfter("if (config.localDsp) {").substringBefore("} else target.play()")
        assertTrue(pumpStartup.contains("} else target.play()"))
        assertTrue(localStartup.contains("startCapture()"))
        assertFalse(localStartup.contains("target.play()"))
        assertTrue(helper.contains("startPlaybackIdle = config.localDsp"))
        assertTrue(helper.contains("target.stop()"))
        val preparer = read("root/java/lightning/dsp/interop/fusionmode/FusionModeEffectPreparer.kt")
        val localBranch = preparer.substringAfter("if (localDsp) {").substringBefore("return prepareFrameworkEffect")
        assertFalse(localBranch.contains("LightningDspRemoteEngine"))
        assertTrue(localBranch.contains("reportLocalSampleRate(48000f)"))
        val local = read("root/java/lightning/dsp/interop/fusionmode/FusionModeLocalDsp.kt")
        assertTrue(local.contains("synchronizeRelayState(force = true)"))
        assertTrue(local.contains("synchronizeRelayState(force = false)"))
        assertTrue(local.contains("worker.awaitTermination(5, TimeUnit.SECONDS)"))
        assertTrue(local.contains("owner.applicationInfo.uid == ownerUid"))
    }

    @Test fun fusionStabilityIsOptInFusionOnlyAndRestartsWithItsBufferPolicy() {
        val settings = read("main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt")
        val preferences = read("main/res/xml/app_audio_format_preferences.xml")
        val defaults = read("main/res/values/defaults.xml")
        val controller = read("root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt")
        val launcher = read("root/java/lightning/dsp/interop/fusionmode/FusionModeProcessLauncher.kt")
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        assertTrue(settings.contains("fusionOptions?.isVisible = isRoot() && mixerEnabled"))
        assertTrue(preferences.contains("@string/key_audioformat_fusion_stability_mode"))
        assertTrue(defaults.contains("default_audioformat_fusion_stability_mode"))
        assertTrue(defaults.contains("default_audioformat_fusion_stability_mode\" translatable=\"false\">false"))
        assertTrue(controller.contains("stabilityModeKey -> runCatching { executor.execute { if (requested) reconcile(renew = true) } }"))
        assertTrue(launcher.contains("--stability-mode="))
        assertTrue(helper.contains("stabilityMode = args[7].endsWith(\"=1\")"))
        assertTrue(helper.contains("FusionModePlaybackBufferTuner(recoveryFloor, config.stabilityMode)"))
    }

    @Test fun idleAutoSuspendIsDefaultOnAndOnlyRunsInsideFusion() {
        val preferences = read("main/res/xml/app_audio_format_preferences.xml")
        val defaults = read("main/res/values/defaults.xml")
        val fragment = read("main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt")
        val controller = read("root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt")
        val supervisor = read("root/java/lightning/dsp/interop/fusionmode/FusionModeSupervisor.kt")
        val relay = read("root/java/lightning/dsp/interop/fusionmode/FusionModeExperimentContract.kt")
        val helper = read("root/java/lightning/dsp/interop/fusionmode/FusionModeRoutingExperiment.kt")
        val service = read("main/java/lightning/dsp/service/RootAudioProcessorService.kt")

        assertTrue(preferences.contains("@string/key_audioformat_fusion_auto_suspend"))
        assertTrue(defaults.contains("default_audioformat_fusion_auto_suspend\" translatable=\"false\">true"))
        assertTrue(fragment.contains("fusionOptions?.isVisible = isRoot() && mixerEnabled"))
        assertTrue(controller.contains("FusionModeAutoSuspendPolicy.IDLE_SCREEN_OFF_TIMEOUT_MILLIS"))
        assertTrue(controller.contains("Intent.ACTION_SCREEN_ON"))
        assertTrue(controller.contains("Intent.ACTION_SCREEN_OFF"))
        assertTrue(controller.contains("fusionRequested = requested && modeAndPowerWanted()"))
        assertTrue(controller.contains("screenEventsAvailable = screenReceiverRegistered"))
        assertTrue(controller.contains("idleSuspendTask?.cancel(false)"))
        assertTrue(controller.contains("supervisor.suspendIfPlaybackIdle()"))
        assertTrue(controller.contains("suspendFusionForIdle()"))
        assertTrue(controller.contains("supervisor.close()"))
        val reconciliation = controller.substringAfter("private fun reconcile").substringBefore("private fun onScreenInteractivityChanged")
        assertTrue(reconciliation.lastIndexOf("cancelIdleSuspend()") < reconciliation.indexOf("if (running) supervisor.close()"))
        assertTrue(relay.contains("onPlaybackStateChanged: (Boolean) -> Unit"))
        assertTrue(relay.contains("shouldSuspendWhenIdle: () -> Long?"))
        assertTrue(helper.contains("APP_MIXER:PLAYBACK_IDLE"))
        assertTrue(helper.contains("APP_MIXER:PLAYBACK_ACTIVE"))
        assertTrue(supervisor.contains("onPlaybackIdleStateChanged(processGeneration, true)"))
        assertTrue(supervisor.contains("onPlaybackIdleStateChanged(processGeneration, false)"))
        assertTrue(service.contains("if (notifyUser) android.widget.Toast"))
    }
}
