package com.uurustdesk;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.input.InputManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

final class RemoteKeyboardPanel extends LinearLayout {
    static final int SURFACE = 0xff111114;
    static final int HEADER = 0xff28282f;
    static final int FOREGROUND = 0xe0ffffff;
    static final int SECONDARY_TEXT = 0xff9a9aa6;
    static final int MUTED_TEXT = 0xa8ffffff;
    static final int SELECTED = 0xff3a7bfc;
    static final int ACTION_TEXT = 0xff639cff;
    static final int CONTROL = HEADER;
    private static final int PRESSED = 0xff40404a;
    private static final int TOOLBAR_HEIGHT = 40;

    private enum Page { IME, SHORTCUTS, COMPUTER }

    private final RemoteKeyboard keyboard;
    private final RemoteKeyboardManager manager;
    private final RemoteKeyboardShortcuts shortcuts;
    private final RemoteComputerKeyboard computer;
    private final TextView imeHint;
    private final KeyboardToolbar toolbar;
    private final LinearLayout navigation;
    private final LinearLayout editActions;
    private final TextView[] tabs = new TextView[Page.values().length];
    private final TextView keyHint;
    private final Runnable hideKeyHint = this::clearKeyHint;
    private final InputManager inputManager;
    private final ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::updateImePage;
    private final InputManager.InputDeviceListener devices = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { updateImePage(); }
        @Override public void onInputDeviceChanged(int id) { updateImePage(); }
        @Override public void onInputDeviceRemoved(int id) {
            keyboard.releaseKeys();
            updateImePage();
        }
    };
    private Page selectedPage = Page.IME;
    private int customHeight;
    private boolean imeWasVisible;
    private boolean landscape;
    private boolean mac;

    RemoteKeyboardPanel(Context context, RemoteKeyboard keyboard) {
        super(context);
        this.keyboard = keyboard;
        inputManager = context.getSystemService(InputManager.class);
        manager = new RemoteKeyboardManager(context, keyboard, inputManager);
        landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        setOrientation(VERTICAL);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setMotionEventSplittingEnabled(true);
        setVisibility(GONE);

        keyHint = label("", 14);
        keyHint.setMaxLines(2);
        keyHint.setPadding(dp(12), dp(6), dp(12), dp(6));
        keyHint.setBackground(rounded(HEADER, 6));
        keyHint.setOnClickListener(v -> clearKeyHint());
        keyHint.setVisibility(GONE);
        LayoutParams hintParams = new LayoutParams(-2, -2);
        hintParams.gravity = Gravity.CENTER_HORIZONTAL;
        hintParams.setMargins(dp(30), 0, dp(30), dp(4));
        addView(keyHint, hintParams);

        toolbar = new KeyboardToolbar();
        toolbar.setBackgroundColor(HEADER);
        toolbar.setClickable(true);
        addView(toolbar, new LayoutParams(-1, dp(TOOLBAR_HEIGHT)));
        navigation = new LinearLayout(context);
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(navigation, new FrameLayout.LayoutParams(-1, -1));
        navigation.addView(new View(context), new LayoutParams(0, -1, .144f));
        LinearLayout tabStrip = new LinearLayout(context);
        navigation.addView(tabStrip, new LayoutParams(0, -1, .712f));
        String[] titles = {"输入法", "快捷键", "电脑键盘"};
        for (Page item : Page.values()) {
            TextView tab = new Tab(context);
            tab.setText(titles[item.ordinal()]);
            tab.setOnClickListener(v -> selectPage(item));
            tabs[item.ordinal()] = tab;
            tabStrip.addView(tab, new LayoutParams(0, -1, 1));
        }
        FrameLayout end = new FrameLayout(context);
        navigation.addView(end, new LayoutParams(0, -1, .144f));
        TextView close = new CloseIcon(context);
        close.setContentDescription("收起键盘");
        close.setOnClickListener(v -> hidePanel());
        end.addView(close, new FrameLayout.LayoutParams(dp(40), -1, Gravity.CENTER));

        editActions = new LinearLayout(context);
        editActions.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams actionsParams = new FrameLayout.LayoutParams(-2, -1, Gravity.END);
        actionsParams.rightMargin = dp(8);
        toolbar.addView(editActions, actionsParams);
        editActions.setVisibility(GONE);
        TextView restore = label("↶  还原", 14);
        restore.setTextColor(ACTION_TEXT);
        restore.setOnClickListener(this::restoreShortcuts);
        editActions.addView(restore, new LayoutParams(dp(80), -1));
        TextView done = label("✓  完成", 14);
        done.setTextColor(0xffffffff);
        done.setBackground(rounded(SELECTED, 10));
        done.setOnClickListener(this::finishShortcutEditing);
        LayoutParams doneParams = new LayoutParams(dp(80), dp(32));
        doneParams.leftMargin = dp(2);
        editActions.addView(done, doneParams);

        FrameLayout body = new FrameLayout(context);
        body.setBackgroundColor(SURFACE);
        body.setClickable(true);
        body.setMotionEventSplittingEnabled(true);
        addView(body, new LayoutParams(-1, -2));
        imeHint = new ImeHint(context);
        imeHint.setTextColor(SECONDARY_TEXT);
        imeHint.setOnClickListener(v -> keyboard.show());
        body.addView(imeHint, new FrameLayout.LayoutParams(-1, dp(86)));
        shortcuts = new RemoteKeyboardShortcuts(this, keyboard);
        body.addView(shortcuts, new FrameLayout.LayoutParams(-1, dp(200)));
        computer = new RemoteComputerKeyboard(this, keyboard);
        body.addView(computer, new FrameLayout.LayoutParams(-1, dp(200)));
        computer.setLayout(landscape, mac);
        updatePageViews();
        keyboard.connectPanel(this);
    }

    void showPanel() {
        if (getVisibility() == VISIBLE) return;
        setVisibility(VISIBLE);
        selectPage(Page.IME);
    }

    void showKeyboardManager() {
        if (!isAttachedToWindow()) return;
        hidePanel();
        manager.show();
    }

    void hidePanel() {
        imeWasVisible = false;
        setVisibility(GONE);
        manager.dismiss();
        keyboard.hide();
        shortcuts.cancelEditing();
        clearKeyHint();
    }

    boolean isPanelVisible() {
        return isShown() || keyboard.isImeVisible();
    }

    boolean coversDesktop(boolean imeVisible) {
        return isShown() && (selectedPage != Page.IME || imeVisible);
    }

    void setMacLayout(boolean mac) {
        if (this.mac == mac) return;
        keyboard.releasePanelKeys();
        this.mac = mac;
        manager.setMac(mac);
        shortcuts.setMac(mac);
        computer.setLayout(landscape, mac);
    }

    void releaseKeys() {
        keyboard.releaseKeys();
    }

    private void selectPage(Page target) {
        if (selectedPage != target) {
            imeWasVisible = false;
            keyboard.hide();
            clearKeyHint();
        }
        if (selectedPage == Page.SHORTCUTS && target != Page.SHORTCUTS) shortcuts.cancelEditing();
        selectedPage = target;
        updatePageViews();
        if (target == Page.IME) keyboard.show();
    }

    private void updatePageViews() {
        for (Page item : Page.values()) {
            TextView tab = tabs[item.ordinal()];
            boolean selected = item == selectedPage;
            tab.setSelected(selected);
            tab.setTextColor(selected ? SELECTED : FOREGROUND);
            tab.invalidate();
        }
        shortcuts.setVisibility(selectedPage == Page.SHORTCUTS ? VISIBLE : GONE);
        computer.setVisibility(selectedPage == Page.COMPUTER ? VISIBLE : GONE);
        setShortcutEditing(shortcuts.isEditing());
        applyBodyHeight();
        updateImePage();
    }

    private void restoreShortcuts(View view) {
        shortcuts.confirmReset();
    }

    private void finishShortcutEditing(View view) {
        shortcuts.finishEditing();
    }

    void setShortcutEditing(boolean editing) {
        boolean showActions = selectedPage == Page.SHORTCUTS && editing;
        editActions.setVisibility(showActions ? VISIBLE : GONE);
        navigation.setVisibility(showActions ? INVISIBLE : VISIBLE);
    }

    void showKeyHint(String message) {
        if (!isShown()) return;
        keyHint.setText(message);
        keyHint.setVisibility(VISIBLE);
        removeCallbacks(hideKeyHint);
        postDelayed(hideKeyHint, 1700);
    }

    private void clearKeyHint() {
        removeCallbacks(hideKeyHint);
        keyHint.setVisibility(GONE);
    }

    private void applyBodyHeight() {
        if (selectedPage == Page.IME) return;
        int windowHeight = getRootView().getHeight();
        if (windowHeight <= 0 || keyboard.isImeOnScreen()) {
            windowHeight = getResources().getDisplayMetrics().heightPixels;
        }
        boolean tablet = getResources().getConfiguration().smallestScreenWidthDp >= 600;
        int min;
        int max;
        if (landscape) {
            max = (tablet ? windowHeight * 3 / 5 : windowHeight * 4 / 5) - dp(TOOLBAR_HEIGHT);
            min = tablet ? windowHeight / 3 - dp(TOOLBAR_HEIGHT)
                    : Math.max(windowHeight * 2 / 5 - dp(TOOLBAR_HEIGHT), Math.min(dp(200), max));
        } else if (tablet) {
            min = dp(300 - TOOLBAR_HEIGHT);
            max = dp(500 - TOOLBAR_HEIGHT);
        } else {
            min = windowHeight * 300 / 812;
            max = windowHeight * 500 / 812;
        }
        max = Math.max(dp(100), max);
        int height = Math.max(dp(100), Math.min(max, Math.max(min, customHeight)));
        View target = selectedPage == Page.SHORTCUTS ? shortcuts : computer;
        if (target.getLayoutParams().height != height) {
            target.getLayoutParams().height = height;
            target.requestLayout();
        }
    }

    void updateImePage() {
        if (selectedPage != Page.IME || !isShown()) {
            imeHint.setVisibility(GONE);
            return;
        }
        if (keyboard.isImeOnScreen()) {
            imeWasVisible = true;
            imeHint.setVisibility(GONE);
            return;
        }
        if (landscape && imeWasVisible) {
            hidePanel();
            return;
        }
        boolean hasExternalKeyboard = false;
        if (inputManager != null) {
            for (int id : inputManager.getInputDeviceIds()) {
                if (RemoteKeyboardManager.isPhysicalKeyboard(inputManager.getInputDevice(id))) {
                    hasExternalKeyboard = true;
                    break;
                }
            }
        }
        String label = hasExternalKeyboard ? "正在使用外设" : "点击打开系统输入法";
        if (!label.contentEquals(imeHint.getText())) imeHint.setText(label);
        imeHint.setVisibility(VISIBLE);
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        post(this::updateImePage);
        return super.onApplyWindowInsets(insets);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalLayoutListener(layoutListener);
        if (inputManager != null) inputManager.registerInputDeviceListener(devices, null);
    }

    @Override protected void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        keyboard.releaseKeys();
        landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE;
        customHeight = 0;
        shortcuts.onOrientationChanged();
        computer.setLayout(landscape, mac);
        post(this::applyBodyHeight);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnGlobalLayoutListener(layoutListener);
        if (inputManager != null) inputManager.unregisterInputDeviceListener(devices);
        manager.dismiss();
        shortcuts.cancelEditing();
        keyboard.releasePanelKeys();
        clearKeyHint();
        super.onDetachedFromWindow();
    }

    int activeModifiers() { return computer.selectedModifiers(); }
    int selectedModifiers() { return computer.selectedModifiers(); }
    void consumeOneShotModifiers() { computer.consumeCombination(); }
    void updateKeyLabels() { computer.updateKeys(); }

    void clearPressedState() {
        computer.clearPressedState();
        shortcuts.clearPressedState();
    }

    int dp(float size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }

    GradientDrawable rounded(int color, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color);
        result.setCornerRadius(dp(radius));
        return result;
    }

    StateListDrawable keyBackground(boolean outlined) {
        StateListDrawable result = new StateListDrawable();
        GradientDrawable idle = rounded(CONTROL, 4);
        GradientDrawable pressed = rounded(PRESSED, 4);
        if (outlined) {
            idle.setStroke(dp(1), SELECTED);
            pressed.setStroke(dp(1), SELECTED);
        }
        result.addState(new int[]{android.R.attr.state_selected}, rounded(SELECTED, 4));
        result.addState(new int[]{android.R.attr.state_pressed}, pressed);
        result.addState(new int[]{}, idle);
        return result;
    }

    TextView label(String text, float size) {
        TextView label = new TextView(getContext());
        styleText(label, size);
        label.setText(text);
        return label;
    }

    void styleText(TextView view, float size) {
        view.setTextColor(FOREGROUND);
        view.setGravity(Gravity.CENTER);
        view.setTextSize(size);
        view.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        view.setMaxLines(1);
        view.setFocusable(false);
    }

    private final class KeyboardToolbar extends FrameLayout {
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private float startY;
        private int startHeight;
        private boolean dragging;

        KeyboardToolbar() {
            super(RemoteKeyboardPanel.this.getContext());
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (selectedPage == Page.IME) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    startY = event.getRawY();
                    startHeight = selectedPage == Page.COMPUTER ? computer.getHeight() : shortcuts.getHeight();
                    dragging = false;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(startY - event.getRawY()) > slop) {
                        dragging = true;
                        resize(event);
                        return true;
                    }
                }
                default -> { }
            }
            return false;
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (selectedPage == Page.IME) return super.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                if (dragging || Math.abs(startY - event.getRawY()) > slop) {
                    dragging = true;
                    resize(event);
                }
            }
            return true;
        }

        private void resize(MotionEvent event) {
            customHeight = startHeight + Math.round(startY - event.getRawY());
            applyBodyHeight();
        }
    }

    private final class Tab extends TextView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Tab(Context context) {
            super(context);
            styleText(this, 16);
            paint.setColor(SELECTED);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!isSelected()) return;
            float center = getWidth() / 2f;
            float halfWidth = Math.min(center, Math.max(dp(12), getPaint().measureText(getText().toString()) / 2f));
            canvas.drawRect(center - halfWidth, getHeight() - dp(2), center + halfWidth, getHeight(), paint);
        }
    }

    private final class CloseIcon extends TextView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CloseIcon(Context context) {
            super(context);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() / 2f;
            float y = getHeight() / 2f;
            paint.setColor(FOREGROUND);
            canvas.drawCircle(x, y, dp(10), paint);
            paint.setColor(0xff36363d);
            canvas.drawLine(x - dp(4), y - dp(4), x + dp(4), y + dp(4), paint);
            canvas.drawLine(x - dp(4), y + dp(4), x + dp(4), y - dp(4), paint);
        }
    }

    private final class ImeHint extends TextView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ImeHint(Context context) {
            super(context);
            styleText(this, 14);
            setPadding(0, dp(30), 0, 0);
            paint.setColor(SECONDARY_TEXT);
            paint.setStrokeWidth(dp(1.5f));
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float x = getWidth() / 2f;
            float y = dp(26);
            paint.setStyle(Paint.Style.STROKE);
            canvas.drawRoundRect(x - dp(14), y - dp(8), x + dp(14), y + dp(8), dp(3), dp(3), paint);
            for (int col = -2; col <= 2; col++) {
                canvas.drawPoint(x + dp(col * 4), y - dp(3), paint);
                canvas.drawPoint(x + dp(col * 4), y + dp(1), paint);
            }
            canvas.drawLine(x - dp(5), y + dp(5), x + dp(5), y + dp(5), paint);
        }
    }
}
