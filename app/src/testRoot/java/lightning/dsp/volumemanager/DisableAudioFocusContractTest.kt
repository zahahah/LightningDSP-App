package lightning.dsp.volumemanager

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Static guardrails; actual Xposed activation needs device verification. */
class DisableAudioFocusContractTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/root/AndroidManifest.xml").isFile }

    @Test fun hookIsRootOnlyAndScopedToFramework() {
        val manifest = File(app, "src/root/AndroidManifest.xml").readText()
        val modernScope = File(app, "src/xposedModern/resources/META-INF/xposed/scope.list").readText()
        val hook = File(app, "src/root/java/lightning/dsp/volumemanager/focus/DisableAudioFocusHook.java").readText()
        assertTrue(manifest.contains("android:name=\"xposedscope\" android:value=\"android;com.android.systemui\""))
        assertTrue(modernScope.lineSequence().map(String::trim).any { it == "system" })
        assertTrue(hook.contains("public static void install(HookBackend backend, String packageName, ClassLoader loader)"))
        assertTrue(hook.contains("DisableAudioFocusTarget.isFrameworkPackage(packageName)"))
        assertTrue(hook.contains("backend.before(method, HookBackend.DEFAULT_PRIORITY"))
        assertFalse(hook.contains("de.robv.android.xposed"))
        val target = File(app, "src/root/java/lightning/dsp/volumemanager/focus/DisableAudioFocusTarget.kt").readText()
        assertTrue(target.contains("packageName == \"android\" || packageName == \"system\""))
        assertTrue(hook.contains("USAGE_VOICE_COMMUNICATION"))
        assertTrue(hook.contains("for (Object argument : param.args)"))
        assertTrue(hook.contains("argument instanceof AudioAttributes"))
        assertFalse(hook.contains("param.args[0] instanceof AudioAttributes"))
        assertTrue(hook.contains("param.setResult(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)"))
    }

    @Test fun preferenceDefaultsOffAndRootWriteIsVerified() {
        val option = File(app, "src/root/java/lightning/dsp/volumemanager/focus/DisableAudioFocusOption.kt").readText()
        val hook = File(app, "src/root/java/lightning/dsp/volumemanager/focus/DisableAudioFocusHook.java").readText()
        assertTrue(option.contains("getBoolean(KEY, false)"))
        assertTrue(option.contains("RootShellImpl.hasRootShell()"))
        assertTrue(option.contains("fun canConfigure(): Boolean = RootShellImpl.hasRootShell()"))
        assertTrue(option.contains("result.out.lastOrNull()?.trim() != value"))
        assertTrue(option.contains("marker == server"))
        assertTrue(option.contains("if (!canConfigure()) return false"))
        assertFalse(option.substringAfter("fun set(context: Context, enabled: Boolean)")
            .substringBefore("fun restore(context: Context)").contains("if (!available())"))
        assertTrue(option.contains("debug.lightningdsp.disable_audio_focus"))
        assertTrue(hook.contains("debug.lightningdsp.disable_audio_focus"))
        assertTrue(hook.contains("debug.lightningdsp.audio_focus_hook_pid"))
        assertTrue(hook.contains("HookPlatform.propertyBoolean(PROPERTY, false)"))
        assertTrue(hook.contains("HookPlatform.setProperty(READY, Integer.toString(android.os.Process.myPid()))"))
        assertTrue(hook.contains("if (!Integer.toString(android.os.Process.myPid()).equals(readyPid))"))
        val settings = File(app, "src/root/java/lightning/dsp/volumemanager/ui/LightningDspVolumeManagerActivity.kt").readText()
        assertTrue(settings.contains("val available = DisableAudioFocusOption.available()"))
        assertTrue(settings.contains("audioFocusSwitch.isEnabled = rootAvailable"))
        assertTrue(settings.contains("audioFocusSwitch.isChecked = requested"))
        assertTrue(settings.contains("audioFocusStatus.visibility = if (active) View.GONE else View.VISIBLE"))
        assertTrue(settings.contains("audioFocusStatus.visibility = if (success && checked && hookAvailable) View.GONE else View.VISIBLE"))
        assertTrue(settings.contains("TempRootHookRecovery.requestSoftRebootForHookActivation()"))
        assertTrue(settings.contains("audioFocusSoftRebootButton.visibility = if (rootAvailable && requested && !hookAvailable)"))
        assertTrue(settings.contains("R.string.ldsp_vm_audio_focus_soft_reboot_confirm"))
    }

    @Test fun workProfileVisibilityFollowsMediaControlsSetting() {
        val settings = File(app,
            "src/root/java/lightning/dsp/volumemanager/ui/LightningDspVolumeManagerActivity.kt").readText()
        assertTrue(settings.indexOf("setText(R.string.ldsp_vm_media_play_pause_summary)") <
            settings.indexOf("setText(R.string.ldsp_vm_show_work_profile_apps)"))
    }
}
