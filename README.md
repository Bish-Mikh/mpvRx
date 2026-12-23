<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/readme/hero-dark.svg">
    <img src=".github/readme/hero-light.svg" width="760" alt="mpvRx Fast">
  </picture>

  <h1>mpvRx Fast</h1>
  <p><strong>High-speed Android <code>mpv</code> fork (<code>v3.4.0-fast</code>) engineered for ~1.7s, buffer-free 4K@60 YouTube playback — zero Termux, zero QuickJS, zero <code>HTTP 403</code>.</strong></p>

  <p>
    <a href="https://github.com/Bish-Mikh/mpvRx/releases/latest">
      <img src="https://img.shields.io/github/v/release/Bish-Mikh/mpvRx?label=Download%20APK&color=7C4DFF&style=for-the-badge" alt="Download Latest Release" />
    </a>
    <img src="https://img.shields.io/badge/Arch-arm64--v8a-2EA44F?style=for-the-badge" alt="arm64-v8a" />
    <img src="https://img.shields.io/badge/Based%20on-mpvRx%20v3.4.0-5865F2?style=for-the-badge" alt="Based on mpvRx v3.4.0" />
    <img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge" alt="GPL-3.0" />
  </p>
</div>

---

## Why mpvRx Fast?

**mpvRx Fast** (`app.gyrolet.mpvrx.fast`) is a performance-focused fork of [Riteshp2001/mpvRx](https://github.com/Riteshp2001/mpvRx) (`v3.4.0`) that replaces the slow external `yt-dlp` YouTube cold-start path with an in-process native extractor and an anti-throttling local HTTP/2 chunked proxy—while preserving full `libmpv` playback quality, custom `mpv.conf`, GLSL shaders, and Lua scripts.

| Feature | Stock `yt-dlp` Path | **mpvRx Fast** |
| :--- | :--- | :--- |
| **YouTube 4K@60 Startup** | ~8–15s cold start | **~1.7s total** (`1.33s` extract + `0.31s` mpv start) |
| **Dependencies** | External `yt-dlp` / Python / JS runtime | **100% Native in-app** (`NewPipeExtractor v0.27.2`) |
| **CDN Throttling & Seeking** | Open-ended IPv6 GET → slow seeks & buffering | **Local `127.0.0.1` chunked proxy** (`&range=&rn=`, IPv4) |
| **`HTTP 403` / Attestation Gates** | Fails on gated `VISIONOS` streams | **1-byte pre-probe** + automatic stream/HLS fallback |
| **Installation** | Replaces stock `mpvRx` | **Side-by-side** (`app.gyrolet.mpvrx.fast`) |

---

## Engineering Highlights

- **`FastYouTubeExtractor` (`NewPipeExtractor v0.27.2`)**: Resolves adaptive 4K/1440p VP9/MP4 video + 160 kbps Opus audio streams natively inside the app, with an in-memory URL cache and automatic fallback cascade.
- **`YouTubeChunkedProxy` (`127.0.0.1` Loopback HTTP/2 Proxy)**: Translates `mpv` range reads into YouTube's native `&range=start-end&rn=N` **512 KiB** chunked requests over an IPv4-preferred OkHttp HTTP/2 connection pool—eliminating `googlevideo.com` throttling, `HTTP 403` range rejections, and multi-second seek stalls.
- **Playability Pre-Probe & Multi-Audio Support**: Runs a lightweight 1-byte playability check before handing URLs to `mpv` to skip attestation-gated streams, with dedicated R8/ProGuard keep rules for protobuf `GeneratedMessageLite` (`xtags_`) and Rhino classes so multi-audio YouTube videos parse reliably in minified release builds.
- **Full `mpv` Customization**: Supports `/sdcard/mpv/mpv.conf`, custom GLSL shaders (e.g. Vulkan + `gpu-next`), and Lua scripts out of the box.

---

## Quick Install

1. Download **`mpvRx-Fast-arm64-v8a-release.apk`** from [**Releases**](https://github.com/Bish-Mikh/mpvRx/releases/latest).
2. Install on your `arm64-v8a` Android device (installs alongside upstream `mpvRx` without conflict; signed with a persistent release key for seamless in-place updates).
3. *(Optional — YouTube ReVanced)* Open **Settings → ReVanced → Player → External downloads** and set **Downloader package name** to:
   ```text
   app.gyrolet.mpvrx.fast
   ```

---

## Building from Source

Builds are automated via GitHub Actions (`.github/workflows/build-fast-fork.yml`) targeting `arm64-v8a` standard release with Vulkan support.

To sign releases with your own persistent keystore in CI, configure these repository secrets:
`SIGNING_KEYSTORE` (base64 PKCS12), `SIGNING_KEY_ALIAS`, `SIGNING_STORE_PASSWORD`, and `KEY_PASSWORD`.

---

## Credits & License

- Upstream project: [**Riteshp2001/mpvRx**](https://github.com/Riteshp2001/mpvRx) (`v3.4.0`)
- Native YouTube extraction: [**TeamNewPipe/NewPipeExtractor**](https://github.com/TeamNewPipe/NewPipeExtractor)
- Media engine: [**mpv**](https://mpv.io/)

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**, matching upstream `mpvRx`.