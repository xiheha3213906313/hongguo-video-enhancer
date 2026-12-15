package dev.hongguo.enhancer;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.Test;

public class RemoteWireTest {
    @Test public void packetAndMagicMatchProtocol() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        byte[] ticket = new byte[16];
        ticket[0] = 0x41;
        ticket[15] = 0x42;
        RemoteWire.hello(out, RemoteWire.MEDIA, ticket);
        assertArrayEquals(new byte[]{0x48, 0x47, 0x53, 0x52, 1, 2, 0x41, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0x42}, bytes.toByteArray());
        bytes.reset();
        RemoteWire.write(out, RemoteWire.CONFIG, new byte[]{0x67, 0x68});
        assertArrayEquals(new byte[]{0, 0, 0, 3, 2, 0x67, 0x68}, bytes.toByteArray());
        RemoteWire.Packet packet = RemoteWire.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(RemoteWire.CONFIG, packet.type());
        assertArrayEquals(new byte[]{0x67, 0x68}, packet.payload());
    }

    @Test public void rejectsOversizedControlWritesAndMalformedHellosBeforeWriting() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        assertThrows(IOException.class, () -> RemoteWire.hello(out, RemoteWire.CONTROL, new byte[16]));
        assertThrows(IOException.class, () -> RemoteWire.hello(out, RemoteWire.MEDIA, new byte[32]));
        assertThrows(IOException.class, () -> RemoteWire.write(out, RemoteWire.CONFIG, new byte[65536]));
        assertThrows(IOException.class, () -> RemoteWire.write(out, 6, new byte[2]));
        assertEquals(0, bytes.size());
    }

    @Test public void codecDataOrdersAndSeparatesAndroidParameterBuffers() throws IOException {
        byte[] avc = {0,0,1,0x68,2,0,0,0,1,0x67,3,0,0,1,0x06,4};
        byte[][] avcData = RemoteWire.codecData(avc, RemoteWire.AVC);
        assertEquals(2, avcData.length);
        assertArrayEquals(new byte[]{0,0,0,1,0x67,3}, avcData[0]);
        assertArrayEquals(new byte[]{0,0,0,1,0x68,2}, avcData[1]);
        byte[] hevc = {0,0,1,0x42,1,2,0,0,0,1,0x44,1,3,0,0,1,0x40,1,1};
        byte[][] hevcData = RemoteWire.codecData(hevc, RemoteWire.HEVC);
        assertEquals(1, hevcData.length);
        assertArrayEquals(new byte[]{0,0,0,1,0x40,1,1,0,0,0,1,0x42,1,2,0,0,0,1,0x44,1,3}, hevcData[0]);
    }

    @Test public void rejectsRepeatedMissingAndTruncatedParameters() {
        byte[] repeated = {0,0,1,0x67,2,0,0,1,0x67,3};
        assertThrows(IOException.class, () -> RemoteWire.codecData(repeated, RemoteWire.AVC));
        assertThrows(IOException.class, () -> RemoteWire.codecData(repeated, RemoteWire.HEVC));
        assertThrows(IOException.class, () -> RemoteWire.codecData(new byte[]{0,0,1}, RemoteWire.HEVC));
        assertThrows(IOException.class, () -> RemoteWire.codecData(new byte[]{1,0,0,1,7}, RemoteWire.AVC));
        assertThrows(IllegalArgumentException.class, () -> RemoteWire.hex("１２", 1));
    }

    @Test public void boundsInvalidPacketsBeforeAllocating() {
        assertThrows(IOException.class, () -> RemoteWire.read(new DataInputStream(
                new ByteArrayInputStream(new byte[]{0, 64, 0, 1}))));
        assertThrows(IOException.class, () -> RemoteWire.read(new DataInputStream(
                new ByteArrayInputStream(new byte[]{0, 0, 0, 1, 6}))));
    }

    @Test public void recognizesLengthPrefixThatResemblesShortAnnexB() throws IOException {
        byte[] frame = new byte[4 + 256];
        frame[2] = 1;
        frame[4] = 0x67;
        byte[] annex = RemoteWire.annexB(frame);
        assertEquals(0, annex[2]);
        assertEquals(1, annex[3]);
        assertEquals(0x67, annex[4]);
    }

    @Test public void splitParameterBuffersSendOneConfigWithoutConsumingAPicture() throws Exception {
        var stream = new RemoteWire.EncoderStream(RemoteWire.AVC);
        byte[] sps = {0, 0, 1, 0x67, 2};
        byte[] pps = {0, 0, 1, 0x68, 3};
        var first = stream.consume(sps, false);
        assertNull(first.config());
        assertNull(first.video());
        var second = stream.consume(pps, false);
        assertArrayEquals(new byte[]{0,0,0,1,0x67,2,0,0,0,1,0x68,3}, second.config());
        assertNull(second.video());
        assertNull(stream.consume(sps, false).config());
        var picture = stream.consume(new byte[]{0,0,0,2,0x65,42}, false);
        assertTrue(picture.key());
        assertNull(picture.config());
        assertArrayEquals(new byte[]{0,0,0,1,0x65,42}, picture.video());
        assertThrows(IOException.class, () -> stream.consume(new byte[]{0,0,1,0x68,4}, false));
    }

    @Test public void combinedKeyframeAndParametersKeepTheFirstPictureForBothCodecs() throws Exception {
        byte[] avc = {0,0,1,0x67,2, 0,0,1,0x68,3, 0,0,1,0x65,4};
        byte[] hevc = {0,0,0,1,0x40,1,1, 0,0,1,0x42,1,2, 0,0,1,0x44,1,3, 0,0,1,0x26,1,4};
        for (int codec : new int[]{RemoteWire.AVC, RemoteWire.HEVC}) {
            var stream = new RemoteWire.EncoderStream(codec);
            byte[] raw = codec == RemoteWire.AVC ? avc : hevc;
            var unit = stream.consume(raw, false);
            assertTrue(unit.key());
            assertArrayEquals(raw, unit.video());
            assertEquals(codec == RemoteWire.AVC ? 2 : 1, RemoteWire.codecData(unit.config(), codec).length);
            assertNull(stream.consume(raw, true).config());
            assertThrows(IOException.class, () -> RemoteWire.codecData(raw, codec));
        }
    }

    @Test public void firstPictureNeedsCompleteCodecParameters() {
        var stream = new RemoteWire.EncoderStream(RemoteWire.AVC);
        assertThrows(IOException.class, () -> stream.consume(new byte[]{0,0,1,0x65,3}, true));
    }

    @Test public void lengthPrefixesBecomeAnnexB() throws Exception {
        byte[] input = {0, 0, 0, 2, 0x67, 0x11, 0, 0, 0, 2, 0x68, 0x22};
        byte[] expected = {0, 0, 0, 1, 0x67, 0x11, 0, 0, 0, 1, 0x68, 0x22};
        assertArrayEquals(expected, RemoteWire.annexB(input));
        assertArrayEquals(expected, RemoteWire.annexB(expected));
        assertThrows(IOException.class, () -> RemoteWire.annexB(new byte[]{0, 0, 0, 8, 0x67}));
    }
}
