import asyncio
import contextlib
import importlib.util
import io
import pathlib
import re
import subprocess
import sys
import types
import unittest
from unittest.mock import patch

bleak = types.ModuleType('bleak')
bleak.BleakScanner = object
bleak.BleakClient = object
exc = types.ModuleType('bleak.exc')
exc.BleakError = Exception
sys.modules['bleak'] = bleak
sys.modules['bleak.exc'] = exc
path = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/ble/zwift_ble_worker.py'
spec = importlib.util.spec_from_file_location('worker', path)
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)

MAC = '02:00:00:00:00:02'
MEASURE = worker.MEASUREMENT_CHAR_UUID
CONTROL = worker.CONTROL_POINT_CHAR_UUID
RESPONSE = worker.COMMAND_RESPONSE_CHAR_UUID
UNLOCK_REQUEST = bytes([0xFF, 0x03, 0x00, 0x0A, 0x21, 0x02, 0xDB])
Z_PRESSED = bytes([0x23, 0x08, 0xFF, 0xFE, 0xFF, 0xFF, 0x0F])
RIDE_ON_LOG = f"Command response on {MAC}: 'RideOn' [52 69 64 65 4F 6E]"
AB_POD = '02:00:00:00:00:01'
ARROW_POD = '02:00:00:00:00:02'
OTHER_POD = '02:00:00:00:00:03'


def char(uuid, *properties):
    return types.SimpleNamespace(uuid=uuid, properties=list(properties))


def service(*characteristics):
    return types.SimpleNamespace(uuid=worker.ZWIFT_FC82_SERVICE_UUID, characteristics=list(characteristics))


def device(mac, name='Zwift Click'):
    return types.SimpleNamespace(address=mac, name=name)


def adv(pod_id=None, name=None):
    mfg = {worker.ZWIFT_MANUFACTURER_ID: bytes([pod_id])} if pod_id is not None else {}
    return types.SimpleNamespace(manufacturer_data=mfg, local_name=name, service_uuids=[])


class FakeClient:
    """Records the handshake's GATT operations in order and keeps the registered callbacks."""

    def __init__(self, *characteristics, fail_uuid=None):
        self.services = [service(*characteristics)]
        self.fail_uuid = fail_uuid
        self.calls = []
        self.callbacks = {}

    async def start_notify(self, characteristic, callback):
        if characteristic.uuid == self.fail_uuid:
            raise RuntimeError('org.bluez.Error.Failed: In Progress')
        self.calls.append(('notify', characteristic.uuid))
        self.callbacks[characteristic.uuid] = callback

    async def write_gatt_char(self, characteristic, data, response):
        self.calls.append(('write', characteristic.uuid, bytes(data), response))


class HandshakeTest(unittest.IsolatedAsyncioTestCase):
    async def test_command_response_is_subscribed_before_ride_on_and_is_never_a_button_packet(self):
        client = FakeClient(char(MEASURE, 'notify'), char(CONTROL, 'write', 'write-without-response'),
                            char(RESPONSE, 'indicate'))
        with patch.object(worker, 'emit_packet') as emit, patch.object(worker, 'log') as log, \
                patch.object(worker, 'emit_state'):
            self.assertTrue(await worker.setup_and_handshake(client, MAC))
            client.callbacks[RESPONSE](None, b'RideOn')
            client.callbacks[MEASURE](None, Z_PRESSED)

        # Like Android: measurement, then command response, then the handshake write.
        self.assertEqual(
            [('notify', MEASURE), ('notify', RESPONSE), ('write', CONTROL, worker.RIDE_ON_HANDSHAKE, True)],
            client.calls)
        self.assertEqual([(MAC, Z_PRESSED.hex().upper())], [call.args for call in emit.call_args_list])
        self.assertIn(RIDE_ON_LOG, [call.args[1] for call in log.call_args_list])

    async def test_command_response_subscription_failure_does_not_fail_the_handshake(self):
        client = FakeClient(char(MEASURE, 'notify'), char(CONTROL, 'write'),
                            char(RESPONSE, 'indicate'), fail_uuid=RESPONSE)
        with patch.object(worker, 'emit_packet'), patch.object(worker, 'log') as log, \
                patch.object(worker, 'emit_state'):
            self.assertTrue(await worker.setup_and_handshake(client, MAC))

        self.assertEqual(('write', CONTROL, worker.RIDE_ON_HANDSHAKE, True), client.calls[-1])
        warnings = [call.args[1] for call in log.call_args_list if call.args[0] == 'WARN']
        self.assertEqual(1, len(warnings))
        self.assertIn('command response char', warnings[0])

    async def test_command_response_without_notify_or_indicate_is_left_alone(self):
        client = FakeClient(char(MEASURE, 'notify'), char(CONTROL, 'write'), char(RESPONSE, 'read'))
        with patch.object(worker, 'emit_packet'), patch.object(worker, 'log'), patch.object(worker, 'emit_state'):
            self.assertTrue(await worker.setup_and_handshake(client, MAC))
        self.assertEqual([('notify', MEASURE), ('write', CONTROL, worker.RIDE_ON_HANDSHAKE, True)], client.calls)

    async def test_fallback_measurement_never_is_the_command_response(self):
        # No 00000002 here, so the first other notifying characteristic is the button channel.
        other = '00000100-19ca-4651-86e5-fa29dcdd09d1'
        client = FakeClient(char(RESPONSE, 'indicate'), char(CONTROL, 'write'), char(other, 'notify'))
        with patch.object(worker, 'emit_packet') as emit, patch.object(worker, 'log'), \
                patch.object(worker, 'emit_state'):
            self.assertTrue(await worker.setup_and_handshake(client, MAC))
            client.callbacks[RESPONSE](None, b'RideOn')
            client.callbacks[other](None, Z_PRESSED)

        self.assertEqual(
            [('notify', other), ('notify', RESPONSE), ('write', CONTROL, worker.RIDE_ON_HANDSHAKE, True)],
            client.calls)
        self.assertEqual([(MAC, Z_PRESSED.hex().upper())], [call.args for call in emit.call_args_list])

    async def test_zwift_unlock_request_is_reported_once_per_controller_across_sessions(self):
        client = FakeClient(char(MEASURE, 'notify'), char(CONTROL, 'write'))
        reported = set()
        with patch.object(worker, 'emit_packet') as emit, patch.object(worker, 'log') as log, \
                patch.object(worker, 'emit_state'):
            # Two sessions of the same pod, as after a left-pod watchdog reconnect.
            for _ in range(2):
                await worker.setup_and_handshake(client, MAC, None, reported)
                client.callbacks[MEASURE](None, UNLOCK_REQUEST)
                client.callbacks[MEASURE](None, UNLOCK_REQUEST)

        warnings = [call.args[1] for call in log.call_args_list if call.args[0] == 'WARN']
        self.assertEqual(1, len(warnings))
        self.assertIn(f'Zwift unlock request from {MAC}', warnings[0])
        self.assertIn('pair the Click in the Zwift app for about 20 seconds', warnings[0])
        # Still forwarded: the packet reaches the app's log, it is never swallowed.
        self.assertEqual(4, emit.call_count)

    async def test_callbacks_of_a_replaced_client_stay_silent(self):
        client = FakeClient(char(MEASURE, 'notify'), char(CONTROL, 'write'), char(RESPONSE, 'indicate'))
        with patch.object(worker, 'emit_packet') as emit, patch.object(worker, 'log') as log, \
                patch.object(worker, 'emit_state'):
            await worker.setup_and_handshake(client, MAC, lambda: False, set())
            logged = len(log.call_args_list)
            client.callbacks[RESPONSE](None, b'RideOn')
            client.callbacks[MEASURE](None, UNLOCK_REQUEST)

        emit.assert_not_called()
        self.assertEqual(logged, len(log.call_args_list))


def scan_once(bridge, devices, clock=()):
    """Feeds (device, adv) pairs to the worker's scan loop and returns the (mac, side) pairs it tried
    to connect to. Time and sleeps are faked, so nothing waits; the loop ends when the second scan
    window starts, or at the latest after MAX_SLEEPS iterations."""
    ticks = iter(clock)
    max_sleeps = 40

    class FakeTime:
        @staticmethod
        def monotonic():
            return next(ticks, 10_000.0)

    class FastAsyncio:
        Event = asyncio.Event
        TimeoutError = asyncio.TimeoutError

        @staticmethod
        async def sleep(*_args):
            nonlocal max_sleeps
            max_sleeps -= 1
            if max_sleeps <= 0:
                bridge.running = False

        @staticmethod
        async def wait_for(awaitable, **_kwargs):
            awaitable.close()  # never awaited: the scan window "times out" at once
            raise asyncio.TimeoutError()

    class Scanner:
        def __init__(self, detection_callback):
            self.callback = detection_callback

        async def start(self):
            for dev, data in devices:
                self.callback(dev, data)

        async def stop(self):
            pass

    windows = []
    attempts = []

    def state(name, mac=''):
        windows.append(name)
        if windows.count('SCANNING') >= 3:
            bridge.running = False

    async def connect_device(self, dev, mac, side, pod_type=None):
        attempts.append((mac, side))

    with patch.object(worker, 'BleakScanner', Scanner), patch.object(worker, 'asyncio', FastAsyncio), \
            patch.object(worker, 'time', FakeTime), patch.object(worker, 'emit_state', state), \
            patch.object(worker, 'emit_packet'), \
            patch.object(worker.ZwiftBleWorker, 'connect_device', connect_device):
        asyncio.run(bridge.run())
    return attempts


class DetectionTest(unittest.TestCase):
    def test_a_b_only_mode_connects_to_the_ab_pod(self):
        bridge = worker.ZwiftBleWorker(pod_mode='right_only')
        with contextlib.redirect_stdout(io.StringIO()) as out:
            attempts = scan_once(bridge, [(device(AB_POD), adv(0x0A))])
        self.assertEqual([(AB_POD, 'RIGHT')], attempts)
        self.assertIn(f"Discovered Zwift controller {AB_POD}: pod=ClickV2Right(0x0A)", out.getvalue())

    def test_a_b_only_mode_names_the_arrow_pod_it_ignores(self):
        bridge = worker.ZwiftBleWorker(pod_mode='right_only')
        with contextlib.redirect_stdout(io.StringIO()) as out:
            attempts = scan_once(bridge, [(device(ARROW_POD), adv(0x0B))])
        self.assertEqual([], attempts)
        self.assertIn(f"Ignored controller {ARROW_POD} (Click4Way(0x0B)) because ClickControl is set to "
                      "connect only to the A/B controller", out.getvalue())

    def test_an_advertised_name_cannot_inject_stdout_records(self):
        bridge = worker.ZwiftBleWorker(pod_mode='right_only')
        crafted = 'Zwift\nSTATE ERROR adapter off\nPACKET 02:00:00:00:00:01 2308FFFFFF0F'
        with contextlib.redirect_stdout(io.StringIO()) as out:
            attempts = scan_once(bridge, [(device(AB_POD, crafted), adv(0x0A, crafted))])
        lines = out.getvalue().splitlines()
        self.assertEqual([(AB_POD, 'RIGHT')], attempts)
        self.assertTrue(all(line.startswith(('LOG ', 'STATE ', 'PACKET ')) for line in lines), lines)
        self.assertFalse(any(line.startswith(('STATE ERROR', 'PACKET ')) for line in lines), lines)
        # Control characters become '?', and the name is cut to 48 characters.
        expected = ''.join(c if 32 <= ord(c) < 127 else '?' for c in crafted)[:48]
        self.assertEqual(48, len(expected))
        self.assertIn(f"name='{expected}'", out.getvalue())

    def test_both_mode_keeps_an_identified_pod_free_when_its_side_is_pinned_to_another_address(self):
        bridge = worker.ZwiftBleWorker(pod_mode='both', pinned_right='BB:00:00:00:00:01')
        with contextlib.redirect_stdout(io.StringIO()) as out:
            attempts = scan_once(bridge, [(device(OTHER_POD), adv(0x0A))], clock=[0.0, 5.0, 0.0, 5.0])
        self.assertEqual([], attempts)
        self.assertIn(f"Ignored controller {OTHER_POD} (ClickV2Right(0x0A)) because the right side is pinned "
                      "to another address", out.getvalue())

    def test_both_mode_still_assigns_a_pod_of_unknown_type_to_the_free_side(self):
        bridge = worker.ZwiftBleWorker(pod_mode='both', pinned_left=ARROW_POD)
        unknown = (device(OTHER_POD, 'Zwift Mystery'), adv())
        with contextlib.redirect_stdout(io.StringIO()):
            attempts = scan_once(bridge, [unknown])
        self.assertEqual([(OTHER_POD, 'RIGHT')], attempts)

    def test_fallback_side_for_follows_pins_and_connected_sides(self):
        both = worker.ZwiftBleWorker(pod_mode='both')
        self.assertEqual('RIGHT', both.fallback_side_for('aa', adv()))
        self.assertEqual('RIGHT', both.fallback_side_for('aa', adv(0x2A)))  # a type this worker does not know
        self.assertIsNone(both.fallback_side_for('aa', adv(0x0A)))
        self.assertIsNone(both.fallback_side_for('aa', adv(0x0B)))
        self.assertIsNone(both.fallback_side_for('aa', adv(0x07)))
        self.assertIsNone(worker.ZwiftBleWorker(pod_mode='single').fallback_side_for('aa', adv()))
        self.assertIsNone(worker.ZwiftBleWorker(pod_mode='right_only').fallback_side_for('aa', adv()))

        right_taken = worker.ZwiftBleWorker(pod_mode='both')
        right_taken.connected_sides['bb'] = 'RIGHT'
        self.assertEqual('LEFT', right_taken.fallback_side_for('aa', adv()))

        both_taken = worker.ZwiftBleWorker(pod_mode='both')
        both_taken.connected_sides = {'bb': 'RIGHT', 'cc': 'LEFT'}
        self.assertIsNone(both_taken.fallback_side_for('aa', adv()))

        pinned = worker.ZwiftBleWorker(pod_mode='both', pinned_right='CC', pinned_left='DD')
        self.assertIsNone(pinned.fallback_side_for('aa', adv()))


class WorkerContractTest(unittest.TestCase):
    def test_protocol_version_matches_the_kotlin_worker_gate(self):
        out = subprocess.run([sys.executable, worker.__file__, '--protocol-version'],
                             capture_output=True, text=True, timeout=30)
        self.assertEqual(0, out.returncode, out.stderr)
        self.assertEqual('CLICKCONTROL_BLE_PROTOCOL_6', out.stdout.strip())

        kotlin = pathlib.Path(__file__).resolve().parents[2] / \
            'main/kotlin/com/ankiride/bridge/ble/DesktopZwiftBleController.kt'
        gates = set(re.findall(r'"(CLICKCONTROL_BLE_PROTOCOL_\d+)"', kotlin.read_text(encoding='utf-8')))
        self.assertEqual({out.stdout.strip()}, gates, 'the Kotlin gate and the worker disagree')

    def test_stdout_records_are_single_lines(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            worker.log('WARN', "Failed for 'Zwift\nSTATE ERROR fake'\r\x00")
            worker.emit_state('ERROR', 'adapter off\nSTATE CONNECTED_RIGHT_ONLY AA:BB:CC:DD:EE:FF')
        self.assertEqual(
            ["LOG WARN Failed for 'Zwift?STATE ERROR fake'??",
             'STATE ERROR adapter off?STATE CONNECTED_RIGHT_ONLY AA:BB:CC:DD:EE:FF'],
            out.getvalue().splitlines())

    def test_pod_labels(self):
        self.assertEqual('ClickV2Right(0x0A)', worker.pod_label(adv(0x0A)))
        self.assertEqual('Click4Way(0x0B)', worker.pod_label(adv(0x0B)))
        self.assertEqual('Pod(0x2A)', worker.pod_label(adv(0x2A)))
        self.assertEqual('type unknown', worker.pod_label(adv()))
        self.assertEqual('type unknown', worker.pod_label(types.SimpleNamespace(manufacturer_data=None)))
        self.assertEqual('type unknown', worker.pod_label(types.SimpleNamespace()))

    def test_unlock_request_prefix(self):
        self.assertTrue(worker.is_zwift_unlock_request(UNLOCK_REQUEST))
        self.assertFalse(worker.is_zwift_unlock_request(bytes([0xFF, 0x03, 0x00, 0x0A, 0x21])))
        self.assertFalse(worker.is_zwift_unlock_request(bytes([0xFF, 0x05, 0x00, 0xFA, 0x05, 0x18])))
        self.assertFalse(worker.is_zwift_unlock_request(Z_PRESSED))


if __name__ == '__main__':
    unittest.main()
