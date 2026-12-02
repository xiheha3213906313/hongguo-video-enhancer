package dev.hongguo.enhancer;

import android.content.Context;
import android.util.AtomicFile;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class LocalLog {
    private static final int MAX_BYTES = 192 * 1024;

    static synchronized void append(Context context, String entries) throws IOException {
        AtomicFile file = file(context);
        byte[] old = read(file);
        byte[] incoming = (entries + "\n").getBytes(StandardCharsets.UTF_8);
        if (incoming.length > MAX_BYTES) throw new IOException("Diagnostic batch too large");
        int start = Math.max(0, old.length + incoming.length - MAX_BYTES);
        if (start > 0) {
            while (start < old.length && old[start++] != '\n') { }
        }
        byte[] keep = Arrays.copyOfRange(old, start, old.length);
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(keep);
            stream.write(incoming);
            file.finishWrite(stream);
        } catch (IOException failure) {
            file.failWrite(stream);
            throw failure;
        }
    }

    static synchronized String contents(Context context) throws IOException {
        return new String(read(file(context)), StandardCharsets.UTF_8);
    }

    static synchronized void clear(Context context) { file(context).delete(); }

    private static byte[] read(AtomicFile file) throws IOException {
        try {
            return file.readFully();
        } catch (FileNotFoundException empty) {
            return new byte[0];
        }
    }

    private static AtomicFile file(Context context) {
        return new AtomicFile(new java.io.File(context.getFilesDir(), "diagnostics.log"));
    }

    private LocalLog() {}
}
