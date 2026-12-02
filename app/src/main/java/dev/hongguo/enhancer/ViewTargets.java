package dev.hongguo.enhancer;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

final class ViewTargets {
    static final class Target {
        private final WeakReference<View> view;
        private final Consumer<Target> screenChanged;
        volatile boolean secure;
        volatile boolean visible;
        volatile Resolution.Size screen;
        volatile int generation;
        private volatile WeakReference<Surface> holderSurface = new WeakReference<>(null);

        Target(View view, Consumer<Target> screenChanged) {
            this.view = new WeakReference<>(view);
            this.screenChanged = screenChanged;
        }

        View view() { return view.get(); }

        void update() {
            View video = view();
            if (video == null) return;
            Resolution.Size next = displaySize(video);
            if (next != null) {
                Resolution.Size previous = screen;
                if (!next.equals(previous)) {
                    screen = next;
                    if (previous != null) screenChanged.accept(this);
                }
            }
            Rect area = new Rect();
            visible = video.isShown() && video.getGlobalVisibleRect(area)
                    && area.width() > 0 && area.height() > 0;
        }

        Activity activity() {
            View video = view();
            Context context = video == null ? null : video.getContext();
            while (context instanceof ContextWrapper) {
                if (context instanceof Activity activity) return activity;
                Context next = ((ContextWrapper) context).getBaseContext();
                if (next == context) break;
                context = next;
            }
            return null;
        }

        String scene() {
            Activity activity = activity();
            if (activity == null) return "unknown";
            String name = activity.getClass().getName();
            if (name.endsWith(".ShortSeriesActivity")) return "episodes";
            if (name.endsWith(".MainFragmentActivity")) return "feed";
            return name;
        }
    }

    static Resolution.Size displaySize(View video) {
        Display display = video.getDisplay();
        if (display == null) return null;
        Display.Mode mode = display.getMode();
        Resolution.Size physical = new Resolution.Size(mode.getPhysicalWidth(), mode.getPhysicalHeight());
        int rotation = display.getRotation();
        return rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                ? physical.rotated() : physical;
    }

    private final Map<View, Target> views = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, Target> surfaces = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<SurfaceTexture, Target> textures = Collections.synchronizedMap(new WeakHashMap<>());
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Consumer<Target> hardened;
    private final Consumer<Surface> destroyed;
    private final Consumer<Target> screenChanged;
    private boolean observingDisplays;

    ViewTargets(Consumer<Target> hardened, Consumer<Surface> destroyed, Consumer<Target> screenChanged) {
        this.hardened = hardened;
        this.destroyed = destroyed;
        this.screenChanged = screenChanged;
        XposedBridge.hookAllConstructors(SurfaceView.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                watchHolder((SurfaceView) param.thisObject);
            }
        });
        XposedBridge.hookAllMethods(SurfaceView.class, "setSecure", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                SurfaceView video = (SurfaceView) param.thisObject;
                watchHolder(video);
                Target target = views.get(video);
                if (target != null) {
                    target.secure = (Boolean) param.args[0];
                    if (target.secure) hardened.accept(target);
                }
            }
        });
        XposedBridge.hookAllMethods(TextureView.class, "getSurfaceTexture", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.getResult() instanceof SurfaceTexture texture)) return;
                TextureView view = (TextureView) param.thisObject;
                textures.put(texture, watch(view));
            }
        });
        XposedBridge.hookAllConstructors(Surface.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.args.length != 1 || !(param.args[0] instanceof SurfaceTexture texture)) return;
                Target target = textures.get(texture);
                if (target != null) surfaces.put((Surface) param.thisObject, target);
            }
        });
    }

    Target get(Surface surface) { return surfaces.get(surface); }

    private void watchHolder(SurfaceView video) {
        if (views.containsKey(video)) return;
        SurfaceHolder holder = video.getHolder();
        if (holder == null) return;
        Target target = watch(video);
        Surface surface = holder.getSurface();
        if (surface != null) surfaces.put(surface, target);
        holder.addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                target.generation++;
                register(h);
            }

            @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
                register(h);
            }

            @Override public void surfaceDestroyed(SurfaceHolder h) {
                Surface old = target.holderSurface.get();
                if (old != null) {
                    surfaces.remove(old);
                    destroyed.accept(old);
                }
                target.visible = false;
                target.generation++;
            }

            private void register(SurfaceHolder h) {
                Surface current = h.getSurface();
                if (current == null) return;
                target.holderSurface = new WeakReference<>(current);
                surfaces.put(current, target);
                target.update();
            }
        });
    }

    private Target watch(View video) {
        Target old = views.get(video);
        if (old != null) return old;
        Target target = new Target(video, screenChanged);
        views.put(video, target);
        Runnable register = () -> {
            target.update();
            if (!observingDisplays) observeDisplays(video.getContext());
            video.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> target.update());
            video.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { target.update(); }
                @Override public void onViewDetachedFromWindow(View view) { target.visible = false; }
            });
        };
        if (Looper.myLooper() == Looper.getMainLooper()) register.run();
        else ui.post(register);
        return target;
    }

    private void observeDisplays(Context context) {
        DisplayManager displays = context.getApplicationContext().getSystemService(DisplayManager.class);
        if (displays == null) return;
        displays.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { refreshDisplays(); }
            @Override public void onDisplayRemoved(int id) { refreshDisplays(); }
            @Override public void onDisplayChanged(int id) { refreshDisplays(); }
        }, ui);
        observingDisplays = true;
    }

    private void refreshDisplays() {
        synchronized (views) {
            for (Target target : views.values()) target.update();
        }
    }
}
