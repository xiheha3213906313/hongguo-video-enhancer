package dev.hongguo.enhancer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

public final class SettingsProvider extends ContentProvider {
    private static final long ACTIVE_TIMEOUT_MS = 2800;
    private static final long RECENT_TIMEOUT_MS = 5 * 60_000L;
    private String lastAlgorithm;
    private boolean reporting;
    private long activeAt;

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        checkCaller();
        if (Settings.ACTIVE_URI.equals(uri)) return active();
        if (!Settings.URI.equals(uri)) throw new IllegalArgumentException("Unknown URI");
        Settings settings = Settings.read(Settings.preferences(getContext()));
        RemotePreferences remote = RemotePreferences.read(getContext());
        MatrixCursor result = new MatrixCursor(new String[]{Settings.MODEL_KEY, "input", "output", "detailed",
                Settings.FSRCNN_FALLBACK_KEY, "remoteProfile", "remoteUpload", "remoteDownload", "remoteRevision"}, 1);
        result.addRow(new Object[]{settings.model().storedValue, settings.input(), settings.output(),
                settings.detailed() ? 1 : 0, settings.fsrcnnFallback(), remote.profile(), remote.uploadMbps(),
                remote.downloadMbps(), RemotePreferences.revision(getContext())});
        return result;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        if ("reportAlgorithm".equals(method) && Settings.TARGET.equals(getCallingPackage())) {
            reportAlgorithm(arg);
            return Bundle.EMPTY;
        }
        if (!"appendDiagnostics".equals(method) || extras == null) {
            throw new IllegalArgumentException("Unknown provider operation");
        }
        String lines = extras.getString("lines");
        Bundle result = new Bundle();
        if (lines == null || lines.isEmpty() || lines.length() > 40_000) return result;
        try {
            LocalLog.append(getContext(), lines);
            result.putBoolean("stored", true);
        } catch (java.io.IOException failure) {
            Log.w("HongguoSR", "Could not store diagnostics", failure);
        }
        return result;
    }

    private synchronized Cursor active() {
        MatrixCursor result = new MatrixCursor(new String[]{"algorithm", "active"}, 1);
        long age = SystemClock.elapsedRealtime() - activeAt;
        if (lastAlgorithm != null && age < RECENT_TIMEOUT_MS) {
            result.addRow(new Object[]{lastAlgorithm, reporting && age < ACTIVE_TIMEOUT_MS ? 1 : 0});
        }
        return result;
    }

    private synchronized void reportAlgorithm(String name) {
        reporting = name != null;
        if (reporting) {
            lastAlgorithm = VideoAlgorithm.valueOf(name).label;
            activeAt = SystemClock.elapsedRealtime();
        }
    }

    private void checkCaller() {
        if (Binder.getCallingUid() != Process.myUid() && !Settings.TARGET.equals(getCallingPackage())) {
            throw new SecurityException("Caller is outside the module scope");
        }
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
