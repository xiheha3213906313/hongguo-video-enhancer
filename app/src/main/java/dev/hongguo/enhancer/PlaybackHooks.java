package dev.hongguo.enhancer;

import android.app.Activity;
import android.content.Context;
import android.app.AndroidAppHelper;
import android.app.Application;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

final class PlaybackHooks implements CodecObserver.Listener {
    private static final String TAG = ModuleEntry.TAG;
    private static final String SWAP = "hongguo.surface.swap";
    private static final String REUSED = "hongguo.surface.reused";
    private static final AtomicInteger IDS = new AtomicInteger();
    private final Map<Object, Engine> engines = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Engine> playerEngines = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, WeakReference<Engine>> displayEngines =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, Engine> textureEngines = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, WeakReference<Surface>> playerTextureInputs =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Engine> windowEngines = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, WeakReference<Object>> playerWindows =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Session> players = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ViewTargets.Target, Session> outputs = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, EglRenderer> windowRenderers = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, Session> decoderInputs = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<MediaCodec, CodecBinding> codecs = Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<Engine> bindingEngine = new ThreadLocal<>();
    private final ThreadLocal<Boolean> restoring = new ThreadLocal<>();
    private final ViewTargets targets;
    private final PlaybackComparison comparison;
    private final Set<Class<?>> installed = new HashSet<>();
    private volatile Class<?> textureSurfaceClass;
    private volatile Class<?> engineClass;
    private volatile Class<?> playerClass;
    private volatile NativePlaybackWindow nativeWindow;
    private String lastRoutes;
    private final String apkPath;
    private XSharedPreferences legacySettings;
    private UpscaleModel comparisonModel;
    private Settings savedSettings;
    private volatile Settings latest = Settings.DEFAULT;
    private boolean observingSettings;
    private boolean observingActivities;

    private static final class Engine {
        volatile Resolution.Size source;
        volatile long nominalFrameInterval;
        volatile boolean protectedOrHdr;
        volatile boolean textureHdr;
        volatile CodecBinding codec;
        volatile boolean remoteSdr;
        volatile Session session;

        boolean restricted() { return protectedOrHdr || textureHdr; }
    }

    private record Swap(Session previous, Session replacement, Surface original) {}
    private static final class CodecBinding {
        final WeakReference<Surface> display;
        volatile PlaybackFormat format;
        volatile Engine engine;
        volatile boolean started;

        CodecBinding(Surface surface, PlaybackFormat format) {
            display = new WeakReference<>(surface);
            this.format = format;
        }

        boolean feeds(Session session, Surface renderInput) {
            Surface surface = display.get();
            if (surface == null || engine != session.engine || engine.session != session) return false;
            return surface == session.original || surface == renderInput
                    || (session.path == OutputPath.TEXTURE && surface == session.player.get());
        }
    }

    private enum OutputPath {
        PLAYER("TTPlayer"), TEXTURE("TextureRender"), WINDOW("TTWindowClient"), CODEC("MediaCodec");

        final String label;

        OutputPath(String label) { this.label = label; }
    }

    PlaybackHooks(ClassLoader loader, String apkPath) {
        this.apkPath = apkPath;
        targets = new ViewTargets(this::viewSecured, this::surfaceDestroyed, this::targetChanged);
        comparison = BuildConfig.DEBUG && "debug".equals(BuildConfig.BUILD_TYPE)
                ? new PlaybackComparison(this::comparisonVideo, () -> latest.model(), this::selectComparisonModel)
                : null;
        ModuleEntry.optional("application attach", () ->
                hookMethods(Application.class, "attach", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.thisObject instanceof Application attached
                        && Settings.TARGET.equals(attached.getPackageName())) {
                    observeActivities(attached);
                    discover(attached.getClassLoader());
                }
            }
        }));
        Application app = AndroidAppHelper.currentApplication();
        if (app != null) observeActivities(app);
        ModuleEntry.optional("MediaCodec", () -> CodecObserver.install(this));
        discover(loader);
    }

    // Hongguo can install its player loader after handleLoadPackage. Missing optional types
    // must never disable other playback routes or cause duplicate hook registration.
    private synchronized void discover(ClassLoader loader) {
        if (loader == null) return;
        if (engineClass == null) engineClass = ModuleEntry.find(loader, ModuleEntry.ENGINE);
        if (playerClass == null) playerClass = ModuleEntry.find(loader, ModuleEntry.PLAYER);
        if (textureSurfaceClass == null) textureSurfaceClass = ModuleEntry.find(loader, ModuleEntry.VIDEO_SURFACE);
        if (playerClass != null && nativeWindow == null) {
            ModuleEntry.optional("TTWindowClient lookup", () -> nativeWindow = NativePlaybackWindow.find(loader, playerClass));
        }
        if (engineClass != null && installed.add(engineClass)) {
            ModuleEntry.optional("TTVideoEngine", () -> hookEngine(engineClass));
        }
        if (playerClass != null && installed.add(playerClass)) {
            ModuleEntry.optional("TTPlayer", () -> hookPlayer(playerClass));
        }
        if (textureSurfaceClass != null && installed.add(textureSurfaceClass)) {
            ModuleEntry.optional("TextureRender", () -> hookTextureOutput(textureSurfaceClass));
        }
        if (nativeWindow != null && installed.add(nativeWindow.type)) {
            ModuleEntry.optional("TTWindowClient", this::hookNativeWindow);
        }
        String routes = "engine=" + (engineClass != null) + " player=" + (playerClass != null)
                + " texture=" + (textureSurfaceClass != null) + " window=" + (nativeWindow != null);
        if (!routes.equals(lastRoutes)) {
            lastRoutes = routes;
            Diagnostics.info("playback classes " + routes);
        }
        String component = textureSurfaceClass != null ? "发现 TextureRender"
                : nativeWindow != null ? "发现 TTWindowClient"
                : playerClass != null ? "发现 TTPlayer" : "等待系统视频解码器";
        Diagnostics.reportModule(component);
    }

    private static Set<XC_MethodHook.Unhook> hookMethods(Class<?> type, String method, XC_MethodHook callback) {
        try {
            return XposedBridge.hookAllMethods(type, method, callback);
        } catch (LinkageError | RuntimeException unavailable) {
            Diagnostics.warning("optional hook unavailable: " + type.getName() + "." + method, unavailable);
            return Collections.emptySet();
        }
    }

    private void hookEngine(Class<?> type) {
        XC_MethodHook binding = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                param.setObjectExtra("previousEngine", bindingEngine.get());
                Engine engine = engine(param.thisObject);
                bindingEngine.set(engine);
                if (param.args.length == 0) return;
                Object output = param.args[0];
                Surface surface = output instanceof SurfaceHolder holder ? holder.getSurface()
                        : output instanceof Surface direct ? direct : null;
                if (nativeWindow != null && nativeWindow.type.isInstance(output)) {
                    windowEngines.put(output, engine);
                    surface = nativeWindow.surface(output);
                }
                if (surface != null && !isTextureInput(surface)) {
                    displayEngines.put(surface, new WeakReference<>(engine));
                }
            }
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Engine previous = (Engine) param.getObjectExtra("previousEngine");
                if (previous != null) bindingEngine.set(previous);
                else bindingEngine.remove();
            }
        };
        hookMethods(type, "setSurface", binding);
        hookMethods(type, "setSurfaceSync", binding);
        hookMethods(type, "setSurfaceHolder", binding);
        hookMethods(type, "_doSetSurface", binding);
        hookMethods(type, "_doSetSurfaceTimeOut", binding);
        hookMethods(type, "_doSetSurfaceHolder", binding);
        hookMethods(type, "_doExternalWindowUseSurface", binding);
        hookMethods(type, "_doSetWindowClient", binding);
        hookMethods(type, "_doSetPlayerSurface", binding);
        hookMethods(type, "_doSetPlayerSurfaceTimeOut", binding);
        hookMethods(type, "setDisplayVideoSize", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                updateEngineSource(engine(param.thisObject), param.args);
            }
        });
        hookMethods(type, "onMediaPlayerVideoSizeChanged", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length == 3) updateEngineSource(engine(param.thisObject), param.args[1], param.args[2]);
            }
        });
        hookMethods(type, "initTextureRender", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.getResult() instanceof Surface surface && isTextureInput(surface)) {
                    textureEngines.put(surface, engine(param.thisObject));
                }
            }
        });
        hookMethods(type, "_setHDRInfoToTexturerender", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 2 || !(param.args[1] instanceof Integer hdrType)) return;
                Engine engine = engine(param.thisObject);
                engine.textureHdr = hdrType > 0;
                Session session = engine.session;
                if (engine.textureHdr && session != null) session.returnToOriginal("HDR 视频");
            }
        });
        hookMethods(type, "_logFirstFrame", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session current = engine(param.thisObject).session;
                Render render = current == null ? null : current.render;
                if (render != null && current.playing && current.foreground && current.target.visible) {
                    render.renderer.expectFirstFrame(1200);
                }
            }
        });
    }

    private Engine engine(Object owner) {
        synchronized (engines) {
            return engines.computeIfAbsent(owner, ignored -> new Engine());
        }
    }

    private static void updateEngineSource(Engine engine, Object[] args) {
        if (args.length == 2) updateEngineSource(engine, args[0], args[1]);
    }

    private static void updateEngineSource(Engine engine, Object w, Object h) {
        if (engine == null || !(w instanceof Integer width) || !(h instanceof Integer height)
                || width <= 0 || height <= 0) return;
        updateEngineSource(engine, new Resolution.Size(width, height));
    }

    private static void updateEngineSource(Engine engine, Resolution.Size next) {
        if (next.equals(engine.source)) return;
        engine.source = next;
        Session current = engine.session;
        Render render = current == null ? null : current.render;
        if (render != null) render.renderer.sourceChanged(next);
    }

    private static void restrictEngine(Engine engine, String reason) {
        engine.remoteSdr = false;
        engine.protectedOrHdr = true;
        Session session = engine.session;
        if (session != null) session.returnToOriginal(reason);
    }

    private void hookPlayer(Class<?> type) {
        XC_MethodHook output = outputHook(false, null);
        hookMethods(type, "setVideoSurface", output);
        hookMethods(type, "setVideoSurfaceTimeOut", output);
        hookMethods(type, "start", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = sessionForPlayer(param.thisObject);
                if (session != null && !param.hasThrowable() && setterSucceeded(param.getResult())) {
                    session.owner.post(() -> session.playing(true));
                }
            }
        });
        XC_MethodHook stop = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = sessionForPlayer(param.thisObject);
                if (session != null && !param.hasThrowable() && setterSucceeded(param.getResult())) {
                    session.owner.post(() -> session.playing(false));
                }
            }
        };
        hookMethods(type, "pause", stop);
        hookMethods(type, "stop", stop);
        hookMethods(type, "seekTo", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                Session session = sessionForPlayer(param.thisObject);
                Render active = session == null ? null : session.render;
                if (active != null) active.renderer.resetRemote();
            }
        });

        XC_MethodHook release = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.method.getName().equals("release")) playerEngines.remove(param.thisObject);
                playerTextureInputs.remove(param.thisObject);
                closePlayerWindow(param.thisObject, "player " + param.method.getName());
                Session session = players.remove(param.thisObject);
                if (session != null) session.close("player " + param.method.getName());
            }
        };
        hookMethods(type, "release", release);
        hookMethods(type, "prevClose", release);
        hookMethods(type, "reset", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Session session = sessionForPlayer(param.thisObject);
                if (session != null && !param.hasThrowable() && setterSucceeded(param.getResult())) {
                    session.playbackReset();
                }
            }
        });
        hookMethods(type, "prepare", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                Session session = players.get(param.thisObject);
                if (session != null) session.rebindAfterReset(param.thisObject);
            }
        });
    }

    private void hookTextureOutput(Class<?> type) {
        Class<?> texture = ModuleEntry.find(type.getClassLoader(), ModuleEntry.VIDEO_SURFACE_TEXTURE);
        Method update = texture == null ? null : XposedHelpers.findMethodExactIfExists(texture, "updateSurface", Surface.class);
        Field owner = texture == null ? null : XposedHelpers.findFieldIfExists(texture, "mOffScreenSurface");
        boolean hooked = false;
        if (update != null && owner != null && type.isAssignableFrom(owner.getType())) {
            // A renderer reset can call updateSurface directly.
            try {
                XposedBridge.hookMethod(update, outputHook(true, owner));
                hooked = true;
                Diagnostics.info("TextureRender display hook installed via VideoSurfaceTexture.updateSurface");
            } catch (LinkageError | RuntimeException unavailable) {
                Diagnostics.warning("TextureRender updateSurface hook unavailable", unavailable);
            }
        }
        if (!hooked) {
            if (hookMethods(type, "updateRenderSurface", outputHook(true, null)).isEmpty()) return;
            Diagnostics.info("TextureRender display hook installed via VideoSurface.updateRenderSurface");
        }
        hookMethods(type, "setExtraRenderSurface", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 2 || !(param.args[0] instanceof Surface surface)) return;
                ViewTargets.Destination destination = targets.get(surface);
                ViewTargets.Target target = destination == null ? null : destination.target();
                Diagnostics.info("TextureRender extra output action=" + param.args[1]
                        + " surface=" + System.identityHashCode(surface)
                        + " owner=" + System.identityHashCode(param.thisObject)
                        + (target == null ? " view=unregistered" : " " + describe(target)));
            }
        });
        hookMethods(type, "getRenderSurface", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.getResult() instanceof Surface input)) return;
                Session session = decoderInputs.get(input);
                if (session == null || session.path != OutputPath.TEXTURE || session.player.get() != param.thisObject
                        || session.closed || !session.destinationValid()) return;
                // The app checks display Surface identity to finish the feed-to-episodes handoff.
                param.setResult(session.original);
                if (session.reportedDisplaySurface.compareAndSet(false, true)) {
                    Diagnostics.info(session.name + " TextureRender reported original display surface");
                }
            }
        });
        hookMethods(type, "updateTexDimension", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                updateEngineSource(textureEngines.get(param.thisObject), param.args);
            }
        });
        hookMethods(type, "release", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                textureEngines.remove(param.thisObject);
                Session session = players.remove(param.thisObject);
                if (session != null) session.close("TextureRender released");
            }
        });
    }

    private void hookNativeWindow() {
        hookMethods(nativeWindow.type, "bindPlayer", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.args.length == 1 && param.args[0] != null) {
                    adoptWindow(param.thisObject, param.args[0], null);
                }
            }
        });
        XposedBridge.hookMethod(nativeWindow.windowAvailable, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && !Boolean.TRUE.equals(restoring.get())
                        && param.args[0] instanceof Surface surface) {
                    adoptWindow(param.thisObject, null, surface);
                }
            }
        });
        hookMethods(nativeWindow.type, "windowDestroyInternal", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(restoring.get())) return;
                Object player = nativeWindow.player(param.thisObject);
                WeakReference<Object> binding = player == null ? null : playerWindows.get(player);
                if (binding != null && binding.get() == param.thisObject) playerWindows.remove(player, binding);
                Session session = players.get(param.thisObject);
                if (session != null) session.close("native window detached");
            }
        });
        Diagnostics.info("TTWindowClient display hook installed");
    }

    private void adoptWindow(Object window, Object expectedPlayer, Surface created) {
        ReentrantLock lock = nativeWindow.lock(window);
        lock.lock();
        try {
            Object player = nativeWindow.player(window);
            if (player == null || (expectedPlayer != null && expectedPlayer != player)) return;
            Surface original = nativeWindow.surface(window);
            if (created != null && created != original) return;
            Engine engine = bindingEngine.get();
            if (engine == null) engine = windowEngines.get(window);
            if (engine == null) engine = playerEngines.get(player);
            if (engine == null && original != null) engine = displayEngine(original);
            if (engine == null) engine = new Engine();
            windowEngines.put(window, engine);
            playerEngines.put(player, engine);

            Session old = players.get(window);
            long handle = nativeWindow.handle(window);
            if (handle == 0 || original == null || !original.isValid()) {
                if (old != null) old.close("native window unavailable");
                return;
            }
            rememberWindow(window, player, engine);
            if (created == null && old != null) {
                if (old.engine == engine && old.original == original && old.nativePlayer.get() == player
                        && old.current()) return;
                Render render = old.render;
                if (render != null) {
                    // Binding a different player can reuse the existing native window handle.
                    old.close("native window player changed");
                    render.renderer.whenClosed(() -> old.owner.post(
                            () -> restoreWindowForPlayer(window, player, handle, original)));
                    return;
                }
            }
            Session next = eligibleSession(window, window, nativeWindow.windowAvailable, new Object[]{original}, original,
                    engine, OutputPath.WINDOW);
            if (next != null) bindSession(window, next, null);
            else if (old != null) old.close("native window changed display");
        } finally {
            lock.unlock();
        }
    }

    private void restoreWindowForPlayer(Object window, Object player, long handle, Surface original) {
        ReentrantLock lock = nativeWindow.lock(window);
        lock.lock();
        try {
            if (nativeWindow.player(window) != player || nativeWindow.handle(window) != handle
                    || nativeWindow.surface(window) != original || !original.isValid()) return;
            nativeWindow.windowAvailable.invoke(window, original);
            ViewTargets.Destination destination = targets.get(original);
            View view = destination == null ? null : destination.target().view();
            if (view != null) nativeWindow.updateSize(window, view.getWidth(), view.getHeight());
        } catch (ReflectiveOperationException failure) {
            Diagnostics.warning("could not restore native window for replacement player", failure);
        } finally {
            lock.unlock();
        }
    }

    private void rememberWindow(Object window, Object player, Engine engine) {
        WeakReference<Object> previous = playerWindows.put(player, new WeakReference<>(window));
        Object previousWindow = previous == null ? null : previous.get();
        if (previousWindow != null && previousWindow != window) {
            Session session = players.get(previousWindow);
            if (session != null && nativeWindow.player(previousWindow) == player) session.close("player changed window");
        }
        Session direct = players.get(player);
        if (direct != null) direct.close("player switched to native window");
        WeakReference<Surface> input = playerTextureInputs.remove(player);
        Surface texture = input == null ? null : input.get();
        Session textureSession = texture == null ? null : players.get(texture);
        if (textureSession != null && textureSession.engine == engine) {
            textureSession.close("player switched to native window");
        }
    }

    private void closePlayerWindow(Object player, String reason) {
        WeakReference<Object> binding = playerWindows.remove(player);
        Object window = binding == null ? null : binding.get();
        if (window == null || nativeWindow.player(window) != player) return;
        Session session = players.get(window);
        if (session != null) session.close(reason);
    }

    private XC_MethodHook outputHook(boolean textureOutput, Field textureOwner) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws IllegalAccessException {
                Object owner = textureOwner == null ? param.thisObject : textureOwner.get(param.thisObject);
                if (owner != null) prepareSwap(param, textureOutput, owner);
            }
            @Override protected void afterHookedMethod(MethodHookParam param) { finishSwap(param, textureOutput); }
        };
    }

    private boolean isTextureInput(Surface surface) {
        return textureSurfaceClass != null && textureSurfaceClass.isInstance(surface);
    }

    private Session sessionForPlayer(Object player) {
        Session direct = players.get(player);
        if (direct != null) return direct;
        WeakReference<Surface> input = playerTextureInputs.get(player);
        Surface texture = input == null ? null : input.get();
        Session textureSession = texture == null ? null : players.get(texture);
        if (textureSession != null) return textureSession;
        WeakReference<Object> binding = playerWindows.get(player);
        Object window = binding == null ? null : binding.get();
        return window == null || nativeWindow.player(window) != player ? null : players.get(window);
    }

    private void prepareSwap(XC_MethodHook.MethodHookParam param, boolean textureOutput, Object outputOwner) {
        if (Boolean.TRUE.equals(restoring.get()) || param.args.length == 0
                || (param.args[0] != null && !(param.args[0] instanceof Surface))) return;
        Surface original = (Surface) param.args[0];
        if (decoderInputs.containsKey(original)) return;

        // TextureRender consumes the decoder output and exposes a separate display setter.
        if (textureOutput && !(outputOwner instanceof Surface)) return;
        Surface textureInput = textureOutput ? (Surface) outputOwner : isTextureInput(original) ? original : null;
        Engine source = bindingEngine.get();
        if (source == null && textureInput != null) source = textureEngines.get(textureInput);
        if (source == null && !textureOutput) source = playerEngines.get(param.thisObject);
        if (source == null && original != null) source = displayEngine(original);
        if (source == null && original != null) {
            ViewTargets.Destination existing = targets.get(original);
            Session session = existing == null ? null : outputs.get(existing.target());
            if (session != null && session.original == original && session.path == OutputPath.CODEC) {
                source = session.engine;
            }
        }
        if (source == null && original != null && (textureInput != null || targets.get(original) != null)) {
            source = new Engine();
        }
        if (source != null) {
            if (textureInput != null) textureEngines.put(textureInput, source);
            if (!textureOutput) playerEngines.put(param.thisObject, source);
        }
        Session old = players.get(outputOwner);
        if (old != null && old.original == original && old.engine == source && old.current()) {
            if (old.restoringOriginal) return;
            Render render = old.render;
            if (render != null) {
                param.args[0] = render.input;
                if (old.rebindOnPrepare.get()) param.setObjectExtra(REUSED, old);
                return;
            }
            if (old.awaitingHost) old.owner.post(old::applyLatest);
            if (old.blockedModel == null) return;
        }
        if (old != null || (!textureOutput && (textureInput != null
                || playerTextureInputs.containsKey(param.thisObject) || playerWindows.containsKey(param.thisObject)))) {
            param.setObjectExtra(SWAP, new Swap(old, null, original));
        }
        if (!textureOutput && textureInput != null) return;
        OutputPath path = textureOutput ? OutputPath.TEXTURE : OutputPath.PLAYER;
        Session candidate = eligibleSession(outputOwner, param.thisObject, param.method, param.args, original, source, path);
        if (candidate == null) return;
        Settings prefs = candidate.applied;
        // Preserve the single-setter fast path on a player thread. Never wait for
        // EGL on the UI thread. onBound() can switch the running player later.
        if (!candidate.awaitingHost && usesRenderer(prefs) && Looper.myLooper() != Looper.getMainLooper()) {
            Render next = candidate.prepareInline(prefs);
            if (next != null) param.args[0] = next.input;
        }
        param.setObjectExtra(SWAP, new Swap(old, candidate, original));
        if (candidate.render == null) {
            param.setObjectExtra("hongguo.original.output", outputs.put(candidate.target, candidate));
        }
    }

    private Engine displayEngine(Surface surface) {
        WeakReference<Engine> engine = displayEngines.get(surface);
        return engine == null ? null : engine.get();
    }

    private Session eligibleSession(Object owner, Object setterOwner, Member setter, Object[] args, Surface original,
            Engine source, OutputPath path) {
        if (original == null || !original.isValid()) return null;
        ViewTargets.Destination destination = targets.get(original);
        ViewTargets.Target target = destination == null ? null : destination.target();
        if (target == null || target.secure) {
            Diagnostics.info("original: " + (target == null ? "unregistered surface via " + setter.getName()
                    + " type=" + original.getClass().getName() + " id=" + System.identityHashCode(original)
                    : "secure surface"));
            return null;
        }
        PlaybackScene.Host host = target.host();
        if (host == PlaybackScene.Host.REJECT) {
            Diagnostics.info("original: unsupported activity via " + setter.getName() + " " + describe(target));
            return null;
        }
        // The player can attach a pooled video view after it installs the display surface.
        PlaybackScene scene = host == PlaybackScene.Host.ACCEPT && (path != OutputPath.CODEC
                || PlaybackScene.codecTarget(target.tagged, target.viewport, target.screen))
                ? PlaybackScene.forActivity(target.activityName()) : null;
        Application app = AndroidAppHelper.currentApplication();
        if (app == null) return null;
        if (source == null || source.restricted()) {
            Diagnostics.info("original" + (scene == null ? "" : " scene=" + scene.label) + (source == null
                    ? ": engine unavailable via " + setter.getName() : ": protected or HDR video")
                    + " surface=" + System.identityHashCode(original) + " " + describe(target));
            return null;
        }
        Settings prefs = observeSettings(app);
        return new Session(owner, setterOwner, setter, args, app, source, original, destination, prefs, scene, path);
    }

    private void finishSwap(XC_MethodHook.MethodHookParam param, boolean textureOutput) {
        boolean success = !param.hasThrowable() && setterSucceeded(param.getResult());
        if (success && param.getObjectExtra(REUSED) instanceof Session reused) reused.rebindOnPrepare.set(false);
        if (!(param.getObjectExtra(SWAP) instanceof Swap swap)) return;
        Session next = swap.replacement();
        if (!success && next != null && next.render != null) {
            next.detach(next.render);
            next.blockedModel = next.applied.model();
            Object[] args = param.args.clone();
            args[0] = swap.original();
            param.setObjectExtra("hongguo.original.output", outputs.put(next.target, next));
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
                next.close("output binding failed");
                if (originalOutput != null && !originalOutput.closed && originalOutput.destinationValid()) {
                    outputs.putIfAbsent(next.target, originalOutput);
                }
            }
            return;
        }
        if (!textureOutput) {
            closePlayerWindow(param.thisObject, "player switched to Surface setter");
            if (isTextureInput(swap.original())) {
                playerTextureInputs.put(param.thisObject, new WeakReference<>(swap.original()));
            } else {
                playerTextureInputs.remove(param.thisObject);
            }
        }
        Object owner = next == null ? null : next.player.get();
        if (owner == null || next.closed || !next.destinationValid()) {
            String reason = swap.original() == null ? "output cleared" : "display changed";
            if (swap.previous() != null) swap.previous().close(reason);
            if (next != null) next.close(reason);
            return;
        }
        bindSession(owner, next, originalOutput);
    }

    private void bindSession(Object owner, Session next, Session originalOutput) {
        Session displaced;
        Session previous;
        synchronized (players) {
            if (next.closed) return;
            displaced = outputs.put(next.target, next);
            previous = players.put(owner, next);
            next.engine.session = next;
        }
        if (displaced == next) displaced = originalOutput;
        if (displaced != null && displaced != next) displaced.close("display rebound");
        if (previous != null && previous != next && previous != displaced) previous.close("output replaced");
        if (next.destinationValid()) next.onBound();
        else next.close("display changed during binding");
    }

    private Object callOriginal(Member method, Object player, Object[] args) throws Throwable {
        Boolean previous = restoring.get();
        restoring.set(true);
        try {
            return XposedBridge.invokeOriginalMethod(method, player, args);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        } finally {
            if (previous == null) restoring.remove();
            else restoring.set(previous);
        }
    }

    private static boolean setterSucceeded(Object result) {
        if (result instanceof Boolean success) return success;
        return !(result instanceof Integer code) || code >= 0;
    }

    private synchronized void observeActivities(Application app) {
        Diagnostics.attach(app);
        if (observingActivities) return;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityPreCreated(Activity activity, Bundle state) {
                targets.activityCreated(activity);
            }

            @Override public void onActivityCreated(Activity activity, Bundle state) {
                discover(activity.getClassLoader());
                targets.activityCreated(activity);
            }

            @Override public void onActivityResumed(Activity activity) {
                discover(activity.getClassLoader());
                targets.activityResumed(activity);
                refreshSettings(app);
                targets.refreshTargets();
                resetVisiblePerformance(activity, true);
                if (comparison != null) comparison.resume(activity);
            }

            @Override public void onActivityStopped(Activity activity) {
                targets.activityPaused(activity);
                resetVisiblePerformance(activity, false);
            }

            @Override public void onActivityDestroyed(Activity activity) {
                if (comparison != null) comparison.pause(activity);
                targets.activityDestroyed(activity);
            }
            @Override public void onActivityStarted(Activity activity) {}
            @Override public void onActivityPaused(Activity activity) {
                targets.activityPaused(activity);
                for (Session session : sessions()) {
                    if (session.target.activity() != activity) continue;
                    session.foreground = false;
                    Render active = session.render;
                    session.owner.removeCallbacks(session.originalStatus);
                    if (active != null) {
                        active.renderer.cancelFirstFrameWatchdog();
                        active.renderer.resetRemote();
                    }
                }
                if (comparison != null) comparison.pause(activity);
            }
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        });
        observingActivities = true;
    }

    private synchronized Settings observeSettings(Application app) {
        observeActivities(app);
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
        if (savedSettings == null || !observingSettings) refreshSettings(app);
        return latest;
    }

    private boolean usesRenderer(Settings settings) {
        // Comparison keeps the decoder attached while offering an unprocessed view of the same frame.
        return comparison != null || settings.model() != UpscaleModel.NONE;
    }

    private synchronized void refreshSettings(Application app) {
        savedSettings = settings(app);
        applySettings();
    }

    private synchronized void selectComparisonModel(UpscaleModel model) {
        comparisonModel = model;
        applySettings();
    }

    // Both persistent changes and Debug selections go through the same playback updates.
    private void applySettings() {
        Settings updated = comparisonModel == null ? savedSettings : savedSettings.withModel(comparisonModel);
        if (updated.equals(latest)) return;
        latest = updated;
        Diagnostics.info("settings changed " + updated);
        for (Session session : sessions()) session.owner.post(session::applyLatest);
        if (comparison != null) comparison.invalidate();
    }

    private void resetVisiblePerformance(Activity activity, boolean visible) {
        for (Session session : sessions()) {
            if (session.target.activity() != activity) continue;
            session.owner.post(() -> {
                if (!session.current() || session.target.activity() != activity) return;
                session.foreground = visible && session.target.inForeground();
                Render active = session.render;
                if (active != null) {
                    if (!visible) active.renderer.resetRemote();
                    active.renderer.resetPerformance();
                    if (session.foreground && session.playing && session.target.visible) {
                        active.renderer.expectFirstFrame(6000);
                    } else active.renderer.cancelFirstFrameWatchdog();
                } else if (visible) {
                    session.applyLatest();
                    session.showOriginal();
                }
                if (!visible) {
                    session.owner.removeCallbacks(session.originalStatus);
                }
            });
        }
    }

    private Settings settings(Application app) {
        try (Cursor values = app.getContentResolver().query(Settings.URI, null, null, null, null)) {
            if (values != null && values.moveToFirst()) {
                int fallbackColumn = values.getColumnIndex(Settings.FSRCNN_FALLBACK_KEY);
                Settings local = Settings.validated(values.getInt(0), values.getInt(1),
                        values.getInt(2), values.getInt(3) != 0,
                        fallbackColumn < 0 ? Settings.FALLBACK_FSR : values.getInt(fallbackColumn));
                int profile = values.getColumnIndex("remoteProfile");
                int paired = values.getColumnIndex("remotePaired");
                return profile < 0 ? local : local.withRemote(new Settings.RemoteOptions(values.getInt(profile),
                        values.getInt(profile + 1), values.getInt(profile + 2), values.getLong(profile + 3),
                        paired >= 0 && values.getInt(paired) != 0));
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

    private Engine engineForSurface(Surface surface) {
        Session decoder = decoderInputs.get(surface);
        if (decoder != null) return decoder.engine;
        if (isTextureInput(surface)) {
            synchronized (textureEngines) {
                return textureEngines.computeIfAbsent(surface, ignored -> new Engine());
            }
        }
        ViewTargets.Destination destination = targets.get(surface);
        Session session = destination == null ? null : outputs.get(destination.target());
        return session != null && session.original == surface ? session.engine : displayEngine(surface);
    }

    @Override public Surface configuring(Surface surface, PlaybackFormat metadata) {
        Engine engine = engineForSurface(surface);
        if (engine != null) {
            // A new decoder must establish its own SDR status before it can send anything.
            engine.remoteSdr = false;
            if (metadata.restricted()) restrictEngine(engine, "受保护或 HDR 视频");
        }
        Session decoder = decoderInputs.get(surface);
        if (metadata.restricted() && decoder != null) {
            decoder.returnToOriginal("受保护或 HDR 视频");
            return decoder.original;
        }
        return surface;
    }

    @Override public void configured(MediaCodec codec, Surface surface, PlaybackFormat metadata) {
        ended(codec);
        CodecBinding binding = new CodecBinding(surface, metadata);
        codecs.put(codec, binding);
        associate(binding, engineForSurface(surface));
    }

    private void associate(CodecBinding binding, Engine engine) {
        binding.engine = engine;
        if (engine == null) return;
        engine.codec = binding;
        engine.protectedOrHdr = binding.format.restricted();
        applyMetadata(binding);
    }

    private static void applyMetadata(CodecBinding binding) {
        Engine engine = binding.engine;
        if (engine == null || engine.codec != binding) return;
        PlaybackFormat format = binding.format;
        if (format.restricted()) {
            engine.remoteSdr = false;
            restrictEngine(engine, "受保护或 HDR 视频");
            return;
        }
        engine.remoteSdr = format.sdr();
        if (format.size() != null) updateEngineSource(engine, format.size());
        engine.nominalFrameInterval = format.interval();
        Session session = engine.session;
        if (session != null && session.path != OutputPath.TEXTURE) {
            session.codecSize = format.size();
            session.nominalFrameInterval = format.interval();
        }
    }

    @Override public boolean observes(MediaCodec codec) {
        return codecs.containsKey(codec);
    }

    @Override public void outputFormat(MediaCodec codec, PlaybackFormat format) {
        CodecBinding binding = codecs.get(codec);
        if (binding == null) return;
        PlaybackFormat previous = binding.format;
        binding.format = previous.updated(format);
        if (previous.equals(binding.format)) return;
        applyMetadata(binding);
        if (binding.started && previous.size() == null) adoptCodec(codec, binding);
    }

    @Override public void started(MediaCodec codec) {
        CodecBinding binding = codecs.get(codec);
        if (binding == null) return;
        binding.started = true;
        adoptCodec(codec, binding);
    }

    @Override public Surface changingSurface(MediaCodec codec, Surface surface) {
        if (Boolean.TRUE.equals(restoring.get())) return surface;
        CodecBinding binding = codecs.get(codec);
        if (binding == null) return surface;
        if (binding.format.restricted()) {
            return decoderInputs.containsKey(surface) ? configuring(surface, binding.format) : surface;
        }
        // Players often reassert the same display on resume. Its EGL producer is still attached.
        Session direct = players.get(codec);
        if (direct != null && direct.path == OutputPath.CODEC && direct.original == surface
                && direct.current() && direct.hostReady() && !direct.restoringOriginal
                && !direct.target.secure && !direct.engine.restricted()) {
            Render active = direct.render;
            if (active != null && active.input.isValid()) return active.input;
        }
        return surface;
    }

    @Override public void outputSurface(MediaCodec codec, Surface surface) {
        if (Boolean.TRUE.equals(restoring.get())) return;
        CodecBinding old = codecs.get(codec);
        if (old == null) return;
        Session direct = players.get(codec);
        if (direct != null && decoderInputs.get(surface) == direct) return;
        // Reasserting the same window while EGL starts must not cancel the
        // in-progress handoff and create another GL context on every call.
        if (direct != null && direct.path == OutputPath.CODEC && direct.original == surface
                && old.display.get() == surface && direct.render == null && direct.blockedModel == null
                && direct.current()) {
            direct.owner.post(direct::applyLatest);
            return;
        }
        ended(codec);
        CodecBinding replacement = new CodecBinding(surface, old.format);
        replacement.started = old.started;
        codecs.put(codec, replacement);
        associate(replacement, engineForSurface(surface));
        if (replacement.started) adoptCodec(codec, replacement);
    }

    // Keep the fallback out of configure(). Only switch a running decoder,
    // and only if there is no TTPlayer/TextureRender owner already driving the same window.
    private void adoptCodec(MediaCodec codec, CodecBinding binding) {
        Surface original = binding.display.get();
        if (original == null || !original.isValid() || binding.format.restricted()
                || binding.format.size() == null || decoderInputs.containsKey(original)
                || isTextureInput(original) || players.containsKey(codec)) return;
        ViewTargets.Destination destination = targets.get(original);
        if (destination == null || outputs.containsKey(destination.target())) return;
        ViewTargets.Target target = destination.target();
        if (target.secure || target.host() == PlaybackScene.Host.REJECT) return;
        Method setter = XposedHelpers.findMethodExactIfExists(MediaCodec.class, "setOutputSurface", Surface.class);
        if (setter == null) return;
        if (binding.engine == null) associate(binding, new Engine());
        if (binding.engine.codec != binding || binding.engine.session != null) return;
        Session next = eligibleSession(codec, codec, setter, new Object[]{original}, original,
                binding.engine, OutputPath.CODEC);
        if (next == null) return;
        synchronized (players) {
            // Unlike an explicit player setter this is only a fallback. Never displace an
            // owner that claimed the window while settings or codec metadata were loading.
            if (codecs.get(codec) != binding || binding.engine.codec != binding
                    || binding.engine.session != null || players.containsKey(codec)
                    || !next.destinationValid() || outputs.putIfAbsent(next.target, next) != null) return;
            players.put(codec, next);
            binding.engine.session = next;
        }
        next.onBound();
    }

    @Override public void flushed(MediaCodec codec) {
        CodecBinding binding = codecs.get(codec);
        Engine engine = binding == null ? null : binding.engine;
        Session session = engine == null || engine.codec != binding ? null : engine.session;
        Render active = session == null ? null : session.render;
        if (active != null) active.renderer.resetRemote();
    }

    @Override public void ended(MediaCodec codec) {
        CodecBinding binding = codecs.remove(codec);
        if (binding == null) return;
        Engine engine = binding.engine;
        if (engine != null && engine.codec == binding) {
            engine.remoteSdr = false;
            engine.codec = null;
            Session session = engine.session;
            if (session != null) {
                session.codecSize = null;
                Render active = session.render;
                if (active != null) active.renderer.resetRemote();
            }
        }
        Session direct = players.get(codec);
        if (direct != null && direct.path == OutputPath.CODEC) direct.close("decoder stopped or changed surface");
    }


    private void viewSecured(ViewTargets.Target target) {
        if (comparison != null) comparison.invalidate();
        for (Session session : sessions()) {
            if (session.target == target) session.returnToOriginal("安全显示表面");
        }
    }

    private void targetChanged(ViewTargets.Target target) {
        Session session = outputs.get(target);
        if (session == null) {
            retryDecoderFor(target);
            return;
        }
        Render active = session.render;
        session.foreground = target.inForeground();
        boolean eligible = session.hostReady();
        if (!eligible) session.awaitingHost = true;
        if (active != null) {
            if (eligible && target.visible && session.playing && session.foreground) {
                active.renderer.expectFirstFrame(6000);
                active.renderer.screenChanged();
            } else {
                active.renderer.cancelFirstFrameWatchdog();
                active.renderer.resetRemote();
            }
        }
        if (!eligible && active == null) return;
        if (session.awaitingHost) session.owner.post(session::applyLatest);
        else if (active == null && target.visible) session.owner.post(session::showOriginal);
    }

    // In a pooled player, MediaCodec.start() can precede TextureView registration.
    // Retry only after the actual display is known. Never match on dimensions alone.
    private void retryDecoderFor(ViewTargets.Target target) {
        if (target.secure || !target.visible || target.host() != PlaybackScene.Host.ACCEPT
                || !PlaybackScene.codecTarget(target.tagged, target.viewport, target.screen)) return;
        ArrayList<MediaCodec> candidates;
        synchronized (codecs) {
            if (codecs.isEmpty()) return;
            candidates = new ArrayList<>(codecs.keySet());
        }
        for (MediaCodec codec : candidates) {
            CodecBinding binding = codecs.get(codec);
            if (binding == null || !binding.started || binding.format.restricted()) continue;
            Surface display = binding.display.get();
            ViewTargets.Destination destination = display == null ? null : targets.get(display);
            if (destination != null && destination.target() == target) {
                adoptCodec(codec, binding);
                if (outputs.containsKey(target)) return;
            }
        }
    }

    private static String describe(ViewTargets.Target target) {
        View view = target.view();
        return "view=" + System.identityHashCode(view)
                + " viewType=" + (view == null ? "null" : view.getClass().getSimpleName())
                + " activity=" + target.activityName();
    }

    private void surfaceDestroyed(ViewTargets.Target target, String reason) {
        Session session = outputs.get(target);
        if (session == null || session.generation == target.generation) return;
        // A SurfaceTexture can move between pooled TextureViews without a new player setter.
        ViewTargets.Destination next = targets.get(session.original);
        if (next != null && next.window() == session.window && next.target() != target && session.original.isValid()) {
            synchronized (players) {
                if (!session.closed && !outputs.containsKey(next.target()) && outputs.remove(target, session)) {
                    session.awaitingHost = true;
                    session.generation = next.generation();
                    session.target = next.target();
                    outputs.put(session.target, session);
                }
            }
            if (session.target == next.target()) {
                Render active = session.render;
                if (active != null) active.renderer.resetRemote();
                if (session.target.secure) session.returnToOriginal("安全显示表面");
                targetChanged(session.target);
                return;
            }
        }
        session.close(reason);
    }

    private ArrayList<Session> sessions() {
        synchronized (players) { return new ArrayList<>(players.values()); }
    }

    private Session comparisonVideo(View root, Rect visible) {
        Session newest = null;
        synchronized (players) {
            for (Session session : players.values()) {
                if ((newest != null && session.sequence <= newest.sequence) || session.awaitingHost
                        || session.target.secure || session.engine.restricted()) continue;
                View view = session.view();
                if (view == null || !view.isAttachedToWindow() || !view.isShown() || view.getRootView() != root
                        || !view.getGlobalVisibleRect(visible) || visible.width() < view.getWidth() * .66f
                        || visible.height() < view.getHeight() * .66f || !session.current()) continue;
                newest = session;
            }
        }
        return newest;
    }

    private final class Session implements PlaybackComparison.Video {
        final WeakReference<Object> player;
        final WeakReference<Object> setterOwner;
        final WeakReference<Object> nativePlayer;
        final int sequence = IDS.incrementAndGet();
        final String id = "session=" + sequence;
        final Object[] args;
        final Member setter;
        final Engine engine;
        final Surface original;
        volatile int generation;
        volatile ViewTargets.Target target;
        final Object window;
        final OutputPath path;
        final Handler owner;
        final PowerManager power;
        final Application app;
        final Runnable originalStatus = this::showOriginal;
        final Runnable hostTimeout = this::hostTimedOut;
        private boolean waitingForLayout;
        final AtomicBoolean rebindOnPrepare = new AtomicBoolean();
        final AtomicBoolean reportedDisplaySurface = new AtomicBoolean();
        volatile String name;
        volatile boolean awaitingHost;
        volatile Render render;
        private Render preparing;
        volatile boolean restoringOriginal;
        volatile Resolution.Size codecSize;
        volatile long nominalFrameInterval;
        volatile boolean closed;
        Settings applied;
        volatile UpscaleModel blockedModel;
        private volatile VideoAlgorithm comparisonAlgorithm;
        private boolean originalBound = true;
        volatile boolean playing = true;
        volatile boolean foreground;

        Session(Object outputOwner, Object setterOwner, Member setter, Object[] args, Application app, Engine engine, Surface original,
                ViewTargets.Destination destination, Settings settings, PlaybackScene scene, OutputPath path) {
            player = new WeakReference<>(outputOwner);
            this.setterOwner = new WeakReference<>(setterOwner);
            nativePlayer = path == OutputPath.WINDOW ? new WeakReference<>(nativeWindow.player(outputOwner)) : null;
            awaitingHost = scene == null;
            name = id + " scene=" + (awaitingHost ? "waiting-for-host" : scene.label);
            this.original = original;
            generation = destination.generation();
            this.engine = engine;
            target = destination.target();
            foreground = target.inForeground();
            window = destination.window();
            this.path = path;
            this.args = args.clone();
            this.setter = setter;
            Looper caller = Looper.myLooper();
            owner = new Handler(caller == null ? Looper.getMainLooper() : caller);
            this.app = app;
            power = app.getSystemService(PowerManager.class);
            applied = settings;
        }

        boolean current() {
            Object ownerPlayer = player.get();
            if (closed || ownerPlayer == null || !destinationValid()) return false;
            synchronized (players) {
                return players.get(ownerPlayer) == this && outputs.get(target) == this;
            }
        }

        boolean destinationValid() { return original.isValid() && target.generation == generation; }

        boolean hostReady() {
            ViewTargets.Target current = target;
            return current.host() == PlaybackScene.Host.ACCEPT && (path != OutputPath.CODEC
                    || PlaybackScene.codecTarget(current.tagged, current.viewport, current.screen));
        }

        @Override public View view() { return target.view(); }

        @Override public VideoAlgorithm algorithm() { return comparisonAlgorithm; }

        private void comparisonFrame(VideoAlgorithm actual) {
            if (comparison == null || comparisonAlgorithm == actual) return;
            comparisonAlgorithm = actual;
            comparison.invalidate();
        }

        private void recordProcessing(VideoAlgorithm actual) {
            comparisonFrame(actual);
            if (target.visible && foreground && playing) Diagnostics.activeAlgorithm(actual);
        }

        Render prepareInline(Settings prefs) {
            Render next = new Render(this, prefs);
            try {
                next.input = next.renderer.awaitInput(550);
                decoderInputs.put(next.input, this);
                render = next;
                return next;
            } catch (TimeoutException slow) {
                // Do not discard a cold EGL context or block this model for the
                // entire episode. Wait asynchronously after the setter succeeds.
                preparing = next;
                Diagnostics.info(name + " EGL still preparing, keeping original surface");
            } catch (Exception | LinkageError failure) {
                next.renderer.close();
                blockedModel = prefs.model();
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                Diagnostics.warning(name + " original: EGL initialization unavailable", failure);
            }
            return null;
        }

        void onBound() {
            if (!current()) return;
            if (comparison != null) comparison.invalidate();
            Render active = render;
            if (active != null) {
                active.accept();
                if (playing && foreground && target.visible) {
                    active.renderer.expectFirstFrame(path == OutputPath.PLAYER ? 6000 : 3000);
                }
            } else if (!awaitingHost) {
                owner.post(originalStatus);
            }
            Diagnostics.info(name + " binding source=" + source() + " screen="
                    + target.screen + " path=" + path.label
                    + " setter=" + setter.getName()
                    + " surface=" + System.identityHashCode(original)
                    + " owner=" + System.identityHashCode(player.get()) + " " + describe(target)
                    + " settings=" + applied + " enhanced=" + (active != null));
            owner.post(this::applyLatest);
        }

        void playbackReset() {
            if (!current()) return;
            // A reset can change the video while leaving the player's output Surface bound.
            engine.remoteSdr = false;
            engine.codec = null;
            engine.source = null;
            engine.nominalFrameInterval = 0;
            codecSize = null;
            nominalFrameInterval = 0;
            blockedModel = null;
            comparisonFrame(null);
            if (path == OutputPath.PLAYER) rebindOnPrepare.set(true);
            Render active = render;
            if (active != null) active.renderer.resetPlayback();
            owner.post(() -> playing(false));
            Diagnostics.info(name + " playback reset, keeping output path=" + path.label);
        }

        void rebindAfterReset(Object ownerPlayer) {
            if (!rebindOnPrepare.getAndSet(false) || !current() || restoringOriginal
                    || !hostReady() || target.secure || engine.restricted()) return;
            Render active = render;
            if (active == null || !usesRenderer(latest)) return;
            Object[] enhancedArgs = args.clone();
            enhancedArgs[0] = active.input;
            try {
                boolean accepted = setterSucceeded(callOriginal(setter, ownerPlayer, enhancedArgs));
                Diagnostics.info(name + " output rebind after reset accepted=" + accepted);
            } catch (Throwable failure) {
                Diagnostics.warning(name + " could not rebind output after reset", failure);
            }
        }

        void playing(boolean value) {
            if (!current()) return;
            boolean changed = playing != value;
            playing = value;
            Render active = render;
            if (active != null) {
                if (changed) active.renderer.resetPerformance();
                if (value && foreground && target.visible) active.renderer.expectFirstFrame(6000);
                else {
                    active.renderer.cancelFirstFrameWatchdog();
                    active.renderer.resetRemote();
                }
            } else if (value) {
                showOriginal();
                applyLatest();
            }
            if (!value) {
                owner.removeCallbacks(originalStatus);
            }
        }

        void showOriginal() {
            owner.removeCallbacks(originalStatus);
            if (!current() || !playing || !foreground || !target.visible || awaitingHost || render != null
                    || restoringOriginal || !originalBound) return;
            recordProcessing(VideoAlgorithm.ORIGINAL);
            if (playing) owner.postDelayed(originalStatus, 1000);
        }

        Resolution.Size source() { return codecSize == null ? engine.source : codecSize; }

        private void hostTimedOut() {
            waitingForLayout = false;
            if (!current()) return;
            Render active = render;
            if (hostReady()) applyLatest();
            else if (active != null) restore(active, "等待播放窗口超时", false);
        }

        void applyLatest() {
            Settings wanted = latest;
            if (!current() || wanted == null) return;
            if (!hostReady()) {
                awaitingHost = true;
                cancelPreparation();
                Render active = render;
                if (active == null) return;
                // A retained texture can move before its new view is laid out.
                // Do not extend this grace period on repeated callbacks.
                PlaybackScene.Host host = target.host();
                boolean waiting = host == PlaybackScene.Host.WAIT
                        || (host == PlaybackScene.Host.ACCEPT && target.viewport == null);
                if (waiting && usesRenderer(wanted) && !target.secure && !engine.restricted()) {
                    if (!waitingForLayout) {
                        waitingForLayout = true;
                        owner.postDelayed(hostTimeout, 1200);
                    }
                } else {
                    restore(active, "播放窗口已离开支持页面", false);
                }
                return;
            }
            waitingForLayout = false;
            owner.removeCallbacks(hostTimeout);
            boolean resolvedHost = awaitingHost;
            if (resolvedHost && !resolveHost()) return;
            Settings previous = applied;
            applied = wanted;
            if (wanted.model() != previous.model() || wanted.fsrcnnFallback() != previous.fsrcnnFallback()) {
                blockedModel = null;
            }
            if (restoringOriginal) return;
            Render active = render;
            if (active != null) {
                if (target.secure || engine.restricted()) {
                    restore(active, "受保护或 HDR 视频", true);
                } else if (!usesRenderer(wanted)) {
                    restore(active, "切换原画", false);
                } else {
                    active.renderer.settingsChanged(wanted);
                }
                return;
            }
            if (!usesRenderer(wanted) || wanted.model() == blockedModel
                    || target.secure || engine.restricted()) {
                cancelPreparation();
                if (resolvedHost) showOriginal();
                return;
            }
            prepareEnhancement(wanted);
        }

        private boolean resolveHost() {
            if (!hostReady()) return false;
            PlaybackScene scene = PlaybackScene.forActivity(target.activityName());
            if (scene == null) return false;
            name = id + " scene=" + scene.label;
            awaitingHost = false;
            if (comparison != null) comparison.invalidate();
            Diagnostics.info(name + " playback host attached " + describe(target));
            return true;
        }

        private synchronized void cancelPreparation() {
            if (preparing == null) return;
            preparing.renderer.close();
            preparing = null;
        }

        private synchronized void prepareEnhancement(Settings wanted) {
            if (closed || render != null || restoringOriginal) return;
            if (preparing == null) preparing = new Render(this, wanted);
            Render next = preparing;
            if (next.waitingForInput) return;
            next.waitingForInput = true;
            next.renderer.whenInputReady(owner, 4000, (input, error) -> bindPrepared(next, input, error));
        }

        private void bindPrepared(Render next, Surface input, Throwable error) {
            Settings wanted = latest;
            synchronized (this) {
                // A later setter, surface reuse, a settings change or HDR metadata
                // may have invalidated this candidate while its context was starting.
                if (preparing != next) return;
                preparing = null;
                if (!current() || !hostReady() || restoringOriginal || !usesRenderer(wanted)
                        || wanted.model() == blockedModel || target.secure || engine.restricted()) {
                    next.renderer.close();
                    if (current()) owner.post(this::applyLatest);
                    return;
                }
                if (error != null || input == null || !input.isValid()) {
                    next.renderer.close();
                    blockedModel = wanted.model();
                    Diagnostics.warning(name + " original: EGL initialization unavailable", error);
                    return;
                }
                next.input = input;
                next.renderer.settingsChanged(wanted);
                decoderInputs.put(input, this);
                render = next;
            }
            Object ownerPlayer = player.get();
            Object[] enhancedArgs = args.clone();
            enhancedArgs[0] = next.input;
            owner.removeCallbacks(originalStatus);
            try {
                if (!bindSurface(ownerPlayer, enhancedArgs)) {
                    throw new IllegalStateException("Player rejected the enhancement surface");
                }
                next.accept();
                if (playing && foreground && target.visible) next.renderer.expectFirstFrame(6000);
                Diagnostics.info(name + " live bind enhanced settings=" + wanted);
            } catch (Throwable failure) {
                Diagnostics.warning(name + " live enhancement binding failed", failure);
                restore(next, "增强输出绑定失败", true);
            }
        }

        void returnToOriginal(String reason) {
            if (comparison != null) comparison.invalidate();
            owner.post(() -> {
                cancelPreparation();
                Render active = render;
                if (active != null && current()) restore(active, reason, true);
            });
        }

        private void restore(Render active, String reason, boolean block) {
            if (restoringOriginal) return;
            restoringOriginal = true;
            if (block) blockedModel = applied.model();
            originalBound = false;
            comparisonFrame(null);
            decoderInputs.remove(active.input);
            active.renderer.afterOutputDetached(() -> {
                if (!owner.post(() -> restoreOutput(active, reason))) active.renderer.close();
            });
        }

        private void restoreOutput(Render active, String reason) {
            try {
                if (!current() || render != active) return;
                render = null;
                restoringOriginal = false;
                if (!bindSurface(player.get(), args)) {
                    throw new IllegalStateException("Player rejected the original surface");
                }
                originalBound = true;
                showOriginal();
                Diagnostics.info(name + " restored original surface: " + reason);
                applyLatest();
            } catch (Throwable failure) {
                Diagnostics.warning(name + " could not restore player output", failure);
            } finally {
                active.renderer.close();
            }
        }

        private boolean bindSurface(Object ownerPlayer, Object[] args) throws Throwable {
            if (path != OutputPath.WINDOW) {
                Object receiver = setterOwner.get();
                return receiver != null && setterSucceeded(callOriginal(setter, receiver, args));
            }
            ReentrantLock lock = nativeWindow.lock(ownerPlayer);
            lock.lock();
            Boolean previous = restoring.get();
            try {
                Object expected = nativePlayer.get();
                if (!current() || expected == null || nativeWindow.player(ownerPlayer) != expected) return false;
                restoring.set(true);
                nativeWindow.windowAvailable.invoke(ownerPlayer, args);
                if (nativeWindow.handle(ownerPlayer) == 0) return false;
                View view = target.view();
                if (view != null) nativeWindow.updateSize(ownerPlayer, view.getWidth(), view.getHeight());
                return true;
            } finally {
                if (previous == null) restoring.remove();
                else restoring.set(previous);
                lock.unlock();
            }
        }

        private void detach(Render active) {
            if (render == active) render = null;
            decoderInputs.remove(active.input);
            active.renderer.close();
        }

        synchronized void close(String reason) {
            if (closed) return;
            closed = true;
            cancelPreparation();
            owner.removeCallbacks(originalStatus);
            owner.removeCallbacks(hostTimeout);
            Object ownerPlayer = player.get();
            synchronized (players) {
                if (ownerPlayer != null) players.remove(ownerPlayer, this);
                outputs.remove(target, this);
                if (engine.session == this) engine.session = null;
            }
            if (comparison != null) comparison.invalidate();
            Render active = render;
            if (active != null) detach(active);
            Diagnostics.info(name + " output closed reason=" + reason);
        }
    }

    private final class Render implements EglRenderer.Output {
        final Session session;
        final EglRenderer renderer;
        private boolean reportedLocalOnly;
        boolean waitingForInput;
        Surface input;

        Render(Session session, Settings settings) {
            this.session = session;
            renderer = new EglRenderer(session.original, settings, this, apkPath, session.name);
        }

        void accept() {
            EglRenderer previous;
            synchronized (windowRenderers) {
                if (session.render != this || !session.current() || session.restoringOriginal
                        || session.target.secure || session.engine.restricted()) return;
                previous = windowRenderers.get(session.window);
                if (previous == renderer) return;
                if (previous == null) {
                    windowRenderers.put(session.window, renderer);
                    renderer.whenClosed(() -> windowRenderers.remove(session.window, renderer));
                    renderer.accepted();
                    return;
                }
            }
            // Surface wrappers around the same TextureView still share one EGL producer.
            previous.afterClose(() -> {
                windowRenderers.remove(session.window, previous);
                session.owner.post(this::accept);
            });
        }

        @Override public Context context() { return session.app; }
        @Override public boolean canStream() {
            CodecBinding codec = session.engine.codec;
            if (!canPresent() || !session.foreground || !session.target.inForeground()
                    || !session.playing || !session.target.visible || session.awaitingHost) return false;
            boolean eligible = codec != null && codec.started && codec.format.sdr() && codec.feeds(session, input)
                    && codec == session.engine.codec && session.engine.remoteSdr;
            if (!eligible && !reportedLocalOnly) {
                reportedLocalOnly = true;
                Diagnostics.info(session.name + " 远程暂留本机，等待运行中的解码器确认 SDR");
            }
            if (eligible) reportedLocalOnly = false;
            return eligible;
        }
        @Override public Resolution.Size screen() { return session.target.screen; }
        @Override public Resolution.Size viewport() { return session.target.viewport; }
        @Override public Resolution.Size source() { return session.source(); }
        @Override public long nominalFrameInterval() {
            return session.path == OutputPath.TEXTURE || session.nominalFrameInterval <= 0
                    ? session.engine.nominalFrameInterval : session.nominalFrameInterval;
        }
        @Override public int thermalStatus() {
            return Build.VERSION.SDK_INT < 29 || session.power == null ? 0 : session.power.getCurrentThermalStatus();
        }
        @Override public StatusIndicator.Layout statusLayout() { return session.target.statusLayout; }
        @Override public boolean canPresent() {
            return session.render == this && session.current() && !session.restoringOriginal
                    && session.hostReady() && !session.target.secure && !session.engine.restricted();
        }

        @Override public void frame(VideoAlgorithm algorithm) {
            if (canPresent()) session.recordProcessing(algorithm);
        }
        @Override public void failed(String reason) {
            session.owner.post(() -> {
                if (session.render == this && session.current()) {
                    session.restore(this, reason, !session.awaitingHost && session.hostReady());
                }
            });
        }
    }
}
