package dev.hongguo.enhancer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import javax.net.ssl.SSLHandshakeException;

/** JVM peer for rtx-server/tests/test_android.py. Only Android hardware codecs are replaced. */
public final class RemoteLoopback {
    private static final String HOST = "127.0.0.1";

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        int codec = Integer.parseInt(args[1]);
        Path dir = Path.of(args[2]);
        String pin = Files.readString(dir.resolve("pin"));
        String secret = Files.readString(dir.resolve("secret"));
        String other = (pin.charAt(0) == '0' ? "1" : "0") + pin.substring(1);
        try (RemoteTls tls = new RemoteTls(HOST, port, other, secret)) {
            tls.open();
            throw new AssertionError("Wrong certificate accepted");
        } catch (SSLHandshakeException expected) {
            // Pinning must run before any pairing secret is sent.
        }
        try (RemoteTls tls = new RemoteTls(HOST, port, pin, "0".repeat(64))) {
            tls.open();
            throw new AssertionError("Wrong secret accepted");
        } catch (IOException expected) {
            // The control connection was refused.
        }
        var spec = RemoteSpec.plan(new Resolution.Size(96, 160), new Resolution.Size(192, 320),
                33_333_333L, RemoteWire.PASSTHROUGH, 360, 1, 2);
        try (RemoteTls tls = new RemoteTls(HOST, port, pin, secret);
             var upload = new DataInputStream(Files.newInputStream(dir.resolve("input.bin")));
             var replies = new DataOutputStream(Files.newOutputStream(dir.resolve("output.bin")))) {
            var socket = tls.open();
            socket.setSoTimeout(8000);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());
            RemoteWire.write(out, RemoteWire.START, spec.start(codec));
            expect(in, RemoteWire.READY);
            var stream = new RemoteWire.EncoderStream(codec);
            byte[] initial = expect(upload, RemoteWire.CONFIG);
            for (byte[] csd : RemoteWire.codecData(initial, codec)) {
                var event = stream.consume(csd, false);
                if (event.video() != null) throw new AssertionError("Parameters mistaken for a picture");
                if (event.config() != null) RemoteWire.write(out, RemoteWire.CONFIG, event.config());
            }
            var frames = new RemoteFrames();
            long now = System.nanoTime() - 1_000_000_000L;
            for (int i = 0; i < 4; i++) {
                byte[] sample = expect(upload, RemoteWire.FRAME);
                long capture = now + i * 33_333_333L;
                if (!frames.submit(capture, i * 33_333L, spec.fps())) throw new AssertionError("Unexpected backpressure");
                var unit = stream.consume(Arrays.copyOfRange(sample, 1, sample.length), sample[0] != 0);
                if (unit.video() == null || unit.config() != null) throw new AssertionError("Lost upload frame");
                var frame = frames.encoded(capture / 1000, unit.key());
                RemoteWire.write(out, RemoteWire.FRAME, frame.withVideo(unit.video()));
                if (i == 0) {
                    byte[] config = expect(in, RemoteWire.CONFIG);
                    byte[][] csd = RemoteWire.codecData(config, codec);
                    if (csd.length != (codec == RemoteWire.AVC ? 2 : 1)) throw new AssertionError("Wrong decoder CSD");
                    RemoteWire.write(replies, RemoteWire.CONFIG, config);
                }
                byte[] reply = expect(in, RemoteWire.FRAME);
                var result = frames.receive(reply, spec.model(), System.nanoTime());
                if (result.algorithm() != VideoAlgorithm.REMOTE_PASSTHROUGH || result.sequence() != i + 1) {
                    throw new AssertionError("Frame associated with wrong request");
                }
                RemoteWire.write(replies, RemoteWire.FRAME, reply);
                frames.decoderAccepted(result);
            }
        }
    }

    private static byte[] expect(DataInputStream in, int type) throws IOException {
        RemoteWire.Packet packet = RemoteWire.read(in);
        if (packet.type() == RemoteWire.ERROR) throw new IOException(new String(packet.payload(), StandardCharsets.UTF_8));
        if (packet.type() != type) throw new IOException("Unexpected packet type " + packet.type());
        return packet.payload();
    }
}
