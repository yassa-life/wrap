# Wrap

Link your Android phone and your Windows laptop over a direct, peer-to-peer
connection — no account, no cloud relay in the middle. Send files, share the
clipboard, unlock the laptop, use the phone as a remote, and more.

Everything runs over an [iroh](https://www.iroh.computer/) P2P link between the
two devices. A single Rust engine (`core`) does the networking and is shared by
both sides: it's compiled into the Windows desktop app and into a native library
for the Android app.

## Features

- **Pair once** — scan a QR code (or open a `wrap://pair` link) to connect the
  phone and laptop. The link is remembered.
- **Send files both ways** — share straight from the Android share sheet
  ("Send to laptop"), or push files from the laptop to the phone.
- **Clipboard sync** — copy on one device, paste on the other. A Quick Settings
  tile sends the current clipboard with one tap.
- **Unlock the laptop from the phone** — confirm with biometrics on the phone to
  sign in to Windows.
- **Remote control** — use the phone as a mouse/keyboard and view the laptop
  screen.
- **Ring to find** — ring either device at full volume, and silence it from
  either side.
- **Find the phone** — locate it on small networks via the gateway and a
  signal-strength finder.
- **AR distance** — measure short distances with the phone camera (ARCore).
- **Resource & network monitor** — data usage, network facts, and a speed test.
- **Files** — browse and clean up files on the phone.
- **Home-screen widgets** — Laptop and Today widgets, plus lock / everyday
  shortcuts.

## Download

Grab the latest `app-release.apk` from the
[Releases](../../releases) page and sideload it.

- **Requires Android 12 (API 31) or newer**, `arm64-v8a` device.
- The release APK is **signed with a debug key** for easy sideloading/testing.
  It is not a Play Store build — replace the signing config with your own upload
  key before publishing anywhere.
- The Windows desktop side (`Wrap.exe`) is built from `desktop/` — see below.

## Project layout

| Path       | What it is                                                                 |
|------------|----------------------------------------------------------------------------|
| `core/`    | Rust engine shared by both ends. JSON in, JSON out (`Core::call`). Pairing, queue, routing and transfer over iroh. |
| `desktop/` | Windows tray app (`Wrap.exe`): local server, clipboard, screen capture, QR pairing, native Windows integration. |
| `unlock/`  | Windows unlock helper (`cdylib`) used to sign in to the laptop from the phone. |
| `android/` | Jetpack Compose app (`app.wrap`). Uses Shizuku for elevated actions and ARCore for distance. |

## Building

### Desktop (Windows)

```powershell
cargo build --release --bin Wrap
```

The binary lands in `target/release/Wrap.exe`.

### Android

The Android app links the Rust core as a native library, so build that first
with [`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk) (target `arm64-v8a`),
which places `libwrapcore.so` into `android/app/src/main/jniLibs/arm64-v8a/`.
Then assemble the APK with Gradle:

```powershell
# from android/
gradle assembleRelease
```

The APK is written to
`android/app/build/outputs/apk/release/app-release.apk`.

**Prerequisites:** Rust toolchain with the `aarch64-linux-android` target,
Android SDK + NDK, and `cargo-ndk`. Point `android/local.properties` at your SDK
(`sdk.dir=...`).

## Notes

- `minSdk` 31, `targetSdk` 37, single ABI (`arm64-v8a`).
- Private keys, keystores, and build output are kept out of this repo via
  `.gitignore` — bring your own signing key to publish.
