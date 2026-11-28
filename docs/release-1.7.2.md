# LightningDSP app 1.7.2-beta-9

This pre-release adds an opt-in Bluetooth media-key workaround based on Pixel diagnostics. It also carries forward the Android 14/15 processing-mode defaults, the updated Fusion Mode description, work-profile, volume-panel and audio-recovery changes, plus an optional build for testing the modern libxposed API. The usual APK still uses the legacy Xposed entry point to preserve compatibility with existing setups.

### Changes

#### Work profiles and app controls
- Show work-profile apps distinctly in Volume Manager, with a briefcase badge and independent per-app volume and DSP controls.
- Enable work-profile DSP by default only when Android exposes an eligible work profile. Keep existing saved choices, and let users change the setting in **Volume Manager → Settings → App controls**.
- Route eligible work-profile audio in Session and Fusion while preserving full Android UIDs, personal/work separation, and the relay when package inventory is restricted.
- Keep app rows stable when DSP power changes, including while the panel is visible on the lock screen.

#### SystemUI volume panel
- Use the SystemUI volume-window path for the optional replacement, while retaining stock controls until the trusted LightningDSP surface is ready.
- Improve the panel's initialization after Vector injects late and after SystemUI services become available.
- Keep the panel centered and sized to its content; expand its media controls without turning the panel into a scrolling viewport.
- Preserve app rows and media grouping through lock-screen, wake and unlock transitions, and allow touches outside the visible panel to reach the underlying screen.
- Keep the stock path safe for unsupported builds. Route the first volume event to the opted-in replacement while the root suppression lease reconnects, and replay the original stock callback if surface attachment fails.
- Disable the unused notification-listener component in Global and Fusion when Volume Manager media controls are off; keep it available when Session Mode or those controls need media sessions.

#### Audio and hook reliability
- Recover Session Mode when AudioFlinger rejects the first effect attachment, without accepting stale work.
- Keep app-specific audio-compatibility hooks away from SystemUI and the system framework, where those hooks do not belong.
- Add an opt-in System Framework workaround for Bluetooth devices that report a play/pause press as `MEDIA_PAUSE`. It changes only Bluetooth `MEDIA_PAUSE` events into Android's toggle key before the active player's session receives them; it does not need Notification Listener access or take over the player's media session.
- Leave this workaround off by default. A dedicated Bluetooth pause command will also toggle playback, so enable it only when the headset's play/pause control is being delivered as pause. It requires the System Framework scope in Vector/LSPosed.
- Keep Fusion responsive without reducing its playback headroom; improve work-profile routing without disabling the relay when Android's package inventory is incomplete.
- Make the opt-in Extra Post Gain range reach the DSP's full +/-30 dB limit. The normal range remains +/-15 dB, and disabling the expanded range clamps saved values back into that range.
- Add a 0–100% Reverb intensity control to the DSP effect and Volume Manager. 100% preserves the existing preset sound, while 0% is dry input; changes are smoothed and do not reinitialize the preset tail.
- Fix a crash when binding a slider whose unit contains a percent sign. Format the numeric value separately from the literal unit suffix.
- Add repeatable OpenSL route checks for diagnosis. These checks do not change the APK's audio behavior.

#### Processing-mode defaults
- Fresh root installs on Android 14/API 34 and Android 15/API 35 start in Global Mode. Other Android versions retain the existing Fusion default.
- Saved processing choices are preserved on updates, and users can still choose Fusion Mode on Android 14/15.
- Describe Fusion as offering per-app effect control and potentially better playback stability, while warning that its extra audio path can add delay.

#### Optional libxposed API 102 candidate
- The release also provides a separately named root universal APK built against libxposed API 102 for testing with a compatible modern hook framework.
- The normal APK remains on the legacy Xposed API path. The two APKs are alternatives with the same package and signing certificate; do not install or distribute them as separate apps.
- The API 102 candidate has not been validated across Vector/LSPosed versions or on a full device matrix. Use the legacy APK if the modern framework does not expose the module or its hooks.

### Versions and compatibility

Root app **1.7.2/code 159**, package `com.lightning.dsp`, signed with the existing owner certificate. The universal APK includes arm64-v8a, armeabi-v7a, x86 and x86_64 app libraries. This does not make the module's ARM64 audio driver universal.

Work-profile routing depends on Android exposing the profile and an eligible package inventory through the supported root path. The SystemUI replacement requires its app scope and hook enabled in a compatible Vector/LSPosed setup; stock controls remain the fallback when the replacement is unavailable. Global Mode still cannot exclude one app from a shared output mix.

### Corrections in progress before stable 6.7.2

- We are investigating intermittent Fusion distortion reported with SBC Bluetooth audio. LDAC has been stable in the reports so far; the cause is not confirmed and no fix is claimed in this beta.
- We are continuing work on the hooked SystemUI volume panel for Samsung One UI, where it can remain unreliable. It has been stable in testing on the project's Pixel 10 Pro XL, but that does not establish Samsung or device-wide compatibility.
- We are investigating late-mounted audio APEX availability in temp-root environments. The guarded Exynos late-load path in this beta does not yet establish that this separate timing case is fixed.

Unit tests and both Xposed build variants are checked in CI. The Bluetooth key normalizer is covered by policy tests but still needs testing with the affected headset on a device with the System Framework hook active. The extended post-gain and Reverb intensity paths have source/native regression coverage; audible behavior and Volume Panel interaction still need device confirmation. The modern API candidate still needs real-device testing; framework and firmware behavior can vary.
