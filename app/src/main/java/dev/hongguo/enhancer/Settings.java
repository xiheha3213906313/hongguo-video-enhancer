package dev.hongguo.enhancer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

record Settings(UpscaleModel model, int input, int output, boolean detailed, int fsrcnnFallback,
        RemoteOptions remote) {
    record RemoteOptions(int profile, int upload, int download, long revision, boolean paired) {}

    Settings(UpscaleModel model, int input, int output, boolean detailed, int fsrcnnFallback) {
        this(model, input, output, detailed, fsrcnnFallback, new RemoteOptions(540, 0, 0, 0, false));
    }
    static final String TARGET = "com.phoenix.read";
    static final String PREFS = "video";
    static final Uri URI = Uri.parse("content://dev.hongguo.enhancer.settings/options");
    static final Uri ACTIVE_URI = Uri.withAppendedPath(URI, "active");
    static final int KEEP_MODEL = 0;
    static final int FALLBACK_FSR = 1;
    static final int FALLBACK_ORIGINAL = 2;
    // These keys are shared with existing installs and with the injected process.
    static final String MODEL_KEY = "mode";
    static final String FSRCNN_FALLBACK_KEY = "aiFallback";
    static final Settings DEFAULT = new Settings(UpscaleModel.FSR_1, 720, 1080, false, KEEP_MODEL);

    static Settings validated(int model, int input, int output, boolean detailed, int fsrcnnFallback) {
        if (input < 540) input = DEFAULT.input();
        if (output != 0 && output != 1080 && output != 1440 && output != 2160) {
            output = DEFAULT.output();
        }
        if (fsrcnnFallback < KEEP_MODEL || fsrcnnFallback > FALLBACK_ORIGINAL) fsrcnnFallback = KEEP_MODEL;
        return new Settings(UpscaleModel.fromStoredValue(model), input, output, detailed, fsrcnnFallback);
    }

    static Settings read(SharedPreferences preferences) {
        return validated(preferences.getInt(MODEL_KEY, DEFAULT.model().storedValue),
                preferences.getInt("input", DEFAULT.input()),
                preferences.getInt("output", DEFAULT.output()),
                preferences.getBoolean("detailed", false),
                preferences.getInt(FSRCNN_FALLBACK_KEY,
                        preferences.contains(MODEL_KEY) ? FALLBACK_FSR : KEEP_MODEL));
    }

    Settings withModel(UpscaleModel selected) {
        return model == selected ? this : new Settings(selected, input, output, detailed, fsrcnnFallback, remote);
    }

    Settings withRemote(RemoteOptions options) {
        return new Settings(model, input, output, detailed, fsrcnnFallback, options);
    }

    @SuppressWarnings("deprecation")
    static SharedPreferences preferences(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_WORLD_READABLE);
        } catch (SecurityException unsupported) {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }
    }

    void save(Context context) {
        preferences(context).edit().putInt(MODEL_KEY, model.storedValue).putInt("input", input)
                .putInt("output", output).putBoolean("detailed", detailed)
                .putInt(FSRCNN_FALLBACK_KEY, fsrcnnFallback).apply();
        context.getContentResolver().notifyChange(URI, null, 0);
    }
}
