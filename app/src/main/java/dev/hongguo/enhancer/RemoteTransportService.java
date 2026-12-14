package dev.hongguo.enhancer;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.net.ssl.SSLSocket;

public final class RemoteTransportService extends Service {
    private Bridge active;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (prefs, key) -> {
        if (key == null || "revision".equals(key)) {
            Bridge bridge;
            synchronized (this) { bridge = active; }
            if (bridge != null && !bridge.prefs.equals(RemotePreferences.read(this))) bridge.close();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        RemotePreferences.storage(this).registerOnSharedPreferenceChangeListener(preferenceListener);
    }

    private final IRemoteTransport.Stub binder = new IRemoteTransport.Stub() {
        @Override public ParcelFileDescriptor open() {
            int uid = Binder.getCallingUid();
            String[] packages = getPackageManager().getPackagesForUid(uid);
            if (uid != Process.myUid() && (packages == null || !Arrays.asList(packages).contains(Settings.TARGET))) {
                throw new SecurityException("Remote transport caller is outside the module scope");
            }
            synchronized (RemoteTransportService.this) {
                if (active != null) return null;
                RemotePreferences prefs = RemotePreferences.read(RemoteTransportService.this);
                if (!prefs.paired()) return null;
                try {
                    ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
                    active = new Bridge(pair[0], prefs);
                    new Thread(active, "HongguoSR-TLS").start();
                    return pair[1];
                } catch (IOException unavailable) {
                    return null;
                }
            }
        }
    };

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        RemotePreferences.storage(this).unregisterOnSharedPreferenceChangeListener(preferenceListener);
        Bridge bridge;
        synchronized (this) { bridge = active; }
        if (bridge != null) bridge.close();
        super.onDestroy();
    }

    static void closePipe(ParcelFileDescriptor pipe) {
        if (pipe == null) return;
        try {
            Os.shutdown(pipe.getFileDescriptor(), OsConstants.SHUT_RDWR);
        } catch (Exception ignored) {
            // The other endpoint may already have closed.
        }
        try {
            pipe.close();
        } catch (IOException ignored) {}
    }

    private final class Bridge implements Runnable {
        private final ParcelFileDescriptor pipe;
        private final RemotePreferences prefs;
        private final RemoteTls transport;
        private boolean closed;

        Bridge(ParcelFileDescriptor pipe, RemotePreferences prefs) {
            this.pipe = pipe;
            this.prefs = prefs;
            transport = prefs.connection();
        }

        @Override public void run() {
            boolean connected = false;
            try {
                SSLSocket mediaTls = transport.open();
                connected = true;
                Thread upload = new Thread(() -> {
                    try {
                        copy(new FileInputStream(pipe.getFileDescriptor()), mediaTls.getOutputStream());
                    } catch (IOException ignored) {
                        // Closing either direction ends the stream.
                    } finally {
                        close();
                    }
                }, "HongguoSR-Upload");
                upload.start();
                copy(mediaTls.getInputStream(), new FileOutputStream(pipe.getFileDescriptor()));
            } catch (Exception failure) {
                if (!connected) {
                    try {
                        DataOutputStream out = new DataOutputStream(new FileOutputStream(pipe.getFileDescriptor()));
                        RemoteWire.write(out, RemoteWire.ERROR, RemoteTls.describe(failure).getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        // Playback may have already closed its end of the socket.
                    }
                }
                android.util.Log.i(ModuleEntry.TAG, "Remote transport ended: " + failure.getClass().getSimpleName());
            } finally {
                close();
            }
        }

        void close() {
            synchronized (RemoteTransportService.this) {
                if (closed) return;
                closed = true;
                if (active == this) active = null;
            }
            closePipe(pipe);
            transport.close();
        }
    }

    private static void copy(java.io.InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buffer = new byte[32768];
        for (int count; (count = in.read(buffer)) >= 0;) {
            out.write(buffer, 0, count);
        }
    }
}
