# gpui-mobile-updater

In-app updates for Android apps published as APKs on GitHub Releases. The Java half does the work. The Rust crate starts it and reports its state. Apps draw their own interface.

## Commands

- Prepare dependencies: `just setup`. Requires the Android SDK, JDK 21 and `jq`.
- Validate without a device: `just check`. Rust coverage gate: `just coverage`.
- Narrow tests: `just test-rust [filter]`, `just test-java [JUnit options]`.
- Impact-selected tests: `just test-affected [base]`.
- Real installs on an emulator or test phone: `just test-device SERIAL`. Run it for changes to `Updater.java`, `scripts/manifest.sh` or anything under `tests/device/`, because CI has no device.

## Contracts

- Keep the Java usable without Rust and without Gradle: Java 11 syntax, Android API 26, no dependencies beyond the platform. Only `NativeBridge.java` may assume the Rust crate.
- Keep `Engine`, `Http`, `Release`, `State` and `UpdateException` free of Android imports other than `org.json`. `scripts/test-java.sh` compiles them without Android and requires 90% line and method coverage. Put Android calls in `Updater.java`.
- Keep the Rust crate independent of GPUI and `gpui-pre-mobile`, whose exact version pins would constrain every app.
- Keep the constants in `State.java` in the same order as `State::decode` in `src/state.rs`.
- Keep every check opt-in. Contact the network only after the app calls `check`, `check_every` or `install`. A schedule only limits how often checks happen. Do not add timers or background checks.
- Leave downloads to `DownloadManager`. Android freezes an app soon after the user leaves it and closes its connections, so a transfer on a thread of the app stops.
- Installed apps read published manifests indefinitely. Add optional fields freely, but never change the meaning of an existing one within `schema` 1.
- Never take the engine's lock while holding the device's lock. The engine calls the device with its own lock held.
- Never uninstall an app to get past a signer mismatch. That deletes its saved data.
- Google's developer verification does not cover direct installs yet. Once it does, updates to an unregistered app will fail unless they are installed over ADB or the user has turned on Android's one-time "advanced flow" on the device. Do not treat that failure as an updater defect.
