package com.uurustdesk;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import com.uurustdesk.KeyMappingPlan.Key;
import com.uurustdesk.KeyMappingPlan.Scene;
import com.uurustdesk.KeyMappingPlan.Type;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 独立的键位子视图让轮盘、虚拟键位和远控画面能各自接收不同触点。 */
final class KeyMappingOverlay extends FrameLayout {
    interface Actions extends KeyMappingInput.Output {
        void wheel(int steps);
        void point(float x, float y);
        void move(float dx, float dy, boolean relative);
        void rightMouse(boolean down);
        void zoom(float scale, boolean down);
    }

    interface Editing {
        void select(Key key);
        void moved(Key key);
    }

    private final Actions actions;
    private final RemoteView remote;
    private final KeyMappingInput input;
    private final ArrayList<KeyView> views = new ArrayList<>();
    private final CameraRegion camera;
    private final float density;
    private final int slop;
    private static final int[] DIRECTIONS = {0, 3, 2, 1};
    private KeyMappingPlan plan;
    private boolean mapping;
    private boolean suspended;
    private boolean editing;
    private boolean preview;
    private boolean hidden;
    private boolean vibrate;
    private boolean zoomAllowed = true;
    private Boolean cursorVisible;
    private Key selection;
    private Key opened;
    private Editing editor;
    private boolean rightMouse;
    private boolean zoomHeld;
    private int rightInset;
    private int bottomInset;

    KeyMappingOverlay(Context context, RemoteView remote, Actions actions) {
        super(context);
        this.actions = actions;
        this.remote = remote;
        input = new KeyMappingInput(actions);
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setMotionEventSplittingEnabled(true);
        if (remote != null) addView(remote, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        camera = new CameraRegion();
        addView(camera, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        camera.setVisibility(GONE);
    }

    void display(KeyMappingPlan plan, boolean enabled) {
        release();
        if (this.plan != plan) hidden = false;
        this.plan = plan;
        mapping = enabled;
        preview = false;
        editing = false;
        editor = null;
        rebuild();
    }

    void edit(KeyMappingPlan draft, Key selected, Editing editor) {
        release();
        plan = draft;
        this.editor = editor;
        selection = selected;
        editing = true;
        rebuild();
    }

    void preview(KeyMappingPlan plan) {
        display(plan, true);
        preview = true;
        rebuild();
    }

    void refreshDraft(Key selected) {
        selection = selected;
        rebuild();
    }

    void selectDraft(Key selected) {
        selection = selected;
        for (KeyView view : views) view.invalidate();
    }

    void setSuspended(boolean value) {
        if (suspended == value) return;
        suspended = value;
        if (value) release();
        updateVisibility();
    }

    void setOptions(boolean vibrate, boolean zoomAllowed) {
        if (this.vibrate == vibrate && this.zoomAllowed == zoomAllowed) return;
        this.vibrate = vibrate;
        this.zoomAllowed = zoomAllowed;
        updateVisibility();
    }

    void setCursorVisible(Boolean visible) {
        boolean wasInGame = inGame();
        cursorVisible = visible;
        if (wasInGame != inGame() && mapping && !editing && plan.viewControl.enabled) {
            release();
            rebuild();
        }
    }

    void setSideControlsWidth(int width) {
        if (rightInset == width) return;
        rightInset = width;
        if (remote != null) remote.setSideControlsWidth(width);
        requestLayout();
    }

    void setBottomInset(int bottom) {
        if (bottomInset == bottom) return;
        bottomInset = bottom;
        requestLayout();
    }

    void close() {
        suspended = true;
        display(null, false);
    }

    void release() {
        camera.cancel();
        for (KeyView view : views) view.cancel();
        input.releaseAll();
        setRightMouse(false);
    }

    private void setRightMouse(boolean value) {
        if (rightMouse == value) return;
        rightMouse = value;
        actions.rightMouse(value);
    }

    private void rebuild() {
        opened = null;
        buildViews();
    }

    private void buildViews() {
        for (KeyView view : views) {
            view.cancel();
            removeView(view);
        }
        views.clear();
        if (plan != null && (mapping || editing)) {
            for (Key key : plan.keys) {
                if (key.collection.isEmpty() && (editing || key.visible) && key.freeWheel && key.type == Type.WHEEL) {
                    addKey(key, null);
                }
            }
            for (Key key : plan.keys) {
                if (key.collection.isEmpty() && (editing || key.visible) && !(key.freeWheel && key.type == Type.WHEEL)) {
                    addKey(key, null);
                }
            }
            if (opened != null && opened.type == Type.TABLE) {
                for (Key member : plan.members(opened)) if (member.visible) addKey(member, opened);
            }
        }
        updateVisibility();
        requestLayout();
    }

    private void addKey(Key key, Key collection) {
        KeyView view = new KeyView(key, collection);
        views.add(view);
        addView(view, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
    }

    private void updateVisibility() {
        boolean active = mapping && !suspended && plan != null;
        boolean hideAutomatically = active && plan.viewControl.enabled && plan.viewControl.autoHide && !inGame();
        for (KeyView view : views) {
            boolean keyVisible = view.key.type == Type.VISIBILITY || (!hidden && (!hideAutomatically || !view.key.autoHide));
            view.setVisibility(editing || (active && keyVisible) ? VISIBLE : GONE);
        }
        boolean cameraActive = active && !preview && !hidden && plan.viewControl.enabled;
        Scene scene = cameraActive ? scene() : null;
        boolean hasGestures = scene != null && (scene.move.enabled || scene.tap.enabled || scene.drag.enabled
                || scene.hold.enabled || (inGame() && plan.viewControl.noScreenTaps));
        camera.setVisibility(editing || hasGestures ? VISIBLE : GONE);
        if (remote != null) {
            remote.setKeyMappingMode(active && !editing && !hidden && !hideAutomatically,
                    !active || zoomAllowed, cameraActive && inGame());
        }
        requestLayout();
    }

    private boolean inGame() { return !Boolean.TRUE.equals(cursorVisible); }
    private Scene scene() { return inGame() ? plan.viewControl.in : plan.viewControl.out; }

    private int dp(float value) { return Math.round(value * density); }
    private int areaWidth() { return Math.max(1, getWidth() - rightInset); }
    private int areaHeight() { return Math.max(1, getHeight() - bottomInset); }
    private float limit(float value, float min, float max) { return Math.max(min, Math.min(value, max)); }

    private int diameter(Key key, int width, int height) {
        float step = 2f * (key.maximumSize() - key.minimumSize()) / 19f;
        int rate = Math.round((key.size - key.minimumSize()) * 2f / step);
        float padding = key.type == Type.WHEEL || key.isMouse() ? 4 : 0;
        float size = 2f * key.minimumSize() + rate * step + padding;
        return Math.max(12, Math.round(Math.min(Math.min(width, height) * 0.7f, dp(size))));
    }

    private boolean ignoreOutsideZone() {
        return plan != null && inGame() && plan.viewControl.noScreenTaps;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        int width = Math.max(1, getMeasuredWidth() - rightInset);
        int height = Math.max(1, getMeasuredHeight() - bottomInset);
        boolean half = !editing && plan != null && scene().zone != 0 && !ignoreOutsideZone();
        camera.measure(MeasureSpec.makeMeasureSpec(half ? width / 2 : width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        for (KeyView view : views) {
            int diameter = diameter(view.key, width, height);
            view.diameter = diameter;
            boolean free = view.isFree();
            int measuredWidth = free ? width / 2 : diameter;
            int measuredHeight = free ? height : diameter;
            view.measure(MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY));
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        int width = areaWidth();
        int height = areaHeight();
        int cameraLeft = !editing && plan != null && scene().zone == 1 ? width - camera.getMeasuredWidth() : 0;
        camera.layout(cameraLeft, 0, cameraLeft + camera.getMeasuredWidth(), height);
        for (KeyView view : views) {
            if (view.isFree()) {
                view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
                continue;
            }
            int side = view.diameter;
            float x = view.key.x * width;
            float y = view.key.y * height;
            if (view.collection != null) {
                Key parent = view.collection;
                int direction = parent.x > 0.5f ? -1 : 1;
                int columns = Math.max(1, Math.min(parent.slots, width / (side + dp(6)) / 2));
                int row = view.key.slot / columns;
                int column = view.key.slot % columns;
                x = parent.x * width + direction * ((column + 1) * (side + dp(6)));
                y = parent.y * height + (parent.y > 0.5f ? -1 : 1) * row * (side + dp(6));
            }
            int start = Math.round(limit(x - side / 2f, 0, Math.max(0, width - side)));
            int end = Math.round(limit(y - side / 2f, 0, Math.max(0, height - side)));
            view.layout(start, end, start + side, end + side);
        }
    }

    private void showCollection(Key key) {
        opened = opened == key ? null : key;
        // 等当前触点派发完再增删视图，避免破坏 Android 的多指分发链。
        post(() -> {
            if (!mapping || suspended || editing) return;
            for (int i = views.size() - 1; i >= 0; i--) {
                KeyView view = views.get(i);
                if (view.collection != null) {
                    view.cancel();
                    views.remove(i);
                    removeView(view);
                }
                view.invalidate();
            }
            if (opened != null) {
                for (Key member : plan.members(opened)) if (member.visible) addKey(member, opened);
            }
            updateVisibility();
        });
    }

    private final class KeyView extends View {
        final Key key;
        final Key collection;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Drawable icon;
        final Drawable knob;
        int diameter;
        int pointer = -1;
        float lastX;
        float lastY;
        float rootDownX;
        float rootDownY;
        float rootStartX;
        float rootStartY;
        float centerX;
        float centerY;
        float knobX;
        float knobY;
        float scroll;
        boolean moved;
        boolean locked;
        Key selectedMember;

        KeyView(Key key, Key collection) {
            super(KeyMappingOverlay.this.getContext());
            this.key = key;
            this.collection = collection;
            int iconId = switch (key.type) {
                case SCROLL -> R.drawable.uu_vk_wheel_scroll;
                case SCROLL_ONE -> "down".equals(key.label) ? R.drawable.uu_vk_wheel_down : R.drawable.uu_vk_wheel_up;
                case VISIBILITY -> R.drawable.uu_vk_visibility;
                case KEYBOARD -> R.drawable.uu_vk_keyboard;
                case RIGHT_MOUSE -> R.drawable.uu_vk_right_mode;
                case ZOOM -> R.drawable.uu_vk_zoom;
                case KEY -> switch (KeyMappingKeys.mouse(key.label)) {
                    case 1 -> R.drawable.uu_vk_left;
                    case 2 -> R.drawable.uu_vk_right;
                    case 3 -> R.drawable.uu_vk_middle;
                    case 4 -> R.drawable.uu_vk_back;
                    case 5 -> R.drawable.uu_vk_forward;
                    default -> 0;
                };
                default -> 0;
            };
            icon = iconId == 0 ? null : getContext().getDrawable(iconId);
            knob = key.type == Type.WHEEL || key.type == Type.ROUND ? getContext().getDrawable(R.drawable.uu_vk_wheel_knob) : null;
            setContentDescription(key.title());
            refreshAppearance();
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        void refreshAppearance() {
            setAlpha(editing ? Math.max(0.2f, key.opacity) * (key.visible ? 1 : 0.45f)
                    : pointer >= 0 || locked ? 1f : key.opacity);
            invalidate();
        }

        boolean isFree() { return !editing && !preview && key.type == Type.WHEEL && key.freeWheel; }
        boolean stick() { return key.type == Type.WHEEL && (key.label.equals(KeyMappingKeys.GAMEPAD_LEFT)
                || key.label.equals(KeyMappingKeys.GAMEPAD_RIGHT)); }
        boolean rightStick() { return key.label.equals(KeyMappingKeys.GAMEPAD_RIGHT); }
        boolean dial() { return key.type == Type.WHEEL || (key.type == Type.ROUND && pointer >= 0); }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (isFree() && pointer < 0) return;
            float cx = isFree() ? centerX : getWidth() * 0.5f;
            float cy = isFree() ? centerY : getHeight() * 0.5f;
            float radius = Math.max(dp(1), diameter * 0.5f - dp(4));
            boolean active = locked || (pointer >= 0 && !editing) || (editing && selection == key) || opened == key;
            if (active) {
                paint.setColor(0x33639cff);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(4));
                canvas.drawCircle(cx, cy, radius + dp(2), paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x70000000);
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(active ? 0xff639cff : 0x1fffffff);
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setStyle(Paint.Style.FILL);
            int color = active ? 0xff639cff : 0xe0ffffff;
            if (dial()) {
                if (knob != null) drawIcon(canvas, knob, cx + knobX, cy + knobY, radius * 0.34f);
                if (key.type == Type.ROUND) drawCollection(canvas, cx, cy, radius, color);
                if (key.type == Type.WHEEL && !stick()) {
                    float dist = radius * 0.66f;
                    String[] labels = KeyMappingKeys.directions(key.label);
                    drawLabel(canvas, KeyMappingKeys.title(labels[0]), cx, cy - dist, radius * 0.31f, color);
                    drawLabel(canvas, KeyMappingKeys.title(labels[1]), cx - dist, cy, radius * 0.31f, color);
                    drawLabel(canvas, KeyMappingKeys.title(labels[2]), cx, cy + dist, radius * 0.31f, color);
                    drawLabel(canvas, KeyMappingKeys.title(labels[3]), cx + dist, cy, radius * 0.31f, color);
                }
            } else if (icon != null) {
                float iconSize = radius * (key.type == Type.SCROLL ? 0.82f : 0.57f);
                drawIcon(canvas, icon, cx, cy, iconSize);
            } else {
                String text = key.title();
                if (key.type == Type.SCROLL) text = "↕";
                if (key.type == Type.TABLE) text = key.name.isEmpty() ? "☷" : key.name;
                if (key.type == Type.ROUND) text = key.name.isEmpty() ? "◉" : key.name;
                float textSize = Math.min(dp(26), radius * 0.72f);
                drawLabel(canvas, text, cx, key.description.isEmpty() ? cy : cy - textSize * 0.25f, textSize, color);
                drawLabel(canvas, key.description, cx, cy + textSize * 0.55f, textSize * 0.55f, 0x99ffffff);
            }
        }

        private void drawIcon(Canvas canvas, Drawable drawable, float x, float y, float radius) {
            float ratio = (float) drawable.getIntrinsicWidth() / Math.max(1, drawable.getIntrinsicHeight());
            float dx = radius * Math.min(1f, ratio);
            float dy = radius * Math.min(1f, 1f / ratio);
            drawable.setBounds(Math.round(x - dx), Math.round(y - dy), Math.round(x + dx), Math.round(y + dy));
            drawable.draw(canvas);
        }

        private void drawCollection(Canvas canvas, float cx, float cy, float radius, int color) {
            for (Key member : plan.members(key)) {
                if (!member.visible) continue;
                double angle = Math.PI * 2 * member.slot / key.slots;
                float x = cx + (float) Math.sin(angle) * radius * 0.66f;
                float y = cy - (float) Math.cos(angle) * radius * 0.66f;
                drawLabel(canvas, member.title(), x, y, radius * 0.26f, member == selectedMember ? color : 0xe0ffffff);
            }
        }

        private void drawLabel(Canvas canvas, String text, float x, float y, float size, int color) {
            if (text.isEmpty()) return;
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(size);
            float width = paint.measureText(text);
            float maxWidth = diameter * 0.76f;
            if (width > maxWidth) paint.setTextSize(size * maxWidth / width);
            paint.setColor(color);
            canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2f, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (preview || (!editing && (!mapping || suspended))) return false;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!editing && mouse(event)) return false;
                float x = event.getX();
                float y = event.getY();
                if (!isFree() && Math.hypot(x - getWidth() / 2f, y - getHeight() / 2f) > diameter / 2f) return false;
                start(event);
                return true;
            }
            if (pointer < 0) return true;
            if (action == MotionEvent.ACTION_CANCEL) {
                cancel();
                return true;
            }
            int index = event.findPointerIndex(pointer);
            if (index < 0) return true;
            if (action == MotionEvent.ACTION_MOVE) move(event.getX(index), event.getY(index));
            if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                    && event.getPointerId(event.getActionIndex()) == pointer) finish();
            return true;
        }

        private void start(MotionEvent event) {
            pointer = event.getPointerId(0);
            lastX = event.getX();
            lastY = event.getY();
            rootDownX = getLeft() + lastX;
            rootDownY = getTop() + lastY;
            rootStartX = key.x * areaWidth();
            rootStartY = key.y * areaHeight();
            centerX = isFree() ? lastX : getWidth() * 0.5f;
            centerY = isFree() ? lastY : getHeight() * 0.5f;
            moved = false;
            scroll = 0;
            if (editing) {
                editor.select(key);
            } else {
                if (vibrate) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                switch (key.type) {
                    case KEY, COMBO -> {
                        if (key.lock && locked) input.release(this);
                        else input.set(this, KeyMappingKeys.labels(key.label));
                        if (key.lock) locked = !locked;
                    }
                    case SCROLL_ONE -> actions.wheel("down".equals(key.label) ? -1 : 1);
                    case WHEEL -> moveWheel(lastX, lastY);
                    case MACRO -> input.runMacro(key);
                    case RIGHT_MOUSE -> setRightMouse(true);
                    case ZOOM -> {
                        zoomHeld = true;
                        actions.zoom(key.zoom, true);
                    }
                    case ROUND -> invalidate();
                    default -> { }
                }
            }
            refreshAppearance();
        }

        private void move(float x, float y) {
            float rootX = getLeft() + x;
            float rootY = getTop() + y;
            if (!moved && Math.hypot(rootX - rootDownX, rootY - rootDownY) >= slop) moved = true;
            if (editing) {
                if (moved) {
                    key.x = limit((rootStartX + rootX - rootDownX) / areaWidth(), 0, 1);
                    key.y = limit((rootStartY + rootY - rootDownY) / areaHeight(), 0, 1);
                    requestLayout();
                }
            } else {
                switch (key.type) {
                    case WHEEL -> moveWheel(x, y);
                    case ROUND -> moveCollection(x, y);
                    case SCROLL -> {
                        scroll += (lastY - y) * KeyMappingPlan.multiplier(key.sensitivity) / dp(18);
                        int steps = (int) scroll;
                        if (steps != 0) {
                            actions.wheel(steps);
                            scroll -= steps;
                        }
                    }
                    case KEY, COMBO -> {
                        if (key.drag && moved) actions.move((x - lastX) * KeyMappingPlan.multiplier(key.sensitivityX),
                                (y - lastY) * KeyMappingPlan.multiplier(key.sensitivityY), plan.viewControl.enabled && inGame());
                    }
                    default -> { }
                }
            }
            lastX = x;
            lastY = y;
        }

        private void moveWheel(float x, float y) {
            float radius = diameter * 0.5f;
            float dx = (x - centerX) / radius;
            float dy = (y - centerY) / radius;
            float distance = (float) Math.hypot(dx, dy);
            float deadzone = Math.min(0.9f, key.deadzone / 100f);
            float norm = Math.max(1, distance);
            knobX = dx / norm * radius * 0.60f;
            knobY = dy / norm * radius * 0.60f;
            if (stick()) {
                float scale = distance <= deadzone ? 0 : (Math.min(distance, 1f) - deadzone)
                        / Math.max(0.001f, distance * (1f - deadzone));
                input.stick(rightStick(), dx * scale, dy * scale);
            } else if (distance < deadzone || distance == 0) {
                input.release(this);
            } else {
                String[] directions = KeyMappingKeys.directions(key.label);
                double angle = Math.atan2(dx, -dy);
                int sector = (int) Math.round(angle / (Math.PI / (key.diagonal ? 4 : 2)));
                if (key.diagonal) {
                    sector = (sector + 8) % 8;
                    int axis = sector / 2;
                    if (sector % 2 == 0) input.set(this, Arrays.asList(directions[DIRECTIONS[axis]]));
                    else input.set(this, Arrays.asList(directions[DIRECTIONS[axis]], directions[DIRECTIONS[(axis + 1) % 4]]));
                } else {
                    input.set(this, Arrays.asList(directions[DIRECTIONS[(sector + 4) % 4]]));
                }
            }
            invalidate();
        }

        private void moveCollection(float x, float y) {
            float dx = x - centerX;
            float dy = y - centerY;
            Key member = null;
            if (Math.hypot(dx, dy) > diameter * 0.24f) {
                double angle = Math.atan2(dx, -dy) / (Math.PI * 2);
                int slot = Math.floorMod((int) Math.round(angle * key.slots), key.slots);
                for (Key item : plan.members(key)) {
                    if (item.slot == slot && item.visible) {
                        member = item;
                        break;
                    }
                }
            }
            if (member != selectedMember) {
                selectedMember = member;
                if (member != null && vibrate) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
            invalidate();
        }

        private void finish() {
            pointer = -1;
            if (editing) {
                if (moved) editor.moved(key);
            } else {
                switch (key.type) {
                    case KEY, COMBO -> { if (!key.lock) input.release(this); }
                    case SCROLL -> { if (!moved) actions.wheel(lastY < centerY ? 1 : -1); }
                    case WHEEL -> endWheel();
                    case ROUND -> activateMember();
                    case TABLE -> { if (!moved) showCollection(key); }
                    case RIGHT_MOUSE -> setRightMouse(false);
                    case ZOOM -> {
                        zoomHeld = false;
                        actions.zoom(key.zoom, false);
                    }
                    case VISIBILITY -> { if (!moved) toggleHidden(); }
                    case KEYBOARD -> { if (!moved) actions.keyboard(); }
                    default -> { }
                }
            }
            refreshAppearance();
        }

        private void activateMember() {
            Key member = selectedMember;
            selectedMember = null;
            if (member == null) return;
            switch (member.type) {
                case KEY, COMBO -> {
                    if (member.lock && isMemberLocked(member)) lockedMembers.remove(member);
                    else {
                        if (member.lock) lockedMembers.add(member);
                        input.set(member, KeyMappingKeys.labels(member.label));
                        if (!member.lock) postDelayed(() -> input.release(member), 45);
                        return;
                    }
                    input.release(member);
                }
                case SCROLL, SCROLL_ONE -> actions.wheel("down".equals(member.label) ? -1 : 1);
                case MACRO -> input.runMacro(member);
                case VISIBILITY -> toggleHidden();
                case KEYBOARD -> actions.keyboard();
                default -> { }
            }
        }

        private final ArrayList<Key> lockedMembers = new ArrayList<>();
        private boolean isMemberLocked(Key key) { return lockedMembers.contains(key); }

        private void toggleHidden() {
            hidden = !hidden;
            if (hidden) release();
            updateVisibility();
        }

        private void endWheel() {
            input.release(this);
            if (stick()) input.stick(rightStick(), 0, 0);
            knobX = knobY = 0;
        }

        void cancel() {
            if (pointer >= 0 && !editing) {
                if (key.type == Type.RIGHT_MOUSE) setRightMouse(false);
                if (key.type == Type.ZOOM) {
                    zoomHeld = false;
                    actions.zoom(key.zoom, false);
                }
                if (key.type == Type.WHEEL) endWheel();
            }
            pointer = -1;
            locked = false;
            selectedMember = null;
            for (Key key : lockedMembers) input.release(key);
            lockedMembers.clear();
            input.release(this);
            refreshAppearance();
        }
    }

    private final class CameraRegion extends View {
        private static final long HOLD_DELAY = 300;
        private final Object owner = new Object();
        private final Runnable hold = this::beginHold;
        private int pointer = -1;
        private int second = -1;
        private float startX;
        private float startY;
        private float x;
        private float y;
        private boolean moved;
        private boolean button;
        private boolean multi;
        private float pinchStart;

        CameraRegion() { super(KeyMappingOverlay.this.getContext()); }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (editing) return true;
            if (!mapping || suspended || plan == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    if (mouse(event)) return false;
                    cancel();
                    if (ignoreOutsideZone() && ((scene().zone == 1 && event.getX() < areaWidth() / 2f)
                            || (scene().zone == 2 && event.getX() > areaWidth() / 2f))) return true;
                    pointer = event.getPointerId(0);
                    startX = x = event.getX();
                    startY = y = event.getY();
                    if (scene().hold.enabled) postDelayed(hold, HOLD_DELAY);
                }
                case MotionEvent.ACTION_POINTER_DOWN -> {
                    removeCallbacks(hold);
                    input.release(owner);
                    button = false;
                    multi = true;
                    if ((zoomAllowed || zoomHeld) && second < 0 && pointer >= 0) {
                        second = event.getPointerId(event.getActionIndex());
                        pinchStart = span(event);
                        if (pinchStart > 0 && remote != null) remote.beginMappingPinch();
                    }
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (multi) {
                        float span = span(event);
                        if (span > 0 && pinchStart > 0 && remote != null) remote.updateMappingPinch(span / pinchStart);
                    } else {
                        int index = event.findPointerIndex(pointer);
                        if (index >= 0) move(event.getX(index), event.getY(index));
                    }
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    int id = event.getPointerId(event.getActionIndex());
                    if (id == pointer) {
                        if (!moved && !button && !multi && scene().tap.enabled
                                && (!inGame() || !plan.viewControl.noScreenTaps)) {
                            KeyMappingPlan.Gesture tap = scene().tap;
                            if (tap.absolute) actions.point(getLeft() + x, getTop() + y);
                            input.set(owner, Arrays.asList(mouseLabel(tap.button)));
                        }
                        cancel();
                    } else if (id == second) {
                        second = -1;
                        finishPinch();
                    }
                }
                case MotionEvent.ACTION_CANCEL -> cancel();
                default -> { }
            }
            return true;
        }

        private float span(MotionEvent event) {
            int a = event.findPointerIndex(pointer);
            int b = event.findPointerIndex(second);
            return a < 0 || b < 0 ? 0 : (float) Math.hypot(event.getX(a) - event.getX(b), event.getY(a) - event.getY(b));
        }

        private void beginHold() {
            if (pointer >= 0 && !moved) beginButton(scene().hold);
        }

        private void beginButton(KeyMappingPlan.Gesture gesture) {
            if (gesture.absolute) actions.point(getLeft() + x, getTop() + y);
            input.set(owner, Arrays.asList(mouseLabel(gesture.button)));
            button = true;
        }

        private String mouseLabel(int button) {
            int effective = button == 1 && rightMouse ? 2 : button;
            return switch (effective) {
                case 2 -> "MOUSE_SECONDARY";
                case 3 -> "MOUSE_TERTIARY";
                default -> "MOUSE_PRIMARY";
            };
        }

        private void move(float nextX, float nextY) {
            Scene scene = scene();
            if (!moved && Math.hypot(nextX - startX, nextY - startY) >= slop) {
                moved = true;
                removeCallbacks(hold);
                if (!button && scene.drag.enabled) beginButton(scene.drag);
            }
            if ((moved || button) && (scene.move.enabled || button)) {
                if (!button && scene.move.absolute) actions.point(getLeft() + nextX, getTop() + nextY);
                else actions.move((nextX - x) * KeyMappingPlan.multiplier(scene.xSensitivity),
                        (nextY - y) * KeyMappingPlan.multiplier(scene.ySensitivity), inGame());
            }
            x = nextX;
            y = nextY;
        }

        void cancel() {
            removeCallbacks(hold);
            input.release(owner);
            pointer = second = -1;
            moved = button = multi = false;
            finishPinch();
        }

        private void finishPinch() {
            if (pinchStart > 0 && remote != null) remote.finishMappingPinch();
            pinchStart = 0;
        }
    }

    private static boolean mouse(MotionEvent event) {
        return event.getToolType(event.getActionIndex()) == MotionEvent.TOOL_TYPE_MOUSE;
    }
}
