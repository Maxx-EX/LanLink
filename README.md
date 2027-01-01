# LanLink

**LAN-only file transfer for Android. No server, no cloud, no account — two devices talk directly over Wi-Fi.**

Built with Kotlin + C (NDK). Every byte travels device-to-device on your local network, and every file is verified with SHA-256 before it is accepted.

[简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Français](README.fr.md) · [Español](README.es.md)

---

## Download

Latest build: **https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk**

The link is fixed — every release overwrites the same asset name, so it always serves the newest build.
Version manifest: https://raw.githubusercontent.com/Maxx-EX/LanLink/main/update.json

- Minimum: Android 7.0 (API 24)
- Target: Android 14 (API 34)
- ABI: arm64-v8a, armeabi-v7a, x86_64, x86
- Signed release APK, about 2 MB

## What it does

**Transfer**
- Finds devices on the same Wi-Fi automatically (UDP broadcast, 2 s heartbeat, 7 s timeout)
- Send any file type through the system picker — video, documents, archives, apps; no storage permission required
- Send plain text; one tap on the other side to copy
- Live progress, speed and ETA, per-task cancel
- **True resume**: an interrupted transfer continues from the exact byte, never from zero
- **Survives network drops**: if Wi-Fi dies mid-transfer it waits (up to 10 minutes, 40 retries) and reconnects by itself the moment the network returns, even when the peer's IP changed
- Manual start: auto-start can be switched off, then you open the receiving service yourself
- Cross-subnet: add a peer by IP when broadcast cannot reach it

**Optional encryption**
- Set a passphrase in the menu and file data is encrypted on the wire with AES-256-CTR
- Every connection derives its own key from both sides' random nonces; the passphrase itself is never sent
- Mismatched passphrases fail the handshake with a clear message — it never silently falls back to plaintext
- Resume still works on encrypted transfers: offsets need not be 16-byte aligned

**Pull from a peer**
- Tap any device → **Browse peer files**: the list comes straight from that device's receiving folder
- Pick a file and it is pulled to you — the peer only sends, you decide what to take
- Resumable like a normal transfer: the partial file is kept and the next attempt continues from the last byte
- Whole-file SHA-256 verified, same-name protection applies

**Integrity**
- Whole-file SHA-256 verified; a mismatch is discarded, never half-written into your library
- Same-name files become `name (1).bin` — nothing is overwritten

**Downloads**
- Built-in multi-threaded HTTP downloader (1 / 4 / 8 / 16 threads, or smart auto)
- HTTP Range segments; servers without Range fall back to a single stream
- Resumable — per-segment offsets are stored next to the file
- Foreground service with a live progress notification

**Interface**
- Liquid-glass UI whose blur is computed in our own C kernel (three-pass box blur), so it is a **real blur on Android 7/8/9 as well**, not a translucent fake
- Three pages with a glass bottom bar: Transfer / Download / Files
- Received files can be opened, shared, deleted, or **exported to the system Downloads folder** so gallery, WPS and media players can see them
- Built-in diagnostics log page; errors and crash stacks are captured and can be shared

## Protocol

Line-based text protocol over TCP, base64 for anything non-ASCII.

```
Discovery   UDP 8989  "LANLINK1|uuid|b64(name)|port|"  every 2 s
Transfer    TCP 8988, one connection can carry several files

C: HELLO 1 <uuid> <b64 name>
S: WELCOME 1 <b64 name>
C: FILE <b64 name> <size> <key16>        key = sha256(name|size|mtime)[:16]
S: READY | RESUME <n> | ALREADY
C: <remaining bytes>
C: <sha256 hex of the whole file>
S: OK

Errors: ERR <code> <reason>
  1 interrupted (+bytes actually written)  5 checksum
  6 no space   10 cancelled   11 server full
  12 text too long   3 line too long   8 rename failed   9 oom
```

Part files are stored as `.llpart_<key>_<size>.part` with a `.sha` snapshot beside them, so a resumed transfer continues hashing instead of re-reading the whole file.

## Build

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

- AGP 8.4.2, Kotlin 1.9.24, Gradle 8.7, JDK 17
- compileSdk / targetSdk 34, minSdk 24
- NDK 26.3.11579264, CMake 3.18, C11, no third-party libraries

## Source layout

```
app/src/main/cpp/
  lanlink.c            discovery, server, client, file writing, resume
  sha256.c             self-contained SHA-256
  glass.c              liquid-glass blur kernel (box blur x3)
app/src/main/java/com/lanlink/app/
  NativeBridge.kt      JNI bridge (method names are part of the ABI)
  TransferService.kt   foreground service, multicast + Wi-Fi + CPU locks
  DownloaderService.kt built-in multi-thread downloader
  LanBus.kt            cross-thread state
  LiquidGlass.kt       glass background and panel drawing
  Logs.kt              ring-buffer log and crash capture
  MainActivity.kt      UI and send flow
```

## Privacy

No analytics, no telemetry, no account. Files are never uploaded anywhere. Network access is used only for LAN discovery, the transfer port, and — if you explicitly start one — an HTTP download you pasted yourself.

## License

MIT
