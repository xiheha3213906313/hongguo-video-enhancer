package dev.hongguo.enhancer;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.net.ssl.SSLSocket;

public final class RemoteTransportService extends Service {
    private Bridge active;
    private boolean destroyed;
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
                if (destroyed || active != null) return null;
                RemotePreferences prefs = RemotePreferences.read(RemoteTransportService.this);
                if (!prefs.paired()) return null;
                try {
                    ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
                    active = new Bridge(pair[0], prefs, RemoteTransportService.this::released);
                    new Thread(active, "HongguoSR-TLS").start();
                    return pair[1];
                } catch (IOException unavailable) {
                    return null;
                }
            }
        }
    };

    @Override public IBinder onBind(Intent intent) { return binder; }

    private synchronized void released(Bridge bridge) {
        if (active == bridge) active = null;
    }

    @Override public void onDestroy() {
        RemotePreferences.storage(this).unregisterOnSharedPreferenceChangeListener(preferenceListener);
        Bridge bridge;
        synchronized (this) {
            destroyed = true;
            bridge = active;
        }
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

    static final class Bridge implements Runnable, AutoCloseable {
        private final ParcelFileDescriptor pipe;
        private final RemotePreferences prefs;
        private final RemoteTls transport;
        private final Consumer<Bridge> released;
        private final AtomicBoolean closed = new AtomicBoolean();

        Bridge(ParcelFileDescriptor pipe, RemotePreferences prefs, Consumer<Bridge> released) {
            this.pipe = pipe;
            this.prefs = prefs;
            this.released = released;
            transport = prefs.connection();
        }

        @Override public void run() {
            boolean connected = false;
            try {
                if (closed.get()) return;
                SSLSocket mediaTls = transport.open();
                connected = true;
                if (closed.get()) return;
                Thread upload = new Thread(() -> {
                    try {
                        copy(new FileInputStream(pipe.getFileDescriptor()), mediaTls.getOutputStream());
                    } catch (IOException | IllegalStateException ignored) {
                        // Closing either direction ends the stream.
                    } finally {
                        close();
                    }
                }, "HongguoSR-Upload");
                upload.start();
                copy(mediaTls.getInputStream(), new FileOutputStream(pipe.getFileDescriptor()));
            } catch (Exception failure) {
                if (closed.get()) return;
                if (!connected) {
                    try {
                        DataOutputStream out = new DataOutputStream(new FileOutputStream(pipe.getFileDescriptor()));
                        RemoteWire.write(out, RemoteWire.ERROR, RemoteTls.describe(failure).getBytes(StandardCharsets.UTF_8));
                    } catch (IOException | IllegalStateException ignored) {
                        // Playback may have already closed its end of the socket.
                    }
                }
                android.util.Log.i(ModuleEntry.TAG, "Remote transport ended: " + failure.getClass().getSimpleName());
            } finally {
                close();
            }
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            // Revoke the player's access synchronously. Preferences and onDestroy run
            // on main, where even SSLSocket.close() can write a TLS close_notify.
            closePipe(pipe);
            if (Looper.getMainLooper().isCurrentThread()) {
                new Thread(this::disconnect, "HongguoSR-Disconnect").start();
            } else {
                disconnect();
            }
        }

        private void disconnect() {
            try {
                transport.close();
            } finally {
                released.accept(this);
            }
        }
    }

    private static void copy(java.io.InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buffer = new byte[32768];
        for (int count; (count = in.read(buffer)) >= 0;) {
            out.write(buffer, 0, count);
        }
    }
}
