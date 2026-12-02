package dev.hongguo.enhancer;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class PlaybackComparison {
    interface Video {
        View view();
        VideoAlgorithm algorithm();
    }

    private static final int BACKGROUND = 0xf0212525;
    private static final int ACCENT = 0xff9ff0d7;
    private static final int MUTED = 0xffcad2d0;

    private final BiFunction<View, Rect, Video> findVideo;
    private final Supplier<UpscaleModel> selectedModel;
    private final Consumer<UpscaleModel> selectModel;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean refreshPending = new AtomicBoolean();
    private final Rect visible = new Rect();
    private final Rect popupBounds = new Rect();
    private final EnumMap<UpscaleModel, TextView> options = new EnumMap<>(UpscaleModel.class);
    private final ViewTreeObserver.OnPreDrawListener beforeDraw = () -> {
        refresh();
        return true;
    };
    private final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) {
            windowUnavailable = false;
            observeDraws();
            invalidate();
        }

        @Override public void onViewDetachedFromWindow(View view) {
            stopObservingDraws();
            hide();
        }
    };

    private View root;
    private ViewTreeObserver drawObserver;
    private Video video;
    private PopupWindow popup;
    private LinearLayout content;
    private TextView ball;
    private ScrollView menuScroll;
    private LinearLayout menu;
    private TextView actual;
    private UpscaleModel shownModel;
    private VideoAlgorithm shownAlgorithm;
    private boolean expanded;
    private boolean windowUnavailable;

    PlaybackComparison(BiFunction<View, Rect, Video> findVideo, Supplier<UpscaleModel> selectedModel,
            Consumer<UpscaleModel> selectModel) {
        this.findVideo = findVideo;
        this.selectedModel = selectedModel;
        this.selectModel = selectModel;
    }

    void resume(Activity activity) {
        View next = PlaybackScene.forActivity(activity.getClass().getName()) == null
                ? null : activity.getWindow().getDecorView();
        if (root == next) return;
        detach();
        root = next;
        if (root != null) {
            root.addOnAttachStateChangeListener(attachment);
            if (root.isAttachedToWindow()) observeDraws();
            refresh();
        }
    }

    void pause(Activity activity) {
        if (root != null && root == activity.getWindow().peekDecorView()) detach();
    }

    void invalidate() {
        if (refreshPending.compareAndSet(false, true)) {
            ui.post(() -> {
                refreshPending.set(false);
                refresh();
            });
        }
    }

    private void refresh() {
        if (root == null || !root.isAttachedToWindow() || root.getWindowToken() == null
                || root.getWindowVisibility() != View.VISIBLE || windowUnavailable) {
            hide();
            return;
        }
        Video next = findVideo.apply(root, visible);
        View view = next == null ? null : next.view();
        Context context = root.getContext();
        int inset = dp(context, 12);
        int ballSize = dp(context, 48);
        if (view == null || !view.getGlobalVisibleRect(visible)
                || visible.width() < ballSize + 2 * inset || visible.height() < ballSize + 2 * inset) {
            hide();
            return;
        }
        if (video != next) expanded = false;
        video = next;
        if (content == null) create(context);
        ball.setVisibility(expanded ? View.GONE : View.VISIBLE);
        menuScroll.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (expanded) updateMenu();
        int width = expanded ? Math.min(dp(context, 200), visible.width() - 2 * inset) : ballSize;
        int heightLimit = Math.max(ballSize, root.getHeight() - 2 * inset);
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightLimit, View.MeasureSpec.AT_MOST));
        int height = content.getMeasuredHeight();
        int left = visible.left + inset;
        int top = Math.max(inset, Math.min(visible.centerY() - height / 2, root.getHeight() - height - inset));
        place(left, top, width, height);
    }

    private void create(Context context) {
        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        ball = text(context, 13);
        ball.setText("对比");
        ball.setContentDescription("展开效果对比");
        ball.setGravity(Gravity.CENTER);
        ball.setBackground(background(BACKGROUND, dp(context, 24)));
        ball.setOnClickListener(view -> {
            expanded = true;
            refresh();
        });
        content.addView(ball, LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 48));

        menuScroll = new ScrollView(context);
        menuScroll.setBackground(background(BACKGROUND, dp(context, 12)));
        menuScroll.setClipToOutline(true);
        menu = new LinearLayout(context);
        menu.setOrientation(LinearLayout.VERTICAL);
        actual = menuRow(context, 12);
        actual.setTextColor(MUTED);
        actual.setOnClickListener(view -> {
            expanded = false;
            refresh();
        });
        for (UpscaleModel model : UpscaleModel.values()) {
            TextView option = menuRow(context, 14);
            option.setOnClickListener(view -> choose(model));
            options.put(model, option);
        }
        menuScroll.addView(menu, ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT);
        content.addView(menuScroll, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private TextView menuRow(Context context, int size) {
        TextView row = text(context, size);
        int padding = dp(context, 12);
        row.setPadding(padding, 0, padding, 0);
        menu.addView(row, LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 48));
        return row;
    }

    private void updateMenu() {
        VideoAlgorithm algorithm = video.algorithm();
        if (shownAlgorithm != algorithm || actual.length() == 0) {
            shownAlgorithm = algorithm;
            String label = algorithm == null ? "等待画面" : "最近处理记录 · " + algorithm.shortLabel;
            actual.setText(label + "  ⌃");
            actual.setContentDescription(label + "，点按收起");
        }
        UpscaleModel selected = selectedModel.get();
        if (shownModel == selected) return;
        shownModel = selected;
        options.forEach((model, option) -> {
            boolean checked = model == selected;
            option.setSelected(checked);
            option.setText(checked ? "✓  " + model.label : model.label);
            option.setTextColor(checked ? ACCENT : Color.WHITE);
        });
    }

    private void choose(UpscaleModel model) {
        Video previous = video;
        refresh();
        if (video == null || previous != video) return;
        expanded = false;
        selectModel.accept(model);
        refresh();
    }

    private void place(int left, int top, int width, int height) {
        try {
            if (popup != null && popup.isShowing()) {
                if (popupBounds.left == left && popupBounds.top == top
                        && popupBounds.width() == width && popupBounds.height() == height) return;
                popup.update(left, top, width, height);
            } else {
                popup = new PopupWindow(content, width, height, false);
                popup.setTouchable(true);
                popup.setOutsideTouchable(false);
                popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
                popup.setAnimationStyle(0);
                popup.setWindowLayoutType(WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL);
                popup.showAtLocation(root, Gravity.TOP | Gravity.LEFT, left, top);
            }
            popupBounds.set(left, top, left + width, top + height);
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException
                | IllegalArgumentException | IllegalStateException unavailable) {
            windowUnavailable = true;
            Diagnostics.warning("comparison window unavailable", unavailable);
            hide();
        }
    }

    private void detach() {
        hide();
        if (root == null) return;
        root.removeOnAttachStateChangeListener(attachment);
        stopObservingDraws();
        root = null;
        windowUnavailable = false;
    }

    private void observeDraws() {
        drawObserver = root.getViewTreeObserver();
        drawObserver.addOnPreDrawListener(beforeDraw);
    }

    private void stopObservingDraws() {
        if (drawObserver != null && drawObserver.isAlive()) drawObserver.removeOnPreDrawListener(beforeDraw);
        drawObserver = null;
    }

    private void hide() {
        if (popup != null) {
            try {
                popup.dismiss();
            } catch (IllegalArgumentException detached) {
                // The host may already have removed its sub-window.
            }
            popup = null;
        }
        video = null;
        content = null;
        ball = null;
        menuScroll = null;
        menu = null;
        actual = null;
        options.clear();
        shownModel = null;
        shownAlgorithm = null;
        expanded = false;
    }

    private static TextView text(Context context, int size) {
        TextView text = new TextView(context);
        text.setTextColor(Color.WHITE);
        text.setTextSize(size);
        text.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        text.setSingleLine();
        text.setEllipsize(TextUtils.TruncateAt.END);
        return text;
    }

    private static GradientDrawable background(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(radius);
        return background;
    }

    private static int dp(Context context, int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }
}
