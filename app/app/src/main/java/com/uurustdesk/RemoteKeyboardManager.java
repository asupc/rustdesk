package com.uurustdesk;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.util.LinkedHashSet;

final class RemoteKeyboardManager implements InputManager.InputDeviceListener {
    private static final String CTRL_TO_META = "physical_right_ctrl_to_meta";
    private static final String ALT_CAPS_TO_TAB = "physical_alt_caps_to_tab";
    private static final String ALT_TO_ESCAPE = "physical_right_alt_to_escape";

    private final Context context;
    private final RemoteKeyboard keyboard;
    private final InputManager inputManager;
    private final SharedPreferences preferences;
    private Dialog dialog;
    private LinearLayout deviceList;
    private boolean mac;

    RemoteKeyboardManager(Context context, RemoteKeyboard keyboard, InputManager inputManager) {
        this.context = context;
        this.keyboard = keyboard;
        this.inputManager = inputManager;
        preferences = context.getSharedPreferences("remote_keyboard", Context.MODE_PRIVATE);
        applyMappings();
    }

    void setMac(boolean mac) {
        this.mac = mac;
        applyMappings();
    }

    void show() {
        if (dialog != null) return;
        Dialog next = new Dialog(context);
        next.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout sheet = new LinearLayout(context);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(12), dp(4), dp(12), dp(12));
        sheet.setBackground(rounded(RemoteKeyboardPanel.HEADER, 14));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("键盘", 16, RemoteKeyboardPanel.FOREGROUND);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        header.addView(new View(context), new LinearLayout.LayoutParams(dp(38), dp(42)));
        header.addView(title, new LinearLayout.LayoutParams(0, dp(42), 1));
        TextView close = text("×", 22, RemoteKeyboardPanel.FOREGROUND);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("关闭键盘管理");
        close.setOnClickListener(v -> next.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(38), dp(42)));
        sheet.addView(header);

        ScrollView scroll = new ScrollView(context);
        LinearLayout contents = new LinearLayout(context);
        contents.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(contents);
        sheet.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView description = text("支持蓝牙/有线连接键盘，兼容多平台的键盘需切换到适配安卓的模式。",
                13, RemoteKeyboardPanel.SECONDARY_TEXT);
        description.setPadding(dp(4), dp(4), dp(4), dp(8));
        contents.addView(description);
        deviceList = new LinearLayout(context);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        deviceList.setBackground(rounded(RemoteKeyboardPanel.SURFACE, 8));
        contents.addView(deviceList, new LinearLayout.LayoutParams(-1, -2));
        updateDevices();
        TextView section = text("处理安卓系统占用按键问题", 12, RemoteKeyboardPanel.SECONDARY_TEXT);
        section.setPadding(dp(4), dp(16), 0, dp(8));
        contents.addView(section);
        LinearLayout options = new LinearLayout(context);
        options.setOrientation(LinearLayout.VERTICAL);
        options.setPadding(dp(8), dp(4), dp(8), dp(6));
        options.setBackground(rounded(RemoteKeyboardPanel.SURFACE, 8));
        contents.addView(options, new LinearLayout.LayoutParams(-1, -2));
        TextView replacement = text("按键替代", 13, RemoteKeyboardPanel.FOREGROUND);
        replacement.setGravity(Gravity.CENTER_VERTICAL);
        options.addView(replacement, new LinearLayout.LayoutParams(-1, dp(30)));
        addOption(options, mac ? "「右 Ctrl」=「Cmd」" : "「右 Ctrl」=「Win」", CTRL_TO_META);
        addOption(options, "「Alt + Caps」=「Alt + Tab」", ALT_CAPS_TO_TAB);
        addOption(options, "「右 Alt」=「Esc」", ALT_TO_ESCAPE);
        TextView diagnostics = text("输入诊断  ›", 14, RemoteKeyboardPanel.FOREGROUND);
        diagnostics.setGravity(Gravity.CENTER_VERTICAL);
        diagnostics.setPadding(dp(12), 0, dp(12), 0);
        diagnostics.setOnClickListener(v -> keyboard.inputDiagnostics().show(context));
        contents.addView(diagnostics, new LinearLayout.LayoutParams(-1, dp(48)));

        next.setContentView(sheet);
        next.setOnDismissListener(dismissed -> close(next));
        dialog = next;
        next.show();
        if (inputManager != null) inputManager.registerInputDeviceListener(this, null);
        Window window = next.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.36f);
            int width = getWidthDp();
            int height = getHeightDp();
            if (width > height) {
                window.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                window.setLayout(dp(Math.min(360, width - 24)), dp(Math.min(390, height - 24)));
            } else {
                window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, dp(Math.min(410, height - 16)));
            }
        }
    }

    void dismiss() {
        if (dialog == null) return;
        Dialog current = dialog;
        close(current);
        current.dismiss();
    }

    private void close(Dialog closing) {
        if (dialog != closing) return;
        if (inputManager != null) inputManager.unregisterInputDeviceListener(this);
        dialog = null;
        deviceList = null;
    }

    private int getWidthDp() {
        return Math.max(100, context.getResources().getConfiguration().screenWidthDp);
    }

    private int getHeightDp() {
        return Math.max(100, context.getResources().getConfiguration().screenHeightDp);
    }

    private void addOption(LinearLayout options, String name, String preferenceKey) {
        Switch toggle = new Switch(context);
        toggle.setText(name);
        toggle.setTextSize(13);
        toggle.setTextColor(RemoteKeyboardPanel.FOREGROUND);
        toggle.setGravity(Gravity.CENTER_VERTICAL);
        toggle.setChecked(preferences.getBoolean(preferenceKey, false));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean(preferenceKey, checked).apply();
            applyMappings();
        });
        options.addView(toggle, new LinearLayout.LayoutParams(-1, dp(36)));
    }

    private void applyMappings() {
        keyboard.setPhysicalMappings(mac, preferences.getBoolean(CTRL_TO_META, false),
                preferences.getBoolean(ALT_CAPS_TO_TAB, false), preferences.getBoolean(ALT_TO_ESCAPE, false));
    }

    @Override public void onInputDeviceAdded(int id) { updateDevices(); }
    @Override public void onInputDeviceChanged(int id) { updateDevices(); }
    @Override public void onInputDeviceRemoved(int id) { updateDevices(); }

    static boolean isPhysicalKeyboard(InputDevice device) {
        return device != null && !device.isVirtual()
                && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    private void updateDevices() {
        if (deviceList == null) return;
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (inputManager != null) {
            for (int id : inputManager.getInputDeviceIds()) {
                InputDevice device = inputManager.getInputDevice(id);
                if (isPhysicalKeyboard(device)) names.add(device.getName());
            }
        }
        deviceList.removeAllViews();
        if (names.isEmpty()) {
            TextView empty = text("没有可连接键盘", 13, RemoteKeyboardPanel.SECONDARY_TEXT);
            empty.setGravity(Gravity.CENTER);
            deviceList.addView(empty, new LinearLayout.LayoutParams(-1, dp(44)));
        } else {
            for (String name : names) {
                TextView connected = text(name, 14, RemoteKeyboardPanel.FOREGROUND);
                connected.setPadding(dp(10), 0, dp(10), 0);
                connected.setGravity(Gravity.CENTER_VERTICAL);
                deviceList.addView(connected, new LinearLayout.LayoutParams(-1, dp(38)));
            }
        }
    }

    private int dp(float size) {
        return Math.round(context.getResources().getDisplayMetrics().density * size);
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private TextView text(String value, int size, int color) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }
}
