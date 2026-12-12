package com.uurustdesk;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.uurustdesk.KeyMappingPlan.Action;
import com.uurustdesk.KeyMappingPlan.Key;
import com.uurustdesk.KeyMappingPlan.Scene;
import com.uurustdesk.KeyMappingPlan.Step;
import com.uurustdesk.KeyMappingPlan.Type;

import org.json.JSONException;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** 远控中切换、预览和编辑按键方案。编辑中的副本与当前正在使用的方案隔离。 */
final class KeyMappingPages extends FrameLayout implements KeyMappingOverlay.Editing {
    interface Host {
        void showDialog(AlertDialog dialog);
        void mappingChanged();
        void openPlanFile();
        void shareText(String text);
        boolean hasVirtualGamepad();
        boolean hasRemoteCursorState();
    }

    static final String VIBRATE = "tap_vibrate";
    static final String ZOOM = "pinch_to_zoom";
    static final String RUMBLE = "simulate_vibrate";
    static final String HIDE_TOOLBAR = "hide_toolbar";
    private static final int BLUE = 0xff3a7bfc;
    private static final int TEXT = 0xff20222a;
    private static final int MUTED = 0xff626675;
    private static final int LIGHT = 0xfff4f5f7;
    private static final int DARK = 0xff20232b;

    private enum Page { NONE, BROWSER, PREVIEW, EDITOR }

    private final KeyMappingPlan.Store store;
    private final KeyMappingOverlay overlay;
    private final Host host;
    private Page page = Page.NONE;
    private KeyMappingPlan draft;
    private Key baseKey;
    private TextView selectedTitle;
    private TextView settingsButton;
    private TextView removeButton;
    private boolean myPlans;
    private boolean editorFromBrowser;
    private boolean dirty;
    private String filter = "";

    KeyMappingPages(Context context, KeyMappingPlan.Store store, KeyMappingOverlay overlay, Host host) {
        super(context);
        this.store = store;
        this.overlay = overlay;
        this.host = host;
        setMotionEventSplittingEnabled(true);
        setVisibility(GONE);
    }

    boolean isOpen() { return page != Page.NONE; }
    boolean isEditing() { return page == Page.EDITOR; }

    void browse() {
        myPlans = !store.own().isEmpty();
        filter = "";
        page = Page.BROWSER;
        drawBrowser();
        changePage();
    }

    void editCurrent() { openEditor(store.current(), false, false); }

    void options() {
        LinearLayout form = form();
        section(form, "基础设置");
        switchRow(form, "双指缩放", store.setting(ZOOM, true), value -> putSetting(ZOOM, value));
        switchRow(form, "按键映射启用时隐藏工具栏", store.setting(HIDE_TOOLBAR, false), value -> putSetting(HIDE_TOOLBAR, value));
        section(form, "操作反馈");
        switchRow(form, "点击按键时震动", store.setting(VIBRATE, true), value -> putSetting(VIBRATE, value));
        switchRow(form, "模拟手柄震动反馈", store.setting(RUMBLE, true), value -> putSetting(RUMBLE, value));
        modal("其他设置", form).setPositiveButton("完成", null).show();
    }

    private void putSetting(String name, boolean value) {
        store.setSetting(name, value);
        host.mappingChanged();
    }

    boolean back() {
        switch (page) {
            case NONE -> { return false; }
            case BROWSER -> close();
            case PREVIEW -> {
                page = Page.BROWSER;
                drawBrowser();
                changePage();
            }
            case EDITOR -> finishEditor();
        }
        return true;
    }

    void close() {
        page = Page.NONE;
        removeAllViews();
        setVisibility(GONE);
        draft = null;
        baseKey = null;
        host.mappingChanged();
    }

    private void changePage() {
        setVisibility(VISIBLE);
        host.mappingChanged();
    }

    private void drawBrowser() {
        removeAllViews();
        LinearLayout panel = fullPanel("操控方案", this::back);
        LinearLayout tabs = horizontal(Gravity.CENTER_VERTICAL);
        tabs.setPadding(dp(16), dp(8), dp(16), dp(8));
        TextView official = tab("官方方案", !myPlans, () -> changeTab(false));
        TextView mine = tab("我的方案", myPlans, () -> changeTab(true));
        tabs.addView(official, new LinearLayout.LayoutParams(0, dp(42), 1f));
        tabs.addView(mine, new LinearLayout.LayoutParams(0, dp(42), 1f));
        panel.addView(tabs, matchWrap());

        EditText search = edit("输入游戏或方案名称", filter, 60);
        search.setSingleLine(true);
        search.setBackground(round(LIGHT, 10));
        search.setPadding(dp(14), 0, dp(14), 0);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(42));
        searchParams.setMargins(dp(16), 0, dp(16), dp(8));
        panel.addView(search, searchParams);
        ScrollView scroll = new ScrollView(getContext());
        LinearLayout list = form();
        scroll.setFillViewport(true);
        scroll.addView(list, new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        drawPlans(list);
        watch(search, value -> {
            filter = value;
            drawPlans(list);
        });

        LinearLayout footer = horizontal(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(8), dp(16), dp(12));
        footer.addView(button("导入方案", false, this::askImport), weightButton());
        if (myPlans) footer.addView(button("新建方案", true, this::createPlan), weightButton());
        panel.addView(footer, matchWrap());
        panel.setFocusableInTouchMode(true);
        panel.requestFocus();
    }

    private void changeTab(boolean mine) {
        myPlans = mine;
        drawBrowser();
    }

    private void drawPlans(LinearLayout list) {
        list.removeAllViews();
        String search = filter.trim().toLowerCase(Locale.ROOT);
        List<KeyMappingPlan> plans = myPlans ? store.own() : Arrays.asList(store.builtin());
        for (KeyMappingPlan plan : plans) {
            if (!plan.name.toLowerCase(Locale.ROOT).contains(search)
                    && !plan.source.toLowerCase(Locale.ROOT).contains(search)) continue;
            String type = plan.gamepad ? "手柄方案" : "键鼠方案";
            String detail = type + (plan.source.isEmpty() ? "" : " · " + plan.source);
            LinearLayout row = horizontal(Gravity.CENTER_VERTICAL);
            row.setBackground(round(LIGHT, 12));
            row.setPadding(dp(14), dp(11), dp(9), dp(11));
            LinearLayout texts = vertical();
            TextView name = title(plan.name, 16, TEXT, true);
            name.setMaxLines(1);
            texts.addView(name);
            texts.addView(title(detail, 12, MUTED, false));
            row.addView(texts, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            TextView current = button(store.current() == plan ? "使用中" : "应用", store.current() != plan, () -> apply(plan));
            row.addView(current, new LinearLayout.LayoutParams(dp(76), dp(36)));
            row.setOnClickListener(view -> openPreview(plan));
            if (myPlans) row.setOnLongClickListener(view -> { planActions(plan); return true; });
            list.addView(row, spaced());
        }
        if (list.getChildCount() == 0) note(list, search.isEmpty() ? "暂无方案" : "暂无相关结果");
    }

    private void openPreview(KeyMappingPlan plan) {
        page = Page.PREVIEW;
        removeAllViews();
        LinearLayout panel = fullPanel(plan.name, this::back);
        KeyMappingOverlay picture = new KeyMappingOverlay(getContext(), null, new PreviewActions());
        picture.setBackgroundColor(0xff252833);
        picture.preview(plan);
        panel.addView(picture, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout bar = horizontal(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(4), dp(12), dp(10));
        bar.addView(button("复制", false, () -> duplicate(plan)), weightButton());
        bar.addView(button("编辑", false, () -> openEditor(plan, true, false)), weightButton());
        bar.addView(button("分享", false, () -> share(plan)), weightButton());
        if (plan != store.builtin()) bar.addView(button("删除", false, () -> confirmRemove(plan)), weightButton());
        bar.addView(button("应用", true, () -> apply(plan)), weightButton());
        panel.addView(bar, matchWrap());
        changePage();
    }

    private void apply(KeyMappingPlan plan) {
        if (plan.gamepad && !host.hasVirtualGamepad()) {
            message("当前被控端未启用虚拟手柄");
            return;
        }
        store.select(plan);
        close();
    }

    private void planActions(KeyMappingPlan plan) {
        AlertDialog dialog = new AlertDialog.Builder(getContext()).setTitle(plan.name)
                .setItems(new String[]{"预览", "编辑", "复制", "分享", "删除"}, (ignored, index) -> {
                    switch (index) {
                        case 0 -> openPreview(plan);
                        case 1 -> openEditor(plan, true, false);
                        case 2 -> duplicate(plan);
                        case 3 -> share(plan);
                        case 4 -> confirmRemove(plan);
                        default -> { }
                    }
                }).create();
        host.showDialog(dialog);
    }

    private void confirmRemove(KeyMappingPlan plan) {
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("要删除该方案吗？")
                .setMessage(plan.name).setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> {
                    if (store.remove(plan)) {
                        page = Page.BROWSER;
                        myPlans = true;
                        drawBrowser();
                        changePage();
                        message("方案已删除");
                    }
                }).create());
    }

    private void duplicate(KeyMappingPlan plan) {
        KeyMappingPlan copy = plan.copy();
        copy.id = UUID.randomUUID().toString();
        copy.name = KeyMappingPlan.limited(copy.name + "（副本）", 40);
        if (store.save(copy, false)) {
            page = Page.BROWSER;
            myPlans = true;
            filter = "";
            drawBrowser();
            changePage();
            message("复制成功");
        } else message("复制失败");
    }

    private void share(KeyMappingPlan plan) {
        try {
            String share = plan.share();
            LinearLayout form = form();
            TextView name = title(plan.name, 16, TEXT, true);
            form.addView(name, matchWrap());
            note(form, "在 uuRustDesk 的「导入方案」中粘贴分享码");
            modal("复制操控方案发送给好友", form)
                    .setNeutralButton("分享", (dialog, which) -> {
                        Intent intent = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, share);
                        getContext().startActivity(Intent.createChooser(intent, "分享操控方案"));
                    })
                    .setPositiveButton("复制分享码", (dialog, which) -> host.shareText(share)).show();
        } catch (IOException | JSONException error) {
            message("无法生成分享码");
        }
    }

    private void askImport() {
        LinearLayout body = form();
        note(body, "请将复制的分享码信息，粘贴到输入框内再进行导入");
        EditText code = edit("方案分享码或 JSON", "", 1024 * 1024);
        code.setMinLines(2);
        code.setMaxLines(4);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        body.addView(code, matchWrap());
        AlertDialog dialog = modal("导入方案至【我的方案】", body).setNegativeButton("取消", null)
                .setNeutralButton("从文件导入", (ignored, which) -> host.openPlanFile())
                .setPositiveButton("导入", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                List<KeyMappingPlan> plans = KeyMappingPlan.decodePlans(code.getText().toString(), true);
                dialog.dismiss();
                confirmImport(plans);
            } catch (IOException | JSONException | IllegalArgumentException error) {
                code.setError("无法读取此方案，支持 uuRustDesk 分享码和 UU 方案 JSON");
            }
        });
    }

    void importFile(InputStream input) {
        try (input) {
            confirmImport(KeyMappingPlan.decodePlans(KeyMappingPlan.readText(input), true));
        } catch (IOException | JSONException | IllegalArgumentException error) {
            message("无法读取方案文件");
        }
    }

    private void confirmImport(List<KeyMappingPlan> plans) {
        String detail = plans.size() == 1 ? plans.get(0).name : "导入 " + plans.size() + " 个方案";
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("发现新的操控方案").setMessage(detail)
                .setNegativeButton("取消", null).setPositiveButton("导入", (dialog, which) -> {
                    int count = 0;
                    for (KeyMappingPlan plan : plans) {
                        plan.id = UUID.randomUUID().toString();
                        if (store.save(plan, false)) count++;
                    }
                    if (count == 0) {
                        message("无法保存方案");
                        return;
                    }
                    myPlans = true;
                    filter = "";
                    page = Page.BROWSER;
                    drawBrowser();
                    changePage();
                    message("方案导入成功");
                }).create());
    }

    private void createPlan() {
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("新建方案")
                .setItems(new String[]{"键鼠方案", "手柄方案"}, (dialog, index) -> {
                    KeyMappingPlan plan = new KeyMappingPlan("新建方案" + (store.own().size() + 1));
                    plan.gamepad = index == 1;
                    openEditor(plan, true, true);
                }).create());
    }

    private void openEditor(KeyMappingPlan source, boolean fromBrowser, boolean fromNew) {
        draft = source.copy();
        if (source == store.builtin()) draft.id = UUID.randomUUID().toString();
        dirty = fromNew;
        editorFromBrowser = fromBrowser;
        baseKey = null;
        page = Page.EDITOR;
        overlay.edit(draft, null, this);
        drawEditor();
        changePage();
    }

    private void drawEditor() {
        removeAllViews();
        LinearLayout top = editBar();
        top.addView(editorButton("返回", this::finishEditor));
        TextView name = title(draft.name, 15, Color.WHITE, true);
        name.setSingleLine(true);
        name.setGravity(Gravity.CENTER);
        name.setOnClickListener(view -> rename());
        top.addView(name, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        top.addView(editorButton("视角控制", this::viewControl));
        top.addView(editorButton("保存", this::save));
        addView(top, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44), Gravity.TOP));

        LinearLayout bottom = editBar();
        bottom.addView(editorButton("添加按键", this::addKey));
        selectedTitle = title("", 14, Color.WHITE, false);
        selectedTitle.setSingleLine(true);
        selectedTitle.setGravity(Gravity.CENTER);
        bottom.addView(selectedTitle, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        settingsButton = editorButton("设置", () -> { if (baseKey != null) keySettings(baseKey); });
        removeButton = editorButton("删除", this::removeSelected);
        bottom.addView(settingsButton);
        bottom.addView(removeButton);
        addView(bottom, new LayoutParams(LayoutParams.MATCH_PARENT, dp(48), Gravity.BOTTOM));
        updateSelection();
    }

    @Override public void select(Key key) {
        baseKey = key;
        overlay.selectDraft(key);
        updateSelection();
    }

    @Override public void moved(Key key) { dirty = true; }

    private void updateSelection() {
        selectedTitle.setText(baseKey != null ? baseKey.title() : draft.keys.isEmpty() ? "请添加按键到界面" : "");
        settingsButton.setVisibility(baseKey == null ? GONE : VISIBLE);
        removeButton.setVisibility(baseKey == null ? GONE : VISIBLE);
    }

    private void removeSelected() {
        Key selected = baseKey;
        if (selected == null) return;
        for (Key key : draft.members(selected)) key.collection = "";
        draft.keys.remove(selected);
        baseKey = null;
        dirty = true;
        overlay.refreshDraft(null);
        updateSelection();
    }

    private void rename() {
        LinearLayout form = form();
        EditText name = edit("方案名称", draft.name, 24);
        form.addView(name, matchWrap());
        AlertDialog dialog = modal("方案名称", form).setNegativeButton("取消", null).setPositiveButton("确定", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) name.setError("请输入方案名称");
            else {
                draft.name = value;
                dirty = true;
                drawEditor();
                dialog.dismiss();
            }
        });
    }

    private void finishEditor() {
        if (!dirty) {
            leaveEditor();
            return;
        }
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("保存当前方案？")
                .setNegativeButton("继续编辑", null).setNeutralButton("放弃", (dialog, which) -> leaveEditor())
                .setPositiveButton("保存", (dialog, which) -> post(this::save)).create());
    }

    private void leaveEditor() {
        draft = null;
        baseKey = null;
        if (editorFromBrowser) {
            myPlans = true;
            page = Page.BROWSER;
            drawBrowser();
            changePage();
        } else close();
    }

    private void save() {
        if (draft == null) return;
        LinearLayout form = form();
        EditText name = edit("方案名称", draft.name, 24);
        form.addView(name, matchWrap());
        boolean canApply = !draft.gamepad || host.hasVirtualGamepad();
        if (hasUnreleasedMacroKeys()) note(form, "方案包含仅按下未松开的宏按键，执行结束后这些按键会保持按下。");
        boolean exists = store.find(draft.id) != null;
        if (!canApply) note(form, "启用被控端虚拟手柄后可应用此方案");
        Modal builder = modal("保存方案", form).setNegativeButton("取消", null);
        builder.setPositiveButton(canApply ? "保存并应用" : "保存", null);
        if (canApply) builder.setNeutralButton(exists ? "另存为" : "仅保存", null);
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> finishSave(dialog, name, canApply, false));
        if (canApply) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> finishSave(dialog, name, false, exists));
    }

    private boolean hasUnreleasedMacroKeys() {
        for (Key key : draft.keys) {
            if (key.type != Type.MACRO) continue;
            LinkedHashSet<String> down = new LinkedHashSet<>();
            for (Step step : key.steps) {
                List<String> labels = KeyMappingKeys.labels(step.label());
                if (step.action() == Action.DOWN) down.addAll(labels);
                if (step.action() == Action.UP) down.removeAll(labels);
            }
            if (!down.isEmpty()) return true;
        }
        return false;
    }

    private void finishSave(AlertDialog dialog, EditText input, boolean apply, boolean copy) {
        String name = input.getText().toString().trim();
        if (name.isEmpty()) {
            input.setError("请输入方案名称");
            return;
        }
        KeyMappingPlan result = draft.copy();
        result.name = name;
        if (copy) result.id = UUID.randomUUID().toString();
        if (!store.save(result, apply)) {
            input.setError("无法保存方案");
            return;
        }
        dirty = false;
        dialog.dismiss();
        if (apply) close();
        else leaveEditor();
    }

    private void addKey() {
        if (!draft.canAddKey()) {
            message("已达到按键数量上限");
            return;
        }
        ArrayList<String> names = new ArrayList<>(Arrays.asList("单键", "组合键", "行走轮盘", "方向按键轮盘",
                "双向滚轮", "上滚轮", "下滚轮", "列表功能夹", "轮盘功能夹", "宏按键", "一键隐藏所有按键",
                "键盘输入", "鼠标右键模式", "界面快捷放大"));
        if (draft.gamepad) names.addAll(Arrays.asList("方向键", "左摇杆", "右摇杆"));
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("添加按键")
                .setItems(names.toArray(new String[0]), (dialog, which) -> {
                    switch (which) {
                        case 0 -> post(() -> pick("添加对应按键到主屏", draft.gamepad, 1, 1, "", labels -> add(Type.KEY, labels)));
                        case 1 -> post(() -> pick("添加2~4个对应按键", draft.gamepad, 2, 4, "", labels -> add(Type.COMBO, labels)));
                        case 2 -> add(Type.WHEEL, KeyMappingKeys.WASD);
                        case 3 -> add(Type.WHEEL, KeyMappingKeys.ARROWS);
                        case 4 -> add(Type.SCROLL, "");
                        case 5 -> add(Type.SCROLL_ONE, "up");
                        case 6 -> add(Type.SCROLL_ONE, "down");
                        case 7 -> add(Type.TABLE, "");
                        case 8 -> add(Type.ROUND, "");
                        case 9 -> add(Type.MACRO, "");
                        case 10 -> add(Type.VISIBILITY, Type.VISIBILITY.raw);
                        case 11 -> add(Type.KEYBOARD, Type.KEYBOARD.raw);
                        case 12 -> add(Type.RIGHT_MOUSE, Type.RIGHT_MOUSE.raw);
                        case 13 -> add(Type.ZOOM, Type.ZOOM.raw);
                        case 14 -> add(Type.WHEEL, KeyMappingKeys.GAMEPAD_ARROWS);
                        case 15 -> add(Type.WHEEL, KeyMappingKeys.GAMEPAD_LEFT);
                        case 16 -> add(Type.WHEEL, KeyMappingKeys.GAMEPAD_RIGHT);
                        default -> { }
                    }
                }).create());
    }

    private void add(Type type, String label) {
        if (draft == null || !draft.canAddKey()) return;
        Key key = new Key(type);
        key.label = label;
        if (type == Type.WHEEL) key.diagonal = true;
        key.drag = KeyMappingKeys.mouse(label) != 0;
        int offset = draft.keys.size() % 7 - 3;
        key.x = 0.5f + offset * 0.035f;
        key.y = 0.5f + offset * 0.04f;
        draft.keys.add(key);
        dirty = true;
        select(key);
        overlay.refreshDraft(key);
        if (type == Type.MACRO || type.isCollection()) post(() -> keySettings(key));
    }

    private void pick(String heading, boolean gamepad, int min, int max, String current, Consumer<String> result) {
        LinearLayout form = form();
        ArrayList<String> selected = new ArrayList<>(KeyMappingKeys.labels(current));
        TextView summary = title(KeyMappingKeys.titles(current), 16, BLUE, true);
        form.addView(summary, matchWrap());
        ArrayList<KeyMappingKeys.Group> groups = new ArrayList<>();
        if (gamepad) groups.add(new KeyMappingKeys.Group("手柄按键", KeyMappingKeys.GAMEPAD));
        groups.addAll(KeyMappingKeys.GROUPS);
        ArrayList<TextView> buttons = new ArrayList<>();
        for (KeyMappingKeys.Group group : groups) {
            section(form, group.title());
            LinearLayout row = null;
            for (int i = 0; i < group.keys().size(); i++) {
                if (i % 5 == 0) {
                    row = horizontal(Gravity.LEFT);
                    form.addView(row, matchWrap());
                }
                KeyMappingKeys.Choice key = group.keys().get(i);
                TextView item = button(key.title(), selected.contains(key.label()), null);
                item.setTag(key.label());
                buttons.add(item);
                item.setOnClickListener(view -> {
                    if (selected.contains(key.label())) selected.remove(key.label());
                    else {
                        if (max == 1) selected.clear();
                        if (selected.size() == max) {
                            message("最多只能添加" + max + "个按键");
                            return;
                        }
                        selected.add(key.label());
                    }
                    for (TextView choice : buttons) tintButton(choice, selected.contains(choice.getTag()));
                    summary.setText(KeyMappingKeys.titles(String.join("+", selected)));
                });
                row.addView(item, weightButton());
            }
        }
        AlertDialog dialog = modal(heading, form).setNegativeButton("取消", null).setPositiveButton("确定", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (selected.size() < min) message("请选择" + (min == 1 ? "按键" : "至少" + min + "个按键"));
            else {
                dialog.dismiss();
                result.accept(String.join("+", selected));
            }
        });
    }

    private void keySettings(Key key) {
        if (draft == null) return;
        LinearLayout body = form();
        EditText name = edit("自定义名称", key.name, 5);
        if (name.getText().toString().equals("wasd") || name.getText().toString().equals("direction arrow")) name.setText("");
        name.setHint(key.title());
        body.addView(name, matchWrap());
        watch(name, value -> {
            key.name = value.trim();
            keyChanged(false);
        });
        slider(body, "大小", key.size, key.minimumSize(), key.maximumSize(), value -> { key.size = value; keyChanged(true); });
        slider(body, "不透明度", Math.round(key.opacity * 100f), 0, 100,
                value -> { key.opacity = value / 100f; keyChanged(true); });
        switchRow(body, "显示按键", key.visible, value -> { key.visible = value; keyChanged(true); });
        switchRow(body, "自动隐藏按键", key.autoHide, value -> { key.autoHide = value; keyChanged(false); });
        if (key.type == Type.KEY || key.type == Type.COMBO) {
            link(body, "编辑按键", KeyMappingKeys.titles(key.label), () -> replaceBinding(key));
            switchRow(body, "单击锁定", key.lock, value -> { key.lock = value; keyChanged(false); });
            if (key.type == Type.KEY && KeyMappingKeys.mouse(key.label) != 0) {
                switchRow(body, "按住拖拽", key.drag, value -> { key.drag = value; keyChanged(false); });
            }
            if (key.drag) {
                slider(body, "X轴灵敏度", key.sensitivityX, 0, 100, value -> { key.sensitivityX = value; keyChanged(false); });
                slider(body, "Y轴灵敏度", key.sensitivityY, 0, 100, value -> { key.sensitivityY = value; keyChanged(false); });
            }
        }
        if (key.type == Type.WHEEL) {
            if (!key.label.equals(KeyMappingKeys.GAMEPAD_LEFT) && !key.label.equals(KeyMappingKeys.GAMEPAD_RIGHT)) {
                link(body, "编辑轮盘按键", null, () -> wheelKeys(key));
                switchRow(body, "允许斜向", key.diagonal, value -> { key.diagonal = value; keyChanged(false); });
            }
            switchRow(body, "自由摇杆（左半屏触发）", key.freeWheel, value -> { key.freeWheel = value; keyChanged(true); });
            slider(body, "摇杆死区", key.deadzone, 0, 85, value -> { key.deadzone = value; keyChanged(false); });
        }
        if (key.type == Type.SCROLL) slider(body, "灵敏度调整", key.sensitivity, 0, 100,
                value -> { key.sensitivity = value; keyChanged(false); });
        if (key.type == Type.ZOOM) slider(body, "放大倍率 (%)", Math.round(key.zoom * 100f), 100, 400,
                value -> { key.zoom = value / 100f; keyChanged(false); });
        if (key.type == Type.MACRO) link(body, "编辑宏按键", key.steps.size() + " 步", () -> macro(key));
        if (key.type.isCollection()) link(body, "编辑功能夹", null, () -> collection(key));
        modal("按键设置", body).setPositiveButton("完成", null).show();
    }

    private void keyChanged(boolean layout) {
        dirty = true;
        if (layout) overlay.refreshDraft(baseKey);
        else overlay.selectDraft(baseKey);
        updateSelection();
    }

    private void replaceBinding(Key key) {
        int min = key.type == Type.KEY ? 1 : 2;
        int max = key.type == Type.KEY ? 1 : 4;
        pick("编辑按键", draft.gamepad, min, max, key.label, selected -> {
            key.label = selected;
            keyChanged(true);
            keySettings(key);
        });
    }

    private void wheelKeys(Key key) {
        String[] current = KeyMappingKeys.directions(key.label);
        String[] names = {"向上", "向左", "向下", "向右"};
        LinearLayout form = form();
        note(form, "点击下方按键以编辑轮盘按钮");
        for (int i = 0; i < names.length; i++) {
            int index = i;
            link(form, names[i], KeyMappingKeys.title(current[i]), () -> pick(names[index], draft.gamepad, 1, 1, current[index], value -> {
                current[index] = value;
                key.label = String.join("+", current);
                keyChanged(true);
                wheelKeys(key);
            }));
        }
        modal("编辑轮盘按键", form).setPositiveButton("完成", null).show();
    }

    private void macro(Key key) {
        LinearLayout form = form();
        note(form, "选中按键后设置按键行为和触发间隔");
        for (int i = 0; i < key.steps.size(); i++) {
            int index = i;
            Step step = key.steps.get(index);
            link(form, step.action().title + " " + KeyMappingKeys.titles(step.label()), step.delay() + " ms",
                    () -> editStep(key, index, step));
        }
        if (key.steps.size() < 100) {
            link(form, "添加按键", null, () -> pick("添加宏按键", draft.gamepad, 1, 4, "",
                    labels -> editStep(key, key.steps.size(), new Step(Action.TAP, labels, 100))));
            link(form, "添加键盘输入", null, () -> editStep(key, key.steps.size(), new Step(Action.TAP, "keyboard_switch", 100)));
            link(form, "添加等待", null, () -> editStep(key, key.steps.size(), new Step(Action.WAIT, "", 100)));
        }
        Modal builder = modal("编辑宏按键", form).setPositiveButton("完成", null);
        if (!key.steps.isEmpty()) builder.setNeutralButton("清空", (dialog, which) -> post(() -> host.showDialog(
                new AlertDialog.Builder(getContext()).setTitle("清空宏按键？").setNegativeButton("取消", null)
                        .setPositiveButton("清空", (ignored, button) -> {
                            key.steps.clear();
                            keyChanged(false);
                        }).create())));
        builder.show();
    }

    private void editStep(Key key, int index, Step step) {
        LinearLayout form = form();
        Action[] action = {step.action()};
        String[] binding = {step.label()};
        boolean fixed = step.label().isEmpty() || "keyboard_switch".equals(step.label());
        if (!fixed) {
            link(form, "当前按键", KeyMappingKeys.titles(step.label()), () -> pick("更换宏按键", draft.gamepad, 1, 4,
                    binding[0], selection -> editStep(key, index, new Step(step.action(), selection, step.delay()))));
            LinearLayout choices = horizontal(Gravity.CENTER);
            ArrayList<TextView> buttons = new ArrayList<>();
            for (Action type : new Action[]{Action.TAP, Action.DOWN, Action.UP}) {
                TextView btn = button(type.title, action[0] == type, () -> {
                    action[0] = type;
                    for (TextView choice : buttons) tintButton(choice, choice.getText().toString().equals(type.title));
                });
                buttons.add(btn);
                choices.addView(btn, weightButton());
            }
            form.addView(choices, matchWrap());
        }
        EditText delay = edit("触发间隔（ms）", Integer.toString(step.delay()), 5);
        delay.setInputType(InputType.TYPE_CLASS_NUMBER);
        form.addView(delay, matchWrap());
        Modal builder = modal("按键行为", form).setNegativeButton("取消", null)
                .setPositiveButton("确定", null);
        boolean existing = index < key.steps.size();
        if (existing) builder.setNeutralButton("移除", (dialog, which) -> {
            key.steps.remove(index);
            keyChanged(false);
            post(() -> macro(key));
        });
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int pause;
            try { pause = Integer.parseInt(delay.getText().toString()); }
            catch (NumberFormatException error) { pause = -1; }
            if (pause < 0 || pause > 30000) {
                delay.setError("请输入 0 至 30000 毫秒");
                return;
            }
            Step replacement = new Step(action[0], binding[0], pause);
            if (existing) key.steps.set(index, replacement);
            else key.steps.add(replacement);
            keyChanged(false);
            dialog.dismiss();
            macro(key);
        });
    }

    private void collection(Key parent) {
        LinearLayout form = form();
        List<Key> members = draft.members(parent);
        for (int i = 0; i < parent.slots; i++) {
            Key member = null;
            for (Key candidate : members) if (candidate.slot == i) { member = candidate; break; }
            int index = i;
            if (member == null) link(form, "添加按键", null, () -> addToCollection(parent, index));
            else {
                Key selected = member;
                link(form, selected.title(), "编辑或移除", () -> {
                    host.showDialog(new AlertDialog.Builder(getContext()).setTitle(selected.title())
                            .setNegativeButton("取消", null)
                            .setNeutralButton("移除", (dialog, which) -> {
                                selected.collection = "";
                                keyChanged(true);
                                message("按键已移除并回到原本位置");
                                post(() -> collection(parent));
                            }).setPositiveButton("编辑", (dialog, which) -> post(() -> keySettings(selected))).create());
                });
            }
        }
        if (parent.slots < 10) link(form, "添加栏位", null, () -> {
            parent.slots++;
            keyChanged(true);
            collection(parent);
        });
        if (parent.slots > 2) link(form, "移除最后一个栏位", null, () -> {
            parent.slots--;
            for (Key member : members) if (member.slot >= parent.slots) member.collection = "";
            keyChanged(true);
            collection(parent);
        });
        modal(parent.type.title, form).setPositiveButton("完成", null).show();
    }

    private void addToCollection(Key parent, int index) {
        ArrayList<Key> choices = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        names.add("新建键位");
        for (Key key : draft.keys) {
            if (key.collection.isEmpty() && !key.type.isCollection() && key.type != Type.WHEEL) {
                choices.add(key);
                names.add(key.title());
            }
        }
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("选中按钮以添加到功能夹")
                .setItems(names.toArray(new String[0]), (dialog, which) -> {
                    if (which == 0) {
                        if (!draft.canAddKey()) { message("已达到按键数量上限"); return; }
                        post(() -> pick("添加按键", draft.gamepad, 1, 4, "", labels -> {
                            Key key = new Key(KeyMappingKeys.labels(labels).size() > 1 ? Type.COMBO : Type.KEY);
                            key.label = labels;
                            key.collection = parent.id;
                            key.slot = index;
                            draft.keys.add(key);
                            keyChanged(true);
                            collection(parent);
                        }));
                    } else {
                        Key key = choices.get(which - 1);
                        key.collection = parent.id;
                        key.slot = index;
                        keyChanged(true);
                        post(() -> collection(parent));
                    }
                }).create());
    }

    private void viewControl() {
        LinearLayout form = form();
        section(form, "基础设置");
        switchRow(form, "开启3D视角控制", draft.viewControl.enabled, value -> { draft.viewControl.enabled = value; dirty = true; });
        switchRow(form, "禁用游戏画面点击", draft.viewControl.noScreenTaps, value -> { draft.viewControl.noScreenTaps = value; dirty = true; });
        switchRow(form, "自动隐藏虚拟按键", draft.viewControl.autoHide, value -> { draft.viewControl.autoHide = value; dirty = true; });
        if (!host.hasRemoteCursorState()) note(form, "自动切换需要被控端提供光标状态");
        link(form, "游戏锁定鼠标时", null, () -> sceneSettings(draft.viewControl.in, "游戏锁定鼠标时"));
        link(form, "游戏解锁鼠标时", null, () -> sceneSettings(draft.viewControl.out, "游戏解锁鼠标时"));
        modal("视角控制", form).setPositiveButton("完成", null).show();
    }

    private void sceneSettings(Scene scene, String heading) {
        LinearLayout form = form();
        String[] zones = {"全屏", "右半屏", "左半屏"};
        link(form, "控制区域", zones[scene.zone], () -> host.showDialog(new AlertDialog.Builder(getContext())
                .setTitle("控制区域").setSingleChoiceItems(zones, scene.zone, (dialog, index) -> {
                    scene.zone = index;
                    dirty = true;
                    dialog.dismiss();
                    sceneSettings(scene, heading);
                }).setNegativeButton("取消", null).create()));
        slider(form, "X轴灵敏度", scene.xSensitivity, 0, 100, value -> { scene.xSensitivity = value; dirty = true; });
        slider(form, "Y轴灵敏度", scene.ySensitivity, 0, 100, value -> { scene.ySensitivity = value; dirty = true; });
        section(form, "操作方式");
        switchRow(form, "跟随鼠标移动", scene.move.enabled, value -> { scene.move.enabled = value; dirty = true; });
        switchRow(form, "轻点触发点击", scene.tap.enabled, value -> { scene.tap.enabled = value; dirty = true; });
        switchRow(form, "点击时移动到触点", scene.tap.absolute, value -> { scene.tap.absolute = value; dirty = true; });
        link(form, "滑动拖拽", dragTitle(scene.drag), () -> chooseDrag(scene.drag, () -> sceneSettings(scene, heading)));
        link(form, "长按拖拽", dragTitle(scene.hold), () -> chooseDrag(scene.hold, () -> sceneSettings(scene, heading)));
        modal(heading, form).setPositiveButton("完成", null).show();
    }

    private String dragTitle(KeyMappingPlan.Gesture gesture) {
        if (!gesture.enabled) return "关闭";
        return gesture.button == 1 ? "左键按住拖拽" : gesture.button == 2 ? "右键按住拖拽" : "中键按住拖拽";
    }

    private void chooseDrag(KeyMappingPlan.Gesture gesture, Runnable back) {
        host.showDialog(new AlertDialog.Builder(getContext()).setTitle("操作方式")
                .setSingleChoiceItems(new String[]{"关闭", "左键按住拖拽", "右键按住拖拽", "中键按住拖拽"},
                        gesture.enabled ? gesture.button : 0, (dialog, index) -> {
                            gesture.enabled = index != 0;
                            if (index != 0) gesture.button = index;
                            dirty = true;
                            dialog.dismiss();
                            back.run();
                        }).setNegativeButton("取消", null).create());
    }

    private final class Modal {
        final AlertDialog.Builder builder;
        Modal(AlertDialog.Builder builder) { this.builder = builder; }
        Modal setPositiveButton(String label, android.content.DialogInterface.OnClickListener action) { builder.setPositiveButton(label, action); return this; }
        Modal setNegativeButton(String label, android.content.DialogInterface.OnClickListener action) { builder.setNegativeButton(label, action); return this; }
        Modal setNeutralButton(String label, android.content.DialogInterface.OnClickListener action) { builder.setNeutralButton(label, action); return this; }
        AlertDialog show() {
            AlertDialog dialog = builder.create();
            host.showDialog(dialog);
            return dialog;
        }
    }

    private Modal modal(String heading, LinearLayout content) {
        ScrollView scroll = new ScrollView(getContext());
        scroll.setFocusableInTouchMode(true);
        scroll.addView(content, new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        scroll.requestFocus();
        return new Modal(new AlertDialog.Builder(getContext()).setTitle(heading).setView(scroll));
    }

    private LinearLayout fullPanel(String heading, Runnable back) {
        LinearLayout panel = vertical();
        panel.setBackgroundColor(Color.WHITE);
        panel.setClickable(true);
        addView(panel, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        LinearLayout header = horizontal(Gravity.CENTER_VERTICAL);
        TextView title = title(heading, 18, TEXT, true);
        title.setGravity(Gravity.CENTER);
        header.addView(button("‹", false, back), new LinearLayout.LayoutParams(dp(48), dp(44)));
        header.addView(title, new LinearLayout.LayoutParams(0, dp(48), 1f));
        header.addView(new View(getContext()), new LinearLayout.LayoutParams(dp(48), dp(44)));
        panel.addView(header, matchWrap());
        return panel;
    }

    private LinearLayout editBar() {
        LinearLayout bar = horizontal(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), 0, dp(8), 0);
        bar.setBackgroundColor(DARK);
        bar.setClickable(true);
        return bar;
    }

    private TextView editorButton(String name, Runnable click) {
        TextView view = title(name, 14, Color.WHITE, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), 0, dp(12), 0);
        view.setLayoutParams(new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        view.setOnClickListener(ignored -> click.run());
        return view;
    }

    private TextView tab(String name, boolean selected, Runnable click) {
        TextView view = button(name, selected, click);
        view.setTextSize(15);
        return view;
    }

    private void link(LinearLayout parent, String label, String value, Runnable action) {
        LinearLayout line = horizontal(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(dp(46));
        TextView name = title(label, 15, TEXT, false);
        name.setPadding(0, dp(6), dp(7), dp(6));
        line.addView(name, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        if (value != null && !value.isEmpty()) line.addView(title(value, 13, MUTED, false));
        TextView arrow = title(" ›", 18, MUTED, false);
        line.addView(arrow);
        line.setOnClickListener(view -> action.run());
        parent.addView(line, matchWrap());
    }

    private void switchRow(LinearLayout body, String name, boolean current, Consumer<Boolean> change) {
        Switch widget = new Switch(getContext());
        widget.setText(name);
        widget.setTextColor(TEXT);
        widget.setTextSize(15);
        widget.setMinHeight(dp(46));
        widget.setChecked(current);
        widget.setOnCheckedChangeListener((view, checked) -> change.accept(checked));
        body.addView(widget, matchWrap());
    }

    private void slider(LinearLayout body, String name, int value, int min, int max, IntConsumer change) {
        TextView text = title(name + "  " + value, 14, TEXT, false);
        text.setPadding(0, dp(8), 0, 0);
        body.addView(text, matchWrap());
        SeekBar slider = new SeekBar(getContext());
        slider.setMax(max - min);
        slider.setProgress(value - min);
        slider.setContentDescription(name);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar widget, int progress, boolean fromUser) {
                if (!fromUser) return;
                text.setText(name + "  " + (progress + min));
                change.accept(progress + min);
            }
            @Override public void onStartTrackingTouch(SeekBar widget) { }
            @Override public void onStopTrackingTouch(SeekBar widget) { }
        });
        body.addView(slider, matchWrap());
    }

    private void section(LinearLayout body, String name) {
        TextView label = title(name, 13, MUTED, true);
        label.setPadding(0, dp(12), 0, dp(4));
        body.addView(label, matchWrap());
    }

    private void note(LinearLayout body, String value) {
        TextView label = title(value, 13, MUTED, false);
        label.setPadding(0, dp(6), 0, dp(10));
        body.addView(label, matchWrap());
    }

    private TextView title(String value, int size, int color, boolean bold) {
        TextView text = new TextView(getContext());
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return text;
    }

    private TextView button(String label, boolean primary, Runnable action) {
        TextView text = title(label, 13, TEXT, true);
        text.setGravity(Gravity.CENTER);
        text.setPadding(dp(3), 0, dp(3), 0);
        tintButton(text, primary);
        if (action != null) text.setOnClickListener(view -> action.run());
        return text;
    }

    private void tintButton(TextView text, boolean primary) {
        text.setBackground(round(primary ? BLUE : LIGHT, 9));
        text.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private EditText edit(String hint, String value, int max) {
        EditText input = new EditText(getContext());
        input.setTextColor(TEXT);
        input.setTextSize(15);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        input.setText(value);
        return input;
    }

    private void watch(EditText input, Consumer<String> changed) {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { changed.accept(text.toString()); }
            @Override public void afterTextChanged(Editable editable) { }
        });
    }

    private LinearLayout form() {
        LinearLayout form = vertical();
        form.setPadding(dp(18), dp(6), dp(18), dp(10));
        return form;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout horizontal(int gravity) {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(gravity);
        return layout;
    }

    private LinearLayout.LayoutParams matchWrap() { return new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT); }
    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = matchWrap();
        params.bottomMargin = dp(8);
        return params;
    }
    private LinearLayout.LayoutParams weightButton() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(42), 1f);
        params.setMargins(dp(3), dp(2), dp(3), dp(2));
        return params;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private void message(String value) { Toast.makeText(getContext(), value, Toast.LENGTH_SHORT).show(); }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private static final class PreviewActions implements KeyMappingOverlay.Actions {
        @Override public void key(Object owner, int code, boolean down) { }
        @Override public void button(int button, boolean down) { }
        @Override public void gamepad(String label, boolean down) { }
        @Override public void stick(boolean right, float x, float y) { }
        @Override public void keyboard() { }
        @Override public void wheel(int steps) { }
        @Override public void point(float x, float y) { }
        @Override public void move(float dx, float dy, boolean relative) { }
        @Override public void rightMouse(boolean down) { }
        @Override public void zoom(float scale, boolean down) { }
    }
}
