# MyLauncher (MyL)

**English** · [Türkçe](README.md) · [Home screen operation](docs/HOME_SCREEN.en.md) · [Ecosystem](docs/ECOSYSTEM.md)

MyLauncher is a launcher app for Android phones. The app has these functions:

- My Notes: a folder for notes and links
- My Gallery
- My Files
- Quick Share
- A file server

Quick Share uses the same local-network protocol as the Plan app (macOS) and the ATV Basic app (Android TV).

![Ecosystem](docs/architecture-en.png)

## Requirements

- Android 10 (API 29) or later
- A device with an arm64-v8a processor

## Language

The app uses the language of the device. On a Turkish device, the app shows Turkish. On all other devices, the app shows English. The app has only the `tr` and `en` languages (`localeFilters`).

Information for developers:

- In code, use `L("türkçe", "english")` (`app/.../myl/Strings.kt`).
- For manifest labels and shortcuts, use `res/values` (English) and `res/values-tr` (Turkish).

## Use

For full instructions, read [Home screen operation](docs/HOME_SCREEN.en.md).

The top bar has five items. Touch an item to start its main function. Touch and hold an item to start its second function.

| Item | Touch | Touch and hold |
|---|---|---|
| Camera | Opens My Gallery | Opens the default camera app |
| Date number | Sets Quick Share to on or off | Shows the available devices |
| Search box | Type text to search | Not applicable |
| Folder | Opens My Files | Opens the menu |
| Pencil | Opens My Notes | Starts or stops the file server |

## Quick Share

Quick Share sends files between devices on the same local network. It needs no cloud and no account.

To send files to a device:

1. Connect the devices to the same Wi-Fi network.
2. Touch the date number. The number becomes green.
3. Touch and hold the date number.
4. Touch the name of the device.
5. Select the files.

The files go to the Download folder of that device. The app does not overwrite a file that has the same name. The app adds `_1` to the name of the new file (`name_1.ext`).

If the app does not have file access, the permission screen opens. Give the permission.

### Automatic sync

When Quick Share is on, `NoteSync.autoScan` looks for devices. The scan starts in these cases:

- The service starts.
- The network arrives.
- The network changes.

The app syncs the Link folder with each open device that it finds. If there is no difference, the app does nothing. The app merges triggers that occur within 20 seconds. The logcat tag is `QS`.

## File server

WARNING: THE FILE SERVER USES HTTP WITHOUT ENCRYPTION. USE IT ONLY ON A NETWORK THAT YOU TRUST. STOP IT AFTER USE.

The file server is read-only. It accepts only the `GET`, `HEAD`, `PROPFIND` and `OPTIONS` methods. It uses port 8080. The root folder is `<main storage>/server`.

To start or stop the file server, touch and hold the pencil icon. When the server is on, the pencil icon is blue. The notification shows the address of the server (`http://<ip>:8080`).

## Permission command

To give the app the `PROJECT_MEDIA` app operation, run this command on the device (for example, with `adb shell`):

```
appops set github.idrisokys.myl PROJECT_MEDIA allow
```

## Build

### Rust native library

The Rust crate in `native/` does the heavy work. This work includes file scan, search, ZIP, text snippets and thumbnails.

To build the app on your computer:

1. Install the Rust target:
   ```
   rustup target add aarch64-linux-android
   ```
2. Install `cargo-ndk`:
   ```
   cargo install cargo-ndk --locked
   ```
3. Set the `ANDROID_NDK_HOME` variable.
4. Build the release APK:
   ```
   gradle assembleRelease
   ```

The `buildRust` task makes the `.so` file automatically.

If `cargo-ndk` is not installed, the app still builds. The app then uses the Kotlin code instead of the Rust code. The app also uses the Kotlin code if the `.so` file is missing or a Rust call fails.

### Signing

1. Copy `keystore.properties.example` to `keystore.properties`.
2. Enter your own keystore data in the new file.

If `keystore.properties` does not exist, Gradle signs the release APK with the debug key.

Do not add `keystore.properties` to Git.

### Automatic build (CI)

The `build.yml` workflow builds the APK. It starts when you push to `main` or `master`. You can also start it by hand from the Actions tab.

The workflow does these steps:

1. It runs the tests of `qshare_core/` and `native/`.
2. It builds the release APK.
3. It publishes the file `Myl.apk` as a release. The title of the release is the subject of the last commit.

### Tests

```
cd qshare_core && cargo test --release
cd native && cargo test --release
```

The `qshare_core` tests do a full protocol and sync test.

## Shared core (`qshare_core`)

The `qshare_core/` crate has the receiving server, the file sending function and the Link and Download sync. It is the same crate as in the Plan app. It uses only `std` and has no dependencies.

`native/src/share_jni.rs` is the JNI bridge. Kotlin uses `Native.serverStart`, `Native.serverPoll`, `Native.send` and `Native.sync`. The wire protocol is the same as in the Kotlin version.

You select Android-specific behavior with the configuration of `qshare_core`:

- The Download scope (`X-Root: dl`)
- Deleted items move to the `.onemsiz` folder.
- The `name_1.ext` naming
- The sync of hidden folders in Link
- Events for the start and end of a connection (Wi-Fi and CPU lock)
- Sending from a file descriptor (`content://`)

Each repository has its own copy of `qshare_core/` in the same directory. To keep one source, use a Git submodule:

1. Run `git submodule add <qshare_core-repo-url> qshare_core`.
2. In the CI workflow, add `submodules: true` to the `actions/checkout` step.

## Speed improvements

- `qshare_core/mdns.rs` and `Native.mdnsBrowse`: Rust finds devices in parallel with `NsdManager`. `NsdManager` stays as a backup.
- `qshare_core/share/server.rs`: the receiving server uses a blocking `accept`. The 40 ms polling is removed.
- `native/src/tree.rs` and `Native.walkForSearch`: Rust does the folder walk for `Store.search`. The Kotlin walk is the backup.
- `native/src/thumbcache.rs` and `Native.thumbGet`, `Native.thumbPut`, `Native.thumbTrim`: the app saves gallery thumbnails and video frames as JPEG files in `cacheDir/thumbs`. The limit is 96 MB. The app does not cache transparent images.
- `GalleryActivity`: the sort uses one `lastModified()` call for each file.
- `CropWallpaperActivity.render()`: it runs on a background thread.

Note: These changes were written in an environment that had no Rust compiler and no Android SDK. The first CI run can show build errors.

## License

See the [LICENSE](LICENSE) file. The Figtree font license is in `FONT-LICENSE-Figtree-OFL.txt`.
