#!/usr/bin/env python3
"""
Zwift Click v2 Cross-Platform BLE Worker
Connects to Zwift Click / Ride controllers via Bleak (BlueZ, CoreBluetooth, WinRT).
Emits STATE, PACKET, BATTERY, RESET, and LOG lines to stdout for consumption by
DesktopZwiftBleController.

BLE link hygiene (notification arrival timestamping, bounded queue overflow reset,
15s GATT battery health probe, fresh scan before connect, cross-OS address
validation, and Right Click v2 volatile 0x18 idle-reboot policy) is adapted from
`Controller` (`idle_recovery_due`, `recover_before_sleep`) and `address_usable` in
benoitzelsmann/swift-click at e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
"""

import argparse
import asyncio
import re
import signal
import sys
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Dict, Optional, Set

# Service and Characteristic UUIDs for Zwift Click & Ride
ZWIFT_FC82_SERVICE_UUID = "0000fc82-0000-1000-8000-00805f9b34fb"
ZWIFT_LEGACY_SERVICE_UUID = "00000001-19ca-4651-86e5-fa29dcdd09d1"
MEASUREMENT_CHAR_UUID = "00000002-19ca-4651-86e5-fa29dcdd09d1"
CONTROL_POINT_CHAR_UUID = "00000003-19ca-4651-86e5-fa29dcdd09d1"
COMMAND_RESPONSE_CHAR_UUID = "00000004-19ca-4651-86e5-fa29dcdd09d1"
BATTERY_LEVEL_CHAR_UUID = "00002a19-0000-1000-8000-00805f9b34fb"

ZWIFT_MANUFACTURER_ID = 0x094A  # 2378 decimal
RIDE_ON_HANDSHAKE = b"RideOn"   # 526964654F6E

# Canonical Zwift pod device IDs (mirrored 1:1 from Kotlin :core ZwiftPods.kt).
# Zwift Play (0x02/0x03) is intentionally excluded from automatic right_only/both
# selection so desktop and Android share one policy source of truth.
DEVICE_ID_PLAY_RIGHT = 0x02
DEVICE_ID_PLAY_LEFT = 0x03
DEVICE_ID_RIGHT_POD = 0x07
DEVICE_ID_LEFT_POD = 0x08
DEVICE_ID_CLICK = 0x09
DEVICE_ID_CLICK_V2_RIGHT = 0x0A
DEVICE_ID_RIDE_LEFT = 0x0B  # Click v2 4-Arrow left pod

RIGHT_POD_TYPES = (DEVICE_ID_RIGHT_POD, DEVICE_ID_CLICK_V2_RIGHT)
LEFT_POD_TYPES = (DEVICE_ID_LEFT_POD, DEVICE_ID_RIDE_LEFT)

# 4-Arrow (0x0B) keep-alive constants mirrored from Kotlin :core PodKeepAlivePolicy.kt
FOUR_ARROW_BOOT_BURST_SEC = 2.0
FOUR_ARROW_REFRESH_AT_SEC = 45.0
FOUR_ARROW_SILENCE_FACTOR = 2.0

# BLE link hygiene constants
NOTIFICATION_QUEUE_MAXSIZE = 256
BATTERY_POLL_INTERVAL_SEC = 15.0
GATT_IO_TIMEOUT_SEC = 5.0
HANDSHAKE_GATT_TIMEOUT_SEC = 10.0
MAX_TRACKED_MACS = 512

# Right Click v2 (0x0A) volatile 0x18 idle-reboot constants (mirrored from Kotlin :core PodKeepAlivePolicy.kt).
RIGHT_POD_IDLE_REBOOT_DEFAULT_SEC = 55
RIGHT_POD_IDLE_REBOOT_RECOMMENDED_SEC = 55
RIGHT_POD_IDLE_REBOOT_SETTLE_SEC = 0.3
VOLATILE_IDLE_REBOOT_COMMAND = b"\x18"

UNLOCK_REQUEST_PREFIX = bytes((0xFF, 0x03, 0x00, 0x0A, 0x21))
BUTTON_MESSAGE_IDS = (0x23, 0x37)

_MAC_RE = re.compile(r"^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
_UUID_RE = re.compile(r"^[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}$")


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")

POD_LABELS = {
    DEVICE_ID_PLAY_RIGHT: "PlayRight(0x02)",
    DEVICE_ID_PLAY_LEFT: "PlayLeft(0x03)",
    DEVICE_ID_RIGHT_POD: "RightPod(0x07)",
    DEVICE_ID_LEFT_POD: "LeftPod(0x08)",
    DEVICE_ID_CLICK: "Click(0x09)",
    DEVICE_ID_CLICK_V2_RIGHT: "ClickV2Right(0x0A)",
    DEVICE_ID_RIDE_LEFT: "Click4Way(0x0B)",
}
# A Click v2 4-Arrow pod (0x0B) starts an ECDH exchange with this prefix while no Zwift app has
# unlocked it in the last ~24 hours. Such a pod stops reporting buttons about 60 s after connecting.
ZWIFT_UNLOCK_REQUEST_PREFIX = UNLOCK_REQUEST_PREFIX


def printable_text(value, limit: int = 0) -> str:
    """ASCII 32-126 only. Stdout is a line protocol the desktop app parses, so nothing an advertised
    device name or a Bluetooth stack error contained may break or extend a record."""
    text = "".join(ch if 32 <= ord(ch) < 127 else "?" for ch in str(value))
    return text[:limit] if limit > 0 else text


def log(level: str, msg: str):
    print(f"LOG {level} {printable_text(msg)}", flush=True)


def emit_state(state: str, mac: str = ""):
    # The second field can be an error text from the Bluetooth stack, so it gets the same guard as log().
    if mac:
        print(f"STATE {state} {printable_text(mac)}", flush=True)
    else:
        print(f"STATE {state}", flush=True)


def emit_packet(mac: str, hex_bytes: str):
    print(f"PACKET {mac} {hex_bytes}", flush=True)


def emit_battery(mac: str, percent: int, source: str = "gatt"):
    print(f"BATTERY {mac} {percent} {source}", flush=True)


def emit_reset(mac: str, reason: str = "queue_overflow"):
    print(f"RESET {mac} {reason}", flush=True)


def address_usable(address: str, platform: Optional[str] = None) -> bool:
    """
    Validate a saved BLE address for the current OS.
    macOS (CoreBluetooth) identifies peripherals by UUID (never MAC), whereas
    Windows and Linux (BlueZ) use MAC addresses (never CoreBluetooth UUIDs).
    Adapted from `address_usable` in benoitzelsmann/swift-click@e517a2d (GPL-3.0).
    """
    addr = (address or "").strip()
    if not addr:
        return False
    plat = platform or sys.platform
    if plat == "darwin":
        return not bool(_MAC_RE.fullmatch(addr))
    if plat in ("win32", "linux") or plat.startswith("linux"):
        return not bool(_UUID_RE.fullmatch(addr))
    return True


def is_unlock_request(payload: bytes) -> bool:
    return len(payload) > len(UNLOCK_REQUEST_PREFIX) and payload[:len(UNLOCK_REQUEST_PREFIX)] == UNLOCK_REQUEST_PREFIX


def parse_buttons_held(payload: bytes) -> Optional[bool]:
    """
    Return True if any button is held in a 0x23 or 0x37 notification, False if all
    buttons are released, or None if the payload is not a button-state message.
    """
    if not payload:
        return None
    msg_id = payload[0]
    if msg_id == 0x23:
        if len(payload) < 3 or payload[1] != 0x08:
            return None
        val = 0
        shift = 0
        idx = 2
        bytes_read = 0
        while idx < len(payload):
            if bytes_read >= 5:
                return None
            b = payload[idx]
            val |= (b & 0x7F) << shift
            bytes_read += 1
            idx += 1
            if (b & 0x80) == 0:
                active_mask = (~val) & 0x3FFFF
                return active_mask != 0
            shift += 7
        return None
    if msg_id == 0x37:
        # Click v1 protobuf: field 1 = plus, field 2 = minus; 0 (ON/default) = pressed, 1 = released.
        plus = 0
        minus = 0
        pos = 1
        while pos < len(payload):
            tag = 0
            shift = 0
            while pos < len(payload) and shift < 70:
                b = payload[pos]
                pos += 1
                tag |= (b & 0x7F) << shift
                if (b & 0x80) == 0:
                    break
                shift += 7
            else:
                return None
            field_num = tag >> 3
            wire_type = tag & 7
            if wire_type == 0:
                v = 0
                shift = 0
                while pos < len(payload) and shift < 70:
                    b = payload[pos]
                    pos += 1
                    v |= (b & 0x7F) << shift
                    if (b & 0x80) == 0:
                        break
                    shift += 7
                else:
                    return None
                if field_num == 1:
                    plus = v
                elif field_num == 2:
                    minus = v
            elif wire_type == 1:
                if pos + 8 > len(payload):
                    return None
                pos += 8
            elif wire_type == 2:
                length = 0
                shift = 0
                while pos < len(payload) and shift < 70:
                    b = payload[pos]
                    pos += 1
                    length |= (b & 0x7F) << shift
                    if (b & 0x80) == 0:
                        break
                    shift += 7
                else:
                    return None
                if pos + length > len(payload):
                    return None
                pos += length
            elif wire_type == 5:
                if pos + 4 > len(payload):
                    return None
                pos += 4
            else:
                return None
        return (plus == 0) or (minus == 0)
    return None


@dataclass
class PodSession:
    mac: str
    side: str
    pod_type: Optional[int]
    client: object
    connected_at: float
    last_packet_at: float
    last_button_at: float
    gatt_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    queue: asyncio.Queue = field(default_factory=lambda: asyncio.Queue(maxsize=NOTIFICATION_QUEUE_MAXSIZE))
    unlock_request_seen: bool = False
    traffic_after_boot: bool = False
    buttons_held: bool = False
    active_hold_action: bool = False
    refreshing: bool = False
    refresh_pending: bool = False
    tasks: list = field(default_factory=list)


def _build_arg_parser():
    parser = argparse.ArgumentParser(description="Zwift Click v2 BLE Worker")
    parser.add_argument("--pinned-right", default="", help="Pinned MAC address or UUID for Right Pod")
    parser.add_argument("--pinned-left", default="", help="Pinned MAC address or UUID for Left Pod")
    parser.add_argument("--pod-mode", default="", choices=["", "single", "right_only", "both"], help="Controller mode")
    parser.add_argument("--right-only", default="true", help="Legacy flag for single/right pod mode (true/false)")
    parser.add_argument("--legacy-shared", default="false", help="Legacy flag for single controller mode (true/false)")
    parser.add_argument("--left-reconnect-sec", type=int, default=55, help="4-Arrow silence threshold base interval in seconds (0=disabled)")
    parser.add_argument(
        "--right-idle-reboot-sec",
        type=int,
        default=RIGHT_POD_IDLE_REBOOT_DEFAULT_SEC,
        help="Right Click v2 (0x0A) volatile 0x18 idle-reboot interval in seconds (0=disabled)",
    )
    parser.add_argument(
        "--probe-idle",
        action="store_true",
        help="Standalone HIL diagnostic mode for Right Click v2 0x18 idle reboot (defaults interval to 55s if 0 and logs monotonic/UTC timings)",
    )
    parser.add_argument("--scan-test", action="store_true", help="Run in scan-test mode (scan, connect, stream, exit 0)")
    parser.add_argument("--duration", type=int, default=15, help="Duration for scan-test mode in seconds")
    return parser


def parse_worker_args(argv=None):
    args = _build_arg_parser().parse_args(argv)
    resolved_idle = max(0, int(args.right_idle_reboot_sec))
    if args.probe_idle and resolved_idle == 0:
        resolved_idle = RIGHT_POD_IDLE_REBOOT_RECOMMENDED_SEC
    args.right_idle_reboot_sec = resolved_idle
    return args


if "--protocol-version" in sys.argv:
    print("CLICKCONTROL_BLE_PROTOCOL_6", flush=True)
    sys.exit(0)

if "--help" in sys.argv or "-h" in sys.argv:
    _build_arg_parser().parse_args()
    sys.exit(0)


try:
    from bleak import BleakScanner, BleakClient
    from bleak.exc import BleakError
except ImportError:
    log("ERROR", "Python module 'bleak' is not installed. Please run: pip install bleak")
    emit_state("ERROR", "bleak_not_installed")
    sys.exit(1)


def is_zwift_device(device, adv_data) -> bool:
    uuids = [str(u).lower() for u in (adv_data.service_uuids or [])]
    if ZWIFT_FC82_SERVICE_UUID.lower() in uuids or ZWIFT_LEGACY_SERVICE_UUID.lower() in uuids:
        return True

    if adv_data.manufacturer_data and ZWIFT_MANUFACTURER_ID in adv_data.manufacturer_data:
        return True

    name = (device.name or adv_data.local_name or "").strip().lower()
    for prefix in ("zwift click", "zwift ride", "zwift play", "zwift"):
        if name.startswith(prefix) or prefix in name:
            return True

    return False


def pod_type_from_adv(adv_data) -> Optional[int]:
    if adv_data is not None and getattr(adv_data, "manufacturer_data", None):
        data = adv_data.manufacturer_data.get(ZWIFT_MANUFACTURER_ID, b"")
        if len(data) > 0:
            return data[0]
    return None


def advertised_side(adv_data):
    """The side a controller advertises through its Zwift device id, or None when that is unknown."""
    data = (getattr(adv_data, "manufacturer_data", None) or {}).get(ZWIFT_MANUFACTURER_ID, b"")
    if not data:
        return None
    if data[0] in LEFT_POD_TYPES:
        return "LEFT"
    if data[0] in RIGHT_POD_TYPES:
        return "RIGHT"
    return None


def is_left_pod(adv_data) -> bool:
    pod_type = pod_type_from_adv(adv_data)
    return pod_type in LEFT_POD_TYPES


def pod_label(adv_data) -> str:
    pod_type = pod_type_from_adv(adv_data)
    return "type unknown" if pod_type is None else POD_LABELS.get(pod_type, f"Pod(0x{pod_type:02X})")


def is_zwift_unlock_request(data: bytes) -> bool:
    return is_unlock_request(data)


def format_bleak_error(err: Exception) -> str:
    msg = str(err).strip()
    lower = msg.lower()
    if any(k in lower for k in ("notready", "powered", "no bluetooth adapter", "adapter not found", "resource is not ready")):
        return "Bluetooth adapter is turned off or unavailable — enable Bluetooth in system settings"
    if "org.freedesktop.dbus" in lower or "permission denied" in lower:
        return f"Bluetooth D-Bus permission error: {msg}"
    return msg or err.__class__.__name__


async def setup_and_handshake(
    client: BleakClient,
    mac: str,
    is_current=None,
    unlock_reported=None,
    on_packet=None,
) -> bool:
    emit_state("HANDSHAKING", mac)
    log("INFO", f"Connected to {mac}. Performing 'RideOn' handshake & characteristic discovery...")

    measurement_char = None
    control_point_char = None
    command_response_char = None
    zwift_services = []

    for service in client.services:
        s_uuid = service.uuid.lower()
        if (s_uuid == ZWIFT_FC82_SERVICE_UUID.lower() or
            s_uuid == ZWIFT_LEGACY_SERVICE_UUID.lower() or
            "fc82" in s_uuid or
            "19ca-4651-86e5-fa29dcdd09d1" in s_uuid):
            zwift_services.append(service)

    search_services = zwift_services if zwift_services else client.services

    for service in search_services:
        for char in service.characteristics:
            c_uuid = char.uuid.lower()
            if c_uuid == MEASUREMENT_CHAR_UUID.lower():
                measurement_char = char
            elif c_uuid == CONTROL_POINT_CHAR_UUID.lower():
                control_point_char = char
            elif c_uuid == COMMAND_RESPONSE_CHAR_UUID.lower():
                command_response_char = char

    if not measurement_char:
        for service in zwift_services:
            for char in service.characteristics:
                # Protocol replies are never button state, whatever else is missing.
                if char.uuid.lower() == COMMAND_RESPONSE_CHAR_UUID.lower():
                    continue
                props = [p.lower() for p in char.properties]
                if "notify" in props or "indicate" in props:
                    measurement_char = char
                    log("INFO", f"Discovered fallback measurement characteristic {char.uuid} on {mac}")
                    break
            if measurement_char:
                break

    if not control_point_char:
        for service in zwift_services:
            for char in service.characteristics:
                props = [p.lower() for p in char.properties]
                if "write-without-response" in props or "write" in props:
                    control_point_char = char
                    log("INFO", f"Discovered fallback control point characteristic {char.uuid} on {mac}")
                    break
            if control_point_char:
                break

    # Shared with the worker so that a pod which reconnects is reported once, not once per session.
    reported_unlocks = unlock_reported if unlock_reported is not None else set()

    def notification_handler(sender, data: bytearray):
        if is_current is not None and not is_current():
            return
        if is_zwift_unlock_request(data) and mac not in reported_unlocks:
            if len(reported_unlocks) >= MAX_TRACKED_MACS:
                reported_unlocks.clear()
            reported_unlocks.add(mac)
            log("WARN", f"Zwift unlock request from {mac}: the Zwift app has not unlocked this 4-Arrow pod in "
                        "the last ~24h, so its firmware stops it reporting buttons about 60s after each connect. "
                        "To unlock it: stop the bridge, pair the Click in the Zwift app for about 20 seconds, "
                        "quit Zwift, then start the bridge again. Zwift does not lock the A/B controller.")
        raw = bytes(data)
        if on_packet is not None:
            on_packet(raw)
        else:
            emit_packet(mac, raw.hex().upper())

    def command_response_handler(sender, data: bytearray):
        # Protocol replies such as the 'RideOn' acknowledgement travel here, never button state.
        if is_current is not None and not is_current():
            return
        text = "".join(chr(b) if 32 <= b <= 126 else "." for b in data)
        log("INFO", f"Command response on {mac}: '{text}' [{data.hex(' ').upper()}]")

    if not measurement_char or not control_point_char:
        log("ERROR", f"Required Zwift characteristics missing on {mac}")
        return False

    try:
        await asyncio.wait_for(
            client.start_notify(measurement_char, notification_handler),
            timeout=HANDSHAKE_GATT_TIMEOUT_SEC,
        )
        log("INFO", f"Subscribed to measurement notifications ({measurement_char.uuid}) on {mac}")
    except Exception as ne:
        log("ERROR", f"Failed to subscribe to measurement char on {mac}: {ne}")
        return False

    # Click v2 pods (0x0A / 0x0B) acknowledge 'RideOn' on the command-response characteristic, as on
    # Android, so it is subscribed before the handshake write. Older pods report buttons without it,
    # which is why a failure here is only logged.
    if command_response_char is not None and command_response_char is not measurement_char:
        props = [p.lower() for p in command_response_char.properties]
        if "notify" in props or "indicate" in props:
            try:
                await asyncio.wait_for(
                    client.start_notify(command_response_char, command_response_handler),
                    timeout=HANDSHAKE_GATT_TIMEOUT_SEC,
                )
                log("INFO", f"Subscribed to command response updates ({command_response_char.uuid}) on {mac}")
            except Exception as ne:
                log("WARN", f"Failed to subscribe to command response char on {mac}: {ne}")

    props = [p.lower() for p in control_point_char.properties]
    initial_response = "write" in props or "write-without-response" not in props
    try:
        await asyncio.wait_for(
            client.write_gatt_char(control_point_char, RIDE_ON_HANDSHAKE, response=initial_response),
            timeout=HANDSHAKE_GATT_TIMEOUT_SEC,
        )
        log("INFO", f"RideOn handshake write succeeded (response={initial_response}) on {mac}")
    except Exception as we:
        fallback_response = not initial_response
        log("WARN", f"RideOn write with response={initial_response} failed ({we}), retrying with response={fallback_response}...")
        try:
            await asyncio.wait_for(
                client.write_gatt_char(control_point_char, RIDE_ON_HANDSHAKE, response=fallback_response),
                timeout=HANDSHAKE_GATT_TIMEOUT_SEC,
            )
            log("INFO", f"RideOn handshake fallback succeeded (response={fallback_response}) on {mac}")
        except Exception as we2:
            log("ERROR", f"RideOn handshake failed on {mac}: {we2}")
            return False

    for service in zwift_services:
        for char in service.characteristics:
            c_uuid = char.uuid.lower()
            if measurement_char and c_uuid == measurement_char.uuid.lower():
                continue
            if c_uuid == COMMAND_RESPONSE_CHAR_UUID.lower() or "00000004-19ca-4651-86e5-fa29dcdd09d1" in c_uuid:
                continue
            props = [p.lower() for p in char.properties]
            if "notify" in props:
                try:
                    await asyncio.wait_for(
                        client.start_notify(char, notification_handler),
                        timeout=HANDSHAKE_GATT_TIMEOUT_SEC,
                    )
                    log("INFO", f"Subscribed to additional notify characteristic {char.uuid} on {mac}")
                except Exception as ne:
                    log("WARN", f"Failed to subscribe to additional notify char {char.uuid} on {mac}: {ne}")

    return True


class ZwiftBleWorker:
    def __init__(
        self,
        pinned_right: str = "",
        pinned_left: str = "",
        pod_mode: str = "",
        right_only: bool = True,
        legacy_shared: bool = False,
        left_reconnect_sec: int = 55,
        right_idle_reboot_sec: int = RIGHT_POD_IDLE_REBOOT_DEFAULT_SEC,
        probe_idle: bool = False,
        platform: Optional[str] = None,
        clock=time.monotonic,
    ):
        self.platform = platform or sys.platform
        self.clock = clock
        self.pinned_right = self._validate_pin(pinned_right, "right")
        self.pinned_left = self._validate_pin(pinned_left, "left")
        mode = (pod_mode or "").strip().lower()
        if mode in ("single", "right_only", "both"):
            self.pod_mode = mode
        elif legacy_shared:
            self.pod_mode = "single"
        elif right_only:
            self.pod_mode = "right_only"
        else:
            self.pod_mode = "both"
        self.right_only = (self.pod_mode == "right_only")
        self.legacy_shared = (self.pod_mode == "single")
        self.left_reconnect_sec = max(0, int(left_reconnect_sec))
        self.probe_idle = bool(probe_idle)
        resolved_idle = max(0, int(right_idle_reboot_sec))
        if self.probe_idle and resolved_idle == 0:
            resolved_idle = RIGHT_POD_IDLE_REBOOT_RECOMMENDED_SEC
        self.right_idle_reboot_sec = resolved_idle
        self._probe_last_reboot_at: Dict[str, float] = {}
        self.left_connected_at = None
        self.stop_task = None
        self.discovered_macs: Set[str] = set()
        self.reported_unknown: Set[str] = set()
        self.reported_types: Set[str] = set()
        self.unlock_reported: Set[str] = set()
        self.running = True
        self.active_clients: Dict[str, object] = {}  # mac -> BleakClient
        self.sessions: Dict[str, PodSession] = {}    # mac -> PodSession
        self.connected_macs: Set[str] = set()
        self.connected_sides: Dict[str, str] = {}

    def _validate_pin(self, raw_pin: str, label: str) -> str:
        pin = (raw_pin or "").strip().upper()
        if not pin:
            return ""
        if not address_usable(pin, self.platform):
            log(
                "WARN",
                f"Cleared incompatible saved {label} controller address '{pin}' for platform '{self.platform}' "
                f"(re-pin on this OS if needed)"
            )
            return ""
        return pin

    def _pins(self):
        return {p for p in (self.pinned_right, self.pinned_left) if p}

    def _track_mac(self, bucket: Set[str], mac: str) -> bool:
        if mac in bucket:
            return False
        if len(bucket) >= MAX_TRACKED_MACS:
            bucket.clear()
        bucket.add(mac)
        return True

    def fallback_side_for(self, mac, adv_data):
        """Side for a Zwift device of unknown type in two-controller mode: the free side that has no
        pin. A device that advertises a known type is assigned by side_for() alone, so that a pin
        keeps it free for another device, as on Android."""
        if self.pod_mode != "both" or advertised_side(adv_data) is not None:
            return None
        mac = mac.upper()
        if "RIGHT" not in self.connected_sides.values() and not self.pinned_right and mac != self.pinned_left:
            return "RIGHT"
        if "LEFT" not in self.connected_sides.values() and not self.pinned_left and mac != self.pinned_right:
            return "LEFT"
        return None

    def side_for(self, mac, adv_data):
        mac = mac.upper()
        if mac == self.pinned_right and mac == self.pinned_left:
            return None
        pins = self._pins()
        pod_type = pod_type_from_adv(adv_data)

        if self.pod_mode == "single":
            if pins and mac not in pins:
                return None
            if mac == self.pinned_left:
                return "LEFT" if "LEFT" not in self.connected_sides.values() else None
            if mac == self.pinned_right:
                return "RIGHT" if "RIGHT" not in self.connected_sides.values() else None
            if pod_type in LEFT_POD_TYPES:
                return "LEFT" if "LEFT" not in self.connected_sides.values() else None
            return "RIGHT" if "RIGHT" not in self.connected_sides.values() else "LEFT"

        if self.pod_mode == "right_only":
            if mac == self.pinned_right:
                return "RIGHT"
            if not self.pinned_right and pod_type in RIGHT_POD_TYPES:
                return "RIGHT"
            return None

        # pod_mode == "both"
        if mac == self.pinned_right:
            return "RIGHT"
        if mac == self.pinned_left:
            return "LEFT"
        if pod_type in LEFT_POD_TYPES:
            return "LEFT" if not self.pinned_left else None
        if pod_type in RIGHT_POD_TYPES:
            return "RIGHT" if not self.pinned_right else None
        return None

    def update_connection_state(self, changed_mac: str = ""):
        pass

    def should_refresh_four_arrow(self, session: PodSession, now: Optional[float] = None) -> bool:
        """
        Mirror Kotlin :core PodKeepAlivePolicy:
        Only refresh a 4-Arrow (0x0B) pod when keep-alive is enabled, it requested
        Zwift's unlock, at least FOUR_ARROW_REFRESH_AT_SEC have elapsed, and no
        buttons are currently held.
        """
        if self.left_reconnect_sec <= 0:
            return False
        if session.pod_type != DEVICE_ID_RIDE_LEFT:
            return False
        if not session.unlock_request_seen:
            return False
        current = self.clock() if now is None else now
        if (current - session.connected_at) < FOUR_ARROW_REFRESH_AT_SEC:
            return False
        if session.buttons_held:
            session.refresh_pending = True
            return False
        return True

    def is_four_arrow_silent(self, session: PodSession, now: Optional[float] = None) -> bool:
        if self.left_reconnect_sec <= 0 or session.pod_type != DEVICE_ID_RIDE_LEFT:
            return False
        current = self.clock() if now is None else now
        threshold = self.left_reconnect_sec * FOUR_ARROW_SILENCE_FACTOR
        return (current - session.last_packet_at) >= threshold

    def idle_recovery_due(self, session: PodSession, now: Optional[float] = None) -> bool:
        """
        Return True when a Right Click v2 (0x0A) pod is eligible and due for a
        volatile 0x18 idle reboot. Strictly excludes Click v1 (0x09) and never
        fires while any button is held or a hold action is active.
        Adapted from `idle_recovery_due` in benoitzelsmann/swift-click@e517a2d (GPL-3.0).
        """
        if session.pod_type != DEVICE_ID_CLICK_V2_RIGHT:
            return False
        if self.right_idle_reboot_sec <= 0:
            return False
        if session.buttons_held or session.active_hold_action:
            return False
        current = self.clock() if now is None else now
        return (current - session.last_button_at) >= self.right_idle_reboot_sec

    def enqueue_notification(self, session: PodSession, payload: bytes) -> bool:
        """
        Stamp arrival time before queuing so a busy queue never causes false idle
        timeouts. On overflow, drain and emit RESET so Kotlin clears held buttons.
        """
        now = self.clock()
        session.last_packet_at = now
        if payload[:1] and payload[0] in BUTTON_MESSAGE_IDS:
            session.last_button_at = now
            if self.probe_idle:
                log("INFO", f"[probe-idle] button_press mac={session.mac} mono={now:.3f} utc={_utc_now_iso()}")
        if (now - session.connected_at) >= FOUR_ARROW_BOOT_BURST_SEC:
            session.traffic_after_boot = True
        if is_unlock_request(payload):
            session.unlock_request_seen = True
        held = parse_buttons_held(payload)
        if held is not None:
            session.buttons_held = held
            if held:
                session.traffic_after_boot = True
        try:
            session.queue.put_nowait(payload)
            return True
        except asyncio.QueueFull:
            while not session.queue.empty():
                try:
                    session.queue.get_nowait()
                except asyncio.QueueEmpty:
                    break
            session.buttons_held = False
            log("WARN", f"Notification queue overflow on {session.mac}; resetting button states")
            emit_reset(session.mac, "queue_overflow")
            return False

    async def _drain_notifications(self, session: PodSession):
        while self.running and self.active_clients.get(session.mac) is session.client:
            payload = await session.queue.get()
            if self.active_clients.get(session.mac) is not session.client:
                return
            emit_packet(session.mac, payload.hex().upper())
            if session.refresh_pending and not session.buttons_held and self.should_refresh_four_arrow(session):
                session.refresh_pending = False
                await self._refresh_session(session, "4-Arrow deferred refresh after button release")
                return

    async def _battery_health_loop(self, session: PodSession, interval: float = BATTERY_POLL_INTERVAL_SEC):
        """
        15s GATT battery read under gatt_lock acts as a dead-link probe to catch
        silent OS BLE drops where disconnected_callback never fires.
        """
        while self.running and self.active_clients.get(session.mac) is session.client:
            await asyncio.sleep(interval)
            if not self.running or self.active_clients.get(session.mac) is not session.client:
                return
            read_gatt = getattr(session.client, "read_gatt_char", None)
            if read_gatt is None:
                return
            try:
                async with session.gatt_lock:
                    value = await asyncio.wait_for(read_gatt(BATTERY_LEVEL_CHAR_UUID), timeout=GATT_IO_TIMEOUT_SEC)
                if value and len(value) >= 1 and value[0] <= 100:
                    emit_battery(session.mac, int(value[0]), "gatt")
            except asyncio.CancelledError:
                raise
            except Exception as err:
                log("WARN", f"Battery health probe failed on {session.mac} ({err}); dropping stale link")
                await self._refresh_session(session, "battery health probe failed")
                return

    async def _right_pod_idle_reboot_loop(self, session: PodSession, interval: float = 1.0):
        """
        Prevent Right Click v2 (0x0A) 60s deep sleep via volatile 0x18 reboot.
        Adapted from `recover_before_sleep` in benoitzelsmann/swift-click@e517a2d (GPL-3.0).
        Only spawned after setup_and_handshake succeeds.
        """
        while self.running and self.active_clients.get(session.mac) is session.client:
            await asyncio.sleep(interval)
            if not self.running or self.active_clients.get(session.mac) is not session.client:
                return
            if not self.idle_recovery_due(session):
                continue
            try:
                async with session.gatt_lock:
                    # Input or a hold action may have arrived while waiting on gatt_lock.
                    if not self.idle_recovery_due(session):
                        continue
                    if not self.running or self.active_clients.get(session.mac) is not session.client:
                        return
                    session.refreshing = True
                    emit_state("REFRESHING_RIGHT", session.mac)
                    write_now = self.clock()
                    if self.probe_idle:
                        self._probe_last_reboot_at[session.mac] = write_now
                        log(
                            "INFO",
                            f"[probe-idle] write_0x18 mac={session.mac} idle_s={write_now - session.last_button_at:.3f} "
                            f"mono={write_now:.3f} utc={_utc_now_iso()}",
                        )
                    await asyncio.wait_for(
                        session.client.write_gatt_char(
                            CONTROL_POINT_CHAR_UUID,
                            VOLATILE_IDLE_REBOOT_COMMAND,
                            response=False,
                        ),
                        timeout=GATT_IO_TIMEOUT_SEC,
                    )
            except asyncio.CancelledError:
                raise
            except Exception as err:
                log("WARN", f"Preventive 0x18 write failed on {session.mac} ({err}); refreshing link")
                await self._refresh_session(session, f"Idle: 0x18 write failed ({err})")
                return
            await asyncio.sleep(RIGHT_POD_IDLE_REBOOT_SETTLE_SEC)
            await self._refresh_session(session, "Idle: preventive 0x18 reboot")
            return

    async def _refresh_session(self, session: PodSession, reason: str):
        if self.active_clients.get(session.mac) is not session.client:
            return
        log("INFO", f"Refreshing {session.mac}: {reason}")
        self._forget_client(session.mac, session.client)
        try:
            await session.client.disconnect()
        except Exception:
            pass

    def _forget_client(self, mac, client):
        if self.active_clients.get(mac) is not client:
            return
        del self.active_clients[mac]
        session = self.sessions.pop(mac, None)
        if session is not None:
            for task in session.tasks:
                if task is not asyncio.current_task() and not task.done():
                    task.cancel()
            session.tasks.clear()
        self.connected_macs.discard(mac)
        if self.connected_sides.pop(mac, None) == "LEFT":
            self.left_connected_at = None
        if session is None or not session.refreshing:
            emit_state("DISCONNECTED", mac)
        self.update_connection_state(mac)

    async def check_four_arrow_watchdogs(self, now: Optional[float] = None):
        current = self.clock() if now is None else now
        for session in list(self.sessions.values()):
            if self.active_clients.get(session.mac) is not session.client:
                continue
            if self.is_four_arrow_silent(session, current):
                await self._refresh_session(
                    session,
                    f"4-Arrow pod silent for {int(self.left_reconnect_sec * FOUR_ARROW_SILENCE_FACTOR)}s"
                )
            elif self.should_refresh_four_arrow(session, current):
                await self._refresh_session(
                    session,
                    "4-Arrow pod has no Zwift unlock; refreshing ahead of 60s limit"
                )

    async def _resolve_fresh_device(self, device, mac: str):
        """
        Perform a fresh BleakScanner.find_device_by_filter before connecting on
        Windows/Linux to avoid stale OS GATT handles (e.g. right after a 0x18 reboot
        where BlueZ may still hold an expired dev_XX_XX object). Returns None if
        the device has not advertised fresh yet so the caller retries scanning cleanly.
        """
        finder = getattr(BleakScanner, "find_device_by_filter", None)
        if finder is None:
            return device
        try:
            return await finder(lambda d, _adv: d.address.upper() == mac, timeout=4.0)
        except Exception:
            return None

    async def run(self):
        log("INFO", f"Starting Zwift BLE Worker (pod_mode={self.pod_mode}, pinned_right='{self.pinned_right}', pinned_left='{self.pinned_left}')")
        emit_state("SCANNING")

        while self.running:
            try:
                await self.check_four_arrow_watchdogs()

                if self.pod_mode in ("single", "right_only") and len(self.connected_macs) >= 1:
                    await asyncio.sleep(1.0)
                    continue

                if len(self.connected_macs) >= 2:
                    await asyncio.sleep(1.0)
                    continue

                emit_state("SCANNING")

                found_device = None
                found_adv = None
                found_side = None
                fallback_device = None
                fallback_adv = None
                fallback_first_seen = None
                found_event = asyncio.Event()

                def detection_callback(device, adv_data):
                    nonlocal found_device, found_adv, found_side
                    nonlocal fallback_device, fallback_adv, fallback_first_seen
                    if not self.running or found_event.is_set():
                        return
                    mac_upper = device.address.upper()
                    if mac_upper in self.connected_macs or mac_upper in self.active_clients:
                        return
                    if not is_zwift_device(device, adv_data):
                        return

                    if self._track_mac(self.discovered_macs, mac_upper):
                        emit_state("DISCOVERED", mac_upper)
                    pod_type = pod_label(adv_data)
                    if pod_type != "type unknown" and self._track_mac(self.reported_types, mac_upper):
                        name = printable_text(getattr(device, "name", None) or getattr(adv_data, "local_name", None) or "Zwift Click", 48)
                        log("INFO", f"Discovered Zwift controller {mac_upper}: pod={pod_type}, name='{name}'")

                    side = self.side_for(mac_upper, adv_data)
                    if side is not None:
                        if side in self.connected_sides.values():
                            return
                        found_device = device
                        found_adv = adv_data
                        found_side = side
                        found_event.set()
                        return

                    pins = self._pins()
                    if self.pod_mode == "single" and pins and mac_upper not in pins:
                        if self._track_mac(self.reported_unknown, mac_upper):
                            log("INFO", f"Ignored controller {mac_upper} ({pod_label(adv_data)}) (pinned to {', '.join(sorted(pins))} so your second controller stays free)")
                        return

                    if self.pod_mode == "right_only":
                        if self._track_mac(self.reported_unknown, mac_upper):
                            log("INFO", f"Ignored controller {mac_upper} ({pod_label(adv_data)}) because ClickControl is set to connect only to the A/B controller")
                        return

                    # Only a device of unknown type in two-controller mode waits for the delayed fallback.
                    fallback_side = self.fallback_side_for(mac_upper, adv_data)
                    if fallback_side is not None:
                        fallback_device = device
                        fallback_adv = adv_data
                        if fallback_first_seen is None:
                            fallback_first_seen = self.clock()
                        if self.clock() - fallback_first_seen >= 0.6:
                            found_device = device
                            found_adv = adv_data
                            found_side = fallback_side
                            found_event.set()
                    elif self._track_mac(self.reported_unknown, mac_upper):
                        identified = advertised_side(adv_data)
                        if self.pod_mode == "both" and identified is not None:
                            log("INFO", f"Ignored controller {mac_upper} ({pod_label(adv_data)}) because the {identified.lower()} side is pinned to another address")
                        else:
                            log("INFO", f"Ignored unassigned Zwift device {mac_upper}; pin its address in Hardware settings if needed")

                scanner = BleakScanner(detection_callback=detection_callback)
                try:
                    await scanner.start()
                    try:
                        await asyncio.wait_for(found_event.wait(), timeout=4.0)
                    except asyncio.TimeoutError:
                        pass
                finally:
                    try:
                        await scanner.stop()
                    except Exception as se:
                        log("WARN", f"Scanner stop exception: {se}")

                await asyncio.sleep(0.25)

                if found_device is None and fallback_device is not None and self.running:
                    fallback_side = self.fallback_side_for(fallback_device.address.upper(), fallback_adv)
                    if fallback_side is not None:
                        found_device = fallback_device
                        found_adv = fallback_adv
                        found_side = fallback_side

                if found_device is not None and self.running:
                    mac_upper = found_device.address.upper()
                    target_side = found_side or self.side_for(mac_upper, found_adv)
                    if target_side:
                        fresh_device = await self._resolve_fresh_device(found_device, mac_upper)
                        if fresh_device is not None:
                            await self.connect_device(fresh_device, mac_upper, target_side, pod_type=pod_type_from_adv(found_adv))
                        else:
                            log("INFO", f"Controller {mac_upper} did not answer fresh scan yet; retrying scan...")

                await asyncio.sleep(0.5)

            except BleakError as be:
                friendly = format_bleak_error(be)
                log("ERROR", f"Bluetooth scan error: {friendly}")
                emit_state("ERROR", friendly)
                await asyncio.sleep(3.0)
            except Exception as e:
                friendly = format_bleak_error(e)
                log("ERROR", f"Unexpected scan exception: {friendly}")
                emit_state("ERROR", friendly)
                await asyncio.sleep(3.0)

    async def connect_device(self, device, mac: str, side: str, pod_type: Optional[int] = None):
        if mac in self.connected_macs or mac in self.active_clients:
            return

        log("INFO", f"Connecting GATT to {mac} (side={side})...")
        emit_state("CONNECTING", mac)

        def on_disconnect(client):
            if self.active_clients.get(mac) is not client:
                return
            sess = self.sessions.get(mac)
            if sess is not None and sess.refreshing:
                log("INFO", f"Device disconnected after preventive 0x18 reboot: {mac}")
            else:
                log("WARN", f"Device disconnected (asleep or out of range): {mac}")
            if self.probe_idle:
                log("INFO", f"[probe-idle] disconnect mac={mac} mono={self.clock():.3f} utc={_utc_now_iso()}")
            self._forget_client(mac, client)

        client = None
        handshaken = False
        try:
            connected = False
            for attempt in range(1, 3):
                attempt_client = BleakClient(device, disconnected_callback=on_disconnect, timeout=10.0)
                try:
                    connected = await attempt_client.connect(timeout=10.0)
                    if connected or attempt_client.is_connected:
                        client = attempt_client
                        break
                    try:
                        await attempt_client.disconnect()
                    except Exception:
                        pass
                except Exception as ce:
                    log("WARN", f"Connection attempt {attempt} to {mac} failed: {ce}")
                    try:
                        await attempt_client.disconnect()
                    except Exception:
                        pass
                if attempt < 2:
                    await asyncio.sleep(0.4)

            if client is None or (not connected and not client.is_connected):
                log("WARN", f"Failed to connect to {mac} — press a button on the controller to wake it and retry")
                emit_state("DISCONNECTED", mac)
                return

            now = self.clock()
            session = PodSession(
                mac=mac,
                side=side,
                pod_type=pod_type,
                client=client,
                connected_at=now,
                last_packet_at=now,
                last_button_at=now,
            )
            self.active_clients[mac] = client
            self.sessions[mac] = session

            def on_packet(raw: bytes):
                if self.running and self.active_clients.get(mac) is client:
                    self.enqueue_notification(session, raw)

            if not self.running or not await setup_and_handshake(
                client, mac, lambda: self.running and self.active_clients.get(mac) is client, unlock_reported=self.unlock_reported, on_packet=on_packet
            ):
                return
            if not self.running or self.active_clients.get(mac) is not client or not client.is_connected:
                return

            handshaken = True
            handshake_now = self.clock()
            session.last_button_at = handshake_now
            self.connected_macs.add(mac)
            self.connected_sides[mac] = side
            if side == "LEFT":
                self.left_connected_at = handshake_now
            session.tasks.append(asyncio.create_task(self._drain_notifications(session)))
            if getattr(client, "read_gatt_char", None) is not None:
                session.tasks.append(asyncio.create_task(self._battery_health_loop(session)))
            # Guardrail: only arm Right Click v2 idle reboot after setup_and_handshake succeeds.
            if pod_type == DEVICE_ID_CLICK_V2_RIGHT and self.right_idle_reboot_sec > 0:
                session.tasks.append(asyncio.create_task(self._right_pod_idle_reboot_loop(session)))
            if self.probe_idle:
                prev_reboot = self._probe_last_reboot_at.pop(mac, None)
                latency_note = f" reconnect_latency_s={handshake_now - prev_reboot:.3f}" if prev_reboot is not None else ""
                log(
                    "INFO",
                    f"[probe-idle] connected mac={mac} pod_type={pod_type} idle_reboot_sec={self.right_idle_reboot_sec} "
                    f"mono={handshake_now:.3f} utc={_utc_now_iso()}{latency_note}",
                )
            emit_state("CONNECTED_" + side, mac)
            log("INFO", f"Handshake complete & subscribed to notifications on {mac}")
            self.update_connection_state(mac)

        except Exception as e:
            log("ERROR", f"Error during connection to {mac}: {e}")
            if client is None:
                emit_state("DISCONNECTED", mac)
        finally:
            if client is not None and not handshaken:
                self._forget_client(mac, client)
                if client.is_connected:
                    try:
                        await client.disconnect()
                    except Exception:
                        pass

    async def stop(self):
        self.running = False
        log("INFO", "Stopping BLE worker and disconnecting devices...")
        self.unlock_reported.clear()
        for mac, client in list(self.active_clients.items()):
            self._forget_client(mac, client)
            try:
                await client.disconnect()
            except Exception:
                pass
        emit_state("DISCONNECTED")


async def run_scan_test(duration: int = 15):
    log("INFO", f"Starting Zwift BLE scan-test mode (duration={duration}s)...")
    emit_state("SCANNING")

    found_device = None
    found_adv = None
    found_event = asyncio.Event()

    def detection_callback(device, adv_data):
        nonlocal found_device, found_adv
        if not is_zwift_device(device, adv_data):
            return
        log("INFO", f"Discovered candidate Zwift device: {device.address} (name='{device.name}', local_name='{adv_data.local_name}')")
        found_device = device
        found_adv = adv_data
        found_event.set()

    scanner = BleakScanner(detection_callback=detection_callback)
    try:
        await scanner.start()
        try:
            await asyncio.wait_for(found_event.wait(), timeout=float(duration))
        except asyncio.TimeoutError:
            log("WARN", f"No Zwift device found within {duration} seconds.")
    except BleakError as be:
        friendly = format_bleak_error(be)
        log("ERROR", f"Bluetooth scan error: {friendly}")
        emit_state("ERROR", friendly)
    except Exception as e:
        friendly = format_bleak_error(e)
        log("ERROR", f"Error during scan: {friendly}")
        emit_state("ERROR", friendly)
    finally:
        try:
            await scanner.stop()
        except Exception:
            pass

    await asyncio.sleep(0.15)

    if found_device is None:
        emit_state("DISCONNECTED")
        log("INFO", "Scan test completed (no device found). Exiting 0.")
        sys.exit(0)

    mac = found_device.address.upper()
    emit_state("CONNECTING", mac)
    log("INFO", f"Connecting to {mac}...")

    def on_disconnect(client):
        log("WARN", f"Device disconnected: {mac}")
        emit_state("DISCONNECTED", mac)

    client = BleakClient(found_device, disconnected_callback=on_disconnect, timeout=10.0)
    try:
        await client.connect(timeout=10.0)
    except Exception as ce:
        log("ERROR", f"Failed to connect to {mac}: {ce}")
        emit_state("DISCONNECTED", mac)
        sys.exit(0)

    if not client.is_connected:
        log("ERROR", f"Client not connected to {mac}")
        emit_state("DISCONNECTED", mac)
        sys.exit(0)

    success = await setup_and_handshake(client, mac)
    if not success:
        log("ERROR", f"Handshake failed on {mac}")
        try:
            await client.disconnect()
        except Exception:
            pass
        emit_state("DISCONNECTED", mac)
        sys.exit(0)

    emit_state("CONNECTED_RIGHT_ONLY", mac)
    log("INFO", f"Streaming live packets for {duration} seconds (press buttons now)...")

    end_time = time.monotonic() + float(duration)
    while time.monotonic() < end_time and client.is_connected:
        await asyncio.sleep(0.1)

    log("INFO", "Scan test complete. Disconnecting cleanly...")
    try:
        await client.disconnect()
    except Exception:
        pass
    emit_state("DISCONNECTED", mac)
    sys.exit(0)


def main():
    args = parse_worker_args()
    right_only_bool = args.right_only.strip().lower() in ("true", "1", "yes")
    legacy_shared_bool = args.legacy_shared.strip().lower() in ("true", "1", "yes")

    worker = ZwiftBleWorker(
        pinned_right=args.pinned_right,
        pinned_left=args.pinned_left,
        pod_mode=args.pod_mode,
        right_only=right_only_bool,
        legacy_shared=legacy_shared_bool,
        left_reconnect_sec=args.left_reconnect_sec,
        right_idle_reboot_sec=args.right_idle_reboot_sec,
        probe_idle=args.probe_idle,
    )

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)

    def handle_signal():
        log("INFO", "Received termination signal, shutting down...")
        if args.scan_test:
            for task in asyncio.all_tasks(loop):
                task.cancel()
        else:
            worker.running = False
            if worker.stop_task is None or worker.stop_task.done():
                worker.stop_task = loop.create_task(worker.stop())

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, handle_signal)
        except (NotImplementedError, RuntimeError):
            try:
                signal.signal(sig, lambda _signum, _frame: loop.call_soon_threadsafe(handle_signal))
            except (ValueError, OSError, AttributeError):
                pass

    try:
        if args.scan_test:
            loop.run_until_complete(run_scan_test(duration=args.duration))
        else:
            loop.run_until_complete(worker.run())
    except (KeyboardInterrupt, asyncio.CancelledError):
        if not args.scan_test:
            loop.run_until_complete(worker.stop())
    finally:
        if not args.scan_test and worker.stop_task is not None and not worker.stop_task.done():
            try:
                loop.run_until_complete(worker.stop_task)
            except Exception:
                pass
        loop.close()


if __name__ == "__main__":
    main()
