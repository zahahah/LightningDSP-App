package lightning.dsp.flavor

import com.topjohnwu.superuser.Shell
import android.os.SystemClock
import lightning.dsp.BuildConfig
import timber.log.Timber

object RootShellImpl {
    private var lastRootRetry = -30_000L

    @Synchronized
    fun hasRootShell(): Boolean {
        val shell = Shell.getShell()
        if (shell.isRoot) return true
        // libsu caches the non-root shell after a denial. Reacquire at a bounded
        // rate so a later KernelSU/Magisk approval works without clearing data.
        // This requests authorization; it never grants itself root privileges.
        val now = SystemClock.elapsedRealtime()
        if (now - lastRootRetry < 30_000L) return false
        lastRootRetry = now
        shell.close()
        return Shell.getShell().isRoot
    }

    /** Preserve the helper's machine-readable error line even on exit 1. */
    fun cmdForOutput(command: String): List<String> {
        val result = Shell.cmd(command).exec()
        if (!result.isSuccess) Timber.w("Native control helper exited with ${result.code}")
        return result.out
    }

    /** Called on the discovery worker. Unknown managers and inaccessible layouts
     * are not evidence that a mounting metamodule is missing. */
    fun isKernelSuMetamoduleMissing(): Boolean = runCatching {
        val result = Shell.cmd("""
            (
            [ "$(id -u)" = 0 ] || exit 1
            case "$(id -Z 2>/dev/null)" in u:r:ksu:*) ;; *) exit 1;; esac
            [ -r /data/adb ] && [ -x /data/adb ] || exit 1
            if [ ! -e /data/adb/metamodule ] && [ ! -L /data/adb/metamodule ]; then
                echo LDSP_METAMODULE_INACTIVE
            elif [ -r /data/adb/metamodule/module.prop ] && [ -f /data/adb/metamodule/disable ]; then
                echo LDSP_METAMODULE_INACTIVE
            fi
            )
        """.trimIndent()).exec()
        result.isSuccess && result.out.singleOrNull() == "LDSP_METAMODULE_INACTIVE"
    }.getOrDefault(false)
    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(Shell.Builder.create()
            .setFlags(Shell.FLAG_REDIRECT_STDERR)
            .setTimeout(10)
        )
    }

    interface OnShellAttachedCallback {
        fun onShellAttached(isRoot: Boolean)
    }

    fun getShell(callback: OnShellAttachedCallback) {
        Shell.getShell {
            callback.onShellAttached(it.isRoot)
        }
    }

    fun cmd(command: String): Boolean {
        Timber.d("Executing root operation")
        return Shell.cmd(command).exec().run {
            if(!isSuccess) {
                Timber.e("Command failed; error $code")
                err.forEach(Timber::e)
            }
            isSuccess
        }
    }
}
