package dev.hongguo.enhancer;

import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

final class Diagnostics {
    private static final String TAG = ModuleEntry.TAG;
    private static final int MAX_QUEUED = 192;
    private static final Object LOCK = new Object();
    private record Entry(long sequence, String text) {}
    private static final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private static final Runnable FLUSH = Diagnostics::flush;
    private static Handler worker;
    private static volatile Application application;
    private static long sequence;
    private static boolean scheduled;
    private static long algorithmAt;
    private static VideoAlgorithm algorithm;

    static void attach(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            application = app;
            if (!queue.isEmpty()) schedule();
        }
    }

    static void reportModule(String state) {
        Application app = application;
        if (app == null || !Settings.TARGET.equals(app.getPackageName())) return;
        synchronized (LOCK) {
            worker().post(() -> {
                try {
                    app.getContentResolver().call(Settings.URI, "reportModule",
                            BuildConfig.VERSION_NAME + " · " + state, null);
                } catch (RuntimeException unavailable) {
                    // The module can still render if the host cannot resolve the provider.
                }
            });
        }
    }

    static void activeAlgorithm(VideoAlgorithm value) {
        synchronized (LOCK) {
            long now = SystemClock.uptimeMillis();
            if (algorithm == value && (value == null || now - algorithmAt < 1000)) return;
            algorithm = value;
            algorithmAt = now;
            worker().post(() -> {
                Application app = application;
                if (app == null) return;
                try {
                    app.getContentResolver().call(Settings.URI, "reportAlgorithm",
                            value == null ? null : value.name(), null);
                } catch (RuntimeException unavailable) {
                    // The in-player badge is independent of the provider.
                }
            });
        }
    }

    private static Handler worker() {
        if (worker == null) {
            HandlerThread thread = new HandlerThread("HongguoSR-diagnostics");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        return worker;
    }

    static void info(String message) {
        Log.i(TAG, message);
        enqueue("I", message);
    }

    static void warning(String message, Throwable error) {
        if (error == null) Log.w(TAG, message);
        else Log.w(TAG, message, error);
        enqueue("W", error == null ? message : message + " [" + error.getClass().getSimpleName()
                + "] " + String.valueOf(error.getMessage()));
    }

    private static void enqueue(String level, String message) {
        String timestamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        String singleLine = message.replace('\n', ' ').replace('\r', ' ');
        if (singleLine.length() > 1200) singleLine = singleLine.substring(0, 1200);
        synchronized (LOCK) {
            if (queue.size() == MAX_QUEUED) queue.removeFirst();
            queue.addLast(new Entry(++sequence, timestamp + " " + level + " " + singleLine));
            schedule();
        }
    }

    private static void schedule() {
        if (scheduled || application == null) return;
        scheduled = true;
        worker().postDelayed(FLUSH, 650);
    }

    private static void flush() {
        StringBuilder snapshot = new StringBuilder();
        long last = 0;
        synchronized (LOCK) {
            scheduled = false;
            if (queue.isEmpty()) return;
            for (Entry item : queue) {
                if (snapshot.length() + item.text().length() + 1 > 38_000) break;
                if (snapshot.length() != 0) snapshot.append('\n');
                snapshot.append(item.text());
                last = item.sequence();
            }
        }
        Application app = application;
        if (app == null) return;
        Bundle arguments = new Bundle();
        arguments.putString("lines", snapshot.toString());
        try {
            Bundle result = app.getContentResolver().call(Settings.URI, "appendDiagnostics", null, arguments);
            if (result == null || !result.getBoolean("stored")) return;
            synchronized (LOCK) {
                while (!queue.isEmpty() && queue.getFirst().sequence() <= last) queue.removeFirst();
                if (!queue.isEmpty()) schedule();
            }
        } catch (RuntimeException unavailable) {
            // Logcat is available even when Android can't resolve the module's settings provider.
        }
    }

    private Diagnostics() {}
}
