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
        RemoteWire.hello(out, RemoteWire.MEDIA, new byte[]{0x41, 0x42});
        assertArrayEquals(new byte[]{0x48, 0x47, 0x53, 0x52, 1, 2, 0x41, 0x42}, bytes.toByteArray());
        bytes.reset();
        RemoteWire.write(out, RemoteWire.CONFIG, new byte[]{0x67, 0x68});
        assertArrayEquals(new byte[]{0, 0, 0, 3, 2, 0x67, 0x68}, bytes.toByteArray());
        RemoteWire.Packet packet = RemoteWire.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(RemoteWire.CONFIG, packet.type());
        assertArrayEquals(new byte[]{0x67, 0x68}, packet.payload());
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

    @Test public void lengthPrefixesBecomeAnnexB() throws Exception {
        byte[] input = {0, 0, 0, 2, 0x67, 0x11, 0, 0, 0, 2, 0x68, 0x22};
        byte[] expected = {0, 0, 0, 1, 0x67, 0x11, 0, 0, 0, 1, 0x68, 0x22};
        assertArrayEquals(expected, RemoteWire.annexB(input));
        assertArrayEquals(expected, RemoteWire.annexB(expected));
        assertThrows(IOException.class, () -> RemoteWire.annexB(new byte[]{0, 0, 0, 8, 0x67}));
    }
}
