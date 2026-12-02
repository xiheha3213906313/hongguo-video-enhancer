package dev.hongguo.enhancer;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import java.util.function.BiConsumer;

final class RemoteDiscovery {
    static void scan(Context context, BiConsumer<String, Integer> result) {
        NsdManager nsd = context.getSystemService(NsdManager.class);
        if (nsd == null) return;
        Handler ui = new Handler(Looper.getMainLooper());
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            private volatile boolean resolving;
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStartDiscoveryFailed(String type, int code) { stop(); }
            @Override public void onStopDiscoveryFailed(String type, int code) {}
            @Override public void onServiceLost(NsdServiceInfo service) {}
            @Override public synchronized void onServiceFound(NsdServiceInfo service) {
                if (resolving) return;
                resolving = true;
                try {
                    nsd.resolveService(service, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo info, int code) {
                            resolving = false;
                        }
                        @Override public void onServiceResolved(NsdServiceInfo info) {
                            if (info.getHost() != null) {
                                ui.post(() -> result.accept(info.getHost().getHostAddress(), info.getPort()));
                            }
                            stop();
                        }
                    });
                } catch (RuntimeException unavailable) {
                    stop();
                }
            }
            private void stop() {
                try { nsd.stopServiceDiscovery(this); } catch (RuntimeException alreadyStopped) {}
            }
        };
        try {
            nsd.discoverServices(RemotePreferences.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener);
            ui.postDelayed(() -> {
                try { nsd.stopServiceDiscovery(listener); } catch (RuntimeException alreadyStopped) {}
            }, 6000);
        } catch (RuntimeException unavailable) {
            // Direct addresses remain available when discovery is restricted.
        }
    }

    private RemoteDiscovery() {}
}
