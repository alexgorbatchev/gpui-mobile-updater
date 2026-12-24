# gpui-mobile-updater

In-app updates for Android apps published as APKs on GitHub Releases. The Java half does the work. The Rust crate starts it and reports its state. Apps draw their own interface.

## Commands

- Prepare dependencies: `just setup`. Requires the Android SDK, JDK 21 and `jq`.
- Validate without a device: `just check`. Rust coverage gate: `just coverage`.
- Narrow tests: `just test-rust [filter]`, `just test-java [JUnit options]`.
- Notes of the manifest: `just test-notes`.
- Impact-selected tests: `just test-affected [base]`.
- Real installs on an emulator or test phone: `just test-device SERIAL`. Run it for changes to `Updater.java`, `Patch.java`, `Encryption.java`, `tools/`, `tests/device/`, or the scripts that write manifests, patches and builds with a key, because CI has no device.

## Contracts

- Keep the Java usable without Rust and without Gradle: Java 11 syntax, Android API 26, no dependencies beyond the platform. Only `NativeBridge.java` may assume the Rust crate.
- Keep `Encryption`, `Engine`, `Http`, `Note`, `Patch`, `Release`, `State` and `UpdateException` free of Android imports other than `org.json`. `scripts/test-java.sh` compiles them without Android and requires 90% line and method coverage. Put Android calls in `Updater.java`.
- Keep the Rust crate independent of GPUI and `gpui-pre-mobile`, whose exact version pins would constrain every app.
- Keep the constants in `State.java` in the same order as `State::decode` in `src/state.rs`.
- Keep every check opt-in. Contact the network only after the app calls `check`, `check_every` or `install`. A schedule only limits how often checks happen. Do not add timers or background checks.
- Leave downloads to `DownloadManager`. Android freezes an app soon after the user leaves it and closes its connections, so a transfer on a thread of the app stops.
- Installed apps read published manifests indefinitely. Add optional fields freely, but never change the meaning of an existing one within `schema` 1.
- Every release carries notes, and every app shows them with `Available`. Require them where a release is made: `scripts/notes.sh` fails without text. Never require them where a manifest is read: a release without notes still has to be offered, with `None` in Rust and an empty list in Java.
- In `notes`, each line is a paragraph, or a list item if it starts with `•`. `scripts/notes.sh` writes that format, and `Note.java` and `src/notes.rs` read it. The tests of all three share `tests/notes/`.
- Installed apps also apply patches published at any later time. Never change what an existing `base` means or how a patch is encoded; add another `base` value, which older apps ignore. `Patch.java` and `tools/apk-patch` build the same base, and the tests of both read `tests/patch/`, whose files must keep passing unchanged.
- Installed apps open encrypted files published at any later time. Never change what `ANDAPK1` means; add another `encryption` value. `Encryption.java` and `tools/apk-patch` share `tests/encryption/`, whose files must keep passing unchanged.
- Never let the key for encrypted releases reach a published file, a log or an error message. When a release is encrypted, encrypt its patches too, because they contain the same data as the APK. Keep opened files inside the app's private storage.
- Every failure of a patch has to lead to the whole APK without the user acting. Never compress anything on the phone: the result has to match the signed APK byte for byte, and deflate gives different bytes from one implementation to the next.
- Keep the release scripts free of assumptions about the calling app. They take signed APKs, however they were built.
- Never take the engine's lock while holding the device's lock. The engine calls the device with its own lock held.
- Never uninstall an app to get past a signer mismatch. That deletes its saved data.
- Google's developer verification does not cover direct installs yet. Once it does, updates to an unregistered app will fail unless they are installed over ADB or the user has turned on Android's one-time "advanced flow" on the device. Do not treat that failure as an updater defect.
