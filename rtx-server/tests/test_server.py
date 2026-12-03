from contextlib import ExitStack
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

from server import Server
from wire import CONTROL, FRAME, Kind, MAGIC, MEDIA, Model, START, receive_exact, receive_packet, send_packet


@unittest.skipUnless(shutil.which("openssl"), "OpenSSL is needed for the TLS fixture")
class ServerTests(unittest.TestCase):
    def test_tls_pairing_and_media_return_keep_the_requested_tier(self):
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            cert = Path(directory) / "cert.pem"
            key = Path(directory) / "key.pem"
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                            "-subj", "/CN=localhost", "-keyout", str(key), "-out", str(cert)],
                           capture_output=True, check=True)
            server_tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            server_tls.load_cert_chain(cert, key)
            client_tls = ssl.create_default_context(cafile=str(cert))
            listener = stack.enter_context(socket.create_server(("127.0.0.1", 0)))
            listener.settimeout(3)
            secret = bytes(range(32))
            server = Server(server_tls, secret, device=0)
            workers = []

            def accept():
                for _ in range(3):
                    accepted, _ = listener.accept()
                    server.limit.acquire()
                    worker = threading.Thread(target=server._connection, args=(accepted,), daemon=True)
                    workers.append(worker)
                    worker.start()

            accepting = threading.Thread(target=accept, daemon=True)
            accepting.start()

            def connect():
                raw = stack.enter_context(socket.create_connection(listener.getsockname(), timeout=3))
                return stack.enter_context(client_tls.wrap_socket(raw, server_hostname="localhost"))

            with patch("server.VideoPipeline") as pipeline_type:
                pipeline = pipeline_type.return_value
                pipeline.process.side_effect = lambda frame: [(b"output config", frame.result(b"output", True, Model.ULTRA))]
                wrong = connect()
                wrong.sendall(MAGIC + bytes([CONTROL]) + bytes(32))
                self.assertFalse(wrong.recv(1))

                control = connect()
                control.sendall(MAGIC + bytes([CONTROL]) + secret)
                ticket = receive_exact(control, 16)
                media = connect()
                media.sendall(MAGIC + bytes([MEDIA]) + ticket)
                send_packet(media, Kind.START, START.pack(2, 7, 540, 960, 1080, 1920, 30, 24_000_000))
                self.assertEqual(receive_packet(media), (Kind.READY, b""))
                send_packet(media, Kind.CONFIG, b"input config")
                send_packet(media, Kind.FRAME, FRAME.pack(1, 10, 1200, 1, 0) + b"input")
                self.assertEqual(receive_packet(media), (Kind.CONFIG, b"output config"))
                kind, payload = receive_packet(media)
                self.assertEqual(kind, Kind.FRAME)
                self.assertEqual(FRAME.unpack_from(payload), (1, 10, 1200, 1, 7))
                self.assertEqual(payload[FRAME.size:], b"output")
                self.assertEqual(pipeline_type.call_args.args[0].model, Model.ULTRA)
                pipeline.configure.assert_called_once_with(b"input config")

                media.close()
                control.close()
                accepting.join(3)
                for worker in workers:
                    worker.join(3)
                self.assertEqual(len(workers), 3)
                self.assertFalse(any(worker.is_alive() for worker in workers))
                pipeline.close.assert_called_once()


if __name__ == "__main__":
    unittest.main()
