package com.uurustdesk;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.SparseBooleanArray;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

public final class RemoteView extends FrameLayout {
    public interface Actions {
        void move(int x, int y);
        void moveRelative(int dx, int dy);
        void mappingButton(int button, boolean down, boolean relative, int x, int y);
        void button(int button, boolean down, int x, int y);
        /** 使用 RustDesk 的滚轮步数，水平正值向左，垂直正值向上。 */
        void wheel(int horizontal, int vertical);
        /** 每个接触点占三个整数，依次是 ID、X 和 Y。 */
        void tabletTouch(int[] contacts, int count, boolean cancelled);
    }

    private static final int TABLET_CONTACT_LIMIT = 10;
    private static final int LEFT = 1;
    private static final int RIGHT = 2;
    private static final int MIDDLE = 3;
    private static final int TOUCH = 1;
    private static final int OVERLAY_LEFT = 1 << 1;
    private static final int OVERLAY_RIGHT = 1 << 2;
    private static final int OVERLAY_MIDDLE = 1 << 3;
    private static final int MOUSE_LEFT = 1 << 4;
    private static final int MOUSE_RIGHT = 1 << 5;
    private static final int MOUSE_MIDDLE = 1 << 6;
    private static final int OVERLAY_MIDDLE_AT_CURSOR = 1 << 7;
    private static final int MAPPING = 1 << 8;
    private static final int OVERLAY = OVERLAY_LEFT | OVERLAY_RIGHT | OVERLAY_MIDDLE | OVERLAY_MIDDLE_AT_CURSOR;
    private static final int MOUSE = MOUSE_LEFT | MOUSE_RIGHT | MOUSE_MIDDLE;
    private static final int PHYSICAL_BUTTONS = MotionEvent.BUTTON_PRIMARY
            | MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY;
    private static final long HOLD_MS = 300;
    private static final long TAP_MS = 300;
    private static final float CURSOR_DP = 20f;
    private static final float CURSOR_REFERENCE_PX = 32f;
    private static final float CURSOR_MAX_DP = 40f;
    private static final float SCROLL_STEP_DP = 14f;
    private static final float MIN_GESTURE_ZOOM = 0.8f;
    private static final float MAX_ZOOM = 6f;
    private static final float POINTER_EDGE_DP = 8f;
    private static final float RECENTER_SWIPE_DP = 32f;

    private final Actions actions;
    private final float density;
    private final int slop;
    private final Desktop desktop;
    private final TextView status;
    private boolean reconnecting;
    private int statusSafeTop;
    private final VirtualMouseView virtualMouse;
    private final PointerButtonsView pointerButtons;
    private final PointF virtualMousePan = new PointF();
    private boolean virtualMouseAlignmentPending;
    private boolean virtualMouseAlignmentMayPan;
    private final ViewTreeObserver.OnPreDrawListener alignVirtualMouseBeforeDraw = () -> {
        synchronizeVirtualMouse();
        return true;
    };
    private final int[] buttonOwners = new int[6];
    private final boolean[] mappedButtons = new boolean[6];
    private final boolean[] relativeButtons = new boolean[6];

    private RemoteFrames.Frame frame;
    private RemoteFrames.Frame drawnFrame;
    private int frameWidth;
    private int frameHeight;
    private float cursorX;
    private float cursorY;
    private boolean cursorKnown;
    private boolean cursorEmbedded;
    private Bitmap cursorBitmap;
    private int cursorHotX;
    private int cursorHotY;
    private int sentX = -1;
    private int sentY = -1;
    private boolean controlEnabled;
    private boolean touchpadMode;
    private boolean tabletTouchMode;
    private int mouseButtonsMode = 2;
    private boolean virtualMouseVisible = true;
    private int mouseSensitivity = 50;
    private float relativeMouseGain = 1f;
    private boolean touchpadScrollFollowsFinger;
    private boolean rightMouseMode;
    private boolean immersiveMouse;
    private boolean keyMappingMode;
    private boolean mappingZoom = true;
    private boolean mappingRelative;
    private float mappingDx;
    private float mappingDy;
    private float pinchZoom;
    private Viewport quickViewport;

    private record Viewport(float zoom, float x, float y) { }

    public RemoteView(Context context, Actions actions) {
        super(context);
        if (actions == null) {
            throw new NullPointerException("actions");
        }
        this.actions = actions;
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setBackgroundColor(Color.BLACK);
        // 不同手指可以同时操作画面和悬浮鼠标键。
        setMotionEventSplittingEnabled(true);

        desktop = new Desktop(context);
        addView(desktop, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        status = text(context, 14, Color.WHITE);
        status.setBackground(shape(0xD9232630, dp(12)));
        status.setPadding(dp(18), dp(9), dp(18), dp(9));
        status.setMaxLines(3);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(GONE);
        LayoutParams statusParams = new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        statusParams.leftMargin = statusParams.rightMargin = dp(24);
        addView(status, statusParams);

        virtualMouse = new VirtualMouseView(context, new VirtualMouseView.Input() {
            @Override public boolean pointerBounds(RectF out) {
                if (!canSend() || desktop.image.isEmpty()) return false;
                out.set(desktop.image.left, desktop.image.top,
                        desktop.image.left + (frameWidth - 1) * desktop.scale,
                        desktop.image.top + (frameHeight - 1) * desktop.scale);
                return true;
            }

            @Override public void move(float targetX, float targetY, float panX, float panY) {
                desktop.blockTapForMouseKey();
                desktop.stopViewportAnimation();
                desktop.pointAt(targetX, targetY);
                if (panX != 0f || panY != 0f) desktop.pan(panX, panY);
            }

            @Override public void button(int button, boolean down) {
                if (down && canSend()) {
                    desktop.stopViewportAnimation();
                    ensureCursor();
                    sendMove();
                }
                setOverlayButton(button, down, false);
            }

            @Override public void wheel(int horizontal, int vertical) {
                scrollOverlay(horizontal, vertical);
            }

            @Override public void cursorVisibilityChanged(boolean visible) {
                if (visible && canSend()) ensureCursor();
                if (!visible) desktop.settleViewport(true);
                desktop.postInvalidateOnAnimation();
            }
        });
        pointerButtons = new PointerButtonsView(context, new PointerButtonsView.Input() {
            @Override public void button(int button, boolean down) {
                setOverlayButton(button, down, true);
            }

            @Override public void wheel(int vertical) {
                if (!canSend()) return;
                ensureCursor();
                sendMove();
                scrollOverlay(0, vertical);
            }
        });
        addView(virtualMouse, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        addView(pointerButtons, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        updateMouseOverlays();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnPreDrawListener(alignVirtualMouseBeforeDraw);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // 视图边界未变化的重排不应把已拖动的画面拉回到光标。
        requestVirtualMouseAlignment(changed);
    }

    private void requestVirtualMouseAlignment() {
        requestVirtualMouseAlignment(true);
    }

    private void requestVirtualMouseAlignment(boolean allowPan) {
        // 合并布局变化与手势更新；只有布局避让允许为保留光标而移动画面。
        virtualMouseAlignmentPending = true;
        virtualMouseAlignmentMayPan |= allowPan;
        postInvalidateOnAnimation();
    }

    private void synchronizeVirtualMouse() {
        if (!virtualMouseAlignmentPending) return;
        virtualMouseAlignmentPending = false;
        boolean allowPan = virtualMouseAlignmentMayPan;
        virtualMouseAlignmentMayPan = false;
        if (!canSend() || !cursorKnown || desktop.image.isEmpty()
                || cursorX < 0f || cursorY < 0f || cursorX >= frameWidth || cursorY >= frameHeight) return;
        float x = desktop.image.left + cursorX * desktop.scale;
        float y = desktop.image.top + cursorY * desktop.scale;
        if (virtualMouse.alignToCursor(x, y, virtualMousePan) && allowPan
                && (virtualMousePan.x != 0f || virtualMousePan.y != 0f)) {
            desktop.pan(virtualMousePan.x, virtualMousePan.y);
        }
    }

    /** 在主线程接收视频帧，传入空值可以清空画面。 */
    void showFrame(RemoteFrames.Frame frame) {
        Bitmap bitmap = frame == null ? null : frame.bitmap();
        int width = bitmap == null ? 0 : bitmap.getWidth();
        int height = bitmap == null ? 0 : bitmap.getHeight();
        if (width != frameWidth || height != frameHeight) {
            resetInput();
        }
        RemoteFrames.Frame previous = this.frame;
        this.frame = frame;
        if (previous != null && previous != frame && previous != drawnFrame) previous.release();
        if (width != frameWidth || height != frameHeight) {
            if (frameWidth > 0 || frame == null) {
                cursorKnown = false;
            }
            frameWidth = width;
            frameHeight = height;
            sentX = sentY = -1;
            if (touchpadMode && canSend()) {
                ensureCursor();
            }
            desktop.resetViewport();
            desktop.updatePointerCapture(false);
            updateMouseOverlays();
        }
        desktop.invalidate();
    }

    /** 在主线程复制当前桌面画面，副本独立于视频帧缓存。 */
    Bitmap copyDesktopFrame() {
        Bitmap bitmap = frame == null ? null : frame.bitmap();
        return bitmap == null ? null : bitmap.copy(Bitmap.Config.ARGB_8888, false);
    }

    /** 在主线程更新连接状态。传入空值或空字符串可隐藏提示。 */
    public void setStatus(String text) {
        if (!reconnecting) updateStatus(text);
    }

    void setReconnecting(boolean reconnecting) {
        if (this.reconnecting == reconnecting) return;
        this.reconnecting = reconnecting;
        layoutStatus();
        updateStatus(reconnecting ? "重连中" : "");
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            DisplayCutout cutout = insets.getDisplayCutout();
            int top = cutout == null ? 0 : cutout.getSafeInsetTop();
            if (statusSafeTop != top) {
                statusSafeTop = top;
                if (reconnecting) layoutStatus();
            }
        }
        return super.onApplyWindowInsets(insets);
    }

    private void layoutStatus() {
        LayoutParams params = (LayoutParams) status.getLayoutParams();
        params.gravity = reconnecting ? Gravity.TOP | Gravity.CENTER_HORIZONTAL : Gravity.CENTER;
        params.topMargin = reconnecting ? statusSafeTop + dp(12) : 0;
        status.setLayoutParams(params);
    }

    private void updateStatus(String text) {
        status.setText(text);
        status.setVisibility(TextUtils.isEmpty(text) ? GONE : VISIBLE);
    }

    /** 默认禁用远端输入，授权后由会话层在主线程开启。 */
    public void setControlEnabled(boolean enabled) {
        if (controlEnabled == enabled) {
            return;
        }
        controlEnabled = enabled;
        if (!enabled) {
            resetInput();
        } else if (touchpadMode && canSend()) {
            ensureCursor();
        }
        sentX = sentY = -1;
        updateMouseOverlays();
        desktop.updatePointerCapture(enabled);
        desktop.postInvalidateOnAnimation();
    }

    /** 接收远端主动移动事件。坐标以所选显示器左上角为原点，调用时不产生回传。 */
    public void setRemoteCursorPosition(int x, int y) {
        cursorX = x;
        cursorY = y;
        cursorKnown = true;
        sentX = x;
        sentY = y;
        desktop.postInvalidateOnAnimation();
    }

    /** 当视频已经包含远端光标时，隐藏视图绘制的指针。 */
    public void setCursorEmbedded(boolean embedded) {
        cursorEmbedded = embedded;
        desktop.postInvalidateOnAnimation();
    }

    /** 在主线程更新由会话缓存持有的光标位图。传入空值时显示默认箭头。 */
    void setRemoteCursorShape(Bitmap bitmap, int hotX, int hotY) {
        cursorBitmap = bitmap;
        cursorHotX = hotX;
        cursorHotY = hotY;
        desktop.postInvalidateOnAnimation();
    }

    void setTouchpadMode(boolean enabled) {
        if (touchpadMode == enabled) return;
        // 切模式只收尾触屏输入，保留桌面缩放、已解码帧和实体鼠标状态。
        desktop.cancelTouchGesture();
        desktop.forgetLastTap();
        touchpadMode = enabled;
        if (enabled && canSend()) ensureCursor();
        updateMouseOverlays();
        desktop.postInvalidateOnAnimation();
    }

    void setTabletTouchMode(boolean enabled) {
        if (tabletTouchMode == enabled) return;
        desktop.cancelTouchGesture();
        desktop.forgetLastTap();
        tabletTouchMode = enabled;
        updateMouseOverlays();
    }

    void setKeyMappingMode(boolean enabled, boolean zoomAllowed, boolean relative) {
        if (keyMappingMode != enabled || mappingRelative != relative) {
            desktop.cancelTouchGesture();
            mappingDx = mappingDy = 0;
        }
        keyMappingMode = enabled;
        mappingZoom = zoomAllowed;
        mappingRelative = relative;
        updateMouseOverlays();
        desktop.invalidate();
    }

    void mappingButton(int button, boolean down) { setButton(button, MAPPING, down); }

    void mappingPoint(float x, float y) { desktop.pointAt(x, y); }

    void mappingMove(float dx, float dy, boolean relative) {
        if (!relative) {
            desktop.moveRelative(dx, dy);
            return;
        }
        if (!canSend()) return;
        mappingDx += dx;
        mappingDy += dy;
        int x = (int) mappingDx;
        int y = (int) mappingDy;
        if (x != 0 || y != 0) {
            mappingDx -= x;
            mappingDy -= y;
            sentX = sentY = -1;
            actions.moveRelative(x, y);
        }
    }

    void mappingQuickZoom(float scale, boolean down) {
        if (down) {
            if (quickViewport != null) return;
            quickViewport = new Viewport(desktop.zoom, desktop.offsetX, desktop.offsetY);
            desktop.stopViewportAnimation();
            desktop.setViewport(clamp(desktop.zoom * scale, 1f, MAX_ZOOM), desktop.offsetX, desktop.offsetY);
        } else if (quickViewport != null) {
            desktop.stopViewportAnimation();
            Viewport saved = quickViewport;
            quickViewport = null;
            desktop.setViewport(saved.zoom(), saved.x(), saved.y());
        }
    }

    void beginMappingPinch() { pinchZoom = desktop.zoom; }

    void updateMappingPinch(float factor) {
        desktop.stopViewportAnimation();
        desktop.setViewport(clamp(pinchZoom * factor, MIN_GESTURE_ZOOM, MAX_ZOOM), desktop.offsetX, desktop.offsetY);
    }

    void finishMappingPinch() { desktop.settleViewport(true); }

    boolean isTabletTouchMode() {
        return tabletTouchMode;
    }

    boolean isTouchpadMode() {
        return touchpadMode;
    }

    void setVirtualMouseVisible(boolean visible) {
        if (virtualMouseVisible == visible) return;
        virtualMouseVisible = visible;
        updateMouseOverlays();
    }

    /** 传入从远程视图底边起被工具栏或键盘覆盖的像素高度。 */
    public void setFloatingMouseBottomInset(int pixels, boolean keyboardShowing) {
        int inset = Math.max(0, pixels);
        virtualMouse.setBottomInset(inset, keyboardShowing);
        pointerButtons.setBottomInset(inset);
        desktop.pointerBottomInset = inset;
    }

    void setKeyboardViewport(int covered, boolean imeVisible) {
        desktop.setKeyboardViewport(covered, imeVisible);
    }

    void setSideControlsWidth(int pixels) {
        LayoutParams params = (LayoutParams) desktop.getLayoutParams();
        params.rightMargin = pixels;
        desktop.setLayoutParams(params);
        virtualMouse.setRightInset(pixels);
        pointerButtons.setRightInset(pixels);
    }

    /** 对应 UU 的 0–100 灵敏度滑块，50 保持原速。 */
    public void setMouseSensitivity(int value) {
        mouseSensitivity = Math.max(0, Math.min(100, value));
        relativeMouseGain = mouseSensitivity <= 50 ? mouseSensitivity / 50f
                : 1f + (mouseSensitivity - 50) * 3f / 50f;
    }

    public int getMouseSensitivity() {
        return mouseSensitivity;
    }

    /** 反转虚拟鼠标的默认滚动方向，开启时桌面内容跟随手指。 */
    public void setMouseWheelReversed(boolean reversed) {
        setTouchpadScrollFollowsFinger(reversed);
    }

    public boolean isMouseWheelReversed() {
        return isTouchpadScrollFollowsFinger();
    }

    public void setTouchpadScrollFollowsFinger(boolean enabled) {
        touchpadScrollFollowsFinger = enabled;
    }

    public boolean isTouchpadScrollFollowsFinger() {
        return touchpadScrollFollowsFinger;
    }

    /** 兼容已有设置。0 隐藏鼠标按键，原有的 1 和 2 均显示鼠标按键。 */
    void setMouseButtonsMode(int mode) {
        if (mode < 0 || mode > 2) {
            throw new IllegalArgumentException("mouseButtonsMode: " + mode);
        }
        if (mouseButtonsMode != mode) {
            mouseButtonsMode = mode;
            updateMouseOverlays();
        }
    }

    int getMouseButtonsMode() {
        return mouseButtonsMode;
    }

    /** 按住时将主键映射为右键，切换时先释放原主键，等待下一次点按。 */
    void setRightMouseMode(boolean enabled) {
        if (rightMouseMode == enabled) {
            return;
        }
        desktop.blockTapForMouseKey();
        desktop.forgetLastTap();
        releaseOwner(TOUCH | MOUSE_LEFT);
        virtualMouse.releaseLeftButton();
        pointerButtons.releaseLeftButton();
        desktop.suppressPrimaryUntilReleased();
        rightMouseMode = enabled;
    }

    void setImmersiveMouse(boolean enabled) {
        if (immersiveMouse == enabled) {
            return;
        }
        immersiveMouse = enabled;
        if (!enabled && desktop.hasPointerCapture()) {
            desktop.resetPhysicalMouse();
        }
        desktop.updatePointerCapture(enabled);
    }

    boolean isImmersiveMouse() {
        return immersiveMouse;
    }

    public void resetViewport() {
        resetInput();
        desktop.resetViewport();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            resetInput();
        }
        desktop.updatePointerCapture(false);
    }

    @Override
    protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(alignVirtualMouseBeforeDraw);
        virtualMouseAlignmentPending = virtualMouseAlignmentMayPan = false;
        resetInput();
        desktop.releasePointerCapture();
        desktop.stopViewportAnimation();
        super.onDetachedFromWindow();
    }

    /** 旋转或打开覆盖界面前释放鼠标按键并清除手势，保留缩放和常驻模式。 */
    void resetInput() {
        resetInput(false);
    }

    void resetInputForKeyboard() {
        // 切换键盘时释放远端按键，保留虚拟鼠标底部的移动手势。
        resetInput(true);
    }

    private void resetInput(boolean keepMouseDrag) {
        desktop.cancelGesture();
        desktop.forgetLastTap();
        desktop.resetPhysicalMouse();
        virtualMouse.resetInput(keepMouseDrag);
        pointerButtons.resetInput();
        rightMouseMode = false;
        releaseOwner(TOUCH | OVERLAY);
    }

    private void releaseOwner(int owner) {
        for (int button = LEFT; button < buttonOwners.length; button++) {
            setButton(button, owner, false);
        }
    }

    private boolean canSend() {
        return controlEnabled && frameWidth > 0 && frameHeight > 0;
    }

    private void setButton(int button, int owner, boolean down) {
        int before = buttonOwners[button];
        if (down && !canSend()) {
            return;
        }
        int after = down ? before | owner : before & ~owner;
        if (before == after) {
            return;
        }
        buttonOwners[button] = after;
        if (before == 0) {
            // 虚拟鼠标的中键直接按在远端当前指针位置，复用可省略绝对坐标的按键接口。
            boolean atCursor = owner == OVERLAY_MIDDLE_AT_CURSOR;
            mappedButtons[button] = owner == MAPPING || atCursor;
            relativeButtons[button] = atCursor || (owner == MAPPING && mappingRelative);
            if (!relativeButtons[button]) {
                ensureCursor();
                if (button == LEFT) desktop.lastClickY = pixelY();
                sendMove();
            }
            sendButton(button, true);
        } else if (after == 0) {
            sendButton(button, false);
            mappedButtons[button] = relativeButtons[button] = false;
        }
    }

    private void sendButton(int button, boolean down) {
        if (mappedButtons[button]) actions.mappingButton(button, down, relativeButtons[button], pixelX(), pixelY());
        else actions.button(button, down, pixelX(), pixelY());
    }

    private boolean anyButtonFrom(int owner) {
        for (int button = LEFT; button < buttonOwners.length; button++) {
            if ((buttonOwners[button] & owner) != 0) return true;
        }
        return false;
    }

    private void click(int button) {
        setButton(button, TOUCH, true);
        setButton(button, TOUCH, false);
    }

    private int primaryButton() {
        return rightMouseMode ? RIGHT : LEFT;
    }

    private void ensureCursor() {
        if (!cursorKnown || cursorX < 0 || cursorY < 0
                || cursorX >= frameWidth || cursorY >= frameHeight) {
            cursorX = (frameWidth - 1) * 0.5f;
            cursorY = (frameHeight - 1) * 0.5f;
            cursorKnown = true;
            desktop.postInvalidateOnAnimation();
        }
    }

    private int pixelX() {
        return Math.round(clamp(cursorX, 0, Math.max(0, frameWidth - 1)));
    }

    private int pixelY() {
        return Math.round(clamp(cursorY, 0, Math.max(0, frameHeight - 1)));
    }

    private void sendMove() {
        if (!canSend()) {
            return;
        }
        int x = pixelX();
        int y = pixelY();
        if (sentX != x || sentY != y) {
            sentX = x;
            sentY = y;
            actions.move(x, y);
        }
    }

    private void setOverlayButton(int button, boolean down, boolean pointerMode) {
        if (down) {
            desktop.blockTapForMouseKey();
            desktop.forgetLastTap();
        }
        int owner = switch (button) {
            case LEFT -> OVERLAY_LEFT;
            case RIGHT -> OVERLAY_RIGHT;
            default -> pointerMode ? OVERLAY_MIDDLE : OVERLAY_MIDDLE_AT_CURSOR;
        };
        setButton(pointerMode && button == LEFT ? primaryButton() : button, owner, down);
    }

    private void scrollOverlay(int horizontal, int vertical) {
        if (!canSend()) return;
        desktop.blockTapForMouseKey();
        int direction = touchpadScrollFollowsFinger ? 1 : -1;
        actions.wheel(horizontal * direction, vertical * direction);
    }

    private void updateMouseOverlays() {
        boolean allowed = canSend() && !keyMappingMode;
        virtualMouse.setAvailable(allowed && !touchpadMode && !tabletTouchMode && virtualMouseVisible);
        pointerButtons.setAvailable(allowed && touchpadMode && mouseButtonsMode != 0);
    }

    private enum Stroke {
        NONE, SINGLE, RECENTER, TWO_PENDING, TWO_SCROLL, TWO_TRANSFORM, TRANSFORM_TAIL, SCROLL_TAIL, THREE_PAN, IGNORE
    }

    private final class Desktop extends View {
        private final Paint framePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        private final Paint cursorBitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Drawable defaultCursor = getContext().getDrawable(R.drawable.uu_mouse_pointer);
        private final RectF cursorBounds = new RectF();
        private final RectF image = new RectF();
        private final SparseBooleanArray tabletPointers = new SparseBooleanArray(TABLET_CONTACT_LIMIT);
        private final int[] tabletContacts = new int[TABLET_CONTACT_LIMIT * 3];
        private boolean tabletGestureActive;
        private final Runnable hold = this::beginHold;
        private final Runnable finishTrackpadZoom = () -> settleViewport(true);
        private Stroke stroke = Stroke.NONE;
        private float zoom = 1f;
        private float offsetX;
        private float offsetY;
        private float scale = 1f;
        private int viewportHeight;
        private int keyboardTop = -1;
        private float keyboardPanX;
        private float keyboardPanY;
        private float lastClickY = Float.NaN;
        private float keyboardAnchorY = Float.NaN;
        private int pointerBottomInset;
        private float lastPhysicalX = Float.NaN;
        private float lastPhysicalY = Float.NaN;
        private ValueAnimator viewportAnimation;
        private int first = -1;
        private int second = -1;
        private long downTime;
        private float downX;
        private float downY;
        private float lastX;
        private float lastY;
        private boolean moved;
        private boolean tapBlocked;
        private boolean holdEligible;
        private boolean pairTapAllowed;
        private boolean pairStartedDuringPointerMove;
        private boolean localPan;
        private boolean recenterCandidate;
        private boolean recenterFromBackground;
        private int touchButton;
        private long pairTime;
        private long lastTapTime = -1;
        private float lastTapX;
        private float lastTapY;
        private float pairFirstX;
        private float pairFirstY;
        private float pairSecondX;
        private float pairSecondY;
        private float lastSecondX;
        private float lastSecondY;
        private float lastFocusX;
        private float lastFocusY;
        private float lastSpan;
        private float initialSpan;
        private float scrollCarryX;
        private float scrollCarryY;
        private VelocityTracker scrollTail;
        private float mouseWheelX;
        private float mouseWheelY;
        private int physicalState;
        private int suppressedMouseButtons;
        private boolean mouseInDesktop;

        Desktop(Context context) {
            super(context);
            // 以热点为原点重绘小号白色箭头，图框中的透明留白不参与路径绘制。
            setFocusableInTouchMode(true);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (oldw > 0 && oldh > 0) {
                if (w != oldw) {
                    resetInput();
                } else {
                    // 输入法调整窗口高度时，只清理依赖画面坐标的手势。
                    cancelGesture();
                    forgetLastTap();
                }
            }
            // 横屏同宽时由会话布局判断高度变化是否来自输入法。
            if (w != oldw || !isLandscape()) resizeViewport(h);
        }

        private boolean isLandscape() {
            return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        }

        private void resizeViewport(int height) {
            float oldScale = scale;
            boolean preserveCenter = !image.isEmpty();
            viewportHeight = height;
            updateImage();
            if (preserveCenter && !image.isEmpty()) {
                // 换算偏移量，保持原来位于视口中心的远端坐标。
                offsetX *= scale / oldScale;
                offsetY *= scale / oldScale;
                updateImage();
                settleViewport(false);
            }
            requestVirtualMouseAlignment();
            postInvalidateOnAnimation();
        }

        private boolean hasKeyboardViewport() {
            return keyboardTop >= 0;
        }

        void setKeyboardViewport(int covered, boolean imeActive) {
            int height = getHeight();
            boolean imeResized = imeActive && height < viewportHeight;
            int top = isLandscape() && (covered > 0 || imeResized) ? Math.max(0, height - covered) : -1;
            boolean wasActive = hasKeyboardViewport();
            boolean active = top >= 0;
            boolean resized = height != viewportHeight && (!imeActive || height > viewportHeight);
            if (top == keyboardTop && !resized) return;
            if (wasActive != active) {
                stopViewportAnimation();
                cancelGesture();
                forgetLastTap();
                keyboardAnchorY = active ? lastClickY : Float.NaN;
            }
            keyboardTop = top;
            if (!active) keyboardPanX = keyboardPanY = 0f;
            if (resized) resizeViewport(height);
            else updateImage();
            if (wasActive && !active) settleViewport(true, true);
            // 全局布局更新完输入法遮挡和面板尺寸后，再用最终画面坐标对齐热点。
            requestVirtualMouseAlignment();
            postInvalidateOnAnimation();
        }

        void resetViewport() {
            stopViewportAnimation();
            quickViewport = null;
            lastClickY = keyboardAnchorY = Float.NaN;
            keyboardPanX = keyboardPanY = 0f;
            setViewport(1f, 0f, 0f);
        }

        void setViewport(float zoom, float x, float y) {
            this.zoom = zoom;
            offsetX = x;
            offsetY = y;
            updateImage();
            postInvalidateOnAnimation();
        }

        private void updateImage() {
            int w = getWidth();
            int h = viewportHeight;
            if (w == 0 || h == 0 || frameWidth == 0 || frameHeight == 0) {
                image.setEmpty();
                return;
            }
            scale = Math.min((float) w / frameWidth, (float) h / frameHeight) * zoom;
            float imageWidth = scale * frameWidth;
            float imageHeight = scale * frameHeight;
            float left = (w - imageWidth) * 0.5f + offsetX;
            float top = (h - imageHeight) * 0.5f + offsetY;
            if (hasKeyboardViewport()) {
                float anchorY = top + scale * keyboardAnchorY;
                if (anchorY > keyboardTop) {
                    // 把被遮挡的位置移向可见区中部，最多移到画面底边贴住键盘。
                    top += Math.max(keyboardTop * 0.5f - anchorY, keyboardTop - (top + imageHeight));
                }
                left += keyboardPanX;
                top += keyboardPanY;
            }
            image.set(left, top, left + imageWidth, top + imageHeight);
        }

        private void placeImage(float imageX, float imageY, float screenX, float screenY) {
            panViewport(screenX - (image.left + imageX * scale), screenY - (image.top + imageY * scale));
        }

        private void pan(float dx, float dy) {
            if (hasKeyboardViewport()) {
                keyboardPanX += dx;
                keyboardPanY += dy;
            } else {
                offsetX += dx;
                offsetY += dy;
            }
            updateImage();
            postInvalidateOnAnimation();
        }

        private void panViewport(float dx, float dy) {
            if (image.isEmpty()) return;
            stopViewportAnimation();
            if (!hasKeyboardViewport()) {
                // 手势到达边缘即停止，不累计越界位移，也不移动未超出视口的轴。
                float limitX = Math.max(0f, frameWidth * scale - getWidth()) * 0.5f;
                float limitY = Math.max(0f, frameHeight * scale - viewportHeight) * 0.5f;
                dx = clamp(offsetX + dx, -limitX, limitX) - offsetX;
                dy = clamp(offsetY + dy, -limitY, limitY) - offsetY;
            }
            pan(dx, dy);
            requestVirtualMouseAlignment(false);
        }

        private void stopViewportAnimation() {
            if (viewportAnimation != null) {
                viewportAnimation.cancel();
                viewportAnimation = null;
            }
        }

        private void settleViewport(boolean animate) {
            settleViewport(animate, false);
        }

        private void settleViewport(boolean animate, boolean keepCursorVisible) {
            if (image.isEmpty() || hasKeyboardViewport()) return;
            // 原版允许捏合时短暂小于适应比例，手势结束后恢复适应并收回露出的空边。
            boolean fit = zoom <= 1.001f;
            if (fit) zoom = 1f;
            updateImage();
            float limitX = Math.max(0f, frameWidth * scale - getWidth()) * 0.5f;
            float limitY = Math.max(0f, frameHeight * scale - viewportHeight) * 0.5f;
            float targetX = fit ? 0f : clamp(offsetX, -limitX, limitX);
            float targetY = fit ? 0f : clamp(offsetY, -limitY, limitY);
            moveViewportTo(targetX, targetY, animate, keepCursorVisible);
        }

        private void moveViewportTo(float targetX, float targetY, boolean animate, boolean keepCursorVisible) {
            stopViewportAnimation();
            if (!animate || (targetX == offsetX && targetY == offsetY)) {
                offsetX = targetX;
                offsetY = targetY;
                updateImage();
                requestVirtualMouseAlignment(keepCursorVisible);
                postInvalidateOnAnimation();
                return;
            }
            float startX = offsetX;
            float startY = offsetY;
            viewportAnimation = ValueAnimator.ofFloat(0f, 1f);
            viewportAnimation.setDuration(300L);
            viewportAnimation.addUpdateListener(animation -> {
                float progress = (float) animation.getAnimatedValue();
                offsetX = startX + (targetX - startX) * progress;
                offsetY = startY + (targetY - startY) * progress;
                updateImage();
                // 手势收尾只对齐鼠标面板，避免离屏光标把已拖动的画面拉回。
                requestVirtualMouseAlignment(keepCursorVisible);
                postInvalidateOnAnimation();
            });
            viewportAnimation.start();
        }

        private void transform(float previousX, float previousY, float nextX, float nextY,
                               float factor) {
            if (image.isEmpty()) {
                return;
            }
            float pivotX = (previousX - image.left) / scale;
            float pivotY = (previousY - image.top) / scale;
            zoom = clamp(zoom * factor, MIN_GESTURE_ZOOM, MAX_ZOOM);
            updateImage();
            placeImage(pivotX, pivotY, nextX, nextY);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            RemoteFrames.Frame current = image.isEmpty() ? null : frame;
            if (current != null) canvas.drawBitmap(current.bitmap(), null, image, framePaint);
            RemoteFrames.Frame previous = drawnFrame;
            drawnFrame = current;
            if (previous != null && previous != current && previous != frame) {
                // 等这一轮绘制提交新绘制列表后，再把旧位图交回解码线程。
                post(previous::release);
            }
            if (current == null || cursorEmbedded || !controlEnabled || mappingRelative
                    || (!touchpadMode && !mouseInDesktop && !virtualMouse.showsCursor())
                    || !cursorKnown || cursorX < 0 || cursorY < 0
                    || cursorX >= frameWidth || cursorY >= frameHeight) {
                return;
            }
            int save = canvas.save();
            canvas.translate(image.left + cursorX * scale, image.top + cursorY * scale);
            canvas.scale(density, density);
            drawCursor(canvas);
            canvas.restoreToCount(save);
        }

        private void drawCursor(Canvas canvas) {
            Bitmap bitmap = cursorBitmap;
            if (bitmap != null && !bitmap.isRecycled()) {
                int width = bitmap.getWidth();
                int height = bitmap.getHeight();
                // 远端 32px 光标对应 20dp；没有远端 DPI 时按比例缩放并限制长边。
                float factor = Math.min(CURSOR_DP / CURSOR_REFERENCE_PX,
                        CURSOR_MAX_DP / Math.max(width, height));
                float x = -clamp(cursorHotX, 0, width - 1) * factor;
                float y = -clamp(cursorHotY, 0, height - 1) * factor;
                cursorBounds.set(x, y, x + width * factor, y + height * factor);
                canvas.drawBitmap(bitmap, null, cursorBounds, cursorBitmapPaint);
                return;
            }
            if (defaultCursor != null) {
                defaultCursor.setBounds(-10, -9, 10, 11);
                defaultCursor.draw(canvas);
            }
        }

        private void pointAt(float x, float y) {
            lastPhysicalX = lastPhysicalY = Float.NaN;
            if (canSend() && !image.isEmpty()) {
                placeCursor((x - image.left) / scale, (y - image.top) / scale);
            }
        }

        private void moveRelative(float dx, float dy) {
            if (!canSend() || image.isEmpty() || relativeMouseGain == 0f || (dx == 0f && dy == 0f)) {
                return;
            }
            ensureCursor();
            moveWithEdgeFollow(image.left + cursorX * scale + dx * relativeMouseGain,
                    image.top + cursorY * scale + dy * relativeMouseGain);
        }

        private void moveWithEdgeFollow(float x, float y) {
            float viewportRight = getWidth();
            float viewportBottom = getHeight() - pointerBottomInset;
            if (hasKeyboardViewport()) viewportBottom = Math.min(viewportBottom, keyboardTop);
            if (viewportRight <= 0f || viewportBottom <= 0f) return;
            stopViewportAnimation();
            float lastPointerX = image.left + cursorX * scale;
            float lastPointerY = image.top + cursorY * scale;
            float margin = dp(POINTER_EDGE_DP);
            float wantedX = clamp(x, image.left, image.right);
            float wantedY = clamp(y, image.top, image.bottom);
            float insideX = edgePosition(wantedX, lastPointerX, image.left, image.right, viewportRight, margin);
            float insideY = edgePosition(wantedY, lastPointerY, image.top, image.bottom, viewportBottom, margin);
            float shiftX = edgeTranslation(wantedX, insideX, image.left, image.right, viewportRight);
            float shiftY = edgeTranslation(wantedY, insideY, image.top, image.bottom, viewportBottom);
            if (shiftX != 0f || shiftY != 0f) pan(shiftX, shiftY);
            // 用平移后的画面反算远端坐标，光标贴边时仍能拖到被控桌面最后一个像素。
            if (wantedX > insideX) insideX = Math.min(viewportRight, Math.max(insideX, wantedX + shiftX));
            if (wantedX < insideX) insideX = Math.max(0f, Math.min(insideX, wantedX + shiftX));
            if (wantedY > insideY) insideY = Math.min(viewportBottom, Math.max(insideY, wantedY + shiftY));
            if (wantedY < insideY) insideY = Math.max(0f, Math.min(insideY, wantedY + shiftY));
            placeCursor((insideX - image.left) / scale, (insideY - image.top) / scale);
        }

        private float edgePosition(float wanted, float last, float start, float end,
                                   float visibleEnd, float margin) {
            float padding = Math.min(margin, visibleEnd * 0.5f);
            float near = start < -0.5f && last >= padding ? padding : 0f;
            float far = end > visibleEnd + 0.5f && last <= visibleEnd - padding
                    ? visibleEnd - padding : visibleEnd;
            float lower = Math.max(near, start);
            float upper = Math.min(far, end);
            return lower <= upper ? clamp(wanted, lower, upper) : (lower + upper) * 0.5f;
        }

        private float edgeTranslation(float wanted, float pointer, float start, float end, float visibleEnd) {
            if (wanted < pointer && start < 0f) return Math.min(pointer - wanted, -start);
            if (wanted > pointer && end > visibleEnd) return Math.max(pointer - wanted, visibleEnd - end);
            return 0f;
        }

        private void placeCursor(float x, float y) {
            cursorX = clamp(x, 0f, frameWidth - 1f);
            cursorY = clamp(y, 0f, frameHeight - 1f);
            cursorKnown = true;
            sendMove();
            postInvalidateOnAnimation();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (handleTrackpadZoom(event)) return true;
            if (isMouse(event)) {
                return handleMouse(event, hasPointerCapture());
            }
            if (tabletTouchMode && !touchpadMode && canSend()) {
                handleTabletTouch(event);
                return true;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    beginSingle(event);
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    recenterCandidate = false;
                    holdEligible = false;
                    removeCallbacks(hold);
                    forgetLastTap();
                    if (event.getPointerCount() == 2 && (stroke == Stroke.SINGLE
                            || stroke == Stroke.RECENTER || stroke == Stroke.TRANSFORM_TAIL)) {
                        boolean continuePinch = stroke == Stroke.TRANSFORM_TAIL;
                        beginPair(event);
                        if (continuePinch && stroke == Stroke.TWO_PENDING) {
                            stopViewportAnimation();
                            stroke = Stroke.TWO_TRANSFORM;
                        }
                    } else if (event.getPointerCount() == 3 && stroke != Stroke.NONE) {
                        releaseOwner(TOUCH);
                        stopScrollTail();
                        stroke = Stroke.THREE_PAN;
                        lastFocusX = centroid(event, true);
                        lastFocusY = centroid(event, false);
                    } else if (stroke != Stroke.NONE) {
                        stroke = Stroke.IGNORE;
                    }
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (stroke == Stroke.SINGLE) {
                        moveSingle(event);
                    } else if (stroke == Stroke.TWO_PENDING || stroke == Stroke.TWO_SCROLL
                            || stroke == Stroke.TWO_TRANSFORM) {
                        movePair(event);
                    } else if (stroke == Stroke.SCROLL_TAIL) {
                        moveScrollTail(event);
                    } else if (stroke == Stroke.THREE_PAN) {
                        float x = centroid(event, true);
                        float y = centroid(event, false);
                        panViewport(x - lastFocusX, y - lastFocusY);
                        lastFocusX = x;
                        lastFocusY = y;
                    }
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    finishPair(event);
                    break;
                case MotionEvent.ACTION_UP:
                    finishGesture(event);
                    break;
                case MotionEvent.ACTION_CANCEL:
                    settleAfterGesture();
                    cancelGesture();
                    forgetLastTap();
                    break;
                default:
                    break;
            }
            return true;
        }

        private void handleTabletTouch(MotionEvent event) {
            int action = event.getActionMasked();
            int changed = event.getActionIndex();
            if (action == MotionEvent.ACTION_CANCEL) {
                cancelTabletTouch();
                return;
            }
            if (action == MotionEvent.ACTION_DOWN) {
                cancelTabletTouch();
                stopViewportAnimation();
                tabletGestureActive = true;
                if (image.contains(event.getX(), event.getY())) lastClickY = (event.getY() - image.top) / scale;
            }
            if (!tabletGestureActive) return;
            if (action == MotionEvent.ACTION_UP) tabletGestureActive = false;
            boolean updated = tabletPointers.size() != 0;
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                if (tabletPointers.size() < TABLET_CONTACT_LIMIT
                        && image.contains(event.getX(changed), event.getY(changed))) {
                    tabletPointers.put(event.getPointerId(changed), true);
                    updated = true;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                tabletPointers.delete(event.getPointerId(changed));
            } else if (action != MotionEvent.ACTION_MOVE) {
                return;
            }
            if (!updated) return;

            int count = 0;
            for (int i = 0; i < event.getPointerCount(); i++) {
                int id = event.getPointerId(i);
                if (!tabletPointers.get(id)) continue;
                int offset = count * 3;
                tabletContacts[offset] = id;
                tabletContacts[offset + 1] = Math.round(clamp((event.getX(i) - image.left) / scale, 0, frameWidth - 1));
                tabletContacts[offset + 2] = Math.round(clamp((event.getY(i) - image.top) / scale, 0, frameHeight - 1));
                count++;
            }
            actions.tabletTouch(tabletContacts, count, false);
        }

        private void cancelTabletTouch() {
            tabletGestureActive = false;
            if (tabletPointers.size() == 0) return;
            tabletPointers.clear();
            actions.tabletTouch(tabletContacts, 0, true);
        }

        private void beginSingle(MotionEvent event) {
            stopViewportAnimation();
            cancelGesture();
            stroke = Stroke.SINGLE;
            touchButton = primaryButton();
            downTime = event.getEventTime();
            first = event.getPointerId(0);
            downX = lastX = event.getX();
            downY = lastY = event.getY();
            moved = localPan = false;
            tapBlocked = !canSend() || anyButtonFrom(OVERLAY | MOUSE);
            recenterFromBackground = !isLandscape() && !image.contains(downX, downY);
            // 只在画面偏移后识别回中；键盘避让和按键映射继续使用原有手势。
            recenterCandidate = !image.isEmpty() && !hasKeyboardViewport() && !keyMappingMode
                    && !anyButtonFrom(OVERLAY | MOUSE | MAPPING)
                    && (Math.abs(offsetX) > 0.5f || Math.abs(offsetY) > 0.5f)
                    && (isLandscape() || recenterFromBackground);
            holdEligible = !tapBlocked && !(recenterCandidate && recenterFromBackground)
                    && (touchpadMode || image.contains(downX, downY));
            if (holdEligible) {
                postDelayed(hold, Math.max(0L, HOLD_MS - (SystemClock.uptimeMillis() - downTime)));
            }
        }

        private void beginHold() {
            if (stroke != Stroke.SINGLE || !holdEligible || moved || tapBlocked || !canSend()) {
                return;
            }
            if (!touchpadMode) {
                pointAt(downX, downY);
            }
            forgetLastTap();
            recenterCandidate = false;
            holdEligible = false;
            tapBlocked = true;
            setButton(touchButton, TOUCH, true);
        }

        void blockTapForMouseKey() {
            if (stroke != Stroke.NONE) {
                tapBlocked = true;
                holdEligible = pairTapAllowed = localPan = recenterCandidate = false;
                if (stroke == Stroke.RECENTER) stroke = Stroke.IGNORE;
                removeCallbacks(hold);
            }
        }

        private void moveSingle(MotionEvent event) {
            int index = event.findPointerIndex(first);
            if (index < 0) {
                return;
            }
            float x = event.getX(index);
            float y = event.getY(index);
            if (holdEligible && displacement(x - downX, y - downY) > slop * 0.5f) {
                holdEligible = false;
                removeCallbacks(hold);
            }
            boolean buttonHeld = anyButtonFrom(TOUCH | OVERLAY | MOUSE);
            if (recenterCandidate && !moved && (buttonHeld || displacement(x - downX, y - downY) > slop)) {
                recenterCandidate = false;
                float dx = x - downX;
                float dy = y - downY;
                if (!buttonHeld && (recenterFromBackground || dx > Math.abs(dy) * 1.5f)) {
                    // 先保留整段单指滑动，避免回中手势误发远端鼠标拖拽。
                    stroke = Stroke.RECENTER;
                    tapBlocked = true;
                    holdEligible = false;
                    removeCallbacks(hold);
                    forgetLastTap();
                    return;
                }
            }
            if (!moved && (buttonHeld || displacement(x - downX, y - downY) > slop)) {
                moved = true;
                forgetLastTap();
                // 键盘打开时单指拖动画面，按住鼠标键或长按可以继续拖动远端对象。
                localPan = !buttonHeld && (hasKeyboardViewport()
                        || (zoom > 1f && (!touchpadMode || !canSend())));
                if (!localPan && !touchpadMode && !buttonHeld && !tapBlocked && canSend()
                        && image.contains(downX, downY)) {
                    pointAt(downX, downY);
                    setButton(touchButton, TOUCH, true);
                }
            }
            if (!moved) {
                return;
            }
            if (localPan && !buttonHeld) {
                panViewport(x - lastX, y - lastY);
            } else if (touchpadMode) {
                moveRelative(x - lastX, y - lastY);
            } else if (buttonHeld || anyButtonFrom(TOUCH) || image.contains(downX, downY)) {
                pointAt(x, y);
            }
            lastX = x;
            lastY = y;
        }

        private void beginPair(MotionEvent event) {
            second = event.getPointerId(event.getActionIndex());
            int i = event.findPointerIndex(first);
            int j = event.findPointerIndex(second);
            if (i < 0 || j < 0) {
                releaseOwner(TOUCH);
                stroke = Stroke.IGNORE;
                return;
            }
            stroke = Stroke.TWO_PENDING;
            pairTapAllowed = !anyButtonFrom(OVERLAY | MOUSE);
            pairStartedDuringPointerMove = touchpadMode && (moved || anyButtonFrom(TOUCH));
            pairTime = event.getEventTime();
            pairFirstX = lastX = event.getX(i);
            pairFirstY = lastY = event.getY(i);
            pairSecondX = lastSecondX = event.getX(j);
            pairSecondY = lastSecondY = event.getY(j);
            lastFocusX = (lastX + lastSecondX) * 0.5f;
            lastFocusY = (lastY + lastSecondY) * 0.5f;
            lastSpan = initialSpan = span(event, i, j);
            scrollCarryX = scrollCarryY = 0f;
        }

        private void movePair(MotionEvent event) {
            int i = event.findPointerIndex(first);
            int j = event.findPointerIndex(second);
            if (i < 0 || j < 0) {
                return;
            }
            float ax = event.getX(i);
            float ay = event.getY(i);
            float bx = event.getX(j);
            float by = event.getY(j);
            float x = (ax + bx) * 0.5f;
            float y = (ay + by) * 0.5f;
            float distance = span(event, i, j);
            if (stroke == Stroke.TWO_PENDING) {
                float dx1 = ax - pairFirstX;
                float dy1 = ay - pairFirstY;
                float dx2 = bx - pairSecondX;
                float dy2 = by - pairSecondY;
                double length1 = Math.hypot(dx1, dy1);
                double length2 = Math.hypot(dx2, dy2);
                if (pairStartedDuringPointerMove && pairTapAllowed
                        && event.getEventTime() - pairTime < TAP_MS && length2 < dp(1)) {
                    moveRelative(ax - lastX, ay - lastY);
                    lastX = ax;
                    lastY = ay;
                    lastFocusX = x;
                    lastFocusY = y;
                    lastSpan = distance;
                    return;
                }
                if (Math.max(length1, length2) <= slop) {
                    return;
                }
                // 方向夹角约 60° 以内视为同向；单指作支点时等待足够的距离变化。
                boolean bothMoved = Math.min(length1, length2) >= dp(1);
                boolean parallel = bothMoved && dx1 * dx2 + dy1 * dy2 >= 0.5 * length1 * length2;
                if (!bothMoved && Math.abs(distance - lastSpan) <= slop) {
                    return;
                }
                releaseOwner(TOUCH);
                float travel = displacement(x - lastFocusX, y - lastFocusY);
                boolean changingSpan = Math.abs(distance - initialSpan) > Math.max(dp(8), travel * 0.28f);
                if (parallel && !changingSpan && canSend() && (touchpadMode || image.contains(x, y))) {
                    stroke = Stroke.TWO_SCROLL;
                    if (touchpadMode) {
                        ensureCursor();
                        sendMove();
                    } else {
                        pointAt(x, y);
                    }
                } else {
                    stroke = Stroke.TWO_TRANSFORM;
                }
            }
            if (stroke == Stroke.TWO_TRANSFORM) {
                float dx = ax - lastX;
                float dy = ay - lastY;
                float sameX = dx * (bx - lastSecondX);
                float sameY = dy * (by - lastSecondY);
                // 缩放已经开始时，两根手指同向移动带动画面，间距变化围绕当前中心缩放。
                if (sameX >= 0f && sameY >= 0f && sameX + sameY > 0f) panViewport(dx, dy);
                if ((mappingZoom || quickViewport != null) && lastSpan > 1f && distance > 1f) {
                    transform(x, y, x, y, distance / lastSpan);
                }
            } else {
                float dx1 = ax - lastX;
                float dy1 = ay - lastY;
                float dx2 = bx - lastSecondX;
                float dy2 = by - lastSecondY;
                if (Math.hypot(dx1, dy1) >= Math.hypot(dx2, dy2)) {
                    scrollGesture(dx1, dy1);
                } else {
                    scrollGesture(dx2, dy2);
                }
            }
            lastX = ax;
            lastY = ay;
            lastSecondX = bx;
            lastSecondY = by;
            lastFocusX = x;
            lastFocusY = y;
            lastSpan = distance;
        }

        private void scrollGesture(float dx, float dy) {
            if (!canSend()) {
                return;
            }
            if (Math.abs(dx) > Math.abs(dy)) {
                scrollCarryX += dx / dp(SCROLL_STEP_DP);
                int steps = (int) scrollCarryX;
                if (steps != 0) {
                    scrollCarryX -= steps;
                    actions.wheel(steps, 0);
                }
            } else {
                scrollCarryY += dy / dp(SCROLL_STEP_DP);
                int steps = (int) scrollCarryY;
                if (steps != 0) {
                    scrollCarryY -= steps;
                    actions.wheel(0, steps);
                }
            }
        }

        private void finishPair(MotionEvent event) {
            if (stroke == Stroke.NONE) {
                return;
            }
            settleAfterGesture();
            if (event.getPointerCount() != 2) {
                stroke = Stroke.IGNORE;
                return;
            }
            if (stroke == Stroke.TWO_PENDING && isPairTap(event)) {
                releaseOwner(TOUCH);
                if (!touchpadMode) {
                    pointAt(downX, downY);
                }
                click(RIGHT);
            }
            int remaining = 1 - event.getActionIndex();
            if (stroke == Stroke.TWO_TRANSFORM) {
                stroke = Stroke.TRANSFORM_TAIL;
            } else if (stroke == Stroke.TWO_SCROLL) {
                stroke = Stroke.SCROLL_TAIL;
                scrollTail = VelocityTracker.obtain();
                scrollTail.addMovement(event);
            } else if (stroke == Stroke.TWO_PENDING && touchpadMode) {
                // 拖拽只由最初按住的手指拥有，抬起主指时不把按键转交给另一指。
                if (event.getPointerId(event.getActionIndex()) == first) {
                    releaseOwner(TOUCH);
                }
                stroke = Stroke.SINGLE;
                tapBlocked = moved = true;
            } else {
                stroke = Stroke.IGNORE;
            }
            first = event.getPointerId(remaining);
            second = -1;
            lastX = event.getX(remaining);
            lastY = event.getY(remaining);
        }

        private boolean isPairTap(MotionEvent event) {
            if (!pairTapAllowed || !canSend() || anyButtonFrom(OVERLAY | MOUSE)
                    || event.getEventTime() - pairTime >= TAP_MS) {
                return false;
            }
            int i = event.findPointerIndex(first);
            int j = event.findPointerIndex(second);
            if (i < 0 || j < 0) {
                return false;
            }
            float secondTravel = displacement(event.getX(j) - pairSecondX, event.getY(j) - pairSecondY);
            if (!touchpadMode) {
                return !moved && !anyButtonFrom(TOUCH) && image.contains(downX, downY)
                        && displacement(event.getX(i) - downX, event.getY(i) - downY) <= slop * 0.5f
                        && secondTravel <= slop * 0.5f;
            }
            if (pairStartedDuringPointerMove) {
                return event.getActionIndex() == j && secondTravel <= slop;
            }
            return event.getEventTime() - downTime < TAP_MS && secondTravel <= slop
                    && displacement(event.getX(i) - pairFirstX, event.getY(i) - pairFirstY) <= slop;
        }

        private void moveScrollTail(MotionEvent event) {
            int index = event.findPointerIndex(first);
            if (index < 0 || scrollTail == null) {
                return;
            }
            scrollTail.addMovement(event);
            scrollTail.computeCurrentVelocity(1000);
            float x = event.getX(index);
            float y = event.getY(index);
            if (displacement(scrollTail.getXVelocity(first), scrollTail.getYVelocity(first)) >= 50f) {
                scrollGesture(x - lastX, y - lastY);
            }
            lastX = x;
            lastY = y;
        }

        private void stopScrollTail() {
            if (scrollTail != null) {
                scrollTail.recycle();
                scrollTail = null;
            }
        }

        private void finishGesture(MotionEvent event) {
            if (stroke == Stroke.RECENTER) {
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (displacement(dx, dy) >= Math.max(dp(RECENTER_SWIPE_DP), slop * 2f)
                        && (recenterFromBackground || dx > Math.abs(dy) * 1.5f)
                        && !anyButtonFrom(TOUCH | OVERLAY | MOUSE | MAPPING)) {
                    // 停止贴边续移，只对齐鼠标面板，保留当前缩放和远端光标坐标。
                    virtualMouse.resetInput();
                    virtualMouseAlignmentMayPan = false;
                    moveViewportTo(0f, 0f, true, false);
                }
            } else if (stroke == Stroke.SINGLE) {
                if (anyButtonFrom(TOUCH)) {
                    if (touchpadMode) {
                        moveRelative(event.getX() - lastX, event.getY() - lastY);
                    } else {
                        pointAt(event.getX(), event.getY());
                    }
                } else if (!tapBlocked && !moved && canSend()
                        && displacement(event.getX() - downX, event.getY() - downY) <= slop
                        && (touchpadMode || image.contains(downX, downY))) {
                    long elapsed = event.getEventTime() - downTime;
                    if (elapsed < TAP_MS) {
                        if (!touchpadMode) {
                            boolean repeat = lastTapTime >= 0 && event.getEventTime() - lastTapTime < TAP_MS
                                    && displacement(downX - lastTapX, downY - lastTapY) <= slop;
                            if (!repeat) {
                                lastTapX = downX;
                                lastTapY = downY;
                            }
                            pointAt(lastTapX, lastTapY);
                            lastTapTime = event.getEventTime();
                        }
                        click(touchButton);
                    } else if (holdEligible) {
                        beginHold();
                    }
                }
            }
            settleAfterGesture();
            cancelGesture();
        }

        private void settleAfterGesture() {
            if (stroke == Stroke.TWO_TRANSFORM || stroke == Stroke.THREE_PAN
                    || (stroke == Stroke.SINGLE && localPan && moved)) settleViewport(true);
        }

        void forgetLastTap() {
            lastTapTime = -1;
        }

        void cancelGesture() {
            cancelTouchGesture();
            removeCallbacks(finishTrackpadZoom);
        }

        void cancelTouchGesture() {
            cancelTabletTouch();
            removeCallbacks(hold);
            releaseOwner(TOUCH);
            stopScrollTail();
            first = second = -1;
            holdEligible = pairTapAllowed = recenterCandidate = recenterFromBackground = false;
            stroke = Stroke.NONE;
            scrollCarryX = scrollCarryY = 0f;
        }

        void updatePointerCapture(boolean takeFocus) {
            if (!immersiveMouse || !canSend() || !isAttachedToWindow() || !hasWindowFocus() || !isShown()) {
                if (hasPointerCapture()) {
                    releasePointerCapture();
                }
                return;
            }
            if (takeFocus && !hasFocus()) {
                requestFocus();
            }
            if (hasFocus() && !hasPointerCapture()) {
                requestPointerCapture();
            }
        }

        @Override
        protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            if (gainFocus) {
                updatePointerCapture(false);
            } else {
                resetPhysicalMouse();
                if (hasPointerCapture()) {
                    releasePointerCapture();
                }
            }
        }

        @Override
        public void onPointerCaptureChange(boolean captured) {
            super.onPointerCaptureChange(captured);
            if (captured && (!immersiveMouse || !canSend() || !hasWindowFocus() || !hasFocus())) {
                releasePointerCapture();
            }
            if (!captured) {
                resetPhysicalMouse();
            }
        }

        @Override
        public boolean onCapturedPointerEvent(MotionEvent event) {
            return handleTrackpadZoom(event) || !immersiveMouse || handleMouse(event, true);
        }

        @Override
        public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
            if (canSend() && (hasPointerCapture()
                    || image.contains(event.getX(pointerIndex), event.getY(pointerIndex)))) {
                return PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL);
            }
            return super.onResolvePointerIcon(event, pointerIndex);
        }

        @Override
        public boolean onHoverEvent(MotionEvent event) {
            if (isMouse(event)) {
                if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT && !hasPointerCapture()) {
                    if (!anyButtonFrom(MOUSE)) {
                        showMouseCursor(false);
                        lastPhysicalX = lastPhysicalY = Float.NaN;
                    }
                    return true;
                }
                return handleMouse(event, hasPointerCapture());
            }
            return super.onHoverEvent(event);
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent event) {
            if (handleTrackpadZoom(event)) return true;
            if (isMouse(event)) {
                return handleMouse(event, hasPointerCapture());
            }
            return super.onGenericMotionEvent(event);
        }

        private boolean handleTrackpadZoom(MotionEvent event) {
            if (Build.VERSION.SDK_INT < 34 || event.getPointerCount() == 0 || image.isEmpty()) return false;
            int axis = MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR;
            float factor = 1f;
            boolean pinching = false;
            for (int i = 0; i <= event.getHistorySize(); i++) {
                float sample = i == event.getHistorySize() ? event.getAxisValue(axis)
                        : event.getHistoricalAxisValue(axis, 0, i);
                if (sample > 0f && Float.isFinite(sample)) {
                    factor *= sample;
                    pinching = true;
                }
            }
            if (!pinching || !Float.isFinite(factor) || factor <= 0f) return false;
            stopViewportAnimation();
            float x = cursorKnown ? clamp(image.left + cursorX * scale, 0f, getWidth()) : getWidth() * 0.5f;
            float y = cursorKnown ? clamp(image.top + cursorY * scale, 0f, getHeight()) : getHeight() * 0.5f;
            transform(x, y, x, y, factor);
            removeCallbacks(finishTrackpadZoom);
            postDelayed(finishTrackpadZoom, 150L);
            return true;
        }

        private boolean handleMouse(MotionEvent event, boolean captured) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_CANCEL || !canSend()) {
                resetPhysicalMouse();
                return true;
            }
            boolean hit = captured || image.contains(event.getX(), event.getY());
            boolean ownsButton = anyButtonFrom(MOUSE);
            showMouseCursor(hit || ownsButton);
            if (captured) {
                // 捕获后 X/Y 是相对位移，合并系统批量交付的历史移动。
                if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
                    float dx = event.getX();
                    float dy = event.getY();
                    for (int i = 0; i < event.getHistorySize(); i++) {
                        dx += event.getHistoricalX(i);
                        dy += event.getHistoricalY(i);
                    }
                    moveRelative(dx, dy);
                }
                ensureCursor();
            } else if (hit || ownsButton) {
                float x = event.getX();
                float y = event.getY();
                if (x != lastPhysicalX || y != lastPhysicalY) {
                    ensureCursor();
                    moveWithEdgeFollow(x, y);
                    lastPhysicalX = x;
                    lastPhysicalY = y;
                }
            }
            if (action == MotionEvent.ACTION_SCROLL && hit) {
                mouseWheelX -= event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                mouseWheelY += event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                int x = (int) mouseWheelX;
                int y = (int) mouseWheelY;
                if (x != 0 || y != 0) {
                    mouseWheelX -= x;
                    mouseWheelY -= y;
                    sendMove();
                    actions.wheel(x, y);
                }
            } else if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE
                    || action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
                int state = event.getButtonState() & PHYSICAL_BUTTONS;
                if (action == MotionEvent.ACTION_DOWN) {
                    if (state == 0) {
                        state = MotionEvent.BUTTON_PRIMARY;
                    }
                    suppressedMouseButtons &= ~state;
                } else if (action == MotionEvent.ACTION_BUTTON_PRESS) {
                    suppressedMouseButtons &= ~event.getActionButton();
                    state |= event.getActionButton() & PHYSICAL_BUTTONS;
                } else if (action == MotionEvent.ACTION_BUTTON_RELEASE) {
                    state &= ~event.getActionButton();
                }
                physicalState = state;
                suppressedMouseButtons &= state;
                int active = state & ~suppressedMouseButtons;
                syncMouseButton(primaryButton(), MOUSE_LEFT, active, MotionEvent.BUTTON_PRIMARY, hit);
                syncMouseButton(RIGHT, MOUSE_RIGHT, active, MotionEvent.BUTTON_SECONDARY, hit);
                syncMouseButton(MIDDLE, MOUSE_MIDDLE, active, MotionEvent.BUTTON_TERTIARY, hit);
                if (!ownsButton && anyButtonFrom(MOUSE)) {
                    blockTapForMouseKey();
                    forgetLastTap();
                }
                showMouseCursor(hit || anyButtonFrom(MOUSE));
                if (hit && !captured && (action == MotionEvent.ACTION_HOVER_MOVE
                        || action == MotionEvent.ACTION_DOWN)) {
                    updatePointerCapture(true);
                }
            }
            return true;
        }

        private void syncMouseButton(int button, int owner, int state, int mask, boolean hit) {
            boolean ownsButton = (buttonOwners[button] & owner) != 0;
            setButton(button, owner, (state & mask) != 0 && (hit || ownsButton));
        }

        void suppressPrimaryUntilReleased() {
            suppressedMouseButtons |= physicalState & MotionEvent.BUTTON_PRIMARY;
        }

        void resetPhysicalMouse() {
            suppressedMouseButtons |= physicalState;
            releaseOwner(MOUSE);
            mouseWheelX = mouseWheelY = 0f;
            lastPhysicalX = lastPhysicalY = Float.NaN;
            showMouseCursor(false);
        }

        private void showMouseCursor(boolean visible) {
            if (mouseInDesktop != visible) {
                mouseInDesktop = visible;
                postInvalidateOnAnimation();
            }
        }
    }

    private static TextView text(Context context, float size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        return view;
    }

    static boolean isMouse(MotionEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
                || (event.getPointerCount() > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE);
    }

    private static float displacement(float x, float y) {
        return Math.max(Math.abs(x), Math.abs(y));
    }

    private static float span(MotionEvent event, int first, int second) {
        return (float) Math.hypot(event.getX(first) - event.getX(second),
                event.getY(first) - event.getY(second));
    }

    private static float centroid(MotionEvent event, boolean horizontal) {
        float sum = 0f;
        int count = event.getPointerCount();
        for (int i = 0; i < count; i++) {
            sum += horizontal ? event.getX(i) : event.getY(i);
        }
        return sum / count;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private static GradientDrawable shape(int color, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }
}
