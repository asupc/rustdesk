package com.uurustdesk;

import static android.view.KeyEvent.*;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RemoteKeyboardShortcuts extends FrameLayout {
    private static final int MAX_KEYS = 4;
    private static final float CARD_RATIO = 25f / 14f;
    private static final int MIN_COLUMNS = 3;
    private static final int MIN_COLUMN_WIDTH = 111;

    private record Shortcut(String label, List<Integer> keys) {}
    private enum Icon { EDIT, ADD, REMOVE }

    private final RemoteKeyboardPanel panel;
    private final RemoteKeyboard keyboard;
    private final SharedPreferences preferences;
    private final ArrayList<Shortcut> shortcuts = new ArrayList<>();
    private final ArrayList<ShortcutCard> cards = new ArrayList<>();
    private final LinearLayout rows;
    private AlertDialog confirmation;
    private ShortcutEditor editor;
    private boolean mac;
    private boolean editing;
    private int gridWidth;

    RemoteKeyboardShortcuts(RemoteKeyboardPanel panel, RemoteKeyboard keyboard) {
        super(panel.getContext());
        this.panel = panel;
        this.keyboard = keyboard;
        preferences = getContext().getSharedPreferences("remote_keyboard", Context.MODE_PRIVATE);
        ScrollView scroll = new ShortcutScrollView();
        scroll.setFillViewport(true);
        scroll.setScrollBarStyle(SCROLLBARS_INSIDE_OVERLAY);
        scroll.setClipToPadding(false);
        rows = new LinearLayout(getContext());
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(8), dp(8), dp(8), dp(40));
        scroll.addView(rows, new ScrollView.LayoutParams(-1, -2));
        addView(scroll, new LayoutParams(-1, -1));
        load();
    }

    boolean isEditing() { return editing; }

    void setMac(boolean mac) {
        cancelEditing();
        this.mac = mac;
        load();
        refresh();
    }

    void onOrientationChanged() {
        if (editor != null) editor.rebuild();
    }

    void cancelEditing() {
        if (confirmation != null) confirmation.dismiss();
        if (editor != null) editor.dismiss();
        finishEditing();
    }

    void finishEditing() {
        if (!editing) return;
        editing = false;
        panel.setShortcutEditing(false);
        refresh();
    }

    void clearPressedState() {
        for (ShortcutCard card : cards) card.clearTouch();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (width > 0 && gridWidth != width) {
            gridWidth = width;
            post(this::refresh);
        }
    }

    void confirmReset() {
        confirm("确定要还原快捷键？", "还原后，快捷键将恢复至出厂设置。", "确定", () -> {
            preferences.edit().remove(preferenceKey()).apply();
            load();
            refresh();
        });
    }

    private void beginEditing() {
        editing = true;
        panel.setShortcutEditing(true);
        refresh();
        panel.showKeyHint("长按拖动快捷键可移动位置哦");
    }

    private int dp(float value) { return panel.dp(value); }

    private String preferenceKey() { return mac ? "shortcuts_mac" : "shortcuts_pc"; }

    private void load() {
        shortcuts.clear();
        String stored = preferences.getString(preferenceKey(), null);
        if (stored != null) {
            try {
                JSONArray items = new JSONArray(stored);
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    JSONArray codes = item.getJSONArray("keys");
                    ArrayList<Integer> keys = new ArrayList<>(MAX_KEYS);
                    for (int j = 0; j < codes.length() && j < MAX_KEYS; j++) {
                        int code = codes.getInt(j);
                        if (RemoteKeyboard.windowsKey(code) != null && !keys.contains(code)) keys.add(code);
                    }
                    if (!keys.isEmpty()) shortcuts.add(new Shortcut(item.getString("label"), keys));
                }
                return;
            } catch (JSONException ignored) {
                shortcuts.clear();
            }
        }
        int command = mac ? KEYCODE_META_LEFT : KEYCODE_CTRL_LEFT;
        preset("复制", command, KEYCODE_C);
        preset("粘贴", command, KEYCODE_V);
        if (mac) {
            preset("剪切", command, KEYCODE_X);
            preset("全选", command, KEYCODE_A);
            preset("撤销", command, KEYCODE_Z);
            preset("切换应用", command, KEYCODE_TAB);
            preset("聚焦搜索", command, KEYCODE_SPACE);
            preset("保存", command, KEYCODE_S);
            preset("查找", command, KEYCODE_F);
            preset("关闭窗口", command, KEYCODE_W);
            preset("退出应用", command, KEYCODE_Q);
            preset("最小化", command, KEYCODE_M);
            preset("隐藏应用", command, KEYCODE_H);
            preset("锁屏", KEYCODE_CTRL_LEFT, command, KEYCODE_Q);
        } else {
            preset("切换应用", KEYCODE_ALT_LEFT, KEYCODE_TAB);
            preset("全选", command, KEYCODE_A);
            preset("撤销", command, KEYCODE_Z);
            preset("剪切", command, KEYCODE_X);
            preset("保存", command, KEYCODE_S);
            preset("桌面", KEYCODE_META_LEFT, KEYCODE_D);
            preset("所有窗口", KEYCODE_META_LEFT, KEYCODE_TAB);
            preset("关闭窗口", KEYCODE_ALT_LEFT, KEYCODE_F4);
            preset("锁屏", KEYCODE_META_LEFT, KEYCODE_L);
            preset("", KEYCODE_ALT_LEFT, KEYCODE_A);
            preset("开始菜单", KEYCODE_META_LEFT);
            preset("", KEYCODE_TAB);
        }
    }

    private void preset(String label, Integer... codes) {
        shortcuts.add(new Shortcut(label, Arrays.asList(codes)));
    }

    private void persist() {
        JSONArray items = new JSONArray();
        try {
            for (Shortcut shortcut : shortcuts) {
                JSONObject item = new JSONObject();
                item.put("label", shortcut.label());
                item.put("keys", new JSONArray(shortcut.keys()));
                items.put(item);
            }
        } catch (JSONException ignored) {
            return;
        }
        preferences.edit().putString(preferenceKey(), items.toString()).apply();
    }

    private void refresh() {
        if (gridWidth == 0) return;
        for (ShortcutCard card : cards) card.finishTouch(false);
        cards.clear();
        rows.removeAllViews();
        int gap = dp(8);
        int width = gridWidth - rows.getPaddingLeft() - rows.getPaddingRight();
        int columns = Math.max(MIN_COLUMNS, (width + gap) / (dp(MIN_COLUMN_WIDTH) + gap));
        int cellHeight = Math.max(dp(20), Math.round((width - (columns - 1) * gap) / (columns * CARD_RATIO)));
        int gridItems = shortcuts.size() + 1;
        LinearLayout row = null;
        for (int i = 0; i < gridItems; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(getContext());
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, cellHeight);
                if (i > 0) rowParams.topMargin = gap;
                rows.addView(row, rowParams);
            }
            View cell = i == 0 ? actionCard() : shortcutCell(shortcuts.get(i - 1));
            row.addView(cell, cellParams(i % columns, gap));
        }
        if (row != null && gridItems % columns != 0) {
            for (int i = gridItems % columns; i < columns; i++) {
                row.addView(new View(getContext()), cellParams(i, gap));
            }
        }
    }

    private LinearLayout.LayoutParams cellParams(int column, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
        if (column > 0) params.leftMargin = gap;
        return params;
    }

    private View actionCard() {
        Glyph action = new Glyph(editing ? Icon.ADD : Icon.EDIT);
        action.setContentDescription(editing ? "添加快捷键" : "编辑快捷键");
        if (editing) {
            GradientDrawable background = panel.rounded(RemoteKeyboardPanel.HEADER, 4);
            background.setStroke(dp(1), RemoteKeyboardPanel.ACTION_TEXT, dp(5), dp(5));
            action.setBackground(background);
        }
        action.setOnClickListener(v -> {
            if (editing) editShortcut(null);
            else beginEditing();
        });
        return action;
    }

    private View shortcutCell(Shortcut shortcut) {
        ShortcutCard card = new ShortcutCard(shortcut);
        cards.add(card);
        if (!editing) return card;

        FrameLayout cell = new FrameLayout(getContext());
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(-1, -1);
        cardParams.setMargins(dp(2), dp(2), dp(2), dp(2));
        cell.addView(card, cardParams);
        Glyph remove = new Glyph(Icon.REMOVE);
        remove.setContentDescription("删除快捷键 " + card.description);
        remove.setOnClickListener(v -> confirm(null, "确定要删除快捷键“" + card.description + "”？", "确定", () -> {
            int index = indexOf(shortcut);
            if (index < 0) return;
            shortcuts.remove(index);
            persist();
            refresh();
        }));
        cell.addView(remove, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END));
        card.setOnClickListener(v -> editShortcut(shortcut));
        card.setOnLongClickListener(v -> card.startDragAndDrop(null, new DragShadowBuilder(card), shortcut, 0));
        cell.setOnDragListener((view, event) -> {
            if (!(event.getLocalState() instanceof Shortcut source)) return false;
            if (event.getAction() == DragEvent.ACTION_DROP && source != shortcut) {
                int from = indexOf(source);
                int to = indexOf(shortcut);
                if (from >= 0 && to >= 0) {
                    shortcuts.add(to, shortcuts.remove(from));
                    persist();
                    post(this::refresh);
                }
            }
            return true;
        });
        return cell;
    }

    private int indexOf(Shortcut shortcut) {
        for (int index = 0; index < shortcuts.size(); index++) {
            if (shortcuts.get(index) == shortcut) return index;
        }
        return -1;
    }

    private void editShortcut(Shortcut shortcut) {
        if (editor != null) return;
        ShortcutEditor dialog = new ShortcutEditor(shortcut);
        editor = dialog;
        dialog.setOnDismissListener(v -> {
            if (editor == dialog) editor = null;
        });
        dialog.show();
        dialog.configureWindow();
    }

    private void confirm(String title, String message, String action, Runnable done) {
        if (confirmation != null) confirmation.dismiss();
        AlertDialog dialog = new AlertDialog.Builder(getContext())
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton(action, (v, which) -> done.run())
                .create();
        confirmation = dialog;
        dialog.setOnDismissListener(v -> {
            if (confirmation == dialog) confirmation = null;
        });
        dialog.show();
    }

    private String keyNames(List<Integer> keys) {
        ArrayList<String> labels = new ArrayList<>(keys.size());
        for (int key : keys) labels.add(RemoteKeyboardLayout.keyName(key, mac, true));
        return String.join("+", labels);
    }

    private final class ShortcutScrollView extends ScrollView {
        private int direction;
        private final Runnable scrollOnDrag = new Runnable() {
            @Override public void run() {
                if (direction == 0 || !canScrollVertically(direction)) return;
                scrollBy(0, direction * dp(6));
                postOnAnimation(this);
            }
        };

        ShortcutScrollView() {
            super(RemoteKeyboardShortcuts.this.panel.getContext());
        }

        @Override public boolean dispatchDragEvent(DragEvent event) {
            if (event.getLocalState() instanceof Shortcut) {
                switch (event.getAction()) {
                    case DragEvent.ACTION_DRAG_LOCATION -> {
                        float y = event.getY();
                        setScrollDirection(y < dp(28) ? -1 : y > getHeight() - dp(28) ? 1 : 0);
                    }
                    case DragEvent.ACTION_DROP, DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED ->
                            setScrollDirection(0);
                    default -> { }
                }
            }
            return super.dispatchDragEvent(event);
        }

        private void setScrollDirection(int next) {
            if (direction == next) return;
            direction = next;
            removeCallbacks(scrollOnDrag);
            if (next != 0) postOnAnimation(scrollOnDrag);
        }

        @Override protected void onDetachedFromWindow() {
            setScrollDirection(0);
            super.onDetachedFromWindow();
        }
    }

    private final class ShortcutCard extends TextView {
        private final Shortcut shortcut;
        private final String description;
        private final boolean secureAttention;
        private final ArrayList<Object> owners = new ArrayList<>(MAX_KEYS);
        private final Runnable deferredDown = this::sendDown;
        private int pointer = -1;
        private boolean down;

        ShortcutCard(Shortcut shortcut) {
            super(RemoteKeyboardShortcuts.this.panel.getContext());
            this.shortcut = shortcut;
            List<Integer> keys = shortcut.keys();
            secureAttention = !mac && keys.size() == 3 && keys.contains(KEYCODE_CTRL_LEFT)
                    && keys.contains(KEYCODE_ALT_LEFT) && keys.contains(KEYCODE_FORWARD_DEL);
            String combination = keyNames(keys);
            description = shortcut.label().isEmpty() ? combination : shortcut.label();
            panel.styleText(this, 16);
            setMaxLines(2);
            setEllipsize(TextUtils.TruncateAt.END);
            setPadding(dp(3), 0, dp(3), 0);
            setLineSpacing(0, 1.25f);
            setAutoSizeTextTypeUniformWithConfiguration(10, 16, 1, TypedValue.COMPLEX_UNIT_SP);
            setText(shortcut.label().isEmpty() ? combination : shortcut.label() + "\n" + combination);
            setContentDescription(shortcut.label().isEmpty() ? combination : shortcut.label() + " " + combination);
            setClickable(true);
            setBackground(panel.keyBackground(false));
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (editing) return super.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    pointer = event.getPointerId(0);
                    setPressed(true);
                    postDelayed(deferredDown, ViewConfiguration.getTapTimeout());
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    int index = event.getActionIndex();
                    if (event.getPointerId(index) == pointer) {
                        float x = event.getX(index);
                        float y = event.getY(index);
                        finishTouch(x >= 0 && x < getWidth() && y >= 0 && y < getHeight());
                    }
                }
                case MotionEvent.ACTION_CANCEL -> finishTouch(false);
                default -> { }
            }
            return true;
        }

        private void sendDown() {
            if (down || secureAttention) return;
            for (int key : shortcut.keys()) {
                Object owner = new Object();
                owners.add(owner);
                keyboard.panelDown(owner, key, null, null, false);
            }
            down = true;
            panel.showKeyHint(description);
        }

        private void finishTouch(boolean clicked) {
            removeCallbacks(deferredDown);
            if (clicked && secureAttention) {
                // Windows 安全注意序列走 RustDesk 已有的专用消息。
                keyboard.shortcut(shortcut.keys());
                panel.showKeyHint(description);
            } else if (clicked && !down) {
                sendDown();
            }
            for (int i = owners.size() - 1; i >= 0; i--) keyboard.panelUp(owners.get(i));
            clearTouch();
            if (clicked) super.performClick();
        }

        private void clearTouch() {
            removeCallbacks(deferredDown);
            owners.clear();
            pointer = -1;
            down = false;
            setPressed(false);
        }

        @Override public boolean performClick() {
            if (editing) return super.performClick();
            finishTouch(true);
            return true;
        }
    }

    private final class ShortcutEditor extends Dialog {
        private final Shortcut original;
        private final ArrayList<Integer> selected = new ArrayList<>(MAX_KEYS);
        private final ArrayList<TextView> keyButtons = new ArrayList<>();
        private final EditText name;
        private TextView combination;
        private TextView save;
        private boolean keyboardAreaHidden;

        ShortcutEditor(Shortcut original) {
            super(RemoteKeyboardShortcuts.this.panel.getContext(), android.R.style.Theme_Material_NoActionBar);
            this.original = original;
            if (original != null) selected.addAll(original.keys());
            name = new EditText(getContext());
            name.setSingleLine(true);
            name.setTextSize(14);
            name.setTextColor(RemoteKeyboardPanel.FOREGROUND);
            name.setHintTextColor(RemoteKeyboardPanel.MUTED_TEXT);
            name.setHint("请输入名称，最多5个字符");
            name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
            if (original != null) name.setText(original.label());
            name.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) { refreshSelection(); }
                @Override public void afterTextChanged(Editable text) { }
            });
            name.setBackground(panel.rounded(RemoteKeyboardPanel.SURFACE, 6));
            name.setPadding(dp(10), 0, dp(10), 0);
            rebuild();
        }

        void configureWindow() {
            Window window = getWindow();
            if (window == null) return;
            window.setLayout(-1, -1);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }

        void rebuild() {
            boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
            if (name.getParent() instanceof LinearLayout parent) parent.removeView(name);
            keyButtons.clear();
            LinearLayout root = new LinearLayout(getContext());
            root.setOrientation(LinearLayout.VERTICAL);
            root.setFocusableInTouchMode(true);
            root.setBackgroundColor(RemoteKeyboardPanel.HEADER);
            setContentView(root);
            root.requestFocus();
            LinearLayout header = new LinearLayout(getContext());
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(dp(8), 0, dp(landscape ? 30 : 20), 0);
            header.setBackgroundColor(0x99000000);
            root.addView(header, new LinearLayout.LayoutParams(-1, dp(46)));
            TextView back = panel.label("‹  按键编辑", 14);
            back.setOnClickListener(v -> requestClose());
            header.addView(back, new LinearLayout.LayoutParams(-2, -1));
            header.addView(new View(getContext()), new LinearLayout.LayoutParams(0, -1, 1));
            TextView cancel = panel.label("取消", 14);
            cancel.setOnClickListener(v -> requestClose());
            header.addView(cancel, new LinearLayout.LayoutParams(dp(64), -1));
            save = panel.label("保存", 14);
            save.setTextColor(0xffffffff);
            save.setOnClickListener(v -> save());
            header.addView(save, new LinearLayout.LayoutParams(dp(72), dp(32)));

            LinearLayout form = new LinearLayout(getContext());
            form.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            form.setPadding(dp(landscape ? 36 : 20), dp(10), dp(landscape ? 36 : 20), dp(10));
            form.setGravity(Gravity.CENTER_VERTICAL);
            root.addView(form, new LinearLayout.LayoutParams(-1, 0, 1));
            combination = panel.label("", 14);
            combination.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            combination.setEllipsize(TextUtils.TruncateAt.END);
            combination.setPadding(dp(10), 0, dp(10), 0);
            combination.setBackground(panel.rounded(RemoteKeyboardPanel.SURFACE, 6));
            combination.setOnClickListener(v -> {
                for (int i = selected.size() - 1; i >= 0; i--) {
                    if (!canPick(selected.get(i))) {
                        selected.remove(i);
                        refreshSelection();
                        return;
                    }
                }
            });
            addField(form, "快捷键：", combination, landscape, false);
            addField(form, "快捷键名称：", name, landscape, true);

            LinearLayout keyboardArea = new LinearLayout(getContext());
            keyboardArea.setOrientation(LinearLayout.VERTICAL);
            keyboardArea.setBackgroundColor(RemoteKeyboardPanel.SURFACE);
            keyboardArea.setPadding(dp(10), dp(10), dp(10), dp(8));
            int keyboardHeight = Math.min(dp(landscape ? 230 : 388),
                    Math.round(getContext().getResources().getDisplayMetrics().heightPixels * (landscape ? .64f : .55f)));
            root.addView(keyboardArea, new LinearLayout.LayoutParams(-1, keyboardHeight));
            RemoteKeyboardLayout.Pager pager = new RemoteKeyboardLayout.Pager(getContext());
            RemoteKeyboardLayout.PageMarks marks = new RemoteKeyboardLayout.PageMarks(getContext(), pager::setPage);
            pager.setPageChangeListener(marks::setPage);
            keyboardArea.addView(pager, new LinearLayout.LayoutParams(-1, 0, 1));
            int pageCount = landscape ? 1 : 2;
            int keyHeight = landscape ? 30 : 48;
            int rowGap = landscape ? 6 : 4;
            int keyRowsHeight = Math.max(0, Math.min(dp(keyHeight * 6 + rowGap * 5),
                    keyboardHeight - dp(18 + (landscape ? 0 : 20))));
            for (int page = 0; page < pageCount; page++) {
                boolean secondPage = page == 1;
                LinearLayout keyRows = RemoteKeyboardLayout.rows(getContext(),
                        RemoteKeyboardLayout.editorKeys(landscape, page), dp(4), dp(rowGap),
                        code -> RemoteKeyboardLayout.editorWidth(code, landscape, secondPage), this::addKeyChoice);
                pager.addView(keyRows, new LayoutParams(-1, keyRowsHeight));
            }
            pager.setPage(0);
            if (pageCount == 2) {
                LinearLayout.LayoutParams marksParams = new LinearLayout.LayoutParams(dp(70), dp(20));
                marksParams.gravity = Gravity.CENTER_HORIZONTAL;
                keyboardArea.addView(marks, marksParams);
            }
            keyboardAreaHidden = false;
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    boolean hidden = insets.isVisible(WindowInsets.Type.ime());
                    if (hidden != keyboardAreaHidden) {
                        keyboardAreaHidden = hidden;
                        keyboardArea.setVisibility(hidden ? GONE : VISIBLE);
                    }
                }
                return view.onApplyWindowInsets(insets);
            });
            refreshSelection();
        }

        private void addField(LinearLayout form, String label, View input, boolean landscape, boolean second) {
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(landscape ? 0 : -1, dp(44),
                    landscape ? 1 : 0);
            if (second) {
                if (landscape) rowParams.leftMargin = dp(40);
                else rowParams.topMargin = dp(20);
            }
            form.addView(row, rowParams);
            TextView title = panel.label(label, 14);
            title.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.addView(title, new LinearLayout.LayoutParams(landscape ? -2 : 0, -1, landscape ? 0 : .343f));
            row.addView(input, new LinearLayout.LayoutParams(0, -1, landscape ? 1 : .657f));
        }

        private TextView addKeyChoice(int code) {
            TextView key = panel.label(RemoteKeyboardLayout.editorLabel(code), 12);
            key.setTag(code);
            key.setContentDescription(RemoteKeyboardLayout.keyName(code, mac, true));
            key.setAutoSizeTextTypeUniformWithConfiguration(8, 12, 1, TypedValue.COMPLEX_UNIT_SP);
            key.setBackground(panel.keyBackground(false));
            key.setOnClickListener(v -> {
                if (!selected.remove(Integer.valueOf(code)) && selected.size() < MAX_KEYS) selected.add(code);
                name.clearFocus();
                InputMethodManager input = getContext().getSystemService(InputMethodManager.class);
                if (input != null && name.getWindowToken() != null) {
                    input.hideSoftInputFromWindow(name.getWindowToken(), 0);
                }
                refreshSelection();
            });
            keyButtons.add(key);
            return key;
        }

        private void refreshSelection() {
            if (combination == null || save == null) return;
            String keys = keyNames(selected);
            combination.setText(keys.isEmpty() ? "最多4个按键组合" : keys);
            combination.setTextColor(keys.isEmpty() ? RemoteKeyboardPanel.MUTED_TEXT : RemoteKeyboardPanel.FOREGROUND);
            for (TextView button : keyButtons) button.setSelected(selected.contains(button.getTag()));
            boolean hasLegacyKey = false;
            for (int code : selected) {
                if (!canPick(code)) {
                    hasLegacyKey = true;
                    break;
                }
            }
            // 旧版选项有些不在原版选键页，保留已保存的键，并允许点预览移除它们。
            combination.setClickable(hasLegacyKey);
            combination.setContentDescription(hasLegacyKey ? keys + "，点击移除旧版按键" : null);
            boolean canSave = !keys.isEmpty() && !name.getText().toString().trim().isEmpty();
            if (save.getBackground() == null || save.isEnabled() != canSave) {
                save.setEnabled(canSave);
                save.setBackground(panel.rounded(canSave ? RemoteKeyboardPanel.SELECTED : 0x4d3a7bfc, 10));
            }
        }

        private boolean canPick(int code) {
            for (TextView key : keyButtons) {
                if (Integer.valueOf(code).equals(key.getTag())) return true;
            }
            return false;
        }

        private void save() {
            String label = name.getText().toString().trim();
            if (label.isEmpty() || selected.isEmpty()) return;
            Shortcut value = new Shortcut(label, new ArrayList<>(selected));
            if (original == null) shortcuts.add(value);
            else {
                int index = indexOf(original);
                if (index >= 0) shortcuts.set(index, value);
            }
            persist();
            refresh();
            dismiss();
        }

        private void requestClose() {
            String label = name.getText().toString();
            boolean dirty = original == null ? !selected.isEmpty() || !label.isEmpty()
                    : !selected.equals(original.keys()) || !label.equals(original.label());
            if (!dirty) {
                dismiss();
                return;
            }
            AlertDialog dialog = new AlertDialog.Builder(getContext())
                    .setMessage("是否保存本次快捷键编辑？")
                    .setNegativeButton("取消", (v, which) -> dismiss())
                    .setPositiveButton("保存", (v, which) -> save())
                    .create();
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(save.isEnabled());
        }

        @Override public void onBackPressed() { requestClose(); }
    }

    private final class Glyph extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Icon icon;

        Glyph(Icon icon) {
            super(RemoteKeyboardShortcuts.this.panel.getContext());
            this.icon = icon;
        }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() / 2f;
            float y = getHeight() / 2f;
            paint.setColor(RemoteKeyboardPanel.ACTION_TEXT);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            switch (icon) {
                case ADD -> {
                    canvas.drawLine(x - dp(7), y, x + dp(7), y, paint);
                    canvas.drawLine(x, y - dp(7), x, y + dp(7), paint);
                }
                case EDIT -> {
                    canvas.drawRoundRect(x - dp(9), y - dp(8), x + dp(8), y + dp(9), dp(3), dp(3), paint);
                    canvas.drawLine(x - dp(4), y + dp(4), x + dp(8), y - dp(8), paint);
                    canvas.drawLine(x - dp(4), y + dp(1), x - dp(4), y + dp(4), paint);
                    canvas.drawLine(x - dp(4), y + dp(4), x - dp(1), y + dp(4), paint);
                }
                case REMOVE -> {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(0xfff04f58);
                    canvas.drawCircle(x, y, dp(8), paint);
                    paint.setColor(0xffffffff);
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(x - dp(3), y, x + dp(3), y, paint);
                }
            }
        }
    }
}
