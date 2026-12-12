package com.uurustdesk;

import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** 在 UU 方案中使用原始键名，在会话中复用已有的 RustDesk 键盘编码。 */
final class KeyMappingKeys {
    record Choice(String label, String title) { }
    record Group(String title, List<Choice> keys) { }

    static final List<Group> GROUPS = createGroups();
    static final List<Choice> GAMEPAD = Arrays.asList(
            new Choice("gamepad_a", "A"), new Choice("gamepad_b", "B"), new Choice("gamepad_x", "X"),
            new Choice("gamepad_y", "Y"), new Choice("gamepad_lb", "LB"), new Choice("gamepad_rb", "RB"),
            new Choice("gamepad_lt", "LT"), new Choice("gamepad_rt", "RT"), new Choice("gamepad_ls", "LS"),
            new Choice("gamepad_rs", "RS"), new Choice("gamepad_back", "Back"), new Choice("gamepad_start", "Start"),
            new Choice("gamepad_xbox", "Xbox"), new Choice("gamepad_dpad_up", "↑"),
            new Choice("gamepad_dpad_left", "←"), new Choice("gamepad_dpad_down", "↓"),
            new Choice("gamepad_dpad_right", "→"));

    static final String WASD = "W+A+S+D";
    static final String ARROWS = "DPAD_UP+DPAD_LEFT+DPAD_DOWN+DPAD_RIGHT";
    static final String GAMEPAD_ARROWS = "gamepad_dpad_up+gamepad_dpad_left+gamepad_dpad_down+gamepad_dpad_right";
    static final String GAMEPAD_LEFT = "gamepad_left_stick";
    static final String GAMEPAD_RIGHT = "gamepad_right_stick";

    private KeyMappingKeys() { }

    static int code(String label) {
        String name = label.toUpperCase(Locale.ROOT);
        if (name.startsWith("KEYCODE_")) name = name.substring(8);
        name = switch (name) {
            case "ESC" -> "ESCAPE";
            case "RETURN" -> "ENTER";
            case "UP", "ARROW_UP" -> "DPAD_UP";
            case "DOWN", "ARROW_DOWN" -> "DPAD_DOWN";
            case "LEFT", "ARROW_LEFT" -> "DPAD_LEFT";
            case "RIGHT", "ARROW_RIGHT" -> "DPAD_RIGHT";
            case "SHIFT", "LEFT_SHIFT" -> "SHIFT_LEFT";
            case "RIGHT_SHIFT" -> "SHIFT_RIGHT";
            case "CTRL", "CONTROL", "LEFT_CTRL" -> "CTRL_LEFT";
            case "RIGHT_CTRL" -> "CTRL_RIGHT";
            case "ALT", "LEFT_ALT" -> "ALT_LEFT";
            case "RIGHT_ALT" -> "ALT_RIGHT";
            case "WIN", "WIN_LEFT", "WINDOWS", "SUPER" -> "META_LEFT";
            case "WIN_RIGHT" -> "META_RIGHT";
            case "BACKSPACE", "BACK" -> "DEL";
            case "DELETE" -> "FORWARD_DEL";
            case "HOME" -> "MOVE_HOME";
            case "END" -> "MOVE_END";
            case "PRINT_SCREEN" -> "SYSRQ";
            case "PAUSE" -> "BREAK";
            case "`", "~" -> "GRAVE";
            case "-" -> "MINUS";
            case "=" -> "EQUALS";
            case "[" -> "LEFT_BRACKET";
            case "]" -> "RIGHT_BRACKET";
            case "\\" -> "BACKSLASH";
            case ";" -> "SEMICOLON";
            case "'" -> "APOSTROPHE";
            case "," -> "COMMA";
            case "." -> "PERIOD";
            case "/" -> "SLASH";
            default -> name;
        };
        int code = KeyEvent.keyCodeFromString("KEYCODE_" + name);
        return RemoteKeyboard.windowsKey(code) == null ? KeyEvent.KEYCODE_UNKNOWN : code;
    }

    static int mouse(String name) {
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "MOUSE_PRIMARY", "MOUSE_LEFT" -> 1;
            case "MOUSE_SECONDARY", "MOUSE_RIGHT" -> 2;
            case "MOUSE_TERTIARY", "MOUSE_MIDDLE" -> 3;
            case "MOUSE_BACK", "MOUSE_X1" -> 4;
            case "MOUSE_FORWARD", "MOUSE_X2" -> 5;
            default -> 0;
        };
    }

    static boolean gamepad(String label) { return label.startsWith("gamepad_"); }

    static String title(String label) {
        if (label.isEmpty()) return "";
        for (Group group : GROUPS) {
            for (Choice choice : group.keys()) if (choice.label().equals(label)) return choice.title();
        }
        for (Choice choice : GAMEPAD) if (choice.label().equals(label)) return choice.title();
        return label;
    }

    static List<String> labels(String value) {
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        for (String label : value.split("\\+", -1)) {
            if (!label.trim().isEmpty()) labels.add(label.trim());
        }
        return new ArrayList<>(labels);
    }

    static String titles(String labels) {
        ArrayList<String> result = new ArrayList<>();
        for (String token : labels(labels)) result.add(title(token));
        return String.join("+", result);
    }

    static String[] directions(String labels) {
        String[] parts = labels.split("\\+", -1);
        String[] result = new String[4];
        for (int i = 0; i < result.length; i++) result[i] = i < parts.length ? parts[i] : "";
        return result;
    }

    private static List<Group> createGroups() {
        ArrayList<Choice> letters = new ArrayList<>();
        for (char letter : "QWERTYUIOPASDFGHJKLZXCVBNM".toCharArray()) {
            letters.add(new Choice(String.valueOf(letter), String.valueOf(letter)));
        }
        ArrayList<Choice> numbers = new ArrayList<>();
        ArrayList<Choice> functions = new ArrayList<>();
        functions.add(new Choice("ESCAPE", "Esc"));
        ArrayList<Choice> numpad = new ArrayList<>();
        for (int i = 0; i <= 9; i++) {
            String number = Integer.toString((i + 1) % 10);
            numbers.add(new Choice(number, number));
            numpad.add(new Choice("NUMPAD_" + i, Integer.toString(i)));
        }
        for (int i = 1; i <= 12; i++) functions.add(new Choice("F" + i, "F" + i));
        numpad.addAll(Arrays.asList(new Choice("NUM_LOCK", "NumLk"), new Choice("NUMPAD_DIVIDE", "/"),
                new Choice("NUMPAD_MULTIPLY", "*"), new Choice("NUMPAD_SUBTRACT", "-"),
                new Choice("NUMPAD_ADD", "+"), new Choice("NUMPAD_DOT", "."), new Choice("NUMPAD_ENTER", "Enter")));
        return Arrays.asList(new Group("鼠标按键", Arrays.asList(new Choice("MOUSE_PRIMARY", "左键"),
                        new Choice("MOUSE_SECONDARY", "右键"), new Choice("MOUSE_TERTIARY", "中键"),
                        new Choice("MOUSE_BACK", "下侧键"), new Choice("MOUSE_FORWARD", "上侧键"))),
                new Group("字母", letters), new Group("数字", numbers), new Group("功能键", functions),
                new Group("常用按键", Arrays.asList(new Choice("TAB", "Tab"), new Choice("CAPS_LOCK", "Caps"),
                        new Choice("SHIFT_LEFT", "Shift"), new Choice("SHIFT_RIGHT", "右Shift"),
                        new Choice("CTRL_LEFT", "Ctrl"), new Choice("CTRL_RIGHT", "右Ctrl"),
                        new Choice("ALT_LEFT", "Alt"), new Choice("ALT_RIGHT", "右Alt"), new Choice("META_LEFT", "Win"),
                        new Choice("META_RIGHT", "右Win"), new Choice("SPACE", "Space"), new Choice("DEL", "Backspace"),
                        new Choice("ENTER", "Enter"), new Choice("INSERT", "Insert"), new Choice("FORWARD_DEL", "Del"),
                        new Choice("MOVE_HOME", "Home"), new Choice("MOVE_END", "End"), new Choice("PAGE_UP", "PgUp"),
                        new Choice("PAGE_DOWN", "PgDn"), new Choice("DPAD_UP", "↑"), new Choice("DPAD_LEFT", "←"),
                        new Choice("DPAD_DOWN", "↓"), new Choice("DPAD_RIGHT", "→"),
                        new Choice("SYSRQ", "PrtSc"), new Choice("SCROLL_LOCK", "ScrLk"), new Choice("BREAK", "Pause"))),
                new Group("符号", Arrays.asList(new Choice("GRAVE", "`"), new Choice("MINUS", "-"), new Choice("EQUALS", "="),
                        new Choice("LEFT_BRACKET", "["), new Choice("RIGHT_BRACKET", "]"), new Choice("BACKSLASH", "\\"),
                        new Choice("SEMICOLON", ";"), new Choice("APOSTROPHE", "'"), new Choice("COMMA", ","),
                        new Choice("PERIOD", "."), new Choice("SLASH", "/"))), new Group("数字小键盘", numpad));
    }
}
