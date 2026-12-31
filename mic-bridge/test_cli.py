"""Integration tests for the separately named CLI built by build.ps1.

All requests go to a loopback stub or the fake adb. Test mutexes and log paths
are isolated from both production daemons and the installed Python launcher.
"""
import ctypes
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest

import lx04_bt as lx

BUILD = Path(__file__).resolve().parent / "build"
CLI = BUILD / "lx04-test-mic.exe"
FAKE = BUILD / "test_native.exe"
KERNEL = ctypes.WinDLL("kernel32", use_last_error=True)
for fn in (KERNEL.OpenMutexW, KERNEL.OpenEventW):
    fn.argtypes = [ctypes.c_uint32, ctypes.c_int, ctypes.c_wchar_p]
    fn.restype = ctypes.c_void_p
KERNEL.CloseHandle.argtypes = KERNEL.SetEvent.argtypes = [ctypes.c_void_p]


class Stub:
    def __init__(self):
        self.server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.server.bind(("127.0.0.1", 0))
        self.server.settimeout(.1)
        self.port = self.server.getsockname()[1]
        self.requests = []
        self.drop = None
        self.first = None
        self.invalid = None
        self.on = threading.Event()
        self.quit = threading.Event()
        self.worker = threading.Thread(target=self.respond)
        self.worker.start()

    def respond(self):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as other:
            while not self.quit.is_set():
                try:
                    packet, addr = self.server.recvfrom(128)
                except socket.timeout:
                    continue
                parsed = lx.parse_control_request(packet)
                if not parsed:
                    self.invalid = packet
                    continue
                action, seq, nonce = parsed
                self.requests.append(parsed)
                if action == lx.CONTROL_ON:
                    self.on.set()
                if self.drop == action:
                    continue
                if action == self.first:
                    self.first = None
                    other.sendto(lx.control_ack(*parsed), addr)  # right tag, wrong port
                    self.server.sendto(lx.control_ack(*parsed, status=1), addr)
                    self.server.sendto(lx.control_ack(action, seq + 1, nonce), addr)
                    self.server.sendto(lx.control_ack(*parsed) + b"x", addr)
                    self.server.sendto(b"x" * 512, addr)
                    continue
                self.server.sendto(lx.control_ack(*parsed), addr)

    def close(self):
        self.quit.set()
        self.worker.join(2)
        self.server.close()


class CliTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(dir=BUILD)
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.app = self.root / "app"
        self.app.mkdir()
        self.cli = shutil.copyfile(CLI, self.app / CLI.name)
        self.env = dict(os.environ, LOCALAPPDATA=str(self.root), TMP=str(self.root), TEMP=str(self.root))
        self.stub = Stub()
        self.addCleanup(self.stub.close)
        self.settings = ["--peer", "127.0.0.1", "--port", str(self.stub.port)]

    def invoke(self, *args, code=0, target=None, udp=True):
        r = subprocess.run([target or self.cli, *args, *(self.settings if udp else [])], cwd=self.root,
                           timeout=8, env=self.env, capture_output=True, encoding="utf-8")
        self.assertEqual(r.returncode, code, (args, r.stdout, r.stderr))
        self.assertIsNone(self.stub.invalid)
        return r.stdout

    def spawn(self, *args, target=None, cwd=BUILD):
        p = subprocess.Popen([target or self.cli, *args], env=self.env, cwd=cwd, stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        def close():
            if p.poll() is None:
                p.kill()  # only our own private test child
            p.wait(5)
        self.addCleanup(close)
        return p

    def actions(self):
        return [x[0] for x in self.stub.requests]

    def wait_ready(self, proc, expected=True):
        name = rf"Local\LX04MicTestStop.Ready.{proc.pid}.{self.stub.port}"
        deadline = time.monotonic() + 3
        while True:
            handle = KERNEL.OpenMutexW(0x100000, False, name)
            if handle:
                KERNEL.CloseHandle(handle)
            if bool(handle) == expected:
                return
            self.assertIsNone(proc.poll())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)

    def notify(self, proc):
        handle = KERNEL.OpenEventW(2, False, rf"Local\LX04MicTestChange.{proc.pid}")
        self.assertTrue(handle)
        try:
            self.assertTrue(KERNEL.SetEvent(handle))
        finally:
            KERNEL.CloseHandle(handle)

    def test_reject_bad_input_before_work(self):
        for args in [("--check", "--ping"), ("--mic", "1"), ("--mic",), ("--poll=0",),
                     ("--simulate-busy", "nan"), ("--debounce", "inf"), ("--retry=-1",),
                     ("--no-audio=0",), ("--port", "0"), ("--port", "65536"),
                     ("--transport", "adb", "--ping"), ("--peer", "224.0.0.1"),
                     ("--peer", "255.255.255.255"), ("--peer", "not-an-ip")]:
            self.invoke(*args, code=1)
        self.assertEqual(self.stub.requests, [])
        self.assertIn("--peer", (self.app / "last-error.txt").read_text(encoding="utf8"))

    def test_local_commands_do_not_start_a_daemon(self):
        self.assertIn("--stop", self.invoke("--help"))
        self.assertIn("local check passed", self.invoke("--check-local"))
        self.assertEqual(json.loads(self.invoke("--status")), {
            "native": True, "owner": False, "legacy_roots": [], "busy": False,
            "speaker": False, "cable_input": False,
        })
        self.assertFalse(self.actions())

    def test_retries_only_same_request_and_random_next_token(self):
        self.stub.first = 3
        self.invoke("--ping")
        self.invoke("--ping")
        self.assertEqual(self.actions(), [3, 3, 3])
        one, two, three = self.stub.requests
        self.assertEqual(one, two)
        self.assertNotEqual(two[2], three[2])

    def test_simulation_and_pinned_release(self):
        self.invoke("--simulate-busy=.35", "--no-audio", "--debounce=0")
        self.assertEqual(self.actions(), [3, 1, 2])
        self.assertEqual(len(set(x[2] for x in self.stub.requests)), 3)

    def test_lost_on_ack_compensates_off(self):
        self.stub.drop = 1
        self.invoke("--mic", "on", code=1)
        self.assertEqual(self.actions(), [3, 1, 1, 1, 2])
        self.assertEqual(len(set(self.stub.requests[1:4])), 1)

    def test_off_lost_ack_retry(self):
        self.stub.first = 2
        self.invoke("--simulate-busy", ".3", "--debounce", "0", "--no-audio")
        self.assertEqual(self.actions(), [3, 1, 2, 2])
        self.assertEqual(self.stub.requests[2], self.stub.requests[3])

    def test_manual_once(self):
        self.invoke("--mic=on")
        self.invoke("--mic=off")
        self.assertEqual(self.actions(), [3, 1, 3, 2])

    def test_no_action_without_discovery(self):
        self.stub.drop = 3
        self.invoke("--mic", "on", code=1)
        self.assertEqual(self.actions(), [3] * 3)

    def test_stale_activation_cancelled_during_discovery(self):
        self.stub.first = 3
        self.invoke("--simulate-busy=.1", "--debounce=0", "--no-audio", code=1)
        self.assertEqual(self.actions(), [3, 3])

    def test_adb_compatibility(self):
        path = self.root / "fake adb.exe"
        shutil.copyfile(FAKE, path)
        for switch in ("on", "off"):
            self.invoke("--mic", switch, "--transport=adb", "--serial", "demo", "--adb", path, udp=False)
        self.assertEqual(self.actions(), [])

    def test_legacy_pyinstaller_mutex(self):
        name = r"Local\LX04MicTestDaemon"
        self.assertTrue(lx.acquire_daemon_lock(name))
        try:
            self.invoke("--mic", "off", code=3)
            self.invoke("--no-audio", "--debounce", "600")
            self.assertEqual(self.actions(), [])
        finally:
            lx.release_daemon_lock()
        self.invoke("--mic=off")

    def test_legacy_process_without_mutex(self):
        path = self.root / CLI.name
        shutil.copyfile(FAKE, path)
        old = self.spawn("--sleep", target=path)
        self.invoke("--mic", "on", code=3)
        self.assertIn(old.pid, json.loads(self.invoke("--status"))["legacy_roots"])
        self.assertIsNone(old.poll())
        self.assertFalse(self.actions())

    def test_concurrent_process_exits_before_identification(self):
        # A process can be in the snapshot long before CRT entry or after teardown.
        path = self.root / CLI.name
        shutil.copyfile(FAKE, path)
        transient = self.spawn("--slow-contender", target=path)
        daemon = self.spawn("--no-audio", "--debounce=600", *self.settings)
        self.assertEqual(transient.wait(5), 0)
        self.wait_ready(daemon)
        self.invoke("--stop")
        self.assertEqual(daemon.wait(5), 0)
        self.assertFalse(self.actions())

    def test_simulation_owns_entire_lifetime(self):
        # Leave time for six separate Windows process launches on a busy build host.
        owner = self.spawn("--simulate-busy", "5", "--debounce=0", "--no-audio", *self.settings)
        self.assertTrue(self.stub.on.wait(3))
        for flags in [("--check",), ("--mic=on",), ("--mic=off",), ("--simulate-busy=2", "--no-audio")]:
            self.invoke(*flags, code=3)
        self.invoke("--ping")
        self.assertTrue(json.loads(self.invoke("--status"))["owner"])
        self.assertEqual(owner.wait(7), 0)
        self.assertEqual(self.actions(), [3, 1, 3, 2])

    def test_competing_launches_cooperative_stop_and_crash(self):
        path = self.root / CLI.name
        shutil.copyfile(CLI, path)
        flags = ["--no-audio", "--debounce", "600", *self.settings]
        contenders = [self.spawn(*flags, target=path if i % 2 else self.cli,
                                 cwd=BUILD if i % 2 else self.root) for i in range(10)]
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            alive = [p for p in contenders if p.poll() is None]
            if len(alive) <= 1:
                break
            time.sleep(.05)
        results = [(p.pid, p.returncode) for p in contenders]
        log = self.app / "lx04-mic.log"
        details = (results, log.read_text(encoding="utf8") if log.exists() else "")
        self.assertEqual(len(alive), 1, details)
        self.assertTrue(all(p.returncode in (0, None) for p in contenders), details)
        self.wait_ready(alive[0])
        status = json.loads(self.invoke("--status"))
        self.assertTrue(status["owner"])
        self.assertEqual(status["legacy_roots"], [])
        for flags2 in [("--check",), ("--mic", "on"), ("--mic", "off"), ("--simulate-busy=1", "--no-audio")]:
            self.invoke(*flags2, code=3)
        self.invoke("--transport=adb", "--adb", FAKE, "--mic=on", code=3, udp=False)
        self.invoke("--stop")
        self.assertEqual(alive[0].wait(3), 0)
        self.assertFalse(json.loads(self.invoke("--status"))["owner"])
        crash = self.spawn(*flags)
        self.wait_ready(crash)
        crash.kill()
        crash.wait(2)
        self.assertFalse(json.loads(self.invoke("--status"))["owner"])
        self.assertFalse(self.actions())

    def test_ready_marker_only_for_live_daemon(self):
        proc = self.spawn("--no-audio", "--debounce=600", *self.settings)
        self.wait_ready(proc)
        self.invoke("--stop")
        self.assertEqual(proc.wait(4), 0)
        self.wait_ready(proc, False)
        self.invoke("--stop", code=1)
        self.assertFalse(self.actions())

    def test_monitor_fault_and_event_recovery(self):
        fault = self.root / "monitor-fault"
        fault.touch()
        proc = self.spawn("--no-audio", "--poll=5", "--debounce=.05", *self.settings)
        deadline = time.monotonic() + 3
        while not (self.app / "last-error.txt").exists():
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)
        self.wait_ready(proc, False)
        self.assertIsNone(json.loads(self.invoke("--status"))["busy"])
        fault.unlink()
        self.notify(proc)
        self.wait_ready(proc)
        fault.touch()
        self.notify(proc)
        self.wait_ready(proc, False)
        fault.unlink()
        (self.root / "capture-busy").touch()
        self.notify(proc)
        self.assertTrue(self.stub.on.wait(2))
        self.wait_ready(proc)
        self.invoke("--stop")
        self.assertEqual(proc.wait(3), 0)
        self.assertEqual(self.actions(), [3, 1, 2])

    def test_stop_interrupts_unacknowledged_on(self):
        self.stub.drop = 1
        proc = self.spawn("--no-audio", "--debounce=0", *self.settings)
        self.wait_ready(proc)
        # Pin the event before triggering capture. Launching another CLI between ON and
        # cancellation can take longer than a legitimate 450 ms retransmission interval.
        stop = KERNEL.OpenEventW(2, False, r"Local\LX04MicTestStop")
        self.assertTrue(stop)
        try:
            (self.root / "capture-busy").touch()
            self.notify(proc)
            self.assertTrue(self.stub.on.wait(2))
            self.assertTrue(KERNEL.SetEvent(stop))
        finally:
            KERNEL.CloseHandle(stop)
        self.assertEqual(proc.wait(3), 0)
        self.assertEqual(self.actions(), [3, 1, 2])

    def test_exe_relative_paths(self):
        self.env.pop("LOCALAPPDATA", None)
        self.invoke("--ping")
        self.assertTrue((self.app / "lx04-mic.log").exists())
        self.assertFalse((self.root / "LX04Mic").exists())
        other = shutil.copyfile(CLI, self.root / CLI.name)
        self.invoke("--ping", target=other)
        self.assertTrue((self.root / "lx04-mic.log").exists())
        log = self.app / "lx04-mic.log"
        log.chmod(0o444)
        try:
            self.invoke("--ping", code=1)
            self.assertIn("不可写", (self.app / "last-error.txt").read_text(encoding="utf8"))
            self.assertEqual(self.actions(), [3, 3])
        finally:
            log.chmod(0o666)

    def test_slow_adb_off_has_one_shutdown_budget(self):
        proc = self.spawn("--transport=adb", "--serial=slow:5555", "--adb", FAKE,
                          "--no-audio", "--debounce=0")
        log = self.app / "lx04-mic.log"
        (self.root / "capture-busy").touch()
        deadline = time.monotonic() + 6
        while not log.exists() or "mic_on" not in log.read_text(encoding="utf8"):
            self.assertLess(time.monotonic(), deadline)
            self.assertIsNone(proc.poll())
            time.sleep(.05)
        self.invoke("--stop", udp=False)
        self.assertEqual(proc.wait(15), 1)
        self.assertEqual(log.read_text(encoding="utf8").count("MIC_OFF 待恢复"), 1)

    def test_rotation(self):
        app = self.app
        log = app / "lx04-mic.log"
        log.write_bytes(b"x" * 262144)
        self.invoke("--ping")
        self.assertIn("PING", log.read_text(encoding="utf8"))
        self.assertEqual((app / "lx04-mic.log.old").stat().st_size, 262144)


if __name__ == "__main__":
    unittest.main(verbosity=2)
