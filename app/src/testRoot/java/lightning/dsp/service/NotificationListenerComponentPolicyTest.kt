package lightning.dsp.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationListenerComponentPolicyTest {
    @Test fun fusionWithoutPanelMediaControlsDoesNotKeepListenerBound() {
        assertFalse(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = true,
            isGlobalMode = false,
            isFusionMode = true,
            showMediaControls = false,
        ))
    }

    @Test fun mediaControlsKeepListenerAvailableInEveryRootMode() {
        assertTrue(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = true,
            isGlobalMode = false,
            isFusionMode = true,
            showMediaControls = true,
        ))
        assertTrue(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = true,
            isGlobalMode = true,
            isFusionMode = false,
            showMediaControls = true,
        ))
    }

    @Test fun sessionModeKeepsListenerAvailableForSessionLifecycle() {
        assertTrue(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = true,
            isGlobalMode = false,
            isFusionMode = false,
            showMediaControls = false,
        ))
    }

    @Test fun globalModeWithoutMediaControlsDoesNotKeepListenerBound() {
        assertFalse(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = true,
            isGlobalMode = true,
            isFusionMode = false,
            showMediaControls = false,
        ))
    }

    @Test fun rootlessListenerBehaviorRemainsUnchanged() {
        assertTrue(NotificationListenerComponentPolicy.shouldEnable(
            isRootBuild = false,
            isGlobalMode = true,
            isFusionMode = false,
            showMediaControls = false,
        ))
    }
}
