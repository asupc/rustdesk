package com.uurustdesk;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;

/** 每个触点和宏各自持有输入，最后一个持有者松开时才向被控端释放。 */
final class KeyMappingInput {
    interface Output {
        void key(Object owner, int code, boolean down);
        void button(int button, boolean down);
        void gamepad(String label, boolean down);
        void stick(boolean right, float x, float y);
        void keyboard();
    }

    private final Output output;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final IdentityHashMap<Object, LinkedHashMap<String, Press>> held = new IdentityHashMap<>();
    private final IdentityHashMap<KeyMappingPlan.Key, Macro> macros = new IdentityHashMap<>();

    KeyMappingInput(Output output) { this.output = output; }

    void set(Object owner, List<String> labels) {
        LinkedHashMap<String, Press> current = held.get(owner);
        if (current != null) {
            ArrayList<String> previous = new ArrayList<>(current.keySet());
            for (int i = previous.size() - 1; i >= 0; i--) {
                String label = previous.get(i);
                if (!labels.contains(label)) set(owner, label, false);
            }
        }
        // 组合键的修饰键先于普通键按下。
        for (int pass = 0; pass < 2; pass++) {
            for (String label : labels) {
                if ((RemoteKeyboard.modifierFor(KeyMappingKeys.code(label)) != 0) == (pass == 0)) {
                    set(owner, label, true);
                }
            }
        }
    }

    void release(Object owner) { set(owner, java.util.Collections.emptyList()); }

    private void set(Object owner, String label, boolean down) {
        int button = KeyMappingKeys.mouse(label);
        boolean gamepad = KeyMappingKeys.gamepad(label);
        int code = KeyMappingKeys.code(label);
        if (button == 0 && code == 0 && !gamepad) return;
        String normalized = button != 0 ? "mouse:" + button : gamepad ? label : "key:" + code;
        LinkedHashMap<String, Press> current = held.get(owner);
        if (down) {
            if (current == null) {
                current = new LinkedHashMap<>();
                held.put(owner, current);
            }
            if (current.containsKey(label)) return;
            Object token = new Object();
            boolean first = !isHeld(normalized);
            current.put(label, new Press(normalized, token));
            if (code != 0) output.key(token, code, true);
            else if (first && button != 0) output.button(button, true);
            else if (first && gamepad) output.gamepad(label, true);
        } else if (current != null) {
            Press press = current.remove(label);
            if (press == null) return;
            if (current.isEmpty()) held.remove(owner);
            if (code != 0) output.key(press.token(), code, false);
            else if (!isHeld(normalized)) {
                if (button != 0) output.button(button, false);
                else output.gamepad(label, false);
            }
        }
    }

    private boolean isHeld(String value) {
        for (LinkedHashMap<String, Press> mapping : held.values()) {
            for (Press press : mapping.values()) {
                if (press.normalized().equals(value)) return true;
            }
        }
        return false;
    }

    void stick(boolean right, float x, float y) { output.stick(right, x, y); }

    void runMacro(KeyMappingPlan.Key key) {
        Macro previous = macros.remove(key);
        if (previous != null) previous.stop();
        if (key.steps.isEmpty()) return;
        Macro macro = new Macro(key);
        macros.put(key, macro);
        handler.post(macro);
    }

    void releaseAll() {
        for (Macro macro : macros.values()) macro.stop();
        macros.clear();
        for (Object owner : new ArrayList<>(held.keySet())) release(owner);
        output.stick(false, 0, 0);
        output.stick(true, 0, 0);
    }

    private record Press(String normalized, Object token) { }

    private final class Macro implements Runnable {
        private final KeyMappingPlan.Key key;
        private final Object tap = new Object();
        private int index;
        private int afterTap = -1;

        Macro(KeyMappingPlan.Key key) { this.key = key; }

        @Override public void run() {
            if (afterTap >= 0) {
                release(tap);
                int wait = afterTap;
                afterTap = -1;
                handler.postDelayed(this, wait);
                return;
            }
            if (index >= key.steps.size()) {
                if (!held.containsKey(this)) macros.remove(key);
                return;
            }
            KeyMappingPlan.Step step = key.steps.get(index++);
            List<String> labels = KeyMappingKeys.labels(step.label());
            switch (step.action()) {
                case DOWN -> labels.forEach(label -> set(this, label, true));
                case UP -> {
                    for (int i = labels.size() - 1; i >= 0; i--) {
                        String label = labels.get(i);
                        set(this, label, false);
                        // 允许释放前一个执行完毕但特意保留的宏按键。
                        for (Macro previous : new ArrayList<>(macros.values())) {
                            if (previous != this && previous.index >= previous.key.steps.size() && previous.afterTap < 0) {
                                set(previous, label, false);
                                if (!held.containsKey(previous)) macros.remove(previous.key);
                            }
                        }
                    }
                }
                case TAP -> {
                    if (step.label().equals("keyboard_switch")) {
                        macros.remove(key);
                        stop();
                        output.keyboard();
                        return;
                    }
                    set(tap, labels);
                    afterTap = Math.max(0, step.delay() - 40);
                    handler.postDelayed(this, 40);
                    return;
                }
                case WAIT -> { }
            }
            handler.postDelayed(this, step.delay());
        }

        void stop() {
            handler.removeCallbacks(this);
            release(tap);
            release(this);
        }
    }
}
