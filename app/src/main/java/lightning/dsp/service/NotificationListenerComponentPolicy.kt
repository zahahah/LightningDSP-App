package lightning.dsp.service

/** Keeps the notification listener bound only while a root feature needs media sessions. */
internal object NotificationListenerComponentPolicy {
    fun shouldEnable(
        isRootBuild: Boolean,
        isGlobalMode: Boolean,
        isFusionMode: Boolean,
        showMediaControls: Boolean,
    ): Boolean = !isRootBuild || showMediaControls || (!isGlobalMode && !isFusionMode)
}
