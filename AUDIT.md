# ClickControl verification status

Local verification on 24 November 2026 recorded **7** `:core` tests, **68** `:app` debug unit tests and **120** `:desktop` unit tests with **0 failures, 0 errors and 0 skipped**. Android debug lint and APK build passed with JDK 17. The desktop distributable and Ubuntu `.deb` built with JDK 21, and the packaged launcher passed `--self-test`. Both Python suites passed, with **4** worker tests and **11** release-script tests.

See [Setup](docs/SETUP.md), [Development](docs/DEVELOPMENT.md), and [Troubleshooting](docs/TROUBLESHOOTING.md).

## Android emulator QA

- **Emulator walkthrough (23 November 2026)**: `emulator-5554` (`Pixel7_API35`), API `35`, package `com.ankiride.bridge`, build variant `debug`, commit `9f29464`, driven via Antigravity (`agent-device`, `device_screenshot`, and `adb -s emulator-5554`):
  - **Control**: Material 3 system layout, active preset card, connection badge, and zero desktop-only terms or legacy 5-mode selectors.
  - **Presets**: `New from template` menu lists `Presentations (Swipe)` (with Android swipe description), `Document Scrolling`, `AnkiDroid` (no `Anki Desktop`), `AnkiWeb (Browser)`, `Ride + Anki`, and `Blank`. The Touch swipe / scroll editor displays a 2×2 direction chip grid (`Next →`, `Prev ←`, `Scroll ↓`, `Scroll ↑`) without multi-line wrapping, rounded integer area percentages (`20`, `60`), `"Paused while Single Press repeats on hold"` under `Long Press (450ms)` when `Repeat while held` is active, and no `Keyboard shortcut` option in the action picker.
  - **Settings**: Displays the 3 shared controller connection options (`Right controller only`, `Both controllers`, `Any single controller (auto-connect)`), hides Android touch shift fallback and calibration when `MyWhoosh Cycling` is set to `On another device` and shows them when toggled to `On this device`, and exposes no Linux/Wayland/desktop-only settings.
  - **Persistence & stability**: Upgraded APK reinstall preserved existing preset/settings data (`Document Scrolling` active preset retained across `--relaunch`); `adb -s emulator-5554 logcat -d -s AndroidRuntime:E` recorded zero crashes.
- **24 November 2026 setup walkthrough**: Screenshots from Antigravity on `emulator-5554` (`Pixel7_API35`, API 35, `com.ankiride.bridge` debug, working tree based on `9f29464`) show the Option C single-controller setup, the Option B Wi-Fi setup, the disconnected-MyWhoosh warning with a link to Logs, and the saved default preset taking effect after relaunch. Codex confirmed the installed APK matched the local debug APK byte for byte and found no crash entries for ClickControl in the emulator crash buffer. A second live walkthrough was blocked by `DEVICE_IN_USE`.

## Generic input, BLE controller isolation & AnkiWeb bridges

- **Shared `:core` platform isolation**: Extracted shared contracts (`Contracts.kt`, `PresetStore.kt`, `PodSelectionPolicy.kt`) with `PlatformCapabilities` separating Desktop (Ubuntu GNOME Adwaita Dark + Yaru accent) and Android (Material 3 System UI), removing 15 duplicated files across `:app` and `:desktop` and adding v1/v2/v3 preset serialization/templates.
- **Hold-to-repeat & preset-switch safety**: Per-button repeat cancellation (`cancelPendingRepeats(button)` vs `cancelAllPending()`) in both desktop and Android `GenericInput.kt` ensures releasing a button cancels only held repeats (`isRepeat == true`) for that button without dropping initial taps (`isRepeat == false`) or other buttons' inputs; preset switches call `gestureEngine.reset()` and clear pending repeats. Android `computeSwipeSegment` clamps swipe segments strictly inside `[5%, 95%]` of the configured box.
- **Zwift `0x0B` 4-arrow pod & single-controller cap**: Added `DEVICE_ID_RIDE_LEFT = 0x0B` across `PodSelectionPolicy.kt`, `ZwiftBleController.kt`, `DesktopZwiftBleController.kt`, and `zwift_ble_worker.py` (protocol `CLICKCONTROL_BLE_PROTOCOL_3`), plus a strict single-pod cap in `PodAssignment.LEGACY_SHARED` ("Any single controller") so a second controller stays free for bike gears or ERG control.
- **AnkiWeb & UI bridges**: `AnkiWebAccessibilityBridge.kt` checks browser page markers (`containsAnkiWebMarker` / `isAnkiWebMarkerText` for `ankiweb.net`, `ankiuser.net`, `ankiweb`) instead of blind coordinate taps (`dispatchWebBarTap` removed); `DesktopAnkiDispatcher.kt` resets `AnkiWebKeyboardBridge` state on preset/target changes (preserving Space bounce guard and `1`–`4` grading); `ANKI_UNDO` is filtered when `AnkiTarget == ANKIWEB`; desktop UI adds `#C74312` `Start bridge` contrast, stopped-state `MyWhoosh OpenBikeControl` status text, and a cancellable 3s `Test Anki in 3s` browser-focus countdown for `ANKIWEB`.

## Ubuntu Wayland, Tray & Single-Instance verification

- Native GNOME Wayland (`ubuntu:GNOME`, `ydotool 1.0.4-3`, `/dev/uinput`) input checks:
  - Recorded single-click and pointer-click accuracy (`docs/test-results/wayland-native.json`, single-monitor GNOME with `accel-profile='flat'`).
  - Empirical 4-direction GTK4 `ScrolledWindow` wheel sign verification (`ydotool mousemove -w`: `0 3` scrolled down `200 -> 379.5`, `0 -3` scrolled up `379.5 -> 200`, `3 0` scrolled left `200 -> 0`, `-3 0` scrolled right `0 -> 213.4`) and packaged `ClickControl --live-input-test scroll down 3` delivery (`events: [(0.0, 3.0)]`, `vadj: 200.0 -> 477.78` with compositor `accel-profile='default'`). `WaylandInputTest` asserts the exact `ydotool mousemove -w` arguments including horizontal axis negation in `mouseWheelChecked`.
- **GNOME Wayland Tray & Single-Instance verification (24 November 2026, `scale_factor=2`)**:
  - Replaced Java/AWT `TrayIcon` (`JavaEmbeddedFrame count: 0` verified) on Linux with a D-Bus `org.kde.StatusNotifierItem` (`Id='clickcontrol'`) + `com.canonical.dbusmenu` helper (`linux_sni_tray.py`, wired via `DesktopTrayController.kt`) rendering transparent vector SVGs (`clickcontrol-idle.svg`, `clickcontrol-active.svg`, `clickcontrol-connected.svg`).
  - Verified retained `FileLock` in `DesktopInstance.kt`, close-to-tray hiding (`IsUnMapped` while keeping the BLE worker running), and all three reopen paths (`SNI Activate`, `DBusMenu` `Open ClickControl`, and secondary `ClickControl` launch wakeup -> `IsViewable` with a single running `ClickControl` PID).
- The refreshed tray icon uses a directional pad with transparent cutouts, a gray idle state, an amber scanning state and a green connection indicator. Codex verified the artwork at 16 px and checked the live GNOME tray registration and the idle and scanning pixmaps.
- Smoke tests against an extracted Ubuntu `.deb` confirmed that Option B accepted the OpenBikeControl device-status and AppInfo exchange with a test client and closed its listener when switched to Document Scrolling. Option C kept the listener closed and reopened the existing instance from the tray and from a second launch. Both profiles started the packaged BLE worker, wrote logs with mode `0600` and stopped without a spurious worker error.

## Swift-click adoption hardening sprint (6 December 2026)

Selective vertical adoption of BLE, OpenBikeControl protocol, gesture-engine, and blind-click safety improvements from `benoitzelsmann/swift-click` (`e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9`, GPL-3.0; TI OAD keep-awake explicitly rejected) on branch `swift-click-adoption`:

- **WP-1 — Click V1 protobuf decode, battery parsing & pod table (`:core`)**: Fixed `0x37` `ClickKeyPadStatus` protobuf decoding (default `0` = pressed, `1` = released; wire types `0`/`1`/`2`/`5` with bounds checks), added `0x19 0x10 <percent>` battery notification parsing, unified Zwift company ID `0x094A` pod constants in `ZwiftPods.kt`, and added bit-wise Click V1 rocker translation.
- **WP-2 — Byte-exact OpenBikeControl server (`:core`, Desktop & Android)**: Consolidated both platforms onto `OpenBikeControlServer` + `OpenBikeFrameReader` with exact-byte framing (`0x00` keepalive, `0x04` AppInfo with `version == 1` & length `<= 32`, `0x03` 3-byte haptic skip), per-frame 5 s deadline, 10 s `IDENTIFY_TIMEOUT`, `MAX_CLIENTS = 8` (non-MyWhoosh evicted first), same-host MyWhoosh deduplication, `supports(opcode)` capability filtering, per-button serialization + `commandGeneration` / 5 s staleness guard, 30 s `02 ff 01` heartbeat, `SO_KEEPALIVE`, and ephemeral port `0` fallback with dynamic mDNS publication.
- **WP-3 — True hold semantics & monotonic gesture engine (`:core`, Desktop & Android)**: Added `OpenBikeControlServer.holdAction` (`[0x01, opcode, 0x01]` -> hold loop -> guaranteed `[0x01, opcode, 0x00]` in `NonCancellable` `finally` on release, cancellation, disconnect, generation change, or 30 s safety cap). Migrated `ZwiftGestureEngine` to an injectable monotonic clock (`System.nanoTime()`), press-start `ButtonPressProfile` snapshots (mid-press preset switches complete cleanly), configurable per-preset `GestureTimingConfig`, zero-latency-when-unbound `DOUBLE_TAP`, threshold-firing `LONG_PRESS` preserved, `LONG_PRESS` suppressed during holdable steering presses, `reset(suppressHeld = true)`, and resilient per-entry `PresetStore.deserialize`.
- **WP-4 — Desktop Python worker parity & BLE link hygiene**: Eliminated unconditional 55 s left-pod teardown in `zwift_ble_worker.py` (now mirrors `PodKeepAlivePolicy`: unlock-gated 4-Arrow `0x0B` refresh, deferred while any button is held); aligned pod-selection IDs with `ZwiftPods.kt` (`0x0A` added, unpinned Play `0x02`/`0x03` excluded); added monotonic `last_button_at` stamped on notification arrival, bounded notification queue (`maxsize=256`) emitting `RESET` on overflow, 15 s GATT `0x2A19` battery health probe under per-device `gatt_lock`, fresh `BleakScanner.find_device_by_filter` before connect, and cross-OS `address_usable` pin validation.
- **WP-5 — Right Click V2 `0x18` volatile idle reboot (HIL-verified)**: Implemented shared `PodKeepAlivePolicy.isRightPodIdleRebootDue` (strictly `0x0A` Click V2 right, never Click V1 `0x09`) wired on both Android (`ZwiftBleController`, armed strictly after CCCD + `RideOn` handshake) and Desktop (`zwift_ble_worker.py`, with `gatt_lock` double-check, `response=False` `0x18` write, 300 ms settle, and `--probe-idle` diagnostic flag). After Ubuntu HIL confirmed the physical Right Click V2 (`C0:4A:0E:F9:A3:50`) deep-sleeps at 64–66 s when disabled and recovers cleanly across 8+ cycles at 45 s, `rightPodIdleRebootSec` default was promoted to **`45` s** (still toggleable in Settings).
- **WP-6 — Optional foreground window / package click guard**: Added nullable `targetWindow` (Desktop) and `targetPackage` (Android) to `InputConfig` (default `null` for unrestricted legacy behavior, persisted in `PresetStore` v3). Desktop probes active window (`xdotool`/`osascript`/PowerShell) with a strict 500 ms subprocess timeout and logs clearly when Wayland cannot query foreground windows; Android checks `rootInActiveWindow?.packageName`.
- **WP-7 — Verification & attribution**: Verified **88** `:core` tests, **83** `:app` debug unit tests, **126** `:desktop` tests, **16** Python worker tests, **11** release-script tests, Android `lintDebug` + `assembleDebug`, desktop `jar` + headless `--self-test` (`SELF_TEST_OK`). All adapted modules carry GPL-3.0 provenance comments referencing `benoitzelsmann/swift-click@e517a2d`.

## Physical Hardware Verification Results (6 December 2026 — Ubuntu Wayland)

Tested on Ubuntu (`XDG_SESSION_TYPE=wayland`, BlueZ `44:FA:66:0E:10:5E`) with physical Right Click V2 (`C0:4A:0E:F9:A3:50`, `0x0A`), Left 4-Arrow (`F4:C4:59:0C:6F:29`, `0x0B`), and MyWhoosh `5.7.0` (`10.95.63.184`):

- **Test 1 — Right Click V2 `0x18` idle probe (`--probe-idle`): PASSED** — Confirmed 64–66 s deep sleep with `0` s, clean `0x18` reboot + reconnect (4.4–8.1 s single-puck; 7–11 s dual-puck) with `45` s, immediate responsiveness at 90 s, and `0x18` suppression during continuous hold. Fixed stale BlueZ handle fallback in `_resolve_fresh_device` after observing a 30 s `dev_... not found` retry.
- **Test 2 — Live Desktop + MyWhoosh OpenBikeControl: PARTIAL PASS** — Shifting (`SHIFT_UP`/`SHIFT_DOWN`) and force-close/restart recovery (zero stale shift bursts) **PASSED**. Live 5 s continuous steering hold was not yet exercised (subsequently extended to support continuous hold on `LONG_PRESS` as well as `SINGLE_CLICK`).
- **Test 3 — Dual-puck Left 4-Arrow (`0x0B`) refresh: PARTIAL PASS** — Both locked (refreshed ahead of 60 s after `0xFF 0x03` unlock request) and unlocked (stayed connected 107+ s without refreshing) branches **PASSED**; locked mid-press deferral remains to be exercised.
- **Test 4 — Foreground click guard & Android HIL:** Pending live execution on Wayland (with non-empty `targetWindow`) and on a physical Android device.

## Physical Hardware Verification Checklist (Pending HIL Sign-Off)

Run on physical Click V2 right (`0x0A`) and left 4-Arrow (`0x0B`) pucks with live MyWhoosh and Anki:

1. **Right Click V2 90 s idle test on Anki (`0x18` HIL probe)**:
   - Run `python3 desktop/src/main/resources/ble/zwift_ble_worker.py --probe-idle` (or enable the `45 s` Right Click V2 idle-sleep toggle in Settings).
   - Connect right Click V2, press a button in Anki, then leave idle for 90 s.
   - Verify exact `0x18` write timestamp at ~45 s, clean reconnect latency, no alarming disconnect error, and immediate button response at 90 s.
   - Verify holding a button across the 45 s mark suppresses `0x18` until released.
2. **MyWhoosh OpenBikeControl shifting, 5 s steer hold & restart recovery**:
   - Connect MyWhoosh via mDNS (`_openbikecontrol._tcp.local.`). Confirm gear up/down pulses (`0x01`/`0x02`) and capability filtering.
   - Hold Steer Left (`0x18`) / Steer Right (`0x19`) for 5 s: verify continuous steering without firing any unintended `LONG_PRESS`, and immediate steering stop on release (plus clean release if the puck disconnects mid-hold).
   - Force-close and restart MyWhoosh mid-session: verify same-host dedup drops the stale socket and no burst of queued shifts fires on reconnect.
3. **Dual-puck Ride + Anki (`BOTH_CONTROLLERS`) left-pod refresh**:
   - Connect right Click V2 (`0x0A`) + left 4-Arrow (`0x0B`).
   - If unlocked by Zwift, confirm left pod is NOT disconnected at 45–55 s.
   - If locked (unlock request seen), hold a left-pod button across the 45 s threshold and confirm refresh is deferred until button release.
4. **Foreground click/tap guard**:
   - Configure a Screen Click/Tap with a target window/package (e.g. `com.ichi2.anki` on Android or `Anki` on X11/macOS/Windows); verify it fires when focused and logs a non-fatal skip when another app is focused (and on Ubuntu Wayland logs the Wayland unavailability notice).

## Blocked / still requiring real-environment testing

- **Physical BLE hardware**: Pairing, button delivery, sleep and reconnection with the intended controllers on Android and Linux BlueZ still need a hardware check.
- **Target applications**: End-to-end control against physical/signed-in AnkiConnect, AnkiDroid, MyWhoosh OpenBikeControl (including TCP fragmentation), and browser `ankiweb.net` review sessions.
- **Other environments**: Autostart across desktop logins and macOS and Windows builds and execution remain unverified.
