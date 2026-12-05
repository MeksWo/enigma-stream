<div align="center">
  <img src="assets/banner.svg" alt="ENIGMA Stream Banner" width="100%" />
  <br /><br />
  <p>
    <a href="https://enigmastream.my.id"><img src="https://img.shields.io/badge/Website-enigmastream.my.id-e50914?style=for-the-badge&logo=vercel&logoColor=white" alt="Website" /></a>
    <a href="https://github.com/MeksWo/enigma-stream/releases"><img src="https://img.shields.io/badge/Desktop-v1.0.19-18181b?style=for-the-badge&logo=electron&logoColor=61dafb" alt="Desktop v1.0.19" /></a>
    <a href="https://github.com/MeksWo/enigma-stream/releases"><img src="https://img.shields.io/badge/Android-v1.0.17-18181b?style=for-the-badge&logo=android&logoColor=3ddc84" alt="Android v1.0.17" /></a>
    <img src="https://img.shields.io/badge/Backend-Node.js%20%2B%20HLS.js-339933?style=for-the-badge&logo=nodedotjs&logoColor=white" alt="Node.js" />
    <img src="https://img.shields.io/badge/Mobile-Kotlin%20%2B%20Compose-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Shader-WebGL2%20Anime4K-f59e0b?style=for-the-badge&logo=webgl&logoColor=white" alt="WebGL2 Anime4K" />
    <img src="https://img.shields.io/badge/License-MIT-475569?style=for-the-badge" alt="License MIT" />
  </p>
  <p>
    <strong>Cross-Platform Media Streaming Suite for Movies, Series, K-Drama &amp; Anime</strong><br />
    <em>Adaptive HLS Failover • P2P WebTorrent • Acoustic Subtitle Sync • WebGL2 Anime4K Super-Resolution • DoH Proxy</em>
  </p>
  <p>
    <a href="#preview">Visual Preview</a> &bull;
    <a href="#features">Platform Comparison</a> &bull;
    <a href="#architecture">System Architecture</a> &bull;
    <a href="#downloads">Downloads</a> &bull;
    <a href="#development">Development Setup</a>
  </p>
</div>

---

## Overview

**ENIGMA Stream** is a dual-platform cinema streaming suite crafted for zero-clutter, ad-free playback across **Windows Desktop** (`Electron` + `Node.js` + `WebGL2`) and **Android** (`Kotlin` + `Jetpack Compose` + `Media3 ExoPlayer`).

Instead of embedding ad-ridden third-party web players, ENIGMA resolves clean `.m3u8` / `.mp4` streams and P2P magnet torrents through an internal **DoH-enabled loopback proxy**, ranks sources by live resolution and responsiveness, and locks Indonesian subtitles to the audio waveform using **speech-envelope acoustic cross-correlation**.

### Official Links & Releases

- **Landing Portal:** [enigmastream.my.id](https://enigmastream.my.id)
- **Binary Releases (Setup `.exe`, Portable `.exe`, Universal `.apk`):** [github.com/MeksWo/enigma-stream/releases](https://github.com/MeksWo/enigma-stream/releases)

---

<a id="preview"></a>
## Visual Preview

### Windows Desktop Client (`v1.0.19`)

<table>
  <tr>
    <td width="50%" align="center">
      <img src="assets/screenshots/home.png" alt="Desktop Home Cinema UI" width="100%" /><br />
      <strong>Cinema Home &amp; Continue Watching</strong><br />
      <sub>AniList + TMDB hero showcase, watchlist, and local resume sync</sub>
    </td>
    <td width="50%" align="center">
      <img src="assets/screenshots/player-sub.png" alt="Desktop Player Subtitle & Cinema DSP" width="100%" /><br />
      <strong>Native Player, Subtitle Overlay &amp; Audio DSP</strong><br />
      <sub>Live telemetry HUD (resolution, Vocal/Cinema DSP, buffer ahead)</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="assets/screenshots/player-hls.png" alt="Desktop Multi-Server & Subtitle Menu" width="100%" /><br />
      <strong>Multi-Server Switcher &amp; Auto-Skip Intro</strong><br />
      <sub>Server quality picker, embedded tracks, and one-click intro skip</sub>
    </td>
    <td width="50%" align="center">
      <img src="assets/screenshots/catalog.png" alt="Desktop Category Catalog" width="100%" /><br />
      <strong>Genre, Release &amp; Trending Catalogs</strong><br />
      <sub>Instant filtering across Anime, Movies, K-Drama, and Western Series</sub>
    </td>
  </tr>
</table>

### Native Android Client (`v1.0.17`)

<table>
  <tr>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-home.png" alt="Android Detail Screen" width="100%" /><br />
      <strong>Series Detail &amp; Cast Cards</strong><br />
      <sub>Compose Material 3 dark cinema UI with IMDb deep link</sub>
    </td>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-search.png" alt="Android Instant Search" width="100%" /><br />
      <strong>Unified Cross-Catalog Search</strong><br />
      <sub>Simultaneous TMDB + AniList search &amp; watchlist toggles</sub>
    </td>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-episodes.png" alt="Android Episode Schedule Guard" width="100%" /><br />
      <strong>Release-Gated Episodes</strong><br />
      <sub>Automatic airing schedule lock &amp; recommendations</sub>
    </td>
  </tr>
</table>

<div align="center">
  <img src="assets/screenshots/app-player.png" alt="Android Landscape ExoPlayer UI" width="88%" /><br />
  <sub><strong>Android Landscape Player:</strong> Torrentio P2P / HLS toggle, Cinema Audio DSP, Sub Sync pill, and next-episode control</sub>
</div>

<details>
  <summary>View Additional Modal &amp; Detail Previews</summary>
  <br />
  <div align="center">
    <img src="assets/screenshots/detail.png" alt="Desktop Series Detail Modal" width="48%" />
    <img src="assets/screenshots/modal.png" alt="Desktop Movie Detail Modal" width="48%" />
  </div>
</details>

---

<a id="features"></a>
## Platform Capabilities

| Capability | Windows Desktop (`EnigmaDesk`) | Android Native (`EnigmaApp`) |
| :--- | :--- | :--- |
| **UI & Rendering Stack** | Electron 45, Vanilla JS, Custom CSS | Kotlin, Jetpack Compose, Material 3 |
| **Video Engine** | HTML5 `<video>` + `hls.js` + Range streaming | AndroidX Media3 ExoPlayer + Adaptive TrackSelector |
| **Super-Resolution Upscaler** | **WebGL2 Anime4K** (`HQ` / `Sharp` / `Line-Art`) | Hardware `SurfaceView` + Aspect/Fit scaling |
| **Audio Enhancement** | WebAudio Cinema / Vocal DSP biquad filters | Custom `AudioProcessor` DSP + PCM Speech Ring Buffer |
| **P2P Torrent Streaming** | Embedded `webtorrent` HTTP byte-range streamer | Native libtorrent-based `TorrentStreamEngine` (`arm64` / `x86_64`) |
| **DNS & Network Resilience** | Cloudflare/Google DoH + `127.0.0.1` proxy + header spoofing | OkHttp + DoH Resolver + Localhost Loopback HTTP Proxy |
| **Subtitle Intelligence** | SRT / VTT / ASS / Encrypted TXT1 + ID vs Malay classifier | Shared parser parity + ID/Malay classifier + ZIP extractor |
| **Subtitle Timing Sync** | Acoustic envelope FFT + manual `±` offset &amp; FPS rate | Tier-1 HLS acoustic sync + Tier-2 live PCM ring drift check |
| **Ad & Popup Blocking** | Domain blocklist + `will-navigate` + popup interceptor | Pure stream extraction (zero WebView/browser ads) |

---

<a id="architecture"></a>
## System Architecture

<div align="center">
  <img src="assets/architecture.svg" alt="ENIGMA Architecture Diagram" width="100%" />
</div>

### Stream Resolution & Failover Pipeline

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

### Acoustic Subtitle Synchronization Flow

```mermaid
sequenceDiagram
    participant P as Player / UI
    participant S as Subtitle Engine
    participant A as Acoustic Sync Solver
    P->>S: Load Sub (Provider VTT / OpenSubtitles / Subdl)
    S->>S: Validate Indonesian vs Malay &amp; Parse SRT/VTT/ASS
    alt Matches Active Stream Provider
        S->>P: Mount with Frame-Synced Lock (0.0s Offset)
    else External / Unsynced Track
        P->>A: Extract Speech Envelopes (380Hz-2800Hz RMS)
        A->>A: Cross-Correlate vs Subtitle Speech Mask (-90s..+90s)
        alt Strong Confidence &amp; Margin
            A->>S: Bake Scale + Offset (Drop Pre-Zero Cues)
            S->>P: Render Synced Cues (Max 3 Cues Simultaneously)
        else Low Confidence
            A->>P: Keep Raw Alignment + Enable Live Ring Monitor
        end
    end
```

---

<a id="downloads"></a>
## Downloads

Verified prebuilt installers and release checksums are published via GitHub Releases and the web landing portal:

| Artifact | Platform | Version | Link |
| :--- | :--- | :--- | :--- |
| **`EnigmaDesk-Setup.exe`** | Windows 10/11 (x64 Installer) | `v1.0.19` | [Download Installer](https://enigmastream.my.id/download/desktop) |
| **`EnigmaDesk.exe`** | Windows 10/11 (x64 Portable) | `v1.0.19` | [GitHub Releases](https://github.com/MeksWo/enigma-stream/releases/latest) |
| **`EnigmaApp.apk`** | Android 8.0+ (`arm64-v8a` / `x86_64`) | `v1.0.17` | [Download APK](https://enigmastream.my.id/downloads/EnigmaApp.apk) |

> Browse the complete release history and SHA-256 checksums at **[enigmastream.my.id](https://enigmastream.my.id)** or **[GitHub Releases](https://github.com/MeksWo/enigma-stream/releases)**.

---

## Project Structure

```text
enigma-stream/
├── assets/                     # Custom vector diagrams & preview screenshots
│   ├── screenshots/            # Desktop & Android UI preview images
│   ├── architecture.svg
│   └── banner.svg
├── lib/                        # Node.js streaming core
│   ├── doh.js                  # Cloudflare/Google DoH, TLS & HLS segment warm proxy
│   ├── providers.js            # Multi-provider stream & subtitle resolver
│   └── torrent.js              # Sequential WebTorrent byte-range server
├── public/                     # Desktop Electron renderer UI & WebGL2 shaders
│   ├── index.html              # Cinema grid & player overlay shell
│   ├── app.js                  # Catalog browsing, search, watch history & settings
│   ├── player.js               # HLS.js playback, DSP audio & acoustic subtitle sync
│   ├── upscaler.js             # WebGL2 Anime4K super-resolution shaders
│   └── style.css               # Dark cinema stylesheet
├── android/                    # Native Android Studio / Gradle project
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
├── package.json                # Desktop dependencies & electron-builder config
├── .env.example                # Optional environment variable template
└── LICENSE                     # MIT License
```

---

<a id="development"></a>
## Development Setup & Building

### Prerequisites

- **Desktop:** Node.js `18+` (recommended `20+` LTS) and npm
- **Android:** JDK `17` and Android SDK (`compileSdk 36`, `minSdk 24`, `targetSdk 35`)

### Run Desktop in Dev Mode

```bash
# Install Node dependencies
npm install

# Launch Electron desktop app (starts internal server.js on 127.0.0.1:4444)
npm run app
```

To build Windows NSIS Setup & Portable executables (`dist/`):

```bash
npm run dist
```

### Build & Test Android App

Configure `ANDROID_HOME` (or create a local `android/local.properties`, which is gitignored):

```bash
cd android

# Run all 47 unit tests (subtitle parser, acoustic DSP, proxy safety, parity)
./gradlew testDebugUnitTest --console=plain

# Build release APK
./gradlew assembleRelease --console=plain
```

### Environment Configuration

Copy `.env.example` to `.env` if you want to customize the local server port or supply a custom TMDB v3 key:

```bash
cp .env.example .env
```

---

## Tech Stack Highlights

- **Frontend (Desktop):** Electron 45, Vanilla JS, `hls.js`, WebGL2 (`GLSL` fragment shaders), WebAudio API
- **Backend (Desktop):** Node.js HTTP server, `cheerio`, `crypto-js`, `webtorrent`, DNS-over-HTTPS
- **Android:** Kotlin, Jetpack Compose (`Material 3`), AndroidX Media3 (`ExoPlayer`), Coroutines, OkHttp, `libtorrent4j`

---

## License

Released under the [MIT License](LICENSE) — built by **Apmaus** ([github.com/MeksWo](https://github.com/MeksWo)).
