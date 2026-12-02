# LightningDSP app 1.7.2-beta-9

This pre-release collects the app changes since beta-2. It brings work-profile
controls, the hooked volume panel, media-key handling, new DSP controls and
Android 14/15 support together in one build.

## Changes

### Work profiles and app controls
- Show work-profile apps in Volume Manager with a briefcase badge, separate volume controls and per-app DSP buttons.
- Enable work-profile processing by default only when Android exposes an eligible work profile. Existing saved choices are preserved, and the option is in **Audio Processing**.
- Keep personal and work app identities separate in Session and Fusion.

### Volume Manager and SystemUI
- Keep the regular root Volume Manager available without a SystemUI hook.
- Improve the optional SystemUI volume-panel replacement, including first-use readiness, lock-screen behavior, panel sizing and media expansion.
- Enable it by default only when the Volume Manager is on, the live SystemUI hook is ready and the user has not saved a choice. Keep a saved off choice unchanged.
- Keep stock volume controls as a fallback when the hooked LDSP surface is not ready.
- Let users reorder DSP effects in the full manager by long-pressing and dragging an effect button.
- In the floating panel, tapping the LightningDSP icon shows or hides DSP controls. The Power button toggles DSP, individual effect buttons toggle their effects, and a long-press selects an intensity control for the panel slider.

### Audio and media controls
- Recover Session Mode when AudioFlinger rejects the first effect attachment, while rejecting stale work and cleaning up inactive sessions.
- Keep short eligible system sounds discoverable in Session Mode.
- Keep Fusion's playback state tied to included source players. Headset media-key handling tracks the last paused source without a System Framework media-key hook.
- Keep app-compatibility hooks away from SystemUI and System Framework.
- Keep the Fusion relay available when Android's work-profile package inventory is incomplete.

### DSP controls
- Extend the opt-in Extra Post Gain range to +/-30 dB. The default range remains +/-15 dB; turning off the expanded range clamps saved values.
- Add a 0–100% Reverb intensity control in the DSP and Volume Manager. Changes are smoothed and do not reinitialize the preset or clear its reverb tail.
- Fix percent-unit formatting in the effect slider.

### Processing modes
- New root installations start in **Session Mode** on all supported Android versions. Updates preserve saved mode choices.
- **Include system sounds** is off by default in Session and Fusion. Users can enable it for eligible system sounds.
- Describe Global Mode as Android's default mixer path, Session Mode as per-app processing and Fusion Mode as a virtual relay with per-app controls and the most stable processing, with possible delay.

### Hook framework
- Use libxposed API 102 as the default root build, with minimum API 101. A legacy Xposed build is also provided for compatible older frameworks. These are alternative builds with the same package and signing certificate, not separate apps.
- Keep SystemUI and System Framework as separately requested scopes. App-specific audio hooks are excluded from those system scopes.

## Versions and compatibility

Root app **1.7.2/code 163**, package `com.lightning.dsp`, signed with the existing owner certificate. The universal APK includes arm64-v8a, armeabi-v7a, x86 and x86_64 app libraries. This does not make the module's audio driver universal.

The module supports **Android 14/API 34 and Android 15/API 35**. The native driver and helper are built in an Android 17 environment with an Android 14 minimum. Device firmware, audio-effect host and route can still affect runtime behavior.

Work-profile processing depends on Android exposing the profile and eligible app inventory through the supported root path. The optional SystemUI panel replacement requires a compatible Vector/LSPosed framework and the SystemUI scope. The regular root Volume Manager does not require that hook.

## Corrections in progress before stable 6.7.2

- We are investigating intermittent Fusion distortion with SBC Bluetooth audio. LDAC has been stable in the reports so far; the cause is not confirmed and this beta does not claim a fix.
- We are continuing work on the hooked SystemUI volume panel for Samsung One UI. It has been stable on the project's Pixel 10 Pro XL, but Samsung behavior still needs validation.
- We are investigating late-mounted audio APEX availability in temp-root environments. The guarded Exynos late-load path does not establish that this separate timing case is fixed.

The changes have app unit-test coverage and both hook build variants are checked. Device firmware and framework behavior can vary, so this pre-release does not replace stable 1.7.1.
