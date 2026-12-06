# Setup

## Install and permissions

Download an installer or APK from [GitHub releases](https://github.com/thies2005/AnkiMywhooshControl/releases), or build locally following [Development](DEVELOPMENT.md).

- **Android (API 29+)**: Install the APK and grant requested Bluetooth permissions when prompted.
  - Enable the **ClickControl accessibility service** in Android Settings when using **AnkiDroid**, **AnkiWeb (Browser)**, **Touch swipe / scroll**, **Screen tap**, or Android **MyWhoosh Touch shift fallback** (and optional Floating Status HUD).
- **Desktop (Linux, macOS, Windows)**: Needs Bluetooth enabled (BlueZ on Linux). For Wayland desktop clicks, keyboard shortcuts, and wheel scrolling on Ubuntu/GNOME, see [Wayland setup](WAYLAND.md). Linux also provides an autostart toggle in Settings when running on Linux.

## Controller connection mode & presets

ClickControl defaults to the Right lettered controller. In **Settings**, enable **Two-Controller Mode** to add the Left arrow controller. The Left pod needs a Zwift unlock roughly every 24 hours or automatic refreshes that briefly pause the Left link. **Advanced Hardware** offers address pinning and **Any Single Controller** for hardware such as Click v1.

**Right Pod Keep-Alive** defaults to 55 seconds of inactivity. Choose 45 seconds for a larger margin before firmware sleep, or **Off** to allow the pod to sleep. A button press resets the idle timer and wakes a sleeping pod.

Choose a starter preset under **Control**:

- **Ride Only** sends shifting, steering, camera and HUD actions to MyWhoosh using OpenBikeControl.
- **Document Scrolling** repeats the four arrow keys at 75 ms on Desktop and uses window-relative swipe gestures on Android.
- **Presentations** on Desktop includes Page Up, Page Down, Left, Right, F5 and Escape. **Presentations (Swipe)** is also available from Android’s preset editor.
- **Anki Desktop**, **Anki Desktop (LAN)**, **AnkiDroid** and **AnkiWeb** select the relevant study target for your platform.
- **Ride + Docs** and **Ride + Anki** pair Right-controller shifting with document or study actions.
- **+ Custom Preset** opens the editor with empty bindings.

Unsaved preset edits prompt before switching presets so changes aren't lost accidentally.

## Presentations and document scrolling

1. Create a **Presentations** or **Document Scrolling** preset (or customize any button's **Single press** or **Hold**).
2. For smooth document scrolling, turn on **Repeat while held** on **Single press** (an arrow-key shortcut on Desktop or a touch swipe on Android). Scroll repeats while you hold the button and stops immediately on release; Long Press pauses automatically for any button configured with `Repeat while held`.
3. Focus your presentation app, slide deck, PDF reader, or document window and press/hold your controller button. See [Input actions](INPUT_ACTIONS.md).

## Anki (Desktop, AnkiDroid, and AnkiWeb)

- **Anki Desktop (via AnkiConnect)**: Run Anki with AnkiConnect installed.
  - On the same computer as desktop ClickControl: leave host at `127.0.0.1` and port `8765`.
  - From Android (**Desktop Anki (LAN)**): enter your computer's private LAN IPv4 address and port in Settings, and configure AnkiConnect and your firewall to allow connections from the LAN. (Loopback `127.0.0.1` only accepts local connections.)
- **AnkiDroid (Android)**: **Official app** uses the Accessibility Service and keeps AnkiDroid’s full reviewer and Undo. For **Built-In Viewer**, open the viewer from Control and grant AnkiDroid database access, then choose a deck. The viewer supports standard text, Cloze and CSS-styled cards and saves grades to AnkiDroid. Use the official app for Undo, collection media, typed-answer fields and interactive card templates. If the provider cannot open the collection, use **Wake AnkiDroid** and retry.
- **AnkiWeb (Browser — Desktop & Android)**:
  - Select **AnkiWeb (Browser)** as the preset's Anki target.
  - On Desktop, keep `ankiweb.net` focused in your browser (`Space` reveals/grades default or `1`–`4` grade cards; Undo is unavailable on AnkiWeb).
  - On Android, enable the ClickControl accessibility service and open `ankiweb.net` in your mobile browser (such as Chrome or Firefox). Note that **Undo** is unavailable on AnkiWeb, and the accessibility listener never reads password fields or logs background events.

## MyWhoosh

ClickControl advertises an OpenBikeControl TCP service (`_openbikecontrol._tcp` on port `21587`) so MyWhoosh can connect over the network for shifting, steering, camera, HUD, and emotes.

- On **Android Settings**, choose where MyWhoosh is running:
  - **On another device (PC / iPad / Apple TV)**: ClickControl uses OpenBikeControl over LAN; Android touch shift calibration options are hidden automatically.
  - **On this Android device**: Enables the optional **Touch shift fallback** and screen calibration controls alongside OpenBikeControl.
- On **Desktop**, background network control uses OpenBikeControl; focused-window keyboard shortcuts remain available under `Keyboard fallback` in Settings when needed.

Physical hardware and live target-app behavior still require real-device verification; see [Troubleshooting](TROUBLESHOOTING.md) and [AUDIT.md](../AUDIT.md).
