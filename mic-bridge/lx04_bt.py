"""Compatibility module for Python manager imports and the original offline tests.

The distributed Windows bridge is built from main.cpp, without a Python runtime.

The LX04 keeps XiaoAI's wake-word service (mivpm) running while the PC is not recording.
When a PC app starts recording, this module discovers one responder via PING, sends an authenticated
UDP MIC_ON (no adb or device IP needed), opens the RFCOMM audio stream, and shows the orb on the
LX04. When the PC microphone is released it sends MIC_OFF and disconnects RFCOMM, so mivpm
comes back. Legacy adb control remains available with --transport adb for debugging.

Pair the speaker in Windows first. Playback uses normal Bluetooth audio; pick "CABLE Output" as the mic.
Run:   pythonw lx04_bt.py                 (monitors the default recording device)
Check: python lx04_bt.py --check          (needs paired speaker + VB-CABLE)
Local: python lx04_bt.py --check-local    (ADPCM + Core Audio + control protocol, no extra hardware)
Ping:  python lx04_bt.py --ping           (authenticated UDP broadcast probe, does not switch the mic)
Test:  python lx04_bt.py --simulate-busy 4 --no-audio   (send MIC_ON/MIC_OFF only)
"""
import argparse
import array
import collections
from contextlib import contextmanager
import ctypes
from ctypes import byref, c_int, c_long, c_void_p, POINTER, wintypes
import hashlib
import hmac
import ipaddress
import math
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import tempfile
import time

try:
    import winreg
except ImportError:
    winreg = None

NAME = "小爱触屏音箱"
CHANNEL = 22
RATE = 16000
PACKET = 320  # 40 ms of mono 4-bit IMA ADPCM
BLOCK = PACKET * 4  # the same as s16le
START_BLOCKS = 3  # buffer 120 ms before playing to ride out Bluetooth jitter
MAX_BLOCKS = 10  # drop the oldest audio beyond 400 ms so delay cannot build up
DEFAULT_SERIAL = os.environ.get("LX04_SERIAL", "192.0.2.10:5555")
CONTROL_PORT = 38888
CONTROL_MAGIC = b"LX04MIC1"
CONTROL_KEY = b"LX04-MIC-BROADCAST-V1-2026"
CONTROL_ON, CONTROL_OFF, CONTROL_PING = 1, 2, 3
CONTROL_ACK = 0x80
CONTROL_REQUEST_SIZE = 37
CONTROL_ACK_SIZE = 38
DAEMON_MUTEX = "Local\\LX04MicBridgeDaemon"
OWNER_MUTEX = "Global\\LX04MicBridgeOwner"
_daemon_handles = []
_owner_thread = None
_owner_token = None
_lease_guard = threading.RLock()


def acquire_daemon_lock(name=None):
    """Match the native owner and the legacy existence-based mutex."""
    global _owner_thread, _owner_token
    if name is None:
        name = DAEMON_MUTEX
    if sys.platform != "win32":
        return True
    with _lease_guard:
        if _daemon_handles:
            return False
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        create = kernel.CreateMutexW
        create.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
        create.restype = wintypes.HANDLE
        try:
            for key in ((OWNER_MUTEX, name) if name == DAEMON_MUTEX else (name,)):
                handle = create(None, False, key)
                error = ctypes.get_last_error()
                if not handle:
                    raise OSError("CreateMutexW failed: %d" % error)
                _daemon_handles.append(handle)
                if error == 183:
                    release_daemon_lock()
                    return False
            if name == DAEMON_MUTEX:
                _owner_thread = threading.get_ident()
                _owner_token = object()
            return True
        except BaseException:
            release_daemon_lock()
            raise


def release_daemon_lock():
    global _owner_thread, _owner_token
    with _lease_guard:
        _owner_thread = _owner_token = None
        if _daemon_handles:
            close = ctypes.WinDLL("kernel32", use_last_error=True).CloseHandle
            close.argtypes = [wintypes.HANDLE]
            close.restype = wintypes.BOOL
            while _daemon_handles:
                close(_daemon_handles.pop())


def _claim_for_control(control, lease=None):
    # A manager hardware worker owns its complete ON -> audio -> OFF interval.
    # The same thread may call send() inside it. Test doubles have no live endpoint.
    if lease is not None:
        if lease is not _owner_token:
            raise RuntimeError("桥接操作的所有权已失效")
        return False
    if not isinstance(control, (UdpControl, AdbControl)) or _owner_thread == threading.get_ident():
        return False
    if not acquire_daemon_lock(DAEMON_MUTEX):
        raise RuntimeError("桥接服务或其他麦克风操作正在运行，已拒绝抢占")
    return True


@contextmanager
def _mic_operation(control, lease=None):
    claimed = _claim_for_control(control, lease)
    try:
        yield
    finally:
        if claimed:
            release_daemon_lock()


APP_DIR = os.path.dirname(os.path.realpath(sys.executable if getattr(sys, "frozen", False) else __file__))
LAST_ERROR = os.path.join(APP_DIR, "last-error.txt")  # the exe has no console
LOG_FILE = os.path.join(APP_DIR, "lx04-mic.log")
PEER_FILE = os.path.join(APP_DIR, "control-peer.txt")  # responder learned from authenticated ACKs
LOG_LOCK = threading.Lock()
PAIRED = r"SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices"
STALL_SECONDS = 5.0
IMA_STEP = (
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
    73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449,
    494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272,
    2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
    10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)
IMA_INDEX = (-1, -1, -1, -1, 2, 4, 6, 8)


def _control_tag(data):
    return hmac.new(CONTROL_KEY, data, hashlib.sha256).digest()[:16]


def control_request(action, seq, nonce):
    """Build an authenticated UDP request; shared with app/src/.../BroadcastControl.java."""
    if action not in (CONTROL_ON, CONTROL_OFF, CONTROL_PING) or len(nonce) != 8:
        raise ValueError("invalid control request")
    body = (CONTROL_MAGIC + bytes([action]) + (seq & 0xFFFFFFFF).to_bytes(4, "big") + nonce)
    return body + _control_tag(body)


def control_ack(action, seq, nonce, status=0):
    if action not in (CONTROL_ON, CONTROL_OFF, CONTROL_PING) or len(nonce) != 8:
        raise ValueError("invalid control ack")
    body = (CONTROL_MAGIC + bytes([action | CONTROL_ACK])
            + (seq & 0xFFFFFFFF).to_bytes(4, "big") + nonce + bytes([status & 255]))
    return body + _control_tag(body)


def parse_control_request(data):
    if len(data) != CONTROL_REQUEST_SIZE or data[:8] != CONTROL_MAGIC:
        return None
    action = data[8]
    if action not in (CONTROL_ON, CONTROL_OFF, CONTROL_PING):
        return None
    if not hmac.compare_digest(data[21:37], _control_tag(data[:21])):
        return None
    return action, int.from_bytes(data[9:13], "big"), data[13:21]


def verify_control_ack(data, action, seq, nonce):
    if (len(data) != CONTROL_ACK_SIZE or data[:8] != CONTROL_MAGIC
            or data[8] != (action | CONTROL_ACK) or len(nonce) != 8
            or int.from_bytes(data[9:13], "big") != (seq & 0xFFFFFFFF)
            or not hmac.compare_digest(data[13:21], nonce)):
        return False
    if data[21] != 0 or not hmac.compare_digest(data[22:38], _control_tag(data[:22])):
        return False
    return True


def interface_broadcasts():
    """IPv4 subnet broadcast addresses of active interfaces plus limited broadcast."""
    targets = set()
    if sys.platform == "win32":
        try:
            class MIB_IPADDRROW(ctypes.Structure):
                _fields_ = [
                    ("dwAddr", wintypes.DWORD), ("dwIndex", wintypes.DWORD),
                    ("dwMask", wintypes.DWORD), ("dwBCastAddr", wintypes.DWORD),
                    ("dwReasmSize", wintypes.DWORD), ("unused1", wintypes.USHORT),
                    ("wType", wintypes.USHORT),
                ]
            iphlpapi = ctypes.WinDLL("iphlpapi")
            iphlpapi.GetIpAddrTable.argtypes = [c_void_p, POINTER(wintypes.ULONG), wintypes.BOOL]
            iphlpapi.GetIpAddrTable.restype = wintypes.DWORD
            size = wintypes.ULONG(0)
            iphlpapi.GetIpAddrTable(None, byref(size), False)
            if size.value >= ctypes.sizeof(wintypes.DWORD):
                buf = ctypes.create_string_buffer(size.value)
                if iphlpapi.GetIpAddrTable(buf, byref(size), False) == 0:
                    count = ctypes.cast(buf, POINTER(wintypes.DWORD)).contents.value
                    offset = ctypes.sizeof(wintypes.DWORD)
                    rows = ctypes.cast(ctypes.addressof(buf) + offset, POINTER(MIB_IPADDRROW))
                    max_rows = (size.value - offset) // ctypes.sizeof(MIB_IPADDRROW)
                    for i in range(min(count, max_rows)):
                        row = rows[i]
                        addr, mask = row.dwAddr & 0xFFFFFFFF, row.dwMask & 0xFFFFFFFF
                        if not addr or not mask:
                            continue
                        ip = socket.inet_ntoa(struct.pack("<I", addr))
                        if ip.startswith("127.") or ip.startswith("169.254."):
                            continue
                        broadcast = (addr & mask) | (~mask & 0xFFFFFFFF)
                        targets.add(socket.inet_ntoa(struct.pack("<I", broadcast)))
        except Exception:
            pass
    elif sys.platform.startswith("linux"):
        try:
            text = subprocess.check_output(["ip", "-4", "-o", "addr"], text=True, timeout=2)
            for line in text.splitlines():
                match = re.search(r"\binet (\d+\.\d+\.\d+\.\d+)/\d+ .*?\bbrd (\d+\.\d+\.\d+\.\d+)", line)
                if match and not match.group(1).startswith("127."):
                    targets.add(match.group(2))
        except Exception:
            pass
    targets.add("255.255.255.255")
    return sorted(targets)


def speaker():
    if winreg is None:
        raise RuntimeError("蓝牙配对查询仅支持 Windows")
    matches = set()
    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, PAIRED) as devices:
        for i in range(winreg.QueryInfoKey(devices)[0]):
            mac = winreg.EnumKey(devices, i)
            try:
                with winreg.OpenKey(devices, mac) as key:
                    name = winreg.QueryValueEx(key, "Name")[0]
                    if isinstance(name, bytes):
                        name = name.rstrip(b"\0").decode("utf-8", "replace")
            except OSError:
                continue
            if isinstance(name, str) and name.startswith(NAME) and re.fullmatch("[0-9a-fA-F]{12}", mac):
                matches.add(mac.upper())
    if len(matches) > 1:
        raise RuntimeError("多台同名小爱触屏音箱，请仅保留一个匹配的配对设备")
    if matches:
        mac = matches.pop()
        return ":".join(mac[j:j + 2] for j in range(0, 12, 2))
    raise RuntimeError("没有找到已配对的小爱触屏音箱")


def cable(sd):
    if not getattr(sd, "_initialized", False):
        sd._initialize()
    matches = set()
    for i, d in enumerate(sd.query_devices()):
        if (d["max_output_channels"] and d["name"].startswith("CABLE Input")
                and "WASAPI" in sd.query_hostapis(d["hostapi"])["name"]):
            matches.add(d.get("index", i))
    if len(matches) > 1:
        raise RuntimeError("多个 CABLE Input，请仅启用一个匹配的 WASAPI 端点")
    if matches:
        return matches.pop()
    raise RuntimeError("没有找到 CABLE Input，请先安装 VB-CABLE 并重启电脑")


def _audio_target():
    address = speaker()
    import sounddevice as sd
    try:
        cable(sd)
    finally:
        if getattr(sd, "_initialized", False):
            sd._terminate()
    return address


class Player:
    """Jitter buffer: starts after START_BLOCKS and re-buffers after running dry."""

    def __init__(self):
        self.queue = collections.deque(maxlen=MAX_BLOCKS)
        self.playing = False
        self.underruns = 0

    def __call__(self, out, *_):
        if not self.playing and len(self.queue) >= START_BLOCKS:
            self.playing = True
        if self.playing and self.queue:
            out[:] = self.queue.popleft()
            return
        self.underruns += self.playing
        self.playing = False
        out[:] = bytes(len(out))


def adpcm2lin(data, state=(0, 0)):
    """Decode IMA ADPCM nibbles (high nibble first) into little-endian s16le bytes."""
    predictor, index = state
    predictor = max(-32768, min(32767, predictor))
    index = max(0, min(len(IMA_STEP) - 1, index))
    out = array.array("h")
    append = out.append
    for byte in data:
        for code in (byte >> 4, byte & 15):
            step = IMA_STEP[index]
            diff = step >> 3
            if code & 4:
                diff += step
            if code & 2:
                diff += step >> 1
            if code & 1:
                diff += step >> 2
            if code & 8:
                predictor -= diff
                if predictor < -32768:
                    predictor = -32768
            else:
                predictor += diff
                if predictor > 32767:
                    predictor = 32767
            index += IMA_INDEX[code & 7]
            if index < 0:
                index = 0
            elif index > 88:
                index = 88
            append(predictor)
    if sys.byteorder != "little":
        out.byteswap()
    return out.tobytes(), (predictor, index)


def stream_audio(link, on_block=None, seconds=None, stop_event=None):
    """Initialize and terminate PortAudio on the same thread, after closing the output stream."""
    import sounddevice as sd
    try:
        return _play(sd, link, on_block, seconds, stop_event)
    finally:
        if getattr(sd, "_initialized", False):
            try:
                sd._terminate()  # refresh cached devices on the next connection
            except Exception as error:
                report("PortAudio reset: %s" % error)


def _play(sd, link, on_block, seconds, stop_event):
    """Stream until the speaker disconnects, stop_event fires, or `seconds` elapse."""
    player, device = Player(), cable(sd)
    end = time.monotonic() + seconds if seconds else None
    last_data = time.monotonic()
    pending, state = b"", (0, 0)
    with sd.RawOutputStream(samplerate=RATE, blocksize=BLOCK // 2, device=device, channels=1, dtype="int16",
                            callback=player, extra_settings=sd.WasapiSettings(auto_convert=True)) as stream:
        while True:
            if stop_event is not None and stop_event.is_set():
                break
            if end is not None and time.monotonic() >= end:
                break
            if not stream.active:
                raise RuntimeError("CABLE Input 已停止")
            try:
                chunk = link.recv(4096)
            except socket.timeout:
                if stop_event is not None and stop_event.is_set():
                    break
                if end is not None and time.monotonic() >= end:
                    break
                if time.monotonic() - last_data > STALL_SECONDS:
                    raise RuntimeError("蓝牙音频链路超时")
                continue
            except OSError:
                if stop_event is not None and stop_event.is_set():
                    break
                raise
            if not chunk:
                if stop_event is not None and stop_event.is_set():
                    break
                raise ConnectionError("蓝牙音频链路已断开")
            pending += chunk
            if len(pending) < PACKET and time.monotonic() - last_data > STALL_SECONDS:
                raise RuntimeError("蓝牙音频包不完整")
            while len(pending) >= PACKET:
                last_data = time.monotonic()
                block, state = adpcm2lin(pending[:PACKET], state)
                pending = pending[PACKET:]
                player.queue.append(block)
                if on_block:
                    on_block(block)
    return player.underruns


def session(on_block=None, seconds=None, address=None):
    """Stream until the speaker disconnects (or for `seconds`). Returns the underrun count."""
    address = address or speaker()
    with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as link:
        link.settimeout(10)
        link.connect((address, CHANNEL))
        link.sendall(struct.pack(">q", int(time.time())))
        link.settimeout(0.5)
        return stream_audio(link, on_block, seconds)


class StreamSession(threading.Thread):
    def __init__(self, address=None):
        super().__init__(name="lx04-stream", daemon=True)
        self.address = address
        self.stop_event = threading.Event()
        self.error = None
        self._link = None
        self._lock = threading.Lock()

    def run(self):
        try:
            if self.stop_event.is_set():
                return
            address = self.address or speaker()
            with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as link:
                with self._lock:
                    if self.stop_event.is_set():
                        return
                    self._link = link
                link.settimeout(10)
                link.connect((address, CHANNEL))
                link.sendall(struct.pack(">q", int(time.time())))
                link.settimeout(0.5)
                if not self.stop_event.is_set():
                    stream_audio(link, stop_event=self.stop_event)
        except Exception as error:
            if not self.stop_event.is_set():
                self.error = error
                report(error)
        finally:
            self.stop_event.set()
            with self._lock:
                self._link = None

    def stop(self):
        self.stop_event.set()
        with self._lock:
            link, self._link = self._link, None
        if link is not None:
            try:
                link.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass  # connect may still be in progress
            try:
                link.close()
            except OSError:
                pass


def _check_storage():
    try:
        with tempfile.NamedTemporaryFile(dir=APP_DIR), open(LOG_FILE, "a", encoding="utf-8"):
            pass
    except OSError as error:
        raise RuntimeError("桥接程序目录或日志不可写，请检查权限 %s" % APP_DIR) from error


def _log(message, error=False):
    line = time.strftime("%Y-%m-%d %H:%M:%S ") + str(message)
    console = sys.stderr if error else sys.stdout
    if console:
        try:
            print(line, file=console, flush=True)
        except (OSError, ValueError):
            pass
    with LOG_LOCK:
        try:
            os.makedirs(APP_DIR, exist_ok=True)
            if error:
                try:
                    with open(LAST_ERROR, "w", encoding="utf-8", errors="replace") as f:
                        f.write(line)
                except OSError:
                    pass
            try:
                if os.path.getsize(LOG_FILE) >= 256 * 1024:
                    os.replace(LOG_FILE, LOG_FILE + ".old")
            except OSError:
                pass  # first write or a log viewer temporarily blocking rotation
            with open(LOG_FILE, "a", encoding="utf-8", errors="replace") as f:
                f.write(line + "\n")
        except OSError:
            pass


def event(message):
    _log(message)


def report(error):
    _log(error, error=True)


def resolve_adb(explicit=None):
    if explicit:
        return explicit
    candidates = [os.environ.get("LX04_ADB"), shutil.which("adb")]
    local = os.environ.get("LOCALAPPDATA", "")
    if local:
        candidates += [
            os.path.join(local, "Android", "Sdk", "platform-tools", "adb.exe"),
            os.path.join(local, "AndroidTools", "platform-tools", "adb.exe"),
        ]
    for candidate in candidates:
        if not candidate:
            continue
        if os.path.isfile(candidate):
            return candidate
        found = shutil.which(candidate)
        if found:
            return found
    return "adb"


def _valid_peer_ip(address):
    try:
        ip = ipaddress.ip_address(address)
    except ValueError:
        return False
    return ip.version == 4 and 0 < ip.packed[0] < 224


class UdpControl:
    """Only PING is broadcast. Pin a validated peer for the full ON/OFF interval."""

    def __init__(self, port=CONTROL_PORT, timeout=0.45, attempts=3, targets=None):
        if not 1 <= int(port) <= 65535:
            raise ValueError("invalid control port")
        self.port = int(port)
        self.timeout = max(0.05, float(timeout))
        self.attempts = max(1, int(attempts))
        self._fixed_targets = list(targets) if targets is not None else None
        self._lock = threading.Lock()
        self._pinned = None
        self.pending = False
        self._peer_file = PEER_FILE if self.port == CONTROL_PORT else os.path.join(
            os.path.dirname(PEER_FILE), "control-peer-%d.txt" % self.port)
        self._peer = self._load_peer() if self._fixed_targets is None else None

    def _load_peer(self):
        try:
            with open(self._peer_file, "r", encoding="utf-8") as f:
                ip = f.read(64).strip()
        except (OSError, UnicodeError):
            return None
        return ip if _valid_peer_ip(ip) else None

    def _learn_peer(self, ip):
        if self._fixed_targets is not None or not _valid_peer_ip(ip) or ip == self._peer:
            return
        self._peer = ip
        try:
            os.makedirs(os.path.dirname(self._peer_file), exist_ok=True)
            temp = "%s.%d.%d.tmp" % (self._peer_file, os.getpid(), threading.get_ident())
            with open(temp, "w", encoding="utf-8") as f:
                f.write(ip + "\n")
            os.replace(temp, self._peer_file)
        except OSError:
            report("无法写入地址缓存 %s" % self._peer_file)

    def connect(self):
        return True

    @staticmethod
    def _socket(broadcast=False):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            if broadcast:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            # A stale unicast peer or a closed previous socket can cause ICMP port unreachable;
            # do not let Windows turn that into WSAECONNRESET on the next recvfrom().
            if hasattr(socket, "SIO_UDP_CONNRESET"):
                try:
                    sock.ioctl(socket.SIO_UDP_CONNRESET, False)
                except (OSError, ValueError):
                    pass
            sock.bind(("", 0))
        except Exception:
            sock.close()
            raise
        return sock

    def _roundtrip(self, action, targets, discovery=False, attempts=None):
        seq = int.from_bytes(os.urandom(4), "big")
        nonce = os.urandom(8)
        packet = control_request(action, seq, nonce)
        found = None
        with self._socket(discovery) as sock:
            for _ in range(attempts or self.attempts):
                for target in targets:
                    try:
                        sock.sendto(packet, (target, self.port))
                        if action == CONTROL_ON:
                            self.pending = True
                    except OSError:
                        continue
                deadline = time.monotonic() + self.timeout
                while (remaining := deadline - time.monotonic()) > 0:
                    sock.settimeout(remaining)
                    try:
                        reply, (ip, port) = sock.recvfrom(128)
                    except socket.timeout:
                        break
                    except OSError:
                        time.sleep(min(.02, remaining))
                        continue
                    if (port != self.port or not _valid_peer_ip(ip)
                            or not verify_control_ack(reply, action, seq, nonce)):
                        continue
                    if not discovery:
                        if ip == targets[0]:
                            return ip
                        continue
                    if found and found != ip:
                        raise OSError("多台 LX04 应答，拒绝切换")
                    if not found:
                        found = ip
                        deadline = time.monotonic() + min(.18, self.timeout)
                if found:
                    return found
        return None

    def _discover(self):
        if self._fixed_targets is not None:
            return self._roundtrip(CONTROL_PING, self._fixed_targets)
        if self._peer and self._roundtrip(CONTROL_PING, [self._peer], attempts=1):
            return self._peer
        peer = self._roundtrip(CONTROL_PING, interface_broadcasts(), discovery=True)
        if peer:
            self._learn_peer(peer)
        return peer

    def _exchange(self, action, name):
        with self._lock:
            try:
                if action == CONTROL_PING:
                    ip = self._discover()
                else:
                    ip = (self._pinned or self._peer) if action == CONTROL_OFF else None
                    if not ip:
                        ip = self._fixed_targets[0] if self._fixed_targets else self._discover()
                    if ip:
                        if action == CONTROL_ON:
                            self._pinned = ip
                        ip = self._roundtrip(action, [ip])
                        if ip and action == CONTROL_OFF:
                            self._pinned = None
                if ip:
                    if action != CONTROL_PING:
                        self.pending = action == CONTROL_ON
                    event("%s (udp %s ack)" % (name, ip))
                    return True
                report("udp %s: 未收到匹配的设备响应（端口 %d）" % (name, self.port))
            except OSError as error:
                report("udp %s: %s" % (name, error))
            return False

    def send(self, on, lease=None):
        with _mic_operation(self, lease):
            if on and self.pending and not self._exchange(CONTROL_OFF, "MIC_OFF"):
                return False
            ok = self._exchange(CONTROL_ON if on else CONTROL_OFF, "MIC_ON" if on else "MIC_OFF")
            if on and not ok:
                if self.pending:
                    self._exchange(CONTROL_OFF, "MIC_OFF")
                else:
                    self._pinned = None
            return ok

    def forget_expired_peer(self):
        with self._lock:
            self._pinned = self._peer = None
            self.pending = False

    def probe(self):
        return self._exchange(CONTROL_PING, "PING")


class AdbControl:
    def __init__(self, adb, serial):
        self.adb = adb
        self.pending = False
        self.serial = serial
        self.creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)

    def _run(self, args, timeout=8):
        return subprocess.run([self.adb] + args, capture_output=True, text=True, timeout=timeout,
                              encoding="utf-8", errors="replace", creationflags=self.creationflags)

    def connect(self):
        if ":" not in self.serial:
            return False
        try:
            result = self._run(["connect", self.serial], timeout=8)
            out = ((result.stdout or "") + (result.stderr or "")).strip()
            ok = result.returncode == 0 and re.search(r"(?im)^(?:already )?connected to ", out) is not None
            (event if ok else report)("adb connect (exit %s): %s" % (result.returncode, out.replace("\n", " | ")))
            return ok
        except Exception as error:
            report("adb connect: %s" % error)
            return False

    def send(self, on, lease=None):
        with _mic_operation(self, lease):
            if on and self.pending and not self._send(False):
                return False
            ok = self._send(on)
            if on and not ok and self.pending:
                self._send(False)
            return ok

    def _send(self, on):
        action = "MIC_ON" if on else "MIC_OFF"
        command = ["-s", self.serial, "shell", "am", "broadcast", "-n", "com.lx04.mic/.ControlReceiver",
                   "-a", "com.lx04.mic.action." + action]
        for attempt in range(2):
            try:
                result = self._run(command)
                if on:
                    self.pending = True
                out = ((result.stdout or "") + (result.stderr or "")).strip()
                ok = (result.returncode == 0 and re.search(r"(?m)^Broadcast completed: result=0(?:,|$)", out)
                      and not re.search(r"(?i)exception|permission denial|error:", out))
                (event if ok else report)("adb %s (exit %s): %s" %
                                          (action, result.returncode, out.replace("\n", " | ")))
                if ok:
                    self.pending = on
                    return True
            except FileNotFoundError as error:
                report("adb %s: %s" % (action, error))
                return False
            except Exception as error:
                report("adb %s: %s" % (action, error))
                if on:
                    self.pending = True
                    return False
            except BaseException:
                if on:
                    self.pending = True
                raise
            if attempt == 0:
                self.connect()
        return False


class Switcher:
    """Debounced PC-mic-active -> adb MIC_ON/MIC_OFF and RFCOMM session state machine."""

    def __init__(self, adb, debounce=1.2, retry=3.0, no_audio=False):
        self.adb = adb
        self.debounce = debounce
        self.retry = retry
        self.no_audio = no_audio
        self.active = False
        self.device_on = False
        self.session = None
        self.busy_since = None
        self.idle_since = None
        self.retry_at = 0.0
        self.activations = 0
        self.deactivations = 0
        self.unknown_since = None
        self._lock = threading.Lock()
        self._stopped = threading.Event()
        self._owns_lease = _claim_for_control(adb)
        self._lease = None
        self._off_deadline = None
        self._off_failures = 0
        self._cleaning = False
        if isinstance(adb, (UdpControl, AdbControl)):
            # Only this Switcher may use its lease across threads.
            global _owner_thread
            self._lease = _owner_token
            _owner_thread = None

    def _send(self, on):
        if self._lease is None:
            return self.adb.send(on)
        return self.adb.send(on, lease=self._lease)

    def _retry_off(self, now):
        delay = max(.25, self.retry) * (2 ** min(self._off_failures, 6))
        self._off_failures += 1
        self.retry_at = now + min(delay, max(30, self.retry))
        if isinstance(self.adb, UdpControl):
            if self._off_deadline is None:
                self._off_deadline = now + 25
            self.retry_at = min(self.retry_at, self._off_deadline)

    def _expired(self, now):
        if self._off_deadline is None or now < self._off_deadline:
            return False
        report("MIC_OFF 连续 25 秒未确认，停止重发，下次占用重新发现设备")
        self.adb.forget_expired_peer()
        self._off_deadline = None
        self._off_failures = 0
        self.device_on = False
        self.busy_since = None
        return True

    def _activate(self, now):
        started = time.monotonic()
        try:
            address = None if self.no_audio else _audio_target()
        except Exception as error:
            report(error)
            self.retry_at = now + self.retry
            return
        self.device_on = True
        try:
            ok = self._send(True)
        finally:
            if isinstance(self.adb, (UdpControl, AdbControl)):
                self.device_on = self.adb.pending
        if not ok:
            elapsed = time.monotonic() - started
            if self.device_on and isinstance(self.adb, (UdpControl, AdbControl)):
                self._retry_off(now + elapsed)
            else:
                self.device_on = False
                self.retry_at = now + elapsed + self.retry
            return
        self.device_on = True
        if self._stopped.is_set():
            return  # shutdown is waiting for the lock and will send OFF
        self.active = True
        self.activations += 1
        event("mic_on")
        if not self.no_audio:
            try:
                session = StreamSession(address)
                session.start()
                self.session = session
            except Exception as error:
                report(error)
                self._deactivate(now, "stream start failed", retry=True)

    def _deactivate(self, now, reason, retry=False):
        started = time.monotonic()
        if self.session is not None:
            self.session.stop()  # wake recv before a possibly slow adb command
        if self.device_on and not self._expired(now):
            self.device_on = not self._send(False)
            if not self.device_on:
                self._off_deadline = None
                self._off_failures = 0
        if self.session is not None:
            self.session.join(timeout=2.0)
            if not self.session.is_alive():
                self.session = None
        if self.active:
            self.deactivations += 1
        self.active = False
        self.busy_since = self.idle_since = None
        if self.device_on:
            self._retry_off(now + time.monotonic() - started)
        elif retry:
            self.retry_at = now + (time.monotonic() - started) + self.retry
        event("mic_off (%s)%s" % (reason, " pending" if self.device_on else ""))

    def update(self, busy, now):
        with self._lock:
            if self._stopped.is_set():
                return
            if self.session is not None and not self.session.is_alive():
                error = self.session.error
                self.session = None
                if self.active:
                    self._deactivate(now, "link error: %s" % error if error else "link closed", retry=True)
            if self.device_on and not self.active:
                if not self._expired(now) and now >= self.retry_at:
                    self._deactivate(now, "retry OFF")
                return
            if busy is None:
                self.busy_since = self.idle_since = None
                if self.unknown_since is None:
                    self.unknown_since = now
                if self.active and now - self.unknown_since >= STALL_SECONDS:
                    self._deactivate(now, "monitor unavailable")
                return
            self.unknown_since = None
            if busy:
                self.idle_since = None
                if not self.active:
                    if self.busy_since is None:
                        self.busy_since = now
                    if (now - self.busy_since >= self.debounce and now >= self.retry_at
                            and self.session is None):  # old stream must finish PortAudio cleanup first
                        self._activate(now)
            else:
                self.busy_since = None
                if self.active:
                    if self.idle_since is None:
                        self.idle_since = now
                    if now - self.idle_since >= self.debounce:
                        self._deactivate(now, "idle")

    def _finish_cleanup(self, session):
        session.join()
        with self._lock:
            self.session = None
            self._cleaning = False
            if self._owns_lease:
                release_daemon_lock()
                self._owns_lease = False

    def shutdown(self):
        self._stopped.set()
        with self._lock:
            if self._cleaning:
                return False
            if self.active or self.device_on or self.session is not None:
                self._deactivate(time.monotonic(), "shutdown")
            if self.session is not None:
                self._cleaning = True
                event("音频线程仍在清理，继续保留所有权")
                self._cleanup = threading.Thread(target=self._finish_cleanup, args=(self.session,), daemon=False)
                self._cleanup.start()
                return False
            if self._owns_lease:
                release_daemon_lock()
                self._owns_lease = False
            return True


class _GUID(ctypes.Structure):
    _fields_ = [("Data1", wintypes.DWORD), ("Data2", wintypes.WORD),
                ("Data3", wintypes.WORD), ("Data4", ctypes.c_ubyte * 8)]

    @classmethod
    def parse(cls, text):
        parts = text.strip("{}").split("-")
        guid = cls(int(parts[0], 16), int(parts[1], 16), int(parts[2], 16))
        for i, byte in enumerate(bytes.fromhex(parts[3] + parts[4])):
            guid.Data4[i] = byte
        return guid


class WindowsMicMonitor:
    """Detects an active non-system capture session on the default Windows recording endpoint."""

    CLSID_ENUM = _GUID.parse("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
    IID_ENUM = _GUID.parse("{A95664D2-9614-4F35-A746-DE8DB63617E6}")
    IID_MGR = _GUID.parse("{77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F}")
    IID_CTL2 = _GUID.parse("{BFB7FF88-7239-4FC9-8FA2-07C950BE9C6D}")

    def __init__(self):
        self.ole32 = ctypes.WinDLL("ole32")
        self.ole32.CoInitializeEx.argtypes = [c_void_p, wintypes.DWORD]
        self.ole32.CoInitializeEx.restype = c_long
        self.ole32.CoUninitialize.argtypes = []
        self.ole32.CoUninitialize.restype = None
        self.ole32.CoCreateInstance.argtypes = [c_void_p, c_void_p, wintypes.DWORD, c_void_p,
                                                POINTER(c_void_p)]
        self.ole32.CoCreateInstance.restype = c_long

    @staticmethod
    def _call(ptr, index, restype, argtypes, *args):
        vtbl = ctypes.cast(ptr, POINTER(POINTER(c_void_p))).contents
        return ctypes.WINFUNCTYPE(restype, c_void_p, *argtypes)(vtbl[index])(ptr, *args)

    @classmethod
    def _release(cls, ptr):
        if ptr is not None and ptr.value:
            cls._call(ptr, 2, ctypes.c_ulong, [])

    @staticmethod
    def _check(hr, name):
        if hr < 0:
            raise RuntimeError("%s failed: 0x%08X" % (name, hr & 0xffffffff))

    @contextmanager
    def _interface(self, ptr, index, name, types=(), *args):
        result = c_void_p()
        hr = self._call(ptr, index, c_long, [*types, POINTER(c_void_p)], *args, byref(result))
        self._check(hr, name)
        if not result.value:
            raise RuntimeError("%s returned NULL" % name)
        try:
            yield result
        finally:
            self._release(result)

    def _session_busy(self, control):
        state = c_int()
        self._check(self._call(control, 3, c_long, [POINTER(c_int)], byref(state)), "GetState")
        if state.value != 1:  # AudioSessionStateActive
            return False
        with self._interface(control, 0, "IAudioSessionControl2", [POINTER(_GUID)], byref(self.IID_CTL2)) as ctl:
            system = self._call(ctl, 15, c_long, [])
            self._check(system, "IsSystemSoundsSession")
            if system != 1:  # S_OK is a system sound, S_FALSE is an application
                return False
            pid = wintypes.DWORD()
            self._check(self._call(ctl, 14, c_long, [POINTER(wintypes.DWORD)], byref(pid)), "GetProcessId")
            return pid.value not in (0, os.getpid())

    def _endpoint_busy(self, device):
        with self._interface(device, 3, "Activate", [POINTER(_GUID), wintypes.DWORD, c_void_p],
                             byref(self.IID_MGR), 23, None) as manager:
            with self._interface(manager, 5, "GetSessionEnumerator") as sessions:
                count = c_int()
                self._check(self._call(sessions, 3, c_long, [POINTER(c_int)], byref(count)), "GetCount")
                failure = None
                for i in range(count.value):
                    try:
                        with self._interface(sessions, 4, "GetSession", [c_int], i) as control:
                            if self._session_busy(control):
                                return True
                    except RuntimeError as error:
                        failure = error  # a disappearing session must not mask a later active one
                if failure:
                    raise failure
                return False

    def busy(self):
        ole32 = self.ole32
        hr_init = ole32.CoInitializeEx(None, 0)
        # An existing STA can be used, but its owner must balance CoUninitialize.
        if hr_init & 0xffffffff != 0x80010106:  # RPC_E_CHANGED_MODE
            self._check(hr_init, "CoInitializeEx")
        enum = c_void_p()
        try:
            hr = ole32.CoCreateInstance(byref(self.CLSID_ENUM), None, 23, byref(self.IID_ENUM), byref(enum))
            self._check(hr, "CoCreateInstance")
            if not enum.value:
                raise RuntimeError("CoCreateInstance returned NULL")
            failure = None
            for role in (0, 1, 2):  # eConsole, eMultimedia, eCommunications
                device = c_void_p()
                try:
                    hr = self._call(enum, 4, c_long, [c_int, c_int, POINTER(c_void_p)], 1, role, byref(device))
                    if hr & 0xffffffff == 0x80070490:  # E_NOTFOUND: no default endpoint for this role
                        continue
                    self._check(hr, "GetDefaultAudioEndpoint")
                    if not device.value:
                        raise RuntimeError("GetDefaultAudioEndpoint returned NULL")
                    if self._endpoint_busy(device):
                        return True
                except RuntimeError as error:
                    failure = error
                finally:
                    self._release(device)
            if failure:
                raise failure
            return False
        finally:
            try:
                self._release(enum)
            finally:
                if hr_init >= 0:
                    ole32.CoUninitialize()


def check_local():
    p, out = Player(), bytearray(4)
    p(out)
    assert out == bytes(4) and p.underruns == 0
    p.queue.extend([b"abcd"] * START_BLOCKS)
    for _ in range(START_BLOCKS):
        p(out)
        assert out == b"abcd"
    p(out)
    assert out == bytes(4) and p.underruns == 1

    silence, state = adpcm2lin(b"\x00" * PACKET, (0, 0))
    assert len(silence) == BLOCK and silence == bytes(BLOCK) and state == (0, 0)
    decoded, _ = adpcm2lin(b"\x40" + b"\x00" * (PACKET - 1), (0, 0))
    prefix = list(array.array("h", decoded[:12]))
    assert prefix == [7, 8, 9, 9, 9, 9], prefix
    loud, state = adpcm2lin(bytes([0x77]) * PACKET, (0, 0))
    assert len(loud) == BLOCK and state != (0, 0) and max(array.array("h", loud)) > 1000
    print("player and ADPCM ok")

    nonce = bytes.fromhex("0011223344556677")
    request = control_request(CONTROL_ON, 0x12345678, nonce)
    assert request.hex().upper() == (
        "4C5830344D494331011234567800112233445566779E3097483160C97D07F771AB7E998207")
    assert parse_control_request(request) == (CONTROL_ON, 0x12345678, nonce)
    tampered = bytearray(request)
    tampered[20] ^= 1
    assert parse_control_request(bytes(tampered)) is None
    assert parse_control_request(request[:-1]) is None
    off = control_request(CONTROL_OFF, 0x01020304, bytes.fromhex("a1b2c3d4e5f60718"))
    assert off.hex().upper() == (
        "4C5830344D4943310201020304A1B2C3D4E5F6071872A6893C0FE564C00F0D5AA06851E45A")
    ack = control_ack(CONTROL_ON, 0x12345678, nonce, 0)
    assert ack.hex().upper() == (
        "4C5830344D4943318112345678001122334455667700770295F9D17E400A6BB3BF6C2BD70C09")
    assert verify_control_ack(ack, CONTROL_ON, 0x12345678, nonce)
    bad_ack = bytearray(ack)
    bad_ack[21] = 1
    assert not verify_control_ack(bytes(bad_ack), CONTROL_ON, 0x12345678, nonce)
    assert not verify_control_ack(ack, CONTROL_ON, 1, nonce)
    assert "255.255.255.255" in interface_broadcasts()
    print("broadcast control protocol ok")

    if sys.platform == "win32":
        monitor = WindowsMicMonitor()
        busy = monitor.busy()
        assert isinstance(busy, bool)
        print("Core Audio monitor ok, busy=%s" % busy)
    else:
        print("Core Audio monitor skipped (not Windows)")

    class _FakeAdb:
        def __init__(self):
            self.sent = []

        def send(self, on):
            self.sent.append(on)
            return True

    fake = _FakeAdb()
    switcher = Switcher(fake, debounce=1.0, retry=2.0, no_audio=True)
    switcher.update(True, 0.0)
    switcher.update(True, 1.1)
    assert switcher.active and fake.sent == [True]
    switcher.update(False, 2.0)
    switcher.update(False, 3.2)
    assert not switcher.active and fake.sent == [True, False]
    print("switcher debounce ok")
    print("local check passed")


def check(control):
    with _mic_operation(control):
        _check_hardware(control)


def _check_hardware(control):
    check_local()
    address = _audio_target()
    peaks, times = [], []
    started = time.monotonic()
    try:
        if not control.send(True):
            raise RuntimeError("没有成功发送 MIC_ON")
        underruns = session(lambda b: (peaks.append(max(map(abs, array.array("h", b)))),
                                       times.append(time.monotonic())), 15, address)
    finally:
        off_failed = (not isinstance(control, (UdpControl, AdbControl)) or control.pending) and not control.send(False)
        if off_failed:
            report("自检结束时 MIC_OFF 失败")
    if off_failed:
        raise RuntimeError("没有成功发送 MIC_OFF")
    assert len(peaks) > 50, f"采集太短：{len(peaks) / 25:.1f} 秒"
    assert max(peaks) > 20, "录到的是静音"
    gaps = [b - a for a, b in zip(times, times[1:])]
    print(f"OK：首包 {times[0] - started:.1f} 秒，音频 {len(peaks) / 25:.1f} 秒 / 实际 {times[-1] - times[0]:.1f} 秒，"
          f"峰值 {max(peaks)}，最大间隔 {max(gaps) * 1000:.0f} ms，断续 {underruns} 次")


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description="LX04 按需蓝牙麦克风（电脑端）")
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--check", action="store_true", help="完整硬件自检（需配对音箱和 VB-CABLE）")
    operation.add_argument("--check-local", action="store_true", help="本地自检（ADPCM、Core Audio 与广播协议）")
    operation.add_argument("--ping", action="store_true", help="通过 UDP 广播探测 LX04（不切换麦克风）")
    parser.add_argument("--transport", choices=("udp", "adb"), default="udp",
                        help="控制通道：默认 udp 广播（无需 adb/IP）；adb 仅作兼容调试")
    operation.add_argument("--mic", choices=("on", "off"), help="手动向设备发送一次 MIC_ON / MIC_OFF")
    operation.add_argument("--simulate-busy", type=float, metavar="SECONDS", help="模拟麦克风占用指定秒数")
    parser.add_argument("--no-audio", action="store_true", help="仅切换麦克风状态，不建立蓝牙音频流")
    parser.add_argument("--serial", default=DEFAULT_SERIAL, help="仅 --transport adb 使用：adb 设备地址，默认 %s" % DEFAULT_SERIAL)
    parser.add_argument("--adb", default=None, help="仅 --transport adb 使用：adb 可执行文件路径")
    parser.add_argument("--debounce", type=float, default=1.2, help="占用/释放防抖秒数")
    parser.add_argument("--retry", type=float, default=3.0, help="蓝牙链路失败后的重试间隔")
    parser.add_argument("--poll", type=float, default=0.2, help="检测轮询间隔")
    args = parser.parse_args(argv)
    if args.check and args.no_audio:
        parser.error("--check 需要音频，--no-audio 用于自动或模拟模式")
    if args.ping and args.transport == "adb":
        parser.error("--ping 仅支持 UDP 广播控制")
    for name in ("poll", "debounce", "retry", "simulate_busy"):
        value = getattr(args, name)
        if value is not None and (not math.isfinite(value) or value < 0 or name == "poll" and value == 0):
            parser.error("invalid --" + name.replace("_", "-"))
    return args


def make_control(args):
    if args.transport == "adb":
        return AdbControl(resolve_adb(args.adb), args.serial)
    return UdpControl()


def main(argv=None):
    args = parse_args(argv)
    if args.check_local:
        check_local()
        return
    if args.mic != "off":
        _check_storage()
    control = make_control(args)
    if args.ping:
        if not isinstance(control, UdpControl):
            raise RuntimeError("--ping 仅支持 UDP 广播控制")
        ok = control.probe()
        print("OK" if ok else "FAILED")
        if not ok:
            raise SystemExit(1)
        return
    if not acquire_daemon_lock():
        if args.check or args.mic or args.simulate_busy is not None:
            raise RuntimeError("桥接服务或其他麦克风操作正在运行，已拒绝抢占")
        event("another bridge instance already running; exit")
        return
    try:
        _run_owned(args, control)
    finally:
        release_daemon_lock()


def _run_owned(args, control):
    if args.check:
        check(control)
        return
    if args.mic:
        control.connect()
        try:
            ok = control.send(args.mic == "on")
        except BaseException:
            if args.mic == "on" and control.pending:
                control.send(False)
            raise
        if not ok and args.mic == "on" and control.pending and not control.send(False):
            report("MIC_ON 结果不明，补偿 MIC_OFF 未确认")
        print("OK" if ok else "FAILED")
        if not ok:
            raise SystemExit(1)
        return

    if isinstance(control, UdpControl):
        event("start auto mode control=udp port=%d no_audio=%s" % (control.port, args.no_audio))
    else:
        event("start auto mode control=adb path=%s serial=%s no_audio=%s" % (control.adb, control.serial, args.no_audio))
    control.connect()
    switcher = Switcher(control, args.debounce, args.retry, args.no_audio)
    try:
        if args.simulate_busy is not None:
            start = time.monotonic()
            end = start + max(0.0, args.simulate_busy)
            while True:
                now = time.monotonic()
                switcher.update(now < end, now)
                if now >= end and not switcher.active and not switcher.device_on:
                    break
                if now > end + args.debounce + 15:
                    raise RuntimeError("模拟切换未在预期时间内结束")
                time.sleep(args.poll)
            print("simulation done: mic_on=%d mic_off=%d" % (switcher.activations, switcher.deactivations))
            if switcher.activations == 0:
                raise RuntimeError("没有成功发送 MIC_ON")
        else:
            monitor = WindowsMicMonitor()
            last_error = 0.0
            while True:
                try:
                    busy = monitor.busy()
                except Exception as error:
                    busy = None
                    now = time.monotonic()
                    if now - last_error >= 5:
                        last_error = now
                        report(error)
                switcher.update(busy, time.monotonic())
                time.sleep(args.poll)
    except KeyboardInterrupt:
        pass
    finally:
        if not switcher.shutdown():
            switcher._cleanup.join()  # main holds the outer lease until cleanup completes


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        report(error)
        raise
