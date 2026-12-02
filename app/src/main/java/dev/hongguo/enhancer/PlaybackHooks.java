package dev.hongguo.enhancer;

import android.app.Activity;
import android.app.AndroidAppHelper;
import android.app.Application;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCrypto;
import android.media.MediaDescrambler;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;

import java.lang.reflect.Member;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

final class PlaybackHooks {
    private static final String TAG = ModuleEntry.TAG;
    private static final String SWAP = "hongguo.surface.swap";
    private static final AtomicInteger IDS = new AtomicInteger();
    private final Map<Object, Engine> engines = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Session> players = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, Session> outputs = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, Session> decoderInputs = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<MediaCodec, Session> codecs = Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<Engine> bindingEngine = new ThreadLocal<>();
    private final ThreadLocal<Boolean> restoring = new ThreadLocal<>();
    private final ViewTargets targets;
    private final String apkPath;
    private XSharedPreferences legacySettings;
    private volatile Settings latest;
    private boolean observingSettings;
    private boolean observingActivities;

    private static final class Engine {
        volatile Resolution.Size source;
        volatile boolean protectedOrHdr;
        volatile Session session;
    }

    private record Swap(Session previous, Session replacement, Surface original) {}

    PlaybackHooks(ClassLoader loader, String apkPath) {
        this.apkPath = apkPath;
        targets = new ViewTargets(this::viewSecured, this::surfaceDestroyed, this::screenChanged);
        Class<?> engine = XposedHelpers.findClassIfExists(ModuleEntry.ENGINE, loader);
        Class<?> player = XposedHelpers.findClassIfExists(ModuleEntry.PLAYER, loader);
        if (engine == null || player == null) {
            Diagnostics.warning("TTVideoEngine unavailable; original playback", null);
            return;
        }

        hookEngine(engine);
        hookPlayer(player);
        hookCodecs();
        Diagnostics.info("TTPlayer surface hooks installed");
    }

    private void hookEngine(Class<?> type) {
        XC_MethodHook binding = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                param.setObjectExtra("previousEngine", bindingEngine.get());
                bindingEngine.set(engine(param.thisObject));
            }
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Engine previous = (Engine) param.getObjectExtra("previousEngine");
                if (previous != null) bindingEngine.set(previous);
                else bindingEngine.remove();
            }
        };
        XposedBridge.hookAllMethods(type, "_doSetPlayerSurface", binding);
        XposedBridge.hookAllMethods(type, "_doSetPlayerSurfaceTimeOut", binding);
        XposedBridge.hookAllMethods(type, "setDisplayVideoSize", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 2 || !(param.args[0] instanceof Integer width)
                        || !(param.args[1] instanceof Integer height) || width <= 0 || height <= 0) return;
                Engine engine = engine(param.thisObject);
                Resolution.Size next = new Resolution.Size(width, height);
                if (!next.equals(engine.source)) {
                    engine.source = next;
                    Session current = engine.session;
                    Render render = current == null ? null : current.render;
                    if (render != null) render.renderer.sourceChanged(next);
                }
            }
        });
        XposedBridge.hookAllMethods(type, "_logFirstFrame", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session current = engine(param.thisObject).session;
                Render render = current == null ? null : current.render;
                if (render != null) render.renderer.expectFirstFrame(1200);
            }
        });
    }

    private Engine engine(Object owner) {
        synchronized (engines) {
            return engines.computeIfAbsent(owner, ignored -> new Engine());
        }
    }

    private void hookPlayer(Class<?> type) {
        XC_MethodHook output = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) { prepareSwap(param); }
            @Override protected void afterHookedMethod(MethodHookParam param) { finishSwap(param); }
        };
        XposedBridge.hookAllMethods(type, "setVideoSurface", output);
        XposedBridge.hookAllMethods(type, "setVideoSurfaceTimeOut", output);
        XposedBridge.hookAllMethods(type, "start", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = players.get(param.thisObject);
                if (session != null && !param.hasThrowable()) session.owner.post(() -> session.playing(true));
            }
        });
        XposedBridge.hookAllMethods(type, "pause", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = players.get(param.thisObject);
                if (session != null && !param.hasThrowable()) session.owner.post(() -> session.playing(false));
            }
        });

        XC_MethodHook release = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = players.remove(param.thisObject);
                if (session != null) session.close();
            }
        };
        XposedBridge.hookAllMethods(type, "release", release);
        XposedBridge.hookAllMethods(type, "reset", release);
    }

    private void prepareSwap(XC_MethodHook.MethodHookParam param) {
        if (Boolean.TRUE.equals(restoring.get()) || param.args.length == 0
                || (param.args[0] != null && !(param.args[0] instanceof Surface))) return;
        Surface original = (Surface) param.args[0];
        if (decoderInputs.containsKey(original)) return;
        Session old = players.get(param.thisObject);
        if (old != null && old.original == original && old.generation == old.target.generation
                && outputs.get(original) == old) {
            Render render = old.render;
            if (render != null && !old.restoringOriginal) param.args[0] = render.input;
            return;
        }
        if (old != null) param.setObjectExtra(SWAP, new Swap(old, null, original));
        if (original == null || !original.isValid()) return;
        ViewTargets.Target target = targets.get(original);
        if (target == null || target.secure || target.screen == null) {
            Diagnostics.info("original: " + (target == null ? "unregistered surface"
                    : target.secure ? "secure surface" : "display not ready"));
            return;
        }
        String scene = target.scene();
        if (!scene.equals("episodes") && !scene.equals("feed")) {
            Log.d(TAG, "original: scene=" + scene);
            return;
        }
        Application app = AndroidAppHelper.currentApplication();
        if (app == null) return;
        Engine source = bindingEngine.get();
        if (source == null && old != null) source = old.engine;
        if (source == null || source.protectedOrHdr) {
            Diagnostics.info("original scene=" + scene + ": player unsupported or protected");
            return;
        }
        Settings prefs = observeSettings(app);
        Session candidate = new Session(param, app, source, original, target, prefs, scene);
        if (prefs.mode() != Settings.ORIGINAL) {
            Render next = candidate.prepareRender(prefs);
            if (next != null) param.args[0] = next.input;
            else candidate.blockedMode = prefs.mode();
        }
        param.setObjectExtra(SWAP, new Swap(old, candidate, original));
        if (candidate.render == null) {
            param.setObjectExtra("hongguo.original.output", outputs.put(original, candidate));
        }
    }

    private void finishSwap(XC_MethodHook.MethodHookParam param) {
        if (!(param.getObjectExtra(SWAP) instanceof Swap swap)) return;
        Session next = swap.replacement();
        boolean success = !param.hasThrowable()
                && (!(param.getResult() instanceof Integer code) || code >= 0);
        if (!success && next != null && next.render != null) {
            next.detach(next.render);
            next.blockedMode = next.applied.mode();
            Object[] args = param.args.clone();
            args[0] = swap.original();
            param.setObjectExtra("hongguo.original.output", outputs.put(swap.original(), next));
            try {
                Object result = callOriginal(param.method, param.thisObject, args);
                param.setResult(result);
                success = setterSucceeded(result);
                Diagnostics.info(next.name + " native binding fallback accepted=" + success);
            } catch (Throwable failure) {
                param.setThrowable(failure);
            }
        }
        Session originalOutput = (Session) param.getObjectExtra("hongguo.original.output");
        if (!success) {
            if (next != null) {
                next.close();
                if (originalOutput != null) outputs.putIfAbsent(swap.original(), originalOutput);
            }
            return;
        }
        if (swap.previous() != null) {
            players.remove(param.thisObject, swap.previous());
            swap.previous().close();
        }
        if (next != null) {
            Session displaced = outputs.put(next.original, next);
            if (displaced == next) displaced = originalOutput;
            players.put(param.thisObject, next);
            next.engine.session = next;
            Render displacedRender = displaced == null ? null : displaced.render;
            if (displaced != null && displaced != next) displaced.close();
            Session bound = next;
            if (displacedRender == null) bound.onBound();
            else displacedRender.renderer.afterClose(() -> bound.owner.post(bound::onBound));
        }
    }

    private Object callOriginal(Member method, Object player, Object[] args) throws Throwable {
        restoring.set(true);
        try {
            return XposedBridge.invokeOriginalMethod(method, player, args);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        } finally {
            restoring.remove();
        }
    }

    private static boolean setterSucceeded(Object result) {
        return !(result instanceof Integer code) || code >= 0;
    }

    private synchronized Settings observeSettings(Application app) {
        if (!observingActivities) {
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityResumed(Activity activity) {
                    refreshSettings(app);
                    resetVisiblePerformance(activity, true);
                }

                @Override public void onActivityStopped(Activity activity) {
                    resetVisiblePerformance(activity, false);
                }

                @Override public void onActivityCreated(Activity activity, Bundle state) {}
                @Override public void onActivityStarted(Activity activity) {}
                @Override public void onActivityPaused(Activity activity) {}
                @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
                @Override public void onActivityDestroyed(Activity activity) {}
            });
            observingActivities = true;
        }
        if (!observingSettings) {
            try {
                app.getContentResolver().registerContentObserver(Settings.URI, false,
                        new ContentObserver(new Handler(Looper.getMainLooper())) {
                            @Override public void onChange(boolean selfChange) {
                                refreshSettings(app);
                            }
                        });
                observingSettings = true;
            } catch (RuntimeException unavailable) {
                Log.d(TAG, "Could not observe live preferences", unavailable);
            }
        }
        if (latest == null || !observingSettings) latest = settings(app);
        return latest;
    }

    private synchronized void refreshSettings(Application app) {
        Settings updated = settings(app);
        if (updated.equals(latest)) return;
        latest = updated;
        Diagnostics.info("settings changed " + updated);
        for (Session session : sessions()) session.owner.post(session::applyLatest);
    }

    private void resetVisiblePerformance(Activity activity, boolean visible) {
        for (Session session : sessions()) {
            if (session.target.activity() != activity) continue;
            session.owner.post(() -> {
                if (!session.current()) return;
                Render active = session.render;
                if (active != null) {
                    active.renderer.resetPerformance();
                    if (visible && session.playing) active.renderer.expectFirstFrame(6000);
                    else if (!visible) active.renderer.cancelFirstFrameWatchdog();
                } else if (visible) session.showOriginal();
                if (!visible) {
                    session.owner.removeCallbacks(session.originalStatus);
                    session.indicator.invalidate();
                }
            });
        }
    }

    private Settings settings(Application app) {
        try (Cursor values = app.getContentResolver().query(Settings.URI, null, null, null, null)) {
            if (values != null && values.moveToFirst()) {
                int fallbackColumn = values.getColumnIndex(Settings.AI_FALLBACK);
                return Settings.validated(values.getInt(0), values.getInt(1),
                        values.getInt(2), values.getInt(3) != 0,
                        fallbackColumn < 0 ? Settings.FALLBACK_FSR : values.getInt(fallbackColumn));
            }
        } catch (RuntimeException unavailable) {
            Log.d(TAG, "Preferences provider unavailable; trying LSPosed shared preferences");
        }
        synchronized (this) {
            try {
                if (legacySettings == null) legacySettings = new XSharedPreferences(BuildConfig.APPLICATION_ID, Settings.PREFS);
                legacySettings.reload();
                return Settings.read(legacySettings);
            } catch (RuntimeException unavailable) {
                return Settings.DEFAULT;
            }
        }
    }

    private void hookCodecs() {
        XposedBridge.hookAllMethods(MediaCodec.class, "configure", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length < 3 || !(param.args[0] instanceof MediaFormat format)
                        || !(param.args[1] instanceof Surface surface)) return;
                Session session = decoderInputs.get(surface);
                if (session == null) session = outputs.get(surface);
                if (session == null) return;
                boolean restricted = hdr(format) || securePlayback(format);
                for (Object arg : param.args) {
                    if (arg instanceof MediaCrypto || arg instanceof MediaDescrambler) restricted = true;
                }
                if (restricted) {
                    session.engine.protectedOrHdr = true;
                    if (surface != session.original) {
                        param.args[1] = session.original;
                    }
                    session.returnToOriginal("受保护或 HDR 视频");
                    return;
                }
                codecs.put((MediaCodec) param.thisObject, session);
                updateSource(session, format);
            }
        });
        XposedBridge.hookAllMethods(MediaCodec.class, "getOutputFormat", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = codecs.get(param.thisObject);
                if (session == null || !(param.getResult() instanceof MediaFormat format)) return;
                if (hdr(format)) {
                    session.engine.protectedOrHdr = true;
                    session.returnToOriginal("HDR 视频");
                } else {
                    updateSource(session, format);
                }
            }
        });
        XposedBridge.hookAllMethods(MediaCodec.class, "release", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) { codecs.remove(param.thisObject); }
        });
    }

    private static boolean hdr(MediaFormat format) {
        int transfer = formatInteger(format, MediaFormat.KEY_COLOR_TRANSFER);
        return transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084;
    }

    private static boolean securePlayback(MediaFormat format) {
        try {
            return format.getFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback);
        } catch (IllegalArgumentException absent) {
            return false;
        }
    }

    private static int formatInteger(MediaFormat format, String key) {
        return format.containsKey(key) ? format.getInteger(key) : 0;
    }

    private static void updateSource(Session session, MediaFormat format) {
        int width = formatInteger(format, MediaFormat.KEY_WIDTH);
        int height = formatInteger(format, MediaFormat.KEY_HEIGHT);
        if (width > 0 && height > 0) session.codecSize = new Resolution.Size(width, height);
        if (Build.VERSION.SDK_INT >= 29 && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            Number fps = format.getNumber(MediaFormat.KEY_FRAME_RATE);
            if (fps != null && fps.doubleValue() >= 10 && fps.doubleValue() <= 240) {
                session.nominalFrameInterval = Math.round(1_000_000_000d / fps.doubleValue());
            }
        }
    }

    private void viewSecured(ViewTargets.Target target) {
        for (Session session : sessions()) {
            if (session.target == target) session.returnToOriginal("安全显示表面");
        }
    }

    private void screenChanged(ViewTargets.Target target) {
        for (Session session : sessions()) {
            if (session.target != target) continue;
            Render render = session.render;
            if (render != null) render.renderer.screenChanged();
            else session.owner.post(session::showOriginal);
        }
    }

    private void surfaceDestroyed(Surface surface) {
        for (Session session : sessions()) {
            if (session.original == surface) {
                Object player = session.player.get();
                if (player != null) players.remove(player, session);
                session.close();
            }
        }
    }

    private ArrayList<Session> sessions() {
        synchronized (players) { return new ArrayList<>(players.values()); }
    }

    private final class Session {
        final WeakReference<Object> player;
        final String name;
        final Object[] args;
        final Member setter;
        final Engine engine;
        final Surface original;
        final int generation;
        final ViewTargets.Target target;
        final Handler owner;
        final PowerManager power;
        final StatusIndicator indicator;
        final Runnable originalStatus = this::showOriginal;
        volatile Render render;
        volatile boolean restoringOriginal;
        volatile Resolution.Size codecSize;
        volatile long nominalFrameInterval;
        volatile boolean closed;
        Settings applied;
        int blockedMode = -1;
        boolean playing = true;

        Session(XC_MethodHook.MethodHookParam param, Application app, Engine engine, Surface original,
                ViewTargets.Target target, Settings settings, String scene) {
            player = new WeakReference<>(param.thisObject);
            name = "session=" + IDS.incrementAndGet() + " scene=" + scene;
            this.original = original;
            generation = target.generation;
            this.engine = engine;
            this.target = target;
            args = param.args.clone();
            setter = param.method;
            Looper caller = Looper.myLooper();
            owner = new Handler(caller == null ? Looper.getMainLooper() : caller);
            power = app.getSystemService(PowerManager.class);
            applied = settings;
            indicator = new StatusIndicator(target.view(), settings.detailed());
        }

        boolean current() {
            Object ownerPlayer = player.get();
            return !closed && ownerPlayer != null && players.get(ownerPlayer) == this
                    && outputs.get(original) == this && original.isValid() && target.generation == generation;
        }

        Render prepareRender(Settings prefs) {
            Render next = new Render(this, prefs);
            try {
                next.input = next.renderer.awaitInput();
                decoderInputs.put(next.input, this);
                render = next;
                return next;
            } catch (Exception | LinkageError failure) {
                next.renderer.close();
                Diagnostics.warning(name + " original: EGL initialization unavailable", failure);
                return null;
            }
        }

        void onBound() {
            if (!current()) return;
            Render active = render;
            if (active != null) active.renderer.accepted();
            else {
                owner.post(originalStatus);
            }
            Diagnostics.info(name + " binding source=" + source() + " screen="
                    + target.screen + " settings=" + applied + " enhanced=" + (active != null));
            owner.post(this::applyLatest);
        }

        void playing(boolean value) {
            if (!current()) return;
            boolean changed = playing != value;
            playing = value;
            Render active = render;
            if (active != null) {
                if (changed) active.renderer.resetPerformance();
                if (value) active.renderer.expectFirstFrame(6000);
                else active.renderer.cancelFirstFrameWatchdog();
            } else if (value) showOriginal();
            if (!value) {
                owner.removeCallbacks(originalStatus);
                indicator.invalidate();
            }
        }

        void showOriginal() {
            owner.removeCallbacks(originalStatus);
            if (!current() || render != null || restoringOriginal) return;
            indicator.frame(new StatusIndicator.Frame(source(), target.screen, List.of(), null,
                    VideoAlgorithm.ORIGINAL, null));
            if (playing) owner.postDelayed(originalStatus, 1000);
        }

        Resolution.Size source() { return codecSize == null ? engine.source : codecSize; }

        void applyLatest() {
            Settings wanted = latest;
            if (!current() || wanted == null) return;
            Settings previous = applied;
            applied = wanted;
            indicator.detailed(wanted.detailed());
            if (wanted.mode() != previous.mode() || wanted.aiFallback() != previous.aiFallback()) blockedMode = -1;
            if (restoringOriginal) return;
            Render active = render;
            if (active != null) {
                if (target.secure || engine.protectedOrHdr) {
                    restore(active, "受保护或 HDR 视频", true);
                } else if (wanted.mode() == Settings.ORIGINAL) {
                    restore(active, "切换原画", false);
                } else {
                    active.renderer.settingsChanged(wanted);
                }
                return;
            }
            if (wanted.mode() == Settings.ORIGINAL || wanted.mode() == blockedMode
                    || target.secure || engine.protectedOrHdr) return;
            bindEnhancement(wanted);
        }

        private void bindEnhancement(Settings wanted) {
            Render next = prepareRender(wanted);
            if (next == null) {
                blockedMode = wanted.mode();
                return;
            }
            if (!current() || !wanted.equals(latest) || target.secure || engine.protectedOrHdr) {
                detach(next);
                if (current()) owner.post(this::applyLatest);
                return;
            }
            Object ownerPlayer = player.get();
            Object[] enhancedArgs = args.clone();
            enhancedArgs[0] = next.input;
            owner.removeCallbacks(originalStatus);
            try {
                if (!setterSucceeded(callOriginal(setter, ownerPlayer, enhancedArgs))) {
                    throw new IllegalStateException("Player rejected the enhancement surface");
                }
                next.renderer.accepted();
                if (playing && target.visible) next.renderer.expectFirstFrame(3000);
                Diagnostics.info(name + " live bind enhanced settings=" + wanted);
            } catch (Throwable failure) {
                Diagnostics.warning(name + " live enhancement binding failed", failure);
                restore(next, "增强输出绑定失败", true);
            }
        }

        void returnToOriginal(String reason) {
            owner.post(() -> {
                Render active = render;
                if (active != null && current()) restore(active, reason, true);
            });
        }

        private void restore(Render active, String reason, boolean block) {
            if (restoringOriginal) return;
            restoringOriginal = true;
            if (block) blockedMode = applied.mode();
            indicator.invalidate();
            decoderInputs.remove(active.input);
            active.renderer.afterClose(() -> owner.post(() -> {
                if (!current() || render != active) return;
                render = null;
                restoringOriginal = false;
                Object ownerPlayer = player.get();
                try {
                    if (!setterSucceeded(callOriginal(setter, ownerPlayer, args))) {
                        throw new IllegalStateException("Player rejected the original surface");
                    }
                    showOriginal();
                    Diagnostics.info(name + " restored original surface: " + reason);
                    applyLatest();
                } catch (Throwable failure) {
                    Diagnostics.warning(name + " could not restore player output", failure);
                }
            }));
        }

        private void detach(Render active) {
            if (render == active) render = null;
            decoderInputs.remove(active.input);
            active.renderer.close();
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            owner.removeCallbacks(originalStatus);
            outputs.remove(original, this);
            if (engine.session == this) engine.session = null;
            indicator.close();
            Render active = render;
            if (active != null) detach(active);
        }
    }

    private final class Render implements EglRenderer.Output {
        final Session session;
        final EglRenderer renderer;
        Surface input;

        Render(Session session, Settings settings) {
            this.session = session;
            renderer = new EglRenderer(session.original, settings, this, apkPath, session.name);
        }

        @Override public Resolution.Size screen() { return session.target.screen; }
        @Override public Resolution.Size source() { return session.source(); }
        @Override public long nominalFrameInterval() { return session.nominalFrameInterval; }
        @Override public int thermalStatus() {
            return session.power == null ? 0 : session.power.getCurrentThermalStatus();
        }
        @Override public void frame(StatusIndicator.Frame frame) {
            if (session.render == this && session.current() && !session.restoringOriginal) {
                session.indicator.frame(frame);
            }
        }
        @Override public void failed(String reason) {
            session.owner.post(() -> {
                if (session.render == this && session.current()) session.restore(this, reason, true);
            });
        }
    }
}
