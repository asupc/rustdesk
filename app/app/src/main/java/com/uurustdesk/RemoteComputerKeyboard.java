package com.uurustdesk;

import static android.view.KeyEvent.*;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;

final class RemoteComputerKeyboard extends LinearLayout {
    private final RemoteKeyboardPanel panel;
    private final RemoteKeyboard keyboard;
    private final ArrayList<KeyCap> keys = new ArrayList<>();
    private final ArrayList<KeyCap> modifiers = new ArrayList<>();
    private final ArrayList<KeyCap> latched = new ArrayList<>(4);
    private final LinearLayout modifierRow;
    private final RemoteKeyboardLayout.Pager pages;
    private final RemoteKeyboardLayout.PageMarks marks;
    private final ModeSwitch mode;
    private boolean combination;
    private boolean landscape;
    private boolean mac;

    RemoteComputerKeyboard(RemoteKeyboardPanel panel, RemoteKeyboard keyboard) {
        super(panel.getContext());
        this.panel = panel;
        this.keyboard = keyboard;
        setOrientation(VERTICAL);
        setMotionEventSplittingEnabled(true);
        setPadding(panel.dp(8), panel.dp(8), panel.dp(8), panel.dp(8));

        modifierRow = new LinearLayout(getContext());
        modifierRow.setMotionEventSplittingEnabled(true);
        addView(modifierRow, new LayoutParams(-1, 0));
        pages = new RemoteKeyboardLayout.Pager(getContext());
        addView(pages, new LayoutParams(-1, 0, 1));
        marks = new RemoteKeyboardLayout.PageMarks(getContext(), pages::setPage);
        pages.setPageChangeListener(marks::setPage);
        LayoutParams markParams = new LayoutParams(panel.dp(50), panel.dp(28));
        markParams.gravity = Gravity.END;
        addView(marks, markParams);
        mode = new ModeSwitch();
        mode.setOnClickListener(v -> {
            keyboard.releasePanelKeys();
            combination = !combination;
            mode.update();
            if (combination) {
                panel.showKeyHint("组合键模式：选择Ctrl/Shift/Alt/Win来使用组合键");
            }
            updateKeys();
        });
    }

    void setLayout(boolean landscape, boolean mac) {
        this.landscape = landscape;
        this.mac = mac;
        rebuild();
    }

    void clearPressedState() {
        latched.clear();
        for (KeyCap key : keys) key.clearTouch();
        updateKeys();
    }

    int selectedModifiers() {
        int mask = 0;
        for (KeyCap key : latched) mask |= RemoteKeyboard.modifierFor(key.code);
        return mask;
    }

    void consumeCombination() {
        while (!latched.isEmpty()) keyboard.panelUp(latched.remove(latched.size() - 1));
        updateKeys();
    }

    void updateKeys() {
        for (KeyCap key : modifiers) {
            boolean selected = latched.contains(key);
            if (key.isSelected() != selected || key.outlined != combination) {
                key.outlined = combination;
                key.setSelected(selected);
                key.setBackground(panel.keyBackground(combination));
            }
            key.setTextColor(selected ? 0xff000000 : RemoteKeyboardPanel.MUTED_TEXT);
            key.invalidate();
        }
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int rows = landscape ? 4 : 5;
        int gap = panel.dp(landscape ? 6 : 4);
        int height = MeasureSpec.getSize(heightSpec) - getPaddingTop() - getPaddingBottom()
                - marks.getLayoutParams().height - rows * gap;
        modifierRow.getLayoutParams().height = Math.max(0, height / (rows + 1));
        super.onMeasure(widthSpec, heightSpec);
    }

    private void rebuild() {
        modifierRow.removeAllViews();
        pages.removeAllViews();
        keys.clear();
        modifiers.clear();
        int spacing = panel.dp(landscape ? 6 : 4);
        LayoutParams pageParams = (LayoutParams) pages.getLayoutParams();
        pageParams.topMargin = spacing;
        modifierRow.addView(mode, new LayoutParams(-2, -1));
        int[] codes = {KEYCODE_CTRL_LEFT, KEYCODE_SHIFT_LEFT, KEYCODE_ALT_LEFT, KEYCODE_META_LEFT};
        for (int code : codes) {
            KeyCap key = new KeyCap(code, true);
            modifiers.add(key);
            LayoutParams params = new LayoutParams(0, -1, 1);
            params.leftMargin = spacing;
            modifierRow.addView(key, params);
        }

        for (int page = 0; page < 2; page++) {
            LinearLayout rowsView = RemoteKeyboardLayout.rows(getContext(),
                    RemoteKeyboardLayout.computerKeys(landscape, page), spacing, spacing,
                    RemoteKeyboardLayout::computerWidth, code -> new KeyCap(code, false));
            pages.addView(rowsView, new FrameLayout.LayoutParams(-1, -1));
        }
        pages.setPage(0);
        updateKeys();
    }

    private void toggleModifier(KeyCap key) {
        if (latched.remove(key)) keyboard.panelUp(key);
        else {
            latched.add(key);
            keyboard.panelDown(key, key.code, null, null, false);
        }
        updateKeys();
    }

    private final class KeyCap extends TextView {
        private final int code;
        private final boolean modifier;
        private final Path icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Runnable deferredDown = this::sendDown;
        private int pointer = -1;
        private boolean down;
        private boolean outlined;

        KeyCap(int code, boolean modifier) {
            super(RemoteComputerKeyboard.this.panel.getContext());
            this.code = code;
            this.modifier = modifier;
            icon = keyIcon(code, mac);
            panel.styleText(this, 16);
            setPadding(panel.dp(2), 0, panel.dp(2), 0);
            setAutoSizeTextTypeUniformWithConfiguration(8, 16, 1, TypedValue.COMPLEX_UNIT_SP);
            String label = RemoteKeyboardLayout.keyName(code, mac, false);
            if (icon == null) setText(code == KEYCODE_META_LEFT && mac ? "⌘" : label);
            setContentDescription(label);
            setClickable(true);
            setBackground(panel.keyBackground(false));
            keys.add(this);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (icon == null) {
                super.onDraw(canvas);
                return;
            }
            float size = Math.min(panel.dp(24), Math.min(getWidth(), getHeight()));
            canvas.save();
            canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
            canvas.scale(size / 24f, size / 24f);
            paint.setColor(RemoteKeyboardPanel.FOREGROUND);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(code == KEYCODE_META_LEFT && !mac ? Paint.Style.FILL : Paint.Style.STROKE);
            canvas.drawPath(icon, paint);
            canvas.restore();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    pointer = event.getPointerId(0);
                    setPressed(true);
                    if (modifier) {
                        if (!combination) sendDown();
                    } else {
                        // 给横滑翻页留下识别时间，轻触松手时再补发短按。
                        postDelayed(deferredDown, ViewConfiguration.getTapTimeout());
                    }
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    int index = event.getActionIndex();
                    if (event.getPointerId(index) == pointer) finishTouch(pointInside(event, index));
                }
                case MotionEvent.ACTION_CANCEL -> finishTouch(false);
                default -> { }
            }
            return true;
        }

        private boolean pointInside(MotionEvent event, int index) {
            float x = event.getX(index);
            float y = event.getY(index);
            int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            return x >= -slop && x <= getWidth() + slop && y >= -slop && y <= getHeight() + slop;
        }

        private void sendDown() {
            if (down) return;
            down = true;
            keyboard.panelDown(this, code, null, null, false);
            if (!modifier && combination && !latched.isEmpty()) {
                ArrayList<String> names = new ArrayList<>();
                for (KeyCap key : latched) names.add(RemoteKeyboardLayout.keyName(key.code, mac, false));
                names.add(RemoteKeyboardLayout.keyName(code, mac, true));
                panel.showKeyHint(String.join("+", names));
            }
        }

        private void finishTouch(boolean clicked) {
            if (pointer == -1) return;
            removeCallbacks(deferredDown);
            if (modifier && combination) {
                if (clicked) toggleModifier(this);
            } else {
                if (clicked && !down) sendDown();
                if (down) {
                    keyboard.panelUp(this);
                    if (!modifier) consumeCombination();
                    else updateKeys();
                }
            }
            clearTouch();
            if (clicked) super.performClick();
        }

        private void clearTouch() {
            pointer = -1;
            down = false;
            removeCallbacks(deferredDown);
            setPressed(false);
        }

        @Override public boolean performClick() {
            if (modifier && combination) toggleModifier(this);
            else {
                sendDown();
                keyboard.panelUp(this);
                if (!modifier) consumeCombination();
                clearTouch();
            }
            super.performClick();
            return true;
        }
    }

    private static Path keyIcon(int code, boolean mac) {
        Path path = new Path();
        switch (code) {
            case KEYCODE_DEL -> {
                path.moveTo(9, 5);
                path.lineTo(21, 5);
                path.lineTo(21, 19);
                path.lineTo(9, 19);
                path.lineTo(3, 12);
                path.close();
                path.moveTo(12, 9.5f);
                path.lineTo(17, 14.5f);
                path.moveTo(17, 9.5f);
                path.lineTo(12, 14.5f);
            }
            case KEYCODE_META_LEFT -> {
                if (mac) return null;
                path.addRect(4, 4, 11, 11, Path.Direction.CW);
                path.addRect(13, 4, 20, 11, Path.Direction.CW);
                path.addRect(4, 13, 11, 20, Path.Direction.CW);
                path.addRect(13, 13, 20, 20, Path.Direction.CW);
            }
            default -> { return null; }
        }
        return path;
    }

    private final class ModeSwitch extends TextView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ModeSwitch() {
            super(RemoteComputerKeyboard.this.panel.getContext());
            panel.styleText(this, 16);
            setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            setText("组合键模式");
            setAutoSizeTextTypeUniformWithConfiguration(8, 16, 1, TypedValue.COMPLEX_UNIT_SP);
            setPadding(panel.dp(34), 0, panel.dp(6), 0);
            update();
        }

        void update() {
            setSelected(combination);
            setTextColor(combination ? RemoteKeyboardPanel.SELECTED : RemoteKeyboardPanel.MUTED_TEXT);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float top = (getHeight() - panel.dp(18)) / 2f;
            paint.setColor(combination ? RemoteKeyboardPanel.SELECTED : RemoteKeyboardPanel.MUTED_TEXT);
            paint.setStrokeWidth(panel.dp(1));
            paint.setStyle(combination ? Paint.Style.FILL : Paint.Style.STROKE);
            canvas.drawRoundRect(panel.dp(6), top, panel.dp(24), top + panel.dp(18), panel.dp(3), panel.dp(3), paint);
            if (combination) {
                paint.setColor(0xffffffff);
                paint.setStrokeWidth(panel.dp(1.5f));
                canvas.drawLine(panel.dp(10), top + panel.dp(9), panel.dp(14), top + panel.dp(13), paint);
                canvas.drawLine(panel.dp(14), top + panel.dp(13), panel.dp(20), top + panel.dp(5), paint);
            }
        }
    }
}
