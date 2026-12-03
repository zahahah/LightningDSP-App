# LightningDSP Manager 1.7.2

Here’s what’s new since 1.7.1. Use this root APK with [LightningDSP 6.7.2](https://github.com/zahahah/LightningDSP/releases/tag/v6.7.2). The module ZIP already includes the same APK.

- **Work profiles:** Work apps get a briefcase badge, separate volume controls and per-app DSP buttons. Look for **Process work profile audio** under Audio Processing and **Show work profile apps** in Volume Manager settings.
- **Volume Manager:** The regular panel works with root alone. The optional SystemUI hook brings the LightningDSP panel to the lock screen and notification shade. It follows the content as you expand it and lets you tap outside to dismiss it. If you haven’t saved a choice, it turns on when Volume Manager is enabled and the SystemUI hook is ready.
- **DSP in the panel:** Tap the LightningDSP icon to reveal DSP controls. Use Power to toggle processing or tap an effect to toggle it on its own. Long-press an effect to choose what the intensity slider controls. In edit mode, drag effect buttons to change their order.
- **Fusion:** The relay uses a smaller adaptive playback buffer. Enable **Increase Fusion buffer** if you hear audio cuts and don’t mind extra delay. Large per-app exclusion lists are supported on ARM64 Android 17. Fusion also handles headset play/pause without a System Framework media-key hook: pause one playing app per press, then resume the last app paused once none are playing.
- **Session:** Improve effect attachment and cleanup, including discovery for eligible short sounds. New root installs start in **Session Mode**, and **Include system sounds** starts off in Session and Fusion. Updates preserve saved choices.
- **Sound controls:** Set Reverb / Virtual Room intensity from 0% to 100%, including from the panel. Opt in to **Extra Post Gain** to extend the range from ±15 dB to ±30 dB.
- **Hooks:** The root APK uses libxposed API 102 and requires API 101 or newer for its optional hooks. The regular Volume Manager and normal Fusion processing do not need the SystemUI hook.

LightningDSP is developed on Android 17 and supports Android 14 and newer. This update uses the same package and signing key as 1.7.1, so you can install it over the previous version without clearing your data.
