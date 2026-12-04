package lightning.dsp.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import lightning.dsp.activity.MainActivity
import lightning.dsp.flavor.RootShellImpl
import lightning.dsp.R
import lightning.dsp.databinding.FragmentLibraryLoadErrorBinding
import lightning.dsp.utils.extensions.ContextExtensions.openPlayStoreApp
import lightning.dsp.utils.extensions.ContextExtensions.toast

class LibraryLoadErrorFragment : Fragment() {
    private lateinit var binding: FragmentLibraryLoadErrorBinding

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentLibraryLoadErrorBinding.inflate(layoutInflater, container, false)
        val missingMetamodule = arguments?.getBoolean(ARG_MISSING_METAMODULE) == true
        binding.retryButton.isVisible = !missingMetamodule
        binding.useFusionButton.isVisible = missingMetamodule
        if (missingMetamodule) {
            binding.availabilityTitle.setText(R.string.load_fail_metamodule_title)
            binding.installationNotice.titleText = getString(R.string.load_fail_metamodule_card_title)
            binding.installationNotice.bodyText = getString(R.string.load_fail_metamodule_body)
        }
        binding.useFusionButton.setOnClickListener {
            (activity as? MainActivity)?.useFusionModeFromAvailabilityWarning()
        }
        binding.rootlessNotice.setOnClickListener {
            requireContext().openPlayStoreApp("me.timschneeberger.rootlessjamesdsp")
        }
        binding.retryButton.setOnClickListener {
            binding.retryButton.isEnabled = false
            RootShellImpl.getShell(object : RootShellImpl.OnShellAttachedCallback {
                override fun onShellAttached(isRoot: Boolean) {
                    val host = activity ?: return
                    if (!isRoot) {
                        host.runOnUiThread {
                            if (isAdded) {
                                binding.retryButton.isEnabled = true
                                host.toast(getString(R.string.load_fail_root_required))
                            }
                        }
                        return
                    }
                    Thread {
                        val recovered = RootShellImpl.cmd(
                            "sh /data/adb/modules/ainur_jamesdsp/audio-hal-recovery.sh --retry"
                        )
                        host.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            if (recovered) host.recreate() else {
                                binding.retryButton.isEnabled = true
                                host.toast(getString(R.string.load_fail_recovery_failed))
                            }
                        }
                    }.start()
                }
            })
        }
        return binding.root
    }

    companion object {
        private const val ARG_MISSING_METAMODULE = "missing_metamodule"

        fun newInstance(missingMetamodule: Boolean = false): LibraryLoadErrorFragment {
            return LibraryLoadErrorFragment().apply {
                arguments = Bundle().apply { putBoolean(ARG_MISSING_METAMODULE, missingMetamodule) }
            }
        }
    }
}
