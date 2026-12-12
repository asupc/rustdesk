package com.uurustdesk;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.uurustdesk.RemoteOperationsView.RemoteOperationIcon;

import org.json.JSONObject;

import java.util.Objects;

/** 远控界面的固定工具栏及操作入口。 */
public final class RemoteControls extends FrameLayout {
    public interface Actions {
        void keyboard();
        void showKeyboardManager();
        View createGamepadPage();
        String currentKeyMappingPlan();
        void operationsChanged(boolean showing);
        void rotateScreen();
        void showDesktop();
        void showWindows();
        void resetViewport();
        void chooseDisplay();
        /** 左滑或上滑为 +1，右滑或下滑为 -1。 */
        void cycleDisplay(int direction);
        void setTouchpadMode(boolean enabled);
        void setMouseButtonsMode(int mode);
        void setVirtualMouseVisible(boolean visible);
        void setImmersiveMouse(boolean enabled);
        void setRightMouseMode(boolean held);
        void lockRemoteScreen();
        void openTaskManager();
        void sendSecureAttention();
        void disconnect();

        /** 打开会话选项或执行命令。开关键由宿主执行反转，并返回实际状态。 */
        void sessionAction(String action);

        /** 返回当前帧率、画质模式以及被控端可接受的设置范围。 */
        JSONObject displaySettings();

        /** 应用显示设置，数值码率使用 kbps。 */
        void setDisplaySetting(String action, String value, int number);

        /** 返回开关键对应的当前实际状态。 */
        boolean isSessionOptionEnabled(String action);

        /** 仅对当前设备、权限和会话均支持的操作返回 true。 */
        boolean isSessionActionAvailable(String action);
    }

    private final RemoteOperationsView operations;
    private final Toolbar toolbar;
    private final View windowsButton;
    private final View desktopButton;
    private final View keyboardButton;
    private final View operationButton;
    private final View mappingHandle;
    private boolean toolbarHidden;
    private boolean operationsShowing;
    private boolean controlEnabled;
    private boolean sessionReady;
    private boolean readinessManaged;
    private boolean keyboardVisible;
    private boolean displayAvailable;
    private boolean windowsActionsAvailable = true;
    private boolean touchpadMode;
    private boolean mouseButtonsVisible;
    private boolean virtualMouseVisible;
    private boolean immersiveMouse;
    private int leftInset;
    private int rightInset;
    private int bottomInset;
    private boolean landscape;

    public RemoteControls(Context context, Actions actions) {
        super(context);
        Objects.requireNonNull(actions, "actions");
        setMotionEventSplittingEnabled(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        operations = new RemoteOperationsView(context, this, actions);
        addView(operations, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.RIGHT));

        toolbar = new Toolbar(context, actions);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setClickable(true);
        toolbar.setBackgroundColor(0xB2000000);
        addView(toolbar, new LayoutParams(LayoutParams.MATCH_PARENT, dp(60), Gravity.BOTTOM));

        windowsButton = addButton(RemoteOperationIcon.SHOW_WINDOWS, "展示所有窗口", () -> runAndClose(actions::showWindows));
        desktopButton = addButton(RemoteOperationIcon.DESKTOP, "显示桌面", () -> runAndClose(actions::showDesktop));
        keyboardButton = addButton(RemoteOperationIcon.KEYBOARD, "键盘", () -> runAndClose(actions::keyboard));
        operationButton = addButton(RemoteOperationIcon.OPERATIONS, "操作", () -> {
            if (operations.isOpen()) dismissOperations();
            else operations.open();
            updateVisibility();
        });
        mappingHandle = operations.tile(RemoteOperationIcon.OPERATIONS, "操作", true, () -> {
            operations.open();
            updateVisibility();
        });
        addView(mappingHandle, new LayoutParams(dp(44), dp(42), Gravity.TOP | Gravity.RIGHT));
        updateVisibility();
    }

    void setToolbarHidden(boolean hidden) {
        if (toolbarHidden == hidden) return;
        toolbarHidden = hidden;
        updateVisibility();
        requestLayout();
    }

    boolean operationsOpen() { return operations.isOpen(); }

    private View addButton(RemoteOperationIcon icon, String title, Runnable click) {
        View button = operations.tile(icon, title, true, click);
        toolbar.addView(button, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        return button;
    }

    /** 画面是否可见和输入权限分开，便于仅观看会话保留操作入口。 */
    public void setSessionReady(boolean ready) {
        readinessManaged = true;
        sessionReady = ready;
        if (!ready) dismissOperations();
        updateVisibility();
    }

    public void setControlEnabled(boolean enabled) {
        if (!readinessManaged && enabled) sessionReady = true;
        if (controlEnabled == enabled) {
            updateVisibility();
            return;
        }
        controlEnabled = enabled;
        refreshSessionActions();
    }

    public void setDisplayAvailable(boolean available) {
        if (displayAvailable == available) return;
        displayAvailable = available;
        refreshSessionActions();
    }

    public void setWindowsActionsAvailable(boolean available) {
        if (windowsActionsAvailable == available) return;
        windowsActionsAvailable = available;
        operations.onWindowsActionsChanged(available);
        refreshSessionActions();
    }

    public void setTouchpadMode(boolean enabled) {
        if (touchpadMode == enabled) return;
        touchpadMode = enabled;
        operations.updateInputOptions();
    }

    public void setMouseButtonsMode(int mode) {
        if (mode < 0 || mode > 2) return;
        boolean visible = mode != 0;
        if (mouseButtonsVisible == visible) return;
        mouseButtonsVisible = visible;
        operations.updateInputOptions();
    }

    public void setVirtualMouseVisible(boolean visible) {
        if (virtualMouseVisible == visible) return;
        virtualMouseVisible = visible;
        operations.updateInputOptions();
    }

    public void setImmersiveMouse(boolean enabled) {
        if (immersiveMouse == enabled) return;
        immersiveMouse = enabled;
        refreshSessionActions();
    }

    public void setKeyboardVisible(boolean visible) {
        if (keyboardVisible == visible) return;
        keyboardVisible = visible;
        if (visible) dismissOperations();
        updateVisibility();
    }

    /** 远端权限或选项状态变化后调用，保留当前页及滚动位置。 */
    public void refreshSessionActions() {
        if (operations.isOpen()) operations.refresh();
        updateVisibility();
    }

    public void setConnectionStats(String transport, String speed, String fps, String delay, String codec) {
        operations.setConnectionStats(transport, speed, fps, delay, codec);
    }

    /** 返回可见底栏实际占用的布局高度，单位为像素。 */
    public int getVisibleToolbarHeight() {
        return toolbar.isShown() && !landscape ? toolbar.getHeight() : 0;
    }

    /** 返回横屏时可见工具栏和操作面板的总宽度，单位为像素。 */
    int getMeasuredSideControlsWidth() {
        if (!landscape) return 0;
        int toolbarWidth = toolbar.getVisibility() == VISIBLE ? toolbar.getMeasuredWidth() : 0;
        int panelWidth = operations.getVisibility() == VISIBLE ? operations.getMeasuredWidth() : 0;
        return toolbarWidth + panelWidth;
    }

    public boolean closePanel() {
        if (!operations.isOpen()) return false;
        operations.back();
        updateVisibility();
        return true;
    }

    boolean canControl() { return controlEnabled; }
    boolean hasMultipleDisplays() { return displayAvailable; }
    boolean hasWindowsActions() { return windowsActionsAvailable; }
    boolean isTouchpadMode() { return touchpadMode; }
    boolean areMouseButtonsVisible() { return mouseButtonsVisible; }
    boolean isVirtualMouseVisible() { return virtualMouseVisible; }
    boolean isImmersiveMouse() { return immersiveMouse; }

    void runAndClose(Runnable action) {
        dismissOperations();
        action.run();
    }

    void dismissOperations() {
        operations.dismiss();
        updateVisibility();
    }

    private void updateVisibility() {
        boolean open = operations.isOpen();
        toolbar.setVisibility(sessionReady && !keyboardVisible && (!toolbarHidden || open) ? VISIBLE : GONE);
        mappingHandle.setVisibility(sessionReady && !keyboardVisible && toolbarHidden && !open ? VISIBLE : GONE);
        operationButton.setSelected(open);
        if (operationsShowing != open) {
            operationsShowing = open;
            toolbar.actions.operationsChanged(open);
        }
        for (View view : new View[]{windowsButton, desktopButton, keyboardButton}) {
            view.setEnabled(controlEnabled);
        }
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        leftInset = rightInset = bottomInset = 0;
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.view.DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                leftInset = cutout.getSafeInsetLeft();
                rightInset = cutout.getSafeInsetRight();
                bottomInset = cutout.getSafeInsetBottom();
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            bottomInset = Math.max(bottomInset,
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom);
        } else {
            bottomInset = Math.max(bottomInset, insets.getSystemWindowInsetBottom());
        }
        requestLayout();
        return insets;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        boolean wide = width > height;
        if (wide != landscape) {
            landscape = wide;
            arrangeButtons(wide);
        }
        LayoutParams toolbarParams = (LayoutParams) toolbar.getLayoutParams();
        int rightCutout = Math.max(0, rightInset - dp(18));
        boolean tablet = getResources().getConfiguration().smallestScreenWidthDp >= 600;
        toolbarParams.width = wide ? dp(tablet ? 64 : 72) + rightCutout : LayoutParams.MATCH_PARENT;
        toolbarParams.height = wide ? LayoutParams.MATCH_PARENT : dp(60) + bottomInset;
        toolbarParams.gravity = wide ? Gravity.RIGHT | Gravity.TOP : Gravity.BOTTOM;
        toolbar.setPadding(wide ? 0 : leftInset, 0, wide ? rightCutout : rightInset, bottomInset);

        LayoutParams handleParams = (LayoutParams) mappingHandle.getLayoutParams();
        handleParams.rightMargin = rightInset + dp(6);
        handleParams.topMargin = dp(8);
        LayoutParams panelParams = (LayoutParams) operations.getLayoutParams();
        int roomBeforeToolbar = Math.max(0, width - (wide ? toolbarParams.width : rightInset) - leftInset);
        int roomAboveToolbar = Math.max(0, height - (wide ? bottomInset : toolbarParams.height));
        int preferredPanelWidth = tablet ? dp(340) : Math.max(dp(274), (int) (roomBeforeToolbar * 0.34f));
        // 操作面板展开时，为桌面保留工具栏之外至少一半的空间。
        panelParams.width = wide ? Math.min(roomBeforeToolbar / 2, preferredPanelWidth) : roomBeforeToolbar;
        panelParams.height = wide ? roomAboveToolbar : (int) (roomAboveToolbar * (tablet ? 0.42f : 0.38f));
        panelParams.bottomMargin = wide ? bottomInset : toolbarParams.height;
        panelParams.rightMargin = wide ? toolbarParams.width : rightInset;
        super.onMeasure(widthSpec, heightSpec);
    }

    private void arrangeButtons(boolean vertical) {
        toolbar.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        View[] buttons = vertical ? new View[]{operationButton, keyboardButton, desktopButton, windowsButton}
                : new View[]{windowsButton, desktopButton, keyboardButton, operationButton};
        toolbar.removeAllViews();
        for (View button : buttons) {
            toolbar.addView(button, vertical
                    ? new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
                    : new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        }
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class Toolbar extends LinearLayout {
        private final Actions actions;
        private final int touchSlop;
        private float startX;
        private float startY;
        private boolean swiping;

        Toolbar(Context context, Actions actions) {
            super(context);
            this.actions = actions;
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    startX = event.getX();
                    startY = event.getY();
                    swiping = false;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dx = Math.abs(event.getX() - startX);
                    float dy = Math.abs(event.getY() - startY);
                    boolean dragged = landscape ? dy > touchSlop && dy > dx : dx > touchSlop && dx > dy;
                    if (displayAvailable && !operations.isOpen() && dragged) {
                        swiping = true;
                        return true;
                    }
                }
            }
            return super.onInterceptTouchEvent(event);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!swiping) return super.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                float delta = landscape ? event.getY() - startY : event.getX() - startX;
                swiping = false;
                if (Math.abs(delta) >= dp(36)) actions.cycleDisplay(delta < 0 ? 1 : -1);
            } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                swiping = false;
            }
            return true;
        }
    }
}
