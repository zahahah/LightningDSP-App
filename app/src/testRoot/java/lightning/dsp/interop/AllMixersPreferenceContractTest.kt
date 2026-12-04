package lightning.dsp.interop

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** Resource/wiring contracts; actual availability and playback need device validation. */
class AllMixersPreferenceContractTest {
    private val app = sequenceOf(File("."), File("app"))
        .first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    private fun xml(path: String) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(File(app, path))

    private fun value(path: String, tag: String, name: String): String {
        val nodes = xml(path).getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .single { it.getAttribute("name") == name }.textContent
    }

    @Test fun fusionModeExplainsStabilityAndPerAppControlWithoutRenamingPersistentKeys() {
        assertEquals("Fusion Mode", value("src/main/res/values/strings.xml", "string", "audio_format_processing_app_mixer"))
        val summary = value("src/main/res/values/strings.xml", "string", "audio_format_processing_app_mixer_summary")
        assertTrue(summary.contains("Routes app audio through a virtual relay and applies effects"))
        assertTrue(summary.contains("lets you control effects per app"))
        assertTrue(summary.contains("most stable mode"))
        assertFalse(summary.contains("glitch"))
        assertTrue(summary.contains("may add some delay"))
        assertTrue(summary.contains("Requires root, not a mounting metamodule"))
        assertEquals("audioformat_processing_app_mixer",
            value("src/main/res/values/keys.xml", "string", "key_audioformat_processing_app_mixer"))
    }

    @Test fun processingModeSummariesDescribePerAppControlAndExpectedTradeoffs() {
        val global = value("src/main/res/values/strings.xml", "string", "audio_format_processing_global_summary")
        assertTrue(global.contains("default audio mixer"))
        assertTrue(global.contains("does not support per-app effect control"))
        assertFalse(global.contains("glitch"))

        val session = value("src/main/res/values/strings.xml", "string", "audio_format_processing_session_summary")
        assertTrue(session.startsWith("Applies effects per app"))
        assertTrue(session.contains("control effects for each app"))
        assertTrue(session.contains("glitches may occur"))
        assertTrue(session.contains("may also use more battery"))
    }

    @Test fun systemSoundsAreOffByDefaultForSessionAndFusion() {
        assertEquals("false", value("src/main/res/values/defaults.xml", "bool",
            "default_audioformat_include_system_sounds"))
        val session = File(app, "src/main/java/lightning/dsp/session/root/RootSessionDatabase.kt").readText()
        val fusion = File(app, "src/root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt").readText()
        assertTrue(session.contains("key_audioformat_include_system_sounds), false)"))
        assertTrue(fusion.contains("key_audioformat_include_system_sounds), false)"))
    }

    @Test fun audioCompatibilityIsOptInAndGroupedWithSessionReuse() {
        assertEquals("false", value("src/main/res/values/defaults.xml", "bool", "default_audioformat_aaudio_compat"))
        assertEquals("false", value("src/main/res/values/defaults.xml", "bool", "default_audioformat_aaudio_reuse_session"))
        assertEquals("Improve app compatibility", value("src/main/res/values/strings.xml", "string", "audio_format_aaudio_compat"))
        assertEquals("Requires selecting incompatible apps in Vector or LSPosed.",
            value("src/main/res/values/strings.xml", "string", "audio_format_aaudio_compat_summary"))
        val nodes = xml("src/main/res/xml/app_audio_format_preferences.xml")
            .getElementsByTagName("lightning.dsp.preference.MaterialSwitchPreference")
        val settings = (0 until nodes.length).map { nodes.item(it) as Element }
        val scanning = settings.indexOfFirst { it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_enhanced_processing" }
        val compat = settings.indexOfFirst { it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_aaudio_compat" }
        val mixer = settings.indexOfFirst { it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_processing_app_mixer_option" }
        val reuse = settings.indexOfFirst { it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_aaudio_reuse_session" }
        assertTrue(scanning >= 0)
        assertTrue(mixer >= 0)
        assertEquals(compat + 1, reuse)
        assertSame(settings[compat].parentNode, settings[reuse].parentNode)
        assertNotSame(settings[mixer].parentNode, settings[reuse].parentNode)
        assertEquals("false", settings[compat].getAttributeNS(androidNamespace, "persistent"))
        assertEquals("false", settings[reuse].getAttributeNS(androidNamespace, "persistent"))
        assertEquals("Reuse AAudio session", value("src/main/res/values/strings.xml", "string", "audio_format_aaudio_reuse_session"))
        val nativeSource = File(app, "src/main/cpp/aaudio-compat/aaudio_compat.cpp").readText()
        assertTrue(nativeSource.contains("debug.ldsp.aaudio_reuse_session"))
        assertTrue(nativeSource.contains("bool hookRequested() { return requested() || reuseSessionEnabled(); }"))
        assertTrue(nativeSource.contains("compatibilityOptIn && state.directionObserved"))
        assertTrue(nativeSource.contains("firstPinnedSession"))
        val option = File(app, "src/root/java/lightning/dsp/interop/AAudioSessionReuseOption.kt").readText()
        assertTrue(option.contains("write(requested(context))"))
        assertFalse(option.contains("if (enabled && !AAudioCompatibilityOption.requested(context))"))
        val settingsSource = File(app, "src/main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt").readText()
        assertTrue(settingsSource.contains("isVisible = isRoot() && (!globalEnabled || mixerEnabled)"))
        assertTrue(settingsSource.contains("isEnabled = isRoot() && (!globalEnabled || mixerEnabled)"))
        val cmake = File(app, "src/main/cpp/CMakeLists.txt").readText()
        // Vector calls native_init under its registry lock; reentering dlopen deadlocks.
        assertFalse(nativeSource.contains("dlopen(\"libaaudio.so\""))
        assertTrue(cmake.contains("target_link_libraries(ldsp_aaudio_compat PRIVATE log aaudio OpenSLES dl)"))
    }


    @Test fun processingOptionsHaveClearGroupsWithoutChangingTheirKeys() {
        val doc = xml("src/main/res/xml/app_audio_format_preferences.xml")
        val appNamespace = "http://schemas.android.com/apk/res-auto"
        val categories = doc.getElementsByTagName("PreferenceCategory")
        val actual = (0 until categories.length).map { categories.item(it) as Element }
            .associate { category ->
                val children = (0 until category.childNodes.length)
                    .mapNotNull { category.childNodes.item(it) as? Element }
                    .map { it.getAttributeNS(androidNamespace, "key").ifEmpty {
                        it.getAttributeNS(appNamespace, "key") } }
                category.getAttributeNS(appNamespace, "title") to children
            }
        fun assertGroup(title: String, vararg keys: String) {
            assertEquals(keys.map { "@string/$it" }, actual["@string/$title"])
        }
        assertGroup("audio_format_processing_modes_header", "key_audioformat_processing_global_option",
            "key_audioformat_processing_session_option", "key_audioformat_processing_app_mixer_option")
        assertGroup("audio_format_coverage_header", "key_audioformat_all_mixers",
            "key_audioformat_include_system_sounds", "key_audioformat_process_work_profile_audio",
            "key_audioformat_enhanced_processing",
            "key_audioformat_enhanced_processing_info")
        assertGroup("audio_format_compatibility_header", "key_audioformat_aaudio_compat",
            "key_audioformat_aaudio_reuse_session")
        assertGroup("audio_format_effect_adjustments_header", "key_output_extra_postgain")
        val source = File(app, "src/main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt").readText()
        for (representative in listOf("globalMode", "allMixers", "audioCompat", "extraPostGain")) {
            assertTrue(source.contains("$representative?.parent?.isVisible = isRoot()"))
        }
    }

    @Test fun mediaScanningDefaultsOnAndIsVisibleOnlyInSessionMode() {
        assertEquals("true", value("src/main/res/values/defaults.xml", "bool",
            "default_audioformat_enhanced_processing"))
        val source = File(app,
            "src/main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt").readText()
        assertTrue(source.contains("enhancedMode?.isVisible = isRoot() && !globalEnabled"))
        assertTrue(source.contains("val permission = requireContext().hasDumpPermission()"))
        assertTrue(source.contains("isPersistent = false"))
        val application = File(app, "src/main/java/lightning/dsp/MainApplication.kt").readText()
        assertTrue(application.contains("&& hasDumpPermission()"))
        val service = File(app, "src/main/java/lightning/dsp/service/RootAudioProcessorService.kt").readText()
        val modeChange = service.substringAfter("getString(R.string.key_audioformat_processing) -> {")
            .substringBefore("getString(R.string.key_audioformat_all_mixers)")
        assertTrue(modeChange.contains("if (!app.isGlobalMode)"))
        assertTrue(modeChange.contains("app.rootSessionDatabase.removeSession(0)"))
        assertTrue(modeChange.contains("setupEnhancedProcessing()"))
        assertTrue(modeChange.contains("sessionDumpManager?.destroy()"))
        assertTrue(modeChange.contains("if (app.isGlobalMode)"))
        assertTrue(modeChange.contains("sessionList.keys.filter { it > 0 }"))
        assertTrue(modeChange.contains("forEach(app.rootSessionDatabase::removeSession)"))
    }

    @Test fun settingHasApprovedTextAndDefaultWithoutAnInvertedDependency() {
        assertEquals("audioformat_all_mixers", value("src/main/res/values/keys.xml",
            "string", "key_audioformat_all_mixers"))
        assertEquals("true", value("src/main/res/values/defaults.xml",
            "bool", "default_audioformat_all_mixers"))
        assertEquals("Cover additional sessions", value("src/main/res/values/strings.xml",
            "string", "audio_format_all_mixers"))
        assertEquals("Covers supported audio sessions not already handled by LightningDSP.",
            value("src/main/res/values/strings.xml", "string", "audio_format_all_mixers_summary"))

        val nodes = xml("src/main/res/xml/app_audio_format_preferences.xml")
            .getElementsByTagName("lightning.dsp.preference.MaterialSwitchPreference")
        val setting = (0 until nodes.length).map { nodes.item(it) as Element }.single {
            it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_all_mixers"
        }
        assertEquals("@bool/default_audioformat_all_mixers",
            setting.getAttributeNS(androidNamespace, "defaultValue"))
        assertEquals("@string/audio_format_all_mixers", setting.getAttributeNS(androidNamespace, "title"))
        assertEquals("@string/audio_format_all_mixers_summary", setting.getAttributeNS(androidNamespace, "summary"))
        // Global's disableDependentsState=true is deliberately inverted for scanning.
        // It cannot be reused for a setting that is enabled when Global is ON.
        assertFalse(setting.hasAttributeNS(androidNamespace, "dependency"))
        assertFalse(setting.hasAttributeNS(androidNamespace, "disableDependentsState"))
        assertNotEquals("false", setting.getAttributeNS(androidNamespace, "persistent"))
    }

    @Test fun rootAvailabilityTracksGlobalWithoutOverwritingTheSavedChoice() {
        val source = File(app,
            "src/main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt").readText()
        assertTrue(source.contains("updateProcessingMode(preferences.get<Boolean>(R.string.key_audioformat_processing))"))
        assertTrue(source.contains("updateProcessingMode(globalEnabled)"))
        val helper = source.substringAfter("private fun updateProcessingMode(globalEnabled: Boolean)")
            .substringBefore("companion object")
        assertTrue(helper.contains("isVisible = isRoot()"))
        assertTrue(helper.contains("isEnabled = isRoot()"))
        val coverageSetting = helper.substringAfter("allMixers?.apply {").substringBefore("\n        }")
        assertFalse(coverageSetting.contains("isChecked"))
        assertFalse(coverageSetting.contains("preferences.set"))
        assertFalse(coverageSetting.contains("startService"))
        assertFalse(Regex("allMixers\\?*\\.isChecked\\s*=").containsMatchIn(source))
    }

    @Test fun processingModesAreNamedWithoutChangingStoredIdentity() {
        assertEquals("Global Mode", value("src/main/res/values/strings.xml",
            "string", "audio_format_processing_global"))
        assertEquals("Session Mode", value("src/main/res/values/strings.xml",
            "string", "audio_format_processing_session"))
        assertEquals("audioformat_processing", value("src/main/res/values/keys.xml",
            "string", "key_audioformat_processing"))
        val source = File(app,
            "src/main/java/lightning/dsp/fragment/settings/SettingsAudioFormatFragment.kt").readText()
        assertTrue(source.contains("setProcessingMode(newValue as Boolean)"))
        assertTrue(source.contains("setProcessingMode(!(newValue as Boolean))"))
        assertTrue(source.contains("globalMode?.isChecked = globalEnabled"))
        assertTrue(source.contains("sessionMode?.isChecked = !globalEnabled"))
        assertTrue(source.contains(".putBoolean(getString(R.string.key_audioformat_processing), globalEnabled)"))
        assertTrue(source.contains(".putBoolean(mixerKey, mixerEnabled).apply()"))
        assertTrue(source.contains("RootAudioProcessorService.updateGlobalMode"))
        assertFalse(source.contains("legacyMode"))
        val nodes = xml("src/main/res/xml/app_audio_format_preferences.xml")
            .getElementsByTagName("lightning.dsp.preference.MaterialSwitchPreference")
        val settings = (0 until nodes.length).map { nodes.item(it) as Element }
        val globalMode = settings.single {
            it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_processing_global_option"
        }
        val sessionMode = settings.single {
            it.getAttributeNS(androidNamespace, "key") == "@string/key_audioformat_processing_session_option"
        }
        assertEquals("@string/audio_format_processing_global", globalMode.getAttributeNS(androidNamespace, "title"))
        assertEquals("@string/audio_format_processing_global_summary", globalMode.getAttributeNS(androidNamespace, "summary"))
        assertEquals("@string/audio_format_processing_session", sessionMode.getAttributeNS(androidNamespace, "title"))
        assertEquals("@string/audio_format_processing_session_summary", sessionMode.getAttributeNS(androidNamespace, "summary"))
        assertEquals("false", globalMode.getAttributeNS(androidNamespace, "persistent"))
        assertEquals("false", sessionMode.getAttributeNS(androidNamespace, "persistent"))
        assertFalse(globalMode.hasAttributeNS(androidNamespace, "defaultValue"))
        assertFalse(sessionMode.hasAttributeNS(androidNamespace, "defaultValue"))
        assertEquals("false", value("src/main/res/values/defaults.xml", "bool", "default_audioformat_processing"))
        assertFalse(source.contains("R.string.audio_format_processing_legacy"))
    }
}
