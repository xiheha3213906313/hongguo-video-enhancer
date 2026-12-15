package dev.hongguo.enhancer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

final class RemoteWire {
    static final int MAGIC = 0x48475352;
    static final int VERSION = 1;
    static final int CONTROL = 1, MEDIA = 2;
    static final int START = 1, CONFIG = 2, FRAME = 3, READY = 4, ERROR = 5;
    static final int AVC = 1, HEVC = 2;
    static final int RTX = 1, APPLE = 2, PASSTHROUGH = 3, AUTOMATIC = 4;
    static final int RTX_MEDIUM = 5, RTX_HIGH = 6, RTX_ULTRA = 7;
    static final int MAX_PACKET = 4 * 1024 * 1024;
    static final int MAX_CONFIG = 64 * 1024;
    static final int META_SIZE = 26;

    record Packet(int type, byte[] payload) {}

    static void hello(DataOutputStream out, int role, byte[] secret) throws IOException {
        if (role != CONTROL && role != MEDIA || secret.length != (role == CONTROL ? 32 : 16)) {
            throw new IOException("无效的握手类型或凭据长度");
        }
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(role);
        out.write(secret);
        out.flush();
    }

    static Packet read(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > MAX_PACKET) throw new IOException("无效的超分消息大小");
        int type = in.readUnsignedByte();
        if (type < START || type > ERROR || (type != FRAME && size > MAX_CONFIG)) {
            throw new IOException("无效的超分消息类型");
        }
        byte[] data = new byte[size - 1];
        in.readFully(data);
        return new Packet(type, data);
    }

    static void write(DataOutputStream out, int type, byte[] payload) throws IOException {
        if (type < START || type > ERROR) throw new IOException("无效的超分消息类型");
        if (payload.length >= (type == FRAME ? MAX_PACKET : MAX_CONFIG)) throw new IOException("超分消息过大");
        out.writeInt(payload.length + 1);
        out.writeByte(type);
        out.write(payload);
        out.flush();
    }

    static byte[] hex(String raw, int bytes) {
        if (raw == null || raw.length() != bytes * 2) throw new IllegalArgumentException("长度错误");
        byte[] result = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            if (raw.charAt(i * 2) > 127 || raw.charAt(i * 2 + 1) > 127) {
                throw new IllegalArgumentException("请使用半角十六进制字符");
            }
            int high = Character.digit(raw.charAt(i * 2), 16);
            int low = Character.digit(raw.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) throw new IllegalArgumentException("不是十六进制值");
            result[i] = (byte) (high * 16 + low);
        }
        return result;
    }

    // MediaCodec expects AVC SPS and PPS in separate buffers, or one HEVC VPS/SPS/PPS buffer.
    static byte[][] codecData(byte[] data, int codec) throws IOException {
        if (data.length == 0 || data.length >= MAX_CONFIG || (codec != AVC && codec != HEVC)) {
            throw new IOException("无效的视频参数");
        }
        EncoderStream parser = new EncoderStream(codec);
        EncoderOutput result = parser.parse(data, false);
        if (result.video() != null || result.config() == null) throw new IOException("回传解码参数无效");
        return codec == AVC ? parser.sets : new byte[][]{result.config()};
    }

    record EncoderOutput(byte[] config, byte[] video, boolean key) {}

    /** Encoders can split CSD across buffers or include the first picture in a config buffer. */
    static final class EncoderStream {
        private final int codec;
        private final byte[][] sets;
        private boolean configured;

        EncoderStream(int codec) {
            if (codec != AVC && codec != HEVC) throw new IllegalArgumentException("Unsupported codec");
            this.codec = codec;
            sets = new byte[codec == AVC ? 2 : 3][];
        }

        EncoderOutput consume(byte[] raw, boolean key) throws IOException {
            return parse(annexB(raw), key);
        }

        private EncoderOutput parse(byte[] data, boolean key) throws IOException {
            int header = codec == AVC ? 1 : 2;
            boolean picture = false;
            int offset = 0;
            while (offset < data.length) {
                int prefix = startCode(data, offset);
                int start = offset + prefix;
                if (prefix == 0 || data.length - start <= header || data[start] < 0) {
                    throw new IOException("视频编码单元不完整");
                }
                int type = codec == AVC ? data[start] & 31 : (data[start] >> 1) & 63;
                if (codec == AVC ? type >= 1 && type <= 5 : type <= 31) {
                    // Keep the original access unit, including SEI and any additional slices.
                    picture = true;
                    key |= codec == AVC ? type == 5 : type >= 16 && type <= 21;
                    break;
                }
                offset = start;
                while (offset < data.length && startCode(data, offset) == 0) offset++;
                if (offset - start <= header) throw new IOException("视频参数不完整");
                int index = type - (codec == AVC ? 7 : 32);
                if (index < 0 || index >= sets.length) continue;
                if (offset - start + 4 >= MAX_CONFIG) throw new IOException("视频参数过大");
                byte[] unit = ByteBuffer.allocate(4 + offset - start).putInt(1)
                        .put(data, start, offset - start).array();
                if (configured && !Arrays.equals(sets[index], unit)) {
                    throw new IOException("上传编码配置变化，需要重新连接");
                }
                sets[index] = unit;
            }
            byte[] config = null;
            if (!configured) {
                int length = 0;
                for (byte[] unit : sets) {
                    if (unit == null) {
                        if (picture) throw new IOException("首帧之前没有完整的上传编码参数");
                        return new EncoderOutput(null, null, false);
                    }
                    length += unit.length;
                }
                if (length >= MAX_CONFIG) throw new IOException("视频参数过大");
                ByteBuffer joined = ByteBuffer.allocate(length);
                for (byte[] unit : sets) joined.put(unit);
                config = joined.array();
                configured = true;
            }
            return new EncoderOutput(config, picture ? data : null, picture && key);
        }
    }

    private static int startCode(byte[] data, int i) {
        if (i + 2 >= data.length || data[i] != 0 || data[i + 1] != 0) return 0;
        if (data[i + 2] == 1) return 3;
        return i + 3 < data.length && data[i + 2] == 0 && data[i + 3] == 1 ? 4 : 0;
    }

    // Surface encoders may return either Annex B or four-byte length-prefixed access units.
    static byte[] annexB(byte[] bytes) throws IOException {
        if (bytes.length >= 5 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 1) {
            return bytes;
        }
        boolean shortPrefix = bytes.length >= 4 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 1;
        byte[] result = Arrays.copyOf(bytes, bytes.length);
        int offset = 0;
        while (offset + 4 < bytes.length) {
            long size = 0;
            for (int i = 0; i < 4; i++) size = (size << 8) | (bytes[offset + i] & 255);
            if (size == 0 || size > bytes.length - offset - 4) break;
            result[offset] = result[offset + 1] = result[offset + 2] = 0;
            result[offset + 3] = 1;
            offset += (int) size + 4;
        }
        if (offset > 0 && offset == bytes.length) return result;
        if (shortPrefix) return bytes;
        throw new IOException("无效的视频访问单元");
    }

    private RemoteWire() {}
}
