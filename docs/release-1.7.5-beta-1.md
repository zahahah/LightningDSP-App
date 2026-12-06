# LightningDSP Manager 1.7.5-beta-1

Here’s what changed since 1.7.4.

### Temporary-root hooks
- Automatically recover inactive hooks after temporary root is granted, without needing to reopen LightningDSP. Recovery is limited to one attempt per boot.
- Use the root manager's supported soft-reboot command to reload the System Framework and SystemUI hooks. The app does not fall back to a full reboot.
- Keep the saved Disable App Audio Focus choice configurable even while its System Framework hook is not loaded. The app shows when the hook is inactive and offers a soft reboot to load it.
- When both hooks are pending, one soft reboot reloads both. The regular root-powered volume panel remains available while the SystemUI hook is inactive.

### Volume Manager
- Reclaim the root volume-controller bridge after SystemUI restarts, so the root-powered panel can continue working while the optional hook reloads.
- Keep the work-profile app option below the media controls in Volume Manager settings.

This is a pre-release for testing. The root universal APK keeps package `com.lightning.dsp` and the existing signing certificate. Temporary-root recovery and Vector hook behavior can vary by root manager and device.

Root app **1.7.5-beta-1/code 170**. The SystemUI replacement and Disable App Audio Focus require a compatible Vector/LSPosed framework and their respective scopes.
