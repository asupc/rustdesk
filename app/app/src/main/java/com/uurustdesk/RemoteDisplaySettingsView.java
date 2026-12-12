package com.uurustdesk;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/** UU 风格的帧率、预设画质和自定义目标码率面板。 */
final class RemoteDisplaySettingsView extends LinearLayout {
    private static final int ACCENT = 0xFF3A7BFC;
    private static final int CARD = 0xE5626269;
    private static final int SECONDARY = 0x99FFFFFF;
    private static final int[] FRAME_RATES = {30, 60, 90, 120, 144};
    private static final String[] PRESETS = {"auto", "hd", "ultra", "original"};
    private static final String[] PRESET_LABELS = {"自动", "高清", "超清", "原画"};
    private static final int[] BITRATE_STEPS = {0, 19, 35, 45, 49, 50, 55, 60, 65};
    private static final int[] BITRATE_KBPS = {1000, 20000, 100000, 300000, 400000, 500000, 1000000, 2000000, Integer.MAX_VALUE};

    private final RemoteControls.Actions actions;
    private boolean adjustingBitrate;

    RemoteDisplaySettingsView(Context context, RemoteControls.Actions actions) {
        super(context);
        this.actions = actions;
        setOrientation(VERTICAL);
        showSettings();
    }

    boolean isAdjustingBitrate() {
        return adjustingBitrate;
    }

    private void showSettings() {
        JSONObject settings = actions.displaySettings();
        boolean supported = settings != null && settings.optBoolean("supported");
        int fps = supported ? settings.optInt("fps", 30) : 30;
        int maxFps = supported ? settings.optInt("max_fps", 120) : 0;
        int selectedFps = -1;
        for (int i = 0; i < FRAME_RATES.length; i++) {
            if (FRAME_RATES[i] == fps) selectedFps = i;
        }
        addTabs(this, new String[]{"30 帧", "60 帧", "90 帧", "120 帧", "144 帧"}, selectedFps,
                i -> supported && FRAME_RATES[i] <= maxFps,
                i -> actions.setDisplaySetting("picture_fps", "", FRAME_RATES[i]), CARD);
        TextView frameHint = text(supported ? "当前 " + fps + " 帧 · 最高支持 " + maxFps + " 帧"
                : "当前连接暂不支持调整帧率与画质", 10, 0x80FFFFFF);
        LayoutParams hintParams = matchWrap();
        hintParams.topMargin = dp(5);
        addView(frameHint, hintParams);

        boolean bitrateSupported = supported && settings.optBoolean("bitrate_supported");
        boolean custom = bitrateSupported && settings.optBoolean("custom");
        LinearLayout quality = vertical();
        quality.setBackground(shape(0xE5707076, 8));
        quality.setClipToOutline(true);
        LayoutParams qualityParams = matchWrap();
        qualityParams.topMargin = dp(12);
        addView(quality, qualityParams);
        addTabs(quality, new String[]{"预设画质", "自定义码率"}, custom ? 1 : 0,
                i -> supported && (i == 0 || bitrateSupported),
                i -> actions.setDisplaySetting("picture_mode", i == 0 ? "preset" : "custom", 0), Color.TRANSPARENT);

        if (custom && bitrateSupported) {
            showCustomBitrate(quality, settings);
        } else {
            int preset = 0;
            String current = supported ? settings.optString("preset", "auto") : "auto";
            for (int i = 0; i < PRESETS.length; i++) {
                if (PRESETS[i].equals(current)) preset = i;
            }
            addTabs(quality, PRESET_LABELS, preset, i -> supported,
                    i -> actions.setDisplaySetting("picture_preset", PRESETS[i], 0), CARD);
        }
        String hint;
        if (custom && bitrateSupported) {
            hint = "实际码率会随网络状况和画面内容调整";
        } else if (supported && !bitrateSupported) {
            hint = settings.optString("bitrate_hint", "画面就绪后可调整自定义码率");
        } else {
            String preset = supported ? settings.optString("preset", "auto") : "auto";
            hint = switch (preset) {
                case "hd" -> "清晰流畅，适合日常办公";
                case "ultra" -> "呈现更多画面细节，适合影音和游戏";
                case "original" -> "使用最高画质，适合高速网络";
                default -> "根据网络状况自动调整画质";
            };
        }
        TextView explanation = text(hint, 11, 0x80FFFFFF);
        explanation.setLineSpacing(dp(2), 1);
        LayoutParams explanationParams = matchWrap();
        explanationParams.topMargin = dp(5);
        addView(explanation, explanationParams);
    }

    private void showCustomBitrate(LinearLayout parent, JSONObject settings) {
        int min = settings.optInt("min_bitrate_kbps", 1000);
        int max = Math.max(min, settings.optInt("max_bitrate_kbps", min));
        int current = Math.max(min, Math.min(max, settings.optInt("bitrate_kbps", min)));
        LinearLayout custom = vertical();
        custom.setPadding(dp(12), dp(12), dp(12), dp(10));
        custom.setBackground(shape(CARD, 0));
        parent.addView(custom, matchWrap());

        FrameLayout cursor = new FrameLayout(getContext());
        custom.addView(cursor, new LayoutParams(-1, dp(29)));
        TextView value = text(formatBitrate(current), 11, Color.WHITE);
        value.setGravity(Gravity.CENTER);
        value.setTypeface(null, Typeface.BOLD);
        value.setPadding(dp(8), 0, dp(8), 0);
        value.setBackground(shape(ACCENT, 4));
        cursor.addView(value, new FrameLayout.LayoutParams(-2, dp(25)));

        SeekBar slider = new SeekBar(getContext());
        slider.setPadding(dp(10), 0, dp(10), 0);
        slider.setSplitTrack(false);
        slider.setMax(Math.max(1, progressFor(max, min)));
        slider.setProgress(Math.min(slider.getMax(), progressFor(current, min)));
        GradientDrawable track = shape(0xF247474D, 10);
        track.setStroke(dp(1), 0xB286898E);
        ClipDrawable progress = new ClipDrawable(shape(ACCENT, 10), Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable rail = new LayerDrawable(new android.graphics.drawable.Drawable[]{track, progress});
        rail.setId(0, android.R.id.background);
        rail.setId(1, android.R.id.progress);
        for (int i = 0; i < 2; i++) {
            rail.setLayerHeight(i, dp(8));
            rail.setLayerGravity(i, Gravity.CENTER_VERTICAL);
        }
        slider.setProgressDrawable(rail);
        GradientDrawable thumb = shape(Color.WHITE, 10);
        thumb.setSize(dp(20), dp(20));
        thumb.setStroke(dp(1), 0xFF275BD6);
        slider.setThumb(thumb);
        slider.setThumbOffset(dp(10));
        slider.setContentDescription("自定义目标码率，" + formatBitrate(current));
        custom.addView(slider, new LayoutParams(-1, dp(32)));
        slider.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> positionCursor(cursor, value, slider));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int position, boolean fromUser) {
                if (!fromUser) return;
                int bitrate = Math.min(max, bitrateFor(position, min));
                value.setText(formatBitrate(bitrate));
                seekBar.setContentDescription("自定义目标码率，" + formatBitrate(bitrate));
                positionCursor(cursor, value, seekBar);
                if (!adjustingBitrate) applyBitrate(bitrate);
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {
                adjustingBitrate = true;
            }

            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                adjustingBitrate = false;
                applyBitrate(Math.min(max, bitrateFor(seekBar.getProgress(), min)));
            }
        });

        LinearLayout ends = new LinearLayout(getContext());
        ends.setGravity(Gravity.CENTER_VERTICAL);
        ends.addView(text("极致省流", 11, SECONDARY), new LayoutParams(0, -2, 1));
        TextView high = text("超清画质", 11, SECONDARY);
        high.setGravity(Gravity.RIGHT);
        ends.addView(high, new LayoutParams(0, -2, 1));
        custom.addView(ends, matchWrap());
        View divider = new View(getContext());
        divider.setBackgroundColor(0x4D86898E);
        LayoutParams dividerParams = new LayoutParams(-1, dp(1));
        dividerParams.setMargins(0, dp(10), 0, dp(8));
        custom.addView(divider, dividerParams);
        custom.addView(text("最高支持约 " + formatBitrate(max), 11, 0xB3FFFFFF), matchWrap());
    }

    private void applyBitrate(int kbps) {
        actions.setDisplaySetting("picture_bitrate", "", kbps);
    }

    private void positionCursor(FrameLayout cursor, TextView value, SeekBar slider) {
        value.measure(MeasureSpec.makeMeasureSpec(cursor.getWidth(), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(25), MeasureSpec.EXACTLY));
        float fraction = (float) slider.getProgress() / Math.max(1, slider.getMax());
        if (slider.getLayoutDirection() == LAYOUT_DIRECTION_RTL) fraction = 1f - fraction;
        float center = slider.getPaddingLeft()
                + fraction * (slider.getWidth() - slider.getPaddingLeft() - slider.getPaddingRight());
        value.setTranslationX(Math.max(0, Math.min(cursor.getWidth() - value.getMeasuredWidth(),
                center - value.getMeasuredWidth() / 2f)));
    }

    /** 保留 UU 在低码率区间更细、高码率区间更快的滑杆步进。 */
    private int bitrateFor(int progress, int min) {
        for (int i = 1; i < BITRATE_STEPS.length; i++) {
            if (progress <= BITRATE_STEPS[i]) {
                int lower = i == 1 ? min : BITRATE_KBPS[i - 1];
                return lower + (int) ((long) (progress - BITRATE_STEPS[i - 1])
                        * (BITRATE_KBPS[i] - lower) / (BITRATE_STEPS[i] - BITRATE_STEPS[i - 1]));
            }
        }
        return BITRATE_KBPS[BITRATE_KBPS.length - 1];
    }

    private int progressFor(int bitrate, int min) {
        for (int i = 1; i < BITRATE_KBPS.length; i++) {
            if (bitrate <= BITRATE_KBPS[i]) {
                int lower = i == 1 ? min : BITRATE_KBPS[i - 1];
                long range = Math.max(1, BITRATE_KBPS[i] - lower);
                return BITRATE_STEPS[i - 1] + (int) (((bitrate - lower)
                        * (long) (BITRATE_STEPS[i] - BITRATE_STEPS[i - 1]) + range - 1) / range);
            }
        }
        return BITRATE_STEPS[BITRATE_STEPS.length - 1];
    }

    private void addTabs(LinearLayout parent, String[] labels, int selected, IntPredicate enabled,
                         IntConsumer click, int background) {
        LinearLayout tabs = new LinearLayout(getContext());
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabs.setBackground(shape(background, parent == this ? 8 : 0));
        parent.addView(tabs, new LayoutParams(-1, dp(48)));
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            boolean active = selected == i;
            FrameLayout tab = new FrameLayout(getContext());
            tab.setSelected(active);
            tab.setEnabled(enabled.test(i));
            tab.setAlpha(tab.isEnabled() ? 1f : 0.4f);
            tab.setFocusable(tab.isEnabled());
            tab.setContentDescription(labels[i] + (active ? "，已选择" : "")
                    + (tab.isEnabled() ? "" : "，被控端暂不支持"));
            int color = active ? ACCENT : Color.TRANSPARENT;
            tab.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                    shape(color, 4), shape(Color.WHITE, 4)));
            TextView caption = text(labels[i], 12, Color.WHITE);
            caption.setGravity(Gravity.CENTER);
            tab.addView(caption, new FrameLayout.LayoutParams(-1, -1));
            if (active) {
                View dot = new View(getContext());
                dot.setBackground(shape(Color.WHITE, 2));
                FrameLayout.LayoutParams dotParams = new FrameLayout.LayoutParams(dp(6), dp(2),
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                dotParams.bottomMargin = dp(6);
                tab.addView(dot, dotParams);
            }
            if (tab.isEnabled()) tab.setOnClickListener(v -> {
                if (!active) click.accept(index);
            });
            tabs.addView(tab, new LayoutParams(0, -1, 1));
        }
    }

    private String formatBitrate(int kbps) {
        if (kbps % 1000 == 0) return (kbps / 1000) + "Mbps";
        return String.format(Locale.ROOT, kbps < 10 ? "%.3fMbps" : "%.2fMbps", kbps / 1000f);
    }

    private LinearLayout vertical() {
        LinearLayout view = new LinearLayout(getContext());
        view.setOrientation(VERTICAL);
        return view;
    }

    private TextView text(String title, int sp, int color) {
        TextView view = new TextView(getContext());
        view.setText(title);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private LayoutParams matchWrap() {
        return new LayoutParams(-1, -2);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
