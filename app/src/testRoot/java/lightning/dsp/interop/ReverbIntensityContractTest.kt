package lightning.dsp.interop

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReverbIntensityContractTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/main/AndroidManifest.xml").isFile }
    private fun source(path: String) = File(app, path).readText()

    @Test fun oldProfilesKeepPresetSoundAndIntensityUsesTheExistingNamespace() {
        val base = source("src/main/java/lightning/dsp/interop/LightningDspBaseEngine.kt")
        assertTrue(base.contains("cache.get(R.string.key_reverb_intensity, 100f)"))
        assertTrue(base.contains("Constants.PREF_REVERB -> setReverb(reverbEnabled, reverbPreset, reverbIntensity)"))
        val xml = source("src/main/res/xml/dsp_reverb_preferences.xml")
        assertTrue(xml.contains("android:key=\"@string/key_reverb_intensity\""))
        assertTrue(xml.contains("android:defaultValue=\"100\""))
        assertTrue(xml.contains("app:minValue=\"0\""))
        assertTrue(xml.contains("app:maxValue=\"100\""))
        assertTrue(xml.contains("app:unit=\"%\""))
    }

    @Test fun localAndRemoteEnginesCarryTheSameNativeIntensityContract() {
        val local = source("src/main/java/lightning/dsp/interop/LightningDspLocalEngine.kt")
        val remote = source("src/main/java/lightning/dsp/interop/LightningDspRemoteEngine.kt")
        val wrapper = source("src/main/java/lightning/dsp/interop/LightningDspWrapper.kt")
        val jni = source("src/main/cpp/liblightningdsp-wrapper/LightningDspWrapper.cpp")
        assertTrue(local.contains("LightningDspWrapper.setReverb(handle, enable, preset, intensityPercent.coerceIn(0, 100))"))
        assertTrue(wrapper.contains("setReverb(self: LightningDspHandle, enable: Boolean, preset: Int, intensityPercent: Int)"))
        assertTrue(jni.contains("jint intensityPercent"))
        assertTrue(jni.contains("Reverb_SetIntensity(dsp, intensityPercent)"))
        assertTrue(remote.contains("reverbPresetState.needsPreset(endpoint, preset)"))
        assertTrue(remote.contains("if (ret) reverbPresetState.markApplied(endpoint, preset)"))
        assertTrue(remote.contains("endpoint.setParameter(129, intensityPercent.coerceIn(0, 100).toShort())"))
    }

    @Test fun vendoredDspPatchesAreReproduciblyAppliedBeforeNativeBuilds() {
        val build = source("build.gradle.kts")
        assertTrue(build.contains("applyLightningDspPatches"))
        assertTrue(build.contains("reverbIntensityPatch"))
        assertTrue(build.contains("dependsOn(applyPostGainPatch)"))
        assertTrue(File(app, "patches/reverb-intensity.patch").isFile)
        val patch = File(app, "patches/reverb-intensity.patch").readText()
        assertTrue(patch.contains("cmd == 129"))
        assertTrue(patch.contains("Reverb_SetIntensity"))
        assertFalse("Reverb patch must not duplicate the independent post-gain patch", patch.contains("JamesDSPSetPostGain"))
    }

    @Test fun bothVolumePanelsExposeTheSameSavedPercentageParameter() {
        val compose = source("src/root/java/lightning/dsp/volumemanager/ui/LightningDspVolumeCard.kt")
        val view = source("src/root/java/lightning/dsp/volumemanager/dspcard/LightningDspCardView.kt")
        for (panel in listOf(compose, view)) {
            assertTrue(panel.contains("Constants.PREF_REVERB, R.string.key_reverb_intensity, R.string.reverb_intensity, 100f, 0f, 100f"))
            assertTrue(panel.contains("\"%.0f%%\""))
        }
        assertTrue(compose.contains("R.string.ldsp_vm_effect_reverb, \"REV\", reverbParameter"))
        assertTrue(view.contains("\"reverb\" to Parameter"))
    }
}
