<h1 align="center">ClickControl</h1>

<p align="center"><strong>One controller. Your workflow.</strong><br>Route Zwift Click buttons to MyWhoosh, Anki, presentations, and documents with unified Carbon Trainer HUD (Desktop) and Material 3 Expressive (Android) apps.</p>

<p align="center">
  <a href="#get-started">Get started</a> ·
  <a href="#release-channels--platform-status">Releases &amp; Platform Status</a> ·
  <a href="docs/SETUP.md">Setup</a> ·
  <a href="docs/DEVELOPMENT.md">Build and contribute</a> ·
  <a href="https://github.com/thies2005/AnkiMywhooshControl/releases">Downloads</a>
</p>

ClickControl routes Zwift Click controller buttons to **MyWhoosh** (OpenBikeControl), **Anki everywhere** (Anki Desktop, AnkiDroid, and AnkiWeb), **Presentations**, and **Document Scrolling**. It pairs a pure-Kotlin shared core (`:core`) with strictly platform-appropriate Desktop and Android apps. Android requires Android 10 (API 29) or later.

## Release channels & platform status

| Platform | Status | Packages |
|---|---|---|
| **Android** | **Beta** | Signed `.apk` & `.aab` |
| **Ubuntu / Debian Linux (`x86_64`)** | **Beta** | `.deb` installer & portable `.tar.gz` |
| **Windows (`x64`)** | **Untested** | `.msi`, `-setup.exe`, portable `.zip` (automated CI build) |
| **macOS (`Apple Silicon arm64`)** | **Untested** | Ad-hoc signed `.dmg` & `.zip` (automated CI build) |

- **Recommended release**: **ClickControl 0.1.0 Beta** is pinned as the **Latest** release at the top of [GitHub Releases](https://github.com/thies2005/AnkiMywhooshControl/releases). Numbered releases (e.g. `0.2.0`) are published only on explicit release requests.
- **Automatic development builds**: Every push to `main` automatically publishes a new unified **Dev Build** pre-release containing all platforms without replacing the pinned Latest release.

## Platform separation at a glance

ClickControl never exposes options that do not belong on your device:

| Platform | Design & UI | Supported actions & targets |
|---|---|---|
| **Desktop** | Carbon Trainer HUD (`#0E1013` canvas, `#FF6B35` accent, Zwift Click v2 badges) | Keyboard shortcuts, mouse wheel scroll (`Repeat while held`), screen clicks (current pointer or fixed area), **Anki Desktop** (AnkiConnect) & **AnkiWeb** (browser), **MyWhoosh** (OpenBikeControl). Linux autostart shown only on Linux. |
| **Android** | Material 3 Expressive (Dynamic Color + high-contrast **Carbon HUD** option, Floating Pill Navigation) | Touch swipe / scroll (`Repeat while held`), screen taps, **AnkiDroid** (Official App via Accessibility or zero-accessibility **Built-In Viewer**), **AnkiWeb** (mobile browser), **Desktop Anki** (LAN IPv4), **MyWhoosh** (`On this device` or `On another device`) with Split-Screen window-bounds protection. |

## What you can do

| Workflow | Details |
|---|---|
| **Control your ride** | Combine right-controller Anki review with MyWhoosh shifting, steering, camera, and HUD controls via OpenBikeControl. |
| **Anki everywhere** | Review flashcards on **Anki Desktop** (via AnkiConnect), **AnkiDroid** (Official app or Built-In Viewer), or **AnkiWeb** directly in desktop and Android browsers. |
| **Presentations** | Desktop starter maps Next/Previous slide, Start slideshow (`F5`), and Exit (`Esc`). Android starter (`Presentations (Swipe)`) maps sideways touch swipes for slides and PDF viewers. |
| **Document Scrolling** | Smooth **Repeat while held** wheel scrolling (Desktop) or touch scrolling (Android) up/down, plus page navigation. |

## A look inside

### Android (Material 3 Expressive · Carbon HUD)

<table>
  <tr>
    <td align="center" width="33%"><img src="docs/screenshots/android-control.png" width="220" alt="ClickControl Android Control screen with LIVE PROFILE hero card"><br><strong>Control &amp; Live Profile</strong></td>
    <td align="center" width="33%"><img src="docs/screenshots/android-presets.png" width="220" alt="ClickControl Android visual controller mapper"><br><strong>Visual Mapper</strong></td>
    <td align="center" width="33%"><img src="docs/screenshots/android-study.png" width="220" alt="ClickControl Android built-in AnkiDroid Study tab"><br><strong>Built-In Study Viewer</strong></td>
  </tr>
</table>

### Desktop (Ubuntu Linux · Carbon Trainer HUD)

<img src="docs/images/desktop-control.png" width="760" alt="ClickControl Desktop Control screen">

<details>
<summary>Desktop Presets &amp; Settings</summary>

<p><strong>Presets Editor</strong></p>
<img src="docs/images/desktop-presets.png" width="760" alt="ClickControl Desktop Presets editor">

<p><strong>Settings</strong></p>
<img src="docs/images/desktop-settings.png" width="760" alt="ClickControl Desktop Settings">

</details>

## Get started

1. Download the **0.1.0 Beta** release from [GitHub Releases](https://github.com/thies2005/AnkiMywhooshControl/releases), or [build from source](docs/DEVELOPMENT.md). Enable Bluetooth and wake your Zwift Click controller.
2. ClickControl starts with the Right lettered controller (`Y / B / Z / A / +`). Enable **Two-Controller Mode** in **Settings** to use the Left 4-Arrow controller too (the Left controller needs a Zwift unlock about every 24 hours or short automatic refreshes).
3. Pick a starter profile on **Control**, or tap **+ New Custom Profile** / **New from template** in **Presets** to customize every Press and Hold action.
4. For **Anki Desktop**: run Anki with AnkiConnect (`127.0.0.1:8765` locally, or your laptop's LAN IPv4 address from Android). For **AnkiWeb**: keep `ankiweb.net` active in your browser (Undo is unavailable on AnkiWeb).
5. For **AnkiDroid**: use **Official AnkiDroid** (Accessibility, default — supports Undo, Image Occlusion, and audio) or switch to **Built-In Viewer** in **Settings** and grant AnkiDroid database access for zero-accessibility studying right in the **Study** tab.

For detailed walkthroughs see [Setup](docs/SETUP.md), [Input actions](docs/INPUT_ACTIONS.md), and [Wayland setup](docs/WAYLAND.md); for builds and tests see [Development](docs/DEVELOPMENT.md).

## Documentation and support

See the [documentation index](docs/README.md), [release process](docs/releases/README.md), [troubleshooting guide](docs/TROUBLESHOOTING.md), [design guide](DESIGN.md), and [validation notes](AUDIT.md).

## License

ClickControl is licensed under **GPL-3.0-or-later**. See [LICENSE](LICENSE). Preserve the included third-party notices.
