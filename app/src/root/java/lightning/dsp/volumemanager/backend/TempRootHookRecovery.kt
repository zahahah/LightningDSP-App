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

    enum class Action { RESTART_SYSTEM_UI, SOFT_REBOOT }

    data class Status(
        val confirmed: Boolean = false,
        val bootId: String = "",
        val panelPending: Boolean = false,
        val focusPending: Boolean = false,
    ) {
        val hasPendingHook: Boolean get() = panelPending || focusPending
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
        Status(
            confirmed = confirmed,
            bootId = bootId,
            panelPending = SystemUiVolumePanelOption.requested(context) &&
                !SystemUiVolumePanelOption.available(context),
            focusPending = DisableAudioFocusOption.requested(context) &&
                !DisableAudioFocusOption.active(),
        )
    }.getOrDefault(Status())

    /** Persist before dispatch so a soft reboot or process death cannot start a retry loop. */
    fun reserveAttempt(context: Context, bootId: String): Boolean {
        if (bootId.isBlank()) return false
        val prefs = context.getSharedPreferences(SystemUiVolumePanelOption.PREFERENCES, Context.MODE_PRIVATE)
        synchronized(this) {
            if (prefs.getString(LAST_ATTEMPT_BOOT_ID, null) == bootId) return false
            return prefs.edit().putString(LAST_ATTEMPT_BOOT_ID, bootId).commit()
        }
    }

    fun actionFor(status: Status): Action? = HookRecoveryPolicy.actionFor(
        panelPending = status.panelPending,
        focusPending = status.focusPending,
    )?.let { Action.valueOf(it.name) }

    fun shouldAutoRecover(status: Status, showOptions: Boolean, optedIn: Boolean): Boolean =
        HookRecoveryPolicy.shouldAutoRecover(
            confirmed = status.confirmed,
            showOptions = showOptions,
            optedIn = optedIn,
            hasPendingHook = status.hasPendingHook,
        )

    /** Dispatches only supported manager/platform paths; never falls back to a hard reboot. */
    fun recover(action: Action): RecoveryResult {
        if (!RootShellImpl.hasRootShell()) return RecoveryResult.ROOT_UNAVAILABLE
        val command = when (action) {
            Action.RESTART_SYSTEM_UI -> systemUiRestartCommand()
            Action.SOFT_REBOOT -> {
                val plan = softRebootPlan()
                if (plan.failure != null) return plan.failure
                plan.command ?: return RecoveryResult.FAILED
            }
        }
        return runCatching {
            val result = Shell.cmd(command).exec()
            when {
                result.out.any { it.trim() == "LDSP_RECOVERY:STARTED" } -> RecoveryResult.STARTED
                result.out.any { it.trim() == "LDSP_RECOVERY:UNSUPPORTED" } -> RecoveryResult.UNSUPPORTED
                result.isSuccess -> RecoveryResult.STARTED
                else -> RecoveryResult.FAILED
            }
        }.getOrDefault(RecoveryResult.FAILED)
    }

    enum class RecoveryResult { STARTED, ROOT_UNAVAILABLE, UNSUPPORTED, FAILED }

    private data class CommandPlan(
        val command: String? = null,
        val failure: RecoveryResult? = null,
    )

    private fun systemUiRestartCommand(): String = """
        [ "$(id -u)" = 0 ] || exit 1
        package=com.android.systemui
        pm_path=$(pm path "${'$'}package" 2>/dev/null | head -n 1 | sed 's/^package://')
        case "${'$'}pm_path" in /system/*|/system_ext/*|/product/*|/apex/*) ;; *) exit 2;; esac
        registered=$(pm list packages "${'$'}package" 2>/dev/null | grep -Fx 'package:com.android.systemui')
        [ "${'$'}registered" = 'package:com.android.systemui' ] || exit 3
        before=$(pidof com.android.systemui 2>/dev/null)
        [ -n "${'$'}before" ] || exit 4
        am force-stop --user current com.android.systemui || exit 4
        stopped=0
        i=0
        while [ "${'$'}i" -lt 10 ]; do
            after=$(pidof com.android.systemui 2>/dev/null)
            if [ -z "${'$'}after" ]; then stopped=1; fi
            if [ -n "${'$'}after" ] && { [ "${'$'}stopped" = 1 ] || [ "${'$'}after" != "${'$'}before" ]; }; then
                echo LDSP_RECOVERY:STARTED
                exit 0
            fi
            sleep 1
            i=${'$'}((i + 1))
        done
        exit 5
    """.trimIndent()

    private fun softRebootPlan(): CommandPlan {
        val probe = runCatching {
            Shell.cmd("""
                [ "$(id -u)" = 0 ] || exit 1
                if [ -x /data/adb/ksud ]; then echo KSU=/data/adb/ksud
                elif [ -x /data/adb/ksu/bin/ksud ]; then echo KSU=/data/adb/ksu/bin/ksud
                else echo KSU=
                fi
                echo USERSPACE=$(getprop init.userspace_reboot.is_supported)
            """.trimIndent()).exec()
        }.getOrNull() ?: return CommandPlan(failure = RecoveryResult.FAILED)
        if (!probe.isSuccess) return CommandPlan(failure = RecoveryResult.FAILED)

        val ksud = probe.out.firstOrNull()?.removePrefix("KSU=")?.takeIf { it.isNotBlank() }
        val userspaceSupported = probe.out.getOrNull(1)?.trim() == "USERSPACE=1"
        return when (HookRecoveryPolicy.softRebootBackend(
            apiLevel = android.os.Build.VERSION.SDK_INT,
            hasKsud = ksud != null,
            userspaceRebootSupported = userspaceSupported,
        )) {
            HookRecoveryPolicy.SoftRebootBackend.KERNELSU -> {
                val ksudPath = ksud ?: return CommandPlan(failure = RecoveryResult.FAILED)
                CommandPlan(command = """
                    [ "$(id -u)" = 0 ] || exit 1
                    ksud='${ksudPath}'
                    (sleep 1; exec "${'$'}ksud" soft-reboot) >/dev/null 2>&1 </dev/null &
                    echo LDSP_RECOVERY:STARTED
                """.trimIndent())
            }
            HookRecoveryPolicy.SoftRebootBackend.ANDROID_USERSPACE -> CommandPlan(command = """
                [ "$(id -u)" = 0 ] || exit 1
                (sleep 1; exec svc power reboot userspace) >/dev/null 2>&1 </dev/null &
                echo LDSP_RECOVERY:STARTED
            """.trimIndent())
            HookRecoveryPolicy.SoftRebootBackend.NONE -> CommandPlan(failure = RecoveryResult.UNSUPPORTED)
        }
    }
}

/** Small policy surface kept separate from Android/root command execution for host tests. */
internal object HookRecoveryPolicy {
    enum class Action { RESTART_SYSTEM_UI, SOFT_REBOOT }

    fun actionFor(panelPending: Boolean, focusPending: Boolean): Action? = when {
        focusPending -> Action.SOFT_REBOOT
        panelPending -> Action.RESTART_SYSTEM_UI
        else -> null
    }

    fun shouldAutoRecover(confirmed: Boolean, showOptions: Boolean,
                          optedIn: Boolean, hasPendingHook: Boolean): Boolean =
        confirmed && showOptions && optedIn && hasPendingHook

    enum class SoftRebootBackend { KERNELSU, ANDROID_USERSPACE, NONE }

    fun softRebootBackend(apiLevel: Int, hasKsud: Boolean, userspaceRebootSupported: Boolean): SoftRebootBackend = when {
        hasKsud -> SoftRebootBackend.KERNELSU
        apiLevel <= 34 && userspaceRebootSupported -> SoftRebootBackend.ANDROID_USERSPACE
        else -> SoftRebootBackend.NONE
    }
}
