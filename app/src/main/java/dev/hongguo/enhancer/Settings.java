package dev.hongguo.enhancer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

record Settings(int mode, int input, int output, boolean detailed, int aiFallback) {
    static final String TARGET = "com.phoenix.read";
    static final String PREFS = "video";
    static final Uri URI = Uri.parse("content://dev.hongguo.enhancer.settings/options");
    static final Uri ACTIVE_URI = Uri.withAppendedPath(URI, "active");
    static final int ORIGINAL = 0;
    static final int GPU = 1;
    static final int AI = 2;
    static final int KEEP_MODEL = 0;
    static final int FALLBACK_FSR = 1;
    static final int FALLBACK_ORIGINAL = 2;
    static final String AI_FALLBACK = "aiFallback";
    static final Settings DEFAULT = new Settings(GPU, 720, 1080, false, KEEP_MODEL);

    static Settings validated(int mode, int input, int output, boolean detailed, int aiFallback) {
        if (mode < ORIGINAL || mode > AI) mode = DEFAULT.mode();
        if (input < 540) input = DEFAULT.input();
        if (output != 0 && output != 1080 && output != 1440 && output != 2160) {
            output = DEFAULT.output();
        }
        if (aiFallback < KEEP_MODEL || aiFallback > FALLBACK_ORIGINAL) aiFallback = KEEP_MODEL;
        return new Settings(mode, input, output, detailed, aiFallback);
    }

    static Settings read(SharedPreferences preferences) {
        return validated(preferences.getInt("mode", DEFAULT.mode()),
                preferences.getInt("input", DEFAULT.input()),
                preferences.getInt("output", DEFAULT.output()),
                preferences.getBoolean("detailed", false),
                preferences.getInt(AI_FALLBACK, preferences.contains("mode") ? FALLBACK_FSR : KEEP_MODEL));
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
        preferences(context).edit().putInt("mode", mode).putInt("input", input)
                .putInt("output", output).putBoolean("detailed", detailed).putInt(AI_FALLBACK, aiFallback).apply();
        context.getContentResolver().notifyChange(URI, null, 0);
    }
}
