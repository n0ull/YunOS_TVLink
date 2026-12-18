import json
import socket
import struct
import time
import unittest
import zlib

from scripts.smoke_tv import IB, IDC, MODULE_ID, PNG, RPM, SID, SmokeTv, json_bytes, lp


def read_exact(peer, size):
    result = b""
    while len(result) < size:
        part = peer.recv(size - len(result))
        if not part:
            raise EOFError()
        result += part
    return result


class SmokePeerTest(unittest.TestCase):
    def test_screenshot_has_valid_png_chunks_and_pixels(self):
        self.assertEqual(b"\x89PNG\r\n\x1a\n", PNG[:8])
        offset = 8
        pixels = b""
        while offset < len(PNG):
            size = struct.unpack_from(">I", PNG, offset)[0]
            chunk = PNG[offset + 4:offset + 8 + size]
            checksum = struct.unpack_from(">I", PNG, offset + 8 + size)[0]
            self.assertEqual(checksum, zlib.crc32(chunk), chunk[:4])
            if chunk[:4] == b"IDAT":
                pixels += chunk[4:]
            offset += 12 + size
        self.assertEqual(3, len(zlib.decompress(pixels)))  # One filter byte, grayscale and alpha.

    def read_ib_body(self, peer, expected_kind):
        magic, size, kind, _, _ = struct.unpack(">iiiii", read_exact(peer, 20))
        self.assertEqual((IB.MAGIC, expected_kind), (magic, kind))
        return read_exact(peer, size)

    def test_data_before_syn_fails_and_socket_close_releases_listener(self):
        with SmokeTv() as fixture:
            port = fixture.idc_port
            with socket.create_connection(("127.0.0.1", port), timeout=2) as peer:
                body = lp(json_bytes({"mid": MODULE_ID})) + struct.pack(">ii", RPM.SYSTEM_REQUEST, 1) + b"{}"
                peer.sendall(struct.pack(">iiii", IDC.MAGIC, 4242, IDC.ID_VCONN_DATA, 16 + len(body)) + body)
                self.assertEqual(b"", peer.recv(1))
            deadline = time.monotonic() + 1
            while not fixture.errors and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertIn("SYN", fixture.errors[0])
        with self.assertRaises(OSError):
            socket.create_connection(("127.0.0.1", port), timeout=0.2)

    def test_partial_header_survives_socket_poll_timeout(self):
        with SmokeTv() as fixture:
            with socket.create_connection(("127.0.0.1", fixture.ib_port), timeout=2) as peer:
                frame = struct.pack(">iiiii", IB.MAGIC, 0, IB.REQ_HELLO, 0, 0)
                peer.sendall(frame[:3])
                time.sleep(0.3)
                peer.sendall(frame[3:])
                hello = self.read_ib_body(peer, IB.REQ_HELLO | IB.RSP_MASK)
                self.assertEqual(SID, json.loads(hello)["sid"])
                self.assertFalse(fixture.errors)

    def test_magic_package_queries_use_the_direct_command_reply(self):
        with SmokeTv() as fixture:
            with socket.create_connection(("127.0.0.1", fixture.idc_port), timeout=2) as peer:
                for number, name in enumerate(("com.yunos.tv.mpanel", "com.yunos.tv.alitvasr"), 1):
                    command = lp(json_bytes({"cmdReqID": number}))
                    body = command + lp(json_bytes({"pkg": name}))
                    peer.sendall(struct.pack(">iiii", IDC.MAGIC, 4242, 20500, 16 + len(body)) + body)
                    magic, _, kind, total = struct.unpack(">iiii", read_exact(peer, 16))
                    self.assertEqual((IDC.MAGIC, 20600), (magic, kind))
                    reply = {"pkg": name, "existed": number == 2}
                    self.assertEqual(command + lp(json_bytes(reply)), read_exact(peer, total - 16))
                self.assertEqual(2, fixture.facts["package_info"])

    def test_property_reads_return_values_or_empty_with_the_original_command(self):
        with SmokeTv() as fixture:
            with socket.create_connection(("127.0.0.1", fixture.idc_port), timeout=2) as peer:
                for number, (key, value) in enumerate((("ro.product.brand", "TVLink"), ("unknown", "")), 1):
                    command = lp(json_bytes({"cmdReqID": number}))
                    body = command + lp(json_bytes({"is_get_prop": True, "prop_key": key, "prop_val": ""}))
                    peer.sendall(struct.pack(">iiii", IDC.MAGIC, 4242, 21100, 16 + len(body)) + body)
                    magic, _, kind, total = struct.unpack(">iiii", read_exact(peer, 16))
                    self.assertEqual((IDC.MAGIC, 21200), (magic, kind))
                    reply = {"prop_key": key, "prop_val": value}
                    self.assertEqual(command + lp(json_bytes(reply)), read_exact(peer, total - 16))
                self.assertEqual(2, fixture.facts["property"])

    def test_module_info_pushes_current_app_and_keeps_ib_open(self):
        with SmokeTv() as fixture:
            with socket.create_connection(("127.0.0.1", fixture.ib_port), timeout=2) as peer:
                peer.sendall(struct.pack(">iiiii", IB.MAGIC, 0, IB.REQ_HELLO, 0, 0))
                hello = self.read_ib_body(peer, IB.REQ_HELLO | IB.RSP_MASK)
                sid = json.loads(hello)["sid"]

                peer.sendall(struct.pack(">iiiii", IB.MAGIC, 0, IB.REQ_MODULEINFO, 0, sid))
                current_app = self.read_ib_body(peer, 274)
                self.assertEqual("tvlink.smoke", json.loads(current_app)["cur_app"])

                peer.sendall(struct.pack(">iiiii", IB.MAGIC, 0, IB.REQ_KEEPALIVE, 0, sid))
                self.assertEqual(b"", self.read_ib_body(peer, IB.REQ_KEEPALIVE | IB.RSP_MASK))
                self.assertFalse(fixture.errors)

    def test_failed_second_bind_closes_the_first_listener(self):
        fixture = SmokeTv()
        with socket.socket() as occupied:
            occupied.bind(("127.0.0.1", 0))
            occupied.listen()
            fixture.ib_port = occupied.getsockname()[1]
            with self.assertRaises(OSError):
                fixture.__enter__()
        with self.assertRaises(OSError):
            socket.create_connection(("127.0.0.1", fixture.idc_port), timeout=0.2)


if __name__ == "__main__":
    unittest.main()
