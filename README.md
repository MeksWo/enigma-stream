# ENIGMA Stream

Cross-platform media player and stream resolver for **Windows Desktop** (Electron, Node.js, WebGL2 Anime4K) and **Android** (Kotlin, Jetpack Compose, Media3 ExoPlayer).

[enigmastream.my.id](https://enigmastream.my.id) · [Releases](https://github.com/MeksWo/enigma-stream/releases) · Desktop `v1.0.19` · Android `v1.0.17` · [MIT License](LICENSE)

Instead of embedding ad-heavy third-party web players, ENIGMA resolves direct `.m3u8` / `.mp4` streams and P2P magnet torrents through a local DoH-enabled loopback proxy, ranks servers by live resolution and responsiveness, and aligns external Indonesian subtitles to the audio track using speech-envelope cross-correlation.

## Preview

### Windows Desktop (`v1.0.19`)

| | |
| :---: | :---: |
| ![Desktop Home](assets/screenshots/home.png)<br/><sub>Home & continue watching (AniList + TMDB)</sub> | ![Desktop Player](assets/screenshots/player-sub.png)<br/><sub>Player, subtitle overlay & audio DSP HUD</sub> |
| ![Multi-Server Switcher](assets/screenshots/player-hls.png)<br/><sub>Server switcher, tracks & skip intro</sub> | ![Catalog](assets/screenshots/catalog.png)<br/><sub>Genre, release & trending filters</sub> |

### Android (`v1.0.17`)

| | | |
| :---: | :---: | :---: |
| ![Android Detail](assets/screenshots/app-home.png)<br/><sub>Series detail & cast</sub> | ![Android Search](assets/screenshots/app-search.png)<br/><sub>TMDB + AniList search</sub> | ![Android Episodes](assets/screenshots/app-episodes.png)<br/><sub>Airing schedule lock</sub> |

<p align="center">
  <img src="assets/screenshots/app-player.png" alt="Android Landscape ExoPlayer UI" width="88%" /><br />
  <sub>Android landscape player with Torrentio P2P / HLS toggle, audio DSP, and subtitle sync controls</sub>
</p>

<details>
  <summary>More desktop screenshots (detail &amp; movie modals)</summary>
  <br />
  <p align="center">
    <img src="assets/screenshots/detail.png" alt="Desktop Series Detail Modal" width="48%" />
    <img src="assets/screenshots/modal.png" alt="Desktop Movie Detail Modal" width="48%" />
  </p>
</details>

## Desktop vs Android

| Area | Windows Desktop (`EnigmaDesk`) | Android (`EnigmaApp`) |
| :--- | :--- | :--- |
| **UI Stack** | Electron 45, Vanilla JS, CSS | Kotlin, Jetpack Compose, Material 3 |
| **Playback** | HTML5 `<video>`, `hls.js`, HTTP Range | AndroidX Media3 ExoPlayer, Adaptive TrackSelector |
| **Upscaling** | WebGL2 Anime4K (`HQ` / `Sharp` / `Line-Art`) | Hardware `SurfaceView`, aspect/fit scaling |
| **Audio DSP** | WebAudio Cinema / Vocal biquad filters | Custom `AudioProcessor` + PCM speech ring buffer |
| **P2P Torrents** | Embedded `webtorrent` byte-range server | `libtorrent4j` `TorrentStreamEngine` (`arm64` / `x86_64`) |
| **Network & DNS** | Cloudflare/Google DoH, `127.0.0.1` proxy | OkHttp, DoH resolver, localhost HTTP proxy |
| **Subtitles** | SRT / VTT / ASS / TXT1 + ID/Malay classifier | Shared parser, ID/Malay classifier, ZIP extractor |
| **Subtitle Sync** | Acoustic envelope FFT + manual offset / FPS rate | Tier-1 HLS acoustic sync + Tier-2 live PCM drift check |
| **Ad Blocking** | Domain blocklist, `will-navigate` & popup guard | Direct stream extraction (no WebView ads) |

## Architecture

![ENIGMA Architecture Diagram](assets/architecture.svg)

<details>
  <summary>Stream failover &amp; acoustic subtitle sync flow</summary>

```mermaid
flowchart LR
    U[Media Request<br/>TMDB / AniList / ARM ID] --> R[Stream Aggregator<br/>Parallel Provider Scrape]
    R --> Q{Stream Kind?}
    Q -->|HLS .m3u8| P[Local Loopback Proxy<br/>127.0.0.1 + DoH + Origin Headers]
    Q -->|P2P Magnet| T[WebTorrent / Native Engine<br/>Sequential Byte-Range Server]
    P --> E[Player Engine<br/>HLS.js / Media3 ExoPlayer]
    T --> E
    E -->|Stall or HTTP Error| F[Auto Failover<br/>Switch Server + Preserve Pos &amp; Sub]
```

```mermaid
sequenceDiagram
    participant P as Player / UI
    participant S as Subtitle Engine
    participant A as Acoustic Sync Solver
    P->>S: Load Sub (Provider VTT / OpenSubtitles / Subdl)
    S->>S: Validate Indonesian vs Malay & Parse SRT/VTT/ASS
    alt Matches Active Stream Provider
        S->>P: Mount with Frame-Synced Lock (0.0s Offset)
    else External / Unsynced Track
        P->>A: Extract Speech Envelopes (380Hz-2800Hz RMS)
        A->>A: Cross-Correlate vs Subtitle Speech Mask (-90s..+90s)
        alt Strong Confidence & Margin
            A->>S: Bake Scale + Offset (Drop Pre-Zero Cues)
            S->>P: Render Synced Cues (Max 3 Cues Simultaneously)
        else Low Confidence
            A->>P: Keep Raw Alignment + Enable Live Ring Monitor
        end
    end
```

</details>

## Downloads

Prebuilt installers and SHA-256 checksums are available on [GitHub Releases](https://github.com/MeksWo/enigma-stream/releases) and [enigmastream.my.id](https://enigmastream.my.id):

| File | Platform | Version | Link |
| :--- | :--- | :--- | :--- |
| `EnigmaDesk-Setup.exe` | Windows 10/11 (x64 Installer) | `v1.0.19` | [Download Installer](https://enigmastream.my.id/download/desktop) |
| `EnigmaDesk.exe` | Windows 10/11 (x64 Portable) | `v1.0.19` | [GitHub Releases](https://github.com/MeksWo/enigma-stream/releases/latest) |
| `EnigmaApp.apk` | Android 8.0+ (`arm64-v8a` / `x86_64`) | `v1.0.17` | [Download APK](https://enigmastream.my.id/downloads/EnigmaApp.apk) |

## Project Structure

```text
enigma-stream/
├── assets/
│   ├── screenshots/            # Desktop & Android screenshots
│   └── architecture.svg
├── lib/                        # Node.js streaming core
│   ├── doh.js                  # Cloudflare/Google DoH, TLS & HLS segment warm proxy
│   ├── providers.js            # Multi-provider stream & subtitle resolver
│   └── torrent.js              # Sequential WebTorrent byte-range server
├── public/                     # Electron renderer UI & WebGL2 shaders
│   ├── index.html
│   ├── app.js                  # Catalog browsing, search, watch history & settings
│   ├── player.js               # HLS.js playback, audio DSP & acoustic subtitle sync
│   ├── upscaler.js             # WebGL2 Anime4K fragment shaders
│   └── style.css
├── android/                    # Gradle / Android Studio project
│   └── app/src/
│       ├── main/java/com/enigma/cinema/
│       │   ├── core/           # Models, OkHttp/DoH client, DataStore preferences
│       │   ├── data/           # TMDB/AniList catalog, stream aggregator, sub repo
│       │   ├── engine/         # P2P torrent streamer & localhost proxy server
│       │   ├── player/         # Media3 ExoPlayer controller & Cinema AudioProcessor
│       │   ├── subtitle/       # Acoustic sync engine & SRT/VTT/ASS/TXT1 parser
│       │   └── ui/             # Jetpack Compose theme & screens
│       └── test/               # JUnit unit tests (parser, proxy, acoustic DSP, parity)
├── main.js                     # Electron main window, single-instance lock & ad shield
├── preload.js                  # Context-isolated IPC bridge
├── server.js                   # Local HTTP API, subtitle translator & proxy router
├── package.json
└── .env.example
```

## Development

### Prerequisites

- **Desktop:** Node.js `18+` (`20+` LTS recommended) and npm
- **Android:** JDK `17` and Android SDK (`compileSdk 36`, `minSdk 24`, `targetSdk 35`)

### Desktop (Electron)

```bash
npm install

# Run desktop app (starts internal server.js on 127.0.0.1:4444)
npm run app

# Build Windows NSIS installer & portable binary (dist/)
npm run dist
```

Copy `.env.example` to `.env` if you want to change the local port or supply your own TMDB v3 key.

### Android

Make sure `ANDROID_HOME` is set (or add a local `android/local.properties`):

```bash
cd android

# Run unit tests (47 tests covering parser, acoustic DSP, proxy safety & parity)
./gradlew testDebugUnitTest --console=plain

# Build release APK
./gradlew assembleRelease --console=plain
```

## License

[MIT](LICENSE)
