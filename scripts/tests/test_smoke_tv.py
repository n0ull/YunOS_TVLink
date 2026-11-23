import json
import socket
import struct
import time
import unittest

from scripts.smoke_tv import IB, IDC, MODULE_ID, RPM, SID, SmokeTv, json_bytes, lp


def read_exact(peer, size):
    result = b""
    while len(result) < size:
        part = peer.recv(size - len(result))
        if not part:
            raise EOFError()
        result += part
    return result


class SmokePeerTest(unittest.TestCase):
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
                magic, size, kind, _, _ = struct.unpack(">iiiii", read_exact(peer, 20))
                self.assertEqual((IB.MAGIC, IB.REQ_HELLO | IB.RSP_MASK), (magic, kind))
                self.assertEqual(SID, json.loads(read_exact(peer, size))["sid"])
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
