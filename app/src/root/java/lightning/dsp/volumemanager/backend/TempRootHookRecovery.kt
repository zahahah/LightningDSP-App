package lightning.dsp.volumemanager.backend

import android.content.Context
import com.topjohnwu.superuser.Shell
import lightning.dsp.flavor.RootShellImpl
import lightning.dsp.volumemanager.focus.DisableAudioFocusOption

internal object TempRootHookRecovery {
    const val MANUAL = "temp_root_settings_manual"
    const val SHOW_RECOVERY = "temp_root_show_hook_recovery"
    const val AUTOMATIC_RECOVERY = "temp_root_automatic_hook_recovery"
    private const val LAST_ATTEMPT_BOOT_ID = "temp_root_hook_recovery_attempt_boot_id"

    enum class Action { SOFT_REBOOT }

    data class Status(
        val confirmed: Boolean = false,
        val bootId: String = "",
        val panelRequested: Boolean = false,
        val focusRequested: Boolean = false,
        val panelPending: Boolean = false,
        val focusPending: Boolean = false,
    ) {
        val hasPendingHook: Boolean get() = panelPending || focusPending
        val action: Action? get() = if (hasPendingHook) Action.SOFT_REBOOT else null
    }

    /** Must run off the main thread. Manual visibility never counts as temp-root detection. */
    fun read(context: Context, allowManual: Boolean): Status = runCatching {
        if (!RootShellImpl.hasRootShell()) return Status()
        val result = Shell.cmd("""
            [ "$(id -u)" = 0 ] || exit 1
            boot=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) || exit 1
            [ -n "${'$'}boot" ] || exit 1
            receipt=$(cat /data/adb/modules/ainur_lightningdsp/logs/temp-root.boot-id 2>/dev/null)
            printf '%s\n' "${'$'}boot"
            [ "${'$'}boot" = "${'$'}receipt" ]
        """.trimIndent()).exec()
        val bootId = result.out.firstOrNull()?.trim().orEmpty()
        val confirmed = result.isSuccess && bootId.isNotEmpty()
        if (!confirmed && !allowManual) return Status(bootId = bootId)
        val panelRequested = SystemUiVolumePanelOption.requested(context)
        val focusRequested = DisableAudioFocusOption.requested(context)
        Status(
            confirmed = confirmed,
            bootId = bootId,
            panelRequested = panelRequested,
            focusRequested = focusRequested,
            panelPending = panelRequested && !SystemUiVolumePanelOption.available(context),
            focusPending = focusRequested && !DisableAudioFocusOption.active(),
        )
    }.getOrDefault(Status())

    private fun reserveAttempt(context: Context, bootId: String): Boolean {
        if (bootId.isBlank()) return false
        val prefs = context.getSharedPreferences(SystemUiVolumePanelOption.PREFERENCES, Context.MODE_PRIVATE)
        synchronized(this) {
            if (prefs.getString(LAST_ATTEMPT_BOOT_ID, null) == bootId) return false
            return prefs.edit().putString(LAST_ATTEMPT_BOOT_ID, bootId).commit()
        }
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(SystemUiVolumePanelOption.PREFERENCES, Context.MODE_PRIVATE)

    fun automaticRecoveryEnabled(context: Context): Boolean =
        preferences(context).getBoolean(AUTOMATIC_RECOVERY, false)

    /** Called after restoring the requested hooks, including on boot/late-load. */
    fun recoverAutomatically(context: Context): RecoveryResult? {
        if (!automaticRecoveryEnabled(context)) return null
        val status = read(context, allowManual = false)
        if (!status.confirmed || !automaticRecoveryEnabled(context)) return null
        val action = status.action ?: return null
        if (!reserveAttempt(context, status.bootId)) return null
        return recover(action)
    }

    fun recoverManually(context: Context, expected: Status): RecoveryResult {
        val action = expected.action ?: return RecoveryResult.FAILED
        val latest = read(context, allowManual = preferences(context).getBoolean(MANUAL, false))
        if (latest.bootId.isBlank()) return RecoveryResult.ROOT_UNAVAILABLE
        if (latest.bootId != expected.bootId || latest.action != action) return RecoveryResult.FAILED
        if (latest.confirmed) reserveAttempt(context, latest.bootId)
        return recover(action)
    }

    /** Explicit user action for loading a newly scoped System Framework hook. */
    fun requestSoftRebootForHookActivation(): RecoveryResult = softReboot()

    private fun recover(action: Action): RecoveryResult = when (action) {
        Action.SOFT_REBOOT -> softReboot()
    }

    private fun softReboot(): RecoveryResult {
        if (!RootShellImpl.hasRootShell()) return RecoveryResult.ROOT_UNAVAILABLE
        return runCatching {
            val result = Shell.cmd(softRebootCommand()).exec()
            when {
                !result.isSuccess -> RecoveryResult.FAILED
                result.out.any { it.trim() == "LDSP_RECOVERY:STARTED" } -> RecoveryResult.STARTED
                result.out.any { it.trim() == "LDSP_RECOVERY:UNSUPPORTED" } -> RecoveryResult.UNSUPPORTED
                else -> RecoveryResult.FAILED
            }
        }.getOrDefault(RecoveryResult.FAILED)
    }

    enum class RecoveryResult { STARTED, UNSUPPORTED, ROOT_UNAVAILABLE, FAILED }

    /** Requests only the manager's emulated soft reboot. Never falls back to a full reboot. */
    private fun softRebootCommand(): String = """
        [ "$(id -u)" = 0 ] || exit 1
        ksud=
        if [ -x /data/adb/ksud ]; then ksud=/data/adb/ksud
        elif [ -x /data/adb/ksu/bin/ksud ]; then ksud=/data/adb/ksu/bin/ksud
        elif command -v ksud >/dev/null 2>&1; then ksud=$(command -v ksud)
        fi
        if [ -z "${'$'}ksud" ]; then
            echo LDSP_RECOVERY:UNSUPPORTED
            exit 0
        fi
        if ! "${'$'}ksud" soft-reboot --help >/dev/null 2>&1; then
            echo LDSP_RECOVERY:UNSUPPORTED
            exit 0
        fi
        (sleep 1; exec "${'$'}ksud" soft-reboot) >/dev/null 2>&1 </dev/null &
        echo LDSP_RECOVERY:STARTED
    """.trimIndent()
}
