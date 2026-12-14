package dev.hongguo.enhancer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/** Metadata for a single codec generation. Never associate an old frame with a new session. */
final class RemoteFrames {
    static final int IN_FLIGHT = 4;
    static final long MAX_AGE_NS = 100_000_000L;

    record Frame(long sequence, long ptsUs, long captureNs, boolean key, int model) {
        VideoAlgorithm algorithm() { return VideoAlgorithm.forRemoteModel(model); }

        byte[] withVideo(byte[] video) {
            return ByteBuffer.allocate(RemoteWire.META_SIZE + video.length)
                    .putLong(sequence).putLong(ptsUs).putLong(captureNs)
                    .put((byte) (key ? 1 : 0)).put((byte) model).put(video).array();
        }
    }

    private final Map<Long, Frame> encoding = new LinkedHashMap<>();
    private final Map<Long, Frame> sent = new LinkedHashMap<>();
    private final Map<Long, Frame> released = new LinkedHashMap<>();
    private long sequence;
    private long lastInputNs;
    private long encoderOffsetUs;
    private boolean uploaded;
    private boolean returned;

    synchronized boolean submit(long captureNs, long ptsUs, int fps) {
        if (captureNs <= 0 || (sequence > 0 && captureNs - lastInputNs < 900_000_000L / fps)
                || encoding.size() >= IN_FLIGHT) return false;
        lastInputNs = captureNs;
        encoding.put(captureNs / 1000, new Frame(++sequence, ptsUs, captureNs, false, 0));
        return true;
    }

    synchronized Frame encoded(long timestampUs, boolean key) throws IOException {
        if (!uploaded) {
            if (!key || encoding.isEmpty()) throw new IOException("上传流缺少首个关键帧");
            // Some hardware encoders start the PTS at zero instead of retaining the EGL clock.
            if (timestampUs == 0) encoderOffsetUs = encoding.keySet().iterator().next();
        }
        long captureUs = timestampUs + encoderOffsetUs;
        Frame input = encoding.remove(captureUs);
        if (input == null) throw new IOException("无法匹配上传帧时间戳");
        encoding.keySet().removeIf(pts -> pts < captureUs);
        Frame result = new Frame(input.sequence(), input.ptsUs(), input.captureNs(), key, 0);
        uploaded = true;
        // A server may deliberately skip decoded frames. Memory must still be bounded.
        if (sent.size() >= 64) throw new IOException("等待回传帧超时");
        sent.put(result.sequence(), result);
        return result;
    }

    synchronized Frame receive(byte[] payload, int requested, long now) throws IOException {
        if (payload.length <= RemoteWire.META_SIZE) throw new IOException("空回传帧");
        ByteBuffer data = ByteBuffer.wrap(payload);
        long sequence = data.getLong();
        long pts = data.getLong();
        long capture = data.getLong();
        int flags = data.get() & 255;
        int model = data.get() & 255;
        Frame source = sent.get(sequence);
        if (source == null || source.ptsUs() != pts || source.captureNs() != capture
                || capture > now || flags > 1 || (!returned && flags != 1)
                || VideoAlgorithm.forRemoteModel(model) == null
                || (requested != RemoteWire.AUTOMATIC && requested != model)) {
            throw new IOException("无效的回传帧序号、时钟、关键帧或模型");
        }
        returned = true;
        sent.keySet().removeIf(id -> id <= sequence);
        return new Frame(sequence, pts, capture, flags == 1, model);
    }

    synchronized void release(Frame frame) {
        if (released.size() >= IN_FLIGHT) released.remove(released.keySet().iterator().next());
        released.put(frame.captureNs() / 1000, frame);
    }

    synchronized Frame take(long timestampNs) {
        long us = timestampNs / 1000;
        Frame frame = released.get(us);
        released.keySet().removeIf(pts -> pts <= us);
        return frame;
    }
}
