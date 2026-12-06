import asyncio
import importlib.util
import pathlib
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


class SideTest(unittest.TestCase):
    def test_identification_and_pins(self):
        adv = lambda n: types.SimpleNamespace(manufacturer_data={worker.ZWIFT_MANUFACTURER_ID: bytes([n])})
        w = worker.ZwiftBleWorker(pod_mode='right_only')
        self.assertEqual('RIGHT', w.side_for('AA', adv(7)))
        self.assertEqual('RIGHT', w.side_for('AA', adv(0x0A)))
        self.assertIsNone(w.side_for('AA', adv(0x0B)))
        self.assertIsNone(w.side_for('AA', adv(8)))
        self.assertIsNone(w.side_for('AA', adv(9)))
        self.assertIsNone(w.side_for('AA', adv(42)))

        single = worker.ZwiftBleWorker(pod_mode='single')
        self.assertEqual('RIGHT', single.side_for('AA', adv(9)))
        self.assertEqual('RIGHT', single.side_for('AA', adv(42)))
        self.assertIsNone(worker.ZwiftBleWorker(pod_mode='single', pinned_right='BB').side_for('AA', adv(9)))
        self.assertEqual('RIGHT', worker.ZwiftBleWorker(pod_mode='right_only', pinned_right='AA').side_for('AA', adv(9)))
        self.assertIsNone(worker.ZwiftBleWorker(pod_mode='both', pinned_right='AA', pinned_left='AA').side_for('AA', adv(7)))

    def test_four_arrow_ride_controller_0x0b_and_single_isolation(self):
        adv = lambda n: types.SimpleNamespace(manufacturer_data={worker.ZWIFT_MANUFACTURER_ID: bytes([n])})
        both = worker.ZwiftBleWorker(pod_mode='both')
        self.assertEqual('LEFT', both.side_for('02:00:00:00:00:01', adv(0x0B)))
        self.assertEqual('RIGHT', both.side_for('02:00:00:00:00:02', adv(0x0A)))
        self.assertTrue(worker.is_left_pod(adv(0x0B)))

        single_pinned = worker.ZwiftBleWorker(pod_mode='single', pinned_left='02:00:00:00:00:01')
        self.assertEqual('LEFT', single_pinned.side_for('02:00:00:00:00:01', adv(0x0B)))
        self.assertIsNone(single_pinned.side_for('11:22:33:44:55:66', adv(7)))

    def test_play_controllers_excluded_by_policy_and_click_v2_right_included(self):
        adv = lambda n: types.SimpleNamespace(manufacturer_data={worker.ZWIFT_MANUFACTURER_ID: bytes([n])})
        w = worker.ZwiftBleWorker(pod_mode='both')
        self.assertIsNone(w.side_for('AA', adv(worker.DEVICE_ID_PLAY_RIGHT)))
        self.assertIsNone(w.side_for('AA', adv(worker.DEVICE_ID_PLAY_LEFT)))
        self.assertFalse(worker.is_left_pod(adv(worker.DEVICE_ID_PLAY_LEFT)))
        self.assertFalse(worker.is_left_pod(adv(worker.DEVICE_ID_PLAY_RIGHT)))
        self.assertEqual('RIGHT', w.side_for('AA', adv(worker.DEVICE_ID_CLICK_V2_RIGHT)))
        # Pinned Play controller is still allowed explicitly
        pinned = worker.ZwiftBleWorker(pod_mode='both', pinned_right='AA:BB:CC:DD:EE:FF', platform='linux')
        self.assertEqual('RIGHT', pinned.side_for('AA:BB:CC:DD:EE:FF', adv(worker.DEVICE_ID_PLAY_RIGHT)))

    def test_address_usable_matrix_across_platforms(self):
        mac = 'AA:BB:CC:DD:EE:FF'
        uuid = '12345678-1234-5678-1234-567812345678'
        self.assertFalse(worker.address_usable(mac, 'darwin'))
        self.assertTrue(worker.address_usable(uuid, 'darwin'))
        self.assertTrue(worker.address_usable(mac, 'win32'))
        self.assertFalse(worker.address_usable(uuid, 'win32'))
        self.assertTrue(worker.address_usable(mac, 'linux'))
        self.assertFalse(worker.address_usable(uuid, 'linux'))
        self.assertFalse(worker.address_usable('', 'linux'))

        # Incompatible saved address is cleared on init
        w_mac = worker.ZwiftBleWorker(pinned_right=mac, platform='darwin')
        self.assertEqual('', w_mac.pinned_right)
        w_lin = worker.ZwiftBleWorker(pinned_left=uuid, platform='linux')
        self.assertEqual('', w_lin.pinned_left)

    def test_left_reconnect_window_and_error_formatting(self):
        w = worker.ZwiftBleWorker(pod_mode='both', left_reconnect_sec=12)
        self.assertEqual(12, w.left_reconnect_sec)
        self.assertTrue(w.running)
        self.assertEqual(0, worker.ZwiftBleWorker(left_reconnect_sec=-5).left_reconnect_sec)
        self.assertIn('turned off', worker.format_bleak_error(Exception('org.bluez.Error.NotReady: Resource Not Ready')))


class FakeClient:
    def __init__(self, device, disconnected_callback, timeout):
        self.on_disconnect = disconnected_callback
        self.is_connected = False

    async def connect(self, timeout):
        self.is_connected = True
        return True

    async def disconnect(self):
        self.is_connected = False
        self.on_disconnect(self)


class ConnectionLifecycleTest(unittest.IsolatedAsyncioTestCase):
    async def test_replaced_subscription_cannot_emit_button_packets(self):
        mac = '02:00:00:00:00:01'
        bridge = worker.ZwiftBleWorker(pod_mode='both')
        measure = types.SimpleNamespace(uuid=worker.MEASUREMENT_CHAR_UUID, properties=['notify'])
        control = types.SimpleNamespace(uuid=worker.CONTROL_POINT_CHAR_UUID, properties=['write'])

        class SubscribedClient(FakeClient):
            services = [types.SimpleNamespace(uuid=worker.ZWIFT_FC82_SERVICE_UUID,
                                              characteristics=[measure, control])]

            async def start_notify(self, characteristic, callback):
                self.notify = callback

            async def write_gatt_char(self, characteristic, data, response):
                pass

        with patch.object(worker, 'BleakClient', SubscribedClient), patch.object(worker, 'emit_packet') as emit:
            await bridge.connect_device(object(), mac, 'LEFT')
            old = bridge.active_clients[mac]
            await old.disconnect()
            await bridge.connect_device(object(), mac, 'LEFT')
            current = bridge.active_clients[mac]
            old.notify(measure, bytes([1]))
            current.notify(measure, bytes([2]))
            await asyncio.sleep(0.02)
            await bridge.stop()
            current.notify(measure, bytes([3]))
            emit.assert_called_once_with(mac, '02')

    async def test_late_disconnect_cannot_remove_replacement_client(self):
        bridge = worker.ZwiftBleWorker(pod_mode='both')
        mac = '02:00:00:00:00:01'
        with patch.object(worker, 'BleakClient', FakeClient), \
                patch.object(worker, 'setup_and_handshake', return_value=True), \
                patch.object(worker, 'emit_state') as state:
            await bridge.connect_device(object(), mac, 'LEFT')
            original = bridge.active_clients[mac]
            await original.disconnect()
            await bridge.connect_device(object(), mac, 'LEFT')
            replacement = bridge.active_clients[mac]

            state.reset_mock()
            original.on_disconnect(original)

            self.assertIs(replacement, bridge.active_clients.get(mac))
            self.assertEqual({mac}, bridge.connected_macs)
            self.assertEqual({mac: 'LEFT'}, bridge.connected_sides)
            state.assert_not_called()

    async def test_disconnect_during_handshake_cannot_publish_a_connection(self):
        bridge = worker.ZwiftBleWorker(pod_mode='both')
        mac = '02:00:00:00:00:01'

        async def handshake(client, _mac, _is_current, on_packet=None, unlock_reported=None):
            await client.disconnect()
            return True

        with patch.object(worker, 'BleakClient', FakeClient), \
                patch.object(worker, 'setup_and_handshake', handshake), \
                patch.object(worker, 'emit_state') as state:
            await bridge.connect_device(object(), mac, 'LEFT')

        self.assertEqual({}, bridge.active_clients)
        self.assertEqual(set(), bridge.connected_macs)
        self.assertEqual({}, bridge.connected_sides)
        self.assertIsNone(bridge.left_connected_at)
        self.assertEqual(['CONNECTING', 'DISCONNECTED'], [call.args[0] for call in state.call_args_list])

    async def test_four_arrow_refresh_skipped_without_unlock_and_deferred_while_held(self):
        now = [100.0]
        bridge = worker.ZwiftBleWorker(pod_mode='both', left_reconnect_sec=55, clock=lambda: now[0])
        mac = '02:00:00:00:00:01'
        with patch.object(worker, 'BleakClient', FakeClient), \
                patch.object(worker, 'setup_and_handshake', return_value=True), \
                patch.object(worker, 'emit_packet'):
            await bridge.connect_device(object(), mac, 'LEFT', pod_type=worker.DEVICE_ID_RIDE_LEFT)
            session = bridge.sessions[mac]

            # Past 45s without unlock request -> must NOT refresh
            now[0] = 150.0
            self.assertFalse(bridge.should_refresh_four_arrow(session))
            await bridge.check_four_arrow_watchdogs()
            self.assertIn(mac, bridge.active_clients)

            # Unlock request arrives while button is held -> deferred!
            bridge.enqueue_notification(session, bytes.fromhex('FF03000A2102'))
            # 0x23 0x08 0xFE 0x01 -> bit 0 pressed (active-low)
            bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFE, 0x01)))
            self.assertTrue(session.unlock_request_seen)
            self.assertTrue(session.buttons_held)
            self.assertFalse(bridge.should_refresh_four_arrow(session))
            self.assertTrue(session.refresh_pending)
            await bridge.check_four_arrow_watchdogs()
            self.assertIn(mac, bridge.active_clients)

            # Button released -> fires deferred refresh immediately via drain loop!
            bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)))
            await asyncio.sleep(0.05)
            self.assertNotIn(mac, bridge.active_clients)

    async def test_notification_queue_overflow_emits_reset_event(self):
        bridge = worker.ZwiftBleWorker(pod_mode='both')
        mac = '02:00:00:00:00:02'
        session = worker.PodSession(
            mac=mac,
            side='RIGHT',
            pod_type=worker.DEVICE_ID_CLICK_V2_RIGHT,
            client=object(),
            connected_at=0.0,
            last_packet_at=0.0,
            last_button_at=0.0,
        )
        with patch.object(worker, 'emit_reset') as reset_mock:
            for _ in range(worker.NOTIFICATION_QUEUE_MAXSIZE):
                self.assertTrue(bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFE, 0x01))))
            self.assertTrue(session.buttons_held)
            self.assertFalse(bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFE, 0x01))))
            reset_mock.assert_called_once_with(mac, 'queue_overflow')
            self.assertFalse(session.buttons_held)
            self.assertTrue(session.queue.empty())

    async def test_battery_health_probe_emits_battery_and_drops_dead_link(self):
        bridge = worker.ZwiftBleWorker(pod_mode='right_only')
        mac = '02:00:00:00:00:03'
        reads = [bytes([87]), RuntimeError('link dead')]

        class BatteryClient(FakeClient):
            async def read_gatt_char(self, uuid):
                nxt = reads.pop(0)
                if isinstance(nxt, Exception):
                    raise nxt
                return nxt

        client = BatteryClient(object(), lambda _c: None, 10.0)
        client.is_connected = True
        session = worker.PodSession(
            mac=mac,
            side='RIGHT',
            pod_type=worker.DEVICE_ID_CLICK_V2_RIGHT,
            client=client,
            connected_at=0.0,
            last_packet_at=0.0,
            last_button_at=0.0,
        )
        bridge.active_clients[mac] = client
        bridge.sessions[mac] = session
        bridge.connected_macs.add(mac)
        bridge.connected_sides[mac] = 'RIGHT'

        with patch.object(worker, 'emit_battery') as batt_mock, patch.object(worker, 'emit_state'):
            await bridge._battery_health_loop(session, interval=0.01)
            batt_mock.assert_called_once_with(mac, 87, 'gatt')
            self.assertNotIn(mac, bridge.active_clients)

    async def test_right_click_v2_triggers_0x18_after_55s_idle(self):
        now = [100.0]
        bridge = worker.ZwiftBleWorker(pod_mode='right_only', clock=lambda: now[0])
        mac = '02:00:00:00:00:10'
        writes = []

        class WriteClient(FakeClient):
            async def write_gatt_char(self, uuid, data, response=True):
                writes.append((uuid, data, response))

        client = WriteClient(object(), lambda _c: None, 10.0)
        client.is_connected = True
        session = worker.PodSession(
            mac=mac,
            side='RIGHT',
            pod_type=worker.DEVICE_ID_CLICK_V2_RIGHT,
            client=client,
            connected_at=100.0,
            last_packet_at=100.0,
            last_button_at=100.0,
        )
        bridge.active_clients[mac] = client
        bridge.sessions[mac] = session
        bridge.connected_macs.add(mac)
        bridge.connected_sides[mac] = 'RIGHT'

        # Not due at 54.9s
        now[0] = 154.9
        self.assertFalse(bridge.idle_recovery_due(session))

        # Due at 55.0s -> writes 0x18 with response=False and refreshes session
        now[0] = 155.0
        self.assertTrue(bridge.idle_recovery_due(session))
        with patch.object(worker, 'RIGHT_POD_IDLE_REBOOT_SETTLE_SEC', 0.01), patch.object(worker, 'emit_state') as state:
            await bridge._right_pod_idle_reboot_loop(session, interval=0.01)

        state.assert_called_once_with("REFRESHING_RIGHT", mac)
        self.assertEqual([(worker.CONTROL_POINT_CHAR_UUID, b'\x18', False)], writes)
        self.assertTrue(session.refreshing)
        self.assertNotIn(mac, bridge.active_clients)

    async def test_button_notification_resets_last_button_at_and_hold_suppresses_0x18(self):
        now = [100.0]
        bridge = worker.ZwiftBleWorker(pod_mode='right_only', right_idle_reboot_sec=45, clock=lambda: now[0])
        mac = '02:00:00:00:00:11'
        session = worker.PodSession(
            mac=mac,
            side='RIGHT',
            pod_type=worker.DEVICE_ID_CLICK_V2_RIGHT,
            client=object(),
            connected_at=100.0,
            last_packet_at=100.0,
            last_button_at=100.0,
        )

        # Button press at t=140 resets last_button_at
        now[0] = 140.0
        bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFE, 0x01)))
        self.assertEqual(140.0, session.last_button_at)
        self.assertTrue(session.buttons_held)

        # Even at t=200 (60s later), held button suppresses 0x18
        now[0] = 200.0
        self.assertFalse(bridge.idle_recovery_due(session))

        # Release button at t=200 -> last_button_at updated to 200, not due yet
        bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)))
        self.assertFalse(session.buttons_held)
        self.assertEqual(200.0, session.last_button_at)
        self.assertFalse(bridge.idle_recovery_due(session))

        # Advance 45s -> due unless active_hold_action is set
        now[0] = 245.0
        session.active_hold_action = True
        self.assertFalse(bridge.idle_recovery_due(session))
        session.active_hold_action = False
        self.assertTrue(bridge.idle_recovery_due(session))

    async def test_input_arriving_during_gatt_lock_contention_aborts_0x18(self):
        now = [145.0]
        bridge = worker.ZwiftBleWorker(pod_mode='right_only', right_idle_reboot_sec=45, clock=lambda: now[0])
        mac = '02:00:00:00:00:12'
        writes = []

        class WriteClient(FakeClient):
            async def write_gatt_char(self, uuid, data, response=True):
                writes.append((uuid, data, response))

        client = WriteClient(object(), lambda _c: None, 10.0)
        client.is_connected = True
        session = worker.PodSession(
            mac=mac,
            side='RIGHT',
            pod_type=worker.DEVICE_ID_CLICK_V2_RIGHT,
            client=client,
            connected_at=100.0,
            last_packet_at=100.0,
            last_button_at=100.0,
        )
        bridge.active_clients[mac] = client
        bridge.sessions[mac] = session
        bridge.connected_macs.add(mac)
        bridge.connected_sides[mac] = 'RIGHT'

        # Hold gatt_lock before starting the idle-reboot loop so the loop blocks waiting on gatt_lock
        await session.gatt_lock.acquire()
        loop_task = asyncio.create_task(bridge._right_pod_idle_reboot_loop(session, interval=0.01))
        try:
            await asyncio.sleep(0.03)
            # Button notification arrives while gatt_lock is held
            now[0] = 145.5
            bridge.enqueue_notification(session, bytes((0x23, 0x08, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)))
            session.gatt_lock.release()
            await asyncio.sleep(0.03)
            self.assertEqual([], writes)
            self.assertFalse(session.refreshing)
            self.assertIn(mac, bridge.active_clients)
        finally:
            loop_task.cancel()
            try:
                await loop_task
            except asyncio.CancelledError:
                pass

    async def test_click_v1_never_triggers_0x18_and_does_not_spawn_loop(self):
        now = [100.0]
        bridge = worker.ZwiftBleWorker(pod_mode='single', right_idle_reboot_sec=45, clock=lambda: now[0])
        mac = '02:00:00:00:00:13'
        with patch.object(worker, 'BleakClient', FakeClient), \
                patch.object(worker, 'setup_and_handshake', return_value=True), \
                patch.object(worker, 'emit_state'):
            await bridge.connect_device(object(), mac, 'RIGHT', pod_type=worker.DEVICE_ID_CLICK)
            session = bridge.sessions[mac]
            now[0] = 500.0
            self.assertFalse(bridge.idle_recovery_due(session))
            # Only _drain_notifications should be spawned (FakeClient has no read_gatt_char, and Click v1 must not spawn idle reboot)
            self.assertEqual(1, len(session.tasks))
            await bridge.stop()

    def test_probe_idle_cli_defaults_right_idle_reboot_sec_to_55(self):
        default_args = worker.parse_worker_args([])
        self.assertEqual(55, default_args.right_idle_reboot_sec)
        self.assertFalse(default_args.probe_idle)

        probe_args = worker.parse_worker_args(['--probe-idle'])
        self.assertTrue(probe_args.probe_idle)
        self.assertEqual(55, probe_args.right_idle_reboot_sec)

        explicit_args = worker.parse_worker_args(['--probe-idle', '--right-idle-reboot-sec', '30'])
        self.assertTrue(explicit_args.probe_idle)
        self.assertEqual(30, explicit_args.right_idle_reboot_sec)

        explicit_worker = worker.ZwiftBleWorker(probe_idle=True)
        self.assertEqual(55, explicit_worker.right_idle_reboot_sec)


if __name__ == '__main__':
    unittest.main()
