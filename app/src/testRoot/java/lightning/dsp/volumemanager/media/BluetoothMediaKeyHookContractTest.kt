package lightning.dsp.volumemanager.media

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothMediaKeyHookContractTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/root/AndroidManifest.xml").isFile }

    @Test fun hookIsSystemFrameworkScopedAndInstalledByBothTransports() {
        val manifest = File(app, "src/root/AndroidManifest.xml").readText()
        val legacy = File(app, "src/xposedLegacy/java/lightning/dsp/xposed/LegacyHookModule.java").readText()
        val modern = File(app, "src/xposedModern/java/lightning/dsp/xposed/ModernHookModule.java").readText()
        val hook = File(app,
            "src/root/java/lightning/dsp/volumemanager/media/BluetoothMediaKeyCompatibilityHook.java").readText()

        assertTrue(manifest.contains("android:name=\"xposedscope\" android:value=\"android;com.android.systemui\""))
        assertTrue(legacy.contains("BluetoothMediaKeyCompatibilityHook.install(this, info.packageName, info.classLoader)"))
        assertTrue(modern.contains("BluetoothMediaKeyCompatibilityHook.install(this, \"android\", param.getClassLoader())"))
        assertTrue(hook.contains("DisableAudioFocusTarget.isFrameworkPackage(packageName)"))
        assertTrue(hook.contains("com.android.server.media.MediaSessionService"))
        assertTrue(hook.contains("\"dispatchMediaKeyEvent\""))
        assertTrue(hook.contains("KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE"))
        assertTrue(hook.contains("HookPlatform.propertyBoolean(PROPERTY, false)"))
    }

    @Test fun preferenceIsOffByDefaultAndRequiresLiveHookOnlyToEnable() {
        val option = File(app,
            "src/root/java/lightning/dsp/volumemanager/media/BluetoothMediaKeyOption.kt").readText()
        val lifecycle = File(app, "src/root/java/lightning/dsp/flavor/VolumeManagerLifecycle.kt").readText()
        val backup = File(app,
            "src/root/java/lightning/dsp/volumemanager/backup/VolumeManagerBackupSettings.kt").readText()

        assertTrue(option.contains("getBoolean(KEY, false)"))
        assertTrue(option.contains("fun canConfigure(): Boolean = RootShellImpl.hasRootShell()"))
        assertTrue(option.contains("(enabled && !available())"))
        assertTrue(lifecycle.contains("BluetoothMediaKeyOption.restore(appContext)"))
        assertTrue(backup.contains("\"bluetooth_media_toggle\""))
    }
}
