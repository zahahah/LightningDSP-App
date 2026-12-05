# LightningDSP Manager 1.7.4

Here’s what changed since 1.7.3. Use this root APK with [LightningDSP 6.7.4](https://github.com/zahahah/LightningDSP/releases/tag/v6.7.4). The module ZIP includes the same signed APK.

- **Fusion:** Keeps its controls available without depending on the HAL driver. New KernelSU installs use Fusion on first launch when no mounting metamodule is active and the driver is unavailable. Existing choices are preserved.
- **Fusion buffer:** Starts with more playback headroom. Normal mode has a 27 ms floor and 30 ms ceiling; **Increase Fusion Buffer** starts at 30 ms and can rise to 80 ms. Recovery increases are 3 ms in normal mode and 20 ms with the larger buffer; after 30 seconds without a new underrun, it steps down by 5 ms without crossing the selected floor.
- **Volume Manager:** Uses the root-powered panel while the SystemUI surface is unavailable, rather than leaving the stock panel as the only option. Repeated SystemUI show and dismiss requests are handled idempotently.
- **Temporary root:** Settings can detect the current-boot temporary-root receipt and show hook recovery actions. Restart SystemUI for the volume-panel hook, or request a soft reboot for Disable app audio focus. Automatic recovery is opt-in and limited to one attempt per boot. The setting can also be enabled manually if detection is unavailable.
- **Startup checks:** The app distinguishes missing root access from an unavailable module or audio effect. It provides a first-launch Fusion fallback when KernelSU has no active mounting metamodule and preserves saved mode choices on later launches.

The root APK keeps the same package and authorized signing key, so it can update an existing LightningDSP installation without clearing app data.
