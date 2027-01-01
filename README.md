<div align="center">

# Wrap

**Your phone and your laptop, wrapped into one device.**

Pair them once, then send files either way, share the clipboard, unlock the
laptop with your fingerprint, use the phone as a trackpad, watch the laptop
screen, ring a lost device, and more — over a direct, end-to-end-encrypted link,
with **no account and no server in the middle**.

`arm64-v8a` Android 12+  ·  Windows laptop  ·  Rust + Jetpack Compose

</div>

---

## Table of contents

- [Why Wrap](#why-wrap)
- [What it can do](#what-it-can-do)
- [How it works](#how-it-works)
  - [One engine, two devices](#one-engine-two-devices)
  - [The link: iroh, direct-first](#the-link-iroh-direct-first)
  - [Pairing](#pairing)
  - [Knowing when it's safe to spend mobile data](#knowing-when-its-safe-to-spend-mobile-data)
  - [File transfer](#file-transfer)
  - [Remote control & screen](#remote-control--screen)
  - [Unlocking Windows from your phone](#unlocking-windows-from-your-phone)
  - [The `.wrap` design file](#the-wrap-design-file)
- [Phone-only extras](#phone-only-extras)
- [Download](#download)
- [Repository layout](#repository-layout)
- [Building from source](#building-from-source)
- [First run](#first-run)
- [Security notes](#security-notes)
- [Status & limitations](#status--limitations)

---

## Why Wrap

Most "link your phone to your PC" tools route your files and screen through a
company's cloud, tie everything to an account, and stop working the moment that
service does. Wrap takes the opposite approach: the two devices talk **directly
to each other**. On the same Wi-Fi they find each other on the LAN; over a USB
cable or the phone's hotspot they find each other at the gateway; and when
nothing else works they fall back to an encrypted relay — but your data is
sealed end to end the whole time and no account is ever created.

The trick that makes this maintainable is that **both ends run the same engine**.
The networking, pairing, queueing and file logic live in one small Rust library
(`core`) that is compiled into the Windows app *and* into a native library inside
the Android app. The phone and the laptop are, quite literally, running the same
code — they just wire different hardware to it.

## What it can do

| | Feature | What it does |
|---|---|---|
| 📁 | **Send files both ways** | Share straight from the Android share sheet ("Send to laptop"), or push files/folders from the laptop. Transfers are chunked, checksummed, queued and **resumable**. |
| 🗂️ | **Laptop files on the phone** | Browse the laptop's shared folders with previews, and download files or whole folders. Read-only, off by default, and it asks for your fingerprint. |
| 🖼️ | **Photo backup folder** | Move photos to `Pictures/Laptop backup` and they are copied to the laptop by themselves, then moved to `Copied` once the checksum is confirmed. An exact copy that is already there is not stored twice. |
| 📋 | **Clipboard sync** | Copy on one device, paste on the other. A Quick Settings tile sends the current clipboard in one tap; "secret" clips are flagged so they aren't kept. |
| 🔓 | **Unlock the laptop** | Approve with a fingerprint on the phone to sign in to Windows — the password never leaves the laptop in the clear. |
| 🖱️ | **Remote control** | Use the phone as a trackpad + keyboard, and view the laptop screen as a live JPEG stream that only redraws when it changes. |
| 📷 | **Webcam** | The phone is a camera for the laptop: over Wi-Fi as "Wrap camera" (Windows 11, set up once when `Wrap.exe` asks or later on its page, which also shows it live), or over the cable on a supported phone. |
| 🔔 | **Ring to find** | Ring either device at full volume and silence it from either side. |
| 📡 | **Find the phone** | Locate it on small networks via the gateway, with an on-screen signal-strength finder. |
| 📏 | **AR tape measure** | Measure short distances with the phone camera — using the laser next to the camera where the phone has one, and ARCore otherwise. |
| 📊 | **Resource & network monitor** | Per-app data usage, live network facts (band, link speed, signal), and a real throughput speed test between the two devices. |
| 🧹 | **File cleaner** | Finds duplicates, large files, stale downloads, leftover APKs, empty folders and temp files. |
| 🧩 | **Home-screen widgets** | "Laptop" and "Today" widgets, plus lock / everyday shortcut buttons. |
| 🎨 | **Themeable dashboard** | The whole UI — colours, spacing, which cards and buttons appear — is driven by a shareable `.wrap` file. |

## How it works

### One engine, two devices

Everything the two devices do to each other goes through a single function:

```rust
// core/src/lib.rs
impl Core {
    pub fn call(&self, text: &str) -> String   // JSON in, JSON out
}
```

The UI layers (a Windows tray app serving a local web page, and a Jetpack Compose
app on Android) never speak the wire protocol themselves. They build a small JSON
object like `{"cmd":"send","paths":[...]}` or `{"cmd":"status"}`, hand it to
`Core::call`, and render the JSON that comes back. The engine owns the hard parts:

- a background **tokio** runtime with three long-lived tasks —
  `keep_connected` (redials missing peers with backoff), `run_queue` (drains the
  outgoing file queue, 3 transfers at a time), and the connection acceptor;
- a tiny **SQLite** database (`wrap.db`, via `rusqlite`) holding the device key,
  paired peers, settings and the durable transfer queue;
- an **event stream** the UI long-polls with `{"cmd":"next_event"}` for things
  like "a device came online", "paste this", "ring now", "someone wants to pair".

### The link: iroh, direct-first

Connectivity is built on [**iroh**](https://www.iroh.computer/). Each device has
a long-lived keypair; its public key *is* its address (an `EndpointId`). All
traffic runs over QUIC with the custom ALPN `wrap/1` and is encrypted end to end.

iroh tries hard to make a **direct** connection (LAN, hole-punched internet, or
the gateway of a hotspot/USB link) and only uses a relay as a fallback. Wrap
binds the **same UDP port every time** so that a peer's saved address keeps
working even on networks where the relay is blocked, and both sides dial each
other continuously — whichever can reach the other first wins the race.

```
┌───────────────┐        wrap/1 over QUIC (end-to-end encrypted)        ┌───────────────┐
│   Android app │  ░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░  │  Windows app  │
│ (Compose UI)  │   LAN  ·  hotspot/USB gateway  ·  hole-punch  ·  relay │ (tray + web)  │
├───────────────┤                                                        ├───────────────┤
│ libwrapcore.so│  ◄───────────────  same Rust `core`  ───────────────►  │   wrapcore    │
└───────────────┘                                                        └───────────────┘
```

### Pairing

Pairing is a one-time, human-confirmed handshake (`core/src/pairing.rs`):

1. The laptop generates a **one-time ticket** and shows it as a QR code and a
   `wrap://pair/<id>/<token>/<addrs>` link. The ticket is valid for 3 minutes.
2. The phone scans it and connects.
3. **Both screens display the same six-digit code.** That code is a BLAKE3 hash
   bound to *both* device keys and the one-time token, so it can't be guessed or
   replayed, and the token is consumed by the first attempt whether it succeeds
   or fails. You confirm, and the two devices remember each other for good.

### Knowing when it's safe to spend mobile data

Wrap is careful never to quietly burn through your mobile data
(`core/src/route.rs`). For every connection it classifies the active path as
**Local**, **Internet**, or **Relay**:

- A **local** path (private/link-local/loopback address) is always free — that's
  the same-Wi-Fi, hotspot or USB-tether case — so big transfers flow even when
  the phone is marked metered.
- An **internet** or **relay** path on a **metered** device is treated as costing
  data. Large transfers and the screen stream pause with a clear message until
  you tap **Allow data** for that device.

On top of that the phone has two modes, switched on Home or on the Link page:

- **Local only** (the default) uses no internet data. Relays and lookup are off,
  and the engine drops every packet that is not for the Wi-Fi, hotspot or cable
  around the phone. With none of those it sends nothing at all. The laptop is
  told, so it does not look for the phone over the internet either.
- **Data mode** adds the internet routes, so the devices reach each other from
  anywhere.

On a new network they find each other with one small broadcast
(`core/src/nearby.rs`) that only a linked device can recognise and answer.

There's a neat detail here: when a phone shares its connection, it gets a fresh
address on every reconnect, but it's always reachable as the **gateway** on the
port it already used — so Wrap probes `gateway:port` to re-find it instantly over
USB or hotspot.

### File transfer

Each file moves over its own encrypted QUIC stream (`core/src/transfer.rs`):
length-prefixed JSON header, then the bytes in 512 KiB chunks, then a checksum
and confirmation. Transfers are **durable and resumable** — the queue lives in
SQLite, a dropped connection just requeues the job, and a partial file is kept as
a `.wrap-part` so it can continue from the right offset. Incoming names are run
through a hardening pass (`safe_rel`) that strips `..`, control characters and
Windows reserved names like `CON`/`COM1`, so a sender can never write outside
your downloads folder.

### Remote control & screen

Mouse/keyboard events and screen frames travel as `hand` messages. The laptop
only acts on them while its owner has turned on **"Let my phone control this
laptop"** (`ui_control`) — the switch is re-checked on *every* message, so
flipping it off stops control instantly. Screen frames are JPEGs, and the phone
sends the hash of the last frame it saw (`seen`) so an unchanged screen costs
almost nothing to poll.

### Laptop files

Browsing uses the same `hand` messages with its own switch, **"Let my phone see
files on this laptop"** (`ui_files`). Only the folders you allow are reachable
(`desktop/src/files.rs`): every path is resolved first and must really be inside
one of them, so `..`, junctions and network paths are refused, and a folder that
holds `AppData` or Wrap's own keys cannot be shared. A download is an ordinary
transfer, queued by the laptop for the phone that asked.

### Unlocking Windows from your phone

This is the most involved piece (`desktop/src/unlock.rs` + the `unlock/` crate).
Your Windows password is sealed with DPAPI (encrypted for your account) **mixed
with a random key that only the phone keeps, behind your fingerprint**. Neither
device alone can reconstruct it.

The thing that actually signs you in is a **Windows Credential Provider** — a DLL
(`unlock/`) that Windows loads into the lock screen as `SYSTEM`. It's written to
never panic, block, or trust its caller, and it counts failed starts: after three
in a row it steps aside, so a bug there can never lock you out of your own
machine. Approving on the phone unseals the password and hands it to the lock
screen; a fresh key is then minted for next time.

### The `.wrap` design file

The entire interface is described by a single readable JSON document shared by
both devices (`core/src/wrap.rs`). It controls the theme (mode, accent,
background/surface/text colours, corner radius, spacing, font scale, line vs solid
icons) and which **cards** (`link`, `data`, `screen_time`, `battery`,
`wifi`, `storage`, `memory`, `backup`, `transfers`, `sensors`) and **action buttons** (`lock`, `unlock`, `touchpad`, `screen`, `ring`,
`send_files`, `clipboard`, `ping`, `usb`, `webcam`, `tether`, `cleaner`,
`safety`, `network`, `distance`) show up. It's strictly validated and versioned, so you can
redesign your dashboard and beam it to the other device with one tap.

## Phone-only extras

A few things only make sense on the handset, so they live entirely in the Android
app:

- **AR tape measure** — on phones with a laser autofocus/ToF sensor, Wrap opens
  the camera with the laser on and lets ARCore track movement in the same frame;
  the laser handles the plain, shiny surfaces ARCore can't.
- **Signal finder** — an AR view that drops a marker at chest height showing
  where Wi-Fi is strongest.
- **Per-app data usage** — reads Android's ~2-hour usage buckets the same way the
  system data screen does, split across network and time.
- **File cleaner** — duplicates (keeps the oldest), files over 100 MB, downloads
  untouched for 6 months, leftover APKs, empty folders and temp files.
- **Shizuku integration** — optional elevated actions (e.g. hotspot control) via
  [Shizuku](https://shizuku.rikka.app/) without root, filtered to stay within
  Binder's ~1 MB reply limit.

## Download

Grab the latest `Wrap-*.apk` from the [**Releases**](../../releases) page and
sideload it.

- Requires **Android 12 (API 31)+** on an **`arm64-v8a`** device.
- The release APK is **signed with a debug key** for easy sideloading — it is not
  a Play Store build. Replace the signing config with your own upload key before
  distributing it anywhere.
- The Windows side is `Wrap-*.exe` on the same page, or build it from `desktop/`
  (see below).

## Repository layout

| Path | Language | What it is |
|------|----------|------------|
| `core/` | Rust | The shared engine (`wrapcore`). `Core::call(json) -> json`. Owns pairing, the connection pool, the durable queue, routing and file transfer over iroh. Compiled to `libwrapcore.so` for Android and linked into the desktop binary. |
| `desktop/` | Rust | `Wrap.exe` for Windows: a tray icon plus a page served on `127.0.0.1` that only this user's browser can reach. Clipboard, screen capture (`jpeg-encoder`), file pickers, QR rendering, run-at-sign-in, per-app data usage. |
| `unlock/` | Rust | The Windows Credential Provider DLL (`cdylib`) that performs the actual lock-screen sign-in. Built first, then embedded into `desktop`. |
| `camera/` | Rust | The "Wrap camera" DLL (`cdylib`) that Windows' camera service loads. It only shows pictures that `desktop` hands it through a local pipe. Built first, then embedded into `desktop`. |
| `android/` | Kotlin | The Jetpack Compose app (`app.wrap`). Hosts `libwrapcore.so`, plus all the phone-only hardware features (camera/AR, sensors, usage stats, widgets, Quick Settings tile). |
| `core/tests/` | Rust | `two_devices.rs` — an integration test that spins up two engines and exercises pairing + transfer with the internet disabled. `local_only.rs` checks that Local only hangs up when no network is around and links again when there is. |
| `vendor/iroh/` | Rust | iroh 1.7.0 with two changes, marked `Wrap:`: network checks slow down when they keep failing, and a list of networks it may send to. |

## Building from source

### Desktop (Windows)

The desktop app embeds the credential-provider DLL, so build that first, then the
app:

```powershell
cargo build --release -p wrap-unlock -p wrap-camera --target x86_64-pc-windows-gnullvm
cargo build --release --bin Wrap
```

`Wrap.exe` lands in `target/release/`.

### Android

The app links the Rust core as a native library, so build that with
[`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk) first — it drops
`libwrapcore.so` into `android/app/src/main/jniLibs/arm64-v8a/` — then assemble
the APK with the Gradle wrapper:

```powershell
cargo ndk -t arm64-v8a -o android/app/src/main/jniLibs build --release -p wrapcore
cd android
.\gradlew.bat assembleRelease
```

The APK is written to
`android/app/build/outputs/apk/release/app-release.apk`.

**Prerequisites:** a recent Rust toolchain (the crates use edition 2024) with the
`aarch64-linux-android` target, the Android SDK + NDK, and `cargo-ndk`. Point
`android/local.properties` at your SDK with `sdk.dir=...`.

> **CI:** [`.github/workflows/android.yml`](.github/workflows/android.yml) runs
> exactly these steps on every push. After a push to `main` it asks the owner for
> the version name in an issue, which GitHub also emails. Answering `Wrap 1.0`
> releases that build under this name, marked as the latest.

## First run

1. Install `Wrap.exe` on the laptop and the APK on the phone.
2. On the laptop, open Wrap from the tray — it shows a **pairing QR code**.
3. On the phone, tap **Pair** and scan it.
4. Confirm the **six-digit code** matches on both screens. Done — they'll now
   reconnect automatically whenever they can reach each other.
5. Optional: on the laptop's Wrap page, turn on **phone control** and/or set up
   **phone unlock**.

## Security notes

- All traffic is end-to-end encrypted via iroh (QUIC + TLS); the relay, when
  used, only forwards opaque bytes.
- Pairing requires physical confirmation of a code bound to both device keys and
  a single-use token.
- Remote control is gated behind an explicit, instantly-revocable switch;
  unlocking is gated behind a phone-held key and your fingerprint.
- Laptop files are read-only for the phone, limited to folders you choose, and off
  until you turn them on.
- Private keys, keystores and build output are kept out of this repository by
  `.gitignore` — **bring your own signing key** to publish.
- The published APK is debug-signed and intended for personal/sideload use.

## Status & limitations

This is an early (`versionName 0.1`) personal project, and it shows in a few
places:

- **Windows-only** on the desktop side; **`arm64-v8a` only** on Android.
- Some flows currently assume **one laptop paired to one phone**.
- Phone unlock depends on a credential provider that integrates deeply with the
  Windows sign-in screen — set it up when you can test recovery, not on a machine
  you can't afford to be locked out of.

Issues and ideas are welcome.

## License

[MIT](LICENSE) © 2026 Harshitha Yasiru.
