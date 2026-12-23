`gpui-mobile-updater` lets an Android app update itself from GitHub Releases. It is for apps distributed as APKs rather than through a store, written in Rust with [GPUI](https://www.gpui.rs) or in plain Java.

# What It Does

- **Finds updates**: Reads a small manifest attached to the latest GitHub release. No server, account or API token is needed.
- **Verifies before installing**: Checks the size, SHA-256, package name, version and signer, and refuses anything that is not a newer version of the same app.
- **Handles Android's side**: Walks through the permission to install apps, the confirmation, cancellation and interrupted downloads.
- **Leaves the interface to you**: Reports what is happening as a single state. Your app decides what to draw and when.
- **Packages without Gradle**: Ships as a few Java files to compile next to your own, plus an optional Rust crate.

# How It Works

1. You publish a release with your signed APKs and an `update.json` manifest that describes them.
2. The app checks that manifest when it opens. If it is up to date or offline, nothing happens.
3. When there is a newer version, the state becomes `Available`, with the version and release notes to show.
4. When the user accepts, the updater downloads the APK, verifies it and hands it to Android.
5. Android replaces the app and closes it. Saved data stays.

# How it Really Works

- It requests the manifest address over HTTPS with no identifying data beyond what any HTTP request carries. It checks at startup and again when the app returns to the foreground, at most once an hour. A failed check is only logged, and is repeated the next time the app returns to the foreground.
- The first update needs a one-time permission. `install` first reports `Permission`, so the app can explain why. Calling it again opens the settings screen. The update continues when the user returns with permission granted.
- Android 12 and later can skip the confirmation for an app that updates itself, if the app declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION` and targets a recent enough SDK. Otherwise the state becomes `Confirming` while Android asks.
- Android does not reopen the app after replacing it. Tell the user to open it again.
- The APK is stored in the app's cache folder and is removed once a check finds it is no longer needed. A verified download is kept if the user declines, so trying again does not download it twice. An interrupted download starts over.
- Downloads run only while the process is alive. Nothing is scheduled in the background.
- Android itself also refuses an APK with a different signer or a lower version. The updater checks first so that it can report a clear reason.
- Google's developer verification does not cover direct installs yet. Once it does, updates to an unregistered app will fail unless they are installed over ADB or the user has turned on Android's one-time "advanced flow" on the device. See the [developer verification FAQ](https://developer.android.com/developer-verification/guides/faq).
- A manifest entry this version cannot read, such as an encrypted package or a later schema, counts as no update.

# Prerequisites

- Android 8.0 (API 26) or later.
- Every release signed with the same key, and with a higher `versionCode` than the one before.
- [Android SDK build tools](https://developer.android.com/tools/releases/build-tools), [`jq`](https://jqlang.org) and Bash to write the manifest.

# Installation

Rust apps add the crate for Android:

```toml
[target.'cfg(target_os = "android")'.dependencies]
gpui-mobile-updater = { git = "https://github.com/alexgorbatchev/gpui-mobile-updater", rev = "<commit>" }
```

Put it under `[dependencies]` instead to use `State` in an interface that also builds on a desktop.

Compile the Java files with your app's own. `cargo metadata` gives their location:

```sh
updater=$(dirname "$(cargo metadata --format-version 1 | jq -r '.packages[] | select(.name == "gpui-mobile-updater") | .manifest_path')")
javac -classpath "$ANDROID_JAR" -d classes "$updater"/android/java/io/github/alexgorbatchev/updater/*.java MyActivity.java
```

Declare the permissions and the manifest address in `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.INTERNET"/>
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>
<uses-permission android:name="android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION"/>
<application>
    <meta-data android:name="io.github.alexgorbatchev.updater.MANIFEST_URL"
        android:value="https://github.com/OWNER/REPO/releases/latest/download/update.json"/>
</application>
```

# Quick Start

Start one updater per process and keep it. The listener runs on another thread, so pass the state on to your interface.

```rust
use gpui_mobile_updater::{State, Updater};

// SAFETY: android-activity keeps both pointers valid while the app runs.
let updater = unsafe {
    Updater::start(app.vm_as_ptr(), app.activity_as_ptr(), move |state: State| {
        let _ = sender.try_send(state);
    })
}?;

// Later, when the user taps the button for the current state:
updater.install();
```

In Java:

```java
Updater updater = new Updater(activity, state -> runOnUiThread(() -> show(state)));
updater.install();
```

Write the manifest when you publish. Use the signed APKs exactly as you upload them, and attach `update.json` to the same release:

```sh
scripts/manifest.sh --notes notes.md \
    --base-url https://github.com/OWNER/REPO/releases/download/v1.4.0 \
    --output update.json app-arm64-v8a.apk app-x86_64.apk
```

# API

| Export | Description |
| :--- | :--- |
| `Updater::start(vm, activity, listener)` | Starts checking. Fails if the process already has an updater or the APK lacks the Java classes. |
| `Updater::install()` | Takes the next step: explains the permission, opens settings, downloads and installs, or tries again. |
| `Updater::cancel()` | Goes back to `Available`. Has no effect while Android is installing. |
| `State` | What to show. Available on every platform. |
| `Update` | The version, notes and download size of a release. |
| `Reason` | Why an update failed. |

| State | Suggested interface |
| :--- | :--- |
| `Idle` | Nothing |
| `Available` | An update button, then the notes |
| `Permission` | Why Android needs permission, and a button that calls `install` |
| `Downloading` | Progress from `done` and `update.size`, and a button that calls `cancel` |
| `Installing` | A reminder to open the app again |
| `Confirming` | A pointer to Android's prompt, with `install` to ask again |
| `Failed` | The reason, with `install` to try again |

# Release manifest

| Field | Type | Description |
| :--- | :--- | :--- |
| `schema` | number | `1`. Other values are ignored. |
| `versionCode` | number | Offered only if higher than the installed one |
| `versionName` | string | Shown to people |
| `minSdk` | number | Lowest Android API level the release runs on |
| `notes` | string | Plain-text release notes |
| `apks` | object | One entry per ABI, or `universal`, each with an HTTPS `url`, `size` in bytes and `sha256` |

# License

[MIT License](LICENSE) (c) 2026 Alex Gorbatchev
