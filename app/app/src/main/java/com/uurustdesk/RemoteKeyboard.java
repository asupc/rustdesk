package com.uurustdesk;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.TextUtils;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.TextAttribute;
import android.widget.EditText;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RemoteKeyboard extends EditText {
    interface Output {
        void key(String name, int mode, int modifiers);
    }

    static final int ALT = 1;
    static final int CTRL = 2;
    static final int SHIFT = 4;
    static final int META = 8;
    static final int HOTKEY = ALT | CTRL | META;

    private static final int UP = 0;
    private static final int DOWN = 1;
    private static final int PRESS = 2;

    private record Held(String name, int modifier, int strokeModifiers) {}

    private static final class ImeSession {
        int lastUsedId;
        int composingLength;
    }

    private final Map<Object, Held> held = new LinkedHashMap<>();
    private final Set<Long> releasedPhysical = new HashSet<>();
    private final Set<Long> remappedPhysical = new HashSet<>();
    private final Output output;
    private final InputMethodManager inputMethods;
    private final InputDiagnostics diagnostics = new InputDiagnostics();
    private final Rect visibleFrame = new Rect();
    private final int[] windowLocation = new int[2];
    private RemoteKeyboardPanel panel;
    private boolean imeRequested;
    private int imeStartWidth;
    private int imeStartBottom;
    private boolean capsLock;
    private int imeRequestId;
    private int lastRetriedImeRequest = -1;
    private ImeSession imeSession;
    private int lastConnectionId;
    private ImeConnection imeConnection;
    private boolean macLayout;
    private boolean rightCtrlToMeta;
    private boolean altCapsToTab;
    private boolean rightAltToEscape;

    RemoteKeyboard(Context context, Output output) {
        super(context);
        this.output = output;
        inputMethods = context.getSystemService(InputMethodManager.class);
        // 与 UU 一样使用隐藏的标准编辑框，让系统完整维护候选词、组合区和光标。
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        setImeOptions(EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        setCursorVisible(false);
        setTextColor(Color.TRANSPARENT);
        setBackground(null);
        setPadding(0, 0, 0, 0);
        setLongClickable(false);
        setSaveEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    InputDiagnostics inputDiagnostics() {
        return diagnostics;
    }

    private void traceIme(String operation, int connection, int batch, boolean accepted) {
        if (diagnostics == null || !diagnostics.isEnabled()) return;
        Editable text = getText();
        int activeId = imeConnection == null ? 0 : imeConnection.id;
        diagnostics.record(operation, "连接=" + connection + " 使用中=" + activeId
                + " 批次=" + batch + " 接受=" + accepted + " 焦点=" + hasFocus()
                + " 长度=" + text.length() + " 光标=" + Selection.getSelectionStart(text)
                + ":" + Selection.getSelectionEnd(text) + " 组合="
                + BaseInputConnection.getComposingSpanStart(text) + ":"
                + BaseInputConnection.getComposingSpanEnd(text));
    }

    @Override protected void onFocusChanged(boolean focused, int direction, Rect previous) {
        super.onFocusChanged(focused, direction, previous);
        traceIme("编辑框焦点", 0, 0, focused);
    }

    void connectPanel(RemoteKeyboardPanel panel) {
        this.panel = panel;
    }

    void setPhysicalMappings(boolean mac, boolean rightCtrlToMeta, boolean altCapsToTab,
            boolean rightAltToEscape) {
        if (this.macLayout != mac || this.rightCtrlToMeta != rightCtrlToMeta
                || this.altCapsToTab != altCapsToTab || this.rightAltToEscape != rightAltToEscape) {
            releaseKeys();
        }
        this.macLayout = mac;
        this.rightCtrlToMeta = rightCtrlToMeta;
        this.altCapsToTab = altCapsToTab;
        this.rightAltToEscape = rightAltToEscape;
    }

    void show() {
        if (Build.VERSION.SDK_INT < 30 && !isImeOnScreen()) {
            View root = getRootView();
            root.getWindowVisibleDisplayFrame(visibleFrame);
            imeStartWidth = root.getWidth();
            imeStartBottom = visibleFrame.bottom;
        }
        boolean reopen = lastConnectionId != 0 && imeConnection == null;
        if (imeSession == null) imeSession = new ImeSession();
        setFocusableInTouchMode(true);
        boolean focused = requestFocus();
        traceIme("打开输入法", 0, 0, focused);
        if (!focused) {
            endImeInput();
            return;
        }
        imeRequested = true;
        int requestId = ++imeRequestId;
        post(() -> {
            if (requestId != imeRequestId || imeSession == null || !hasFocus()
                    || !isAttachedToWindow() || inputMethods == null) return;
            // 同一编辑框再次获得焦点时，系统可能仍持有收起前的连接。
            if (reopen) restartInputIfIdle(requestId, "重新打开输入法");
            inputMethods.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
        });
        postDelayed(() -> {
            if (requestId == imeRequestId) {
                imeRequested = false;
                if (panel != null) panel.updateImePage();
            }
        }, 500);
    }

    void hide() {
        traceIme("收起输入法", 0, 0, true);
        imeRequested = false;
        imeRequestId++;
        endImeInput();
        releaseKeys();
        if (inputMethods != null && getWindowToken() != null) {
            inputMethods.hideSoftInputFromWindow(getWindowToken(), 0);
        }
        setFocusable(false);
    }

    boolean isImeVisible() {
        return isImeOnScreen() || imeRequested;
    }

    boolean isImeOnScreen() {
        if (!isAttachedToWindow()) return false;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsets insets = getRootWindowInsets();
            if (insets != null) {
                if (insets.isVisible(WindowInsets.Type.ime())) {
                    imeRequested = false;
                    return true;
                }
                return false;
            }
        }
        // 旧版系统的根视图也可能被压缩，参考打开输入法前的可见底边。
        View root = getRootView();
        root.getWindowVisibleDisplayFrame(visibleFrame);
        root.getLocationOnScreen(windowLocation);
        int bottom = windowLocation[1] + root.getHeight();
        if (root.getWidth() == imeStartWidth) bottom = Math.max(bottom, imeStartBottom);
        int keyboardHeight = bottom - visibleFrame.bottom;
        if (keyboardHeight > 80 * getResources().getDisplayMetrics().density) {
            imeRequested = false;
            return true;
        }
        return false;
    }

    /** 返回输入法仍覆盖内容的高度，已经由窗口减掉的区域不会再计入。 */
    int getImeOverlap(View content) {
        content.getWindowVisibleDisplayFrame(visibleFrame);
        content.getLocationOnScreen(windowLocation);
        int overlap = windowLocation[1] + content.getHeight() - visibleFrame.bottom;
        return Math.max(0, Math.min(content.getHeight(), overlap));
    }

    void releaseKeys() {
        releaseHeld(false);
        if (panel != null) panel.clearPressedState();
    }

    void releasePanelKeys() {
        releaseHeld(true);
        if (panel != null) panel.clearPressedState();
    }

    private void releaseHeld(boolean panelOnly) {
        // 逆序松开，先结束普通按键，最后结束先前按下的修饰键。
        ArrayList<Object> owners = new ArrayList<>(held.keySet());
        for (int i = owners.size() - 1; i >= 0; i--) {
            Object owner = owners.get(i);
            if (owner instanceof Long physical) {
                if (panelOnly) continue;
                releasedPhysical.add(physical);
            }
            keyUp(owner, panelOnly ? heldModifiers() : 0);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) releaseKeys();
    }

    @Override protected void onDetachedFromWindow() {
        imeRequested = false;
        imeRequestId++;
        endImeInput();
        releaseKeys();
        releasedPhysical.clear();
        remappedPhysical.clear();
        super.onDetachedFromWindow();
    }

    private void restartInputIfIdle(int requestId, String reason) {
        if (requestId != imeRequestId || imeSession == null || imeConnection != null || !hasFocus()
                || !isAttachedToWindow() || inputMethods == null) return;
        diagnostics.record("请求重建输入连接", reason);
        inputMethods.restartInput(this);
    }

    private void endImeInput() {
        imeSession = null;
        if (imeConnection != null) imeConnection.closeConnection();
        getText().clear();
    }

    @Override public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        if (imeSession == null) return null;
        InputConnection target = super.onCreateInputConnection(outAttrs);
        if (target == null) {
            traceIme("创建输入连接", 0, 0, false);
            return null;
        }
        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
            outAttrs.imeOptions |= EditorInfo.IME_FLAG_NO_FULLSCREEN;
        }
        // 系统可以创建候选连接后继续使用原连接。创建时不切换编辑者，也不改动组合区。
        ImeConnection candidate;
        if (Build.VERSION.SDK_INT >= 34) candidate = new RangeImeConnection(target);
        else if (Build.VERSION.SDK_INT >= 33) candidate = new AttributeImeConnection(target);
        else candidate = new ImeConnection(target);
        traceIme("创建输入连接", candidate.id, 0, true);
        return candidate;
    }

    private class ImeConnection extends InputConnectionWrapper {
        private final int id = ++lastConnectionId;
        private final ImeSession session = imeSession;
        private boolean closed;
        private int batchDepth;
        private boolean edited;

        ImeConnection(InputConnection target) {
            super(target, false);
        }

        final boolean acceptEdit(String operation) {
            if (closed || session != imeSession || id < session.lastUsedId) {
                traceIme("过期输入连接 " + operation, id, batchDepth, false);
                return false;
            }
            if (imeConnection != this) {
                // 首次收到编辑回调才接手。已实际使用的旧连接先结束自己的批次。
                if (imeConnection != null) imeConnection.closeConnection();
                imeConnection = this;
                session.lastUsedId = id;
                int composingLength = session.composingLength;
                session.composingLength = 0;
                if (composingLength > 0 && composingLength <= getText().length()) {
                    super.setComposingRegion(0, composingLength);
                }
                traceIme("输入法使用连接 " + operation, id, batchDepth, true);
            }
            return true;
        }

        final boolean acceptInput(String operation) {
            if (acceptEdit(operation)) return true;
            int requestId = imeRequestId;
            if (imeSession != null && imeConnection == null && hasFocus()
                    && lastRetriedImeRequest != requestId) {
                // 只有旧连接实际送来输入才补一次重建，清理回调不会触发重绑。
                lastRetriedImeRequest = requestId;
                int connectionId = lastConnectionId;
                post(() -> {
                    if (connectionId == lastConnectionId) {
                        restartInputIfIdle(requestId, "输入法仍在使用过期连接");
                    }
                });
            }
            return false;
        }

        final boolean afterEdit(String operation, boolean accepted) {
            traceIme(operation, id, batchDepth, accepted);
            if (accepted) {
                edited = true;
                publishEdits();
            }
            return accepted;
        }

        final boolean afterCommit(String operation, CharSequence value, boolean accepted) {
            Editable pending = getText();
            if (accepted && value.length() > 0 && (pending.length() == 0 || TextUtils.equals(pending, value))) {
                // 显式提交确认了整个编辑区，即使编辑器已消费文字，也可直接使用回调参数。
                BaseInputConnection.removeComposingSpans(pending);
                if (batchDepth == 0 || pending.length() == 0) {
                    traceIme(operation, id, batchDepth, true);
                    String committed = value.toString();
                    pending.clear();
                    sendImeText(committed);
                    return true;
                }
            }
            // 批次内保留编辑区，后续范围替换仍然使用输入法给出的位置。
            return afterEdit(operation, accepted);
        }

        private void publishEdits() {
            if (!edited) return;
            if (batchDepth != 0) {
                traceIme("等待批次结束", id, batchDepth, true);
                return;
            }
            flushConfirmed();
        }

        private void flushConfirmed() {
            edited = false;
            sendCommittedPrefix();
        }

        private void sendCommittedPrefix() {
            // 标准编辑框负责更新输入法状态，只转发组合区前已经确认的文字。
            Editable pending = getText();
            int composingStart = BaseInputConnection.getComposingSpanStart(pending);
            int end = composingStart < 0 ? pending.length() : composingStart;
            if (end == 0) return;
            String committed = TextUtils.substring(pending, 0, end);
            pending.delete(0, end);
            sendImeText(committed);
        }

        @Override public boolean beginBatchEdit() {
            if (!acceptEdit("beginBatchEdit")) return false;
            boolean accepted = super.beginBatchEdit();
            if (accepted) batchDepth++;
            traceIme("beginBatchEdit", id, batchDepth, accepted);
            return accepted;
        }

        @Override public boolean endBatchEdit() {
            if (batchDepth == 0 || !acceptEdit("endBatchEdit")) return false;
            boolean accepted = super.endBatchEdit();
            if (batchDepth > 0) batchDepth--;
            traceIme("endBatchEdit", id, batchDepth, accepted);
            publishEdits();
            return accepted;
        }

        @Override public boolean commitText(CharSequence text, int newCursorPosition) {
            return text != null && acceptInput("commitText")
                    && afterCommit("commitText 字符数=" + text.length(), text,
                            super.commitText(text, newCursorPosition));
        }

        @Override public boolean commitCompletion(CompletionInfo completion) {
            return completion != null && commitText(completion.getText(), 1);
        }

        @Override public boolean setComposingText(CharSequence text, int newCursorPosition) {
            return text != null && acceptInput("setComposingText")
                    && afterEdit("setComposingText 字符数=" + text.length(),
                            super.setComposingText(text, newCursorPosition));
        }

        @Override public boolean setComposingRegion(int start, int end) {
            return acceptEdit("setComposingRegion")
                    && afterEdit("setComposingRegion", super.setComposingRegion(start, end));
        }

        @Override public boolean setSelection(int start, int end) {
            return acceptEdit("setSelection") && afterEdit("setSelection", super.setSelection(start, end));
        }

        @Override public boolean finishComposingText() {
            return acceptEdit("finishComposingText")
                    && afterEdit("finishComposingText", super.finishComposingText());
        }

        @Override public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (!acceptInput("deleteSurroundingText")) return false;
            if (getText().length() > 0) {
                return afterEdit("deleteSurroundingText", super.deleteSurroundingText(beforeLength, afterLength));
            }
            sendDeletion(beforeLength, afterLength);
            return true;
        }

        @Override public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            if (!acceptInput("deleteSurroundingTextInCodePoints")) return false;
            if (getText().length() > 0) {
                return afterEdit("deleteSurroundingTextInCodePoints",
                        super.deleteSurroundingTextInCodePoints(beforeLength, afterLength));
            }
            sendDeletion(beforeLength, afterLength);
            return true;
        }

        @Override public boolean performEditorAction(int actionCode) {
            if (!acceptInput("performEditorAction")) return false;
            traceIme("performEditorAction", id, batchDepth, true);
            finishComposingText();
            sendCommittedPrefix();
            press("VK_ENTER", 0);
            return true;
        }

        final boolean handleEditingKey(KeyEvent event) {
            if (event.getAction() == KeyEvent.ACTION_MULTIPLE && event.getCharacters() != null) {
                return commitText(event.getCharacters(), 1);
            }
            int code = event.getKeyCode();
            if (code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER
                    && code != KeyEvent.KEYCODE_DEL && code != KeyEvent.KEYCODE_FORWARD_DEL) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) return true;
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (code == KeyEvent.KEYCODE_DEL || code == KeyEvent.KEYCODE_FORWARD_DEL) {
                if (getText().length() > 0) afterEdit("软键盘删除", editLocalKey(event));
                else sendDeletion(code == KeyEvent.KEYCODE_DEL ? 1 : 0,
                        code == KeyEvent.KEYCODE_FORWARD_DEL ? 1 : 0);
            } else performEditorAction(EditorInfo.IME_ACTION_NONE);
            return true;
        }

        @Override public boolean sendKeyEvent(KeyEvent event) {
            if (event == null || !acceptInput("sendKeyEvent")) return false;
            traceIme("sendKeyEvent", id, batchDepth, true);
            if (handleEditingKey(event)) return true;
            sendCommittedPrefix();
            return handle(event) || super.sendKeyEvent(event);
        }

        @Override public void closeConnection() {
            if (closed) return;
            closed = true;
            boolean used = imeConnection == this;
            traceIme("关闭输入连接", id, batchDepth, used);
            // 未采用的候选没有开始编辑，不能让它的关闭清掉共用编辑框中正在组的词。
            if (!used) return;
            imeConnection = null;
            flushConfirmed();
            boolean handingOver = session == imeSession && id < lastConnectionId && hasFocus();
            // 底层关闭会移除组合标记。在同一编辑框换连接时保留组合区，新连接接手续编。
            session.composingLength = handingOver
                    ? Math.max(0, BaseInputConnection.getComposingSpanEnd(getText())) : 0;
            super.closeConnection();
            if (!handingOver) getText().clear();
        }
    }

    @TargetApi(33)
    private class AttributeImeConnection extends ImeConnection {
        AttributeImeConnection(InputConnection target) {
            super(target);
        }

        @Override public boolean commitText(CharSequence text, int newCursorPosition,
                TextAttribute textAttribute) {
            return text != null && acceptInput("commitText")
                    && afterCommit("commitText(TextAttribute) 字符数=" + text.length(), text,
                            super.commitText(text, newCursorPosition, textAttribute));
        }

        @Override public boolean setComposingText(CharSequence text, int newCursorPosition,
                TextAttribute textAttribute) {
            return text != null && acceptInput("setComposingText")
                    && afterEdit("setComposingText(TextAttribute) 字符数=" + text.length(),
                            super.setComposingText(text, newCursorPosition, textAttribute));
        }

        @Override public boolean setComposingRegion(int start, int end, TextAttribute textAttribute) {
            return acceptEdit("setComposingRegion") && afterEdit("setComposingRegion(TextAttribute)",
                    super.setComposingRegion(start, end, textAttribute));
        }
    }

    @TargetApi(34)
    private final class RangeImeConnection extends AttributeImeConnection {
        RangeImeConnection(InputConnection target) {
            super(target);
        }

        @Override public boolean replaceText(int start, int end, CharSequence text, int newCursorPosition,
                TextAttribute textAttribute) {
            if (start < 0 || end < 0 || text == null || !acceptInput("replaceText")) return false;
            // 交给标准编辑器一次完成替换，避免替换途中把原来的拼音提前发送。
            return afterCommit("replaceText 范围=" + start + ":" + end + " 字符数=" + text.length(), text,
                    super.replaceText(start, end, text, newCursorPosition, textAttribute));
        }
    }

    private boolean editLocalKey(KeyEvent event) {
        return super.onKeyDown(event.getKeyCode(), event);
    }

    private void sendImeText(String text) {
        if (text.isEmpty()) return;
        diagnostics.record("已确认文字", "字符数=" + text.length());
        // 与电脑键盘共用按键入口。一次短按传一个完整码点，中文和表情也保留原值。
        for (int start = 0; start < text.length();) {
            int codePoint = text.codePointAt(start);
            int next = start + Character.charCount(codePoint);
            String key = switch (codePoint) {
                case ' ' -> "VK_SPACE";
                case '\t' -> "VK_TAB";
                case '\r', '\n' -> "VK_ENTER";
                default -> text.substring(start, next);
            };
            press(key, 0);
            if (codePoint == '\r' && next < text.length() && text.charAt(next) == '\n') next++;
            start = next;
        }
    }

    private void sendDeletion(int before, int after) {
        for (int i = 0; i < Math.min(before, 64); i++) output.key("VK_BACK", PRESS, 0);
        for (int i = 0; i < Math.min(after, 64); i++) output.key("VK_DELETE", PRESS, 0);
    }

    int heldModifiers() {
        int modifiers = 0;
        for (Held key : held.values()) modifiers |= key.modifier();
        return modifiers;
    }

    boolean isCapsLock() {
        return capsLock;
    }

    void panelDown(Object owner, int code, String normal, String shifted, boolean forceShift) {
        int strokeModifiers = selectedModifiers() | (forceShift ? SHIFT : 0);
        int modifiers = heldModifiers() | panelModifiers() | strokeModifiers;
        int modifier = modifierFor(code);
        if (code == KeyEvent.KEYCODE_CAPS_LOCK) changeCapsLock();
        String name = windowsKey(code);
        if (normal != null && (modifiers & HOTKEY) == 0) {
            boolean useShift = (modifiers & SHIFT) != 0;
            if (Character.isLetter(normal.charAt(0))) useShift ^= capsLock;
            name = useShift && shifted != null ? shifted : normal;
        }
        if (name != null) keyDown(owner, name, modifier, modifiers, strokeModifiers);
    }

    void panelRepeat(Object owner) {
        Held key = held.get(owner);
        if (key != null) {
            output.key(key.name(), DOWN, heldModifiers() | panelModifiers() | key.strokeModifiers());
        }
    }

    void panelUp(Object owner) {
        keyUp(owner, heldModifiers() | panelModifiers());
    }

    void shortcut(List<Integer> codes) {
        // 先清理面板里的组合键，避免影响这一条快捷键。
        releasePanelKeys();
        int modifiers = 0;
        int keyCode = KeyEvent.KEYCODE_UNKNOWN;
        int ordinaryKeys = 0;
        boolean needsSpecificSide = false;
        for (int code : codes) {
            int modifier = modifierFor(code);
            modifiers |= modifier;
            if (modifier == 0) {
                keyCode = code;
                ordinaryKeys++;
            } else if (code == KeyEvent.KEYCODE_CTRL_RIGHT || code == KeyEvent.KEYCODE_ALT_RIGHT
                    || code == KeyEvent.KEYCODE_SHIFT_RIGHT || code == KeyEvent.KEYCODE_META_RIGHT) {
                needsSpecificSide = true;
            }
        }
        if (ordinaryKeys == 1 && keyCode == KeyEvent.KEYCODE_FORWARD_DEL
                && modifiers == (CTRL | ALT) && !macLayout) {
            press("CTRL_ALT_DEL", 0);
            return;
        }
        if (ordinaryKeys == 1 && !needsSpecificSide) {
            String name = windowsKey(keyCode);
            if (name == null) return;
            if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK) changeCapsLock();
            press(name, modifiers);
            return;
        }
        ArrayList<Object> owners = new ArrayList<>(codes.size());
        // 多个普通键或明确指定了右侧修饰键时，依次按下并逆序松开。
        for (boolean modifierPass : new boolean[]{true, false}) {
            for (int code : codes) {
                int modifier = modifierFor(code);
                if ((modifier != 0) != modifierPass) continue;
                String name = windowsKey(code);
                if (name == null) continue;
                Object owner = new Object();
                if (code == KeyEvent.KEYCODE_CAPS_LOCK) changeCapsLock();
                owners.add(owner);
                keyDown(owner, name, modifier, heldModifiers(), 0);
            }
        }
        for (int i = owners.size() - 1; i >= 0; i--) keyUp(owners.get(i), heldModifiers());
    }

    private void press(String name, int modifiers) {
        output.key(name, PRESS, modifiers);
    }

    private void changeCapsLock() {
        capsLock = !capsLock;
        if (panel != null) panel.updateKeyLabels();
    }

    private int panelModifiers() {
        return panel == null ? 0 : panel.activeModifiers();
    }

    private int selectedModifiers() {
        return panel == null ? 0 : panel.selectedModifiers();
    }

    void mappingKey(Object owner, int code, boolean down) {
        if (!down) {
            keyUp(owner, heldModifiers() | panelModifiers());
        } else if (!held.containsKey(owner)) {
            String name = windowsKey(code);
            if (name != null) {
                if (code == KeyEvent.KEYCODE_CAPS_LOCK) changeCapsLock();
                keyDown(owner, name, modifierFor(code), heldModifiers() | panelModifiers(), 0);
            }
        }
        if (panel != null) panel.updateKeyLabels();
    }

    private void keyDown(Object owner, String name, int modifier, int modifiers, int strokeModifiers) {
        boolean alreadyHeld = held.values().stream().anyMatch(key -> key.name().equals(name));
        held.put(owner, new Held(name, modifier, strokeModifiers));
        if (!alreadyHeld) output.key(name, DOWN, modifiers & ~modifier);
    }

    private boolean keyUp(Object owner, int modifiers) {
        Held key = held.remove(owner);
        if (key == null) return false;
        if (held.values().stream().noneMatch(other -> other.name().equals(key.name()))) {
            output.key(key.name(), UP, modifiers & ~key.modifier());
        }
        return true;
    }

    boolean handle(KeyEvent event) {
        // 部分输入法通过 Activity 派发软键盘事件，组合中的退格应先编辑本地候选词。
        if (hasFocus() && imeConnection != null
                && event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD
                && imeConnection.handleEditingKey(event)) return true;
        int rawCode = event.getKeyCode();
        long owner = physicalOwner(event, rawCode);
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean released = releasedPhysical.remove(owner);
            int modifiers = physicalModifiers(event) | heldModifiers() | panelModifiers();
            remappedPhysical.remove(owner);
            boolean consumed = keyUp(owner, modifiers);
            if (consumed && panel != null) panel.updateKeyLabels();
            return consumed || released;
        }
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE && event.getCharacters() != null) {
            sendImeText(event.getCharacters());
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getRepeatCount() == 0) releasedPhysical.remove(owner);
        else if (releasedPhysical.contains(owner)) return true;

        int code = remapPhysicalCode(event);
        if (code != rawCode) remappedPhysical.add(owner);
        int modifiers = physicalModifiers(event) | heldModifiers() | panelModifiers();
        Held key = held.get(owner);
        if (key != null) {
            if (key.modifier() == 0 && code != KeyEvent.KEYCODE_CAPS_LOCK && code != KeyEvent.KEYCODE_NUM_LOCK) {
                output.key(key.name(), DOWN, modifiers | key.strokeModifiers());
            }
            return true;
        }

        String name = windowsKey(code);
        int modifier = modifierFor(code);
        if (rawCode == code && (modifiers & HOTKEY) == 0 && (name == null || isPrintableKey(code))) {
            // Legacy 字符事件需要已经应用 Shift、大小写和本地键盘布局的字符。
            int metaState = physicalMetaState(event);
            if ((panelModifiers() & SHIFT) != 0) metaState |= KeyEvent.META_SHIFT_ON;
            int unicode = event.getUnicodeChar(metaState);
            if (isPrintable(unicode)) name = new String(Character.toChars(unicode));
        }
        if (name == null) return false;
        if (code == KeyEvent.KEYCODE_CAPS_LOCK) changeCapsLock();
        keyDown(owner, name, modifier, modifiers, modifier == 0 ? selectedModifiers() : 0);
        if (panel != null) {
            if (modifier == 0) panel.consumeOneShotModifiers();
            panel.updateKeyLabels();
        }
        return true;
    }

    private int remapPhysicalCode(KeyEvent event) {
        int code = event.getKeyCode();
        InputDevice device = event.getDevice();
        if (device == null || device.isVirtual()) return code;
        if (rightCtrlToMeta && code == KeyEvent.KEYCODE_CTRL_RIGHT) {
            return macLayout ? KeyEvent.KEYCODE_META_LEFT : KeyEvent.KEYCODE_META_RIGHT;
        }
        if (rightAltToEscape && code == KeyEvent.KEYCODE_ALT_RIGHT) return KeyEvent.KEYCODE_ESCAPE;
        if (altCapsToTab && code == KeyEvent.KEYCODE_CAPS_LOCK
                && ((physicalModifiers(event) | heldModifiers()) & ALT) != 0) return KeyEvent.KEYCODE_TAB;
        return code;
    }

    private int physicalModifiers(KeyEvent event) {
        int state = physicalMetaState(event);
        return ((state & KeyEvent.META_ALT_ON) != 0 ? ALT : 0)
                | ((state & KeyEvent.META_CTRL_ON) != 0 ? CTRL : 0)
                | ((state & KeyEvent.META_SHIFT_ON) != 0 ? SHIFT : 0)
                | ((state & KeyEvent.META_META_ON) != 0 ? META : 0);
    }

    private int physicalMetaState(KeyEvent event) {
        int state = event.getMetaState();
        if (remappedPhysical.contains(physicalOwner(event, KeyEvent.KEYCODE_ALT_RIGHT))) {
            state &= ~KeyEvent.META_ALT_RIGHT_ON;
            if ((state & KeyEvent.META_ALT_LEFT_ON) == 0) state &= ~KeyEvent.META_ALT_ON;
        }
        if (remappedPhysical.contains(physicalOwner(event, KeyEvent.KEYCODE_CTRL_RIGHT))) {
            state &= ~KeyEvent.META_CTRL_RIGHT_ON;
            if ((state & KeyEvent.META_CTRL_LEFT_ON) == 0) state &= ~KeyEvent.META_CTRL_ON;
        }
        return KeyEvent.normalizeMetaState(state);
    }

    private static long physicalOwner(KeyEvent event, int code) {
        return ((long) event.getDeviceId() << 32) | (code & 0xffffffffL);
    }

    private static boolean isPrintable(int unicode) {
        return unicode > 0 && Character.isValidCodePoint(unicode) && !Character.isISOControl(unicode);
    }

    private static boolean isPrintableKey(int code) {
        return (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z)
                || (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9)
                || switch (code) {
                    case KeyEvent.KEYCODE_GRAVE, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS,
                         KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_RIGHT_BRACKET,
                         KeyEvent.KEYCODE_BACKSLASH, KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE,
                         KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH -> true;
                    default -> false;
                };
    }

    static int modifierFor(int code) {
        return switch (code) {
            case KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> ALT;
            case KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> CTRL;
            case KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> SHIFT;
            case KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> META;
            default -> 0;
        };
    }

    static String windowsKey(int code) {
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
            return "VK_" + (char) ('A' + code - KeyEvent.KEYCODE_A);
        }
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
            return "VK_" + (code - KeyEvent.KEYCODE_0);
        }
        if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) {
            return "VK_F" + (1 + code - KeyEvent.KEYCODE_F1);
        }
        if (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9) {
            return "VK_NUMPAD" + (code - KeyEvent.KEYCODE_NUMPAD_0);
        }
        return switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP -> "VK_UP";
            case KeyEvent.KEYCODE_DPAD_DOWN -> "VK_DOWN";
            case KeyEvent.KEYCODE_DPAD_LEFT -> "VK_LEFT";
            case KeyEvent.KEYCODE_DPAD_RIGHT -> "VK_RIGHT";
            case KeyEvent.KEYCODE_ENTER -> "VK_ENTER";
            case KeyEvent.KEYCODE_NUMPAD_ENTER -> "VK_NUMPAD_ENTER";
            case KeyEvent.KEYCODE_ESCAPE -> "VK_ESCAPE";
            case KeyEvent.KEYCODE_TAB -> "VK_TAB";
            case KeyEvent.KEYCODE_SPACE -> "VK_SPACE";
            case KeyEvent.KEYCODE_DEL -> "VK_BACK";
            case KeyEvent.KEYCODE_FORWARD_DEL -> "VK_DELETE";
            case KeyEvent.KEYCODE_INSERT -> "VK_INSERT";
            case KeyEvent.KEYCODE_MOVE_HOME -> "VK_HOME";
            case KeyEvent.KEYCODE_MOVE_END -> "VK_END";
            case KeyEvent.KEYCODE_PAGE_UP -> "VK_PRIOR";
            case KeyEvent.KEYCODE_PAGE_DOWN -> "VK_NEXT";
            case KeyEvent.KEYCODE_SHIFT_LEFT -> "VK_SHIFT";
            case KeyEvent.KEYCODE_SHIFT_RIGHT -> "RShift";
            case KeyEvent.KEYCODE_CTRL_LEFT -> "VK_CONTROL";
            case KeyEvent.KEYCODE_CTRL_RIGHT -> "RControl";
            case KeyEvent.KEYCODE_ALT_LEFT -> "VK_MENU";
            case KeyEvent.KEYCODE_ALT_RIGHT -> "RAlt";
            case KeyEvent.KEYCODE_META_LEFT -> "Meta";
            case KeyEvent.KEYCODE_META_RIGHT -> "RWin";
            case KeyEvent.KEYCODE_CAPS_LOCK -> "VK_CAPITAL";
            case KeyEvent.KEYCODE_SCROLL_LOCK -> "VK_SCROLL";
            case KeyEvent.KEYCODE_SYSRQ -> "VK_SNAPSHOT";
            case KeyEvent.KEYCODE_BREAK -> "VK_PAUSE";
            case KeyEvent.KEYCODE_NUM_LOCK -> "VK_NUMLOCK";
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE -> "VK_DIVIDE";
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> "VK_MULTIPLY";
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> "VK_SUBTRACT";
            case KeyEvent.KEYCODE_NUMPAD_ADD -> "VK_ADD";
            case KeyEvent.KEYCODE_NUMPAD_DOT -> "VK_DECIMAL";
            case KeyEvent.KEYCODE_NUMPAD_COMMA -> "VK_SEPARATOR";
            case KeyEvent.KEYCODE_CLEAR -> "VK_CLEAR";
            case KeyEvent.KEYCODE_MENU -> "Apps";
            case KeyEvent.KEYCODE_GRAVE -> "`";
            case KeyEvent.KEYCODE_PERIOD -> ".";
            case KeyEvent.KEYCODE_COMMA -> "VK_COMMA";
            case KeyEvent.KEYCODE_SLASH -> "VK_SLASH";
            case KeyEvent.KEYCODE_SEMICOLON -> "VK_SEMICOLON";
            case KeyEvent.KEYCODE_APOSTROPHE -> "VK_QUOTE";
            case KeyEvent.KEYCODE_LEFT_BRACKET -> "VK_LBRACKET";
            case KeyEvent.KEYCODE_RIGHT_BRACKET -> "VK_RBRACKET";
            case KeyEvent.KEYCODE_BACKSLASH -> "VK_BACKSLASH";
            case KeyEvent.KEYCODE_MINUS -> "VK_MINUS";
            case KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_EQUALS -> "VK_PLUS";
            default -> null;
        };
    }
}
