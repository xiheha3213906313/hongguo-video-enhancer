package dev.hongguo.enhancer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.IntConsumer;

public final class SettingsActivity extends Activity {
    private static final int BACKGROUND = 0xfff5f5f7;
    private static final int INK = 0xff191a22;
    private static final int SECONDARY = 0xff56586a;
    private static final int ACCENT = 0xff593ac9;
    private static final int TINT = 0xffeeebfb;
    private static final int DIVIDER = 0xffeeeeF2;
    private static final int[] INPUTS = {540, 720, 1080};
    private static final int[] OUTPUTS = {1080, 1440, 2160, 0};
    private static final String[] MODES = {"原画", "AMD FSR 1（EASU + RCAS）", "FSRCNN"};
    private static final String[] FALLBACK_LABELS = {"保持当前模型", "FSR 1", "原画"};
    private static final String[] INPUT_LABELS = {"540p", "720p", "1080p", "自定义"};
    private static final String[] OUTPUT_LABELS = {"1080p", "1440p", "2160p", "屏幕上限"};
    private static final String[] STATUS_LABELS = {"简洁", "详细"};
    private static final String CUSTOM = "customInputSelected";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable saveInput = () -> applyCustom(true);
    private final Runnable refreshActive = new Runnable() {
        @Override public void run() {
            updateActive();
            ui.postDelayed(this, 600);
        }
    };
    private Settings settings;
    private boolean customSelected;
    private TextView active;
    private TextView modeValue;
    private TextView inputValue;
    private TextView outputValue;
    private TextView statusValue;
    private TextView fallbackValue;
    private EditText custom;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var preferences = Settings.preferences(this);
        settings = Settings.read(preferences);
        customSelected = preferences.getBoolean(CUSTOM, indexOf(INPUTS, settings.input()) < 0);
        try {
            grantUriPermission(Settings.TARGET, Settings.URI, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (RuntimeException unavailable) {
            // The provider also grants access to the verified host package.
        }

        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFillViewport(true);
        FrameLayout center = new FrameLayout(this);
        scroll.addView(center);
        LinearLayout page = column();
        page.setPadding(dp(20), dp(28), dp(20), dp(24));
        FrameLayout.LayoutParams pageSize = new FrameLayout.LayoutParams(
                dp(Math.min(600, getResources().getConfiguration().screenWidthDp)), -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        center.addView(page, pageSize);
        setContentView(scroll);

        TextView title = text(BuildConfig.PROBE_ONLY ? "红果视频增强 · 诊断版" : "红果视频增强", 28, INK, true);
        title.setPadding(dp(2), 0, dp(2), dp(20));
        page.addView(title);
        LinearLayout settingsCard = card(page);

        modeValue = setting(settingsCard, "增强模式", () -> choose("增强模式", MODES, settings.mode(), i ->
                apply(new Settings(i, settings.input(), settings.output(), settings.detailed(), settings.aiFallback()))));
        active = text("", 13, ACCENT, true);
        active.setVisibility(View.GONE);
        ((LinearLayout) modeValue.getParent()).addView(active);
        divider(settingsCard);
        inputValue = setting(settingsCard, "输入下采样", () -> choose("输入下采样", INPUT_LABELS,
                customSelected ? INPUTS.length : indexOf(INPUTS, settings.input()), this::chooseInput));
        custom = new EditText(this);
        custom.setSingleLine();
        custom.setInputType(InputType.TYPE_CLASS_NUMBER);
        custom.setImeOptions(EditorInfo.IME_ACTION_DONE);
        custom.setTextSize(16);
        custom.setTextColor(INK);
        custom.setContentDescription("自定义输入分辨率");
        custom.setHint("最低 540p");
        custom.setText(Integer.toString(settings.input()));
        custom.setPadding(dp(12), dp(8), dp(12), dp(8));
        custom.setMinHeight(dp(48));
        custom.setBackground(shape(TINT, 10));
        LinearLayout.LayoutParams editSize = new LinearLayout.LayoutParams(-1, -2);
        editSize.setMargins(dp(16), 0, dp(16), dp(12));
        settingsCard.addView(custom, editSize);
        custom.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                ui.removeCallbacks(saveInput);
                if (customSelected) ui.postDelayed(saveInput, 300);
            }
            @Override public void afterTextChanged(Editable value) {}
        });
        custom.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            ui.removeCallbacks(saveInput);
            if (applyCustom(true)) {
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(custom.getWindowToken(), 0);
                custom.clearFocus();
            }
            return true;
        });
        divider(settingsCard);
        outputValue = setting(settingsCard, "超分输出", () -> choose("超分输出", OUTPUT_LABELS,
                indexOf(OUTPUTS, settings.output()), i -> apply(new Settings(settings.mode(),
                        settings.input(), OUTPUTS[i], settings.detailed(), settings.aiFallback()))));
        divider(settingsCard);
        fallbackValue = setting(settingsCard, "超分遇到问题时", () -> choose("超分遇到问题时", FALLBACK_LABELS,
                settings.aiFallback(), i -> apply(new Settings(settings.mode(),
                        settings.input(), settings.output(), settings.detailed(), i))));
        divider(settingsCard);
        statusValue = setting(settingsCard, "状态指示器", () -> choose("状态指示器", STATUS_LABELS,
                settings.detailed() ? 1 : 0, i -> apply(new Settings(settings.mode(),
                        settings.input(), settings.output(), i == 1, settings.aiFallback()))));

        LinearLayout diagnostics = card(page);
        setting(diagnostics, "诊断日志", this::showDiagnostics).setVisibility(View.GONE);
        updateValues();
    }

    @Override protected void onStart() {
        super.onStart();
        ui.post(refreshActive);
    }

    @Override protected void onStop() {
        super.onStop();
        ui.removeCallbacks(refreshActive);
        ui.removeCallbacks(saveInput);
        if (customSelected) applyCustom(false);
    }

    private void updateActive() {
        String algorithm = null;
        try (Cursor result = getContentResolver().query(Settings.ACTIVE_URI, null, null, null, null)) {
            if (result != null && result.moveToFirst()) algorithm = result.getString(0);
        }
        active.setText(algorithm == null ? "" : "运行中 · " + algorithm);
        active.setVisibility(algorithm == null ? View.GONE : View.VISIBLE);
    }

    private void chooseInput(int index) {
        ui.removeCallbacks(saveInput);
        customSelected = index == INPUTS.length;
        Settings.preferences(this).edit().putBoolean(CUSTOM, customSelected).apply();
        custom.setError(null);
        custom.setText(Integer.toString(customSelected ? settings.input() : INPUTS[index]));
        if (!customSelected) {
            apply(new Settings(settings.mode(), INPUTS[index], settings.output(), settings.detailed(), settings.aiFallback()));
        } else {
            updateValues();
            custom.requestFocus();
            custom.setSelection(custom.length());
            custom.post(() -> getSystemService(InputMethodManager.class)
                    .showSoftInput(custom, InputMethodManager.SHOW_IMPLICIT));
        }
    }

    private boolean applyCustom(boolean showError) {
        if (!customSelected) return false;
        int value;
        try {
            value = Integer.parseInt(custom.getText().toString().trim());
            if (value < 540) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            if (showError) custom.setError("请输入 540 或以上的整数");
            return false;
        }
        custom.setError(null);
        apply(new Settings(settings.mode(), value, settings.output(), settings.detailed(), settings.aiFallback()));
        return true;
    }

    private void apply(Settings next) {
        if (!next.equals(settings)) {
            settings = next;
            next.save(this);
        }
        updateValues();
    }

    private void updateValues() {
        modeValue.setText(MODES[settings.mode()]);
        inputValue.setText((customSelected ? "自定义 · " : "") + settings.input() + "p");
        custom.setVisibility(customSelected ? View.VISIBLE : View.GONE);
        outputValue.setText(OUTPUT_LABELS[indexOf(OUTPUTS, settings.output())]);
        fallbackValue.setText(FALLBACK_LABELS[settings.aiFallback()]);
        statusValue.setText(STATUS_LABELS[settings.detailed() ? 1 : 0]);
    }

    private void choose(String title, String[] options, int selected, IntConsumer listener) {
        LinearLayout panel = column();
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        AlertDialog dialog = new AlertDialog.Builder(this).create();
        dialog.setView(panel);
        TextView heading = text(title, 20, INK, true);
        heading.setPadding(dp(14), dp(12), dp(14), dp(8));
        panel.addView(heading);
        for (int i = 0; i < options.length; i++) {
            int choice = i;
            RadioButton option = new RadioButton(this);
            option.setText(options[i]);
            option.setTextSize(16);
            option.setTextColor(i == selected ? ACCENT : INK);
            option.setButtonDrawable(null);
            option.setChecked(i == selected);
            if (i == selected) {
                TextView check = text("✓", 18, ACCENT, true);
                check.setGravity(Gravity.CENTER);
                FrameLayout row = new FrameLayout(this);
                row.addView(option, new FrameLayout.LayoutParams(-1, -2));
                FrameLayout.LayoutParams checkSize = new FrameLayout.LayoutParams(dp(44), -1, Gravity.END);
                row.addView(check, checkSize);
                check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                panel.addView(row);
            } else {
                panel.addView(option);
            }
            option.setMinHeight(dp(52));
            option.setGravity(Gravity.CENTER_VERTICAL);
            option.setPaddingRelative(dp(14), dp(5), dp(40), dp(5));
            option.setBackground(ripple(i == selected ? TINT : Color.WHITE, 10));
            option.setOnClickListener(view -> {
                dialog.dismiss();
                listener.accept(choice);
            });
        }
        dialog.show();
        dialog.getWindow().setBackgroundDrawable(shape(Color.WHITE, 18));
        dialog.getWindow().setLayout(dp(Math.min(420, getResources().getConfiguration().screenWidthDp - 36)), -2);
    }

    private void showDiagnostics() {
        String snapshot;
        boolean readable;
        try {
            snapshot = LocalLog.contents(this);
            readable = true;
        } catch (java.io.IOException failure) {
            snapshot = "";
            readable = false;
        }
        ScrollView scroll = new ScrollView(this);
        TextView lines = text(readable ? (snapshot.isEmpty() ? "暂无日志" : snapshot) : "读取日志失败",
                11, INK, false);
        lines.setTypeface(Typeface.MONOSPACE);
        lines.setTextIsSelectable(true);
        lines.setPadding(dp(20), dp(10), dp(20), dp(10));
        scroll.addView(lines);
        String captured = snapshot;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("诊断日志")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .setPositiveButton("复制全部", (ignored, which) -> getSystemService(ClipboardManager.class)
                        .setPrimaryClip(ClipData.newPlainText("红果超分诊断日志", captured)))
                .setNeutralButton("清空", (ignored, which) -> LocalLog.clear(this))
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!snapshot.isEmpty());
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!snapshot.isEmpty());
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private TextView setting(LinearLayout card, String name, Runnable click) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(16), dp(12), dp(15), dp(12));
        row.setMinimumHeight(dp(60));
        row.setBackground(ripple(Color.TRANSPARENT, 14));
        row.setOnClickListener(view -> click.run());
        row.setFocusable(true);
        LinearLayout labels = column();
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1f));
        labels.addView(text(name, 16, INK, true));
        TextView value = text("", 14, SECONDARY, false);
        value.setPadding(0, dp(2), 0, 0);
        labels.addView(value);
        TextView arrow = text("›", 26, ACCENT, false);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow);
        card.addView(row);
        return value;
    }

    private LinearLayout card(LinearLayout page) {
        LinearLayout card = column();
        card.setBackground(shape(Color.WHITE, 16));
        card.setClipToOutline(true);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = dp(12);
        page.addView(card, size);
        return card;
    }

    private void divider(LinearLayout card) {
        View divider = new View(this);
        divider.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, dp(1));
        size.setMargins(dp(16), 0, dp(16), 0);
        card.addView(divider, size);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(String value, int size, int color, boolean medium) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (medium) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private RippleDrawable ripple(int fill, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x19593ac9), shape(fill, radius), shape(Color.WHITE, radius));
    }

    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private static int indexOf(int[] values, int key) {
        for (int i = 0; i < values.length; i++) if (values[i] == key) return i;
        return -1;
    }
}
