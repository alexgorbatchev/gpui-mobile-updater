`gpui-mobile-updater` lets an Android app update itself from GitHub Releases. It is for apps distributed as APKs rather than through a store, written in Rust with [GPUI](https://www.gpui.rs) or in plain Java.

# What It Does

- **Checks only when asked**: Does nothing by default. Your app checks on demand, on a schedule such as once a week, or both.
- **Finds updates**: Reads a small manifest attached to the latest GitHub release. No server, account or API token is needed.
- **Says what changed**: Every release carries notes, already split into paragraphs and list items for your interface to draw.
- **Downloads only what changed**: Fetches a small patch instead of the whole APK when the release has one for the installed version. Any problem with it leads to the whole APK. Patches are optional.
- **Works from a public place**: Can encrypt what you publish, for an app that contains private data and has no server to protect it. Optional.
- **Verifies before installing**: Checks the size, SHA-256, package name, version and signer, and refuses anything that is not a newer version of the same app.
- **Handles Android's side**: Walks through the permission to install apps, the confirmation and cancellation, and keeps downloading while the app is away.
- **Leaves the interface to you**: Reports what is happening as a single state. Your app decides what to draw and when.
- **Packages without Gradle**: Ships as a few Java files to compile next to your own, plus an optional Rust crate.

# How It Works

1. You publish a release with your signed APKs and an `update.json` manifest that describes them.
2. The app asks for a check, or sets how often to check.
3. When there is a newer version, the state becomes `Available`, with the version and release notes to show. If the app asked for the check itself, it also learns that it is up to date or that the check failed.
4. When the user accepts, the updater downloads the APK, or a patch that turns the installed APK into the new one. It verifies the result and hands it to Android.
5. Android replaces the app and closes it. Saved data stays.

# How it Really Works

- It requests the manifest address over HTTPS with no identifying data beyond what any HTTP request carries. It does so only when the app calls `check` or `check_every`. A scheduled check that fails or finds nothing is only logged. `check` always reports its result.
- A schedule is a limit, not a timer. `check_every` compares the last check, which is remembered between runs, with the interval. It does so when called and each time the app returns to the foreground. With a weekly schedule, an app opened three weeks after its last check checks once, and then not again for a week. An app that stays closed does not check at all.
- A check counts once the server answers, even with an error. While the device is offline, a due check is repeated the next time the app returns to the foreground.
- The last manifest is remembered too, so a release that was found stays on offer after a restart without another request.
- The first update needs a one-time permission. `install` first reports `Permission`, so the app can explain why. Calling it again opens the settings screen. The update continues when the user returns with permission granted.
- Android 12 and later can skip the confirmation for an app that updates itself, if the app declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION` and targets a recent enough SDK. Otherwise the state becomes `Confirming` while Android asks.
- Android does not reopen the app after replacing it. Tell the user to open it again.
- The APK is stored in the app's cache folder and is removed once a check finds it is no longer needed. A verified download is kept if the user declines, so trying again does not download it twice.
- Android's `DownloadManager` fetches the APK or the patch, so a download goes on while the app is in the background, and even if Android ends its process. Android shows its progress in a notification. The app installs the update once it runs again: when the user returns to it, or when it next starts an updater.
- A download waits while the device is offline and picks up where it stopped. The state stays `Downloading` meanwhile. Removing the download through Android's notification has the effect of `cancel`.
- A patch is used if the manifest lists one for the installed version and the device has free space for three times the APK that the patch makes. It takes the place of the APK in every state, so `update.size` is the size of the patch.
- The APK that a patch makes passes the same checks as a downloaded one, against its own size and SHA-256 from the manifest.
- If a patch cannot be downloaded or applied, or Android refuses its result, the download of the whole APK starts by itself. The state goes back to `Downloading` with `done` at 0 and `update.size` at the size of the APK. An update that device policy or a security scanner blocks is not tried again this way.
- An encrypted download is checked as it arrived, opened in the app's cache folder, and checked again as an APK. `DownloadManager` never holds the unencrypted file.
- An app that lacks the key for an encrypted release, or has another one, still offers the release. `install` then ends in `Failed` with `Reason::Incompatible`. Without a key it downloads nothing.
- Checks run only while the app does. Nothing schedules them in the background.
- Android itself also refuses an APK with a different signer or a lower version. The updater checks first so that it can report a clear reason.
- Google's developer verification does not cover direct installs yet. Once it does, updates to an unregistered app will fail unless they are installed over ADB or the user has turned on Android's one-time "advanced flow" on the device. See the [developer verification FAQ](https://developer.android.com/developer-verification/guides/faq).
- A manifest entry this version cannot read, such as an unknown encryption or a later schema, counts as no update.

# Prerequisites

- Android 8.0 (API 26) or later.
- Every release signed with the same key, and with a higher `versionCode` than the one before.
- [Android SDK build tools](https://developer.android.com/tools/releases/build-tools), [`jq`](https://jqlang.org), `unzip` and Bash to write the manifest.
- To make patches or encrypt, also [Rust](https://rustup.rs) and build tools 35 or later. Apps in plain Java need Rust only on the computer that publishes.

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
use std::time::Duration;

// SAFETY: android-activity keeps both pointers valid while the app runs.
let updater = unsafe {
    Updater::start(app.vm_as_ptr(), app.activity_as_ptr(), move |state: State| {
        let _ = sender.try_send(state);
    })
}?;

// Optional: check when the last check is at least a week old.
updater.check_every(Duration::from_secs(7 * 24 * 60 * 60));

// Optional: check now, for example from a button in the settings.
updater.check();

// Later, when the user taps the button for the current state:
updater.install();
```

In Java:

```java
Updater updater = new Updater(activity, state -> runOnUiThread(() -> show(state)));
updater.checkEvery(TimeUnit.DAYS.toMillis(7));
updater.check();
updater.install();
```

Write the manifest when you publish. Use the signed APKs exactly as you upload them, and attach `update.json` to the same release:

```sh
scripts/manifest.sh --notes notes.md \
    --base-url https://github.com/OWNER/REPO/releases/download/v1.4.0 \
    --output update.json app-arm64-v8a.apk app-x86_64.apk
```

# Release notes

Every release has to say what changed, and your app has to show it with the offer.

`manifest.sh` turns the Markdown file into plain text. It fails if nothing is left besides headings.

- Each paragraph or list item becomes a note. Wrapped lines are joined, and nested items join the same list.
- Headings, images, links, bold and code marks are removed. The text of links stays.
- `scripts/notes.sh notes.md` prints the result, to read it before you publish.

In Rust, `update.notes` is an `Option<Notes>`. In Java, `release.notes` is a `List<Note>`.

```rust
if let Some(notes) = &update.notes {
    for note in notes {
        match note {
            Note::Paragraph(text) => paragraph(text),
            Note::Item(text) => bullet(text),
        }
    }
}
```

- In the state `Available`, show every note, in order. There is no limit on their number or length, so let them wrap and scroll. If your interface cannot scroll, end what does not fit with an ellipsis.
- Draw a bullet for each item. The text does not contain it.
- Notes are missing only from releases published before they were required: `None` in Rust, an empty list in Java. Offer such a release as well, and leave the notes out.

# Patches

To let installed apps download only the difference, pass the APKs of earlier releases as you published them. Repeat `--previous` for each version, and for each ABI if you publish several APKs:

```sh
scripts/manifest.sh --notes notes.md \
    --base-url https://github.com/OWNER/REPO/releases/download/v1.4.0 \
    --output dist/update.json \
    --previous old/v1.3.0/app.apk --previous old/v1.2.0/app.apk \
    dist/app.apk
```

It writes the patches next to `update.json` and prints their paths. Attach them to the release, along with the APKs. `gh release download v1.3.0 --pattern '*.apk' --dir old/v1.3.0` fetches an earlier APK from GitHub.

A patch works on unpacked files, because a small change to a file alters most of its compressed form. The phone cannot compress the result again and be sure to get the bytes you signed. So a patch is small only if it produces an APK that stores its files uncompressed:

| Your APK | What to do |
| :--- | :--- |
| Stores native libraries and `classes.dex` uncompressed. The Android Gradle plugin does so from `minSdk` 28. | Nothing more. |
| Compresses `classes.dex` only. The Android Gradle plugin does so from `minSdk` 23. | Optional: make an uncompressed copy. Without it, each patch contains the compressed `classes.dex` if that changed. |
| Compresses native libraries, with `useLegacyPackaging` or packaging of your own. | Make an uncompressed copy. |

One command makes the copy. It takes the options of `apksigner sign`, to sign the copy with the same key:

```sh
scripts/stored.sh dist/app.apk copy.apk --ks release.p12 --ks-pass env:PASSWORD
```

Pass it as `--stored copy.apk` in addition to `dist/app.apk`. Do not publish it. Phones get the copy through patches, while whole downloads stay as small as before. Later patches work from either form.

- The copy loads its native libraries from the APK, as with `android:extractNativeLibs="false"`. Do not use it if your app opens or runs files in `nativeLibraryDir`.
- An app with large native libraries takes less space once it is installed from the copy, because Android does not unpack them a second time.
- Making a patch takes memory of about 20 times the unpacked size of the APK: 1.6 GB and half a minute for an app of 80 MB.
- Patches from more versions help people who update rarely. Everyone else downloads the whole APK.

# Encryption

Anyone can unpack an APK from a public release. If yours contains private data, such as the address of your server, encrypt what you publish. The app then needs the key once, from a build that you install by hand. This suits an app for yourself or a few people, because everyone with that build can read every release.

1. Make a key for each app, and keep it out of your repository. Without it, installed apps cannot open another release.

   ```sh
   openssl rand 32 >update.key
   ```

2. Add the key to a copy of your signed APK. The options are those of `apksigner sign`, to sign the copy with the same key as the APK. This needs `zip` and build tools 35 or later.

   ```sh
   scripts/with-key.sh update.key app.apk app-with-key.apk --ks release.p12 --ks-pass env:PASSWORD
   ```

3. Install the copy on each phone, over the app if it is there already, and open it once. Never publish it.

   ```sh
   adb install -r app-with-key.apk
   ```

4. Pass the key whenever you write the manifest, with the APKs that do not contain it. `--previous` and `--stored` work as before.

   ```sh
   scripts/manifest.sh --notes notes.md \
       --base-url https://github.com/OWNER/REPO/releases/download/v1.4.0 \
       --output dist/update.json --key update.key app.apk
   ```

It writes the encrypted APKs and patches next to `update.json` and prints their paths. Attach only those to the release. The version, the notes and the file names stay readable.

- The build that contains the key has it as the asset `update.key`. When the app creates its updater, it copies the key to its `noBackupFilesDir`, where later versions find it. `manifest.sh` refuses an APK with that asset.
- To replace a key, install a build that contains the new one. Clearing the app's data deletes the key, so install such a build again after that.
- The first update after a build with the key downloads the whole APK, because that build is not one you published.
- An APK or a patch can be up to 128 MiB before encryption.
- An app with a version of this updater before 0.4.0 does not see encrypted releases.

# API

| Export | Description |
| :--- | :--- |
| `Updater::start(vm, activity, listener)` | Starts without checking. Fails if the process already has an updater or the APK lacks the Java classes. |
| `Updater::check()` | Checks once, now, and reports the result. Does nothing during an update. |
| `Updater::check_every(interval)` | Checks when the last check is at least this old. `Duration::ZERO` turns the schedule off. |
| `Updater::install()` | Takes the next step: explains the permission, opens settings, downloads and installs, or tries again. |
| `Updater::cancel()` | Goes back to `Available`. Has no effect while Android is installing. |
| `State` | What to show. Available on every platform. |
| `Update` | The version, notes and download size of a release. The size changes if a patch fails. |
| `Notes`, `Note` | What changed, as paragraphs and list items. See [Release notes](#release-notes). `Notes::parse` makes examples for tests. |
| `Reason` | Why an update failed. |

| State | Suggested interface |
| :--- | :--- |
| `Idle` | Nothing |
| `Available` | An update button, and all of the notes, which are required |
| `Permission` | Why Android needs permission, and a button that calls `install` |
| `Downloading` | Progress from `done` and `update.size`, and a button that calls `cancel` |
| `Installing` | A reminder to open the app again |
| `Confirming` | A pointer to Android's prompt, with `install` to ask again |
| `Failed` | The reason, with `install` to try again |
| `Checking` | That a check is running. Follows `check`, never a schedule. |
| `Current` | That the app is up to date |
| `Unreachable` | That the check failed, with `check` to try again |

# Release manifest

| Field | Type | Description |
| :--- | :--- | :--- |
| `schema` | number | `1`. Other values are ignored. |
| `versionCode` | number | Offered only if higher than the installed one |
| `versionName` | string | Shown to people |
| `minSdk` | number | Lowest Android API level the release runs on |
| `notes` | string | What changed, as plain text. Each line is a paragraph, or a list item if it starts with `•`. Blank lines mean nothing. Required, but a release without it is still offered. |
| `apks` | object | One entry per ABI, or `universal`, each with an HTTPS `url`, `size` in bytes and `sha256` of the download, and optionally `encryption` and `patches` |

| Field of an encrypted APK | Type | Description |
| :--- | :--- | :--- |
| `encryption` | string | `ANDAPK1`. The APK is ignored with any other value. |
| `apk` | object | The `size` in bytes and `sha256` of the APK inside |

| Field of `patches` | Type | Description |
| :--- | :--- | :--- |
| `base` | string | What the patches apply to: `contents` for the unpacked files of the installed APK, or `apk` for the APK with its compressed files unpacked after it. Patches with any other value are ignored. |
| `size`, `sha256` | number, string | The APK that every patch produces |
| `from` | object | One entry per `versionCode` a patch applies to, each with an HTTPS `url`, `size` in bytes and `sha256` of the download. An encrypted patch also has `encryption`, and is ignored if that is not `ANDAPK1`. |

`ANDAPK1` is a header followed by records. The header is 24 bytes: `ANDAPK1` and a line feed, 8 random bytes, then the `versionCode` of the release and the size of the content as big-endian 32-bit integers. The content follows in records of 1 MiB, the last one shorter, each encrypted with AES-256-GCM and followed by its 16-byte tag. The nonce of a record is the 8 random bytes and its number from 0 as a big-endian 32-bit integer. The header is the additional data of every record.

# License

[MIT License](LICENSE) (c) 2026 Alex Gorbatchev
