package lightning.dsp.volumemanager.backend

import android.os.Build

/** Some playback accessors are package-private, even when running under UID 0. */
internal object PlaybackPlatformAccess {
    /** Exempt only AudioPlaybackConfiguration so Fusion can identify source UIDs and states. */
    fun allowAudioPlaybackConfigurationIntrospection() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val runtimeClass = Class.forName("dalvik.system.VMRuntime")
        val runtime = runtimeClass.getDeclaredMethod("getRuntime").invoke(null)
        runtimeClass.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            .invoke(runtime, arrayOf("Landroid/media/AudioPlaybackConfiguration;"))
    }

    fun invokeNoArg(receiver: Any, name: String): Any? = receiver.javaClass
        .getDeclaredMethod(name).apply { isAccessible = true }.invoke(receiver)
}
