package lightning.dsp.interop.fusionmode

import android.content.Context
import android.os.Build
import android.util.Base64
import android.os.Process as AndroidProcess

/** Launch only from a supervised background owner that retains stdin until stop. */
internal class FusionModeProcessLauncher(private val context: Context, private val directPolicyUpdates: Boolean = false) {
    fun launch(
        uids: Set<Int>,
        includeSystemSounds: Boolean,
        userIds: Set<Int> = setOf(AndroidProcess.myUid() / 100000),
        stabilityMode: Boolean = false,
        fusionMediaKeyToggle: Boolean = false,
    ): Process {
        val values = uids.sorted().joinToString(",")
        // Reject exclusions that cannot fit alongside the selected usage and user rules.
        FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=$values", includeSystemSounds, userIds.size, directPolicyUpdates)
        val apk = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        val abi = (if (AndroidProcess.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS)
            .firstOrNull() ?: error("Cannot establish relay ABI")
        val libraryPath = FusionModeNativeLibraryPath.select(context.applicationInfo.sourceDir,
            context.applicationInfo.nativeLibraryDir, abi)
        val nativeDir = "'" + libraryPath.replace("'", "'\\''") + "'"
        val external = context.getExternalFilesDir(null)?.canonicalPath.orEmpty()
        FusionModeExternalPath.verify(external, context.packageName)
        val encodedExternal = Base64.encodeToString(external.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val runtime = if (AndroidProcess.is64Bit()) "/system/bin/app_process64" else "/system/bin/app_process32"
        val owner = checkNotNull(FusionModeOwnerIdentity.read(android.os.Process.myPid())) {
            "Cannot establish Fusion Mode owner identity"
        }
        check(owner.uid == android.os.Process.myUid())
        val nativeArg = if (directPolicyUpdates) " --direct-policy-updates" else ""
        return ProcessBuilder("su", "-c", "CLASSPATH=$apk LD_LIBRARY_PATH=$nativeDir exec $runtime -Djava.library.path=$nativeDir /system/bin " +
            "lightning.dsp.interop.fusionmode.FusionModeRoutingExperiment --supervised --exclude-uids=$values --user=${userIds.sorted().joinToString(",")} --owner=${owner.uid} --owner-pid=${owner.pid} --owner-start=${owner.startTicks} --include-system-sounds=${if (includeSystemSounds) 1 else 0} --stability-mode=${if (stabilityMode) 1 else 0} --fusion-media-key-toggle=${if (fusionMediaKeyToggle) 1 else 0} --local-dsp --owner-external-b64=$encodedExternal$nativeArg").start()
    }
}
