# LightningDSP Manager 1.7.6

Here’s what changed since 1.7.5.

### Recovery and diagnostics
- Retry now calls the recovery script from the installed LightningDSP module path.

### DSP and localization
- Keep the Rust DSP library staged for all supported APK ABIs while the existing C engine remains responsible for audio processing.
- Keep the DSP source pinned to a CI-reachable upstream revision and retain the tested DSP patches.
- Make LightningDSP controls and runtime messages available across all supported locales, with translator credits preserved.

The root universal APK keeps package `com.lightning.dsp` and the existing signing certificate. The module ZIP includes this same signed APK.

Root app **1.7.6/code 172**.
