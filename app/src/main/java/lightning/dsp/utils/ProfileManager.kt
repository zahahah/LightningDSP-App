package lightning.dsp.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import lightning.dsp.interop.DspDesiredState
import lightning.dsp.R
import lightning.dsp.model.preset.Preset
import lightning.dsp.utils.extensions.ContextExtensions.registerLocalReceiver
import lightning.dsp.utils.extensions.ContextExtensions.restoreDspSettings
import lightning.dsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import lightning.dsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import lightning.dsp.utils.extensions.ensureIsDirectory
import lightning.dsp.utils.extensions.ensureIsFile
import lightning.dsp.utils.extensions.ContextExtensions.toast
import lightning.dsp.utils.storage.LibraryStorage
import lightning.dsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException

class ProfileManager : BroadcastReceiver(), RoutingObserver.RoutingChangedCallback, KoinComponent {
    private val context: Context by inject()
    private val prefs: Preferences.App by inject()
    private val routingObserver: RoutingObserver by inject()
    private val lock = Any()

    private var activeProfile: Profile? = null

    val allProfiles: Array<Profile>
        get() = getProfileDirectory(null)
            .ensureIsDirectory()
            ?.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                // Transform directory list to parsed profile list
                File(dir.absoluteFile, FILE_PROFILE)
                    .ensureIsFile()?.let(Profile::from)
            }
            ?.toMutableList()
            ?.apply {
                // Active profile may not yet be stored; add if missing
                activeProfile?.let {
                    if(!contains(it))
                        add(it)
                }
            }
            ?.sortedBy { it.name }
            ?.toTypedArray() ?: arrayOf()

    init {
        resetState()
        context.registerLocalReceiver(this, IntentFilter(Constants.ACTION_BACKUP_RESTORED))
        routingObserver.registerOnRoutingChangeListener(this)
    }

    protected fun finalize() {
        context.unregisterLocalReceiver(this)
        routingObserver.unregisterOnRoutingChangeListener(this)
    }

    private fun resetState() {
        Timber.d("activeProfile reset")
        activeProfile = getProfileDirectory(null).ensureIsDirectory()?.let {
            File(it, FILE_PROFILE).ensureIsFile()?.let { file -> Profile.from(file) }
        }
    }

    override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
        if(!prefs.get<Boolean>(R.string.key_device_profiles_enable))
            return

        Timber.d("onRoutingDeviceChanged: $device")
        rotate(device ?: return)
    }

    /** Re-check the current route after background startup, even if no route event was emitted. */
    fun refreshCurrentDevice() = routingObserver.refreshSelectedRoute()

    fun rotate(newDevice: RoutingObserver.Device) {
        rotate(Profile.from(newDevice))
    }

    fun rotate(newProfile: Profile) {
        synchronized(lock) {
            Timber.d("Rotating profile from '${activeProfile?.id}' to '${newProfile.id}'")
            if(newProfile.id == activeProfile?.id) {
                // Reassert live preferences, without overwriting unsaved edits from disk.
                DspDesiredState.replace { }
                context.broadcastPresetLoadEvent()
                return
            }

            val replaced = DspDesiredState.replace {
                replaceDeviceProfile(
                    hasCurrentProfile = activeProfile != null,
                    targetExists = File(getProfileDirectory(newProfile.id), FILE_PROFILE_PRESET).isFile,
                    storeCurrent = { store(activeProfile ?: newProfile) },
                    replace = {
                        context.restoreDspSettings(silent = true)
                        activeProfile = newProfile.also(::load)
                    },
                )
            }
            // A failed save must keep the current profile and reassert its now-current generation.
            if (!replaced) context.broadcastPresetLoadEvent()
        }
    }

    fun copy(source: Profile, destinations: Array<Profile>) {
        synchronized(lock) {
            if (source == activeProfile) {
                // If source is active, store current settings in destination
                destinations.forEach(::store)
            } else {
                // If source is inactive, load from storage
                val srcDir = getProfileDirectory(source.id)
                destinations.forEach { dest ->
                    // Copy within storage
                    Timber.d("Copying '${source.id}' to '${dest.id}'")

                    val destDir = getProfileDirectory(dest.id).apply { mkdirs() }
                    LibraryStorage.replaceFile(File(destDir, FILE_PROFILE_PRESET)) { temporary ->
                        File(srcDir, FILE_PROFILE_PRESET).copyTo(temporary, overwrite = true)
                    }
                    dest.save(File(destDir, FILE_PROFILE))

                    if (dest == activeProfile) {
                        Timber.d("Destination is active")

                        // If destination is active, overwrite & load current settings
                        try {
                            Preset(
                                FILE_PROFILE_PRESET,
                                destDir
                            ).load()
                        } catch (ex: FileNotFoundException) {
                            Timber.e("Illegal state: preset does not exist")
                            Timber.i(ex)
                        }
                        catch (ex: Exception) {
                            Timber.e("Preset is corrupted")
                            Timber.i(ex)
                        }
                    }
                }
            }
        }
    }

    fun delete(profiles: Array<Profile>) {
        synchronized(lock) {
            profiles.forEach { profile ->
                Timber.d("Deleting profile '${profile.id}'")

                // Remove profile directory
                getProfileDirectory(profile.id).ensureIsDirectory()?.deleteRecursively()

                if (profile.id == activeProfile?.id) {
                    // If profile is active, we need to reset current config to defaults
                    context.restoreDspSettings()
                }
            }
        }
    }

    private fun load(profile: Profile) {
        getProfileDirectory(profile.id).apply { mkdirs() }.let { srcDir ->
            try {
                Preset(FILE_PROFILE_PRESET, srcDir).load()
            }
            catch (ex: FileNotFoundException) {
                Timber.w("load: preset does not exist yet")
                Timber.i(ex)
                context.restoreDspSettings()
            }
            catch (ex: Exception) {
                Timber.e("Profile is corrupted")
                Timber.i(ex)
                context.restoreDspSettings()
            }

            profile.save(File(getProfileDirectory(null), FILE_PROFILE))
        }
    }

    private fun store(profile: Profile): Boolean {
        Timber.d("Storing current to profile: ${profile.id}")
        val targetDir = getProfileDirectory(profile.id)
        val preset = Preset(FILE_PROFILE_PRESET, targetDir)
        if (!preset.save()) {
            context.toast(preset.lastSaveError ?: context.getString(R.string.device_profile_save_failed))
            return false
        }
        return try {
            profile.save(File(targetDir, FILE_PROFILE))
            true
        } catch (ex: Exception) {
            Timber.e(ex, "Unable to save device profile metadata")
            context.toast(context.getString(R.string.device_profile_save_failed))
            false
        }
    }

    @Serializable
    data class Profile(val name: String, val id: String, val group: String) {
        fun save(json: File) {
            LibraryStorage.replaceFile(json) { it.writeText(Json.encodeToString<Profile>(this)) }
        }

        companion object {
            fun from(device: RoutingObserver.Device) = Profile(device.name, device.id, device.group.name)
            fun from(json: File): Profile? {
                return try {
                    Json.decodeFromString<Profile>(json.readText())
                } catch (ex: Exception) {
                    Timber.e(ex)
                    null
                }
            }
        }
    }

    private fun getProfileDirectory(id: String?): File {
        return File(context.applicationInfo.dataDir + "/files/profiles", (id ?: ""))
    }


    override fun onReceive(context: Context?, intent: Intent?) {
        when(intent?.action) {
            Constants.ACTION_BACKUP_RESTORED -> {
                // Reset activeProfile state
                resetState()
                // Retrigger last device change event
                routingObserver.retrigger()
            }
        }
    }

    companion object {
        const val FILE_PROFILE = "profile.json"
        const val FILE_PROFILE_PRESET = "profile.tar"
    }
}
