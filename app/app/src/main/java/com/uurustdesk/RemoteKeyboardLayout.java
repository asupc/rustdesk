package com.uurustdesk;

import static android.view.KeyEvent.*;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntToDoubleFunction;

final class RemoteKeyboardLayout {
    private static final int GAP = KEYCODE_UNKNOWN;
    private static final float WIDE = 1.5639516f;
    private static final int[] NUMBERS = {KEYCODE_1, KEYCODE_2, KEYCODE_3, KEYCODE_4, KEYCODE_5,
            KEYCODE_6, KEYCODE_7, KEYCODE_8, KEYCODE_9, KEYCODE_0};
    private static final int[] SYMBOLS = {KEYCODE_MINUS, KEYCODE_EQUALS, KEYCODE_LEFT_BRACKET,
            KEYCODE_RIGHT_BRACKET, KEYCODE_BACKSLASH, KEYCODE_SEMICOLON, KEYCODE_APOSTROPHE,
            KEYCODE_COMMA, KEYCODE_PERIOD, KEYCODE_SLASH};
    private static final int[] TOP = {KEYCODE_Q, KEYCODE_W, KEYCODE_E, KEYCODE_R, KEYCODE_T,
            KEYCODE_Y, KEYCODE_U, KEYCODE_I, KEYCODE_O, KEYCODE_P};
    private static final int[] MIDDLE = {KEYCODE_A, KEYCODE_S, KEYCODE_D, KEYCODE_F, KEYCODE_G,
            KEYCODE_H, KEYCODE_J, KEYCODE_K, KEYCODE_L, KEYCODE_DEL};
    private static final int[] BOTTOM = {KEYCODE_Z, KEYCODE_X, KEYCODE_C, KEYCODE_V, KEYCODE_B,
            KEYCODE_N, KEYCODE_M, KEYCODE_SPACE, KEYCODE_ENTER};

    private static final int[][] PORTRAIT_MAIN = {SYMBOLS, NUMBERS, TOP, MIDDLE, BOTTOM};
    private static final int[][] LANDSCAPE_MAIN = {NUMBERS, TOP, MIDDLE, BOTTOM};
    private static final int[][] PORTRAIT_FUNCTIONS = {
            {KEYCODE_ESCAPE, KEYCODE_TAB, KEYCODE_GRAVE, KEYCODE_SYSRQ, KEYCODE_SCROLL_LOCK, KEYCODE_BREAK},
            {KEYCODE_F1, KEYCODE_F2, KEYCODE_F3, KEYCODE_INSERT, KEYCODE_MOVE_HOME, KEYCODE_PAGE_UP},
            {KEYCODE_F4, KEYCODE_F5, KEYCODE_F6, KEYCODE_FORWARD_DEL, KEYCODE_MOVE_END, KEYCODE_PAGE_DOWN},
            {KEYCODE_F7, KEYCODE_F8, KEYCODE_F9, KEYCODE_CAPS_LOCK, KEYCODE_DPAD_UP, GAP},
            {KEYCODE_F10, KEYCODE_F11, KEYCODE_F12, KEYCODE_DPAD_LEFT, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT}
    };
    private static final int[][] LANDSCAPE_FUNCTIONS = {
            SYMBOLS,
            {KEYCODE_F1, KEYCODE_F2, KEYCODE_F3, KEYCODE_F4, KEYCODE_SYSRQ, KEYCODE_SCROLL_LOCK,
                    KEYCODE_BREAK, KEYCODE_ESCAPE, KEYCODE_TAB, KEYCODE_GRAVE},
            {KEYCODE_F5, KEYCODE_F6, KEYCODE_F7, KEYCODE_F8, KEYCODE_INSERT, KEYCODE_MOVE_HOME,
                    KEYCODE_PAGE_UP, KEYCODE_CAPS_LOCK, KEYCODE_DPAD_UP, GAP},
            {KEYCODE_F9, KEYCODE_F10, KEYCODE_F11, KEYCODE_F12, KEYCODE_FORWARD_DEL, KEYCODE_MOVE_END,
                    KEYCODE_PAGE_DOWN, KEYCODE_DPAD_LEFT, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT}
    };

    private RemoteKeyboardLayout() {}

    static int[][] computerKeys(boolean landscape, int page) {
        if (page == 0) return landscape ? LANDSCAPE_MAIN : PORTRAIT_MAIN;
        return landscape ? LANDSCAPE_FUNCTIONS : PORTRAIT_FUNCTIONS;
    }

    private static final int[][] LANDSCAPE_EDITOR = {
            {KEYCODE_ESCAPE, KEYCODE_F1, KEYCODE_F2, KEYCODE_F3, KEYCODE_F4, KEYCODE_F5,
                    KEYCODE_F6, KEYCODE_F7, KEYCODE_F8, KEYCODE_F9, KEYCODE_F10, KEYCODE_F11,
                    KEYCODE_F12, KEYCODE_NUMPAD_DIVIDE, KEYCODE_NUMPAD_MULTIPLY,
                    KEYCODE_NUMPAD_SUBTRACT, KEYCODE_NUMPAD_ADD},
            {KEYCODE_GRAVE, KEYCODE_1, KEYCODE_2, KEYCODE_3, KEYCODE_4, KEYCODE_5, KEYCODE_6,
                    KEYCODE_7, KEYCODE_8, KEYCODE_9, KEYCODE_0, KEYCODE_MINUS, KEYCODE_EQUALS,
                    KEYCODE_DEL, KEYCODE_NUMPAD_7, KEYCODE_NUMPAD_8, KEYCODE_NUMPAD_9},
            {KEYCODE_TAB, KEYCODE_Q, KEYCODE_W, KEYCODE_E, KEYCODE_R, KEYCODE_T, KEYCODE_Y,
                    KEYCODE_U, KEYCODE_I, KEYCODE_O, KEYCODE_P, KEYCODE_LEFT_BRACKET,
                    KEYCODE_RIGHT_BRACKET, KEYCODE_BACKSLASH, KEYCODE_NUMPAD_4, KEYCODE_NUMPAD_5, KEYCODE_NUMPAD_6},
            {KEYCODE_CAPS_LOCK, KEYCODE_A, KEYCODE_S, KEYCODE_D, KEYCODE_F, KEYCODE_G,
                    KEYCODE_H, KEYCODE_J, KEYCODE_K, KEYCODE_L, KEYCODE_SEMICOLON,
                    KEYCODE_APOSTROPHE, KEYCODE_ENTER, KEYCODE_NUMPAD_1, KEYCODE_NUMPAD_2, KEYCODE_NUMPAD_3},
            {KEYCODE_SHIFT_LEFT, KEYCODE_Z, KEYCODE_X, KEYCODE_C, KEYCODE_V, KEYCODE_B,
                    KEYCODE_N, KEYCODE_M, KEYCODE_COMMA, KEYCODE_PERIOD, KEYCODE_SLASH,
                    KEYCODE_SHIFT_RIGHT, KEYCODE_NUMPAD_0},
            {KEYCODE_CTRL_LEFT, KEYCODE_META_LEFT, KEYCODE_ALT_LEFT, KEYCODE_SPACE,
                    KEYCODE_DPAD_LEFT, KEYCODE_DPAD_UP, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT}
    };
    private static final int[][] PORTRAIT_EDITOR_MAIN = {
            NUMBERS, TOP, MIDDLE,
            {KEYCODE_Z, KEYCODE_X, KEYCODE_C, KEYCODE_V, KEYCODE_B, KEYCODE_N, KEYCODE_M,
                    KEYCODE_COMMA, KEYCODE_PERIOD, KEYCODE_SLASH},
            {KEYCODE_MINUS, KEYCODE_EQUALS, KEYCODE_LEFT_BRACKET, KEYCODE_RIGHT_BRACKET,
                    KEYCODE_BACKSLASH, KEYCODE_SEMICOLON, KEYCODE_APOSTROPHE, KEYCODE_ENTER},
            {KEYCODE_ESCAPE, KEYCODE_CTRL_LEFT, KEYCODE_META_LEFT, KEYCODE_ALT_LEFT, KEYCODE_SHIFT_LEFT, KEYCODE_SPACE}
    };
    private static final int[][] PORTRAIT_EDITOR_FUNCTIONS = {
            {KEYCODE_TAB, KEYCODE_NUMPAD_DIVIDE, KEYCODE_NUMPAD_MULTIPLY, KEYCODE_NUMPAD_7, KEYCODE_NUMPAD_8, KEYCODE_NUMPAD_9},
            {KEYCODE_CAPS_LOCK, KEYCODE_NUMPAD_SUBTRACT, KEYCODE_NUMPAD_ADD, KEYCODE_NUMPAD_4, KEYCODE_NUMPAD_5, KEYCODE_NUMPAD_6},
            {KEYCODE_F1, KEYCODE_F2, KEYCODE_F3, KEYCODE_NUMPAD_1, KEYCODE_NUMPAD_2, KEYCODE_NUMPAD_3},
            {KEYCODE_F4, KEYCODE_F5, KEYCODE_F6, KEYCODE_NUMPAD_0},
            {KEYCODE_F7, KEYCODE_F8, KEYCODE_F9, GAP, KEYCODE_DPAD_UP, GAP},
            {KEYCODE_F10, KEYCODE_F11, KEYCODE_F12, KEYCODE_DPAD_LEFT, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT}
    };

    static int[][] editorKeys(boolean landscape, int page) {
        if (landscape) return LANDSCAPE_EDITOR;
        return page == 0 ? PORTRAIT_EDITOR_MAIN : PORTRAIT_EDITOR_FUNCTIONS;
    }

    static float computerWidth(int code) {
        return code == KEYCODE_SPACE || code == KEYCODE_ENTER ? WIDE : 1;
    }

    static float editorWidth(int code, boolean landscape, boolean secondPage) {
        if (!landscape) {
            return switch (code) {
                case KEYCODE_ESCAPE, KEYCODE_CTRL_LEFT, KEYCODE_SHIFT_LEFT,
                        KEYCODE_ALT_LEFT, KEYCODE_META_LEFT -> 47;
                case KEYCODE_SPACE -> 97;
                case KEYCODE_ENTER -> 104;
                case KEYCODE_NUMPAD_0 -> 176;
                default -> secondPage ? 56 : 32;
            };
        }
        if (code >= KEYCODE_NUMPAD_1 && code <= KEYCODE_NUMPAD_9) return 56;
        return switch (code) {
            case KEYCODE_ESCAPE -> 152;
            case KEYCODE_TAB -> 52;
            case KEYCODE_DEL -> 92;
            case KEYCODE_ENTER -> 104;
            case KEYCODE_CAPS_LOCK -> 64;
            case KEYCODE_SPACE -> 372;
            case KEYCODE_NUMPAD_0 -> 176;
            case KEYCODE_SHIFT_RIGHT -> 116;
            case KEYCODE_CTRL_LEFT, KEYCODE_ALT_LEFT, KEYCODE_META_LEFT,
                    KEYCODE_DPAD_LEFT, KEYCODE_DPAD_UP, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT -> 56;
            default -> 36;
        };
    }

    static String editorLabel(int code) {
        if (code >= KEYCODE_NUMPAD_0 && code <= KEYCODE_NUMPAD_9) return "Num" + (code - KEYCODE_NUMPAD_0);
        return switch (code) {
            case KEYCODE_GRAVE -> "`";
            case KEYCODE_MINUS, KEYCODE_NUMPAD_SUBTRACT -> "-";
            case KEYCODE_EQUALS -> "=";
            case KEYCODE_LEFT_BRACKET -> "[";
            case KEYCODE_RIGHT_BRACKET -> "]";
            case KEYCODE_BACKSLASH -> "\\";
            case KEYCODE_SEMICOLON -> ";";
            case KEYCODE_APOSTROPHE -> "'";
            case KEYCODE_COMMA -> ",";
            case KEYCODE_PERIOD -> ".";
            case KEYCODE_SLASH, KEYCODE_NUMPAD_DIVIDE -> "/";
            case KEYCODE_NUMPAD_MULTIPLY -> "*";
            case KEYCODE_NUMPAD_ADD -> "+";
            case KEYCODE_CAPS_LOCK -> "Caps";
            case KEYCODE_SHIFT_RIGHT -> "Shift";
            default -> keyName(code, false, false);
        };
    }

    static String keyName(int code, boolean mac, boolean shortcut) {
        if (code >= KEYCODE_NUMPAD_0 && code <= KEYCODE_NUMPAD_9) return "Num" + (code - KEYCODE_NUMPAD_0);
        return switch (code) {
            case KEYCODE_CTRL_LEFT -> mac && !shortcut ? "Control" : "Ctrl";
            case KEYCODE_CTRL_RIGHT -> mac && !shortcut ? "Right Control" : "Right Ctrl";
            case KEYCODE_SHIFT_LEFT -> "Shift";
            case KEYCODE_SHIFT_RIGHT -> "Right Shift";
            case KEYCODE_ALT_LEFT -> mac && !shortcut ? "Option" : "Alt";
            case KEYCODE_ALT_RIGHT -> mac && !shortcut ? "Right Option" : "Right Alt";
            case KEYCODE_META_LEFT -> mac ? (shortcut ? "Cmd" : "Command") : "Win";
            case KEYCODE_META_RIGHT -> mac ? (shortcut ? "Right Cmd" : "Right Command") : "Right Win";
            case KEYCODE_DPAD_UP -> shortcut ? "Up" : "↑";
            case KEYCODE_DPAD_DOWN -> shortcut ? "Down" : "↓";
            case KEYCODE_DPAD_LEFT -> shortcut ? "Left" : "←";
            case KEYCODE_DPAD_RIGHT -> shortcut ? "Right" : "→";
            case KEYCODE_ESCAPE -> "Esc";
            case KEYCODE_TAB -> "Tab";
            case KEYCODE_ENTER -> "Enter";
            case KEYCODE_DEL -> shortcut ? "Back" : "⌫";
            case KEYCODE_FORWARD_DEL -> "Del";
            case KEYCODE_MOVE_HOME -> "Home";
            case KEYCODE_MOVE_END -> "End";
            case KEYCODE_PAGE_UP -> "PgUp";
            case KEYCODE_PAGE_DOWN -> "PgDn";
            case KEYCODE_SPACE -> "Space";
            case KEYCODE_INSERT -> "Ins";
            case KEYCODE_SYSRQ -> "PrtScr";
            case KEYCODE_CAPS_LOCK -> "Caps Lock";
            case KEYCODE_SCROLL_LOCK -> "ScrLK";
            case KEYCODE_NUM_LOCK -> "Num Lock";
            case KEYCODE_BREAK -> "Pause";
            case KEYCODE_MENU -> "Menu";
            case KEYCODE_GRAVE -> "~  `";
            case KEYCODE_MINUS -> "- _";
            case KEYCODE_EQUALS -> "= +";
            case KEYCODE_LEFT_BRACKET -> "{ [";
            case KEYCODE_RIGHT_BRACKET -> "} ]";
            case KEYCODE_BACKSLASH -> "| \\";
            case KEYCODE_SEMICOLON -> ": ;";
            case KEYCODE_APOSTROPHE -> "“ '";
            case KEYCODE_COMMA -> "< ,";
            case KEYCODE_PERIOD -> "> .";
            case KEYCODE_SLASH -> "? /";
            case KEYCODE_NUMPAD_ADD -> "Num +";
            case KEYCODE_NUMPAD_SUBTRACT -> "Num -";
            case KEYCODE_NUMPAD_DIVIDE -> "Num /";
            case KEYCODE_NUMPAD_MULTIPLY -> "Num *";
            case KEYCODE_NUMPAD_DOT -> "Num .";
            case KEYCODE_NUMPAD_ENTER -> "Num Enter";
            default -> keyCodeToString(code).replace("KEYCODE_", "");
        };
    }

    static LinearLayout rows(Context context, int[][] keys, int columnGap, int rowGap,
            IntToDoubleFunction keyWidth,
            Function<Integer, View> keyView) {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(LinearLayout.VERTICAL);
        result.setMotionEventSplittingEnabled(true);
        for (int rowIndex = 0; rowIndex < keys.length; rowIndex++) {
            LinearLayout row = new LinearLayout(context);
            row.setMotionEventSplittingEnabled(true);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, 0, 1);
            if (rowIndex > 0) rowParams.topMargin = rowGap;
            result.addView(row, rowParams);
            for (int i = 0; i < keys[rowIndex].length; i++) {
                int code = keys[rowIndex][i];
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1,
                        (float) keyWidth.applyAsDouble(code));
                if (i > 0) params.leftMargin = columnGap;
                row.addView(code == GAP ? new View(context) : keyView.apply(code), params);
            }
        }
        return result;
    }

    static final class Pager extends FrameLayout {
        private final int slop;
        private final int threshold;
        private IntConsumer onPageChanged;
        private int page;
        private int pointer = -1;
        private float startX;
        private float startY;
        private boolean swiping;

        Pager(Context context) {
            super(context);
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            threshold = Math.round(32 * getResources().getDisplayMetrics().density);
            setMotionEventSplittingEnabled(true);
            setClipChildren(true);
        }

        void setPageChangeListener(IntConsumer listener) {
            onPageChanged = listener;
        }

        void setPage(int index) {
            if (index < 0 || index >= getChildCount()) return;
            page = index;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                child.setTranslationX(0);
                child.setVisibility(i == page ? VISIBLE : INVISIBLE);
                child.setImportantForAccessibility(i == page ? IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            if (onPageChanged != null) onPageChanged.accept(index);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    pointer = event.getPointerId(0);
                    startX = event.getX();
                    startY = event.getY();
                    swiping = false;
                }
                case MotionEvent.ACTION_POINTER_DOWN -> pointer = -1;
                case MotionEvent.ACTION_MOVE -> {
                    int index = event.findPointerIndex(pointer);
                    if (index == -1 || event.getPointerCount() != 1 || getChildCount() < 2) return false;
                    float dx = event.getX(index) - startX;
                    if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(event.getY(index) - startY)
                            && (dx < 0 ? page + 1 < getChildCount() : page > 0)) {
                        swiping = true;
                        movePages(dx);
                        return true;
                    }
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointer = -1;
                default -> { }
            }
            return false;
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!swiping) {
                if (event.getActionMasked() == MotionEvent.ACTION_MOVE) onInterceptTouchEvent(event);
                return true;
            }
            int index = event.findPointerIndex(pointer);
            float dx = index < 0 ? 0 : event.getX(index) - startX;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE -> movePages(dx);
                case MotionEvent.ACTION_UP -> {
                    swiping = false;
                    int target = Math.abs(dx) >= threshold ? page + (dx < 0 ? 1 : -1) : page;
                    setPage(Math.max(0, Math.min(getChildCount() - 1, target)));
                }
                case MotionEvent.ACTION_CANCEL -> {
                    swiping = false;
                    setPage(page);
                }
                default -> { }
            }
            return true;
        }

        private void movePages(float dx) {
            int width = getWidth();
            if (page == 0) dx = Math.min(0, Math.max(-width, dx));
            else dx = Math.max(0, Math.min(width, dx));
            int other = page == 0 ? 1 : 0;
            View next = getChildAt(other);
            next.setVisibility(VISIBLE);
            next.setTranslationX((other - page) * width + dx);
            getChildAt(page).setTranslationX(dx);
        }
    }

    static final class PageMarks extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private final IntConsumer select;
        private int page;

        PageMarks(Context context, IntConsumer select) {
            super(context);
            this.select = select;
            density = getResources().getDisplayMetrics().density;
            setOnClickListener(view -> this.select.accept(1 - page));
            setPage(0);
        }

        void setPage(int page) {
            this.page = page;
            setContentDescription("键盘第 " + (page + 1) + " 页，共 2 页，点击翻页");
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float center = getWidth() / 2f;
            float top = getHeight() / 2f - 2 * density;
            for (int i = 0; i < 2; i++) {
                float left = center + (i == 0 ? -25 : 5) * density;
                paint.setColor(i == page ? RemoteKeyboardPanel.FOREGROUND : 0x70ffffff);
                canvas.drawRoundRect(left, top, left + 20 * density, top + 4 * density,
                        2 * density, 2 * density, paint);
            }
        }
    }
}
