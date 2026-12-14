package dev.hongguo.enhancer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;

/** One pinned control/media pair. The control TLS session owns the ticket's lifetime. */
final class RemoteTls implements AutoCloseable {
    private static final int TIMEOUT_MS = 3500;
    private final String host;
    private final int port;
    private final byte[] pin;
    private final byte[] secret;
    private final Socket control = new Socket();
    private final Socket media = new Socket();
    private volatile SSLSocket controlTls;
    private volatile SSLSocket mediaTls;

    RemoteTls(String host, int port, String fingerprint, String secret) {
        this.host = host;
        this.port = port;
        pin = RemoteWire.hex(fingerprint, 32);
        this.secret = RemoteWire.hex(secret, 32);
    }

    SSLSocket open() throws IOException, GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new X509TrustManager[]{pinned(pin)}, null);
        InetSocketAddress address = new InetSocketAddress(host, port);
        controlTls = connect(context, address, control);
        RemoteWire.hello(new DataOutputStream(controlTls.getOutputStream()), RemoteWire.CONTROL, secret);
        byte[] ticket = new byte[16];
        new DataInputStream(controlTls.getInputStream()).readFully(ticket);
        mediaTls = connect(context, address, media);
        RemoteWire.hello(new DataOutputStream(mediaTls.getOutputStream()), RemoteWire.MEDIA, ticket);
        mediaTls.setSoTimeout(0);
        return mediaTls;
    }

    private SSLSocket connect(SSLContext context, InetSocketAddress address, Socket raw) throws IOException {
        raw.connect(address, TIMEOUT_MS);
        raw.setTcpNoDelay(true);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(raw, host, port, true);
        socket.setEnabledProtocols(Arrays.stream(socket.getSupportedProtocols())
                .filter(protocol -> protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3"))
                .toArray(String[]::new));
        socket.setSoTimeout(TIMEOUT_MS);
        socket.startHandshake();
        return socket;
    }

    static String describe(Exception failure) {
        if (failure instanceof SSLHandshakeException || failure instanceof GeneralSecurityException) {
            return "TLS 验证失败，请核对证书 SHA-256、证书有效期和系统时间";
        }
        if (failure instanceof EOFException) return "服务器拒绝配对或已有连接，请核对密钥并停止其他播放会话";
        if (failure instanceof SocketTimeoutException) return "连接超时，请检查主机、防火墙和 USB 转发";
        return "无法连接超分服务器，请检查地址、端口和服务状态";
    }

    @Override public void close() {
        // Abort blocking I/O even when a handshake is in progress.
        close(media);
        close(control);
        close(mediaTls);
        close(controlTls);
    }

    private static void close(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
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
