package lightning.dsp.volumemanager

import java.io.File
import lightning.dsp.volumemanager.backend.HookRecoveryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempRootHookRecoveryPolicyTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/root/AndroidManifest.xml").isFile }

    @Test
    fun choosesSystemUiRestartForPanelAndSoftRebootForFocusOrBoth() {
        assertEquals(
            HookRecoveryPolicy.Action.RESTART_SYSTEM_UI,
            HookRecoveryPolicy.actionFor(panelPending = true, focusPending = false),
        )
        assertEquals(
            HookRecoveryPolicy.Action.SOFT_REBOOT,
            HookRecoveryPolicy.actionFor(panelPending = false, focusPending = true),
        )
        assertEquals(
            HookRecoveryPolicy.Action.SOFT_REBOOT,
            HookRecoveryPolicy.actionFor(panelPending = true, focusPending = true),
        )
        assertEquals(null, HookRecoveryPolicy.actionFor(panelPending = false, focusPending = false))
    }

    @Test
    fun automaticRecoveryRequiresConfirmedTempRootVisibleOptionOptInAndPendingHook() {
        assertTrue(HookRecoveryPolicy.shouldAutoRecover(
            confirmed = true, showOptions = true, optedIn = true, hasPendingHook = true,
        ))
        assertFalse(HookRecoveryPolicy.shouldAutoRecover(
            confirmed = false, showOptions = true, optedIn = true, hasPendingHook = true,
        ))
        assertFalse(HookRecoveryPolicy.shouldAutoRecover(
            confirmed = true, showOptions = false, optedIn = true, hasPendingHook = true,
        ))
        assertFalse(HookRecoveryPolicy.shouldAutoRecover(
            confirmed = true, showOptions = true, optedIn = false, hasPendingHook = true,
        ))
        assertFalse(HookRecoveryPolicy.shouldAutoRecover(
            confirmed = true, showOptions = true, optedIn = true, hasPendingHook = false,
        ))
    }

    @Test
    fun neverUsesHardRebootWhenNoSafeSoftRebootBackendExists() {
        assertEquals(
            HookRecoveryPolicy.SoftRebootBackend.KERNELSU,
            HookRecoveryPolicy.softRebootBackend(apiLevel = 37, hasKsud = true, userspaceRebootSupported = false),
        )
        assertEquals(
            HookRecoveryPolicy.SoftRebootBackend.ANDROID_USERSPACE,
            HookRecoveryPolicy.softRebootBackend(apiLevel = 34, hasKsud = false, userspaceRebootSupported = true),
        )
        assertEquals(
            HookRecoveryPolicy.SoftRebootBackend.NONE,
            HookRecoveryPolicy.softRebootBackend(apiLevel = 35, hasKsud = false, userspaceRebootSupported = true),
        )
    }

    @Test
    fun tempRootSettingsAutoCheckAndExposeDistinctRecoveryActions() {
        val activity = File(app,
            "src/root/java/lightning/dsp/volumemanager/ui/LightningDspVolumeManagerActivity.kt").readText()
        val compose = File(app,
            "src/root/java/lightning/dsp/volumemanager/ui/LightningVolumeComposeUi.kt").readText()
        val settings = activity.substringAfter("val manualSettingsSwitchView = MaterialSwitch(settingsContext).apply {")
            .substringBefore("val scrollingControls")

        assertTrue(activity.contains("if (!tempRootConfirmed) {"))
        assertTrue(settings.contains("isChecked = tempRootConfirmed || preferences.getBoolean(TempRootHookRecovery.MANUAL, false)"))
        assertTrue(activity.contains("recoverySettingsUpdater?.invoke(status.confirmed)"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_panel_pending"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_focus_pending"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_soft_reboot_both"))
        assertTrue(compose.contains("R.string.ldsp_vm_temp_root_restart_systemui"))
    }
}
