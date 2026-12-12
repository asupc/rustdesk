package com.uurustdesk;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** 屏幕触控模式里的虚拟鼠标，拖动时以面板左上角为光标热点。 */
final class VirtualMouseView extends FrameLayout {
    interface Input {
        boolean pointerBounds(RectF out);
        void move(float targetX, float targetY, float panX, float panY);
        void button(int button, boolean down);
        void wheel(int horizontal, int vertical);
        void cursorVisibilityChanged(boolean visible);
    }

    private static final int THUMB_SIZE = 36;
    private static final int MOUSE_WIDTH = 156;
    private static final int MOUSE_HEIGHT = 121;
    private static final int ROLLER_SIZE = 110;
    private static final int ROLLER_SIDE_PADDING = 24;
    private static final int ROLLER_TOP_OFFSET = 26;
    private static final int ROLLER_TRAVEL = 40;
    private static final int WHEEL_DELTA = 120;
    private static final int WHEEL_REPEAT_MS = 50;
    private static final int EDGE_REPEAT_MS = 50;
    private static final float EDGE_STEP_PX = 10f;

    private final Input input;
    private final float density;
    private final float slopSquared;
    private final VirtualMouseArt art = new VirtualMouseArt();
    private final PointF position = new PointF();
    private final RectF pointerBounds = new RectF();
    private final Target thumb;
    private final FrameLayout panel;
    private final Target left;
    private final Target right;
    private final Target middle;
    private final Target body;
    private final Target roller;
    private Target dragTarget;
    private final Runnable repeatDrag = this::repeatDragAtEdge;
    private final Runnable repeatWheel = this::sendWheel;
    private boolean expanded;
    private boolean positioned;
    private boolean wheelActive;
    private boolean keyboardShowing;
    private int bottomInset;
    private int rightInset;
    private float scale;
    private float edgeX;
    private float edgeY;
    private long edgeTimeX;
    private long edgeTimeY;
    private float rollerLeft;
    private float rollerTop;
    private float wheelX;
    private float wheelY;
    private int wheelCarryX;
    private int wheelCarryY;

    VirtualMouseView(Context context, Input input) {
        super(context);
        this.input = input;
        density = getResources().getDisplayMetrics().density;
        int slop = ViewConfiguration.get(context).getScaledTouchSlop();
        slopSquared = (float) slop * slop;
        setWillNotDraw(false);
        setMotionEventSplittingEnabled(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        thumb = new Target(Part.THUMB);
        panel = new FrameLayout(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                setMeasuredDimension(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec));
                // 命中区域由面板自身测量，布局阶段补测时也不能退回填满父容器的默认尺寸。
                for (int i = 0; i < getChildCount(); i++) {
                    Target target = (Target) getChildAt(i);
                    target.measure(exact(target.part.width), exact(target.part.height));
                }
            }

            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                for (int i = 0; i < getChildCount(); i++) {
                    Target target = (Target) getChildAt(i);
                    place(target, Math.round(target.part.x * scale), Math.round(target.part.y * scale));
                }
            }
        };
        panel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        panel.setMotionEventSplittingEnabled(true);
        addView(thumb);
        addView(panel);
        addPart(Part.SURFACE);
        body = addPart(Part.BODY);
        left = addPart(Part.LEFT);
        right = addPart(Part.RIGHT);
        middle = addPart(Part.MIDDLE);
        roller = addPart(Part.ROLLER);
        addPart(Part.CLOSE);
        updateTargets();
        setVisibility(INVISIBLE);
    }

    private Target addPart(Part part) {
        Target target = new Target(part);
        panel.addView(target);
        return target;
    }

    void setAvailable(boolean visible) {
        if (visible == (getVisibility() == VISIBLE)) return;
        resetInput();
        setVisibility(visible ? VISIBLE : INVISIBLE);
        if (expanded) input.cursorVisibilityChanged(visible);
    }

    boolean showsCursor() {
        return expanded && getVisibility() == VISIBLE;
    }

    boolean alignToCursor(float x, float y, PointF pan) {
        if (!showsCursor() || wheelActive || scale <= 0f) return false;
        positioned = true;
        setPosition(x, y);
        // 面板避让键盘后，用画面平移补足热点位移，保持远端光标坐标不变。
        pan.set(position.x - x, position.y - y);
        return true;
    }

    void setBottomInset(int pixels, boolean keyboardShowing) {
        if (bottomInset == pixels && this.keyboardShowing == keyboardShowing) return;
        bottomInset = pixels;
        this.keyboardShowing = keyboardShowing;
        onAvailableAreaChanged();
        requestLayout();
    }

    void setRightInset(int pixels) {
        if (rightInset == pixels) return;
        rightInset = pixels;
        onAvailableAreaChanged();
        requestLayout();
    }

    void resetInput() {
        resetInput(false);
    }

    void resetInput(boolean keepBodyDrag) {
        Target keptTarget = keepBodyDrag && dragTarget == body ? body : null;
        thumb.release();
        for (int i = 0; i < panel.getChildCount(); i++) {
            Target target = (Target) panel.getChildAt(i);
            if (target != keptTarget) target.release();
        }
        stopEdgeRepeat();
    }

    void releaseLeftButton() {
        left.release();
    }

    private void onAvailableAreaChanged() {
        // 键盘改变可用区域时清除旧边界的滚动，手指仍可继续拖动。
        endWheel();
        stopEdgeRepeat();
    }

    private void setExpanded(boolean open) {
        if (expanded == open) return;
        resetInput();
        expanded = open;
        positioned = true;
        setPosition(position.x, position.y);
        updateTargets();
        input.cursorVisibilityChanged(showsCursor());
    }

    private void updateTargets() {
        thumb.setVisibility(expanded ? INVISIBLE : VISIBLE);
        panel.setVisibility(expanded ? VISIBLE : INVISIBLE);
        invalidate();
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
        int availableWidth = Math.max(0, width - rightInset);
        int availableHeight = Math.max(0, height - bottomInset);
        // 横屏键盘压缩可用高度时，为面板留出上下拖动的空间。
        int requiredHeight = MOUSE_HEIGHT + (keyboardShowing ? THUMB_SIZE : 0);
        float nextScale = Math.min(density, Math.min((float) availableWidth / (ROLLER_SIZE + 2 * ROLLER_SIDE_PADDING),
                (float) availableHeight / requiredHeight));
        if (scale != nextScale) {
            scale = nextScale;
            // 即使面板的整数尺寸恰好相同，缩放变化也必须重新计算内部命中区域。
            panel.forceLayout();
        }
        thumb.measure(exact(THUMB_SIZE), exact(THUMB_SIZE));
        panel.measure(exact(MOUSE_WIDTH), exact(MOUSE_HEIGHT));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        place(thumb, 0, 0);
        place(panel, 0, 0);
        if (positioned) {
            setPosition(position.x, position.y);
        } else {
            setPosition(maxX(), (getHeight() - THUMB_SIZE * scale) * 0.5f);
        }
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        onAvailableAreaChanged();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (scale <= 0) return;
        int saved = canvas.save();
        if (wheelActive) {
            canvas.translate(rollerLeft, rollerTop);
            canvas.scale(scale, scale);
            art.drawWheel(canvas, wheelX, wheelY);
        } else {
            canvas.translate(position.x, position.y);
            canvas.scale(scale, scale);
            if (expanded) {
                art.drawMouse(canvas, left.isPressed(), right.isPressed(), middle.isPressed(),
                        body.isPressed());
            } else {
                art.drawThumb(canvas);
            }
        }
        canvas.restoreToCount(saved);
    }

    private float maxX() {
        return Math.max(0f, getWidth() - rightInset - (expanded ? MOUSE_WIDTH : THUMB_SIZE) * scale);
    }

    private float maxY() {
        return Math.max(0f, getHeight() - bottomInset - (expanded ? MOUSE_HEIGHT : THUMB_SIZE) * scale);
    }

    private void setPosition(float x, float y) {
        position.set(clamp(x, 0, maxX()), clamp(y, 0, maxY()));
        thumb.setTranslationX(position.x);
        thumb.setTranslationY(position.y);
        panel.setTranslationX(position.x);
        panel.setTranslationY(position.y);
        invalidate();
    }

    private void dragTo(float x, float y) {
        if (scale <= 0f || !input.pointerBounds(pointerBounds)) {
            stopEdgeRepeat();
            return;
        }
        float previousX = position.x;
        float previousY = position.y;
        float targetX = clamp(x, pointerBounds.left, pointerBounds.right);
        float targetY = clamp(y, pointerBounds.top, pointerBounds.bottom);
        positioned = true;
        // 面板留在可操作区域内，按平移前的画面计算光标目标，超出面板移动范围的位移交给画面。
        setPosition(targetX, keyboardShowing ? y : targetY);
        input.move(targetX, targetY, position.x - targetX, position.y - targetY);

        boolean repeating = edgeX != 0f || edgeY != 0f;
        long resumeTime = SystemClock.uptimeMillis();
        // 从贴边时刻按帧累计位移，首个 50 毫秒内也续移，避免切换时空等。
        // 每个方向只在贴边时开始计时，沿边拖动不会中断续移。
        if (x != previousX || position.x != previousX) {
            float direction = edgeDirection(x, targetX, position.x);
            if (direction != edgeX) edgeTimeX = resumeTime;
            edgeX = direction;
        }
        if (y != previousY || position.y != previousY) {
            float direction = edgeDirection(y, targetY, position.y);
            if (direction != edgeY) edgeTimeY = resumeTime;
            edgeY = direction;
        }
        if (edgeX == 0f && edgeY == 0f) {
            if (repeating) stopEdgeRepeat();
        } else if (!repeating) {
            postOnAnimation(repeatDrag);
        }
    }

    private static float edgeDirection(float wanted, float target, float actual) {
        if (wanted < actual && target < actual) return -1f;
        if (wanted > actual && target > actual) return 1f;
        return 0f;
    }

    private void repeatDragAtEdge() {
        if (dragTarget == null || wheelActive || scale <= 0f || !input.pointerBounds(pointerBounds)) {
            stopEdgeRepeat();
            return;
        }
        long now = SystemClock.uptimeMillis();
        float remainingX = edgeRoom(position.x, edgeX, pointerBounds.left, pointerBounds.right);
        float remainingY = edgeRoom(position.y, edgeY, pointerBounds.top, pointerBounds.bottom);
        // 把原版每 50 毫秒 10 像素的续移按帧拆开，走到画面末端即停。
        float stepX = Math.min(remainingX, edgeDistance(now - edgeTimeX));
        float stepY = Math.min(remainingY, edgeDistance(now - edgeTimeY));
        float dx = edgeX * stepX;
        float dy = edgeY * stepY;
        if (dx != 0f || dy != 0f) {
            input.move(position.x + dx, position.y + dy, -dx, -dy);
        }
        edgeTimeX = Math.max(edgeTimeX, now);
        edgeTimeY = Math.max(edgeTimeY, now);
        if (stepX == remainingX) edgeX = 0f;
        if (stepY == remainingY) edgeY = 0f;
        if (edgeX != 0f || edgeY != 0f) postOnAnimation(repeatDrag);
    }

    private static float edgeRoom(float position, float direction, float start, float end) {
        if (direction < 0f) return Math.max(0f, position - start);
        if (direction > 0f) return Math.max(0f, end - position);
        return 0f;
    }

    private static float edgeDistance(long elapsed) {
        return EDGE_STEP_PX * Math.max(0L, Math.min(EDGE_REPEAT_MS, elapsed)) / EDGE_REPEAT_MS;
    }

    private void stopEdgeRepeat() {
        removeCallbacks(repeatDrag);
        edgeX = edgeY = 0f;
    }

    private void sendButton(int button, boolean down) {
        if (down && button != Part.MIDDLE.button) input.move(position.x, position.y, 0f, 0f);
        input.button(button, down);
    }

    private void beginWheel() {
        if (roller.pointer == -1 || dragTarget != null || scale <= 0f) return;
        for (int i = 0; i < panel.getChildCount(); i++) {
            Target target = (Target) panel.getChildAt(i);
            if (target != roller && target.pointer != -1) return;
        }
        wheelActive = true;
        float inset = ROLLER_SIDE_PADDING * scale;
        float size = ROLLER_SIZE * scale;
        rollerLeft = clamp(position.x, 0, Math.max(0, getWidth() - rightInset - size - 2 * inset)) + inset;
        rollerTop = clamp(position.y - ROLLER_TOP_OFFSET * scale, 0,
                Math.max(0, getHeight() - bottomInset - size));
        invalidate();
    }

    private void moveWheel(float dx, float dy) {
        if (scale <= 0) return;
        float horizontal = wheelX;
        float vertical = wheelY;
        float travel = ROLLER_TRAVEL * scale;
        // 滚轮球只沿十字槽移动，进入另一条槽前必须先回到交叉区域。
        if (Math.abs(dx) > Math.abs(dy) && Math.abs(wheelY) < 0.2f) {
            horizontal = clamp(dx / travel, -1, 1);
            vertical = 0;
        } else if (Math.abs(dy) > Math.abs(dx) && Math.abs(wheelX) < 0.2f) {
            vertical = clamp(dy / travel, -1, 1);
            horizontal = 0;
        }
        if (horizontal == wheelX && vertical == wheelY) return;
        if (Math.signum(horizontal) != Math.signum(wheelX)) wheelCarryX = 0;
        if (Math.signum(vertical) != Math.signum(wheelY)) wheelCarryY = 0;
        wheelX = horizontal;
        wheelY = vertical;
        invalidate();
        removeCallbacks(repeatWheel);
        sendWheel();
    }

    private void sendWheel() {
        if (!wheelActive || (wheelX == 0 && wheelY == 0)) return;
        // UU 每 50 毫秒按偏移量发送一段滚轮增量，RustDesk 需要累积为整步。
        wheelCarryX += (int) (wheelX * WHEEL_DELTA);
        wheelCarryY += (int) (wheelY * WHEEL_DELTA);
        int horizontal = wheelCarryX / WHEEL_DELTA;
        int vertical = wheelCarryY / WHEEL_DELTA;
        wheelCarryX %= WHEEL_DELTA;
        wheelCarryY %= WHEEL_DELTA;
        if (horizontal != 0 || vertical != 0) input.wheel(horizontal, vertical);
        postDelayed(repeatWheel, WHEEL_REPEAT_MS);
    }

    private void endWheel() {
        if (!wheelActive) return;
        wheelActive = false;
        removeCallbacks(repeatWheel);
        wheelX = wheelY = 0;
        wheelCarryX = wheelCarryY = 0;
        invalidate();
    }

    private enum Part {
        THUMB(0, 0, THUMB_SIZE, THUMB_SIZE, "展开虚拟鼠标", 0),
        SURFACE(0, 0, MOUSE_WIDTH, MOUSE_HEIGHT, null, 0),
        BODY(24, 70, 108, 51, "拖动虚拟鼠标，轻点左键", 0),
        LEFT(24, 0, 55, 70, "鼠标左键", 1),
        RIGHT(77, 0, 55, 70, "鼠标右键", 2),
        MIDDLE(64, 55, 28, 28, "鼠标中键", 3),
        ROLLER(64, 11, 28, 36, "按住滚轮，上下或左右滑动", 0),
        CLOSE(132, 0, 24, 24, "收起虚拟鼠标", 0);

        final int x;
        final int y;
        final int width;
        final int height;
        final String label;
        final int button;

        Part(int x, int y, int width, int height, String label, int button) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.label = label;
            this.button = button;
        }
    }

    private final class Target extends View {
        private final Part part;
        private int pointer = -1;
        private float downX;
        private float downY;
        private float lastX;
        private float lastY;
        private boolean dragged;

        Target(Part part) {
            super(VirtualMouseView.this.getContext());
            this.part = part;
            setContentDescription(part.label);
            setClickable(part == Part.THUMB || part == Part.CLOSE || part == Part.BODY || part.button != 0);
            setFocusable(isClickable());
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int index = event.getActionIndex();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    // 滚动盘显示时，原鼠标按键不能接收新的按压。
                    if (wheelActive) return false;
                    release();
                    pointer = event.getPointerId(index);
                    downX = lastX = event.getRawX();
                    downY = lastY = event.getRawY();
                    setPressed(true);
                    if (part.button != 0) sendButton(part.button, true);
                    if (part == Part.ROLLER) {
                        // 与 UU 原版一致，按下即打开滚动盘，拖动直接控制滚轮。
                        beginWheel();
                    }
                    VirtualMouseView.this.invalidate();
                }
                case MotionEvent.ACTION_MOVE -> {
                    int active = event.findPointerIndex(pointer);
                    if (active >= 0) move(event, active);
                }
                case MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                    if (event.getPointerId(index) == pointer) {
                        boolean click = !dragged && (part == Part.THUMB || part == Part.CLOSE || part == Part.BODY);
                        release();
                        if (click) performClick();
                    }
                }
                case MotionEvent.ACTION_CANCEL -> release();
                default -> { }
            }
            return true;
        }

        private void move(MotionEvent event, int index) {
            // 面板挪动或避让键盘时也使用屏幕坐标，避免把布局位移算成手指移动。
            float x = event.getRawX() + event.getX(index) - event.getX();
            float y = event.getRawY() + event.getY(index) - event.getY();
            float totalX = x - downX;
            float totalY = y - downY;
            if (part == Part.ROLLER) {
                // 滚轮手势始终独立处理，区域变化收起滚动盘后也不转为拖动面板。
                if (wheelActive) moveWheel(totalX, totalY);
                lastX = x;
                lastY = y;
                return;
            }
            if (totalX * totalX + totalY * totalY > slopSquared) dragged = true;
            // 与 UU 原版一样累计不足一像素的位移，避免细小抖动反复切换贴边方向。
            float dx = (int) (x - lastX);
            float dy = (int) (y - lastY);
            if ((dx == 0f && dy == 0f) || !dragged || part == Part.CLOSE) return;
            if (dragTarget == null) dragTarget = this;
            if (dragTarget == this) {
                if (part == Part.THUMB) {
                    positioned = true;
                    setPosition(position.x + dx, position.y + dy);
                } else {
                    dragTo(position.x + dx, position.y + dy);
                }
            }
            // 只扣除本次用掉的整数位移，把小数部分留给后续触摸事件。
            lastX += dx;
            lastY += dy;
        }

        void release() {
            if (pointer == -1) return;
            pointer = -1;
            dragged = false;
            setPressed(false);
            if (dragTarget == this) {
                dragTarget = null;
                stopEdgeRepeat();
            }
            if (part.button != 0) sendButton(part.button, false);
            if (part == Part.ROLLER) endWheel();
            VirtualMouseView.this.invalidate();
        }

        @Override public boolean performClick() {
            if (!isClickable() || !isShown() || wheelActive || pointer != -1
                    || (part == Part.BODY && left.pointer != -1)) return false;
            super.performClick();
            int button = part == Part.BODY ? Part.LEFT.button : part.button;
            if (button != 0) {
                sendButton(button, true);
                sendButton(button, false);
            } else {
                setExpanded(part == Part.THUMB);
            }
            return true;
        }
    }

    private int exact(int size) {
        return MeasureSpec.makeMeasureSpec(Math.round(size * scale), MeasureSpec.EXACTLY);
    }

    private static void place(View view, int left, int top) {
        view.layout(left, top, left + view.getMeasuredWidth(), top + view.getMeasuredHeight());
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }
}
