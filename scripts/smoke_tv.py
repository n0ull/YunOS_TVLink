"""A bounded loopback peer for smoke tests, using the repository's wire constants."""

import base64
from collections import Counter
import json
from pathlib import Path
import re
import socket
import struct
import threading
import time
from types import SimpleNamespace


ROOT = Path(__file__).resolve().parents[1]
SID = -(2**31)
KEY = 4242
MODULE_ID = 7
# Only the TV sends this notification (docs/re/02-remote-control.md).
PROTO_CURRENTAPP = 274
PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="
)


def constants(relative):
    source = (ROOT / relative).read_text(encoding="utf-8")
    values = {}
    for name, literal in re.findall(r"const\s+val\s+(\w+)\s*=\s*(-?(?:0x[\da-fA-F]+|[\d_]+))\b", source):
        if name in values:
            raise ValueError(f"Duplicate wire constant: {name}")
        values[name] = int(literal.replace("_", ""), 0)
    return SimpleNamespace(**values)


def string_constant(relative, pattern):
    matches = re.findall(pattern, (ROOT / relative).read_text(encoding="utf-8"))
    if len(matches) != 1:
        raise ValueError(f"Expected one wire string in {relative}: {pattern}")
    return matches[0]


IDC = constants("core/protocol/src/commonMain/kotlin/app/tvlink/protocol/IdcCodec.kt")
IB = constants("core/protocol/src/commonMain/kotlin/app/tvlink/protocol/IbCodec.kt")
RPM_SOURCE = "core/application/src/commonMain/kotlin/app/tvlink/app/RpmCodec.kt"
RPM = constants(RPM_SOURCE)
MODULE_NAME = string_constant(RPM_SOURCE, r'ModuleKey\(name = "([^"\n]+)"')
WAKE_ACTION = string_constant(RPM_SOURCE, r'const val WAKE_ACTION = "([^"\n]+)"')
SCREENSHOT_MIN_RCS_VERSION = int(
    string_constant(
        "core/application/src/commonMain/kotlin/app/tvlink/app/ScreenshotService.kt",
        r"SCREENSHOT_MIN_RCS_VERSION\s*=\s*([\d_]+)",
    ).replace("_", "")
)


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False).encode("utf-8")


def lp(value):
    data = value.encode("utf-8") if isinstance(value, str) else value
    return struct.pack(">i", len(data)) + data


def split_lp(body):
    if len(body) < 4:
        raise ValueError("Missing length prefix")
    size = struct.unpack(">i", body[:4])[0]
    if size < 0 or size > len(body) - 4:
        raise ValueError("Invalid length prefix")
    return body[4:4 + size], body[4 + size:]


def signed(value):
    return (value + 2**31) % 2**32 - 2**31


class SmokeTv:
    def __init__(self, idc_port=0, ib_port=0, *, module_delay=0, log=None):
        self.idc_port = idc_port
        self.ib_port = ib_port
        self.module_delay = module_delay
        self.log = log
        self._facts = Counter()
        self._errors = []
        self._lock = threading.RLock()
        self._stopping = threading.Event()
        self._listeners = []
        self._clients = set()
        self._threads = []
        self._slots = threading.BoundedSemaphore(8)

    @property
    def facts(self):
        with self._lock:
            return self._facts.copy()

    @property
    def errors(self):
        with self._lock:
            return list(self._errors)

    def __enter__(self):
        try:
            for name, handler in [("idc", self._idc), ("ib", self._ib)]:
                listener = socket.socket()
                self._listeners.append(listener)
                if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                    listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                else:
                    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                listener.bind(("127.0.0.1", getattr(self, name + "_port")))
                listener.listen(4)
                listener.settimeout(0.2)
                setattr(self, name + "_port", listener.getsockname()[1])
                self._spawn(self._accept, listener, handler)
            return self
        except BaseException:
            self.close()
            raise

    def __exit__(self, *ignored):
        self.close()

    def _record(self, event):
        with self._lock:
            self._facts[event] += 1
            if self.log:
                self.log.write(json.dumps({"event": event, "count": self._facts[event]}) + "\n")
                self.log.flush()

    def _spawn(self, target, *arguments):
        with self._lock:
            if self._stopping.is_set():
                return
            thread = threading.Thread(target=target, args=arguments, daemon=True)
            self._threads = [item for item in self._threads if item.is_alive()]
            self._threads.append(thread)
            thread.start()

    def _accept(self, listener, handler):
        while not self._stopping.is_set():
            try:
                peer, _ = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            if not self._slots.acquire(blocking=False):
                peer.close()
                continue
            peer.settimeout(0.2)
            with self._lock:
                if not self._stopping.is_set():
                    self._clients.add(peer)
                    self._spawn(self._serve, peer, handler)
                    continue
            peer.close()
            self._slots.release()
            return

    def _serve(self, peer, handler):
        try:
            handler(peer)
        except EOFError:
            pass
        except Exception as error:
            if not self._stopping.is_set():
                with self._lock:
                    if len(self._errors) < 16:
                        self._errors.append(f"{type(error).__name__}: {error}")
                self._record("peer_error")
        finally:
            peer.close()
            with self._lock:
                self._clients.discard(peer)
            self._slots.release()

    def _read(self, peer, size):
        data = bytearray()
        while len(data) < size:
            if self._stopping.is_set():
                raise EOFError()
            try:
                part = peer.recv(size - len(data))
            except socket.timeout:
                continue
            if not part:
                raise EOFError()
            data.extend(part)
        return bytes(data)

    def _idc(self, peer):
        write_lock = threading.Lock()
        state = {"announced": False, "open": False}
        properties = {
            "ro.product.model": "Local fixture",
            "ro.product.brand": "TVLink",
            "ro.product.manufacturer": "Example",
            "ro.build.version.release": "4.4.4",
            "ro.build.display.id": "smoke-1",
            "ro.product.name": "smoke",
        }
        apps = {
            "com.example.alpha": {"packageName": "com.example.alpha", "appName": "示例 {应用}", "versionCode": 1},
            "com.example.beta": {"packageName": "com.example.beta", "appName": "第二个应用", "versionCode": 2},
        }

        def send(kind, body):
            frame = struct.pack(">iiii", IDC.MAGIC, KEY, kind, IDC.HEADER_LEN + len(body)) + body
            with write_lock:
                peer.sendall(frame)

        def rpm(kind, request, body):
            payload = struct.pack(">ii", kind, request) + json_bytes(body)
            send(IDC.ID_VCONN_DATA, lp(json_bytes({"mid": MODULE_ID})) + payload)

        def announce():
            if self._stopping.wait(self.module_delay):
                return
            try:
                send(IDC.ID_MODULE_AVAILABILITY, lp(json_bytes({
                    "m_name": MODULE_NAME, "m_id": MODULE_ID, "m_ver": 1, "isOnline": True,
                })))
                self._record("module_online")
            except OSError:
                pass

        while not self._stopping.is_set():
            magic, _, kind, total = struct.unpack(">iiii", self._read(peer, IDC.HEADER_LEN))
            if magic != IDC.MAGIC or not IDC.HEADER_LEN <= total <= 65_536:
                raise ValueError("Invalid IDC frame")
            body = self._read(peer, total - IDC.HEADER_LEN)
            if kind == IDC.ID_LOGIN_REQ:
                info = {"dev_name": "TVLink smoke peer", "dev_model": "Local fixture", "dev_ddhparamkeys": []}
                send(IDC.ID_LOGIN_RESP, struct.pack(">iii", SCREENSHOT_MIN_RCS_VERSION, KEY, 0) + lp(json_bytes(info)))
                self._record("idc_login")
            elif kind == IDC.ID_HEARTBEAT:
                send(kind, body)
            elif kind == IDC.ID_CMD_PACKAGE_INFO_REQ:
                command, params = split_lp(body)
                package, _ = split_lp(params)
                name = json.loads(package)["pkg"]
                self._record("package_info")
                reply = {"pkg": name, "existed": name == "com.yunos.tv.alitvasr"}
                send(IDC.ID_CMD_PACKAGE_INFO_RESP, lp(command) + lp(json_bytes(reply)))
            elif kind == IDC.ID_CMD_SYSPROP_REQ:
                command, params = split_lp(body)
                request, _ = split_lp(params)
                query = json.loads(request)
                if query.get("is_get_prop") is not True:
                    raise ValueError("Only property reads are supported")
                key = query["prop_key"]
                self._record("property")
                reply = {"prop_key": key, "prop_val": properties.get(key, "")}
                send(IDC.ID_CMD_SYSPROP_RESP, lp(command) + lp(json_bytes(reply)))
            elif kind == IDC.ID_CMD_LAUNCH_STH:
                command, _ = split_lp(body)
                if json.loads(command).get("action") != WAKE_ACTION:
                    raise ValueError("Unexpected wake action")
                if not state["announced"]:
                    state["announced"] = True
                    self._spawn(announce)
            elif kind == IDC.ID_VCONN_SYN:
                header, trailing = split_lp(body)
                if trailing or json.loads(header).get("mid") != MODULE_ID:
                    raise ValueError("Invalid module SYN")
                state["open"] = True
                self._record("syn")
            elif kind == IDC.ID_VCONN_DATA:
                header, payload = split_lp(body)
                if not state["open"] or json.loads(header).get("mid") != MODULE_ID or len(payload) < 8:
                    raise ValueError("Module data must follow its SYN")
                message, request = struct.unpack(">ii", payload[:8])
                value = json.loads(payload[8:])
                if message == RPM.SYSTEM_REQUEST:
                    rpm(RPM.SYSTEM_RESPONSE, request, {"uuid": "smoke-only"})
                    self._record("system_info")
                elif message == RPM.LIST_REQUEST:
                    values = list(apps.values())
                    rpm(RPM.LIST_RESPONSE, request, {"apps": values[0] if values else []})
                    rpm(RPM.LIST_RESPONSE, request, {"apps": values[1:], "isFinished": True})
                    self._record("list")
                elif message == RPM.OPEN_REQUEST:
                    rpm(RPM.OPEN_RESPONSE, request, {"packageName": value["packageName"], "result": 0})
                    self._record("open")
                elif message == RPM.UNINSTALL_REQUEST:
                    apps.pop(value["packageName"], None)
                    rpm(RPM.UNINSTALL_RESPONSE, request, {"packageName": value["packageName"], "result": 0})
                elif message == RPM.INSTALL_REQUEST:
                    package = value["packageName"]
                    rpm(RPM.INSTALL_RESPONSE, request, {"packageName": package, "result": 2})
                    apps[package] = {"packageName": package, "appName": "模拟安装", "versionCode": 1}
                    rpm(RPM.INSTALL_STATUS, 0, {"appInfo": {"packageName": package}, "appStatus": 18})
                else:
                    raise ValueError("Unexpected RPM request")
            elif kind == IDC.ID_CMD_SCREENSHOT_REQ:
                command, _ = split_lp(body)
                send(IDC.ID_CMD_SCREENSHOT_RESP, lp(command) + lp(b'{"dummy":0}') + lp(PNG))
            elif kind != IDC.ID_OPCMD_KEY:
                raise ValueError("Unexpected IDC request")

    def _ib(self, peer):
        is_ready = False
        while not self._stopping.is_set():
            magic, size, kind, reserved, checksum = struct.unpack(">iiiii", self._read(peer, 20))
            expected_sid = SID if is_ready else 0
            if magic != IB.MAGIC or not 0 <= size <= 65_536 or checksum != signed((size + reserved) ^ expected_sid):
                raise ValueError("Invalid IB frame/checksum")
            self._read(peer, size)
            response = None
            if kind == IB.REQ_HELLO:
                response = (kind | IB.RSP_MASK, json_bytes({"ver": "3.29", "sid": SID}))
                is_ready = True
                self._record("ib_hello")
            elif kind == IB.REQ_KEEPALIVE:
                response = (kind | IB.RSP_MASK, b"")
            elif kind == IB.REQ_MODULEINFO:
                response = (PROTO_CURRENTAPP, json_bytes({"cur_app": "tvlink.smoke"}))
            if response is not None:
                kind, body = response
                peer.sendall(struct.pack(">iiiii", IB.MAGIC, len(body), kind, 0, 0) + body)

    def close(self):
        self._stopping.set()
        with self._lock:
            sockets = list(self._listeners) + list(self._clients)
        for peer in sockets:
            try:
                peer.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            peer.close()
        deadline = time.monotonic() + 3
        with self._lock:
            threads = list(self._threads)
        for thread in threads:
            thread.join(max(0, deadline - time.monotonic()))
        if any(thread.is_alive() for thread in threads):
            raise RuntimeError("Loopback fixture has not stopped")
