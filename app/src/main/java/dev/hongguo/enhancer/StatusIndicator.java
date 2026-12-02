package dev.hongguo.enhancer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

final class StatusIndicator {
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final WeakHashMap<ViewGroup, WeakReference<StatusIndicator>> OWNERS = new WeakHashMap<>();
    private final long id = NEXT_ID.incrementAndGet();
    private final WeakReference<View> anchor;
    private boolean detailed;
    private final Runnable expire = this::hide;
    private ViewGroup parent;
    private TextView badge;
    private Resolution.Size lastLoggedScreen;
    private Resolution.Size lastLoggedOutput;
    private VideoAlgorithm lastLoggedAlgorithm;
    private Frame current;
    private volatile boolean closed;

    record Frame(Resolution.Size source, Resolution.Size screen, List<Resolution.Size> stages, Resolution.Size window,
                 VideoAlgorithm algorithm, FrameMetrics.Sample metrics) {}

    StatusIndicator(View view, boolean detailed) {
        anchor = new WeakReference<>(view);
        this.detailed = detailed;
    }

    void frame(Frame frame) {
        UI.post(() -> {
            if (closed) return;
            current = frame;
            show(frame, true);
        });
    }

    void detailed(boolean value) {
        UI.post(() -> {
            if (closed || detailed == value) return;
            detailed = value;
            removeBadge();
            if (current != null) show(current, true);
        });
    }

    void invalidate() {
        UI.post(() -> {
            current = null;
            hide();
        });
    }

    private CharSequence label(Frame frame) {
        if (!detailed) return frame.algorithm().shortLabel;
        String title = frame.algorithm().label;
        StringBuilder text = new StringBuilder(title);
        List<Resolution.Size> sizes = Resolution.chain(frame.source(), frame.stages(), frame.window());
        for (int i = 0; i < sizes.size(); i++) {
            text.append(i == 0 ? "\n" : "\u00a0→ ").append(sizes.get(i));
        }
        FrameMetrics.Sample stats = frame.metrics();
        if (stats != null) {
            text.append(String.format(Locale.ROOT, "\nSubmit %.1f FPS", stats.fps()));
            if (stats.estimatedDropped() >= 0) {
                text.append(" · ~").append(stats.estimatedDropped()).append(" dropped");
            }
            text.append(String.format(Locale.ROOT, "\nAvg %.1f ms · P95 %.1f ms", stats.avgMs(), stats.p95Ms()));
        }
        SpannableString label = new SpannableString(text);
        label.setSpan(new TypefaceSpan("sans-serif-medium"), 0, title.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return label;
    }

    private void show(Frame frame, boolean refresh) {
        View view = anchor.get();
        if (closed || view == null || !view.isShown() || view.getWindowVisibility() != View.VISIBLE
                || !(view.getRootView() instanceof ViewGroup root)) {
            hide();
            return;
        }
        if (frame.screen() == null || !frame.screen().equals(ViewTargets.displaySize(view))) {
            hide();
            return;
        }
        Rect visible = new Rect();
        if (!view.getGlobalVisibleRect(visible) || visible.width() < view.getWidth() * .66f
                || visible.height() < view.getHeight() * .66f) {
            hide();
            return;
        }
        WeakReference<StatusIndicator> reference = OWNERS.get(root);
        StatusIndicator previous = reference == null ? null : reference.get();
        if (previous != null && previous != this) {
            if (previous.id > id) {
                hide();
                return;
            }
            previous.hide();
        }
        if (parent != root) {
            hide();
            parent = root;
            OWNERS.put(root, new WeakReference<>(this));
        }
        if (refresh) {
            Diagnostics.activeAlgorithm(frame.algorithm());
            UI.removeCallbacks(expire);
            UI.postDelayed(expire, frame.algorithm() == VideoAlgorithm.ORIGINAL ? 1850 : 1500);
        }
        CharSequence label = label(frame);
        if (label.length() == 0) {
            removeBadge();
            return;
        }
        if (badge == null) {
            badge = create(view.getContext());
            root.getOverlay().add(badge);
        }
        badge.setText(label);
        int inset = dp(view.getContext(), 12);
        badge.measure(View.MeasureSpec.makeMeasureSpec(Math.max(1, visible.width() - 2 * inset), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(Math.max(1, visible.height() - inset), View.MeasureSpec.AT_MOST));
        int width = badge.getMeasuredWidth();
        int height = badge.getMeasuredHeight();
        int right = Math.max(visible.left + width, visible.right - inset);
        int top = Math.min(visible.bottom - height, visible.top + inset);
        badge.layout(right - width, top, right, top + height);
        root.invalidate();

        if (frame.window() != null && (!frame.screen().equals(lastLoggedScreen)
                || !frame.window().equals(lastLoggedOutput) || frame.algorithm() != lastLoggedAlgorithm)) {
            lastLoggedScreen = frame.screen();
            lastLoggedOutput = frame.window();
            lastLoggedAlgorithm = frame.algorithm();
            Diagnostics.info("status screen=" + lastLoggedScreen + " displayedWidth="
                    + lastLoggedOutput.width() + " displayedHeight=" + lastLoggedOutput.height()
                    + " algorithm=" + lastLoggedAlgorithm);
        }
    }

    private TextView create(Context context) {
        TextView label = new TextView(context);
        label.setTextColor(Color.WHITE);
        label.setTextSize(detailed ? 12 : 11);
        label.setTypeface(Typeface.create(detailed ? "sans-serif" : "sans-serif-medium", Typeface.NORMAL));
        label.setLetterSpacing(detailed ? 0 : .08f);
        label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        label.setIncludeFontPadding(false);
        label.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
        label.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
        label.setMaxLines(detailed ? Integer.MAX_VALUE : 1);
        label.setPadding(dp(context, 7), dp(context, 5), dp(context, 7), dp(context, 5));
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable background = new GradientDrawable();
        background.setColor(detailed ? 0xe51a2b29 : 0xc0212525);
        background.setCornerRadius(dp(context, 3));
        label.setBackground(background);
        return label;
    }

    private static int dp(Context context, int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    private void hide() {
        removeBadge();
        if (parent != null) {
            WeakReference<StatusIndicator> reference = OWNERS.get(parent);
            if (reference != null && reference.get() == this) OWNERS.remove(parent);
        }
        parent = null;
    }

    private void removeBadge() {
        if (parent != null && badge != null) parent.getOverlay().remove(badge);
        badge = null;
    }

    void close() {
        closed = true;
        UI.removeCallbacks(expire);
        UI.post(this::hide);
    }
}
