package com.uurustdesk;

/** 将触屏手柄的按键与左右摇杆汇总成一份 XInput 状态。 */
final class KeyMappingGamepad {
    private final NativeSession session;
    private boolean enabled;
    private int buttons, leftTrigger, rightTrigger, leftX, leftY, rightX, rightY;

    KeyMappingGamepad(NativeSession session) { this.session = session; }

    void setEnabled(boolean value) {
        if (enabled == value) return;
        if (enabled) reset();
        enabled = value;
        if (enabled) send();
    }

    void reset() {
        buttons = leftTrigger = rightTrigger = leftX = leftY = rightX = rightY = 0;
        if (enabled) session.command("key_mapping_gamepad_reset", "", 0, 0, 0);
    }

    void button(String label, boolean down) {
        if (!enabled) return;
        int mask = switch (label) {
            case "gamepad_dpad_up", "gamepad_up" -> 0x0001;
            case "gamepad_dpad_down", "gamepad_down" -> 0x0002;
            case "gamepad_dpad_left", "gamepad_left" -> 0x0004;
            case "gamepad_dpad_right", "gamepad_right" -> 0x0008;
            case "gamepad_start" -> 0x0010;
            case "gamepad_back" -> 0x0020;
            case "gamepad_ls" -> 0x0040;
            case "gamepad_rs" -> 0x0080;
            case "gamepad_lb" -> 0x0100;
            case "gamepad_rb" -> 0x0200;
            case "gamepad_xbox", "gamepad_ps" -> 0x0400;
            case "gamepad_a" -> 0x1000;
            case "gamepad_b" -> 0x2000;
            case "gamepad_x" -> 0x4000;
            case "gamepad_y" -> 0x8000;
            default -> 0;
        };
        if (mask != 0) buttons = down ? buttons | mask : buttons & ~mask;
        else if ("gamepad_lt".equals(label)) leftTrigger = down ? 255 : 0;
        else if ("gamepad_rt".equals(label)) rightTrigger = down ? 255 : 0;
        else return;
        send();
    }

    void stick(boolean right, float x, float y) {
        if (!enabled) return;
        int horizontal = Math.round(x * 32767f);
        int vertical = Math.round(-y * 32767f);
        if (right) {
            if (rightX == horizontal && rightY == vertical) return;
            rightX = horizontal;
            rightY = vertical;
        } else {
            if (leftX == horizontal && leftY == vertical) return;
            leftX = horizontal;
            leftY = vertical;
        }
        send();
    }

    private void send() {
        int digital = buttons | (leftTrigger << 16) | (rightTrigger << 24);
        int left = (leftX & 0xffff) | (leftY << 16);
        int right = (rightX & 0xffff) | (rightY << 16);
        session.command("key_mapping_gamepad", "", digital, left, right);
    }
}
