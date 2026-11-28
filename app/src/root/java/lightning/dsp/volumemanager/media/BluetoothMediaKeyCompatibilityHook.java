package lightning.dsp.volumemanager.media;

import android.view.KeyEvent;
import java.lang.reflect.Method;
import lightning.dsp.utils.logging.DiagnosticMode;
import lightning.dsp.volumemanager.focus.DisableAudioFocusTarget;
import lightning.dsp.xposed.HookBackend;
import lightning.dsp.xposed.HookPlatform;

/** Optional system_server normalization for Bluetooth devices that report a toggle as PAUSE. */
public final class BluetoothMediaKeyCompatibilityHook {
    private static final String PROPERTY = "debug.lightningdsp.bluetooth_media_toggle";
    private static final String READY = "debug.lightningdsp.bluetooth_media_toggle_hook_pid";

    private BluetoothMediaKeyCompatibilityHook() {}

    public static void install(HookBackend backend, String packageName, ClassLoader loader) {
        if (!DisableAudioFocusTarget.isFrameworkPackage(packageName)) return;
        Class<?> service = HookPlatform.findClassIfExists(
                "com.android.server.media.MediaSessionService", loader);
        if (service == null) {
            HookPlatform.log("Bluetooth media-key compatibility: MediaSessionService unavailable");
            return;
        }

        int hooks = 0;
        try {
            for (Method method : service.getDeclaredMethods()) {
                if (!isMediaKeyDispatchMethod(method)) continue;
                backend.before(method, HookBackend.DEFAULT_PRIORITY, call -> normalize(call.args));
                hooks++;
            }
            if (hooks == 0) {
                HookPlatform.log("Bluetooth media-key compatibility: dispatch signature unavailable");
                return;
            }
            String pid = Integer.toString(android.os.Process.myPid());
            HookPlatform.setProperty(READY, pid);
            if (!pid.equals(HookPlatform.property(READY, ""))) {
                HookPlatform.log("Bluetooth media-key compatibility: readiness receipt rejected");
                return;
            }
            if (DiagnosticMode.isEnabled())
                HookPlatform.log("Bluetooth media-key compatibility hook ready pid=" + pid + " methods=" + hooks);
        } catch (Throwable error) {
            HookPlatform.log("Bluetooth media-key compatibility: hook setup failed");
            if (DiagnosticMode.isEnabled()) HookPlatform.log(error);
        }
    }

    private static boolean isMediaKeyDispatchMethod(Method method) {
        if (!"dispatchMediaKeyEvent".equals(method.getName())) return false;
        Class<?>[] types = method.getParameterTypes();
        return types.length == 4 && types[0] == String.class && types[1] == boolean.class
                && types[2] == KeyEvent.class && types[3] == boolean.class;
    }

    private static void normalize(Object[] args) {
        try {
            if (args == null || args.length != 4 || !(args[0] instanceof String)
                    || !(args[2] instanceof KeyEvent)
                    || !HookPlatform.propertyBoolean(PROPERTY, false)) return;
            String callerPackage = (String) args[0];
            KeyEvent original = (KeyEvent) args[2];
            if (!BluetoothMediaKeyPolicy.shouldNormalize(
                    true, callerPackage, original.getKeyCode())) return;

            args[2] = new KeyEvent(original.getDownTime(), original.getEventTime(),
                    original.getAction(), KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    original.getRepeatCount(), original.getMetaState(), original.getDeviceId(),
                    original.getScanCode(), original.getFlags(), original.getSource());
            if (DiagnosticMode.isEnabled())
                HookPlatform.log("Normalized Bluetooth MEDIA_PAUSE to MEDIA_PLAY_PAUSE");
        } catch (Throwable error) {
            // Preserve Android's original media dispatch if a runtime/API differs.
            if (DiagnosticMode.isEnabled()) HookPlatform.log(error);
        }
    }
}
