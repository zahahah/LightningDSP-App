# LightningDSP Manager 1.7.8

This update lets Fusion Mode get out of the way when the phone has nothing to play.

### Fusion Mode
- With **Auto-suspend Fusion when idle** on, Fusion releases its capture route after 30 seconds without audio while the screen is off. It starts again as soon as the screen wakes, even before you unlock.
- If you turn off the screen while music is already playing, Fusion stays active. If audio starts after Fusion has suspended, it uses Android's normal audio route until the screen wakes.
- The option is on by default. Turn it off under **Audio Processing → Fusion Mode options** if you want Fusion to stay active with the screen off. Global and Session Mode are unchanged.

The issue reporter confirmed that their OnePlus 15 enters deep sleep when Fusion is idle and that the effects come back when they unlock.

This is the root universal APK, also included in [LightningDSP 6.7.8](https://github.com/zahahah/LightningDSP/releases/tag/v6.7.8). The APK alone does not install the audio driver.
