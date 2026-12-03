package dev.hongguo.enhancer;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;

public final class RemoteTransportService extends Service {
    private Bridge active;

    private final IRemoteTransport.Stub binder = new IRemoteTransport.Stub() {
        @Override public ParcelFileDescriptor open() {
            int uid = Binder.getCallingUid();
            String[] packages = getPackageManager().getPackagesForUid(uid);
            if (uid != Process.myUid() && (packages == null || !Arrays.asList(packages).contains(Settings.TARGET))) {
                throw new SecurityException("Remote transport caller is outside the module scope");
            }
            RemotePreferences prefs = RemotePreferences.read(RemoteTransportService.this);
            if (!prefs.paired()) return null;
            synchronized (RemoteTransportService.this) {
                if (active != null) return null;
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
        synchronized (this) {
            if (active != null) active.close();
        }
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
        private final Socket control = new Socket();
        private final Socket media = new Socket();
        private boolean closed;

        Bridge(ParcelFileDescriptor pipe, RemotePreferences prefs) {
            this.pipe = pipe;
            this.prefs = prefs;
        }

        @Override public void run() {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new X509TrustManager[]{pinned(RemoteWire.hex(prefs.fingerprint(), 32))}, null);
                SSLSocket controlTls = connect(context, control);
                RemoteWire.hello(new DataOutputStream(controlTls.getOutputStream()), RemoteWire.CONTROL,
                        RemoteWire.hex(prefs.secret(), 32));
                byte[] ticket = new byte[16];
                new DataInputStream(controlTls.getInputStream()).readFully(ticket);
                SSLSocket mediaTls = connect(context, media);
                RemoteWire.hello(new DataOutputStream(mediaTls.getOutputStream()), RemoteWire.MEDIA, ticket);
                mediaTls.setSoTimeout(0);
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
                android.util.Log.i(ModuleEntry.TAG, "Remote transport ended: " + failure.getClass().getSimpleName());
            } finally {
                close();
            }
        }

        private SSLSocket connect(SSLContext context, Socket raw) throws IOException {
            raw.connect(new InetSocketAddress(prefs.host(), prefs.port()), 2500);
            raw.setTcpNoDelay(true);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(raw, prefs.host(), prefs.port(), true);
            socket.setEnabledProtocols(Arrays.stream(socket.getSupportedProtocols())
                    .filter(protocol -> protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3"))
                    .toArray(String[]::new));
            socket.setSoTimeout(2500);
            socket.startHandshake();
            return socket;
        }

        void close() {
            synchronized (RemoteTransportService.this) {
                if (closed) return;
                closed = true;
                if (active == this) active = null;
            }
            closePipe(pipe);
            try { media.close(); } catch (IOException ignored) {}
            try { control.close(); } catch (IOException ignored) {}
        }
    }

    private static void copy(java.io.InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buffer = new byte[32768];
        for (int count; (count = in.read(buffer)) >= 0;) {
            out.write(buffer, 0, count);
        }
    }

    private static X509TrustManager pinned(byte[] fingerprint) {
        return new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client certificates are not accepted");
            }

            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing server certificate");
                try {
                    chain[0].checkValidity();
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(fingerprint, actual)) throw new CertificateException("Server certificate pin mismatch");
                } catch (java.security.NoSuchAlgorithmException unavailable) {
                    throw new CertificateException(unavailable);
                }
            }

            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
    }
}
