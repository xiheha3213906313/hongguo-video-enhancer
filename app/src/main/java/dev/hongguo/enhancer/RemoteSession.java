package dev.hongguo.enhancer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.hongguo.enhancer.RemoteFrames.Frame;
import static dev.hongguo.enhancer.RemoteFrames.IN_FLIGHT;

final class RemoteSession implements AutoCloseable {
    private record Encoded(Frame frame, byte[] data) {}

    private final Context app;
    private final RemoteSpec spec;
    private final Surface decoderSurface;
    private final Runnable changed;
    private final HandlerThread codecThread = new HandlerThread("HongguoSR-Codecs");
    private final Handler codecs;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicInteger incomingCount = new AtomicInteger();
    private final RemoteFrames frames = new RemoteFrames();
    // A codec configuration can accompany the first batch of pictures.
    private final ArrayBlockingQueue<RemoteWire.Packet> outgoing = new ArrayBlockingQueue<>(IN_FLIGHT + 1);
    private final ArrayDeque<Integer> decoderInputs = new ArrayDeque<>();
    private final ArrayDeque<Encoded> decoderQueue = new ArrayDeque<>();
    private final Map<Long, Frame> decoding = new LinkedHashMap<>();
    private final ServiceConnection connection;
    private volatile ParcelFileDescriptor pipe;
    private volatile Surface encoderSurface;
    private volatile boolean bound;
    private volatile boolean ready;
    private volatile String failure;
    private MediaCodec encoder;
    private MediaCodec decoder;
    private volatile int codec;
    private final boolean avcOnly;

    RemoteSession(Context app, RemoteSpec spec, Surface decoderSurface, boolean avcOnly, Runnable changed) {
        this.app = app;
        this.spec = spec;
        this.decoderSurface = decoderSurface;
        this.avcOnly = avcOnly;
        this.changed = changed;
        codecThread.start();
        codecs = new Handler(codecThread.getLooper());
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (!closed.get() && started.compareAndSet(false, true)) {
                    new Thread(() -> exchange(IRemoteTransport.Stub.asInterface(binder)),
                            "HongguoSR-Download").start();
                }
            }
            @Override public void onServiceDisconnected(ComponentName name) { fail("超分服务器连接服务中断", null); }
            @Override public void onBindingDied(ComponentName name) { fail("超分服务器连接服务退出", null); }
            @Override public void onNullBinding(ComponentName name) { fail("超分服务器连接服务不可用", null); }
        };
    }

    void start() {
        try {
            bound = app.bindService(new Intent().setClassName(BuildConfig.APPLICATION_ID,
                    RemoteTransportService.class.getName()), connection, Context.BIND_AUTO_CREATE);
            if (!bound) fail("无法启动超分服务器连接服务", null);
        } catch (RuntimeException denied) {
            fail("无法访问超分服务器连接服务", denied);
        }
    }

    RemoteSpec spec() { return spec; }
    Surface inputSurface() { return ready && !closed.get() ? encoderSurface : null; }
    String failure() { return failure; }
    boolean usingHevc() { return codec == RemoteWire.HEVC; }
    boolean connected() { return ready; }

    boolean enqueueInput(long captured, long ptsUs) {
        return ready && !closed.get() && frames.submit(captured, ptsUs, spec.fps());
    }

    Frame takeFrame(long timestamp) { return frames.take(timestamp); }

    private void exchange(IRemoteTransport transport) {
        try {
            ParcelFileDescriptor opened = transport.open();
            if (opened == null) throw new IOException("请在模块设置中完成超分服务器配对，或等待上一会话结束");
            synchronized (this) {
                if (closed.get()) {
                    RemoteTransportService.closePipe(opened);
                    return;
                }
                pipe = opened;
            }
            codecs.post(this::prepareEncoder);
            Thread writer = new Thread(this::write, "HongguoSR-MediaWriter");
            writer.start();
            DataInputStream in = new DataInputStream(new FileInputStream(opened.getFileDescriptor()));
            boolean configured = false;
            while (!closed.get()) {
                RemoteWire.Packet packet = RemoteWire.read(in);
                switch (packet.type()) {
                    case RemoteWire.READY -> {
                        if (packet.payload().length != 0 || ready) throw new IOException("无效的就绪消息");
                        ready = true;
                        changed.run();
                    }
                    case RemoteWire.CONFIG -> {
                        if (!ready || configured || packet.payload().length == 0) {
                            throw new IOException("就绪消息缺失或回传配置意外变化");
                        }
                        configured = true;
                        postDecode(() -> prepareDecoder(packet.payload()));
                    }
                    case RemoteWire.FRAME -> {
                        if (!configured) throw new IOException("回传缺少视频配置");
                        Frame frame = frames.receive(packet.payload(), spec.model(), System.nanoTime());
                        byte[] accessUnit = Arrays.copyOfRange(packet.payload(), RemoteWire.META_SIZE,
                                packet.payload().length);
                        postDecode(() -> {
                            if (decoder == null) throw new IOException("回传缺少视频配置");
                            decoderQueue.addLast(new Encoded(frame, accessUnit));
                            drainDecoder();
                        });
                    }
                    case RemoteWire.ERROR -> throw new IOException(new String(packet.payload(),
                            0, Math.min(200, packet.payload().length), StandardCharsets.UTF_8));
                    default -> throw new IOException("未知的超分服务器消息");
                }
            }
        } catch (Exception failure) {
            fail("超分服务器连接不可用", failure);
        }
    }

    private interface DecoderTask { void run() throws IOException; }

    private void postDecode(DecoderTask task) throws IOException {
        if (incomingCount.incrementAndGet() > IN_FLIGHT + 1 || !codecs.post(() -> {
            try {
                if (!closed.get()) task.run();
            } catch (RuntimeException | IOException failure) {
                fail("远程回传解码失败", failure);
            } finally {
                incomingCount.decrementAndGet();
            }
        })) throw new IOException("回传解码队列积压");
    }

    private void write() {
        try {
            ParcelFileDescriptor active = pipe;
            if (active == null) return;
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                    new FileOutputStream(active.getFileDescriptor())));
            while (!closed.get()) {
                RemoteWire.Packet next = outgoing.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (next != null) RemoteWire.write(out, next.type(), next.payload());
            }
        } catch (Exception failure) {
            fail("远程上传中断", failure);
        }
    }

    private void send(int type, byte[] payload) {
        if (!closed.get() && !outgoing.offer(new RemoteWire.Packet(type, payload))) {
            fail("远程上传积压", null);
        }
    }

    private void prepareEncoder() {
        if (closed.get()) return;
        try {
            if (!avcOnly && supportsDecoder(RemoteWire.HEVC)) {
                try {
                    openEncoder(RemoteWire.HEVC);
                } catch (IOException | RuntimeException unavailable) {
                    releaseEncoder();
                }
            }
            if (encoder == null) {
                if (!supportsDecoder(RemoteWire.AVC)) throw new IOException("没有可用的硬件回传解码器");
                openEncoder(RemoteWire.AVC);
            }
            send(RemoteWire.START, spec.start(codec));
            encoder.start();
        } catch (IOException | RuntimeException unavailable) {
            fail("手机硬件编解码不可用", unavailable);
        }
    }

    static MediaFormat uploadFormat(RemoteSpec spec, int choice) {
        MediaFormat format = MediaFormat.createVideoFormat(mime(choice), spec.input().width(), spec.input().height());
        // ACodec rejects an explicit AVC/HEVC profile without a matching level (-38).
        // Let the encoder negotiate both for the actual dimensions, bit rate and fps.
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, spec.uploadMbps() * 1_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps());
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        if (Build.VERSION.SDK_INT >= 29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        return format;
    }

    private void openEncoder(int choice) throws IOException {
        String name = hardwareCodec(mime(choice), spec.input(), spec.fps(), true);
        if (name == null) throw new IOException("没有可用的硬件编码器");
        codec = choice;
        RemoteWire.EncoderStream upload = new RemoteWire.EncoderStream(choice);
        encoder = MediaCodec.createByCodecName(name);
        MediaFormat format = uploadFormat(spec, choice);
        encoder.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec codec, int index) {}
            @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                try {
                    // Codec configuration can share a timestamp with the first keyframe.
                    if (source != encoder || info.size <= 0 || closed.get()) return;
                    if (info.size > RemoteWire.MAX_PACKET - RemoteWire.META_SIZE - 1) {
                        throw new IOException("上传视频帧过大");
                    }
                    ByteBuffer buffer = source.getOutputBuffer(index);
                    if (buffer == null) throw new IOException("上传编码缓冲为空");
                    byte[] bytes = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.get(bytes);
                    RemoteWire.EncoderOutput unit = upload.consume(bytes,
                            (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                    if (unit.config() != null) send(RemoteWire.CONFIG, unit.config());
                    if (unit.video() == null) return;
                    Frame frame = frames.encoded(info.presentationTimeUs, unit.key());
                    send(RemoteWire.FRAME, frame.withVideo(unit.video()));
                } catch (IOException | RuntimeException invalid) {
                    fail("手机上传编码失败", invalid);
                } finally {
                    releaseOutput(source, index, false);
                }
            }
            @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                if (codec != encoder || closed.get()) return;
                try {
                    for (String key : new String[]{"csd-0", "csd-1", "csd-2"}) {
                        ByteBuffer value = format.getByteBuffer(key);
                        if (value == null || !value.hasRemaining()) continue;
                        byte[] bytes = new byte[value.remaining()];
                        value.duplicate().get(bytes);
                        RemoteWire.EncoderOutput unit = upload.consume(bytes, false);
                        if (unit.config() != null) send(RemoteWire.CONFIG, unit.config());
                    }
                } catch (IOException | RuntimeException invalid) {
                    fail("手机上传编码配置无效", invalid);
                }
            }
            @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
                if (source == encoder) fail("手机上传编码故障", error);
            }
        }, codecs);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface = encoder.createInputSurface();
    }

    private boolean supportsDecoder(int choice) {
        return hardwareCodec(mime(choice), spec.output(), spec.fps(), false) != null;
    }

    private void prepareDecoder(byte[] config) throws IOException {
        if (decoding.size() > 0 || !decoderQueue.isEmpty()) throw new IOException("回传编码配置意外变化");
        disposeDecoder();
        String mime = mime(codec);
        String name = hardwareCodec(mime, spec.output(), spec.fps(), false);
        if (name == null) throw new IOException("没有可用的回传解码器");
        MediaFormat format = MediaFormat.createVideoFormat(mime, spec.output().width(), spec.output().height());
        byte[][] parameters = RemoteWire.codecData(config, codec);
        for (int i = 0; i < parameters.length; i++) {
            format.setByteBuffer("csd-" + i, ByteBuffer.wrap(parameters[i]));
        }
        decoder = MediaCodec.createByCodecName(name);
        if (Build.VERSION.SDK_INT >= 30 && decoder.getCodecInfo().getCapabilitiesForType(mime)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        decoder.setCallback(new MediaCodec.Callback() {
            private long lastDropReport;

            @Override public void onInputBufferAvailable(MediaCodec source, int index) {
                if (source != decoder || closed.get()) return;
                decoderInputs.addLast(index);
                try {
                    drainDecoder();
                } catch (IOException | RuntimeException invalid) {
                    fail("远程回传解码输入失败", invalid);
                }
            }
            @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                if (source != decoder || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    releaseOutput(source, index, false);
                    return;
                }
                Frame frame = decoding.remove(info.presentationTimeUs);
                long now = System.nanoTime();
                if (frame == null || closed.get() || now - frame.captureNs() > RemoteFrames.MAX_AGE_NS) {
                    releaseOutput(source, index, false);
                    if (!closed.get() && (lastDropReport == 0 || now - lastDropReport >= 5_000_000_000L)) {
                        lastDropReport = now;
                        Diagnostics.info(frame == null ? "回传帧时间戳无法匹配，已丢弃"
                                : "回传帧超时，已丢弃 · 采集至解码 " + (now - frame.captureNs()) / 1_000_000L
                                        + " ms，时限 " + RemoteFrames.MAX_AGE_NS / 1_000_000L + " ms");
                    }
                    return;
                }
                try {
                    frames.release(frame);
                    source.releaseOutputBuffer(index, (frame.captureNs() / 1000) * 1000);
                } catch (RuntimeException lostSurface) {
                    fail("远程回传输出不可用", lostSurface);
                }
            }
            @Override public void onOutputFormatChanged(MediaCodec source, MediaFormat format) {}
            @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
                if (source == decoder) fail("远程回传解码故障", error);
            }
        }, codecs);
        decoder.configure(format, decoderSurface, null, 0);
        decoder.start();
    }

    private void drainDecoder() throws IOException {
        if (decoderQueue.size() > IN_FLIGHT) throw new IOException("手机回传队列积压");
        while (!decoderQueue.isEmpty() && !decoderInputs.isEmpty()) {
            if (decoding.size() >= IN_FLIGHT * 2) throw new IOException("手机回传解码积压");
            Encoded unit = decoderQueue.removeFirst();
            int index = decoderInputs.removeFirst();
            ByteBuffer buffer = decoder.getInputBuffer(index);
            if (buffer == null || buffer.remaining() < unit.data().length) throw new IOException("回传帧超出解码缓冲");
            buffer.put(unit.data());
            long pts = unit.frame().captureNs() / 1000;
            decoding.put(pts, unit.frame());
            decoder.queueInputBuffer(index, 0, unit.data().length, pts,
                    unit.frame().key() ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            frames.decoderAccepted(unit.frame());
        }
    }

    private static String mime(int codec) { return codec == RemoteWire.HEVC ? "video/hevc" : "video/avc"; }

    private static String hardwareCodec(String mime, Resolution.Size size, int fps, boolean encoder) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() != encoder) continue;
            if (Build.VERSION.SDK_INT >= 29 ? !info.isHardwareAccelerated()
                    : info.getName().startsWith("OMX.google.") || info.getName().startsWith("c2.android.")) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                if (encoder && !Arrays.stream(caps.colorFormats)
                        .anyMatch(color -> color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) continue;
                if (caps.getVideoCapabilities().areSizeAndRateSupported(size.width(), size.height(), fps)) {
                    return info.getName();
                }
            } catch (IllegalArgumentException unsupported) {
                // Try the next hardware codec.
            }
        }
        return null;
    }

    private static void releaseOutput(MediaCodec source, int index, boolean render) {
        try { source.releaseOutputBuffer(index, render); } catch (IllegalStateException closed) {}
    }

    private void releaseEncoder() {
        if (encoder != null) {
            try { encoder.release(); } catch (RuntimeException ignored) {}
            encoder = null;
        }
        if (encoderSurface != null) {
            encoderSurface.release();
            encoderSurface = null;
        }
    }

    private void disposeDecoder() {
        if (decoder != null) {
            try { decoder.release(); } catch (RuntimeException ignored) {}
            decoder = null;
        }
        decoderInputs.clear();
        decoderQueue.clear();
        decoding.clear();
    }

    private void fail(String message, Throwable cause) {
        if (closed.get()) return;
        failure = message;
        if (cause != null) Diagnostics.warning(message, cause);
        else Diagnostics.info(message);
        close();
        changed.run();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        synchronized (this) {
            RemoteTransportService.closePipe(pipe);
            pipe = null;
        }
        if (bound) {
            try { app.unbindService(connection); } catch (IllegalArgumentException alreadyUnbound) {}
        }
        codecs.post(() -> {
            releaseEncoder();
            disposeDecoder();
            codecThread.quitSafely();
        });
    }
}
