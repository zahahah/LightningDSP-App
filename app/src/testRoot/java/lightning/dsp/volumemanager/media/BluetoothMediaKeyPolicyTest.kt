package lightning.dsp.volumemanager.media

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothMediaKeyPolicyTest {
    @Test fun convertsOnlyBluetoothPauseWhenExplicitlyEnabled() {
        assertTrue(BluetoothMediaKeyPolicy.shouldNormalize(
            true, BluetoothMediaKeyPolicy.BLUETOOTH_PACKAGE, KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertTrue(BluetoothMediaKeyPolicy.shouldNormalize(
            true, "com.android.bluetooth", KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    @Test fun remainsDisabledByDefaultAndIgnoresOtherSourcesAndKeys() {
        assertFalse(BluetoothMediaKeyPolicy.shouldNormalize(
            false, BluetoothMediaKeyPolicy.BLUETOOTH_PACKAGE, KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertFalse(BluetoothMediaKeyPolicy.shouldNormalize(
            true, "com.android.systemui", KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertFalse(BluetoothMediaKeyPolicy.shouldNormalize(
            true, BluetoothMediaKeyPolicy.BLUETOOTH_PACKAGE, KeyEvent.KEYCODE_MEDIA_PLAY))
        assertFalse(BluetoothMediaKeyPolicy.shouldNormalize(
            true, null, KeyEvent.KEYCODE_MEDIA_PAUSE))
    }
}
