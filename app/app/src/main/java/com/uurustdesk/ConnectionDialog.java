package com.uurustdesk;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.ArrayMap;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

final class ConnectionDialog extends Dialog {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int BRAND = R.color.dialog_brand;
    private static final int TEXT = R.color.dialog_text;
    private static final int SECONDARY_TEXT = R.color.dialog_secondary_text;
    private static final int HINT = R.color.dialog_hint;
    private static final int DIVIDER = R.color.dialog_divider;
    private static final int FIELD_FILL = R.color.dialog_field_fill;
    private static final int FIELD_FOCUSED = R.color.dialog_field_focused;
    private static final int ERROR = R.color.dialog_error;
    private static final int ERROR_FILL = R.color.dialog_error_fill;

    private final List<Runnable> themeUpdates = new ArrayList<>();
    private final LinearLayout body;
    private final Button actionButton;
    private final ArrayMap<EditText, TextView> fieldErrors = new ArrayMap<>();

    ConnectionDialog(Context context, String title, String message, String actionLabel) {
        super(context, HomeTheme.isDark(context) ? android.R.style.Theme_Material_Dialog_NoActionBar
                : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        setTitle(title);

        // 让系统为浮动窗口避开系统栏和键盘，卡片整体可滚动以保留两个操作入口。
        ScrollView card = new ScrollView(context) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
                    int width = Math.min(dp(360), MeasureSpec.getSize(widthMeasureSpec));
                    widthMeasureSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        bindTheme(() -> card.setBackground(rounded(R.color.home_card, 24, Color.TRANSPARENT, 0)));
        card.setClipToOutline(true);
        card.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        card.setFocusableInTouchMode(true);
        card.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);

        LinearLayout content = vertical(context);
        card.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        body = vertical(context);
        body.setPadding(dp(24), dp(24), dp(24), dp(22));
        content.addView(body, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView heading = text(context, title, 20, TEXT);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            heading.setAccessibilityHeading(true);
        }
        body.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));
        if (!TextUtils.isEmpty(message)) {
            TextView description = text(context, message, 14, SECONDARY_TEXT);
            description.setGravity(Gravity.CENTER);
            description.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
            params.topMargin = dp(8);
            body.addView(description, params);
        }

        content.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(1)));
        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setBaselineAligned(false);
        content.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));

        Button cancelButton = button(context, "取消", SECONDARY_TEXT);
        cancelButton.setOnClickListener(view -> dismiss());
        actions.addView(cancelButton, new LinearLayout.LayoutParams(0, MATCH, 1f));
        actions.addView(divider(context), new LinearLayout.LayoutParams(dp(1), MATCH));
        actionButton = button(context, actionLabel, BRAND);
        actionButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        bindTheme(() -> actionButton.setTextColor(new ColorStateList(
                new int[][]{{-android.R.attr.state_enabled}, new int[0]},
                new int[]{getContext().getColor(HINT), getContext().getColor(BRAND)})));
        actionButton.setEnabled(false);
        actions.addView(actionButton, new LinearLayout.LayoutParams(0, MATCH, 1f));

        // 系统主题可能放大浮动窗口的最小宽度，此时卡片仍按自身宽度居中。
        FrameLayout container = new FrameLayout(context);
        container.addView(card, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        setContentView(container, new ViewGroup.LayoutParams(MATCH, WRAP));
        Window window = getWindow();
        window.setGravity(Gravity.CENTER);
        window.setBackgroundDrawable(new InsetDrawable(new ColorDrawable(Color.TRANSPARENT),
                dp(20), dp(12), dp(20), dp(12)));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.36f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        updateSystemBars();
        setCanceledOnTouchOutside(true);
        card.requestFocus();
    }

    @Override public void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateSystemBars();
    }

    private void updateSystemBars() {
        // 状态栏保持可见，导航栏可通过边缘滑动临时呼出。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller == null) return;
            int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(HomeTheme.isDark(getContext()) ? 0 : lightBars, lightBars);
            controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.show(WindowInsets.Type.statusBars());
            controller.hide(WindowInsets.Type.navigationBars());
        } else {
            int flags = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            if (!HomeTheme.isDark(getContext())) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    void updateTheme() {
        for (Runnable update : themeUpdates) update.run();
        updateSystemBars();
    }

    private void bindTheme(Runnable update) {
        themeUpdates.add(update);
        update.run();
    }

    EditText addField(String label, String hint, String value, int inputType) {
        Context context = body.getContext();
        LinearLayout row = vertical(context);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        rowParams.topMargin = dp(fieldErrors.isEmpty() ? 20 : 14);
        body.addView(row, rowParams);

        EditText input = new EditText(context);
        input.setId(View.generateViewId());
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setImeOptions(EditorInfo.IME_ACTION_UNSPECIFIED
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setTextSize(16);
        bindTheme(() -> {
            input.setTextColor(getContext().getColor(TEXT));
            input.setHintTextColor(getContext().getColor(HINT));
            TextView error = fieldErrors.get(input);
            input.setBackground(fieldBackground(error != null && error.getVisibility() == View.VISIBLE));
        });
        input.setHint(hint);
        input.setText(value);
        input.setMinHeight(dp(48));
        input.setBackgroundTintList(null);
        input.setBackground(fieldBackground(false));
        input.setPaddingRelative(dp(13), dp(10), dp(13), dp(10));

        TextView fieldLabel = text(context, label, 13, SECONDARY_TEXT);
        fieldLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        fieldLabel.setLabelFor(input.getId());
        row.addView(fieldLabel, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        inputParams.topMargin = dp(6);
        row.addView(input, inputParams);

        TextView error = text(context, null, 13, ERROR);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.setVisibility(View.GONE);
        LinearLayout.LayoutParams errorParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        errorParams.topMargin = dp(6);
        row.addView(error, errorParams);
        fieldErrors.put(input, error);
        input.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (error.getVisibility() == View.VISIBLE) {
                    info.setContentInvalid(true);
                    info.setError(error.getText());
                }
            }
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count,
                    int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before,
                    int count) {}
            @Override public void afterTextChanged(Editable text) {
                if (error.getVisibility() == View.VISIBLE) updateError(input, error, null);
            }
        });
        return input;
    }

    TextView addFooterLink(String label, Runnable onClick) {
        TextView link = text(body.getContext(), label, 13, BRAND);
        link.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        link.setGravity(Gravity.CENTER);
        link.setPadding(dp(8), dp(10), dp(8), dp(2));
        link.setOnClickListener(view -> onClick.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(8);
        body.addView(link, params);
        return link;
    }

    void setActionEnabled(boolean enabled) {
        actionButton.setEnabled(enabled);
    }

    void setOnAction(Runnable action) {
        actionButton.setOnClickListener(action == null ? null : view -> action.run());
        actionButton.setEnabled(action != null);
    }

    void showError(EditText field, String message) {
        if (field == null) return;
        TextView error = fieldErrors.get(field);
        if (error == null) {
            field.setError(message);
            field.requestFocus();
            return;
        }
        updateError(field, error, message);
        if (TextUtils.isEmpty(message)) return;
        field.requestFocus();

        // 等提示参与布局后再滚动，尽量同时露出输入框和错误提示。
        error.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                error.getViewTreeObserver().removeOnPreDrawListener(this);
                if (field.isFocused() && error.isShown()) {
                    View row = (View) error.getParent();
                    Rect bounds = new Rect(0, field.getTop(), row.getWidth(), error.getBottom());
                    row.requestRectangleOnScreen(bounds, true);
                }
                return true;
            }
        });
    }

    private void updateError(EditText field, TextView error, String message) {
        boolean visible = !TextUtils.isEmpty(message);
        error.setText(message);
        error.setVisibility(visible ? View.VISIBLE : View.GONE);
        field.setBackground(fieldBackground(visible));
    }

    private StateListDrawable fieldBackground(boolean error) {
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused},
                rounded(error ? ERROR_FILL : FIELD_FOCUSED, 12, error ? ERROR : BRAND, 2));
        background.addState(new int[0],
                rounded(error ? ERROR_FILL : FIELD_FILL, 12, ERROR, error ? 1 : 0));
        return background;
    }

    private GradientDrawable rounded(int fill, int radius, int stroke, int strokeWidth) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(getContext().getColor(fill));
        shape.setCornerRadius(dp(radius));
        if (strokeWidth > 0) shape.setStroke(dp(strokeWidth), getContext().getColor(stroke));
        return shape;
    }

    private Button button(Context context, String label, int color) {
        Button button = new Button(context, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setTextSize(16);
        bindTheme(() -> button.setTextColor(getContext().getColor(color)));
        button.setAllCaps(false);
        button.setLetterSpacing(0);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(54));
        button.setMinimumHeight(dp(54));
        button.setBackgroundTintList(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x225149EB),
                null, new ColorDrawable(Color.WHITE)));
        button.setPadding(dp(8), dp(12), dp(8), dp(12));
        return button;
    }

    private static LinearLayout vertical(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(Context context, String value, int size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        bindTheme(() -> view.setTextColor(getContext().getColor(color)));
        return view;
    }

    private View divider(Context context) {
        View view = new View(context);
        bindTheme(() -> view.setBackgroundColor(getContext().getColor(DIVIDER)));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private int dp(float value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }
}
