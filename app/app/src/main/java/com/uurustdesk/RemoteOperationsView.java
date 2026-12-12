package com.uurustdesk;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.EnumMap;

/** 操作总菜单和会话设置子页。会话状态由宿主提供。 */
final class RemoteOperationsView extends LinearLayout {
    private enum Page {
        OPERATIONS("操作"), DISPLAY("显示"), SAFETY("安全"), DEVICES("外设"),
        MORE("更多"), WINDOWS("系统快捷操作"), ADVANCED("高级选项"),
        NETWORK("网络状态"), GUIDE("操控指南"), MOUSE("鼠标"),
        PICTURE_IN_PICTURE("小窗模式"), PRIVACY("被控端防窥模式"), GAMEPAD("手柄");

        final String title;

        Page(String title) {
            this.title = title;
        }
    }

    private static final int BACKGROUND = 0xE6242429;
    private static final int CARD = 0xE5626269;
    private static final int PRESS = 0xF231353C;
    private static final int SECONDARY = 0xB3FFFFFF;
    private static final int MUTED = 0x80FFFFFF;
    private static final int ACCENT = 0xFF3A7BFC;
    private static final int HIGHLIGHT = 0x33FFFFFF;

    private final RemoteControls controls;
    private final RemoteControls.Actions actions;
    private final LinearLayout header;
    private final TextView headerTitle;
    private final ScrollView scroll;
    private final LinearLayout content;
    private final ArrayDeque<Page> stack = new ArrayDeque<>();
    private final EnumMap<Page, Integer> scrollPositions = new EnumMap<>(Page.class);
    private final TextView[] networkValues = new TextView[5];
    private String[] connectionStats = new String[5];
    private boolean pipInQuickBar = true;
    private int renderVersion;
    private int quickViewportWidth;
    private final FrameLayout[] inputTabs = new FrameLayout[2];
    private final View[] inputTabMarkers = new View[2];
    private LinearLayout touchOptions;
    private LinearLayout pointerOptions;
    private InputToggle tabletToggle;
    private InputToggle virtualMouseToggle;
    private InputToggle mouseButtonsToggle;
    private RemoteDisplaySettingsView pictureSettings;

    RemoteOperationsView(Context context, RemoteControls controls, RemoteControls.Actions actions) {
        super(context);
        this.controls = controls;
        this.actions = actions;
        setOrientation(VERTICAL);
        setBackground(shape(BACKGROUND, 0));
        setClickable(true);
        setVisibility(GONE);

        header = horizontal();
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, dp(36)));
        ImageView back = icon(RemoteOperationIcon.CHEVRON);
        back.setRotation(180f);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setContentDescription("返回");
        back.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        back.setBackground(ripple(0, 4));
        bind(back, true, controls::closePanel);
        header.addView(back, new LayoutParams(dp(36), LayoutParams.MATCH_PARENT));
        headerTitle = text("", 12, Color.WHITE);
        headerTitle.setTypeface(null, Typeface.BOLD);
        headerTitle.setGravity(Gravity.CENTER);
        header.addView(headerTitle, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        header.addView(new View(context), new LayoutParams(dp(36), LayoutParams.MATCH_PARENT));

        scroll = new ScrollView(context);
        scroll.setFillViewport(false);
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        content = vertical();
        content.setPadding(dp(16), dp(2), dp(16), dp(40));
        scroll.addView(content, new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    boolean isOpen() {
        return !stack.isEmpty();
    }

    void open() {
        if (isOpen()) return;
        stack.push(Page.OPERATIONS);
        setVisibility(VISIBLE);
        render(0);
    }

    void dismiss() {
        stack.clear();
        scrollPositions.clear();
        clearNetworkViews();
        setVisibility(GONE);
    }

    void back() {
        if (stack.size() <= 1) {
            dismiss();
            return;
        }
        scrollPositions.remove(stack.pop());
        render(scrollPositions.getOrDefault(stack.peek(), 0));
    }

    void refresh() {
        if (pictureSettings != null && pictureSettings.isAdjustingBitrate()) return;
        if (isOpen()) render(scroll.getScrollY());
    }

    void onWindowsActionsChanged(boolean available) {
        if (!available && stack.peek() == Page.WINDOWS) back();
    }

    void setConnectionStats(String transport, String speed, String fps, String delay, String codec) {
        connectionStats = new String[]{transport, speed, fps, delay, codec};
        for (int i = 0; i < networkValues.length; i++) {
            if (networkValues[i] != null) networkValues[i].setText(statValue(i));
        }
    }

    private void push(Page page) {
        scrollPositions.put(stack.peek(), scroll.getScrollY());
        stack.push(page);
        render(0);
    }

    private void render(int position) {
        Page page = stack.peek();
        if (page == null) return;
        clearNetworkViews();
        content.removeAllViews();
        pictureSettings = null;
        touchOptions = null;
        pointerOptions = null;
        tabletToggle = virtualMouseToggle = mouseButtonsToggle = null;
        for (int i = 0; i < inputTabs.length; i++) {
            inputTabs[i] = null;
            inputTabMarkers[i] = null;
        }
        content.setPadding(dp(16), dp(page == Page.OPERATIONS ? 12 : 2), dp(16), dp(40));
        header.setVisibility(page == Page.OPERATIONS ? GONE : VISIBLE);
        headerTitle.setText(page.title);
        switch (page) {
            case OPERATIONS -> showOperations();
            case DISPLAY -> showDisplay();
            case SAFETY -> showSafety();
            case DEVICES -> showDevices();
            case MORE -> showMore();
            case WINDOWS -> showWindows();
            case ADVANCED -> showAdvanced();
            case NETWORK -> showNetwork();
            case GUIDE -> showGuide();
            case MOUSE -> showMouse();
            case PICTURE_IN_PICTURE -> showPictureInPicture();
            case PRIVACY -> showPrivacy();
            case GAMEPAD -> {
                View devices = actions.createGamepadPage();
                if (devices != null) content.addView(devices, matchWrap());
            }
        }
        scroll.scrollTo(0, 0);
        int version = ++renderVersion;
        if (position > 0) scroll.post(() -> {
            if (renderVersion == version && stack.peek() == page) scroll.scrollTo(0, position);
        });
    }

    private void showOperations() {
        HorizontalScrollView quickScroll = new HorizontalScrollView(getContext());
        quickScroll.setHorizontalScrollBarEnabled(false);
        quickScroll.setClipToPadding(false);
        LayoutParams quickParams = matchWrap();
        quickParams.topMargin = dp(12);
        content.addView(quickScroll, quickParams);
        LinearLayout quick = new QuickTiles(getContext());
        quickScroll.addView(quick, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        quickTile(quick, RemoteOperationIcon.EXIT, "退出远控", true, false, this::confirmDisconnect);
        quickTile(quick, RemoteOperationIcon.ROTATE, "旋转屏幕", true, false,
                () -> controls.runAndClose(actions::rotateScreen));
        boolean audio = option("audio");
        quickTile(quick, audio ? RemoteOperationIcon.AUDIO_ON : RemoteOperationIcon.AUDIO_OFF,
                "声音", available("audio"), audio, () -> perform("audio", false));
        if (available("microphone")) {
            boolean microphone = option("microphone");
            quickTile(quick, microphone ? RemoteOperationIcon.MIC_ON : RemoteOperationIcon.MIC_OFF,
                    "麦克风", true, microphone, () -> perform("microphone", false));
        }
        if (available("view_only")) {
            quickTile(quick, RemoteOperationIcon.VIEW, "仅观看", true,
                    option("view_only"), () -> perform("view_only", false));
        }
        if (pipInQuickBar && available("pip")) {
            quickTile(quick, RemoteOperationIcon.PIP, "小窗模式", true, false, () -> perform("pip", true));
        }
        if (available("fullscreen")) {
            quickTile(quick, RemoteOperationIcon.FULLSCREEN, "全屏窗口", true,
                    option("fullscreen"), () -> perform("fullscreen", true));
        }

        section("操作");
        if (controls.canControl()) {
            LinearLayout game = card();
            boolean active = option("key_mapping");
            boolean allowed = available("key_mapping");
            toggle(game, RemoteOperationIcon.KEY_MAPPING, "启用按键映射", active, allowed,
                    () -> perform("key_mapping", true));
            if (!allowed && option("multi_touch")) {
                row(game, null, "按键映射与平板触控模式手势存在冲突，无法开启。", null, null, false, true, null);
            }
            if (active) {
                row(game, null, "切换操控方案", "当前方案：" + actions.currentKeyMappingPlan(), null, true, true,
                        () -> perform("key_mapping_plan", true));
                row(game, null, "编辑当前方案", null, null, true, true, () -> perform("key_mapping_edit", true));
                row(game, null, "其他设置", null, null, true, true, () -> perform("key_mapping_settings", true));
            }
        }
        LinearLayout inputs = card();
        addInputTabs(inputs);
        touchOptions = vertical();
        inputs.addView(touchOptions, matchWrap());
        tabletToggle = new InputToggle(touchOptions, "平板触控模式", option("key_mapping")
                ? "按键映射与平板触控模式手势存在冲突，无法开启。" : "需被控端支持多点触控", () -> {
            actions.sessionAction("multi_touch");
            updateInputOptions();
        });
        virtualMouseToggle = new InputToggle(touchOptions, "虚拟鼠标", null,
                () -> actions.setVirtualMouseVisible(!controls.isVirtualMouseVisible()));
        pointerOptions = vertical();
        inputs.addView(pointerOptions, matchWrap());
        mouseButtonsToggle = new InputToggle(pointerOptions, "显示鼠标按键", null,
                () -> actions.setMouseButtonsMode(controls.areMouseButtonsVisible() ? 0 : 2));
        updateInputOptions();

        LinearLayout menus = card();
        menus.setTag(Boolean.TRUE);
        link(menus, RemoteOperationIcon.DISPLAY, "显示", null, Page.DISPLAY);
        link(menus, RemoteOperationIcon.SAFETY, "安全", null, Page.SAFETY);
        link(menus, RemoteOperationIcon.DEVICES, "外设", null, Page.DEVICES);
        link(menus, RemoteOperationIcon.MORE, "更多", null, Page.MORE);
        if (controls.hasWindowsActions()) {
            link(card(), RemoteOperationIcon.WINDOWS, "系统快捷操作", null, Page.WINDOWS);
        }
    }

    private void addInputTabs(LinearLayout parent) {
        LinearLayout tabs = horizontal();
        GradientDrawable rail = shape(PRESS, 4);
        rail.setStroke(dp(1), 0xB223272D);
        tabs.setBackground(rail);
        LayoutParams tabGroup = new LayoutParams(LayoutParams.MATCH_PARENT, dp(40));
        tabGroup.setMargins(dp(4), dp(4), dp(4), dp(4));
        parent.addView(tabs, tabGroup);
        for (int i = 0; i < inputTabs.length; i++) {
            boolean touchpad = i == 1;
            FrameLayout button = new FrameLayout(getContext());
            TextView tab = text(touchpad ? "鼠标指针" : "屏幕触控", 12, Color.WHITE);
            tab.setGravity(Gravity.CENTER);
            button.setContentDescription(tab.getText());
            button.addView(tab, new FrameLayout.LayoutParams(-1, -1));
            View marker = new View(getContext());
            marker.setBackground(shape(Color.WHITE, 4));
            FrameLayout.LayoutParams markerParams = new FrameLayout.LayoutParams(dp(6), dp(2),
                    Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            markerParams.bottomMargin = dp(6);
            button.addView(marker, markerParams);
            inputTabs[i] = button;
            inputTabMarkers[i] = marker;
            bind(button, controls.canControl(), () -> {
                if (controls.isTouchpadMode() != touchpad) actions.setTouchpadMode(touchpad);
            });
            tabs.addView(button, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        }
    }

    void updateInputOptions() {
        if (stack.peek() != Page.OPERATIONS || touchOptions == null) return;
        boolean touchpad = controls.isTouchpadMode();
        for (int i = 0; i < inputTabs.length; i++) {
            boolean selected = i == (touchpad ? 1 : 0);
            FrameLayout tab = inputTabs[i];
            if (tab.isSelected() != selected) {
                tab.setSelected(selected);
                tab.setBackground(selected ? shape(ACCENT, 4) : null);
            }
            inputTabMarkers[i].setVisibility(selected ? VISIBLE : INVISIBLE);
        }
        touchOptions.setVisibility(touchpad ? GONE : VISIBLE);
        pointerOptions.setVisibility(touchpad ? VISIBLE : GONE);
        boolean tablet = option("multi_touch");
        tabletToggle.update(tablet, available("multi_touch"));
        virtualMouseToggle.update(controls.isVirtualMouseVisible(), controls.canControl() && !tablet);
        mouseButtonsToggle.update(controls.areMouseButtonsVisible(), controls.canControl());
    }

    private final class InputToggle {
        private final String title;
        private final Runnable click;
        private final LinearLayout row;
        private final ToggleView indicator;

        InputToggle(LinearLayout parent, String title, String description, Runnable click) {
            this.title = title;
            this.click = click;
            row = makeRow(parent, null, title, description);
            row.setPadding(dp(12), dp(16), dp(12), dp(16));
            indicator = new ToggleView(getContext(), false);
            row.addView(indicator, new LayoutParams(dp(32), dp(20)));
        }

        void update(boolean selected, boolean enabled) {
            indicator.setChecked(selected);
            row.setContentDescription(title + (enabled ? (selected ? "，已开启" : "，已关闭") : "，不可用"));
            bind(row, enabled, click);
        }
    }

    private void showDisplay() {
        section("帧率与画面");
        pictureSettings = new RemoteDisplaySettingsView(getContext(), actions);
        LayoutParams pictureParams = matchWrap();
        pictureParams.topMargin = dp(4);
        content.addView(pictureSettings, pictureParams);

        section("显示");
        LinearLayout display = card();
        row(display, RemoteOperationIcon.DISPLAY, "多显示屏管理", null,
                controls.hasMultipleDisplays() ? "" : "单显示屏", true, controls.hasMultipleDisplays(),
                () -> controls.runAndClose(actions::chooseDisplay));
        optionalRow(display, null, "分辨率", "resolution", false);
        if (available("display_scale")) optionalRow(display, null, "缩放", "display_scale", false);
        if (available("display_orientation")) optionalRow(display, null, "方向", "display_orientation", false);
        row(display, RemoteOperationIcon.DISPLAY, "恢复画面缩放", null, null, false, true,
                () -> controls.runAndClose(actions::resetViewport));
    }

    private void showSafety() {
        LinearLayout safety = card();
        if (controls.hasWindowsActions()) {
            toggle(safety, RemoteOperationIcon.UNLOCK, "自动解锁被控端",
                    "记住 Windows 登录密码，连接后自动登录系统。密码仅在本机加密保存。",
                    actions.isSessionOptionEnabled("auto_unlock"), available("auto_unlock"),
                    () -> perform("auto_unlock", false));
            if (actions.isSessionOptionEnabled("auto_unlock")) {
                optionalRow(safety, null, "修改 Windows 登录密码", "windows_password", false);
                optionalRow(safety, RemoteOperationIcon.UNLOCK, "立即解锁", "unlock_windows", true);
            }
        }
        toggleOption(safety, RemoteOperationIcon.LOCK, "远程结束后，被控端锁屏", "lock_after");
        if (available("remote_mute")) toggleOption(safety, RemoteOperationIcon.AUDIO_OFF, "被控端静音运行", "remote_mute");
        row(safety, RemoteOperationIcon.PRIVACY, "被控端防窥模式", null,
                available("privacy") ? (option("privacy") ? "已开启" : "不启用") : "不可用",
                true, true, () -> push(Page.PRIVACY));
        toggleOption(safety, RemoteOperationIcon.DEVICES, "同步剪贴板", "clipboard");
    }

    private void showPrivacy() {
        LinearLayout privacy = card();
        toggleOption(privacy, RemoteOperationIcon.PRIVACY, "被控端防窥模式", "privacy");
        if (!available("privacy")) {
            row(privacy, null, "当前会话不支持防窥模式", null, null, false, true, null);
        }
        if (available("privacy_screensaver")) {
            optionalRow(privacy, null, "设置隐私屏保", "privacy_screensaver", false);
        }
        if (available("privacy_display_off")) {
            optionalRow(privacy, null, "关闭显示屏", "privacy_display_off", false);
        }
    }

    private void showDevices() {
        LinearLayout devices = card();
        link(devices, RemoteOperationIcon.MOUSE, "鼠标", null, Page.MOUSE);
        row(devices, RemoteOperationIcon.KEYBOARD, "键盘", null, null, true,
                controls.canControl(), () -> controls.runAndClose(actions::showKeyboardManager));
        link(devices, RemoteOperationIcon.GAMEPAD, "手柄", null, Page.GAMEPAD);
        if (available("microphone")) toggleOption(devices, RemoteOperationIcon.MIC_ON, "麦克风", "microphone");
        if (available("cloud_disk")) optionalRow(devices, RemoteOperationIcon.DEVICES, "云硬盘", "cloud_disk", false);
    }

    private void showMore() {
        LinearLayout more = card();
        if (available("file_transfer")) optionalRow(more, RemoteOperationIcon.DEVICES, "文件传输", "file_transfer", false);
        link(more, RemoteOperationIcon.NETWORK, "网络状态", null, Page.NETWORK);
        if (available("relay")) toggleOption(more, RemoteOperationIcon.NETWORK, "使用安全中转连接", "relay");
        if (available("pip")) link(more, RemoteOperationIcon.PIP, "小窗模式", null, Page.PICTURE_IN_PICTURE);
        link(more, RemoteOperationIcon.ADVANCED, "高级选项", null, Page.ADVANCED);
        link(more, RemoteOperationIcon.GUIDE, "操控指南", null, Page.GUIDE);
        if (available("screenshot")) optionalRow(more, RemoteOperationIcon.DISPLAY, "截图", "screenshot", true);
    }

    private void showWindows() {
        LinearLayout power = card();
        row(power, RemoteOperationIcon.LOCK, "锁定桌面", null, null, false,
                controls.canControl(), () -> controls.runAndClose(actions::lockRemoteScreen));
        row(power, RemoteOperationIcon.RESTART, "重启电脑", null, unavailableText("restart"), false,
                available("restart"), () -> confirmPower("restart", "确定要重启电脑吗？", "确定重启"));
        row(power, RemoteOperationIcon.SHUTDOWN, "关机", null, unavailableText("shutdown"), false,
                available("shutdown"), () -> confirmPower("shutdown", "确定要关机吗？", "确定关机"));
        if (available("timed_shutdown")) {
            optionalRow(power, RemoteOperationIcon.SHUTDOWN, "定时关机", "timed_shutdown", false);
        }

        LinearLayout shortcuts = card();
        row(shortcuts, RemoteOperationIcon.TASK, "任务管理器", null, null, false,
                controls.canControl(), () -> controls.runAndClose(actions::openTaskManager));
        row(shortcuts, RemoteOperationIcon.KEYBOARD, "Ctrl+Alt+Del", null, null, false,
                controls.canControl(), () -> controls.runAndClose(actions::sendSecureAttention));
    }

    private void showMouse() {
        section("设置");
        LinearLayout settings = card();
        row(settings, RemoteOperationIcon.MOUSE, "沉浸式鼠标",
                "锁定鼠标在远控画面内。按 Ctrl+Alt+Enter 快速切换开关。",
                controls.isImmersiveMouse() ? "开启" : "关闭", false, controls.canControl(),
                () -> controls.runAndClose(() -> actions.setImmersiveMouse(!controls.isImmersiveMouse())));
        if (available("mouse_sensitivity")) optionalRow(settings, null, "镜头灵敏度", "mouse_sensitivity", false);
        if (available("mouse_wheel_reversed")) {
            toggleOption(settings, null, "滚动跟随手指方向", "mouse_wheel_reversed");
        }
    }

    private void showGuide() {
        LinearLayout guide = card();
        row(guide, RemoteOperationIcon.MOUSE, "鼠标指针", "单指滑动移动指针，单指轻点触发左键，两指轻点触发右键。",
                null, false, true, null);
        row(guide, RemoteOperationIcon.DISPLAY, "屏幕触控", "轻点画面直接定位，长按后拖动。",
                null, false, true, null);
        row(guide, RemoteOperationIcon.DISPLAY, "平板触控模式", "把每根手指的位置传到支持多点触控的被控端。",
                null, false, true, null);
        row(guide, RemoteOperationIcon.MOUSE, "滚动和缩放", "双指同向滑动滚动滚轮，双指张合缩放画面。",
                null, false, true, null);
        row(guide, RemoteOperationIcon.DISPLAY, "快速切换屏幕", "连接多个显示屏时，横滑底部工具栏切换。",
                null, false, true, null);
    }

    private void showNetwork() {
        LinearLayout metrics = card();
        String[] metricNames = {"连接方式", "带宽", "帧率", "画面延迟", "编解码"};
        for (int i = 0; i < metricNames.length; i++) {
            networkValues[i] = row(metrics, null, metricNames[i], null, statValue(i), false, true, null);
        }
    }

    private void showAdvanced() {
        LinearLayout advanced = card();
        if (available("simulated_mouse")) toggleOption(advanced, RemoteOperationIcon.MOUSE, "仿真鼠标", "simulated_mouse");
        if (available("smart_mouse")) toggleOption(advanced, RemoteOperationIcon.MOUSE, "智能鼠标", "smart_mouse");
        if (available("wow_queue_reminder")) {
            toggleOption(advanced, null, "魔兽世界排队提醒工具", "wow_queue_reminder");
        }
        optionalRow(advanced, RemoteOperationIcon.DISPLAY, "刷新画面", "refresh", true);
        optionalRow(advanced, RemoteOperationIcon.ADVANCED, "编解码器", "codec", false);
        optionalRow(advanced, RemoteOperationIcon.ADVANCED, "远程控制台", "console", false);
    }

    private void showPictureInPicture() {
        LinearLayout pip = card();
        optionalRow(pip, RemoteOperationIcon.PIP, "进入小窗模式", "pip", true);
        toggle(pip, null, "在【操作】顶部快捷栏显示", pipInQuickBar, available("pip"), () -> {
            pipInQuickBar = !pipInQuickBar;
            refresh();
        });
    }

    private void confirmDisconnect() {
        new AlertDialog.Builder(getContext(), AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("退出远控")
                .setMessage("确定要退出本次远控吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("退出远控", (dialog, which) -> controls.runAndClose(actions::disconnect))
                .show();
    }

    private void confirmPower(String action, String title, String positive) {
        if (!available(action)) return;
        new AlertDialog.Builder(getContext(), AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(title)
                .setNegativeButton("取消", null)
                .setPositiveButton(positive, (dialog, which) -> perform(action, true))
                .show();
    }

    private boolean available(String action) {
        return actions.isSessionActionAvailable(action);
    }

    private boolean option(String action) {
        return available(action) && actions.isSessionOptionEnabled(action);
    }

    private String unavailableText(String action) {
        return available(action) ? null : "不可用";
    }

    private void perform(String action, boolean close) {
        if (!available(action)) {
            Toast.makeText(getContext(), "当前会话不支持此操作", Toast.LENGTH_SHORT).show();
            refresh();
            return;
        }
        if (close) controls.dismissOperations();
        actions.sessionAction(action);
        refresh();
    }

    private void link(LinearLayout parent, RemoteOperationIcon icon, String title, String description, Page page) {
        row(parent, icon, title, description, null, true, true, () -> push(page));
    }

    private void optionalRow(LinearLayout parent, RemoteOperationIcon icon, String title, String action, boolean close) {
        boolean enabled = available(action);
        row(parent, icon, title, null, enabled ? null : "不可用", enabled && !close, enabled,
                () -> perform(action, close));
    }

    private void toggleOption(LinearLayout parent, RemoteOperationIcon icon, String title, String action) {
        toggle(parent, icon, title, option(action), available(action), () -> perform(action, false));
    }

    private void toggle(LinearLayout parent, RemoteOperationIcon icon, String title, boolean selected,
                        boolean enabled, Runnable click) {
        toggle(parent, icon, title, null, selected, enabled, click);
    }

    private void toggle(LinearLayout parent, RemoteOperationIcon icon, String title, String description,
                        boolean selected, boolean enabled, Runnable click) {
        LinearLayout line = makeRow(parent, icon, title, description);
        ToggleView indicator = new ToggleView(getContext(), selected);
        line.setPadding(dp(12), dp(16), dp(12), dp(16));
        line.addView(indicator, new LayoutParams(dp(32), dp(20)));
        line.setContentDescription(title + (enabled ? (selected ? "，已开启" : "，已关闭") : "，不可用"));
        bind(line, enabled, click);
    }

    private TextView row(LinearLayout parent, RemoteOperationIcon icon, String title, String description,
                         String value, boolean arrow, boolean enabled, Runnable click) {
        LinearLayout line = makeRow(parent, icon, title, description);
        TextView detail = null;
        if (value != null && !value.isEmpty()) {
            detail = text(value, 12, SECONDARY);
            detail.setSingleLine(true);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            detail.setMaxWidth(dp(170));
            detail.setPadding(dp(8), 0, 0, 0);
            line.addView(detail, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        }
        if (arrow) {
            ImageView chevron = icon(RemoteOperationIcon.CHEVRON);
            LayoutParams params = new LayoutParams(dp(4), dp(8));
            params.leftMargin = dp(4);
            line.addView(chevron, params);
        }
        if (click != null) bind(line, enabled, click);
        return detail;
    }

    private LinearLayout makeRow(LinearLayout parent, RemoteOperationIcon icon, String title, String description) {
        if (parent.getChildCount() > 0 && !Boolean.TRUE.equals(parent.getTag())) {
            View divider = new View(getContext());
            divider.setBackgroundColor(0x3286898E);
            LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, dp(1));
            params.setMargins(dp(12), 0, dp(12), 0);
            parent.addView(divider, params);
        }
        LinearLayout line = horizontal();
        line.setMinimumHeight(dp(48));
        line.setPadding(dp(12), dp(7), dp(12), dp(7));
        line.setBackground(ripple(0, 8));
        if (icon != null) {
            LayoutParams iconParams = new LayoutParams(dp(24), dp(24));
            iconParams.rightMargin = dp(8);
            line.addView(icon(icon), iconParams);
        }
        LinearLayout body = vertical();
        body.addView(text(title, 13, Color.WHITE), matchWrap());
        if (description != null) {
            TextView explanation = text(description, 11, SECONDARY);
            explanation.setPadding(0, dp(3), 0, 0);
            body.addView(explanation, matchWrap());
        }
        line.addView(body, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        parent.addView(line, matchWrap());
        return line;
    }

    View tile(RemoteOperationIcon icon, String title, boolean toolbar, Runnable click) {
        LinearLayout button = vertical();
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(title);
        if (toolbar) {
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4DA0A0A0), null,
                    shape(Color.WHITE, 4)));
        } else {
            button.setBackground(selectable(CARD, ACCENT, 10));
        }
        ImageView graphic = icon(icon);
        graphic.setAlpha(toolbar ? 0.7f : 1f);
        if (toolbar) {
            graphic.setDuplicateParentStateEnabled(true);
            graphic.setImageTintList(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                    new int[]{0xFF8A8D91, Color.WHITE}));
        }
        button.addView(graphic, new LayoutParams(dp(24), dp(24)));
        TextView caption = text(title, 9, toolbar ? 0xB2FFFFFF : Color.WHITE);
        caption.setGravity(Gravity.CENTER);
        if (toolbar) {
            caption.setPadding(dp(18), 0, dp(18), 0);
            caption.setDuplicateParentStateEnabled(true);
            caption.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                    new int[]{0xFF8A8D91, 0xB2FFFFFF}));
        }
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        button.addView(caption, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        bind(button, true, click);
        return button;
    }

    private void quickTile(LinearLayout parent, RemoteOperationIcon icon, String title, boolean enabled,
                           boolean selected, Runnable click) {
        View button = tile(icon, title, false, click);
        button.setSelected(selected);
        bind(button, enabled, click);
        parent.addView(button, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
    }

    private void bind(View view, boolean enabled, Runnable click) {
        view.setOnClickListener(enabled ? v -> click.run() : null);
        view.setClickable(enabled);
        view.setFocusable(enabled);
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.52f);
    }

    private void section(String title) {
        TextView label = text(title, 12, MUTED);
        LayoutParams params = matchWrap();
        params.topMargin = dp(12);
        content.addView(label, params);
    }

    private LinearLayout card() {
        LinearLayout card = vertical();
        card.setBackground(shape(CARD, 8));
        card.setClipToOutline(true);
        LayoutParams params = matchWrap();
        boolean followsSection = content.getChildCount() > 0
                && content.getChildAt(content.getChildCount() - 1) instanceof TextView;
        params.topMargin = dp(followsSection ? 4 : 12);
        content.addView(card, params);
        return card;
    }

    private String statValue(int index) {
        String value = connectionStats[index];
        return value == null || value.trim().isEmpty() ? "—" : value;
    }

    private void clearNetworkViews() {
        java.util.Arrays.fill(networkValues, null);
    }

    private ImageView icon(RemoteOperationIcon type) {
        ImageView view = new ImageView(getContext());
        view.setImageResource(type.resource);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private LinearLayout horizontal() {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(VERTICAL);
        return layout;
    }

    private TextView text(String title, int sp, int color) {
        TextView view = new TextView(getContext());
        view.setText(title);
        view.setTextColor(color);
        view.setTextSize(sp);
        view.setIncludeFontPadding(false);
        return view;
    }

    private LayoutParams matchWrap() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
    }

    private GradientDrawable shape(int color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private RippleDrawable ripple(int color, int radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(HIGHLIGHT), shape(color, radiusDp),
                shape(Color.WHITE, radiusDp));
    }

    private StateListDrawable selectable(int normal, int selected, int radiusDp) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_selected, android.R.attr.state_pressed}, shape(0xFF275BD6, radiusDp));
        states.addState(new int[]{android.R.attr.state_pressed}, shape(PRESS, radiusDp));
        states.addState(new int[]{android.R.attr.state_selected}, shape(selected, radiusDp));
        states.addState(new int[0], shape(normal, radiusDp));
        return states;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        quickViewportWidth = Math.max(0, MeasureSpec.getSize(widthSpec) - content.getPaddingLeft() - content.getPaddingRight());
        super.onMeasure(widthSpec, heightSpec);
    }

    private final class QuickTiles extends LinearLayout {
        QuickTiles(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int count = getChildCount();
            if (count == 0) {
                super.onMeasure(widthSpec, heightSpec);
                return;
            }
            boolean tablet = getResources().getConfiguration().smallestScreenWidthDp >= 600;
            boolean landscape = getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            boolean evenlySpaced = count <= 3 || (tablet && !landscape);
            int gap = dp(count <= 3 ? 12 : 8);
            int tileHeight = dp(tablet ? 68 : 53);
            int tileWidth;
            if (evenlySpaced) {
                tileWidth = Math.max(0, (quickViewportWidth - (count - 1) * gap) / count);
            } else {
                tileWidth = Math.max(0, Math.min(dp(tablet ? 68 : landscape ? 53 : 77),
                        (quickViewportWidth - 3 * gap) / 4));
                tileHeight = tileWidth;
                if (count == 4) gap = Math.max(0, (quickViewportWidth - 4 * tileWidth) / 3);
            }
            for (int i = 0; i < count; i++) {
                LayoutParams params = (LayoutParams) getChildAt(i).getLayoutParams();
                params.width = tileWidth;
                params.height = tileHeight;
                params.leftMargin = i == 0 ? 0 : gap;
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private final class ToggleView extends FrameLayout {
        private final View thumb;
        private boolean checked;

        ToggleView(Context context, boolean selected) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            thumb = new View(context);
            thumb.setBackground(shape(Color.WHITE, 8));
            LayoutParams params = new LayoutParams(dp(16), dp(16));
            params.setMarginStart(dp(2));
            params.setMarginEnd(dp(2));
            addView(thumb, params);
            checked = !selected;
            setChecked(selected);
        }

        void setChecked(boolean selected) {
            if (checked == selected) return;
            checked = selected;
            setBackground(shape(selected ? ACCENT : 0x706E7077, 10));
            LayoutParams params = (LayoutParams) thumb.getLayoutParams();
            params.gravity = Gravity.CENTER_VERTICAL | (selected ? Gravity.END : Gravity.START);
            thumb.setLayoutParams(params);
        }
    }

    /** 工具栏和操作页图标，来自本地参考的工具栏资源。 */
    enum RemoteOperationIcon {
        SHOW_WINDOWS(R.drawable.uu_toolbar_show_windows),
        DESKTOP(R.drawable.uu_toolbar_desktop),
        KEYBOARD(R.drawable.uu_toolbar_keyboard),
        OPERATIONS(R.drawable.uu_toolbar_operations),
        EXIT(R.drawable.uu_toolbar_exit),
        ROTATE(R.drawable.uu_toolbar_rotate),
        AUDIO_ON(R.drawable.uu_toolbar_audio_on),
        AUDIO_OFF(R.drawable.uu_toolbar_audio_off),
        MIC_ON(R.drawable.uu_toolbar_mic_on),
        MIC_OFF(R.drawable.uu_toolbar_mic_off),
        VIEW(R.drawable.uu_toolbar_view),
        PIP(R.drawable.uu_toolbar_pip),
        FULLSCREEN(R.drawable.uu_toolbar_fullscreen),
        DISPLAY(R.drawable.uu_toolbar_display),
        SAFETY(R.drawable.uu_toolbar_safety),
        DEVICES(R.drawable.uu_toolbar_devices),
        MORE(R.drawable.uu_toolbar_more),
        WINDOWS(R.drawable.uu_toolbar_windows),
        ADVANCED(R.drawable.uu_toolbar_advanced),
        NETWORK(R.drawable.uu_toolbar_network),
        GUIDE(R.drawable.uu_toolbar_guide),
        MOUSE(R.drawable.uu_toolbar_mouse),
        GAMEPAD(R.drawable.uu_toolbar_gamepad),
        KEY_MAPPING(R.drawable.uu_toolbar_key_mapping),
        LOCK(R.drawable.uu_toolbar_lock),
        UNLOCK(R.drawable.uu_toolbar_unlock),
        PRIVACY(R.drawable.uu_toolbar_privacy),
        TASK(R.drawable.uu_toolbar_task),
        RESTART(R.drawable.uu_toolbar_restart),
        SHUTDOWN(R.drawable.uu_toolbar_shutdown),
        CHEVRON(R.drawable.uu_toolbar_chevron);

        private final int resource;

        RemoteOperationIcon(int resource) {
            this.resource = resource;
        }
    }
}
