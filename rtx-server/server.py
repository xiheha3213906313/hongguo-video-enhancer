"""Serve NVIDIA RTX VSR Medium, High and Ultra over the Hongguo playback protocol."""

import argparse
import hashlib
import hmac
import logging
from pathlib import Path
import secrets
import socket
import ssl
import threading
import time

from pipeline import VideoPipeline
from wire import CONTROL, MAGIC, MEDIA, Codec, Frame, Kind, Model, ProtocolError, StreamSpec
from wire import receive_exact, receive_packet, send_packet


LOG = logging.getLogger("hongguo.rtx")
TICKET_LIFETIME = 10


def stop(sock):
    if sock is not None:
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


class Server:
    def __init__(self, context, secret, device, *, diagnostic=False):
        self.context = context
        self.secret = secret
        self.device = device
        self.diagnostic = diagnostic
        self.limit = threading.BoundedSemaphore(12)
        self.lock = threading.Lock()
        self.control = None
        self.media = None
        self.ticket = None
        self.expires = 0.0

    def serve(self, listener):
        while True:
            peer, _ = listener.accept()
            if not self.limit.acquire(blocking=False):
                peer.close()
                continue
            threading.Thread(target=self._connection, args=(peer,), daemon=True).start()

    def _connection(self, peer):
        try:
            with peer:
                peer.settimeout(5)
                peer.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                with self.context.wrap_socket(peer, server_side=True) as stream:
                    if receive_exact(stream, len(MAGIC)) != MAGIC:
                        raise ProtocolError("Unsupported Hongguo protocol")
                    role = receive_exact(stream, 1)[0]
                    if role == CONTROL:
                        self._control(stream)
                    elif role == MEDIA:
                        self._media(stream)
        except EOFError:
            pass
        except (OSError, ValueError) as error:
            LOG.info("Connection ended: %s", error)
        finally:
            self.limit.release()

    def _control(self, stream):
        if not hmac.compare_digest(receive_exact(stream, 32), self.secret):
            raise ProtocolError("Pairing failed")
        ticket = secrets.token_bytes(16)
        with self.lock:
            if self.control is not None or self.media is not None:
                raise ProtocolError("Another phone is currently connected")
            self.control = stream
            self.ticket = ticket
            self.expires = time.monotonic() + TICKET_LIFETIME
        try:
            stream.sendall(ticket)
            while True:
                try:
                    if not stream.recv(1):
                        break
                    raise ProtocolError("Unexpected data on the control channel")
                except TimeoutError:
                    with self.lock:
                        if self.media is None and time.monotonic() >= self.expires:
                            break
        finally:
            with self.lock:
                self.control = None
                self.ticket = None
                self.expires = 0.0
                media = self.media
            stop(media)

    def _media(self, stream):
        ticket = receive_exact(stream, 16)
        with self.lock:
            if (self.control is None or self.media is not None or self.ticket is None
                    or time.monotonic() >= self.expires or not hmac.compare_digest(ticket, self.ticket)):
                raise ProtocolError("Invalid or expired stream ticket")
            self.ticket = None
            self.media = stream
        try:
            self._run_stream(stream)
        except (EOFError, ConnectionError):
            pass
        except Exception as error:
            LOG.warning("RTX stream ended: %s", error)
            try:
                send_packet(stream, Kind.ERROR, str(error).encode("utf-8", errors="replace")[:200])
            except OSError:
                pass
        finally:
            with self.lock:
                self.media = None
                control = self.control
            stop(control)

    def _run_stream(self, stream):
        kind, payload = receive_packet(stream)
        if kind != Kind.START:
            raise ProtocolError("Expected a START message")
        spec = StreamSpec.parse(payload, diagnostic=self.diagnostic)
        pipeline = VideoPipeline(spec, self.device)
        try:
            send_packet(stream, Kind.READY)
            LOG.info("%s · %s · %dx%d → %dx%d · %s", spec.model.label,
                     "CPU" if self.diagnostic else f"CUDA {self.device}",
                     spec.input_width, spec.input_height, spec.output_width, spec.output_height, spec.codec.name)
            sequence = 0
            delivered = 0
            started = time.monotonic()
            while True:
                kind, payload = receive_packet(stream)
                if kind == Kind.CONFIG:
                    pipeline.configure(payload)
                elif kind == Kind.FRAME:
                    frame = Frame.upload(payload, sequence)
                    sequence = frame.sequence
                    for config, result in pipeline.process(frame):
                        if config is not None:
                            send_packet(stream, Kind.CONFIG, config)
                        send_packet(stream, Kind.FRAME, result)
                        delivered += 1
                    now = time.monotonic()
                    if now - started >= 3:
                        LOG.info("%s · %.1f returned fps", spec.model.label, delivered / (now - started))
                        delivered, started = 0, now
                else:
                    raise ProtocolError("Unexpected media message")
        finally:
            pipeline.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--listen", default="127.0.0.1", help="Local IP to bind (default: loopback)")
    parser.add_argument("--port", default=45678, type=int)
    parser.add_argument("--gpu", default=0, type=int, help="CUDA device index")
    parser.add_argument("--check", action="store_true", help="Validate the selected server mode and exit")
    parser.add_argument("--diagnostic", action="store_true",
                        help="Accept only passthrough and use software codecs, without CUDA or RTX inference")
    parser.add_argument("--cert", type=Path, help="Local TLS certificate in PEM format")
    parser.add_argument("--key", type=Path, help="Private key for the TLS certificate")
    parser.add_argument("--secret-file", type=Path, help="Text file with a 64-digit hex pairing secret")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    if not 0 < args.port <= 65535 or args.gpu < 0:
        parser.error("Invalid port or CUDA device index")
    try:
        if args.check:
            from selftest import check_stream
            checks = ([(codec, Model.PASSTHROUGH) for codec in Codec] if args.diagnostic else
                      [(Codec.HEVC, model) for model in (Model.MEDIUM, Model.HIGH, Model.ULTRA)])
            for codec, model in checks:
                spec = StreamSpec(codec, model, 540, 960, 1080, 1920, 30, 24_000_000)
                device = "CPU" if args.diagnostic else f"CUDA {args.gpu}"
                LOG.info("Checking %s · %s on %s", model.label, codec.name, device)
                levels = check_stream(spec, args.gpu)
                LOG.info("Verified %d decoded frames · %dx%d → %dx%d · luma %s", len(levels),
                         spec.input_width, spec.input_height, spec.output_width, spec.output_height,
                         [round(level, 1) for level in levels])
            return
        if not (args.cert and args.key and args.secret_file):
            parser.error("--cert, --key and --secret-file are required to listen")
        bundle = args.cert.read_text(encoding="ascii")
        der = ssl.PEM_cert_to_DER_cert(bundle)
        raw = args.secret_file.read_text(encoding="ascii").strip()
        secret = bytes.fromhex(raw)
        if len(raw) != 64 or len(secret) != 32:
            parser.error("The pairing secret must contain 64 hex digits")
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(str(args.cert), str(args.key))
        family = socket.AF_INET6 if ":" in args.listen else socket.AF_INET
        with socket.create_server((args.listen, args.port), family=family, backlog=12) as listener:
            LOG.info("Listening on %s:%d · Certificate SHA-256 %s", args.listen, args.port,
                     hashlib.sha256(der).hexdigest())
            Server(context, secret, args.gpu, diagnostic=args.diagnostic).serve(listener)
    except KeyboardInterrupt:
        pass
    except (OSError, ValueError, RuntimeError, ImportError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
