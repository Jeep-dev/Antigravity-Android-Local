"""Tests for LinkMonitor and live VPS/interface status emission in bridge.py."""
import importlib.util
import os
import tempfile
import threading
import time
import unittest

BRIDGE_PATH = os.path.abspath(os.path.join(os.path.dirname(__file__), '../../main/assets/bridge.py'))


def load_bridge(home, singbox_log):
    old = {k: os.environ.get(k) for k in ('HOME', 'AGY_DATA_DIR', 'AGY_SINGBOX_LOG')}
    os.environ['HOME'] = home
    os.environ['AGY_SINGBOX_LOG'] = singbox_log
    os.environ.pop('AGY_DATA_DIR', None)
    try:
        spec = importlib.util.spec_from_file_location('bridge_link_test', BRIDGE_PATH)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod
    finally:
        for k, v in old.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v


class LinkMonitorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = os.path.join(self.tmp.name, 'home')
        os.makedirs(self.home, exist_ok=True)
        self.sb_log = os.path.join(self.tmp.name, 'sing-box.log')
        self.b = load_bridge(self.home, self.sb_log)
        os.makedirs(self.b.STATE_DIR, exist_ok=True)

    def tearDown(self):
        self.tmp.cleanup()

    def test_latest_iface_parses_tail(self):
        with open(self.sb_log, 'w', encoding='utf-8') as f:
            f.write('+0000 2026-12-22 15:20:15 INFO network: updated default interface rmnet_data1, index 17, vpn disabled\n')
            f.write('+0000 2026-12-22 15:23:19 INFO network: updated default interface wlan0, index 24, vpn disabled\n')
        lm = self.b.LinkMonitor(probe_file=os.path.join(self.tmp.name, 'missing.json'), singbox_log=self.sb_log)
        self.assertEqual(lm.latest_iface(), ('2026-12-22 15:23:19', 'wlan0'))
        self.assertFalse(lm.configured())
        self.assertTrue(lm.has_singbox_log())
        self.assertEqual(self.b._iface_label('wlan0'), 'Wi-Fi')
        self.assertEqual(self.b._iface_label('rmnet_data1'), '5G')

    def test_watch_link_reports_iface_flap(self):
        with open(self.sb_log, 'w', encoding='utf-8') as f:
            f.write('+0000 2026-12-22 15:20:15 INFO network: updated default interface wlan0, index 24, vpn disabled\n')
        chat = self.b.Chat('k1', 's1')
        chat.running = True
        chat.turn = 1
        chat.link_seq = 1
        chat.link_waiting = True
        emitted = []
        chat.cc = lambda msg: emitted.append(msg)
        iface0 = self.b.link_monitor.latest_iface()

        # Simulate a flap during the initial wait window.
        def flap():
            time.sleep(0.1)
            with open(self.sb_log, 'a', encoding='utf-8') as f:
                f.write('+0000 2026-12-22 15:20:16 INFO network: updated default interface rmnet_data1, index 17, vpn disabled\n')
            time.sleep(0.7)
            chat.link_waiting = False

        t = threading.Thread(target=flap, daemon=True)
        t.start()
        chat._watch_link(1, 1, 0, iface0)
        t.join(2)
        self.assertTrue(any(m.get('status') == 'net' and '切网' in m.get('text', '') and m.get('warn') for m in emitted), emitted)

    def test_watch_link_reports_arrived_at_vps_and_unreachable(self):
        with open(self.sb_log, 'w', encoding='utf-8') as f:
            f.write('+0000 2026-12-22 15:20:15 INFO network: updated default interface wlan0, index 24, vpn disabled\n')
        chat = self.b.Chat('k2', 's2')
        chat.running = True
        chat.turn = 1
        chat.link_seq = 1
        chat.link_waiting = True
        emitted = []
        t_start = time.monotonic()
        chat.cc = lambda msg: emitted.append((time.monotonic() - t_start, msg))

        seq = [
            (True, 140, {'ok': True, 'eth_rx': 100000}, ''),
            (True, 150, {'ok': True, 'eth_rx': 600000}, ''),
            (False, 3000, None, '超时'),
        ]
        self.b.link_monitor.configured = lambda: True
        self.b.link_monitor.probe_vps = lambda: seq.pop(0) if seq else (False, 3000, None, '超时')
        self.b.net_proxy.watched_tx = 500000

        def stopper():
            time.sleep(2.3)
            chat.link_waiting = False

        t = threading.Thread(target=stopper, daemon=True)
        t.start()
        chat._watch_link(1, 1, 100000, ('2026-12-22 15:20:15', 'wlan0'))
        t.join(2)
        arrived = [(dt, m.get('text', '')) for dt, m in emitted if m.get('status') == 'net' and '已到 VPS' in m.get('text', '')]
        self.assertTrue(arrived and arrived[0][0] < 1.5 and '150ms' in arrived[0][1], emitted)
        self.assertTrue(any('VPS 超时' in m.get('text', '') for _, m in emitted if m.get('status') == 'net'), emitted)

    def test_net_proxy_watched_stats_initial(self):
        tx, rx_at = self.b.net_proxy.watched_stats()
        self.assertEqual(tx, 0)
        self.assertEqual(rx_at, 0.0)

    def test_config_loads_real_probe_file(self):
        import json
        probe_path = os.path.join(self.tmp.name, 'vps_probe.json')
        with open(probe_path, 'w', encoding='utf-8') as f:
            json.dump({'host': '127.0.0.1', 'port': 8443, 'path': '/abc/status', 'token': 'tok123'}, f)
        lm = self.b.LinkMonitor(probe_file=probe_path, singbox_log=self.sb_log)
        self.assertTrue(lm.configured())
        self.assertEqual(lm._config(), ('127.0.0.1', 8443, '/abc/status', 'tok123'))

    def test_latest_iface_finds_entry_older_than_64kb(self):
        with open(self.sb_log, 'w', encoding='utf-8') as f:
            f.write('+0000 2026-12-22 15:26:05 INFO network: updated default interface wlan0, index 24, vpn disabled\n')
            f.write(('+0000 2026-12-22 15:30:00 INFO dns: noise line\n') * 3000)
        lm = self.b.LinkMonitor(probe_file=os.path.join(self.tmp.name, 'missing.json'), singbox_log=self.sb_log)
        self.assertEqual(lm.latest_iface(), ('2026-12-22 15:26:05', 'wlan0'))
        with open(self.sb_log, 'a', encoding='utf-8') as f:
            f.write('+0000 2026-12-22 15:31:00 INFO network: updated default interface rmnet_data1, index 17, vpn disabled\n')
        self.assertEqual(lm.latest_iface(), ('2026-12-22 15:31:00', 'rmnet_data1'))


if __name__ == '__main__':
    unittest.main()
