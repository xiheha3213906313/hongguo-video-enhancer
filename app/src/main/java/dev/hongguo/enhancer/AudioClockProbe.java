package dev.hongguo.enhancer;

import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.AudioDeviceInfo;
import android.os.SystemClock;
import java.util.WeakHashMap;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

final class AudioClockProbe {
    static void install() {
        WeakHashMap<Object, Long> lastAudio = new WeakHashMap<>();
        XposedBridge.hookAllMethods(AudioTrack.class, "write", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable() || !due(lastAudio, param.thisObject)) return;
                AudioTrack track = (AudioTrack) param.thisObject;
                AudioTimestamp timestamp = new AudioTimestamp();
                if (track.getTimestamp(timestamp)) {
                    AudioDeviceInfo route = track.getRoutedDevice();
                    Diagnostics.info("audioClock track=" + System.identityHashCode(track)
                            + " rate=" + track.getSampleRate() + " frames=" + timestamp.framePosition
                            + " monotonicNs=" + timestamp.nanoTime + " sampleNs=" + System.nanoTime()
                            + " route=" + (route == null ? 0 : route.getType()));
                } else {
                    Diagnostics.info("audioClock timestamp unavailable");
                }
            }
        });

        WeakHashMap<Object, Long> lastVideo = new WeakHashMap<>();
        XposedBridge.hookAllMethods(MediaCodec.class, "releaseOutputBuffer", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 2 || !(param.args[1] instanceof Long timestamp)
                        || !due(lastVideo, param.thisObject)) return;
                Diagnostics.info("videoClock codec=" + System.identityHashCode(param.thisObject)
                        + " releaseTimestampNs=" + timestamp + " sampleNs=" + System.nanoTime());
            }
        });
    }

    private static boolean due(WeakHashMap<Object, Long> previous, Object owner) {
        long now = SystemClock.elapsedRealtime();
        synchronized (previous) {
            if (now - previous.getOrDefault(owner, -1000L) < 1000) return false;
            previous.put(owner, now);
            return true;
        }
    }

    private AudioClockProbe() {}
}
