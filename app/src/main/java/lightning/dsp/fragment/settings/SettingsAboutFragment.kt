package lightning.dsp.fragment.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import lightning.dsp.BuildConfig
import lightning.dsp.R
import lightning.dsp.model.Translator
import lightning.dsp.utils.isPlugin
import lightning.dsp.utils.isRoot
import java.util.Locale


class SettingsAboutFragment : SettingsBaseFragment() {

    private val version by lazy { findPreference<Preference>(getString(R.string.key_credits_version)) }
    private val buildInfo by lazy { findPreference<Preference>(getString(R.string.key_credits_build_info)) }
    private val googlePlay by lazy { findPreference<Preference>(getString(R.string.key_credits_google_play)) }
    private val selfCheckUpdates by lazy { findPreference<Preference>(getString(R.string.key_credits_check_update)) }
    private val translatorsGroup by lazy { findPreference<PreferenceGroup>(getString(R.string.key_translators)) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.app_about_preferences, rootKey)

        version?.summary = BuildConfig.VERSION_NAME
        buildInfo?.isVisible = BuildConfig.DEBUG || BuildConfig.PREVIEW || isPlugin()
        val type = if(BuildConfig.PREVIEW)
            "Preview"
        else if(BuildConfig.DEBUG)
            "Debug"
        else
            "Release"

        buildInfo?.summary = "$type build (${BuildConfig.FLAVOR_dependencies}) @${BuildConfig.COMMIT_SHA} (compiled at ${BuildConfig.BUILD_TIME})"

        googlePlay?.isVisible = !isRoot()
        selfCheckUpdates?.isVisible = isRoot()

        val context = requireContext()
        val translators = Translator.readLanguageMap(context)
        val lightningLocales = resources.getStringArray(R.array.lightningdsp_translation_locales).toSet()

        (translators.keys + lightningLocales).forEach { cc ->
            val credits = translators[cc].orEmpty().map {
                it.name to Uri.parse("https://crowdin.com/profile/${it.username}")
            } + if (cc in lightningLocales) {
                listOf(getString(R.string.credits_lightning_zahah) to Uri.parse("https://github.com/zahahah"))
            } else {
                emptyList()
            }
            translatorsGroup?.addPreference(Preference(requireContext()).apply {
                val language = Locale.forLanguageTag(cc).getDisplayLanguage(requireContext().resources.configuration.locales[0])
                val region = Locale.forLanguageTag(cc).getDisplayCountry(requireContext().resources.configuration.locales[0])

                isIconSpaceReserved = false
                title = if(region.isNullOrBlank()) language else "$language ($region)"
                summary = credits.joinToString(", ") { it.first }

                setOnPreferenceClickListener {
                    if(credits.size == 1)
                        startActivity(Intent(Intent.ACTION_VIEW, credits[0].second))
                    else {
                        this@SettingsAboutFragment.context?.let { ctx ->
                            MaterialAlertDialogBuilder(ctx)
                                .setItems(credits.map { it.first }.toTypedArray()) { dialogInterface, i ->
                                    startActivity(Intent(Intent.ACTION_VIEW, credits[i].second))
                                    dialogInterface.dismiss()
                                }
                                .setTitle(title)
                                .setNegativeButton(getString(android.R.string.cancel)){ _, _ -> }
                                .create()
                                .show()
                        }
                    }
                    true
                }
            })
        }
    }

    companion object {
        fun newInstance(): SettingsAboutFragment {
            return SettingsAboutFragment()
        }
    }
}
