"""Offline regression tests. Run python pc/test_switcher.py without adb, audio or Bluetooth."""
import ctypes
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import MagicMock, Mock, call, patch

OFFLINE = os.getenv("LX04_CLI_OFFLINE_TEST") == "1"
if OFFLINE:
    from tests.offline_reference import reference
    lx = reference()
else:
    import lx04_bt as lx

BUILD = Path(__file__).resolve().parent / "build"
BUILD.mkdir(exist_ok=True)


class IsolatedControl(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir=BUILD)
        self.addCleanup(temp.cleanup)
        names = patch.multiple(lx, APP_DIR=temp.name, LOG_FILE=os.path.join(temp.name, "lx04-mic.log"),
                               PEER_FILE=os.path.join(temp.name, "control-peer.txt"),
                               LAST_ERROR=os.path.join(temp.name, "last-error.txt"),
                               DAEMON_MUTEX=r"Local\LX04PyTest%d" % os.getpid(),
                               OWNER_MUTEX=r"Global\LX04PyTest%d" % os.getpid())
        names.start()
        self.addCleanup(names.stop)
        self.addCleanup(lx.release_daemon_lock)


class SwitchTests(IsolatedControl):
    def setUp(self):
        super().setUp()
        quiet = patch.object(lx, "_log")
        quiet.start()
        self.addCleanup(quiet.stop)
        target = patch.object(lx, "_audio_target", return_value="fixture")
        target.start()
        self.addCleanup(target.stop)
        self.adb = Mock()
        self.adb.send.return_value = True
        self.sw = lx.Switcher(self.adb, debounce=1, retry=3, no_audio=True)

    def test_continuous_samples_and_shutdown(self):
        for busy, now in [(True, 0), (None, .9), (True, 1), (False, 1.1), (True, 2), (True, 2.9)]:
            self.sw.update(busy, now)
        self.adb.send.assert_not_called()
        for busy, now in [(True, 3), (False, 4), (None, 5), (False, 6), (True, 6.9), (False, 7)]:
            self.sw.update(busy, now)
        self.assertTrue(self.sw.active)
        self.sw.update(False, 8)
        self.sw.shutdown()
        self.sw.update(True, 10)
        self.sw.update(True, 12)
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False)])

    def test_failed_on_and_off_backoff(self):
        self.adb.send.side_effect = [False, True, False, True]
        for now in (0, 1, 3, 4.1):
            self.sw.update(True, now)
        self.assertTrue(self.sw.active)
        for now in (5, 6, 7):
            self.sw.update(False, now)
        self.assertTrue(self.sw.device_on)
        self.assertFalse(self.sw.active)
        self.sw.update(False, 9.1)
        self.assertFalse(self.sw.device_on)
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(True), call(False), call(False)])

    def test_monitor_unavailable(self):
        self.sw.update(True, 0)
        self.sw.update(True, 1)
        self.sw.update(None, 2)
        self.assertTrue(self.sw.active)
        self.sw.update(None, 2 + lx.STALL_SECONDS)
        self.assertFalse(self.sw.active)
        self.adb.send.assert_called_with(False)

    @patch.object(lx, "StreamSession")
    def test_link_failure_even_during_unknown_then_reconnect(self, factory):
        self.sw.no_audio = False
        self.sw.update(True, 0)
        self.sw.update(True, 1)
        factory.return_value.is_alive.return_value = False
        self.sw.update(None, 2)
        self.assertFalse(self.sw.active)
        self.sw.update(True, 3)
        self.sw.update(True, 4)
        self.assertEqual(factory.call_count, 1)
        self.sw.update(True, 5.1)
        self.assertEqual(factory.call_count, 2)
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False), call(True)])

    @patch.object(lx, "StreamSession")
    def test_timed_out_join_prevents_overlapping_streams(self, factory):
        self.sw.no_audio = False
        session = factory.return_value
        session.is_alive.return_value = True
        for busy, now in [(True, 0), (True, 1), (False, 2), (False, 3), (True, 4), (True, 6)]:
            self.sw.update(busy, now)
        session.stop.assert_called_once()
        self.assertEqual(factory.call_count, 1)
        session.is_alive.return_value = False
        self.sw.update(True, 7)
        self.assertEqual(factory.call_count, 2)

    @patch.object(lx, "StreamSession")
    def test_shutdown_during_on(self, factory):
        entered, release = threading.Event(), threading.Event()

        def send(on):
            if on:
                entered.set()
                return release.wait(3)
            return True

        self.adb.send.side_effect = send
        self.sw.no_audio = False
        self.sw.update(True, 0)
        start = threading.Thread(target=self.sw.update, args=(True, 1))
        start.start()
        self.assertTrue(entered.wait(2))
        stop = threading.Thread(target=self.sw.shutdown)
        stop.start()
        self.assertTrue(self.sw._stopped.wait(2))
        release.set()
        for worker in (start, stop):
            worker.join(3)
            self.assertFalse(worker.is_alive())
        factory.assert_not_called()
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False)])

    def test_socket_wakeup_and_early_stop(self):
        session = lx.StreamSession()
        link = session._link = Mock()
        link.shutdown.side_effect = OSError()
        session.stop()
        session.stop()
        self.assertEqual(link.mock_calls, [call.shutdown(lx.socket.SHUT_RDWR), call.close()])
        with patch.object(lx, "speaker") as speaker:
            session.run()
            speaker.assert_not_called()

    def test_interrupted_on_gets_off(self):
        self.adb.send.side_effect = [KeyboardInterrupt, True]
        self.sw.update(True, 0)
        with self.assertRaises(KeyboardInterrupt):
            self.sw.update(True, 1)
        self.sw.shutdown()
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False)])

    @patch.object(lx, "StreamSession")
    def test_failed_thread_start_rolls_back(self, factory):
        self.sw.no_audio = False
        factory.return_value.start.side_effect = RuntimeError("start")
        self.sw.update(True, 0)
        self.sw.update(True, 1)
        self.assertFalse(self.sw.active)
        self.assertIsNone(self.sw.session)
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False)])

    def test_adb_results_and_reconnect(self):
        adb = lx.AdbControl("fake", "pc:5555")
        good = subprocess.CompletedProcess([], 0, "Broadcast completed: result=0\n", "")
        denied = subprocess.CompletedProcess([], 0, good.stdout, "Permission Denial")
        bad = subprocess.CompletedProcess([], 0, "Broadcast completed: result=-1", "")
        connected = subprocess.CompletedProcess([], 0, "already connected to pc:5555", "")
        with patch.object(adb, "_run", side_effect=[denied, connected, bad]) as run:
            self.assertFalse(adb.send(True))
            self.assertEqual(run.call_args_list[0].args[0], [
                "-s", "pc:5555", "shell", "am", "broadcast", "-n", "com.lx04.mic/.ControlReceiver",
                "-a", "com.lx04.mic.action.MIC_ON"])
        with patch.object(adb, "_run", side_effect=[subprocess.TimeoutExpired("adb", 8), connected, good]):
            self.assertTrue(adb.send(False))
        with patch.object(adb, "_run", side_effect=FileNotFoundError()) as run:
            self.assertFalse(adb.send(True))
            run.assert_called_once()

    def test_hardware_check_releases_on_error(self):
        with patch.object(lx, "session", side_effect=OSError("fake")), patch.object(lx, "check_local"):
            with self.assertRaises(OSError):
                lx.check(self.adb)
        self.assertEqual(self.adb.send.call_args_list, [call(True), call(False)])


class ControlTests(IsolatedControl):
    def test_denied_operations_never_send(self):
        with patch.object(lx, "acquire_daemon_lock", return_value=False), \
                patch.object(lx.UdpControl, "_exchange") as send, patch.object(lx.AdbControl, "_run") as adb:
            for args in (["--check"], ["--mic", "off"], ["--mic", "on"], ["--simulate-busy", "1"],
                         ["--transport", "adb", "--mic", "on"]):
                with self.assertRaisesRegex(RuntimeError, "抢占"):
                    lx.main(args)
            with self.assertRaisesRegex(RuntimeError, "抢占"):
                lx.UdpControl().send(True)
            with self.assertRaisesRegex(RuntimeError, "抢占"):
                lx.Switcher(lx.UdpControl())
            send.assert_not_called()
            adb.assert_not_called()

    def test_manager_worker_lease_and_shutdown(self):
        control = lx.UdpControl()
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        with patch.object(control, "_exchange", return_value=True), patch.object(lx, "_log"):
            worker.update(True, 0)
            self.assertTrue(worker.active)
            if sys.platform == "win32":
                self.assertFalse(lx.acquire_daemon_lock())
            worker.shutdown()
        self.assertTrue(lx.acquire_daemon_lock())

    def test_lost_on_keeps_same_peer_for_compensation(self):
        control = lx.UdpControl()
        def transport(action, targets):
            if action == lx.CONTROL_ON:
                control.pending = True
                return None
            return targets[0]
        with patch.object(control, "_discover", return_value="192.0.2.9"), \
                patch.object(control, "_roundtrip", side_effect=transport) as exchange, \
                patch.object(lx, "_log"):
            self.assertFalse(control.send(True))
            self.assertEqual(exchange.call_args_list,
                             [call(lx.CONTROL_ON, ["192.0.2.9"]), call(lx.CONTROL_OFF, ["192.0.2.9"])])
            self.assertIsNone(control._pinned)

    def test_reject_conflicting_commands_before_work(self):
        with patch.object(lx, "make_control") as make, patch.object(lx, "session") as session, \
                patch.object(lx, "acquire_daemon_lock") as acquire, patch.object(sys, "stderr"):
            for args in (["--check", "--no-audio"], ["--mic", "off", "--check"],
                         ["--ping", "--simulate-busy", "1"], ["--ping", "--transport", "adb"]):
                with self.assertRaises(SystemExit):
                    lx.main(args)
            make.assert_not_called()
            acquire.assert_not_called()
            session.assert_not_called()

    def test_paths_and_read_only(self):
        self.assertEqual(Path(lx.PEER_FILE).parent, Path(lx.APP_DIR))
        with patch.object(lx.tempfile, "NamedTemporaryFile", side_effect=PermissionError()), \
                patch.object(lx, "make_control") as make, self.assertRaisesRegex(RuntimeError, "不可写"):
            lx.main(["--ping"])
        make.assert_not_called()

    @patch.object(lx, "_log")
    def test_missing_target_sends_no_off(self, log):
        control = lx.UdpControl()
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        with patch.object(control, "_discover", return_value=None), patch.object(control, "_roundtrip") as send:
            worker.update(True, 0)
            worker.shutdown()
            send.assert_not_called()

    @patch.object(lx, "_log")
    def test_udp_lost_on_and_off(self, log):
        control = lx.UdpControl(attempts=1)
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        sock = MagicMock()
        sock.__enter__.return_value = sock
        sock.recvfrom.side_effect = socket.timeout
        with patch.object(control, "_discover", return_value="192.0.2.3") as discover, \
                patch.object(control, "_socket", return_value=sock), patch.object(lx.time, "monotonic", return_value=0):
            worker.update(True, 0)
            self.assertTrue(worker.device_on and not worker.active and control.pending)
            worker.update(True, 3)
            worker.shutdown()
            self.assertEqual(discover.call_count, 1)
            self.assertEqual([c.args[0][8] for c in sock.sendto.call_args_list], [1, 2, 2, 2])
            self.assertEqual({c.args[1][0] for c in sock.sendto.call_args_list}, {"192.0.2.3"})

    @patch.object(lx, "_log")
    def test_udp_release_expires_then_rediscovers(self, log):
        control = lx.UdpControl()
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        a, b = "192.0.2.1", "192.0.2.2"
        with patch.object(control, "_discover", side_effect=[a, b]), \
                patch.object(control, "_roundtrip", side_effect=[a, None, None, b, None, b]) as send, \
                patch.object(lx.time, "monotonic", return_value=0):
            for busy, now in [(True, 0), (False, 1), (True, 4), (True, 9), (True, 26)]:
                worker.update(busy, now)
            self.assertIsNone(control._pinned)
            self.assertFalse(worker.device_on)
            for busy, now in [(True, 27), (False, 28), (False, 31)]:
                worker.update(busy, now)
            self.assertFalse(worker.device_on)
            self.assertEqual(send.call_args_list, [call(1,[a]), call(2,[a]), call(2,[a]),
                                                   call(1,[b]), call(2,[b]), call(2,[b])])
            worker.shutdown()

    @patch.object(lx, "_log")
    def test_adb_timeout_compensates_before_next_on(self, log):
        control = lx.AdbControl("fixture", "test")
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        with patch.object(control, "_run", side_effect=subprocess.TimeoutExpired("fixture", 8)) as run:
            worker.update(True, 0)
            self.assertTrue(control.pending and worker.device_on)
            worker.update(True, 4)
            worker.shutdown()
            actions = [c.args[0][-1].split(".")[-1] for c in run.call_args_list]
            self.assertEqual(actions[0], "MIC_ON")
            self.assertEqual(set(actions[1:]), {"MIC_OFF"})

    @unittest.skipUnless(sys.platform == "win32", "Windows lease")
    @patch.object(lx, "_log")
    def test_cross_thread_shutdown_and_blocked_audio(self, log):
        control = lx.UdpControl(targets=["127.0.0.1"])
        worker = lx.Switcher(control, debounce=0, no_audio=True)
        leave = threading.Event()
        session = threading.Thread(target=leave.wait, args=(8,))
        session.stop = Mock()
        result = []
        with patch.object(control, "_roundtrip", return_value="127.0.0.1") as send:
            worker.update(True, 0)
            worker.session = session
            session.start()
            closing = threading.Thread(target=lambda: result.append(worker.shutdown()))
            closing.start()
            try:
                closing.join(4)
                self.assertEqual(result, [False])
                session.stop.assert_called_once()
                self.assertEqual([c.args[0] for c in send.call_args_list], [1, 2])
                self.assertFalse(lx.acquire_daemon_lock())
                with self.assertRaisesRegex(RuntimeError, "抢占"):
                    lx.Switcher(lx.UdpControl())
            finally:
                leave.set()
                session.join(2)
            worker._cleanup.join(2)
            self.assertTrue(lx.acquire_daemon_lock())

    def test_reference_vectors(self):
        nonce = bytes.fromhex("0011223344556677")
        request = lx.control_request(lx.CONTROL_ON, 0x12345678, nonce)
        self.assertEqual(request.hex().upper(),
                         "4C5830344D49433101123456780011223344556677CCF4258949B84C8EDD7E28E02A91C62D" if OFFLINE else
                         "4C5830344D494331011234567800112233445566779E3097483160C97D07F771AB7E998207")
        self.assertEqual(lx.parse_control_request(request), (lx.CONTROL_ON, 0x12345678, nonce))
        tampered = bytearray(request)
        tampered[20] ^= 1
        self.assertIsNone(lx.parse_control_request(bytes(tampered)))
        self.assertIsNone(lx.parse_control_request(request[:-1]))
        off = lx.control_request(lx.CONTROL_OFF, 0x01020304, bytes.fromhex("a1b2c3d4e5f60718"))
        self.assertEqual(off.hex().upper(),
                         "4C5830344D4943310201020304A1B2C3D4E5F607189E770604140507E90228B49BE96A1245" if OFFLINE else
                         "4C5830344D4943310201020304A1B2C3D4E5F6071872A6893C0FE564C00F0D5AA06851E45A")
        ack = lx.control_ack(lx.CONTROL_ON, 0x12345678, nonce, 0)
        self.assertEqual(ack.hex().upper(),
                         "4C5830344D4943318112345678001122334455667700009E3CE593DEADDF4FB813AAFC30B6A6" if OFFLINE else
                         "4C5830344D4943318112345678001122334455667700770295F9D17E400A6BB3BF6C2BD70C09")
        self.assertTrue(lx.verify_control_ack(ack, lx.CONTROL_ON, 0x12345678, nonce))
        bad_ack = bytearray(ack)
        bad_ack[21] = 1
        self.assertFalse(lx.verify_control_ack(bytes(bad_ack), lx.CONTROL_ON, 0x12345678, nonce))
        self.assertFalse(lx.verify_control_ack(ack, lx.CONTROL_ON, 1, nonce))
        with self.assertRaises(ValueError):
            lx.control_request(9, 1, nonce)

    def test_udp_exchange_ack_and_retry(self):
        server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        server.bind(("127.0.0.1", 0))
        port = server.getsockname()[1]
        seen = []
        def responder():
            try:
                for index in range(2):
                    data, addr = server.recvfrom(128)
                    parsed = lx.parse_control_request(data)
                    seen.append(parsed)
                    if index == 0:
                        continue  # drop the first reply so the client must resend the same request
                    action, seq, nonce = parsed
                    server.sendto(lx.control_ack(action, seq, nonce, 0), addr)
            except OSError:
                pass
            finally:
                server.close()
        worker = threading.Thread(target=responder, daemon=True)
        quiet = patch.object(lx, "_log")
        quiet.start()
        worker.start()
        self.addCleanup(quiet.stop)
        control = lx.UdpControl(port=port, timeout=0.25, attempts=2, targets=["127.0.0.1"])
        self.assertTrue(control.send(True))
        worker.join(2)
        self.assertFalse(worker.is_alive())
        self.assertEqual(len(seen), 2)
        self.assertEqual(seen[0], seen[1])
        self.assertEqual(seen[0][0], lx.CONTROL_ON)

    def test_udp_timeout_and_ping(self):
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
        def responder():
            data, addr = probe.recvfrom(128)
            action, seq, nonce = lx.parse_control_request(data)
            probe.sendto(lx.control_ack(action, seq, nonce, 0), addr)
            probe.close()
        worker = threading.Thread(target=responder, daemon=True)
        quiet = patch.object(lx, "_log")
        quiet.start()
        self.addCleanup(quiet.stop)
        worker.start()
        self.assertTrue(lx.UdpControl(port=port, timeout=0.3, attempts=1, targets=["127.0.0.1"]).probe())
        worker.join(2)
        self.assertFalse(worker.is_alive())
        # An unused UDP port must fail cleanly instead of raising.
        unused = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        unused.bind(("127.0.0.1", 0))
        dead_port = unused.getsockname()[1]
        unused.close()
        self.assertFalse(lx.UdpControl(port=dead_port, timeout=0.08, attempts=1, targets=["127.0.0.1"]).probe())

    def test_udp_learns_and_persists_ack_peer(self):
        server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        server.bind(("127.0.0.1", 0))
        port = server.getsockname()[1]
        actions = []
        def responder():
            try:
                for _ in range(2):
                    data, addr = server.recvfrom(128)
                    action, seq, nonce = lx.parse_control_request(data)
                    actions.append(action)
                    server.sendto(lx.control_ack(action, seq, nonce, 0), addr)
            except OSError:
                pass
            finally:
                server.close()
        worker = threading.Thread(target=responder, daemon=True)
        quiet = patch.object(lx, "_log")
        quiet.start()
        self.addCleanup(quiet.stop)
        worker.start()
        with tempfile.TemporaryDirectory(dir=BUILD) as tmp:
            peer_file = os.path.join(tmp, "control-peer-%d.txt" % port)
            with patch.object(lx, "PEER_FILE", peer_file), \
                 patch.object(lx, "interface_broadcasts", return_value=["127.0.0.1"]):
                control = lx.UdpControl(port=port, timeout=0.3, attempts=1)
                self.assertTrue(control.send(True))
                self.assertEqual(control._peer, "127.0.0.1")
                with open(peer_file, encoding="utf-8") as f:
                    self.assertEqual(f.read().strip(), "127.0.0.1")
            worker.join(2)
            self.assertFalse(worker.is_alive())
            self.assertEqual(actions, [lx.CONTROL_PING, lx.CONTROL_ON])
            with patch.object(lx, "PEER_FILE", peer_file), \
                 patch.object(lx, "interface_broadcasts", return_value=["192.0.2.255"]):
                reloaded = lx.UdpControl(port=port, timeout=0.3, attempts=1)
                self.assertEqual(reloaded._peer, "127.0.0.1")
                fixed = lx.UdpControl(port=port, timeout=0.3, attempts=1, targets=["192.0.2.255"])
                self.assertIsNone(fixed._peer)
                self.assertEqual(fixed._fixed_targets, ["192.0.2.255"])

    def test_default_transport_is_udp(self):
        args = lx.parse_args([])
        self.assertEqual(args.transport, "udp")
        self.assertIsInstance(lx.make_control(args), lx.UdpControl)
        with patch.object(lx, "resolve_adb", return_value="fake") as resolve:
            control = lx.make_control(lx.parse_args(["--transport", "adb"]))
            self.assertIsInstance(control, lx.AdbControl)
            resolve.assert_called_once()


class AudioTests(unittest.TestCase):
    def test_ambiguous_devices_before_on(self):
        registry, sd = MagicMock(), Mock()
        registry.QueryInfoKey.return_value = (2,)
        registry.QueryValueEx.return_value = (lx.NAME, 1)
        sd.query_hostapis.return_value = {"name": "Windows WASAPI"}
        ports = [dict(name="CABLE Input", hostapi=1, max_output_channels=2, index=i) for i in (3, 4)]
        control = Mock()
        with patch.object(lx, "winreg", registry), patch.dict(sys.modules, sounddevice=sd), \
                patch.object(lx, "_log"), patch.object(lx, "check_local"):
            for order in (ports, ports[::-1]):
                registry.EnumKey.side_effect = ["%012x" % d["index"] for d in order]
                with self.assertRaisesRegex(RuntimeError, "多台"):
                    lx.check(control)
                registry.EnumKey.side_effect = ["00000000000a", "00000000000A"]
                sd.query_devices.return_value = order
                worker = lx.Switcher(control, debounce=0)
                worker.update(True, 0)
                worker.shutdown()
                self.assertFalse(worker.active)
            control.send.assert_not_called()

    def test_java_reference(self):
        # First 128 samples of the 440 Hz packet from SelfTest.adpcm().
        data = bytes.fromhex("07777777738889aaabbcbbbbbaa801354443433423221189acccbdbbcbbbaaa9"
                             "00336435334333322008accccbccabbca9a8801244434423342211089accbdbc")
        pcm, state = lx.adpcm2lin(data)
        self.assertEqual(struct.unpack("<6h", pcm[:12]), (0, 11, 41, 104, 240, 533))
        self.assertEqual(state, (352, 56))

    def test_adpcm_bounds_and_chunking(self):
        self.assertEqual(lx.adpcm2lin(b"", (-50000, 99)), (b"", (-32768, 88)))
        self.assertEqual(lx.adpcm2lin(b"\0", (0, -1)), (bytes(4), (0, 0)))
        for byte, limit in [(0x77, 32767), (0xff, -32768)]:
            block, state = lx.adpcm2lin(bytes([byte]) * lx.PACKET)
            self.assertEqual(state, (limit, 88))
            self.assertEqual(block[-2:], struct.pack("<h", limit))
        packet = bytes(range(256))
        head, state = lx.adpcm2lin(packet[:39])
        tail, state = lx.adpcm2lin(packet[39:], state)
        self.assertEqual((head + tail, state), lx.adpcm2lin(packet))

    def test_partial_reads_eof_and_audio_reset(self):
        sd, link, stream = Mock(), Mock(), Mock()
        sd._initialized = 1
        sd.query_devices.return_value = [dict(name="CABLE Input", hostapi=1, max_output_channels=2)]
        sd.query_hostapis.return_value = dict(name="Windows WASAPI")
        stream.__enter__ = Mock(return_value=stream)
        stream.__exit__ = Mock(return_value=False)
        sd.RawOutputStream.return_value = stream
        data = bytes([0x77]) * (2 * lx.PACKET)
        link.recv.side_effect = [data[:1], data[1:], b""]
        blocks = []
        with patch.dict(sys.modules, sounddevice=sd):
            with self.assertRaises(ConnectionError):
                lx.stream_audio(link, blocks.append)
            self.assertEqual(b"".join(blocks), lx.adpcm2lin(data)[0])
            stream.__exit__.assert_called_once()
            sd._terminate.assert_called_once()
            sd._initialized = 0
            sd._initialize.side_effect = lambda: setattr(sd, "_initialized", 1)
            sd.query_devices.return_value = []
            with self.assertRaises(RuntimeError):
                lx.stream_audio(link)
            sd._initialize.assert_called_once()
            self.assertEqual(sd._terminate.call_count, 2)

    def test_log_rotation(self):
        with tempfile.TemporaryDirectory(dir=BUILD) as folder:
            log, last = Path(folder, "app.log"), Path(folder, "last.txt")
            log.write_bytes(b"x" * (256 * 1024))
            with patch.multiple(lx, APP_DIR=folder, LOG_FILE=str(log), LAST_ERROR=str(last)), \
                    patch.object(sys, "stderr", None):
                lx.report("test error")
                self.assertIn("test error", log.read_text(encoding="utf-8"))
                self.assertIn("test error", last.read_text(encoding="utf-8"))
                self.assertEqual(Path(str(log) + ".old").stat().st_size, 256 * 1024)
                with patch.object(os, "replace", side_effect=PermissionError()):
                    log.write_bytes(b"x" * (256 * 1024))
                    lx.report("locked")
                self.assertIn("locked", log.read_text(encoding="utf-8"))

    @patch.object(lx, "cable", return_value=0)
    def test_stall_including_incomplete_packet(self, cable):
        sd, link, stream = Mock(), Mock(), Mock()
        stream.__enter__ = Mock(return_value=stream)
        stream.__exit__ = Mock(return_value=False)
        sd.RawOutputStream.return_value = stream
        for chunk in [lx.socket.timeout(), b"x"]:
            link.recv.side_effect = [chunk]
            with patch.object(lx.time, "monotonic", side_effect=[0, lx.STALL_SECONDS + 1]):
                with self.assertRaisesRegex(RuntimeError, "蓝牙"):
                    lx._play(sd, link, None, None, None)


class MonitorTests(unittest.TestCase):
    """Fake COM interfaces 1..6 represent enum, endpoint, manager, enumerator, control, control2."""
    def setUp(self):
        self.monitor = lx.WindowsMicMonitor.__new__(lx.WindowsMicMonitor)
        self.ole = self.monitor.ole32 = Mock()
        self.ole.CoInitializeEx.return_value = 0
        self.ole.CoCreateInstance.side_effect = lambda *args: self.put(args[-1], 1)
        self.monitor._call = self.invoke
        self.monitor._release = lambda p: self.released.append(p.value) if p.value else None
        self.released = []
        self.pid = os.getpid() + 1
        self.system, self.state = 1, 1
        self.fail = None

    @staticmethod
    def put(out, value):
        out._obj.value = value
        return 0

    def invoke(self, ptr, index, result, types, *args):
        key = ptr.value, index
        if key == self.fail:
            return -1
        if key == (1, 4):
            self.assertEqual(args[0], 1)  # capture
            if args[1] != 2:
                return ctypes.c_int32(0x80070490).value
        if key == (6, 15):
            return self.system
        value = {(1, 4): 2, (2, 3): 3, (3, 5): 4, (4, 3): 1, (4, 4): 5,
                 (5, 3): self.state, (5, 0): 6, (6, 14): self.pid}[key]
        return self.put(args[-1], value)

    def test_active_and_release(self):
        self.ole.CoInitializeEx.return_value = 1
        self.assertTrue(self.monitor.busy())
        self.assertEqual(self.released, [6, 5, 4, 3, 2, 1])
        self.ole.CoUninitialize.assert_called_once()

    def test_ignore_self_system_inactive_and_expired(self):
        self.ole.CoInitializeEx.return_value = ctypes.c_int32(0x80010106).value
        for self.pid, self.system, self.state in [(os.getpid(), 1, 1), (0, 1, 1), (42, 0, 1), (42, 1, 0), (42, 1, 2)]:
            self.assertFalse(self.monitor.busy())
        self.ole.CoUninitialize.assert_not_called()

    def test_hresult_errors_are_not_busy_or_idle(self):
        for self.fail in [(4, 3), (4, 4), (5, 3), (5, 0), (6, 14), (6, 15)]:
            self.released.clear()
            with self.assertRaises(RuntimeError):
                self.monitor.busy()
            self.assertEqual(self.released[-4:], [4, 3, 2, 1])
        self.assertEqual(self.ole.CoUninitialize.call_count, 6)
        self.ole.CoInitializeEx.return_value = -1
        with self.assertRaises(RuntimeError):
            self.monitor.busy()
        self.assertEqual(self.ole.CoUninitialize.call_count, 6)


class DaemonLockTests(unittest.TestCase):
    def test_single_instance_mutex(self):
        import time
        name = "Local\\LX04MicTest_%d_%d" % (os.getpid(), time.time_ns())
        self.assertTrue(lx.acquire_daemon_lock(name))
        try:
            self.assertFalse(lx.acquire_daemon_lock(name))
        finally:
            lx.release_daemon_lock()
        # After release the name can be acquired again.
        self.assertTrue(lx.acquire_daemon_lock(name))
        lx.release_daemon_lock()


if __name__ == "__main__":
    unittest.main()
