<p align="center">
  <img src="sources/assets/etv_banner_1280x720.png" alt="ETV Banner" width="720" />
</p>

<h1 align="center">ETV</h1>

<p align="center">
  Clean, lightweight native Android TV &amp; touch IPTV player · No in-app updater · No telemetry
</p>

<p align="center">
  <a href="README.md">简体中文</a> | English | <a href="HISTORY.md">Changelog</a>
</p>

---

## Features

- **Multi-Protocol Playback & Automatic Fast Failover**
  - Powered by AndroidX Media3 ExoPlayer + FFmpeg software decoder (HLS/M3U8, DASH, RTSP, RTMP, HTTP Progressive) with hardware/software decoding toggle.
  - Fast error failover (2 retries per URL) and automatic backup source switching after 8 seconds of continuous buffering stall.
- **Curated Live-Verified ≥ 1080p Domestic Playlist**
  - Organized into 6 groups (`CCTV` first with `CCTV4K` / `CCTV8K` at the top, `Satellite`, `HK/MO/TW`, `Sports`, `Movies`, and `Local`).
  - Ships with **213 channels / 570 live-verified ≥ 1080p streams** filtered against VOD/`#EXT-X-ENDLIST` fakes, stalled loops (dual-sample rolling playlist check), and cross-channel mismatches, sorted with highest-resolution streams first.
- **175 Bundled Offline Channel Logos**
  - Trimmed, compressed transparent WebP logos bundled in `assets/logos/` for instant offline rendering with styled text-badge fallbacks.
- **Real-Time Network Quality HUD**
  - Persistent top-right status pill displaying a 4-bar color-coded signal indicator, actual ExoPlayer stream throughput, and clock—measured directly from player bytes with zero extra network probes.
- **TV Remote-First UX**
  - Auto-shows the channel group selector on startup (auto-hides after 10s of inactivity).
  - Smart numeric zapping: 0s instant jump when unambiguous, 1.5s timeout otherwise.
  - Dedicated remote shortcuts: `Left` for channel groups, `Center/OK` for program guide, `Right` for settings.
- **Daily Non-Intrusive HD Refresh & External Source Manager**
  - Low-concurrency background probe every 24h appends newly verified ≥ 1080p live streams without interrupting playback (toggleable in Settings).
  - Manage subscription URLs or import M3U / TXT / JSON playlists via Settings or the local LAN web UI (port `34567`).
- **Privacy First**
  - All in-app auto-updaters, crash reporters, and background telemetry have been removed.

---

## Remote Control Shortcuts

| Key | Action |
| :--- | :--- |
| `DPAD Left` | Open channel group selector in fullscreen playback (auto-hides after 10s) |
| `DPAD Center / OK` | Open current channel EPG guide; confirm immediately during numeric input |
| `DPAD Right` / `Menu` | Open Settings in fullscreen; toggle favorite on a channel in the channel list |
| `DPAD Up / Down`, `CH+ / CH-` | Previous / next channel |
| `0–9` | Numeric channel zapping |
| `Search` | Open channel search dialog |
| `Info / Captions` | Toggle subtitles & switch subtitle tracks |
| `Back` | Dismiss overlay; double-press in fullscreen to exit |

---

## Source & Logo Maintenance

Raw playlists, backup lists, the pure-Python liveness/resolution probe, and the logo bundler live under [`sources/`](sources/README.md) (excluded from APK packaging):

```bash
# Re-probe live >= 1080p streams and refresh res/raw/channels.txt & sources.txt
python sources/check_sources.py

# Rebuild bundled WebP channel logos in app/src/main/assets/logos/
python sources/build_logos.py
```

---

## Build

Requires JDK 17+ and Android SDK (Compile SDK 35):

```bash
# Debug APK
./gradlew assembleDebug

# Release APK (create keystore.properties in project root for signing)
./gradlew assembleRelease
```

- **Application ID**: `com.etv.tv`
- **Min SDK**: 21 (Android 5.0) / **Target SDK**: 35 (Android 15)

---

## License

Licensed under the [MIT License](LICENSE). See [NOTICE](NOTICE) for upstream attribution and third-party open-source notices.
