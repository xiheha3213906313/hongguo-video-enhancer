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
import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class RemoteSession implements AutoCloseable {
    static final long MAX_FRAME_AGE_NS = 100_000_000L;
    private static final int IN_FLIGHT = 4;

    record Spec(Resolution.Size input, Resolution.Size output, int fps, int model,
                int uploadMbps, int downloadMbps) {}
    record Frame(long sequence, long ptsUs, long captureNs, int flags, int model) {
        VideoAlgorithm algorithm() {
            return switch (model) {
                case RemoteWire.RTX -> VideoAlgorithm.REMOTE_RTX;
                case RemoteWire.APPLE -> VideoAlgorithm.REMOTE_APPLE;
                case RemoteWire.PASSTHROUGH -> VideoAlgorithm.REMOTE_PASSTHROUGH;
                default -> null;
            };
        }
    }
    private record Encoded(Frame frame, byte[] data) {}

    private final Context app;
    private final Spec spec;
    private final Surface decoderSurface;
    private final Runnable changed;
    private final HandlerThread codecThread = new HandlerThread("HongguoSR-Codecs");
    private final Handler codecs;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicInteger incomingCount = new AtomicInteger();
    private final Map<Long, Frame> submitted = new ConcurrentHashMap<>();
    private final Map<Long, Frame> readyFrames = new LinkedHashMap<>();
    private final ArrayBlockingQueue<RemoteWire.Packet> outgoing = new ArrayBlockingQueue<>(IN_FLIGHT);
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
    private long sequence;
    private long lastInputNs;
    private final boolean avcOnly;

    RemoteSession(Context app, Spec spec, Surface decoderSurface, boolean avcOnly, Runnable changed) {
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
            @Override public void onServiceDisconnected(ComponentName name) { fail("Mac 连接服务中断", null); }
            @Override public void onBindingDied(ComponentName name) { fail("Mac 连接服务退出", null); }
            @Override public void onNullBinding(ComponentName name) { fail("Mac 连接服务不可用", null); }
        };
    }

    void start() {
        try {
            bound = app.bindService(new Intent().setClassName(BuildConfig.APPLICATION_ID,
                    RemoteTransportService.class.getName()), connection, Context.BIND_AUTO_CREATE);
            if (!bound) fail("无法启动 Mac 连接服务", null);
        } catch (RuntimeException denied) {
            fail("无法访问 Mac 连接服务", denied);
        }
    }

    Spec spec() { return spec; }
    Surface inputSurface() { return ready && !closed.get() ? encoderSurface : null; }
    String failure() { return failure; }
    boolean usingHevc() { return codec == RemoteWire.HEVC; }
    boolean connected() { return ready; }

    boolean enqueueInput(long captured, long ptsUs) {
        if (!ready || closed.get() || captured - lastInputNs < 900_000_000L / spec.fps()) return false;
        submitted.values().removeIf(frame -> captured - frame.captureNs() > 500_000_000L);
        if (submitted.size() >= IN_FLIGHT) return false;
        lastInputNs = captured;
        submitted.put(captured / 1000, new Frame(++sequence, ptsUs, captured, 0, 0));
        return true;
    }

    Frame takeFrame(long timestamp) {
        synchronized (readyFrames) {
            Frame frame = readyFrames.get(timestamp);
            readyFrames.entrySet().removeIf(entry -> entry.getKey() <= timestamp);
            return frame;
        }
    }

    private void exchange(IRemoteTransport transport) {
        try {
            ParcelFileDescriptor opened = transport.open();
            if (opened == null) throw new IOException("请在模块设置中完成 Mac 配对，或等待上一会话结束");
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
            while (!closed.get()) {
                RemoteWire.Packet packet = RemoteWire.read(in);
                switch (packet.type()) {
                    case RemoteWire.READY -> {
                        if (packet.payload().length != 0 || ready) throw new IOException("无效的就绪消息");
                        ready = true;
                        changed.run();
                    }
                    case RemoteWire.CONFIG -> postDecode(() -> prepareDecoder(packet.payload()));
                    case RemoteWire.FRAME -> {
                        ByteBuffer data = ByteBuffer.wrap(packet.payload());
                        if (data.remaining() <= RemoteWire.META_SIZE) throw new IOException("空回传帧");
                        Frame frame = new Frame(data.getLong(), data.getLong(), data.getLong(),
                                data.get() & 255, data.get() & 255);
                        if (frame.algorithm() == null || frame.captureNs() <= 0
                                || frame.captureNs() > System.nanoTime() || frame.sequence() <= 0
                                || frame.flags() > 1) throw new IOException("无效的回传帧元数据");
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
                    default -> throw new IOException("未知的 Mac 消息");
                }
            }
        } catch (Exception failure) {
            fail("Mac 连接不可用", failure);
        }
    }

    private interface DecoderTask { void run() throws IOException; }

    private void postDecode(DecoderTask task) throws IOException {
        if (incomingCount.incrementAndGet() > IN_FLIGHT || !codecs.post(() -> {
            try {
                if (!closed.get()) task.run();
            } catch (RuntimeException | IOException failure) {
                fail("Mac 回传解码失败", failure);
            } finally {
                incomingCount.decrementAndGet();
            }
        })) throw new IOException("回传解码队列积压");
    }

    private void write() {
        try {
            ParcelFileDescriptor active = pipe;
            if (active == null) return;
            DataOutputStream out = new DataOutputStream(new FileOutputStream(active.getFileDescriptor()));
            while (!closed.get()) {
                RemoteWire.Packet next = outgoing.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (next != null) RemoteWire.write(out, next.type(), next.payload());
            }
        } catch (Exception failure) {
            fail("Mac 上传中断", failure);
        }
    }

    private void send(int type, byte[] payload) {
        if (!closed.get() && !outgoing.offer(new RemoteWire.Packet(type, payload))) {
            fail("Mac 上传积压", null);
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
            ByteBuffer config = ByteBuffer.allocate(32);
            config.putInt(codec).putInt(spec.model()).putInt(spec.input().width()).putInt(spec.input().height())
                    .putInt(spec.output().width()).putInt(spec.output().height()).putInt(spec.fps())
                    .putInt(spec.downloadMbps() * 1_000_000);
            send(RemoteWire.START, config.array());
            encoder.start();
        } catch (IOException | RuntimeException unavailable) {
            fail("手机硬件编解码不可用", unavailable);
        }
    }

    private void openEncoder(int choice) throws IOException {
        String mime = mime(choice);
        String name = hardwareCodec(mime, spec.input(), spec.fps(), true);
        if (name == null) throw new IOException("没有可用的硬件编码器");
        codec = choice;
        encoder = MediaCodec.createByCodecName(name);
        MediaFormat format = MediaFormat.createVideoFormat(mime, spec.input().width(), spec.input().height());
        format.setInteger(MediaFormat.KEY_PROFILE, choice == RemoteWire.HEVC
                ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain : MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, spec.uploadMbps() * 1_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps());
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        if (Build.VERSION.SDK_INT >= 29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        encoder.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec codec, int index) {}
            @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                try {
                    Frame frame = submitted.remove(info.presentationTimeUs);
                    if (frame == null || info.size <= 0
                            || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || closed.get()) return;
                    if (info.size > RemoteWire.MAX_PACKET - RemoteWire.META_SIZE - 1) {
                        throw new IOException("上传视频帧过大");
                    }
                    ByteBuffer buffer = source.getOutputBuffer(index);
                    if (buffer == null) throw new IOException("上传编码缓冲为空");
                    byte[] bytes = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.get(bytes);
                    byte[] unit = RemoteWire.annexB(bytes);
                    ByteBuffer payload = ByteBuffer.allocate(RemoteWire.META_SIZE + unit.length);
                    payload.putLong(frame.sequence()).putLong(frame.ptsUs()).putLong(frame.captureNs());
                    payload.put((byte) ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0 ? 0 : 1));
                    payload.put((byte) 0).put(unit);
                    send(RemoteWire.FRAME, payload.array());
                } catch (IOException | RuntimeException invalid) {
                    fail("手机上传编码失败", invalid);
                } finally {
                    releaseOutput(source, index, false);
                }
            }
            @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                try {
                    ByteArrayOutputStream parameters = new ByteArrayOutputStream();
                    for (String key : new String[]{"csd-0", "csd-1", "csd-2"}) {
                        ByteBuffer value = format.getByteBuffer(key);
                        if (value == null || !value.hasRemaining()) continue;
                        byte[] bytes = new byte[value.remaining()];
                        value.duplicate().get(bytes);
                        byte[] unit = RemoteWire.annexB(bytes);
                        parameters.write(unit, 0, unit.length);
                    }
                    if (parameters.size() == 0 || parameters.size() >= RemoteWire.MAX_CONFIG) {
                        throw new IOException("缺少上传编码参数");
                    }
                    send(RemoteWire.CONFIG, parameters.toByteArray());
                } catch (IOException | RuntimeException invalid) {
                    fail("手机上传编码配置无效", invalid);
                }
            }
            @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
                fail("手机上传编码故障", error);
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
        if (codec == RemoteWire.AVC) {
            int pps = avcPps(config);
            if (pps < 1) throw new IOException("缺少回传 AVC 参数");
            format.setByteBuffer("csd-0", ByteBuffer.wrap(Arrays.copyOf(config, pps)));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(Arrays.copyOfRange(config, pps, config.length)));
        } else {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
        }
        decoder = MediaCodec.createByCodecName(name);
        if (Build.VERSION.SDK_INT >= 30 && decoder.getCodecInfo().getCapabilitiesForType(mime)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        decoder.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec source, int index) {
                if (source != decoder || closed.get()) return;
                decoderInputs.addLast(index);
                try {
                    drainDecoder();
                } catch (IOException | RuntimeException invalid) {
                    fail("Mac 回传解码输入失败", invalid);
                }
            }
            @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                Frame frame = decoding.remove(info.presentationTimeUs);
                if (frame == null || closed.get() || System.nanoTime() - frame.captureNs() > MAX_FRAME_AGE_NS) {
                    releaseOutput(source, index, false);
                    return;
                }
                try {
                    synchronized (readyFrames) {
                        if (readyFrames.size() >= IN_FLIGHT) readyFrames.remove(readyFrames.keySet().iterator().next());
                        readyFrames.put(frame.captureNs(), frame);
                    }
                    source.releaseOutputBuffer(index, frame.captureNs());
                } catch (RuntimeException lostSurface) {
                    fail("Mac 回传输出不可用", lostSurface);
                }
            }
            @Override public void onOutputFormatChanged(MediaCodec source, MediaFormat format) {}
            @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
                fail("Mac 回传解码故障", error);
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
            decoder.queueInputBuffer(index, 0, unit.data().length, pts, 0);
        }
    }

    private static int avcPps(byte[] bytes) {
        for (int i = 0; i + 4 < bytes.length; i++) {
            if (bytes[i] != 0 || bytes[i + 1] != 0) continue;
            int header = bytes[i + 2] == 1 ? i + 3 : bytes[i + 2] == 0 && bytes[i + 3] == 1 ? i + 4 : -1;
            if (header >= 0 && (bytes[header] & 31) == 8) return i;
        }
        return -1;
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
