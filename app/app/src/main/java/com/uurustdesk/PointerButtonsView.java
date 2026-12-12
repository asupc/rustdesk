package com.uurustdesk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** 鼠标指针模式下独立显示的左、中、右键和纵向滚轮。 */
final class PointerButtonsView extends FrameLayout {
    interface Input {
        void button(int button, boolean down);
        void wheel(int vertical);
    }

    private final Input input;
    private final float density;
    private final int slop;
    private final Key left;
    private final Key right;
    private final Key middle;
    private final Key wheel;
    private int rightInset;
    private int bottomInset;

    PointerButtonsView(Context context, Input input) {
        super(context);
        this.input = input;
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setMotionEventSplittingEnabled(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        left = new Key(1, "鼠标左键", R.drawable.uu_mouse_left);
        right = new Key(2, "鼠标右键", R.drawable.uu_mouse_right);
        middle = new Key(3, "鼠标中键", R.drawable.uu_mouse_middle);
        wheel = new Key(0, "滑动滚轮", 0);
        addView(left);
        addView(right);
        addView(middle);
        addView(wheel);
        setVisibility(INVISIBLE);
    }

    void setAvailable(boolean visible) {
        if (visible == (getVisibility() == VISIBLE)) return;
        resetInput();
        setVisibility(visible ? VISIBLE : INVISIBLE);
    }

    void setBottomInset(int pixels) {
        if (bottomInset == pixels) return;
        bottomInset = pixels;
        requestLayout();
    }

    void setRightInset(int pixels) {
        if (rightInset == pixels) return;
        rightInset = pixels;
        requestLayout();
    }

    void resetInput() {
        left.release();
        right.release();
        middle.release();
        wheel.release();
    }

    void releaseLeftButton() {
        left.release();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        return !RemoteView.isMouse(event) && super.dispatchTouchEvent(event);
    }

    @Override public boolean dispatchHoverEvent(MotionEvent event) {
        return !RemoteView.isMouse(event) && super.dispatchHoverEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return !RemoteView.isMouse(event) && super.dispatchGenericMotionEvent(event);
    }

    @Override public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
        return RemoteView.isMouse(event) ? null : super.onResolvePointerIcon(event, pointerIndex);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        int availableHeight = Math.max(0, height - bottomInset);
        int shortestSide = Math.min(Math.max(0, width - rightInset), availableHeight);
        int keySize = exact(Math.min(dp(48), shortestSide / 3));
        left.measure(keySize, keySize);
        right.measure(keySize, keySize);
        middle.measure(keySize, keySize);
        wheel.measure(exact(Math.min(dp(24), shortestSide / 4)),
                exact(Math.min(dp(100), availableHeight / 2)));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = Math.max(0, getWidth() - rightInset);
        int height = Math.max(0, getHeight() - bottomInset);
        int keyTop = Math.max(0, height - left.getMeasuredHeight() - dp(80));
        place(left, Math.max(0, width / 2 - dp(10) - left.getMeasuredWidth()), keyTop);
        place(right, Math.min(width - right.getMeasuredWidth(), width / 2 + dp(10)), keyTop);
        int wheelLeft = Math.max(0, width - wheel.getMeasuredWidth() - dp(20));
        int wheelTop = Math.max(0, height - wheel.getMeasuredHeight() - dp(200));
        place(wheel, wheelLeft, wheelTop);
        place(middle, Math.max(0, wheelLeft - dp(10) - middle.getMeasuredWidth()),
                Math.max(0, wheelTop + (wheel.getMeasuredHeight() - middle.getMeasuredHeight()) / 2));
    }

    private final class Key extends View {
        private final int button;
        private final Bitmap icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF iconBounds = new RectF();
        private int pointer = -1;
        private float downX;
        private float downY;
        private float lastY;
        private float wheelCarry;
        private boolean dragged;

        Key(int button, String label, int resource) {
            super(PointerButtonsView.this.getContext());
            this.button = button;
            icon = resource == 0 ? null : BitmapFactory.decodeResource(getResources(), resource);
            setContentDescription(label);
            setClickable(button != 0);
            setFocusable(button != 0);
        }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() / 2f;
            float y = getHeight() / 2f;
            paint.setColor(isPressed() ? 0xD954575D : 0xB93A3A3C);
            if (button == 0) {
                canvas.drawRoundRect(0, 0, getWidth(), getHeight(), x, x, paint);
                paint.setColor(0x99FFFFFF);
                for (int i = -1; i <= 1; i++) {
                    float lineY = y + i * dp(6);
                    canvas.drawRoundRect(x * 0.5f, lineY, x * 1.5f, lineY + dp(1), dp(1), dp(1), paint);
                }
            } else {
                canvas.drawCircle(x, y, Math.min(x, y), paint);
                if (icon == null) return;
                float half = Math.min(dp(12), Math.min(x, y));
                iconBounds.set(x - half, y - half, x + half, y + half);
                paint.setAlpha(255);
                canvas.drawBitmap(icon, null, iconBounds, paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int index = event.getActionIndex();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    release();
                    pointer = event.getPointerId(index);
                    downX = event.getRawX();
                    downY = lastY = event.getRawY();
                    setPressed(true);
                    invalidate();
                    if (button != 0) input.button(button, true);
                }
                case MotionEvent.ACTION_MOVE -> {
                    int active = event.findPointerIndex(pointer);
                    if (button == 0 && active >= 0) scroll(event, active);
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(index) == pointer) {
                        if (button == 0) scroll(event, index);
                        release();
                    }
                }
                case MotionEvent.ACTION_CANCEL -> release();
                default -> { }
            }
            return true;
        }

        private void scroll(MotionEvent event, int index) {
            float x = event.getRawX() + event.getX(index) - event.getX();
            float y = event.getRawY() + event.getY(index) - event.getY();
            if (!dragged && Math.max(Math.abs(x - downX), Math.abs(y - downY)) <= slop) return;
            dragged = true;
            wheelCarry += (y - lastY) / (12f * density);
            lastY = y;
            int steps = (int) wheelCarry;
            if (steps != 0) {
                wheelCarry -= steps;
                input.wheel(steps);
            }
        }

        void release() {
            if (pointer == -1) return;
            pointer = -1;
            setPressed(false);
            invalidate();
            if (button != 0) input.button(button, false);
            dragged = false;
            wheelCarry = 0;
        }

        @Override public boolean performClick() {
            if (button == 0 || !isShown() || pointer != -1) return false;
            super.performClick();
            input.button(button, true);
            input.button(button, false);
            return true;
        }
    }

    private int dp(int value) {
        return Math.round(value * density);
    }

    private static int exact(int size) {
        return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
    }

    private static void place(View view, int left, int top) {
        view.layout(left, top, left + view.getMeasuredWidth(), top + view.getMeasuredHeight());
    }
}
