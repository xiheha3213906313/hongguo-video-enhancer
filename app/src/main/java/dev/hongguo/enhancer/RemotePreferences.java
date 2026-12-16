package dev.hongguo.enhancer;

import android.content.Context;
import android.content.SharedPreferences;

record RemotePreferences(String host, int port, String fingerprint, String secret, int profile,
        int uploadMbps, int downloadMbps) {
    static final int PORT = 45678;
    static final String SERVICE = "_hongguo-sr._tcp";

    static SharedPreferences storage(Context context) {
        return context.getSharedPreferences("remote_stream", Context.MODE_PRIVATE);
    }

    static RemotePreferences read(Context context) {
        SharedPreferences prefs = storage(context);
        return new RemotePreferences(prefs.getString("host", ""), prefs.getInt("port", PORT),
                prefs.getString("fingerprint", ""), prefs.getString("secret", ""),
                prefs.getInt("profile", 540), prefs.getInt("upload", 0), prefs.getInt("download", 0));
    }

    boolean paired() {
        try {
            RemoteWire.hex(fingerprint, 32);
            RemoteWire.hex(secret, 32);
            return !host.isEmpty() && host.length() <= 253 && !host.contains("/")
                    && host.chars().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                    && port > 0 && port <= 65535
                    && (profile == 360 || profile == 540 || profile == 720)
                    && uploadMbps >= 0 && uploadMbps <= 64 && downloadMbps >= 0 && downloadMbps <= 64;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    RemoteTls connection() { return new RemoteTls(host, port, fingerprint, secret); }

    String checkPairing() {
        try (RemoteTls transport = connection()) {
            transport.open();
            return "证书和配对密钥验证通过，尚未发送视频或加载模型";
        } catch (Exception failure) {
            return RemoteTls.describe(failure);
        }
    }

    @Override public String toString() {
        return "RemotePreferences[paired=" + paired() + ", profile=" + profile + "]";
    }

    static long revision(Context context) {
        return storage(context).getLong("revision", 0);
    }

    void save(Context context) {
        storage(context).edit()
                .putString("host", host).putInt("port", port).putString("fingerprint", fingerprint)
                .putString("secret", secret).putInt("profile", profile)
                .putInt("upload", uploadMbps).putInt("download", downloadMbps)
                .putLong("revision", Math.max(System.currentTimeMillis(), revision(context) + 1)).apply();
        context.getContentResolver().notifyChange(Settings.URI, null, 0);
    }
}
