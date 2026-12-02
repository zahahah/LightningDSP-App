# Building LightningDSP root

Use Java 17 and the configured Android SDK/NDK with the Gradle wrapper:

```sh
./gradlew :app:testRootFullReleaseUnitTest :app:assembleRootFullRelease \
  :app:compileRootlessFullReleaseKotlin
```

Firebase is not configured or used; builds do not upload crash reports or symbols.

The current root app is LightningDSP **1.7.2/code 163**, package `com.lightning.dsp`.
The distributed root APK is universal for the app's four ABIs. Rootless remains a
separate application with package ID `me.timschneeberger.rootlessjamesdsp`.
Installing the APK alone does not install the companion audio module or driver.

Use the matching companion module. Root access and a registered Binder service
do not establish effect discovery, attachment or audible processing. Do not
install the APK, restart audio services or run module scripts as build validation.

Read the signing instructions outside the repository before signing. Never copy
secrets into the tree, logs or artifacts. Verify the final package, version and
certificate before distribution. Never uninstall or clear data automatically to
resolve a signature mismatch.
