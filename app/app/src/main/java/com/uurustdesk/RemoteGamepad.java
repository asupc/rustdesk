package com.uurustdesk;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 每个远程会话独立管理本地实体手柄和用户主动启用的键盘映射。 */
final class RemoteGamepad implements InputManager.InputDeviceListener, AutoCloseable {
    private enum Key {
        UP("VK_UP"), DOWN("VK_DOWN"), LEFT("VK_LEFT"), RIGHT("VK_RIGHT"),
        W("VK_W"), S("VK_S"), A("VK_A"), D("VK_D"),
        SPACE("VK_SPACE"), ESCAPE("VK_ESCAPE"), E("VK_E"), R("VK_R"),
        Q("VK_Q"), F("VK_F"), Z("VK_Z"), C("VK_C"), V("VK_V"), G("VK_G"),
        ENTER("VK_RETURN"), TAB("VK_TAB");

        final String name;

        Key(String name) {
            this.name = name;
        }
    }

    private static final int KEY_UP = 0;
    private static final int KEY_DOWN = 1;
    private static final int CARD = 0xE6626269;
    private static final int SECONDARY = 0xB3FFFFFF;
    private static final int ACCENT = 0xFF3A7BFC;

    private static final class Pad {
        final InputDevice device;
        final Set<Integer> buttons = new HashSet<>();
        int leftX, leftY, rightX, rightY, hatX, hatY;
        boolean leftTrigger, rightTrigger;

        Pad(InputDevice device) {
            this.device = device;
        }

        void clear() {
            buttons.clear();
            leftX = leftY = rightX = rightY = hatX = hatY = 0;
            leftTrigger = rightTrigger = false;
        }

        void collectKeys(EnumSet<Key> keys) {
            for (int button : buttons) {
                keys.add(mapButton(button));
            }
            addDirection(keys, leftX, Key.A, Key.D);
            addDirection(keys, leftY, Key.W, Key.S);
            addDirection(keys, rightX, Key.LEFT, Key.RIGHT);
            addDirection(keys, rightY, Key.UP, Key.DOWN);
            addDirection(keys, hatX, Key.LEFT, Key.RIGHT);
            addDirection(keys, hatY, Key.UP, Key.DOWN);
            if (leftTrigger) keys.add(Key.Z);
            if (rightTrigger) keys.add(Key.C);
        }

        private static void addDirection(EnumSet<Key> keys, int direction, Key negative, Key positive) {
            if (direction != 0) keys.add(direction < 0 ? negative : positive);
        }
    }

    private final InputManager inputManager;
    private final RemoteKeyboard.Output output;
    private final Map<Integer, Pad> pads = new TreeMap<>();
    private final Set<DevicePage> pages = new LinkedHashSet<>();
    private EnumSet<Key> sentKeys = EnumSet.noneOf(Key.class);
    private boolean mappingEnabled;
    private boolean inputEnabled;
    private boolean closed;

    /** 在主线程创建和使用，输出绑定当前 NativeSession::key，保证暂停时仍可发送松开。 */
    RemoteGamepad(Context context, RemoteKeyboard.Output output) {
        this.output = output;
        inputManager = context.getSystemService(InputManager.class);
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(this, new Handler(Looper.getMainLooper()));
            for (int id : inputManager.getInputDeviceIds()) {
                InputDevice device = inputManager.getInputDevice(id);
                if (isPhysicalGamepad(device)) pads.put(id, new Pad(device));
            }
        }
    }

    /** 作为外设菜单的手柄子页内容，由外层页面负责标题、返回和滚动。 */
    View createDevicePage(Context context) {
        return new DevicePage(context);
    }

    /** 控制权限、窗口焦点或前后台状态变化后，由会话宿主更新。 */
    void setInputEnabled(boolean enabled) {
        if (closed || inputEnabled == enabled) return;
        inputEnabled = enabled;
        if (!enabled) releaseKeys();
        updatePages();
    }

    /** 页面切换等需要结束当前组合键时，也可以提前释放。 */
    void releaseKeys() {
        for (Pad pad : pads.values()) pad.clear();
        syncRemoteKeys();
    }

    /** 手柄键应先分流到本类，未处理时交给本地窗口，避免落入远端实体键盘路径。 */
    boolean isGamepadKey(KeyEvent event) {
        Pad pad = pads.get(event.getDeviceId());
        InputDevice device = pad == null ? event.getDevice() : pad.device;
        if (!isPhysicalGamepad(device)) return false;
        int code = event.getKeyCode();
        if (KeyEvent.isGamepadButton(code)) return true;
        if (code < KeyEvent.KEYCODE_DPAD_UP || code > KeyEvent.KEYCODE_DPAD_CENTER) return false;
        return event.isFromSource(InputDevice.SOURCE_GAMEPAD)
                || event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                || event.isFromSource(InputDevice.SOURCE_DPAD)
                || device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    boolean handle(KeyEvent event) {
        if (!canMap() || !isGamepadKey(event)) return false;
        int button = event.getKeyCode();
        Pad pad = pads.get(event.getDeviceId());
        if (pad == null || mapButton(button) == null) return false;
        switch (event.getAction()) {
            case KeyEvent.ACTION_DOWN -> {
                if (event.getRepeatCount() == 0 && !event.isCanceled() && pad.buttons.add(button)) {
                    syncRemoteKeys();
                }
            }
            case KeyEvent.ACTION_UP -> {
                if (pad.buttons.remove(button)) syncRemoteKeys();
            }
            default -> { return false; }
        }
        return true;
    }

    boolean handle(MotionEvent event) {
        if (!canMap() || !event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                || event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        Pad pad = pads.get(event.getDeviceId());
        if (pad == null) return false;
        // 批量事件里也可能包含完整的一次推杆或扳机动作。
        for (int i = 0; i < event.getHistorySize(); i++) updateAxes(pad, event, i);
        updateAxes(pad, event, -1);
        return true;
    }

    private boolean canMap() {
        return inputEnabled && mappingEnabled && !closed;
    }

    private void updateAxes(Pad pad, MotionEvent event, int history) {
        pad.leftX = direction(pad, event, MotionEvent.AXIS_X, history, pad.leftX);
        pad.leftY = direction(pad, event, MotionEvent.AXIS_Y, history, pad.leftY);
        pad.rightX = direction(pad, event, MotionEvent.AXIS_Z, history, pad.rightX);
        pad.rightY = direction(pad, event, MotionEvent.AXIS_RZ, history, pad.rightY);
        pad.hatX = direction(pad, event, MotionEvent.AXIS_HAT_X, history, pad.hatX);
        pad.hatY = direction(pad, event, MotionEvent.AXIS_HAT_Y, history, pad.hatY);
        pad.leftTrigger = trigger(pad, event, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE,
                history, pad.leftTrigger);
        pad.rightTrigger = trigger(pad, event, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS,
                history, pad.rightTrigger);
        syncRemoteKeys();
    }

    private static int direction(Pad pad, MotionEvent event, int axis, int history, int previous) {
        InputDevice.MotionRange range = pad.device.getMotionRange(axis, event.getSource());
        if (range == null) return 0;
        float value = axisValue(event, axis, history);
        // 按下和释放使用不同的阈值，避免轻微抖动反复触发。
        float press = Math.max(range.getFlat(), 0.55f);
        float release = Math.max(range.getFlat(), 0.40f);
        if (value > (previous > 0 ? release : press)) return 1;
        if (value < -(previous < 0 ? release : press)) return -1;
        return 0;
    }

    private static boolean trigger(Pad pad, MotionEvent event, int axis, int fallback,
            int history, boolean pressed) {
        InputDevice.MotionRange range = pad.device.getMotionRange(axis, event.getSource());
        if (range == null) {
            axis = fallback;
            range = pad.device.getMotionRange(axis, event.getSource());
        }
        if (range == null || range.getRange() <= 0f) return false;
        float amount = (axisValue(event, axis, history) - range.getMin()) / range.getRange();
        return amount >= (pressed ? 0.40f : 0.55f);
    }

    private static float axisValue(MotionEvent event, int axis, int history) {
        return history < 0 ? event.getAxisValue(axis) : event.getHistoricalAxisValue(axis, history);
    }

    private void syncRemoteKeys() {
        EnumSet<Key> next = EnumSet.noneOf(Key.class);
        if (canMap()) {
            for (Pad pad : pads.values()) pad.collectKeys(next);
        }
        if (next.equals(sentKeys)) return;
        // 双重上报或多个手柄共用同一目标键时，最后一个输入松开才发送释放。
        for (Key key : sentKeys) {
            if (!next.contains(key)) output.key(key.name, KEY_UP, 0);
        }
        for (Key key : next) {
            if (!sentKeys.contains(key)) output.key(key.name, KEY_DOWN, 0);
        }
        sentKeys = next;
    }

    private static Key mapButton(int code) {
        return switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP -> Key.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A -> Key.SPACE;
            case KeyEvent.KEYCODE_BUTTON_B -> Key.ESCAPE;
            case KeyEvent.KEYCODE_BUTTON_X -> Key.E;
            case KeyEvent.KEYCODE_BUTTON_Y -> Key.R;
            case KeyEvent.KEYCODE_BUTTON_L1 -> Key.Q;
            case KeyEvent.KEYCODE_BUTTON_R1 -> Key.F;
            case KeyEvent.KEYCODE_BUTTON_L2 -> Key.Z;
            case KeyEvent.KEYCODE_BUTTON_R2 -> Key.C;
            case KeyEvent.KEYCODE_BUTTON_THUMBL -> Key.V;
            case KeyEvent.KEYCODE_BUTTON_THUMBR -> Key.G;
            case KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_DPAD_CENTER -> Key.ENTER;
            case KeyEvent.KEYCODE_BUTTON_SELECT -> Key.TAB;
            default -> null;
        };
    }

    private static boolean isPhysicalGamepad(InputDevice device) {
        return device != null && !device.isVirtual()
                && (device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                || device.supportsSource(InputDevice.SOURCE_JOYSTICK));
    }

    @Override public void onInputDeviceAdded(int id) { refreshDevice(id); }
    @Override public void onInputDeviceChanged(int id) { refreshDevice(id); }

    @Override public void onInputDeviceRemoved(int id) {
        if (closed || pads.remove(id) == null) return;
        syncRemoteKeys();
        updatePages();
    }

    private void refreshDevice(int id) {
        if (closed || inputManager == null) return;
        InputDevice device = inputManager.getInputDevice(id);
        if (!isPhysicalGamepad(device)) {
            onInputDeviceRemoved(id);
            return;
        }
        pads.put(id, new Pad(device));
        syncRemoteKeys();
        updatePages();
    }

    private void updatePages() {
        for (DevicePage page : pages) page.render();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (inputManager != null) inputManager.unregisterInputDeviceListener(this);
        releaseKeys();
        pads.clear();
        updatePages();
        pages.clear();
    }

    private final class DevicePage extends LinearLayout {
        private final LinearLayout devices;
        private final Switch mapping;
        private final TextView description;
        private boolean updatingSwitch;

        DevicePage(Context context) {
            super(context);
            setOrientation(VERTICAL);
            devices = new LinearLayout(context);
            devices.setOrientation(VERTICAL);
            devices.setBackground(cardBackground());
            devices.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            addView(devices, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            mapping = new Switch(context);
            mapping.setText("键盘映射");
            mapping.setTextColor(Color.WHITE);
            mapping.setTextSize(14);
            mapping.setPadding(dp(12), 0, dp(12), 0);
            int[][] states = {{android.R.attr.state_checked}, {}};
            mapping.setThumbTintList(new ColorStateList(states, new int[]{ACCENT, 0xFFAAAAAF}));
            mapping.setTrackTintList(new ColorStateList(states, new int[]{0x803A7BFC, 0x4DFFFFFF}));
            mapping.setBackground(cardBackground());
            LayoutParams switchParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            switchParams.topMargin = dp(12);
            mapping.setMinHeight(dp(48));
            addView(mapping, switchParams);
            mapping.setOnCheckedChangeListener((button, checked) -> {
                if (updatingSwitch || closed || mappingEnabled == checked) return;
                mappingEnabled = checked;
                if (!checked) releaseKeys();
                updatePages();
            });

            description = text(12, SECONDARY);
            description.setPadding(dp(2), dp(8), dp(2), 0);
            addView(description, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            render();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!closed) pages.add(this);
            render();
        }

        @Override protected void onDetachedFromWindow() {
            pages.remove(this);
            super.onDetachedFromWindow();
        }

        void render() {
            devices.removeAllViews();
            if (pads.isEmpty()) {
                addDeviceRow("没有可连接手柄", false);
            } else {
                for (Pad pad : pads.values()) {
                    if (devices.getChildCount() > 0) {
                        View divider = new View(getContext());
                        divider.setBackgroundColor(0x26FFFFFF);
                        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, dp(1));
                        params.setMarginStart(dp(12));
                        params.setMarginEnd(dp(12));
                        devices.addView(divider, params);
                    }
                    String name = pad.device.getName();
                    addDeviceRow(TextUtils.isEmpty(name) ? "实体手柄" : name, true);
                }
            }
            updatingSwitch = true;
            mapping.setChecked(mappingEnabled && !closed);
            mapping.setEnabled(!closed);
            updatingSwitch = false;
            String details = "开启后将手柄输入发送为远端键盘按键。"
                    + "\n左摇杆 → WASD，方向键和右摇杆 → ↑↓←→"
                    + "\nA/B/X/Y → 空格 / Esc / E / R"
                    + "\nL1/R1 → Q / F，L2/R2 → Z / C，L3/R3 → V / G"
                    + "\n开始 / 选择 → Enter / Tab";
            description.setText(mappingEnabled && !inputEnabled && !closed
                    ? "当前会话无法控制，映射已暂停。\n" + details : details);
        }

        private void addDeviceRow(String name, boolean connected) {
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(connected ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setMinimumHeight(dp(connected ? 50 : 70));
            devices.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            ImageView icon = new ImageView(getContext());
            icon.setImageResource(R.drawable.uu_toolbar_gamepad);
            icon.setAlpha(connected ? 1f : 0.65f);
            row.addView(icon, new LayoutParams(dp(20), dp(20)));

            TextView nameView = text(13, connected ? Color.WHITE : SECONDARY);
            nameView.setMaxLines(2);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams nameParams = connected ? new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1)
                    : new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            nameParams.setMarginStart(dp(8));
            row.addView(nameView, nameParams);
            nameView.setText(name);
            if (connected) {
                TextView status = text(12, SECONDARY);
                status.setText("已连接");
                LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                params.setMarginStart(dp(8));
                row.addView(status, params);
            }
        }

        private GradientDrawable cardBackground() {
            GradientDrawable background = new GradientDrawable();
            background.setColor(CARD);
            background.setCornerRadius(dp(8));
            return background;
        }

        private TextView text(int size, int color) {
            TextView view = new TextView(getContext());
            view.setTextSize(size);
            view.setTextColor(color);
            return view;
        }

        private int dp(int value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }
    }
}
