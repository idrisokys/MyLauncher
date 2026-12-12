# MyLauncher (MyL)

**English** · [Türkçe](README.md) · Ecosystem: [docs/ECOSYSTEM.md](docs/ECOSYSTEM.md)

An Android (10+, arm64-v8a) phone launcher with a notes/links folder ("My Notes"), gallery, file manager and **Quick Share** — the same local-network protocol as the Plan (macOS) and ATV Basic (Android TV) apps.

The UI language follows the device language: Turkish on Turkish devices, English otherwise. Texts go through `L("türkçe", "english")` (`app/.../myl/Strings.kt`) in code and `res/values` (English) / `res/values-tr` (Turkish) for manifest labels and shortcuts. Only `tr` and `en` are packaged (`localeFilters`).

```
appops set github.idrisokys.myl PROJECT_MEDIA allow
```

## Rust native library

Heavy work (file scanning, search, ZIP, snippets, thumbnails) lives in the Rust crate under `native/`. To build locally:

```
rustup target add aarch64-linux-android
cargo install cargo-ndk --locked
gradle assembleRelease      # the buildRust task produces the .so automatically (ANDROID_NDK_HOME required)
```

If `cargo-ndk` is missing the app still builds and runs with the old Kotlin code.

### Quick Share / Link and Download sync (Rust, SHARED with Plan)

The receiving server, file sending and Link/Download sync are in the `qshare_core/` crate, which is **the same as the macOS app Plan's** (std only, dependency-free). There are no longer separate copies in two projects. `native/src/share_jni.rs` is only the JNI bridge; Kotlin uses `Native.serverStart / serverPoll / send / sync`. If `libmylnative.so` is missing or a call fails, the old Kotlin code takes over. The wire protocol is identical to the Kotlin version.

Android-specific behaviour is chosen by configuration in `qshare_core`: Download scope (`X-Root: dl`), moving deleted items to the `.onemsiz` folder, `name_1.ext` naming, syncing hidden folders in Link, connection started/finished events (Wi-Fi/CPU lock) and sending from a file descriptor (`content://`).

Tests: `cd qshare_core && cargo test --release` (protocol + sync, end-to-end) and `cd native && cargo test --release`.

`qshare_core` sits in the same directory in each repo. To manage it from one source use a git submodule: `git submodule add <qshare_core-repo-url> qshare_core` (add `submodules: true` to the `actions/checkout` step in CI).

## Rust speed work (latest additions)

- `qshare_core/mdns.rs` + `Native.mdnsBrowse`: device discovery now also runs in parallel in Rust (`Discovery.browse`) in addition to NsdManager; NsdManager keeps running as a fallback.
- `qshare_core/share/server.rs`: the receiving server uses a blocking `accept` (the 40 ms polling is gone).
- `native/src/tree.rs` + `Native.walkForSearch`: the `Store.search` folder walk is in Rust (order, pinning, folder-name matching); the Kotlin walk is used when Rust is unavailable.
- `native/src/thumbcache.rs` + `Native.thumbGet/thumbPut/thumbTrim`: gallery thumbnails and video frames are cached as JPEG under `cacheDir/thumbs` (96 MB limit; transparent images are not cached).
- `GalleryActivity`: a single `lastModified()` per file in sort comparisons; `CropWallpaperActivity.render()` runs on a background thread.

These changes were written in an environment without the Rust compiler / Android SDK: the first CI run may report build errors.

## Auto-sync

While Quick Share is on (when the service starts and when the network arrives/changes), `NoteSync.autoScan` scans for devices and syncs the Link folder with the open devices found; it stays silent if nothing differs. Repeated triggers within 20 s are merged. Logs: logcat tag `QS`.
