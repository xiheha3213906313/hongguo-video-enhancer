package dev.hongguo.enhancer;

import android.content.Context;
import android.content.SharedPreferences;

record RemotePreferences(String host, int port, String fingerprint, String secret, int profile,
        int uploadMbps, int downloadMbps) {
    static final int PORT = 45678;
    static final String SERVICE = "_hongguo-sr._tcp";

    static RemotePreferences read(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("remote_stream", Context.MODE_PRIVATE);
        return new RemotePreferences(prefs.getString("host", ""), prefs.getInt("port", PORT),
                prefs.getString("fingerprint", ""), prefs.getString("secret", ""),
                prefs.getInt("profile", 540), prefs.getInt("upload", 0), prefs.getInt("download", 0));
    }

    boolean paired() {
        try {
            RemoteWire.hex(fingerprint, 32);
            RemoteWire.hex(secret, 32);
            return !host.trim().isEmpty() && host.length() <= 253 && port > 0 && port <= 65535;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static long revision(Context context) {
        return context.getSharedPreferences("remote_stream", Context.MODE_PRIVATE).getLong("revision", 0);
    }

    void save(Context context) {
        context.getSharedPreferences("remote_stream", Context.MODE_PRIVATE).edit()
                .putString("host", host).putInt("port", port).putString("fingerprint", fingerprint)
                .putString("secret", secret).putInt("profile", profile)
                .putInt("upload", uploadMbps).putInt("download", downloadMbps)
                .putLong("revision", System.currentTimeMillis()).apply();
        context.getContentResolver().notifyChange(Settings.URI, null);
    }
}
