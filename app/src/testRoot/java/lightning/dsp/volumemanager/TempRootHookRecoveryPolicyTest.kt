package lightning.dsp.volumemanager

import java.io.File
import lightning.dsp.volumemanager.backend.TempRootHookRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempRootHookRecoveryPolicyTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/root/AndroidManifest.xml").isFile }

    @Test
    fun anyInactiveRequestedHookUsesTheSameSoftRebootAction() {
        val action = TempRootHookRecovery.Action.SOFT_REBOOT
        assertEquals(action, TempRootHookRecovery.Status(panelRequested = true, panelPending = true).action)
        assertEquals(action, TempRootHookRecovery.Status(focusRequested = true, focusPending = true).action)
        assertEquals(action, TempRootHookRecovery.Status(
            panelRequested = true, panelPending = true, focusRequested = true, focusPending = true,
        ).action)
        assertEquals(null, TempRootHookRecovery.Status().action)
    }

    @Test
    fun softRebootUsesOnlyTheSupportedManagerCommand() {
        val source = File(app, "src/root/java/lightning/dsp/volumemanager/backend/TempRootHookRecovery.kt").readText()
        assertTrue(source.contains("soft-reboot --help"))
        assertTrue(source.contains("soft-reboot) >/dev/null 2>&1 </dev/null &"))
        assertTrue(source.contains("LDSP_RECOVERY:UNSUPPORTED"))
        assertTrue(source.contains("LDSP_RECOVERY:STARTED"))
        assertFalse(source.contains("systemUiRestartCommand"))
        assertFalse(source.contains("am force-stop"))
        assertFalse(source.contains("kill -TERM"))
        assertFalse(source.contains("svc power reboot"))
    }

    @Test
    fun automaticRecoveryUsesTheSameSafeSoftRebootPath() {
        val lifecycle = File(app, "src/root/java/lightning/dsp/flavor/VolumeManagerLifecycle.kt").readText()
        val strings = File(app, "src/root/res/values/lightning_volume_manager.xml").readText()
        assertTrue(lifecycle.contains("recoverAutomatically(appContext)"))
        assertTrue(strings.contains("when any enabled hook is inactive"))
        assertTrue(strings.contains("never falls back to a full reboot"))
    }

    @Test
    fun tempRootSettingsKeepManualAndAutomaticHookRecovery() {
        val activity = File(app,
            "src/root/java/lightning/dsp/volumemanager/ui/LightningDspVolumeManagerActivity.kt").readText()
        val compose = File(app,
            "src/root/java/lightning/dsp/volumemanager/ui/LightningVolumeComposeUi.kt").readText()
        val settings = activity.substringAfter("val manualSettingsSwitchView = MaterialSwitch(settingsContext).apply {")
            .substringBefore("val scrollingControls")

        assertTrue(activity.indexOf("setText(R.string.ldsp_vm_app_dsp_power)") <
            activity.indexOf("setText(R.string.ldsp_vm_media_play_pause)"))

        val automatic = activity.substringAfter("val autoRecoverySwitch = MaterialSwitch(settingsContext).apply {")
            .substringBefore("recoveryOptions.addView(autoRecoverySwitch)")
        assertTrue(automatic.contains("AUTOMATIC_RECOVERY, false"))
        assertTrue(automatic.contains("putBoolean(TempRootHookRecovery.AUTOMATIC_RECOVERY, checked)"))
        assertFalse(automatic.contains("tempRootConfirmed"))
        assertTrue(settings.contains("isChecked = tempRootConfirmed || preferences.getBoolean(TempRootHookRecovery.MANUAL, false)"))
        assertTrue(activity.contains("recoverySettingsUpdater?.invoke(status.confirmed)"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_focus_pending"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_panel_pending"))
        assertTrue(compose.contains("hookRecovery.action != null"))
        assertTrue(compose.contains("onHookRecovery"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_soft_reboot_both"))
    }
}
