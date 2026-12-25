package com.uurustdesk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** 读写 UU 方案中的布局、键位和视角数据。 */
final class KeyMappingPlan {
    static final String DEFAULT_ID = "default";
    private static final String SHARE_PREFIX = "UU-RD-KM1.";
    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_KEYS = 128;
    private static final int MAX_STEPS = 100;
    private static final Object PLANS_LOCK = new Object();

    enum Type {
        KEY("single_key", "单键", 18), COMBO("combination_key", "组合键", 22),
        WHEEL("direction_swipehold", "轮盘", 70), SCROLL("directional_mouse_scroll", "双向滚轮", 18),
        SCROLL_ONE("oneway_mouse_scroll", "单向滚轮", 18),
        MACRO("macro_key", "宏按键", 22), TABLE("collection_table", "列表功能夹", 22),
        ROUND("collection_round", "轮盘功能夹", 22), VISIBILITY("visibility_switch", "一键隐藏所有按键", 22),
        KEYBOARD("keyboard_switch", "键盘输入", 22), RIGHT_MOUSE("right_mouse_mode", "鼠标右键模式", 22),
        ZOOM("quick_zoom", "界面快捷放大", 22);

        final String raw;
        final String title;
        final int size;

        Type(String raw, String title, int size) {
            this.raw = raw;
            this.title = title;
            this.size = size;
        }

        static Type from(String raw, String label) {
            if ("function_key".equals(raw)) {
                for (Type type : values()) if (type.raw.equals(label)) return type;
                return null;
            }
            for (Type type : values()) if (type.raw.equals(raw)) return type;
            for (Type type : values()) if (type.raw.equals(label)) return type;
            return switch (raw) {
                case "", "default" -> KEY;
                case "combination", "combined_key", "combo_key", "combined" -> COMBO;
                case "letter_wheel" -> WHEEL;
                case "collection_wheel" -> ROUND;
                case "macro_sequence" -> MACRO;
                default -> null;
            };
        }

        boolean isCollection() { return this == TABLE || this == ROUND; }
    }

    enum Action {
        TAP("点击"), DOWN("按下"), UP("松开"), WAIT("等待");

        final String title;

        Action(String title) { this.title = title; }

        String raw() {
            return switch (this) {
                case TAP -> "click";
                case DOWN -> "press";
                case UP -> "release";
                case WAIT -> "delay";
            };
        }

        static Action from(String raw, boolean hasKey) {
            return switch (raw) {
                case "down", "press", "key_down" -> DOWN;
                case "up", "release", "key_up" -> UP;
                case "wait", "delay", "interval" -> WAIT;
                default -> hasKey ? TAP : WAIT;
            };
        }
    }

    static final class Key {
        String id = UUID.randomUUID().toString();
        Type type;
        String label = "";
        String name = "";
        String description = "";
        String collection = "";
        int slot = 0;
        int slots = 4;
        float x = 0.5f;
        float y = 0.5f;
        int size;
        boolean visible = true;
        float opacity = 1f;
        boolean lock;
        boolean drag;
        boolean autoHide;
        boolean freeWheel;
        boolean diagonal;
        int deadzone = 0;
        int sensitivity = 50;
        int sensitivityX = 50;
        int sensitivityY = 50;
        float zoom = 1.5f;
        final ArrayList<Step> steps = new ArrayList<>();

        Key(Type type) {
            this.type = type;
            size = type.size;
        }

        String title() {
            if (!name.isEmpty() && !"wasd".equals(name) && !"direction arrow".equals(name)) return name;
            return switch (type) {
                case KEY -> KeyMappingKeys.title(label);
                case COMBO, WHEEL -> KeyMappingKeys.titles(label);
                case SCROLL -> "↕";
                case SCROLL_ONE -> "down".equals(label) ? "↓" : "↑";
                case VISIBILITY -> "隐藏按键";
                case KEYBOARD -> "键盘";
                case RIGHT_MOUSE -> "右键模式";
                case ZOOM -> "放大";
                default -> type.title;
            };
        }

        boolean isMouse() {
            return type == Type.SCROLL || type == Type.SCROLL_ONE || (type == Type.KEY && KeyMappingKeys.mouse(label) != 0);
        }

        int minimumSize() { return type == Type.WHEEL ? 60 : isMouse() ? 10 : 14; }
        int maximumSize() { return type == Type.WHEEL ? 155 : isMouse() ? 48 : 52; }

        static Key read(JSONObject json) {
            String label = json.optString("label").trim();
            Type type = Type.from(json.optString("type"), label);
            if (type == null) return null;
            Key key = new Key(type);
            key.id = limited(json.optString("id", key.id), 80);
            if (key.id.isEmpty()) key.id = UUID.randomUUID().toString();
            key.label = limited(label, 120);
            if (key.type == Type.WHEEL) {
                key.label = switch (key.label) {
                    case "wasd" -> KeyMappingKeys.WASD;
                    case "direction arrow" -> KeyMappingKeys.ARROWS;
                    case "gamepad_dpad" -> KeyMappingKeys.GAMEPAD_ARROWS;
                    default -> key.label;
                };
            }
            key.name = limited(json.optString("display_name"), 40);
            key.description = limited(json.optString("description"), 80);
            JSONObject icon = object(json, "icon");
            key.size = bound(Math.round((float) icon.optDouble("radius", key.size)), key.minimumSize(), key.maximumSize());
            key.visible = icon.optBoolean("visibility", true);
            key.opacity = number(icon, "alpha", 100f, 0f, 100f) / 100f;
            JSONObject position = object(icon, "position");
            key.x = number(position, "rel_x", 50, 0, 100) / 100f;
            key.y = number(position, "rel_y", 50, 0, 100) / 100f;
            JSONObject extra = object(json, "extra");
            key.lock = extra.optBoolean("press_and_lock");
            key.drag = extra.optBoolean("press_can_be_dragged");
            key.sensitivity = percent(extra, "sensitivity", 50);
            key.sensitivityX = sensitivity(extra, "movable_x_sens");
            key.sensitivityY = sensitivity(extra, "movable_y_sens");
            key.zoom = number(extra, "zoom_factor", 1.5f, 1f, 4f);
            key.autoHide = extra.optBoolean("auto_hide", false);
            float deadzone = number(extra, "deadzone_percent", 0f, 0f, 100f);
            key.deadzone = Math.round(deadzone <= 1f ? deadzone * 100f : deadzone);
            key.diagonal = extra.optInt("round_part", 8) != 4;
            key.freeWheel = extra.optBoolean("bind_quadrant", extra.optInt("bind_quadrant", 0) == 3)
                    || position.optString("layout").equals("quadrant");
            if (key.type == Type.SCROLL_ONE && !extra.optString("direction").isEmpty()) {
                key.label = extra.optString("direction");
            }
            JSONObject collectionInfo = object(json, "collection_info");
            key.collection = limited(collectionInfo.optString("owner_id"), 80);
            key.slot = bound(collectionInfo.optInt("index"), 0, 9);
            key.slots = bound(extra.optInt("slots", collectionInfo.optInt("size", 4)), 2, 10);
            JSONArray sequence = json.optJSONArray("macro_sequence");
            for (int i = 0; sequence != null && i < Math.min(sequence.length(), MAX_STEPS); i++) {
                JSONObject step = sequence.optJSONObject(i);
                if (step == null) continue;
                JSONObject nested = step.optJSONObject("virtual_key");
                String stepLabel = nested == null ? step.optString("virtual_key") : nested.optString("label");
                if (step.isNull("virtual_key")) stepLabel = "";
                Action action = Action.from(step.optString("action"), !stepLabel.isEmpty());
                key.steps.add(new Step(action, limited(stepLabel, 120), bound(step.optInt("delay", 100), 0, 30000)));
            }
            return key;
        }

        JSONObject json() throws JSONException {
            String typeName = switch (type) {
                case KEYBOARD, VISIBILITY, RIGHT_MOUSE, ZOOM -> "function_key";
                default -> type.raw;
            };
            JSONObject json = new JSONObject().put("id", id).put("type", typeName).put("label", label)
                    .put("display_name", name).put("description", description);
            JSONObject position = new JSONObject().put("layout", "global")
                    .put("rel_x", x * 100d).put("rel_y", y * 100d);
            json.put("icon", new JSONObject().put("position", position).put("visibility", visible)
                    .put("radius", size).put("alpha", Math.round(opacity * 100f)));
            JSONObject extra = new JSONObject().put("press_and_lock", lock).put("press_can_be_dragged", drag)
                    .put("zoom_factor", zoom).put("sensitivity", sensitivity).put("auto_hide", autoHide)
                    .put("movable_x_sens", multiplier(sensitivityX)).put("movable_y_sens", multiplier(sensitivityY))
                    .put("round_part", diagonal ? 8 : 4).put("deadzone_percent", deadzone / 100f)
                    .put("bind_quadrant", freeWheel ? 3 : 0).put("slots", slots);
            if (type == Type.SCROLL_ONE) extra.put("direction", label);
            json.put("extra", extra);
            if (!collection.isEmpty()) json.put("collection_info", new JSONObject()
                    .put("owner_id", collection).put("index", slot));
            if (type == Type.MACRO) {
                JSONArray sequence = new JSONArray();
                for (Step step : steps) {
                    JSONObject item = new JSONObject().put("action", step.action().raw())
                            .put("delay", step.delay());
                    if (!step.label().isEmpty()) {
                        Key nested = new Key(Type.KEY);
                        nested.label = step.label();
                        item.put("virtual_key", nested.json());
                    }
                    sequence.put(item);
                }
                json.put("macro_sequence", sequence);
            }
            return json;
        }
    }

    record Step(Action action, String label, int delay) { }

    static final class ViewControl {
        boolean enabled;
        boolean noScreenTaps;
        boolean autoHide;
        final Scene in = new Scene(true);
        final Scene out = new Scene(false);

        void read(JSONObject json) {
            enabled = json.optBoolean("is_open");
            noScreenTaps = json.optBoolean("game_touch_forbidden");
            autoHide = json.optBoolean("auto_hide_open");
            JSONObject config = object(json, "config");
            in.read(object(config, "in_scene"));
            out.read(object(config, "out_scene"));
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("is_open", enabled).put("game_touch_forbidden", noScreenTaps)
                    .put("auto_hide_open", autoHide).put("config", new JSONObject()
                            .put("in_scene", in.json()).put("out_scene", out.json()));
        }
    }

    static final class Scene {
        int zone;
        int xSensitivity = 50;
        int ySensitivity = 50;
        final Gesture move;
        final Gesture tap = new Gesture(true, false);
        final Gesture drag = new Gesture(false, false);
        final Gesture hold = new Gesture(false, false);

        Scene(boolean locked) { move = new Gesture(locked, false); }

        void read(JSONObject json) {
            zone = switch (json.optString("zone")) {
                case "1", "right_half" -> 1;
                case "2", "left_half" -> 2;
                default -> 0;
            };
            xSensitivity = sensitivity(json, "sensitivity_x");
            ySensitivity = sensitivity(json, "sensitivity_y");
            move.read(json.optJSONObject("mouse_move"));
            tap.read(json.optJSONObject("tap"));
            drag.read(json.optJSONObject("drag"));
            hold.read(json.optJSONObject("press_drag"));
        }

        JSONObject json() throws JSONException {
            String region = zone == 1 ? "right_half" : zone == 2 ? "left_half" : "full";
            return new JSONObject().put("zone", region).put("sensitivity_x", multiplier(xSensitivity))
                    .put("sensitivity_y", multiplier(ySensitivity)).put("mouse_move", move.json()).put("tap", tap.json())
                    .put("drag", drag.json()).put("press_drag", hold.json());
        }
    }

    static final class Gesture {
        boolean enabled;
        boolean absolute;
        int button = 1;

        Gesture(boolean enabled, boolean absolute) {
            this.enabled = enabled;
            this.absolute = absolute;
        }

        void read(JSONObject json) {
            if (json == null) return;
            enabled = json.optBoolean("enable", enabled);
            absolute = json.optBoolean("move_to_click", absolute);
            if ("absolute".equals(json.optString("mouse_move"))) absolute = true;
            button = switch (json.optString("type")) {
                case "right" -> 2;
                case "middle" -> 3;
                default -> bound(json.optInt("button", 1), 1, 3);
            };
        }

        JSONObject json() throws JSONException {
            String type = button == 2 ? "right" : button == 3 ? "middle" : "left";
            return new JSONObject().put("enable", enabled).put("move_to_click", absolute).put("type", type);
        }
    }

    String id = UUID.randomUUID().toString();
    String name;
    String source = "";
    long updatedAt;
    boolean gamepad;
    final ViewControl viewControl = new ViewControl();
    final ArrayList<Key> keys = new ArrayList<>();

    KeyMappingPlan(String name) { this.name = name; }

    static KeyMappingPlan read(JSONObject json) throws JSONException {
        if (json.optJSONObject("content") != null) json = json.getJSONObject("content");
        JSONObject info = object(json, "config_info");
        JSONArray array = json.optJSONArray("virtual_keys");
        if (array == null && !json.has("config_info")) throw new JSONException("缺少方案内容");
        KeyMappingPlan plan = new KeyMappingPlan(limited(info.optString("name", "新建方案"), 40));
        plan.id = json.optString("local_id", plan.id);
        plan.updatedAt = json.optLong("updatedAt", json.optLong("updated_at", 0L));
        plan.source = limited(info.optString("source"), 80);
        String planType = info.optString("plan_type");
        plan.gamepad = "gamepad".equalsIgnoreCase(planType) || "2".equals(planType);
        plan.viewControl.read(object(json, "game_view_control"));
        for (int i = 0; array != null && i < Math.min(array.length(), MAX_KEYS); i++) {
            if (array.optJSONObject(i) == null) continue;
            Key key = Key.read(array.optJSONObject(i));
            if (key == null) continue;
            if (plan.key(key.id) != null) key.id = UUID.randomUUID().toString();
            plan.keys.add(key);
        }
        for (Key key : plan.keys) {
            Key parent = plan.key(key.collection);
            if (parent == null || !parent.type.isCollection() || key.type.isCollection()) key.collection = "";
        }
        return plan;
    }

    JSONObject json() throws JSONException {
        JSONArray array = new JSONArray();
        for (Key key : keys) array.put(key.json());
        return new JSONObject().put("local_id", id).put("config_info", new JSONObject().put("name", name)
                .put("source", source).put("plan_type", gamepad ? "gamepad" : "keyboard"))
                .put("game_view_control", viewControl.json()).put("virtual_keys", array)
                .put("updatedAt", updatedAt);
    }

    KeyMappingPlan copy() {
        try {
            return read(json());
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    Key key(String id) {
        if (id.isEmpty()) return null;
        for (Key key : keys) if (key.id.equals(id)) return key;
        return null;
    }

    List<Key> members(Key collection) {
        ArrayList<Key> result = new ArrayList<>();
        for (Key key : keys) if (collection.id.equals(key.collection)) result.add(key);
        result.sort((first, second) -> Integer.compare(first.slot, second.slot));
        return result;
    }

    boolean canAddKey() { return keys.size() < MAX_KEYS; }

    static KeyMappingPlan decode(String text) throws JSONException, IOException {
        return decodePlans(text, false).get(0);
    }

    static List<KeyMappingPlan> decodePlans(String text, boolean allowMany) throws JSONException, IOException {
        text = text.trim();
        if (text.isEmpty() || text.length() > MAX_BYTES * 2) throw new IOException("方案内容大小无效");
        if (text.startsWith(SHARE_PREFIX)) {
            byte[] compressed = Base64.decode(text.substring(SHARE_PREFIX.length()), Base64.URL_SAFE);
            try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                text = readText(input);
            }
        }
        if (!text.startsWith("[")) return java.util.Collections.singletonList(read(new JSONObject(text)));
        JSONArray plans = new JSONArray(text);
        if (plans.length() == 0) throw new JSONException("没有可导入的方案");
        ArrayList<KeyMappingPlan> result = new ArrayList<>();
        for (int i = 0; i < Math.min(plans.length(), allowMany ? 100 : 1); i++) {
            result.add(read(plans.getJSONObject(i)));
        }
        return result;
    }

    String share() throws IOException, JSONException {
        JSONObject data = json();
        data.remove("local_id");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream output = new GZIPOutputStream(buffer)) {
            output.write(data.toString().getBytes(StandardCharsets.UTF_8));
        }
        return SHARE_PREFIX + Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP | Base64.URL_SAFE);
    }

    static String readText(InputStream input) throws IOException {
        if (input == null) throw new IOException("无法读取方案");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > MAX_BYTES) throw new IOException("方案内容过大");
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    static final class Store {
        private static volatile Runnable onSyncChanged;

        static void setOnSyncChanged(Runnable callback) {
            onSyncChanged = callback;
        }

        static String exportLocalPlansJson(Context context) {
            SharedPreferences prefs = context.getSharedPreferences("key_mapping", Context.MODE_PRIVATE);
            synchronized (PLANS_LOCK) {
                // 云端 plans 数组同时携带墓碑项，旧客户端 read() 因缺少 config_info/virtual_keys 会安全跳过
                JSONArray result = new JSONArray();
                try {
                    JSONArray local = new JSONArray(prefs.getString("plans", "[]"));
                    for (int i = 0; i < local.length(); i++) {
                        JSONObject item = local.optJSONObject(i);
                        if (item != null) result.put(item);
                    }
                    JSONObject tombs = readTombstonesJson(prefs);
                    java.util.Iterator<String> ids = tombs.keys();
                    while (ids.hasNext()) {
                        String id = ids.next();
                        long deletedAt = tombs.optLong(id, 0L);
                        result.put(new JSONObject().put("local_id", id).put("deleted", true)
                                .put("updatedAt", deletedAt).put("deletedAt", deletedAt));
                    }
                } catch (JSONException ignored) {}
                return result.toString();
            }
        }

        static String exportLocalSelectionsJson(Context context) {
            SharedPreferences prefs = context.getSharedPreferences("key_mapping", Context.MODE_PRIVATE);
            synchronized (PLANS_LOCK) {
                JSONObject selections = new JSONObject();
                for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                    String key = entry.getKey();
                    if (key != null && key.startsWith("selected.") && entry.getValue() instanceof String value) {
                        try {
                            selections.put(key.substring("selected.".length()), value);
                        } catch (JSONException ignored) {}
                    }
                }
                return selections.toString();
            }
        }

        static int mergeRemoteKeymaps(Context context, JSONArray remotePlans, JSONObject remoteSelections) {
            return mergeRemoteKeymaps(context, remotePlans, remoteSelections, null);
        }

        static int mergeRemoteKeymaps(Context context, JSONArray remotePlans,
                JSONObject remoteSelections, Store activeStore) {
            SharedPreferences prefs = context.getSharedPreferences("key_mapping", Context.MODE_PRIVATE);
            int count;
            synchronized (PLANS_LOCK) {
                java.util.LinkedHashMap<String, JSONObject> localPlans = new java.util.LinkedHashMap<>();
                try {
                    JSONArray local = new JSONArray(prefs.getString("plans", "[]"));
                    for (int i = 0; i < local.length(); i++) {
                        JSONObject item = local.optJSONObject(i);
                        if (item == null || item.optBoolean("deleted", false)) continue;
                        String id = item.optString("local_id", "").trim();
                        if (!id.isEmpty() && !DEFAULT_ID.equals(id)) localPlans.put(id, item);
                    }
                } catch (JSONException ignored) {}
                JSONObject localTombJson = readTombstonesJson(prefs);
                java.util.LinkedHashMap<String, Long> mergedTombs = new java.util.LinkedHashMap<>();
                java.util.Iterator<String> ltKeys = localTombJson.keys();
                while (ltKeys.hasNext()) {
                    String id = ltKeys.next();
                    if (!id.isEmpty() && !DEFAULT_ID.equals(id)) mergedTombs.put(id, localTombJson.optLong(id, 0L));
                }

                java.util.LinkedHashMap<String, JSONObject> remoteLive = new java.util.LinkedHashMap<>();
                java.util.LinkedHashMap<String, Long> remoteTombs = new java.util.LinkedHashMap<>();
                if (remotePlans != null) {
                    for (int i = 0; i < remotePlans.length(); i++) {
                        JSONObject item = remotePlans.optJSONObject(i);
                        if (item == null) continue;
                        if (item.optBoolean("deleted", false)) {
                            String tid = item.optString("local_id", item.optString("id", "")).trim();
                            if (tid.isEmpty() || DEFAULT_ID.equals(tid)) continue;
                            long deletedAt = item.optLong("deletedAt", item.optLong("updatedAt", 0L));
                            Long prev = remoteTombs.get(tid);
                            if (prev == null || deletedAt > prev) remoteTombs.put(tid, deletedAt);
                            continue;
                        }
                        try {
                            KeyMappingPlan validated = read(item);
                            if (validated == null || DEFAULT_ID.equals(validated.id)) continue;
                            validated.id = validated.id.trim();
                            if (validated.id.isEmpty()) continue;
                            JSONObject planJson = validated.json();
                            JSONObject prev = remoteLive.get(validated.id);
                            if (prev == null || planJson.optLong("updatedAt", 0L) >= prev.optLong("updatedAt", 0L)) {
                                remoteLive.put(validated.id, planJson);
                            }
                        } catch (JSONException ignored) {
                            // 忽略远端格式异常的单条方案，避免破坏本地已有方案
                        }
                    }
                }
                for (java.util.Map.Entry<String, Long> entry : remoteTombs.entrySet()) {
                    Long prev = mergedTombs.get(entry.getKey());
                    if (prev == null || entry.getValue() > prev) mergedTombs.put(entry.getKey(), entry.getValue());
                }

                java.util.LinkedHashSet<String> allIds = new java.util.LinkedHashSet<>();
                allIds.addAll(localPlans.keySet());
                allIds.addAll(mergedTombs.keySet());
                allIds.addAll(remoteLive.keySet());
                allIds.addAll(remoteTombs.keySet());
                java.util.LinkedHashMap<String, JSONObject> mergedPlans = new java.util.LinkedHashMap<>();
                for (String id : allIds) {
                    JSONObject lp = localPlans.get(id);
                    JSONObject rp = remoteLive.get(id);
                    JSONObject bestPlan = lp;
                    long bestUpdated = lp != null ? lp.optLong("updatedAt", 0L) : -1L;
                    if (rp != null) {
                        long ru = rp.optLong("updatedAt", 0L);
                        if (bestPlan == null || ru > bestUpdated) {
                            bestPlan = rp;
                            bestUpdated = ru;
                        }
                    }
                    Long tomb = mergedTombs.get(id);
                    long deletedAt = tomb != null ? tomb : -1L;
                    if (bestPlan != null && bestUpdated > deletedAt) {
                        mergedPlans.put(id, bestPlan);
                        mergedTombs.remove(id);
                    } else if (tomb != null) {
                        mergedTombs.put(id, deletedAt);
                    }
                }

                JSONArray merged = new JSONArray();
                for (JSONObject obj : mergedPlans.values()) merged.put(obj);
                JSONObject mergedTombJson = new JSONObject();
                try {
                    for (java.util.Map.Entry<String, Long> entry : mergedTombs.entrySet()) {
                        mergedTombJson.put(entry.getKey(), entry.getValue());
                    }
                } catch (JSONException ignored) {}
                SharedPreferences.Editor editor = prefs.edit()
                        .putString("plans", merged.toString())
                        .putString("plan_tombstones", mergedTombJson.toString());
                if (remoteSelections != null) {
                    java.util.Iterator<String> keys = remoteSelections.keys();
                    while (keys.hasNext()) {
                        String device = keys.next();
                        String planId = remoteSelections.optString(device, "").trim();
                        if (!device.isEmpty() && !planId.isEmpty()) {
                            editor.putString("selected." + device, planId);
                        }
                    }
                }
                editor.apply();
                if (activeStore != null) activeStore.reload();
                count = merged.length();
            }
            return count;
        }

        private static JSONObject readTombstonesJson(SharedPreferences prefs) {
            try {
                return new JSONObject(prefs.getString("plan_tombstones", "{}"));
            } catch (JSONException ignored) {
                return new JSONObject();
            }
        }

        private static void notifySyncChanged() {
            Runnable cb = onSyncChanged;
            if (cb != null) cb.run();
        }

        private final SharedPreferences preferences;
        private final String selection;
        private final KeyMappingPlan builtin;
        private final ArrayList<KeyMappingPlan> own = new ArrayList<>();

        Store(Context context, String device) {
            preferences = context.getSharedPreferences("key_mapping", Context.MODE_PRIVATE);
            selection = "selected." + device;
            KeyMappingPlan plan;
            try (InputStream input = context.getAssets().open("vkplan/default_vk_plan.json")) {
                plan = decode(readText(input));
            } catch (IOException | JSONException | IllegalArgumentException error) {
                plan = new KeyMappingPlan("编码常用");
            }
            plan.id = DEFAULT_ID;
            builtin = plan;
            synchronized (PLANS_LOCK) {
                loadOwnLocked();
            }
        }

        private void loadOwnLocked() {
            own.clear();
            try {
                JSONArray plans = new JSONArray(preferences.getString("plans", "[]"));
                for (int i = 0; i < plans.length(); i++) {
                    try {
                        JSONObject item = plans.getJSONObject(i);
                        if (item.optBoolean("deleted", false)) continue;
                        KeyMappingPlan local = read(item);
                        if (!local.id.isEmpty() && find(local.id) == null) own.add(local);
                    } catch (JSONException ignored) {
                        // 跳过损坏的单条方案，保留其余方案。
                    }
                }
            } catch (JSONException ignored) {
                // 仍可使用内置方案。
            }
        }

        public void reload() {
            synchronized (PLANS_LOCK) {
                loadOwnLocked();
            }
        }

        KeyMappingPlan builtin() { return builtin; }
        List<KeyMappingPlan> own() {
            synchronized (PLANS_LOCK) {
                return new ArrayList<>(own);
            }
        }

        KeyMappingPlan current() {
            synchronized (PLANS_LOCK) {
                KeyMappingPlan plan = find(preferences.getString(selection, DEFAULT_ID));
                return plan == null ? builtin : plan;
            }
        }

        KeyMappingPlan find(String id) {
            synchronized (PLANS_LOCK) {
                if (DEFAULT_ID.equals(id)) return builtin;
                for (KeyMappingPlan plan : own) if (plan.id.equals(id)) return plan;
                return null;
            }
        }

        void select(KeyMappingPlan plan) {
            synchronized (PLANS_LOCK) {
                preferences.edit().putString(selection, plan.id).apply();
            }
            notifySyncChanged();
        }

        boolean save(KeyMappingPlan plan, boolean apply) {
            boolean ok;
            synchronized (PLANS_LOCK) {
                KeyMappingPlan existing = find(plan.id);
                if (existing == builtin) return false;
                ArrayList<KeyMappingPlan> next = new ArrayList<>(own);
                if (existing == null) next.add(plan);
                else next.set(next.indexOf(existing), plan);
                plan.updatedAt = System.currentTimeMillis();
                JSONObject tombs = readTombstonesJson(preferences);
                tombs.remove(plan.id);
                ok = persist(next, apply ? plan.id : null, tombs);
            }
            if (ok) notifySyncChanged();
            return ok;
        }

        boolean remove(KeyMappingPlan plan) {
            boolean ok;
            synchronized (PLANS_LOCK) {
                ArrayList<KeyMappingPlan> next = new ArrayList<>(own);
                boolean removed = false;
                for (int i = 0; i < next.size(); i++) {
                    if (next.get(i).id.equals(plan.id)) {
                        next.remove(i);
                        removed = true;
                        break;
                    }
                }
                if (!removed) return false;
                KeyMappingPlan selectedPlan = current();
                String selected = selectedPlan != null && selectedPlan.id.equals(plan.id) ? DEFAULT_ID : null;
                JSONObject tombs = readTombstonesJson(preferences);
                try {
                    tombs.put(plan.id, System.currentTimeMillis());
                } catch (JSONException error) {
                    return false;
                }
                ok = persist(next, selected, tombs);
            }
            if (ok) notifySyncChanged();
            return ok;
        }

        private boolean persist(ArrayList<KeyMappingPlan> next, String selected, JSONObject tombstones) {
            try {
                JSONArray json = new JSONArray();
                for (KeyMappingPlan plan : next) json.put(plan.json());
                SharedPreferences.Editor editor = preferences.edit()
                        .putString("plans", json.toString())
                        .putString("plan_tombstones", tombstones.toString());
                if (selected != null) editor.putString(selection, selected);
                editor.apply();
                own.clear();
                own.addAll(next);
                return true;
            } catch (JSONException error) {
                return false;
            }
        }

        boolean setting(String name, boolean fallback) { return preferences.getBoolean(name, fallback); }
        void setSetting(String name, boolean value) {
            preferences.edit().putBoolean(name, value).apply();
        }
    }

    static JSONObject object(JSONObject json, String name) {
        JSONObject child = json.optJSONObject(name);
        return child == null ? new JSONObject() : child;
    }

    static int bound(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    static int percent(JSONObject json, String name, int fallback) { return bound(json.optInt(name, fallback), 0, 100); }

    private static int sensitivity(JSONObject json, String name) {
        float value = number(json, name, 1f, 0.01f, 100f);
        if (value > 8) return Math.round(value);
        return bound((int) Math.round(50 + 25 * Math.log(value) / Math.log(2)), 0, 100);
    }

    static float multiplier(int sensitivity) {
        return (float) Math.pow(2, (sensitivity - 50) / 25f);
    }

    private static float number(JSONObject json, String name, float fallback, float min, float max) {
        double value = json.optDouble(name, fallback);
        return Double.isFinite(value) ? (float) Math.max(min, Math.min(max, value)) : fallback;
    }

    static String limited(String text, int length) {
        return text.length() > length ? text.substring(0, length) : text;
    }
}
