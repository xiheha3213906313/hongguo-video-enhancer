package dev.hongguo.enhancer;

import java.nio.ByteBuffer;
import org.junit.Test;
import static org.junit.Assert.*;

public class RemoteSpecTest {
    @Test public void sameGeometryForBothCodecsAndStart() {
        RemoteSpec spec = RemoteSpec.plan(new Resolution.Size(720, 1280), new Resolution.Size(1080, 1920),
                41_666_667L, RemoteWire.RTX_HIGH, 540, 0, 0);
        assertEquals(new Resolution.Size(540, 960), spec.input());
        assertEquals(new Resolution.Size(1080, 1920), spec.output());
        assertEquals(12, spec.uploadMbps());
        assertEquals(24, spec.downloadMbps());
        ByteBuffer bytes = ByteBuffer.wrap(spec.start(RemoteWire.HEVC));
        for (int n : new int[]{2, 6, 540, 960, 1080, 1920, 24, 24_000_000}) assertEquals(n, bytes.getInt());
        assertEquals(0, bytes.remaining());
    }

    @Test public void portraitAndPanoramaRespectEvenDimensionsAndBothServerCaps() {
        for (Resolution.Size size : new Resolution.Size[]{new Resolution.Size(999, 8001), new Resolution.Size(8001, 999)}) {
            RemoteSpec spec = RemoteSpec.plan(size, size, 5, RemoteWire.APPLE, 720, 8, 10);
            assertEquals(30, spec.fps());
            assertEquals(2048, Math.max(spec.input().width(), spec.input().height()));
            assertEquals(4096, Math.max(spec.output().width(), spec.output().height()));
            assertEquals(0, spec.input().shortEdge() % 2);
            assertEquals(0, spec.output().shortEdge() % 2);
        }
    }

    @Test public void invalidProfilesAndBitratesStayLocal() {
        Resolution.Size size = new Resolution.Size(540, 960);
        assertNull(RemoteSpec.plan(size, size, 0, 1, 123, 0, 0));
        assertNull(RemoteSpec.plan(size, size, 0, 1, 540, 65, 0));
        assertNull(RemoteSpec.plan(size, size, 0, 1, 540, 0, -1));
    }
}
