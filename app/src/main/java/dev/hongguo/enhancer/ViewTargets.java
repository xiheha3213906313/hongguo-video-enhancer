package dev.hongguo.enhancer;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

final class ViewTargets {
    final class Target {
        private final WeakReference<View> view;
        private volatile WeakReference<Activity> lastHost = new WeakReference<>(null);
        private volatile boolean holderSecure;
        volatile boolean attached;
        volatile boolean tagged;
        volatile Resolution.Size viewport;
        volatile boolean secure;
        volatile boolean visible;
        volatile Resolution.Size screen;
        volatile StatusIndicator.Layout statusLayout;
        volatile int generation;
        private volatile WeakReference<Surface> holderSurface = new WeakReference<>(null);
        private WeakReference<SurfaceTexture> texture = new WeakReference<>(null);
        private boolean textureDetached;
        private ViewTreeObserver statusObserver;
        private final Rect visibleArea = new Rect();
        private final Rect safeArea = new Rect();
        private final RectF surfaceArea = new RectF();
        private final Matrix statusTransform = new Matrix();
        private final float[] transformValues = new float[9];
        private final int[] rootLocation = new int[2];
        private final ViewTreeObserver.OnPreDrawListener observeStatus = () -> {
            updatePresentation(false);
            return true;
        };

        Target(View view) {
            this.view = new WeakReference<>(view);
        }

        View view() { return view.get(); }

        PlaybackScene.Host host() {
            Activity host = activity();
            return PlaybackScene.host(attached, host == null ? null : host.getClass().getName(), screen != null);
        }

        void update() {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                ui.post(this::update);
                return;
            }
            View video = view();
            if (video == null) return;
            boolean wasAttached = attached;
            attached = video.isAttachedToWindow();
            Resolution.Size next = displaySize(video);
            boolean displayChanged = !Objects.equals(next, screen);
            if (displayChanged) screen = next;
            Activity host = attached ? findHost(video) : null;
            if (host != null && host.isDestroyed()) host = null;
            boolean hostChanged = host != lastHost.get();
            if (hostChanged) lastHost = new WeakReference<>(host);
            updatePresentation(displayChanged || hostChanged || wasAttached != attached);
        }

        private void updatePresentation(boolean notify) {
            View video = view();
            if (video == null) return;
            boolean wasVisible = visible;
            boolean wasSecure = secure;
            boolean wasTagged = tagged;
            tagged = "VIDEO_VIEW_TAG".equals(video.getTag());
            int w = video.getWidth(), h = video.getHeight();
            if (w > 0 && h > 0 && (viewport == null || w != viewport.width() || h != viewport.height())) {
                viewport = new Resolution.Size(w, h);
                notify = true;
            }
            Activity activity = activity();
            Window window = activity == null ? null : activity.getWindow();
            secure = holderSecure || (window != null
                    && (window.getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0)
                    || (video.getRootView().getLayoutParams() instanceof WindowManager.LayoutParams params
                    && (params.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
            if (secure && !wasSecure) hardened.accept(this);
            boolean layoutChanged = updateStatusLayout();
            if (notify || wasSecure != secure || wasVisible != visible || wasTagged != tagged || layoutChanged) {
                changed.accept(this);
            }
        }

        private boolean updateStatusLayout() {
            View video = view();
            visible = video != null && video.isAttachedToWindow() && video.isShown()
                    && video.getAlpha() > 0 && video.getWindowVisibility() == View.VISIBLE
                    && video.getGlobalVisibleRect(visibleArea) && !visibleArea.isEmpty();
            if (!visible) return false;
            int width = video.getWidth();
            int height = video.getHeight();
            if (width <= 0 || height <= 0) return false;

            View root = video.getRootView();
            root.getWindowVisibleDisplayFrame(safeArea);
            root.getLocationOnScreen(rootLocation);
            safeArea.offset(-rootLocation[0], -rootLocation[1]);
            WindowInsets insets = root.getRootWindowInsets();
            if (insets != null) safeArea.top = Math.max(safeArea.top, insets.getSystemWindowInsetTop());
            if (!safeArea.isEmpty() && !visibleArea.intersect(safeArea)) {
                visible = false;
                return false;
            }

            statusTransform.reset();
            if (video instanceof TextureView texture) texture.getTransform(statusTransform);
            for (View child = video; child != root; ) {
                View parent = parentOf(child);
                if (parent == null) break;
                statusTransform.postConcat(child.getMatrix());
                statusTransform.postTranslate(child.getLeft() - parent.getScrollX(), child.getTop() - parent.getScrollY());
                child = parent;
            }
            if (video instanceof SurfaceView) {
                // SurfaceView fits the entire buffer to its transformed bounds, independently on each axis.
                surfaceArea.set(0, 0, width, height);
                statusTransform.mapRect(surfaceArea);
                statusTransform.setScale(surfaceArea.width() / width, surfaceArea.height() / height);
                statusTransform.postTranslate(surfaceArea.left, surfaceArea.top);
            }
            statusTransform.preScale(width, height);
            statusTransform.getValues(transformValues);
            DisplayMetrics metrics = video.getResources().getDisplayMetrics();
            StatusIndicator.Layout next = new StatusIndicator.Layout(
                    transformValues[Matrix.MSCALE_X], transformValues[Matrix.MSKEW_X], transformValues[Matrix.MTRANS_X],
                    transformValues[Matrix.MSKEW_Y], transformValues[Matrix.MSCALE_Y], transformValues[Matrix.MTRANS_Y],
                    visibleArea.left, visibleArea.top, visibleArea.right, visibleArea.bottom,
                    metrics.density, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11, metrics),
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, metrics));
            if (Objects.equals(next, statusLayout)) return false;
            statusLayout = next;
            return true;
        }

        private void observeStatus(View video) {
            stopObservingStatus();
            statusObserver = video.getViewTreeObserver();
            statusObserver.addOnPreDrawListener(observeStatus);
        }

        private void stopObservingStatus() {
            if (statusObserver != null && statusObserver.isAlive()) statusObserver.removeOnPreDrawListener(observeStatus);
            statusObserver = null;
        }

        Activity activity() { return lastHost.get(); }

        boolean inForeground() {
            Activity host = activity();
            return host != null && resumed.contains(host);
        }

        private Activity findHost(View video) {
            if (video.isAttachedToWindow()) {
                Activity owner = windowActivity(video.getRootView());
                if (owner != null) return owner;
            }
            // A pooled video view can keep the Context of an earlier host.
            for (View parent = parentOf(video); parent != null; parent = parentOf(parent)) {
                Activity owner = contextActivity(parent.getContext());
                if (owner != null) return owner;
            }
            return contextActivity(video.getContext());
        }

        String activityName() {
            Activity activity = activity();
            return activity == null ? "unknown" : activity.getClass().getName();
        }
    }

    private static View parentOf(View view) {
        return view.getParent() instanceof View parent ? parent : null;
    }

    private static Activity contextActivity(Context context) {
        while (context instanceof ContextWrapper wrapper) {
            if (context instanceof Activity activity) return activity;
            Context next = wrapper.getBaseContext();
            if (next == context) break;
            context = next;
        }
        return null;
    }

    private Activity windowActivity(View root) {
        synchronized (activities) {
            for (Activity activity : activities) {
                Window window = activity.getWindow();
                if (window != null && window.peekDecorView() == root) return activity;
            }
        }
        return null;
    }

    void activityCreated(Activity activity) {
        activities.add(activity);
    }

    void activityResumed(Activity activity) {
        activities.add(activity);
        resumed.add(activity);
    }

    void activityPaused(Activity activity) {
        resumed.remove(activity);
    }

    void activityDestroyed(Activity activity) {
        resumed.remove(activity);
        activities.remove(activity);
    }

    record Destination(Target target, int generation, Object window) {}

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
    private final Set<Activity> activities = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Activity> resumed = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<Surface, Target> surfaces = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Surface, WeakReference<SurfaceTexture>> textureSurfaces =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<SurfaceTexture, Target> textures = Collections.synchronizedMap(new WeakHashMap<>());
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Consumer<Target> hardened;
    private final BiConsumer<Target, String> destroyed;
    private final Consumer<Target> changed;
    private boolean observingDisplays;

    ViewTargets(Consumer<Target> hardened, BiConsumer<Target, String> destroyed, Consumer<Target> changed) {
        this.hardened = hardened;
        this.destroyed = destroyed;
        this.changed = changed;
        ModuleEntry.optional("SurfaceView constructors", () -> XposedBridge.hookAllConstructors(SurfaceView.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable()) watchHolder((SurfaceView) param.thisObject);
            }
        }));
        hook(SurfaceView.class, "setSecure", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                SurfaceView video = (SurfaceView) param.thisObject;
                watchHolder(video);
                Target target = views.get(video);
                if (target != null) {
                    target.holderSecure = (Boolean) param.args[0];
                    if (target.holderSecure) {
                        target.secure = true;
                        hardened.accept(target);
                    }
                    target.update();
                }
            }
        });
        // TextureView creates the native window before it calls onSurfaceTextureAvailable.
        // The listener can hand a new Surface to the player without calling the getter.
        XC_MethodHook created = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.thisObject instanceof TextureView video
                        && param.args.length > 0 && param.args[0] instanceof SurfaceTexture texture) {
                    registerTexture(video, texture);
                }
            }
        };
        hook(TextureView.class, "nCreateNativeWindow", created);
        hook(TextureView.class, "setSurfaceTexture", created);
        // Some Android versions or application wrappers never call the native creation hook.
        hook(TextureView.class, "getSurfaceTexture", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.getResult() instanceof SurfaceTexture texture) {
                    registerTexture((TextureView) param.thisObject, texture);
                }
            }
        });
        hook(TextureView.class, "nDestroyNativeWindow", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Target target = views.get(param.thisObject);
                if (target == null || param.hasThrowable()) return;
                synchronized (textures) {
                    SurfaceTexture texture = target.texture.get();
                    if (texture == null || target.textureDetached) return;
                    // The app can keep this texture, and its producer, across a view detach.
                    target.textureDetached = true;
                }
                Diagnostics.info("TextureView window detached view=" + System.identityHashCode(param.thisObject));
            }
        });
        hook(SurfaceTexture.class, "release", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                Target target;
                synchronized (textures) {
                    target = textures.remove(param.thisObject);
                    if (target == null) return;
                    target.texture.clear();
                    target.textureDetached = false;
                    target.generation++;
                }
                destroyed.accept(target, "display texture released");
            }
        });
        ModuleEntry.optional("Surface constructors", () -> XposedBridge.hookAllConstructors(Surface.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.args.length == 1
                        && param.args[0] instanceof SurfaceTexture texture) {
                    textureSurfaces.put((Surface) param.thisObject, new WeakReference<>(texture));
                }
            }
        }));
    }

    private static void hook(Class<?> type, String name, XC_MethodHook hook) {
        ModuleEntry.optional(type.getSimpleName() + "." + name, () -> XposedBridge.hookAllMethods(type, name, hook));
    }

    Destination get(Surface surface) {
        Target holder = surfaces.get(surface);
        if (holder != null) return new Destination(holder, holder.generation, holder);
        WeakReference<SurfaceTexture> reference = textureSurfaces.get(surface);
        SurfaceTexture texture = reference == null ? null : reference.get();
        if (texture == null) return null;
        synchronized (textures) {
            Target target = textures.get(texture);
            return target == null ? null : new Destination(target, target.generation, texture);
        }
    }

    private void registerTexture(TextureView video, SurfaceTexture texture) {
        if (texture.isReleased()) return;
        Target target = watch(video);
        SurfaceTexture previous;
        Target previousOwner;
        synchronized (textures) {
            previous = target.texture.get();
            if (previous == texture) {
                if (target.textureDetached) {
                    target.textureDetached = false;
                    Diagnostics.info("TextureView window reattached view=" + System.identityHashCode(video));
                }
                return;
            }
            if (previous != null) {
                textures.remove(previous, target);
                target.generation++;
            }
            target.texture = new WeakReference<>(texture);
            target.textureDetached = false;
            previousOwner = textures.put(texture, target);
            if (previousOwner != null && previousOwner != target) {
                previousOwner.texture.clear();
                previousOwner.textureDetached = false;
                previousOwner.generation++;
            }
        }
        if (previous != null) destroyed.accept(target, "display texture replaced");
        if (previousOwner != null && previousOwner != target) {
            destroyed.accept(previousOwner, "display texture moved to another view");
        }
        // watch() may have announced the view before the texture-to-window map existed.
        changed.accept(target);
    }

    private void watchHolder(SurfaceView video) {
        if (views.containsKey(video)) return;
        SurfaceHolder holder = video.getHolder();
        if (holder == null) return;
        Target target = watch(video);
        Surface surface = holder.getSurface();
        if (surface != null) {
            target.holderSurface = new WeakReference<>(surface);
            surfaces.put(surface, target);
        }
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
                if (old != null) surfaces.remove(old, target);
                target.holderSurface.clear();
                target.visible = false;
                target.generation++;
                destroyed.accept(target, "display SurfaceHolder destroyed");
            }

            private void register(SurfaceHolder h) {
                Surface current = h.getSurface();
                if (current == null) return;
                Surface previous = target.holderSurface.get();
                if (previous != null && previous != current) {
                    surfaces.remove(previous, target);
                    target.generation++;
                    destroyed.accept(target, "display SurfaceHolder replaced");
                }
                target.holderSurface = new WeakReference<>(current);
                surfaces.put(current, target);
                target.update();
                if (previous != current) changed.accept(target);
            }
        });
    }

    private Target watch(View video) {
        Target target;
        synchronized (views) {
            Target old = views.get(video);
            if (old != null) return old;
            target = new Target(video);
            views.put(video, target);
        }
        Runnable register = () -> {
            target.update();
            if (!observingDisplays) observeDisplays(video.getContext());
            if (video.isAttachedToWindow()) target.observeStatus(video);
            video.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> target.update());
            video.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) {
                    target.observeStatus(view);
                    target.update();
                }
                @Override public void onViewDetachedFromWindow(View view) {
                    target.stopObservingStatus();
                    target.attached = false;
                    target.visible = false;
                    target.lastHost.clear();
                    changed.accept(target);
                }
            });
        };
        if (Looper.myLooper() == Looper.getMainLooper()) register.run();
        else ui.post(register);
        return target;
    }

    private void observeDisplays(Context context) {
        Context application = context.getApplicationContext();
        if (application == null) return;
        DisplayManager displays = application.getSystemService(DisplayManager.class);
        if (displays == null) return;
        displays.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { refreshTargets(); }
            @Override public void onDisplayRemoved(int id) { refreshTargets(); }
            @Override public void onDisplayChanged(int id) { refreshTargets(); }
        }, ui);
        observingDisplays = true;
    }

    void refreshTargets() {
        synchronized (views) {
            for (Target target : views.values()) target.update();
        }
    }
}
