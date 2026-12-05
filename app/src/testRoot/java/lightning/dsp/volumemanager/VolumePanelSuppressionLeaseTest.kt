package lightning.dsp.volumemanager

import lightning.dsp.volumemanager.backend.VolumePanelSuppressionLease
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumePanelSuppressionLeaseTest {
    @Test fun systemUiHookCanQueueDuringReattachOnlyForLiveOptedInManager() {
        assertTrue(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = true, panelEnabled = true,
            bypass = false, optedIn = true, hookReady = true
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = false, active = true, panelEnabled = true,
            bypass = false, optedIn = true, hookReady = true
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = false, panelEnabled = true,
            bypass = false, optedIn = true, hookReady = true
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = true, panelEnabled = false,
            bypass = false, optedIn = true, hookReady = true
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = true, panelEnabled = true,
            bypass = false, optedIn = false, hookReady = true
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = true, panelEnabled = true,
            bypass = false, optedIn = true, hookReady = false
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressSystemUiHook(
            root = true, active = true, panelEnabled = true,
            bypass = true, optedIn = true, hookReady = true
        ))
    }

    @Test fun genericControllerReplacesStockPanelForEitherReadyRootSurfaceWithoutHookOptIn() {
        assertTrue(VolumePanelSuppressionLease.shouldSuppressController(
            active = true, panelEnabled = true, overlayReady = true, controllerReady = true,
            bypass = false
        ))
        // The readiness input is supplied by either the live SystemUI surface or overlay permission.
        assertFalse(VolumePanelSuppressionLease.shouldSuppressController(
            active = true, panelEnabled = true, overlayReady = false, controllerReady = true,
            bypass = false
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressController(
            active = true, panelEnabled = true, overlayReady = true, controllerReady = false,
            bypass = false
        ))
        assertFalse(VolumePanelSuppressionLease.shouldSuppressController(
            active = true, panelEnabled = true, overlayReady = true, controllerReady = true,
            bypass = true
        ))
    }

    @Test fun rootOverlayReadinessDoesNotDependOnTheSystemUiSurfaceLease() {
        assertTrue(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = false, reportedReady = true,
            surfaceReadyUntil = 0L, uptimeMillis = 10_000L
        ))
        assertFalse(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = false, reportedReady = false,
            surfaceReadyUntil = 0L, uptimeMillis = 10_000L
        ))
        assertTrue(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = true, reportedReady = true,
            surfaceReadyUntil = 0L, uptimeMillis = 10_000L, rootFallbackReady = true
        ))
    }

    @Test fun systemUiSurfaceReadinessStillRequiresItsBoundedLease() {
        assertTrue(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = true, reportedReady = true,
            surfaceReadyUntil = 15_000L, uptimeMillis = 10_000L
        ))
        assertFalse(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = true, reportedReady = true,
            surfaceReadyUntil = 0L, uptimeMillis = 10_000L
        ))
        assertFalse(VolumePanelSuppressionLease.isPanelSurfaceReady(
            systemUiHookOptedIn = true, reportedReady = true,
            surfaceReadyUntil = 15_000L, uptimeMillis = 15_001L
        ))
    }

    @Test fun rootManagerTreatsOverlayPermissionAsTheNoHookSurface() {
        val manager = sequenceOf(File("."), File("app"))
            .first { File(it, "src/root/java/lightning/dsp/volumemanager/backend/LightningDspVolumeManager.kt").isFile }
            .resolve("src/root/java/lightning/dsp/volumemanager/backend/LightningDspVolumeManager.kt")
            .readText()
        assertTrue(manager.contains(".put(\"panel_root_fallback_ready\", rootPanelFallbackReady)"))
        assertTrue(manager.contains("surfaceReadyUntil > SystemClock.uptimeMillis()"))
        assertTrue(manager.contains("||\n                    rootPanelFallbackReady"))
    }

    @Test fun enabledLeaseUsesMonotonicRefreshTimestamp() {
        assertEquals("12000", VolumePanelSuppressionLease.propertyValue(true, 12_000L))
        assertEquals("0", VolumePanelSuppressionLease.propertyValue(false, 12_000L))
        assertEquals("0", VolumePanelSuppressionLease.propertyValue(true, 0L))
    }

    @Test fun suppressionExpiresWhenRootBridgeStopsRenewingLease() {
        assertTrue(VolumePanelSuppressionLease.isActive("12000", 18_000L))
        assertFalse(VolumePanelSuppressionLease.isActive("12000", 18_001L))
        assertFalse(VolumePanelSuppressionLease.isActive("12000", 11_999L))
        assertFalse(VolumePanelSuppressionLease.isActive("0", 12_000L))
        assertFalse(VolumePanelSuppressionLease.isActive("bad", 12_000L))
        assertFalse(VolumePanelSuppressionLease.isActive(null, 12_000L))
    }
}
