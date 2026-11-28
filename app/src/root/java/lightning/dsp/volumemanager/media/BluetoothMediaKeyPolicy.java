package lightning.dsp.volumemanager.media;

import android.view.KeyEvent;

/** Restricts the optional media-key workaround to the observed Bluetooth pause event. */
public final class BluetoothMediaKeyPolicy {
    public static final String BLUETOOTH_PACKAGE = "com.google.android.bluetooth";
    private static final String AOSP_BLUETOOTH_PACKAGE = "com.android.bluetooth";

    private BluetoothMediaKeyPolicy() {}

    public static boolean shouldNormalize(boolean enabled, String callerPackage, int keyCode) {
        return enabled && (BLUETOOTH_PACKAGE.equals(callerPackage)
                || AOSP_BLUETOOTH_PACKAGE.equals(callerPackage))
                && keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE;
    }
}
