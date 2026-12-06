# LightningDSP

LightningDSP is my audio pocket knife for Android. It is a root audio-effects
module and companion app for shaping sound and managing volume. Keep your
favorite music player. LightningDSP works alongside it.

The latest stable releases are [module 6.7.5](https://github.com/zahahah/LightningDSP/releases/tag/v6.7.5)
and [app 1.7.5](https://github.com/zahahah/LightningDSP-App/releases/tag/LightningDSPManager-1.7.5).
The module ZIP includes the signed root app. An APK by itself does not install
the audio driver.

LightningDSP continues my JamesDSP-based work under a new name. The earlier
[JamesDSPManager-Classic 6.6](https://github.com/zahahah/JamesDSPManager-Classic/releases/tag/v6.6)
module and [RootJamesDSP-Classic 1.6.17](https://github.com/zahahah/RootJamesDSP-Classic/releases/tag/v1.6.17)
app remain available. Original authorship and license obligations remain.

## Shape your sound

Use FIR and IIR equalizers, Convolver, DDC/VDC, compander, limiter, Extra Post
Gain, crossfeed, stereo effects, bass boost, reverb, tube effects and Live
Programmable DSP scripts. Presets, profiles and backups help keep your setup
organized. Make small changes and listen at a comfortable volume.

## Choose how audio is processed

Global Mode, Session Mode and Fusion Mode are in **Audio Processing**. They
are mutually exclusive.

- **Global Mode** applies effects to Android's default audio mixer. It does not
  support per-app effect control.
- **Session Mode** applies effects per app and lets you control effects for
  each app. A few glitches may occur, and it may use more battery. Media session
  scanning can help find apps that do not announce their audio sessions.
- **Fusion Mode** routes app audio through a virtual relay and applies effects.
  It lets you control effects per app. It is the most stable mode, but may add
  some delay. Apps excluded in Volume Manager use Android's normal audio route.
  Fusion needs root, not Vector/LSPosed.

New root installations start in **Session Mode**. If KernelSU has no active
mounting metamodule and the driver is unavailable on the first launch, the app
starts in **Fusion Mode** instead. Later launches keep your choice.
Volume Manager, app DSP buttons and compatible media controls are enabled by
default. Updates keep saved choices. **Include system sounds** is off by default
in Session and Fusion. Turn it on to process eligible keyboard, notification
and other system sounds.

**Cover additional sessions** can add eligible sessions not already covered by
the selected path. **Improve app compatibility** and **Reuse AAudio session**
are separate optional hooks for selected apps in Vector/LSPosed. The app uses
libxposed API 102 (minimum API 101) for these hooks. Normal Fusion processing
does not need them.

Work-profile audio processing is available in Session and Fusion. When a work
profile is present, work apps can appear in Volume Manager with a briefcase
badge and separate per-app controls.

## LightningDSP Volume Manager

Volume Manager is part of the root app. It manages per-app volume, mute,
balance, DSP power, pins, visibility and order. Active, recent and inactive
apps are available, including apps that are not currently playing. It also
includes system streams, themes, a floating panel, compatible media controls
and backup/restore.

Use **Edit** to change and save the order of apps or streams. In the full
manager's DSP card, long-press and drag an effect button to change the effect
order.

In the floating panel, tap the LightningDSP icon to show or hide its DSP
controls. Use **Power** to turn DSP processing on or off, or tap an individual
effect button to toggle that effect. Long-press an effect with an intensity
control to select it for the panel slider.

The regular root Volume Manager works without a SystemUI hook. The optional
**Use SystemUI hook to replace the stock volume panel** setting shows the LDSP
panel through the SystemUI volume path. It needs a compatible Vector/LSPosed
framework and the SystemUI scope enabled. The stock panel remains the fallback
when the hook is unavailable.

If Volume Manager is enabled and the live SystemUI hook is ready, the app turns
on panel replacement by default when there is no saved choice. A saved choice,
including an explicit off setting, is preserved.

On temporary-root setups, hook recovery options can restart SystemUI or request
a soft reboot when a selected hook is not active. Automatic recovery is opt-in
and limited to one attempt per boot.

## Android support and installation

The minimum supported version is **Android 14/API 34**. Development and native
builds currently focus on **Android 17**.
Device firmware and audio-effect hosts can still affect compatibility.

The main audio-effect driver is ARM64. Optional legacy drivers are selected
only for compatible audio hosts. The universal APK supports additional app
ABIs, but this does not make the module driver universal.

1. Install the module ZIP with a compatible root manager.
2. Complete the activation or reboot procedure required by that manager.
3. Open LightningDSP and grant **the app itself** root access. Root granted to
   ADB or Termux does not grant the app access.
4. Choose a processing mode, play audio and try a small EQ change.

On KernelSU, **Global and Session Mode** need a compatible mounting
metamodule such as **Magic Mount** or **NoMount** to load the driver.
**Fusion Mode** needs root, but not a metamodule. Magisk does not need a
KernelSU metamodule.

## Presets and diagnostics

The module installs example presets in `/sdcard/LightningDSP/Presets`. The app
keeps its own preset library in app-specific storage, usually
`Android/data/com.lightning.dsp/files/Presets`. Use the app's import/export
controls to move presets between these separate locations.

**Enable diagnostic mode** is off by default. It adds local logs for
troubleshooting; it does not record audio or upload logs. Logs can include app
and device information, so treat them as private.

The module's native control contract is documented in
[LIGHTNINGDSP-CONTROL.md](https://github.com/zahahah/LightningDSP/blob/master/LIGHTNINGDSP-CONTROL.md).
The [changelog](https://github.com/zahahah/LightningDSP/blob/master/changelog.md)
records module release changes. The app checks for stable module releases only.
It does not offer pre-releases or app-only releases.

## Credits and licensing

The app continues the work in
[ThePBone's RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP)
and uses DSP work from
[JamesDSP by James Fung](https://github.com/james34602/JamesDSPManager).
The module includes the corresponding root integration and native audio
components. Original contributors, upstream references and license notices
remain part of the project.
