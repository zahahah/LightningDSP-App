package lightning.dsp.fragment.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lightning.dsp.R
import lightning.dsp.activity.OnboardingActivity
import lightning.dsp.interop.BenchmarkManager
import lightning.dsp.interop.AAudioCompatibilityOption
import lightning.dsp.interop.AAudioSessionReuseOption
import lightning.dsp.interop.AAudioCompatibilityResult
import lightning.dsp.interop.PostGainRangePolicy
import lightning.dsp.preference.MaterialSeekbarPreference
import lightning.dsp.preference.MaterialSwitchPreference
import lightning.dsp.service.RootAudioProcessorService
import lightning.dsp.utils.Constants
import lightning.dsp.utils.extensions.ContextExtensions.requestIgnoreBatteryOptimizations
import lightning.dsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import lightning.dsp.utils.extensions.ContextExtensions.showAlert
import lightning.dsp.utils.extensions.ContextExtensions.toast
import lightning.dsp.utils.extensions.PermissionExtensions.hasDumpPermission
import lightning.dsp.utils.isRoot
import lightning.dsp.utils.isRootless
import lightning.dsp.utils.preferences.Preferences
import lightning.dsp.utils.WorkProfileAppsPolicy
import org.koin.android.ext.android.inject
import timber.log.Timber

class SettingsAudioFormatFragment : SettingsBaseFragment() {

    private val encoding by lazy { findPreference<ListPreference>(getString(R.string.key_audioformat_encoding)) }
    private val bufferSize by lazy { findPreference<MaterialSeekbarPreference>(getString(R.string.key_audioformat_buffersize)) }
    private val globalMode by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing_global_option))
    }
    private val sessionMode by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing_session_option))
    }
    private val fusionModeMode by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing_app_mixer_option))
    }
    private val includeSystemSounds by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_include_system_sounds))
    }
    private val processWorkProfileAudio by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_process_work_profile_audio))
    }
    private val fusionOptions by lazy {
        findPreference<PreferenceCategory>(getString(R.string.key_audioformat_fusion_options))
    }
    private val fusionStabilityMode by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_fusion_stability_mode))
    }
    private val fusionMediaKeyToggle by lazy {
        findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_fusion_media_key_toggle))
    }
    private val allMixers by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_all_mixers)) }
    private val enhancedMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_enhanced_processing)) }
    private val audioCompat by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_aaudio_compat)) }
    private val aaudioSessionReuse by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_aaudio_reuse_session)) }
    private val enhancedModeInfo by lazy { findPreference<Preference>(getString(R.string.key_audioformat_enhanced_processing_info)) }
    private val benchmark by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_optimization_benchmark)) }
    private val benchmarkRefresh by lazy { findPreference<Preference>(getString(R.string.key_audioformat_optimization_refresh)) }
    private val extraPostGain by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_output_extra_postgain)) }

    private val preferences: Preferences.App by inject()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_audio_format_preferences, rootKey)
        updateProcessingMode(preferences.get<Boolean>(R.string.key_audioformat_processing))
        updateProcessWorkProfileAudio()
        processWorkProfileAudio?.setOnPreferenceChangeListener { _, newValue ->
            val context = requireContext()
            context.getSharedPreferences("lightningdsp_volume_panel", Context.MODE_PRIVATE)
                .edit().putBoolean("process_work_profile_audio", newValue as Boolean).apply()
            context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
            true
        }

        audioCompat?.apply {
            val compatContext = requireContext().applicationContext
            isVisible = isRoot()
            isChecked = AAudioCompatibilityOption.requested(compatContext)
            if (isRoot()) {
                isEnabled = false
                lifecycleScope.launch {
                    val actual = withContext(Dispatchers.IO) { AAudioCompatibilityOption.actual() }
                    val requested = AAudioCompatibilityOption.requested(compatContext)
                if (actual != null && actual == requested) {
                    isEnabled = true
                }
                    else {
                        if (actual != null) isChecked = actual
                        setSummary(R.string.audio_format_aaudio_compat_unknown)
                    }
                }
            }
            setOnPreferenceChangeListener { preference, newValue ->
                val enabled = newValue as Boolean
                val appContext = requireContext().applicationContext
                preference.isEnabled = false
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        AAudioCompatibilityOption.set(appContext, enabled)
                    }
                    when (result) {
                        AAudioCompatibilityResult.APPLIED -> {
                            preference.isEnabled = true
                            (preference as MaterialSwitchPreference).isChecked = enabled
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_compat_restart)
                        }
                        AAudioCompatibilityResult.FAILED -> {
                            preference.isEnabled = true
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_compat_failed)
                        }
                        AAudioCompatibilityResult.UNKNOWN -> {
                            preference.setSummary(R.string.audio_format_aaudio_compat_unknown)
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_compat_unknown)
                        }
                    }
                }
                false
            }
        }

        aaudioSessionReuse?.apply {
            val compatContext = requireContext().applicationContext
            val initialGlobalMode = preferences.get<Boolean>(R.string.key_audioformat_processing)
            val initialMixerMode = preferences.preferences.getBoolean(
                getString(R.string.key_audioformat_processing_app_mixer), false)
            isVisible = isRoot() && (!initialGlobalMode || initialMixerMode)
            isChecked = AAudioSessionReuseOption.requested(compatContext)
            isEnabled = isRoot()
            if (isRoot()) {
                isEnabled = false
                lifecycleScope.launch {
                    val actual = withContext(Dispatchers.IO) { AAudioSessionReuseOption.actual() }
                    val expected = AAudioSessionReuseOption.requested(compatContext)
                    if (actual != null && actual == expected) {
                        isEnabled = true
                    } else {
                        if (actual != null) isChecked = actual
                        setSummary(R.string.audio_format_aaudio_compat_unknown)
                    }
                }
            }
            setOnPreferenceChangeListener { preference, newValue ->
                val enabled = newValue as Boolean
                val appContext = requireContext().applicationContext
                preference.isEnabled = false
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        AAudioSessionReuseOption.set(appContext, enabled)
                    }
                    when (result) {
                        AAudioCompatibilityResult.APPLIED -> {
                            preference.isEnabled = true
                            (preference as MaterialSwitchPreference).isChecked = enabled
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_reuse_session_restart)
                        }
                        AAudioCompatibilityResult.FAILED -> {
                            preference.isEnabled = true
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_compat_failed)
                        }
                        AAudioCompatibilityResult.UNKNOWN -> {
                            preference.setSummary(R.string.audio_format_aaudio_compat_unknown)
                            if (isAdded) requireContext().toast(R.string.audio_format_aaudio_compat_unknown)
                        }
                    }
                }
                false
            }
        }

        extraPostGain?.apply {
            isVisible = isRoot()
            isChecked = requireContext()
                .getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE)
                .getBoolean(getString(R.string.key_output_extra_postgain), PostGainRangePolicy.DEFAULT_EXTENDED)
            setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                val outputPreferences = requireContext()
                    .getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE)
                val key = getString(R.string.key_output_extra_postgain)
                val storedGain = outputPreferences.getFloat(getString(R.string.key_output_postgain), 0f)
                val currentExtended = outputPreferences.getBoolean(key, PostGainRangePolicy.DEFAULT_EXTENDED)
                val boundedGain = PostGainRangePolicy.onToggle(storedGain, currentExtended, enabled)
                outputPreferences.edit()
                    .putBoolean(key, enabled)
                    .putFloat(getString(R.string.key_output_postgain), boundedGain)
                    .apply()
                true
            }
        }

        // Root: Hide audio format & benchmark category
        encoding?.parent?.isVisible = isRootless()
        benchmark?.parent?.isVisible = !isRoot()

        // Rootless: Hide all root-only audio processing groups
        globalMode?.parent?.isVisible = isRoot()
        allMixers?.parent?.isVisible = isRoot()
        audioCompat?.parent?.isVisible = isRoot()
        extraPostGain?.parent?.isVisible = isRoot()
        globalMode?.setOnPreferenceChangeListener { _, newValue ->
            setProcessingMode(newValue as Boolean)
            false
        }
        sessionMode?.setOnPreferenceChangeListener { _, newValue ->
            setProcessingMode(!(newValue as Boolean))
            false
        }
        fusionModeMode?.setOnPreferenceChangeListener { _, newValue ->
            setProcessingMode(globalEnabled = false, mixerEnabled = newValue as Boolean)
            false
        }
        enhancedMode?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue as Boolean) {
                // Check DUMP permissions
                if(!requireContext().hasDumpPermission()) {
                    Timber.i("Launching enhanced processing onboarding")

                    Intent(requireContext(), OnboardingActivity::class.java).let {
                        it.putExtra(OnboardingActivity.EXTRA_ROOT_SETUP_DUMP_PERM, true)
                        startActivity(it)
                    }
                    return@setOnPreferenceChangeListener false
                }

                RootAudioProcessorService.startServiceEnhanced(requireContext())
            }
            else {
                requireContext().toast(R.string.audio_format_media_apps_need_restart)
                RootAudioProcessorService.stopService(requireContext())
            }
            true
        }
        enhancedModeInfo?.setOnPreferenceClickListener {
            context?.showAlert(
                R.string.audio_format_enhanced_processing_info_title,
                R.string.audio_format_enhanced_processing_info_content
            )
            true
        }

        fun runBenchmark() = context?.let { ctx ->
            BenchmarkManager.runBenchmarks(ctx) {
                CoroutineScope(Dispatchers.Main).launch {
                    benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
                }
            }
        }

        benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
        benchmark?.setOnPreferenceChangeListener { _, newValue ->
            if(newValue as Boolean)
                runBenchmark()
            else
                BenchmarkManager.clearBenchmarks()
            true
        }
        benchmarkRefresh?.setOnPreferenceClickListener {
            runBenchmark()
            true
        }

        bufferSize?.setDefaultValue(preferences.getDefault<Float>(R.string.key_audioformat_buffersize))
        bufferSize?.setOnPreferenceChangeListener { _, newValue ->
            if((newValue as Float) <= 1024){
                requireContext().toast(R.string.audio_format_buffer_size_warning_low_value, false)
            }
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            true
        }
        encoding?.setOnPreferenceChangeListener { _, _ ->
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            true
        }
    }

    override fun onResume() {
        super.onResume()
        updateProcessingMode(preferences.get<Boolean>(R.string.key_audioformat_processing))
        updateProcessWorkProfileAudio()
    }

    private fun updateProcessWorkProfileAudio() {
        val preference = processWorkProfileAudio ?: return
        preference.isVisible = isRoot() && WorkProfileAppsPolicy.hasAccessibleWorkProfile(requireContext())
        if (!preference.isVisible) return
        val panelPreferences = requireContext()
            .getSharedPreferences("lightningdsp_volume_panel", Context.MODE_PRIVATE)
        preference.isChecked = panelPreferences.getBoolean("process_work_profile_audio", true)
    }

    private fun updateProcessingMode(globalEnabled: Boolean) {
        val mixerEnabled = preferences.preferences.getBoolean(getString(R.string.key_audioformat_processing_app_mixer), false)
        globalMode?.isChecked = globalEnabled && !mixerEnabled
        sessionMode?.isChecked = !globalEnabled && !mixerEnabled
        fusionModeMode?.isChecked = mixerEnabled
        fusionOptions?.isVisible = isRoot() && mixerEnabled
        fusionStabilityMode?.isVisible = isRoot() && mixerEnabled
        fusionStabilityMode?.isEnabled = isRoot() && mixerEnabled
        fusionMediaKeyToggle?.isVisible = isRoot() && mixerEnabled
        fusionMediaKeyToggle?.isEnabled = isRoot() && mixerEnabled
        includeSystemSounds?.apply {
            isVisible = isRoot() && (!globalEnabled || mixerEnabled)
            isEnabled = isRoot() && (!globalEnabled || mixerEnabled)
            isChecked = preferences.preferences.getBoolean(
                getString(R.string.key_audioformat_include_system_sounds), false)
        }
        audioCompat?.apply {
            isVisible = isRoot() && !mixerEnabled
            isEnabled = isRoot() && !mixerEnabled
        }
        aaudioSessionReuse?.apply {
            // Session reuse is independent from the compatibility-mode toggle;
            // it is supported for scoped AAudio apps in Session and Fusion Mode modes.
            isVisible = isRoot() && (!globalEnabled || mixerEnabled)
            isEnabled = isRoot() && (!globalEnabled || mixerEnabled)
        }
        enhancedMode?.isVisible = isRoot() && !globalEnabled && !mixerEnabled
        enhancedModeInfo?.isVisible = isRoot() && !globalEnabled && !mixerEnabled
        if (isRoot() && !globalEnabled && !mixerEnabled) enhancedMode?.apply {
            val permission = requireContext().hasDumpPermission()
            // Display unavailability without changing the user's saved preference.
            isPersistent = false
            isChecked = permission && preferences.get<Boolean>(R.string.key_audioformat_enhanced_processing)
            isPersistent = true
            summaryOff = getString(if (permission) R.string.audio_format_enhanced_processing_off
                else R.string.enhanced_processing_missing_perm)
        }
        allMixers?.apply {
            // Coverage supplements outputs in Global Mode and unreported sessions
            // in Session Mode; the stored opt-in remains shared between the modes.
            isVisible = isRoot()
            isEnabled = isRoot() && !mixerEnabled
        }
    }

    private fun setProcessingMode(globalEnabled: Boolean, mixerEnabled: Boolean = false) {
        // Explicit mode selection supersedes a pending first-run recommendation.
        val edit = preferences.preferences.edit()
            .remove(lightning.dsp.utils.preferences.RootExperienceDefaults.INITIAL_MODE_PENDING)
        val previousMode = preferences.get<Boolean>(R.string.key_audioformat_processing)
        val mixerKey = getString(R.string.key_audioformat_processing_app_mixer)
        val previousMixer = preferences.preferences.getBoolean(mixerKey, false)
        if (previousMode != globalEnabled || previousMixer != mixerEnabled) {
            edit
                .putBoolean(getString(R.string.key_audioformat_processing), globalEnabled)
                .putBoolean(mixerKey, mixerEnabled).apply()
            if (!globalEnabled) requireContext().requestIgnoreBatteryOptimizations()
            if (mixerEnabled || (previousMixer && !globalEnabled))
                RootAudioProcessorService.startServiceEnhanced(requireContext())
            else RootAudioProcessorService.updateGlobalMode(requireContext(), globalEnabled)
        } else edit.apply()
        updateProcessingMode(globalEnabled)
    }

    companion object {
        fun newInstance(): SettingsAudioFormatFragment {
            return SettingsAudioFormatFragment()
        }
    }
}
