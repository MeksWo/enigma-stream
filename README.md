<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/header-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="assets/header-light.svg" />
  <img src="assets/header-dark.svg" alt="ENIGMA Stream" width="100%" />
</picture>

<p align="center">
  <a href="https://enigmastream.my.id"><img src="https://img.shields.io/badge/Website-enigmastream.my.id-0E3462?style=flat-square" alt="Website" /></a>
  <a href="https://github.com/MeksWo/enigma-stream/releases"><img src="https://img.shields.io/badge/Desktop-v1.0.19-1D63B0?style=flat-square" alt="Desktop v1.0.19" /></a>
  <a href="https://github.com/MeksWo/enigma-stream/releases"><img src="https://img.shields.io/badge/Android-v1.0.17-2B77C6?style=flat-square" alt="Android v1.0.17" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-4A6A8A?style=flat-square" alt="MIT License" /></a>
</p>

<p align="center">
  <a href="#preview">Preview</a> &nbsp;·&nbsp;
  <a href="#desktop-vs-android">Capabilities</a> &nbsp;·&nbsp;
  <a href="#architecture">Architecture</a> &nbsp;·&nbsp;
  <a href="#downloads">Downloads</a> &nbsp;·&nbsp;
  <a href="#development">Development</a>
</p>

Cross-platform media player and stream resolver for **Windows Desktop** (`Electron` + `Node.js` + `WebGL2 Anime4K`) and **Android** (`Kotlin` + `Jetpack Compose` + `Media3 ExoPlayer`).

Instead of embedding ad-heavy third-party web players, ENIGMA resolves direct `.m3u8` / `.mp4` streams and P2P magnet torrents through a local DoH-enabled loopback proxy, ranks servers by live resolution and responsiveness, and aligns external Indonesian subtitles to the audio track using speech-envelope cross-correlation.

<table>
  <tr>
    <td width="50%" valign="top">
      <strong>Direct HLS Failover &amp; P2P WebTorrent</strong><br />
      Resolves <code>.m3u8</code> / <code>.mp4</code> streams and magnet torrents over a local <code>127.0.0.1</code> DoH proxy with automatic server switching while preserving playback position and subtitle track.
    </td>
    <td width="50%" valign="top">
      <strong>Acoustic Subtitle Sync &amp; ID/Malay Guard</strong><br />
      Extracts 380Hz–2800Hz speech envelopes to align out-of-sync external SRT/VTT/ASS tracks automatically and filters Indonesian vs Malay subtitles.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>WebGL2 Anime4K Super-Resolution</strong><br />
      Real-time GLSL upscaler on Windows Desktop (<code>HQ</code> / <code>Sharp</code> / <code>Line-Art</code>) alongside WebAudio Cinema &amp; Vocal biquad DSP presets.
    </td>
    <td width="50%" valign="top">
      <strong>Native Android Parity</strong><br />
      Jetpack Compose Material 3 client backed by AndroidX Media3 ExoPlayer, native <code>libtorrent4j</code> streaming, custom <code>AudioProcessor</code> DSP, and live PCM drift checks.
    </td>
  </tr>
</table>

## Preview

### Windows Desktop (`v1.0.19`)

<table>
  <tr>
    <td width="50%" align="center">
      <img src="assets/screenshots/home.png" alt="Desktop Home" width="100%" /><br />
      <sub><strong>Home &amp; Continue Watching</strong> — AniList + TMDB showcase &amp; local resume</sub>
    </td>
    <td width="50%" align="center">
      <img src="assets/screenshots/player-sub.png" alt="Desktop Player & Audio DSP" width="100%" /><br />
      <sub><strong>Player, Subtitles &amp; Audio DSP</strong> — resolution, Vocal/Cinema DSP &amp; buffer HUD</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="assets/screenshots/player-hls.png" alt="Desktop Multi-Server Switcher" width="100%" /><br />
      <sub><strong>Server Switcher &amp; Skip Intro</strong> — quality picker, tracks &amp; one-click intro skip</sub>
    </td>
    <td width="50%" align="center">
      <img src="assets/screenshots/catalog.png" alt="Desktop Catalog" width="100%" /><br />
      <sub><strong>Category Catalogs</strong> — genre, release &amp; trending filters across Anime, Movies &amp; Series</sub>
    </td>
  </tr>
</table>

### Android (`v1.0.17`)

<table>
  <tr>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-home.png" alt="Android Detail" width="100%" /><br />
      <sub><strong>Series Detail &amp; Cast</strong></sub>
    </td>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-search.png" alt="Android Search" width="100%" /><br />
      <sub><strong>TMDB + AniList Search</strong></sub>
    </td>
    <td width="33.3%" align="center">
      <img src="assets/screenshots/app-episodes.png" alt="Android Episodes" width="100%" /><br />
      <sub><strong>Airing Schedule Lock</strong></sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="assets/screenshots/app-player.png" alt="Android Landscape ExoPlayer UI" width="90%" /><br />
  <sub><strong>Android Landscape Player</strong> — Torrentio P2P / HLS toggle, Cinema Audio DSP, subtitle sync &amp; next-episode control</sub>
</p>

<details>
  <summary><strong>More desktop screenshots (detail &amp; movie modals)</strong></summary>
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

<p align="center">
  <img src="assets/architecture.svg" alt="ENIGMA Architecture Diagram" width="100%" />
</p>

<details>
  <summary><strong>Stream failover &amp; acoustic subtitle sync flow</strong></summary>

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

Prebuilt installers and SHA-256 checksums are published on [GitHub Releases](https://github.com/MeksWo/enigma-stream/releases) and [enigmastream.my.id](https://enigmastream.my.id):

| File | Platform | Version | Link |
| :--- | :--- | :--- | :--- |
| `EnigmaDesk-Setup.exe` | Windows 10/11 (x64 Installer) | `v1.0.19` | [Download Installer](https://enigmastream.my.id/download/desktop) |
| `EnigmaDesk.exe` | Windows 10/11 (x64 Portable) | `v1.0.19` | [GitHub Releases](https://github.com/MeksWo/enigma-stream/releases/latest) |
| `EnigmaApp.apk` | Android 8.0+ (`arm64-v8a` / `x86_64`) | `v1.0.17` | [Download APK](https://enigmastream.my.id/downloads/EnigmaApp.apk) |

<details>
  <summary><strong>Project Structure</strong></summary>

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

</details>

## Development

- **Desktop:** Node.js `18+` (`20+` LTS recommended) and npm
- **Android:** JDK `17` and Android SDK (`compileSdk 36`, `minSdk 24`, `targetSdk 35`)

```bash
# Desktop (starts internal server.js on 127.0.0.1:4444)
npm install
npm run app
npm run dist          # Build Windows NSIS installer & portable binary (dist/)

# Android (set ANDROID_HOME or add android/local.properties)
cd android
./gradlew testDebugUnitTest --console=plain
./gradlew assembleRelease --console=plain
```

Copy `.env.example` to `.env` to override the local port or supply a custom TMDB v3 key.

---

<p align="center">
  <sub><a href="LICENSE">MIT License</a> · <a href="https://github.com/MeksWo">github.com/MeksWo</a></sub>
</p>
