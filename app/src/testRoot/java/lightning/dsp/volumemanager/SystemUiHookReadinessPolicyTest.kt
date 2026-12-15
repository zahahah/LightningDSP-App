package lightning.dsp.volumemanager

import lightning.dsp.volumemanager.backend.SystemUiHookReadinessPolicy
import lightning.dsp.volumemanager.backend.SystemUiHookTargetPolicy
import lightning.dsp.volumemanager.backend.SystemUiPanelDefaultPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiHookReadinessPolicyTest {
    @Test fun volumeHookTargetsTheMainSystemUiProcessIndependentOfPackageCallbacks() {
        assertTrue(SystemUiHookTargetPolicy.isMainProcess("com.android.systemui"))
        assertFalse(SystemUiHookTargetPolicy.isMainProcess("com.android.systemui:screenshot"))
        assertFalse(SystemUiHookTargetPolicy.isMainProcess("com.lightning.dsp"))
        assertFalse(SystemUiHookTargetPolicy.isMainProcess(null))
    }

    @Test fun readinessCanOnlyBePublishedByTheLiveSystemUiCaller() {
        assertTrue(SystemUiHookReadinessPolicy.canRegister(
            callerUid = 1000, systemUiUid = 1000, callerPid = 4321, claimedPid = 4321))
        assertFalse(SystemUiHookReadinessPolicy.canRegister(
            callerUid = 1000, systemUiUid = 1000, callerPid = 4321, claimedPid = 1234))
        assertFalse(SystemUiHookReadinessPolicy.canRegister(
            callerUid = 10001, systemUiUid = 1000, callerPid = 4321, claimedPid = 4321))
        assertFalse(SystemUiHookReadinessPolicy.canRegister(
            callerUid = 1000, systemUiUid = 1000, callerPid = 0, claimedPid = 0))
    }

    @Test fun readinessStatusIsLimitedToTheAppRootAndSystemUi() {
        assertTrue(SystemUiHookReadinessPolicy.canRead(callerUid = 0, appUid = 10001, systemUiUid = 1000))
        assertTrue(SystemUiHookReadinessPolicy.canRead(callerUid = 10001, appUid = 10001, systemUiUid = 1000))
        assertTrue(SystemUiHookReadinessPolicy.canRead(callerUid = 1000, appUid = 10001, systemUiUid = 1000))
        assertFalse(SystemUiHookReadinessPolicy.canRead(callerUid = 10002, appUid = 10001, systemUiUid = 1000))
    }

    @Test fun panelDefaultsOnOnlyForEnabledManagerAndNewLiveHookChoice() {
        assertTrue(SystemUiPanelDefaultPolicy.shouldEnable(
            volumeManagerEnabled = true, hasSavedChoice = false, hookReady = true))
        assertFalse(SystemUiPanelDefaultPolicy.shouldEnable(
            volumeManagerEnabled = false, hasSavedChoice = false, hookReady = true))
        assertFalse(SystemUiPanelDefaultPolicy.shouldEnable(
            volumeManagerEnabled = true, hasSavedChoice = false, hookReady = false))
        assertFalse(SystemUiPanelDefaultPolicy.shouldEnable(
            volumeManagerEnabled = true, hasSavedChoice = true, hookReady = true))
    }
}
