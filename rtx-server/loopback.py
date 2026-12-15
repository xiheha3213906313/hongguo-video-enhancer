"""Short-lived, local-only diagnostic server for the JVM and Android test clients."""

from contextlib import contextmanager
import hashlib
import logging
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import tempfile
import threading

from server import Server


class DiagnosticPeer(Server):
    received_stream = False

    def _run_stream(self, stream):
        self.received_stream = True
        super()._run_stream(stream)


def identity(directory):
    cert, key = directory / "cert.pem", directory / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-keyout", str(key), "-out", str(cert)],
                   capture_output=True, check=True, timeout=30)
    fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(cert, key)
    return context, fingerprint, secrets.token_bytes(32)


@contextmanager
def serve(context, secret):
    service = DiagnosticPeer(context, secret, device=0, diagnostic=True)
    workers = []
    stopped = threading.Event()
    with socket.create_server(("127.0.0.1", 0)) as listener:
        listener.settimeout(0.2)

        def accept():
            while not stopped.is_set():
                try:
                    peer, _ = listener.accept()
                except TimeoutError:
                    continue
                if not service.limit.acquire(blocking=False):
                    peer.close()
                    continue
                worker = threading.Thread(target=service._connection, args=(peer,), daemon=True)
                workers.append(worker)
                worker.start()

        accepting = threading.Thread(target=accept, daemon=True)
        accepting.start()
        try:
            yield listener.getsockname()[1]
        finally:
            stopped.set()
            accepting.join(2)
            for worker in workers:
                worker.join(6)
    if accepting.is_alive() or any(worker.is_alive() for worker in workers):
        raise AssertionError("Loopback server did not stop")
    if any(value is not None for value in (service.media, service.control, service.ticket)):
        raise AssertionError("Loopback session not released")
    if not service.received_stream:
        raise AssertionError("Client never opened a media stream")


def check_device():
    """Run only against the temporary test peer, without saving credentials on the device."""
    with tempfile.TemporaryDirectory() as directory:
        context, pin, secret = identity(Path(directory))
        with serve(context, secret) as port:
            address = f"tcp:{port}"
            subprocess.run(["adb", "reverse", "--no-rebind", address, address], check=True, timeout=30)
            try:
                result = subprocess.run([
                    "adb", "shell", "am", "instrument", "-w", "-r",
                    "-e", "class", "dev.hongguo.enhancer.DecoderSurfaceTest",
                    "-e", "testPort", str(port), "-e", "testPin", pin, "-e", "testSecret", secret.hex(),
                    "dev.hongguo.enhancer.test/androidx.test.runner.AndroidJUnitRunner",
                ], stdout=subprocess.PIPE, encoding="utf-8", errors="replace", timeout=240)
                print(result.stdout, flush=True)
                # am instrument may exit successfully on an assertion failure or process crash.
                if result.returncode or "OK (1 test)" not in result.stdout or "INSTRUMENTATION_CODE: -1" not in result.stdout:
                    raise AssertionError("Android video loopback failed")
            finally:
                subprocess.run(["adb", "reverse", "--remove", address], check=True, timeout=30)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    check_device()
