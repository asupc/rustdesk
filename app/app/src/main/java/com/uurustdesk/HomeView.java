package com.uurustdesk;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

public final class HomeView extends LinearLayout {
    public interface Actions {
        void connect(String peerId);
        void showConnectDialog();
        void showRenameDialog(String peerId);
        void showServerSettings();
        void showAccountDialog();
        void removeSyncedDevice(String peerId);
        void refreshDevices();
    }

    private int PAGE;
    private int CARD;
    private int INK;
    private int SECONDARY;
    private int BORDER;
    private int BLUE;
    private int TINT;
    private int RIPPLE;
    private int SUCCESS;
    private int SUCCESS_TINT;
    private int WARNING;
    private int WARNING_TINT;
    private int ERROR;
    private int ERROR_TINT;
    private int NEUTRAL_TINT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private final Actions actions;
    private LinearLayout deviceList;
    private final Map<String, PeerItem> peerItems = new HashMap<>();
    private final Map<String, NativeSession.PeerStatus> peerStatuses = new HashMap<>();
    private LinearLayout connectionNotice;
    private TextView connectionNoticeText;
    private Button connectionRetry;
    private FrameLayout serverControl;
    private LinearLayout serverBadge;
    private FrameLayout serverIndicator;
    private LinearLayout accountBar;
    private TextView accountLabel;
    private TextView accountActionBadge;
    private TextView listHeading;
    private TextView refreshHint;
    private ScrollView deviceScroll;
    private boolean refreshing;
    private final Set<String> syncedPeerIds = new LinkedHashSet<>();
    private final Set<String> passwordlessPeerIds = new LinkedHashSet<>();

    private NativeSession.ServerStatus serverStatus = NativeSession.ServerStatus.UNCONFIGURED;
    private String accountUsername = "";
    private int accountDeviceCount;
    private List<String> recentPeers = Collections.emptyList();
    private Function<String, String> peerName = id -> "";
    private String failedPeer;
    private String failureMessage;
    private boolean darkTheme;

    public HomeView(Context context, Actions actions) {
        super(context);
        this.actions = Objects.requireNonNull(actions, "actions");
        buildContent();
    }

    private void buildContent() {
        Context context = getContext();
        darkTheme = HomeTheme.isDark(context);
        PAGE = context.getColor(R.color.home_page);
        CARD = context.getColor(R.color.home_card);
        INK = context.getColor(R.color.home_ink);
        SECONDARY = context.getColor(R.color.home_secondary);
        BORDER = context.getColor(R.color.home_border);
        BLUE = context.getColor(R.color.home_blue);
        TINT = context.getColor(R.color.home_tint);
        RIPPLE = context.getColor(R.color.home_ripple);
        SUCCESS = context.getColor(R.color.home_success);
        SUCCESS_TINT = context.getColor(R.color.home_success_tint);
        WARNING = context.getColor(R.color.home_warning);
        WARNING_TINT = context.getColor(R.color.home_warning_tint);
        ERROR = context.getColor(R.color.home_error);
        ERROR_TINT = context.getColor(R.color.home_error_tint);
        NEUTRAL_TINT = context.getColor(R.color.home_neutral_tint);
        setOrientation(VERTICAL);
        setBackgroundColor(PAGE);
        setFocusableInTouchMode(true);

        LinearLayout header = new PageColumn(context);
        header.setPadding(dp(18), dp(8), dp(18), 0);
        LayoutParams headerParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        headerParams.gravity = Gravity.CENTER_HORIZONTAL;
        addView(header, headerParams);

        serverControl = new FrameLayout(context);
        serverControl.setMinimumWidth(dp(48));
        serverControl.setMinimumHeight(dp(48));
        serverControl.setOnClickListener(view -> this.actions.showServerSettings());
        serverControl.setTooltipText("自建服务设置");
        configureAccessibleButton(serverControl);
        serverControl.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        serverBadge = row();
        serverBadge.setPadding(dp(8), dp(4), dp(8), dp(4));
        serverBadge.setDuplicateParentStateEnabled(true);
        serverBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        serverControl.addView(serverBadge, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL));

        serverIndicator = new FrameLayout(context);
        serverBadge.addView(serverIndicator, new LayoutParams(dp(14), dp(14)));
        setServerStatus(serverStatus);

        LinearLayout titleRow = row();
        titleRow.setBaselineAligned(false);
        titleRow.setMinimumHeight(dp(56));
        TextView title = heading("我的设备", 24);
        title.setIncludeFontPadding(false);
        titleRow.addView(new DeviceTitle(context, title, serverControl),
                new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        View add = iconControl(Symbol.PLUS, BLUE, TINT, "连接新设备");
        add.setOnClickListener(view -> this.actions.showConnectDialog());
        LayoutParams addParams = new LayoutParams(dp(48), dp(48));
        addParams.gravity = Gravity.TOP;
        addParams.topMargin = dp(4);
        titleRow.addView(add, addParams);
        addBlock(header, titleRow, 0);

        accountBar = row();
        accountBar.setPadding(dp(14), dp(10), dp(12), dp(10));
        accountBar.setBackground(touch(CARD, 12));
        accountBar.setOnClickListener(view -> this.actions.showAccountDialog());
        configureAccessibleButton(accountBar);
        accountLabel = label("未登录账号（免登录可用中转）", 13, SECONDARY);
        accountLabel.setMaxLines(1);
        accountLabel.setEllipsize(TextUtils.TruncateAt.END);
        accountBar.addView(accountLabel, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        accountActionBadge = label("登录账号", 12, BLUE);
        accountActionBadge.setTypeface(MEDIUM);
        accountActionBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        accountActionBadge.setBackground(shape(TINT, 8));
        LayoutParams badgeParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        badgeParams.setMarginStart(dp(8));
        accountBar.addView(accountActionBadge, badgeParams);
        addBlock(header, accountBar, 8);

        connectionNotice = row();
        connectionNotice.setPadding(dp(12), dp(4), dp(4), dp(4));
        connectionNotice.setBackground(shape(WARNING_TINT, 12));
        connectionNotice.setVisibility(GONE);
        connectionNoticeText = label("", 14, WARNING);
        connectionNoticeText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        connectionNotice.addView(connectionNoticeText, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        connectionRetry = button("重试");
        LayoutParams retryParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        retryParams.setMarginStart(dp(8));
        connectionNotice.addView(connectionRetry, retryParams);
        addBlock(header, connectionNotice, 4);

        ScrollView scroll = new RefreshScrollView(context);
        deviceScroll = scroll;
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout content = new PageColumn(context);
        content.setPadding(dp(18), dp(16), dp(18), dp(20));
        scroll.addView(content, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        refreshHint = label("下拉刷新", 12, SECONDARY);
        refreshHint.setGravity(Gravity.CENTER);
        refreshHint.setPadding(0, dp(8), 0, dp(8));
        refreshHint.setVisibility(GONE);
        refreshHint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addBlock(content, refreshHint, 0);
        listHeading = heading("最近连接", 15);
        addBlock(content, listHeading, 0);
        deviceList = column();
        deviceList.setBackground(shape(CARD, 12));
        deviceList.setClipToOutline(true);
        addBlock(content, deviceList, 10);
        requestFocus();
    }

    void updateTheme() {
        if (darkTheme == HomeTheme.isDark(getContext())) return;
        int scrollY = deviceScroll.getScrollY();
        removeAllViews();
        peerItems.clear();
        buildContent();
        setServerStatus(serverStatus);
        setAccountState(accountUsername, accountDeviceCount, refreshing);
        setRecentPeers(recentPeers, peerName);
        if (failedPeer != null) showConnectionFailure(failedPeer, failureMessage);
        deviceScroll.post(() -> deviceScroll.scrollTo(0, scrollY));
        requestApplyInsets();
    }

    private final class RefreshScrollView extends ScrollView {
        private final int touchSlop;
        private float startX;
        private float startY;
        private boolean pulling;
        private boolean pullEligible;

        RefreshScrollView(Context context) {
            super(context);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                startX = event.getX();
                startY = event.getY();
                pulling = false;
                pullEligible = !refreshing && !canScrollVertically(-1);
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && pullEligible && !refreshing
                    && !canScrollVertically(-1)) {
                float distance = event.getY() - startY;
                if (distance > touchSlop && distance > Math.abs(event.getX() - startX)) {
                    pulling = true;
                    return true;
                }
            }
            return super.onInterceptTouchEvent(event);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!pulling && event.getActionMasked() == MotionEvent.ACTION_MOVE
                    && pullEligible && !refreshing && !canScrollVertically(-1)) {
                float distance = event.getY() - startY;
                pulling = distance > touchSlop && distance > Math.abs(event.getX() - startX);
            }
            if (!pulling) return super.onTouchEvent(event);
            float distance = event.getY() - startY;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    refreshHint.setText(distance >= dp(80) ? "松开刷新" : "下拉刷新");
                    refreshHint.setVisibility(VISIBLE);
                    return true;
                case MotionEvent.ACTION_UP:
                    pulling = false;
                    refreshHint.setVisibility(GONE);
                    if (distance >= dp(80)) actions.refreshDevices();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pulling = false;
                    refreshHint.setVisibility(GONE);
                    return true;
                default:
                    return true;
            }
        }
    }

    void showConnectionFailure(String peerId, String message) {
        failedPeer = peerId;
        failureMessage = message;
        connectionNotice.setVisibility(VISIBLE);
        connectionNoticeText.setText(message);
        connectionRetry.setContentDescription("重试连接设备 " + peerId);
        connectionRetry.setOnClickListener(view -> actions.connect(peerId));
    }

    void clearConnectionFailure() {
        failedPeer = null;
        failureMessage = null;
        connectionNotice.setVisibility(GONE);
        connectionRetry.setOnClickListener(null);
    }

    void setAccountState(String username, int syncedCount, boolean syncing) {
        accountUsername = username;
        accountDeviceCount = syncedCount;
        refreshing = syncing;
        refreshHint.setText("正在刷新...");
        refreshHint.setVisibility(syncing ? VISIBLE : GONE);
        boolean loggedIn = username != null && !username.trim().isEmpty();
        if (loggedIn) {
            accountLabel.setText("账号：" + username.trim());
            accountLabel.setTextColor(INK);
            accountLabel.setTypeface(MEDIUM);
            if (syncing) {
                accountActionBadge.setText("同步中...");
                accountActionBadge.setTextColor(BLUE);
                accountActionBadge.setBackground(shape(TINT, 8));
            } else {
                accountActionBadge.setText("已同步 " + syncedCount + " 台");
                accountActionBadge.setTextColor(SUCCESS);
                accountActionBadge.setBackground(shape(SUCCESS_TINT, 8));
            }
            listHeading.setText("同步设备与最近连接");
            accountBar.setContentDescription("已登录账号 " + username.trim() + "，已同步 " + syncedCount + " 台设备");
        } else {
            accountLabel.setText("未登录账号（免登录可用中转）");
            accountLabel.setTextColor(SECONDARY);
            accountLabel.setTypeface(Typeface.DEFAULT);
            accountActionBadge.setText("登录账号");
            accountActionBadge.setTextColor(BLUE);
            accountActionBadge.setBackground(shape(TINT, 8));
            listHeading.setText("最近连接");
            accountBar.setContentDescription("未登录账号，点击登录以同步设备列表与按键映射");
        }
    }

    void setSyncedPeerIds(Set<String> ids) {
        syncedPeerIds.clear();
        if (ids != null) {
            syncedPeerIds.addAll(ids);
        }
    }

    void setPasswordlessPeerIds(Set<String> ids) {
        passwordlessPeerIds.clear();
        if (ids != null) {
            passwordlessPeerIds.addAll(ids);
        }
    }

    void setServerStatus(NativeSession.ServerStatus status) {
        serverStatus = status;
        BadgeStyle style = switch (status) {
            case UNCONFIGURED -> new BadgeStyle("未配置", "自建服务未配置", SECONDARY, NEUTRAL_TINT);
            case CHECKING -> new BadgeStyle("连接中", "正在连接自建服务并校验 Key", BLUE, TINT);
            case VERIFIED -> new BadgeStyle("已连接", "自建服务已连接", SUCCESS, SUCCESS_TINT);
            case KEY_REJECTED -> new BadgeStyle("Key 校验失败", "自建服务地址可达，Key 校验失败", ERROR, ERROR_TINT);
            case KEY_UNVERIFIED -> new BadgeStyle("Key 无法校验", "自建服务地址可达，无法校验 Key", WARNING, WARNING_TINT);
            case UNREACHABLE -> new BadgeStyle("连接失败", "无法连接自建服务", ERROR, ERROR_TINT);
            case CORE_UNAVAILABLE -> new BadgeStyle("核心不可用", "RustDesk 原生核心不可用", ERROR, ERROR_TINT);
        };
        View indicator;
        if (status == NativeSession.ServerStatus.CHECKING) {
            ProgressBar loading = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleSmall);
            loading.setIndeterminate(true);
            loading.setIndeterminateTintList(ColorStateList.valueOf(style.color()));
            indicator = loading;
        } else {
            Symbol symbol = status == NativeSession.ServerStatus.VERIFIED ? Symbol.CHECK : Symbol.GEAR;
            indicator = glyph(symbol, style.color(), 14);
        }
        serverIndicator.removeAllViews();
        serverIndicator.addView(indicator, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT));
        serverBadge.setBackground(touch(style.background(), 14));
        serverControl.setContentDescription(style.description() + "，打开自建服务设置");
    }

    private record BadgeStyle(String text, String description, int color, int background) {}

    private record PeerItem(View view, TextView badge, View arrow, String description) {}

    void markPeerStatusesChecking() {
        for (Map.Entry<String, PeerItem> entry : peerItems.entrySet()) {
            NativeSession.PeerStatus status = peerStatuses.get(entry.getKey());
            if (status == null || status == NativeSession.PeerStatus.UNKNOWN) {
                peerStatuses.put(entry.getKey(), NativeSession.PeerStatus.CHECKING);
                updatePeerStatus(NativeSession.PeerStatus.CHECKING, entry.getValue());
            }
        }
    }

    /** 仅合并传入设备的状态，不清空未包含的最近设备缓存，也不重置其徽章。 */
    void mergePeerStatuses(Map<String, NativeSession.PeerStatus> statuses) {
        if (statuses == null || statuses.isEmpty()) return;
        for (Map.Entry<String, PeerItem> entry : peerItems.entrySet()) {
            String id = entry.getKey();
            if (!statuses.containsKey(id)) continue;
            NativeSession.PeerStatus next = statuses.get(id);
            if (next == null) next = NativeSession.PeerStatus.UNKNOWN;
            if (next != peerStatuses.getOrDefault(id, NativeSession.PeerStatus.UNKNOWN)) {
                updatePeerStatus(next, entry.getValue());
            }
        }
        for (Map.Entry<String, NativeSession.PeerStatus> entry : statuses.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                peerStatuses.put(entry.getKey(), entry.getValue());
            }
        }
    }

    /** 全量替换在线状态缓存（未包含的设备重置为 UNKNOWN）。 */
    void setPeerStatuses(Map<String, NativeSession.PeerStatus> statuses) {
        for (Map.Entry<String, PeerItem> entry : peerItems.entrySet()) {
            String id = entry.getKey();
            NativeSession.PeerStatus next = statuses.getOrDefault(id, NativeSession.PeerStatus.UNKNOWN);
            if (next != peerStatuses.getOrDefault(id, NativeSession.PeerStatus.UNKNOWN)) {
                updatePeerStatus(next, entry.getValue());
            }
        }
        peerStatuses.clear();
        peerStatuses.putAll(statuses);
    }

    private void updatePeerStatus(NativeSession.PeerStatus status, PeerItem item) {
        BadgeStyle style = switch (status) {
            case ONLINE -> new BadgeStyle("在线", "在线", SUCCESS, SUCCESS_TINT);
            case OFFLINE -> new BadgeStyle("离线", "离线", SECONDARY, NEUTRAL_TINT);
            case CHECKING -> new BadgeStyle("检测中", "正在检测在线状态", BLUE, TINT);
            case UNKNOWN -> new BadgeStyle("状态未知", "在线状态未知", SECONDARY, NEUTRAL_TINT);
        };
        boolean offline = status == NativeSession.PeerStatus.OFFLINE;
        item.badge().setText(style.text());
        item.badge().setTextColor(style.color());
        item.badge().setBackground(shape(style.background(), 8));
        item.view().setClickable(true);
        item.view().setBackground(touch(Color.TRANSPARENT, 0));
        item.arrow().setAlpha(offline ? 0.28f : 1f);
        item.view().setContentDescription(item.description() + "，" + style.description()
                + (offline ? "，不可连接" : ""));
    }

    /** 在界面线程更新最近记录，按调用方给出的顺序展示。 */
    public void setRecentPeers(List<String> peers, Function<String, String> readName) {
        recentPeers = peers == null ? Collections.emptyList() : new ArrayList<>(peers);
        peerName = readName;
        Set<String> ids = new LinkedHashSet<>();
        if (peers != null) {
            for (String peer : peers) {
                if (peer != null) {
                    String id = normalizePeerId(peer);
                    if (!id.isEmpty()) {
                        ids.add(id);
                    }
                }
            }
        }
        peerStatuses.keySet().retainAll(ids);
        peerItems.clear();
        deviceList.removeAllViews();
        if (ids.isEmpty()) {
            addEmptyState();
            return;
        }
        for (String id : ids) {
            if (deviceList.getChildCount() > 0) {
                LayoutParams line = new LayoutParams(LayoutParams.MATCH_PARENT, dp(1));
                line.setMarginStart(dp(68));
                line.setMarginEnd(dp(16));
                deviceList.addView(divider(), line);
            }
            addDevice(id, readName.apply(id));
        }
    }

    private void addDevice(String id, String deviceName) {
        String displayId = displayPeerId(id);
        boolean hasName = !deviceName.isEmpty();
        LinearLayout item = row();
        item.setMinimumHeight(dp(68));
        item.setPadding(dp(14), dp(8), dp(12), dp(8));
        item.setBackground(touch(Color.TRANSPARENT, 0));
        item.addView(iconTile(Symbol.MONITOR, 22), new LayoutParams(dp(42), dp(42)));
        LinearLayout info = column();
        info.setPadding(dp(12), 0, dp(8), 0);
        TextView name = label(hasName ? deviceName : displayId, 16, INK);
        name.setTypeface(MEDIUM);
        name.setMaxLines(1);
        name.setEllipsize(hasName ? TextUtils.TruncateAt.END : TextUtils.TruncateAt.MIDDLE);
        if (!hasName) name.setTextDirection(View.TEXT_DIRECTION_LTR);
        addBlock(info, name, 0);
        boolean synced = syncedPeerIds.contains(id);
        String detailText = hasName ? "设备 ID " + displayId : "设备 ID";
        if (synced) detailText += " · 账号同步";
        if (passwordlessPeerIds.contains(id)) detailText += " · 同账号免密";
        TextView detail = label(detailText, 12, SECONDARY);
        detail.setMaxLines(1);
        detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        addBlock(info, detail, 2);
        item.addView(info, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout trailing = column();
        trailing.setGravity(Gravity.END);
        trailing.setMinimumWidth(dp(64));
        TextView badge = label("", 11, SECONDARY);
        badge.setTypeface(MEDIUM);
        badge.setGravity(Gravity.CENTER);
        badge.setSingleLine(true);
        badge.setIncludeFontPadding(false);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        trailing.addView(badge, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LayoutParams arrowParams = new LayoutParams(dp(24), dp(24));
        arrowParams.topMargin = dp(3);
        View arrow = glyph(Symbol.CHEVRON, SECONDARY, 16);
        trailing.addView(arrow, arrowParams);
        LayoutParams trailingParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        trailingParams.gravity = Gravity.TOP;
        item.addView(trailing, trailingParams);
        PeerItem peerItem = new PeerItem(item, badge, arrow,
                "连接设备 " + (hasName ? deviceName + "，设备 ID " + id : id));
        peerItems.put(id, peerItem);
        item.setOnClickListener(view -> {
            if (peerStatuses.get(id) == NativeSession.PeerStatus.OFFLINE) {
                Toast.makeText(getContext(), "设备已离线，无法连接", Toast.LENGTH_SHORT).show();
                return;
            }
            actions.connect(id);
        });
        updatePeerStatus(peerStatuses.getOrDefault(id, NativeSession.PeerStatus.UNKNOWN), peerItem);
        item.setOnLongClickListener(anchor -> {
            PopupMenu menu = new PopupMenu(getContext(), anchor, Gravity.END);
            menu.getMenu().add(0, 1, 0, "重命名");
            if (syncedPeerIds.contains(id)) {
                menu.getMenu().add(0, 2, 1, "从账号移除");
            }
            menu.setOnMenuItemClickListener(selected -> {
                if (selected.getItemId() == 2) {
                    actions.removeSyncedDevice(id);
                } else {
                    actions.showRenameDialog(id);
                }
                return true;
            });
            menu.show();
            return true;
        });
        item.setFocusable(true);
        addBlock(deviceList, item, 0);
    }

    private void addEmptyState() {
        LinearLayout empty = column();
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(20), dp(32), dp(20), dp(28));
        empty.addView(iconTile(Symbol.MONITOR, 29), new LayoutParams(dp(62), dp(62)));
        TextView title = label("暂无连接记录", 16, INK);
        title.setTypeface(MEDIUM);
        title.setGravity(Gravity.CENTER);
        addBlock(empty, title, 14);
        Button add = button("连接设备");
        add.setOnClickListener(view -> actions.showConnectDialog());
        LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(18);
        empty.addView(add, params);
        addBlock(deviceList, empty, 0);
    }

    // 去掉粘贴时带入的空白，也兼容中文输入法的全角数字，保留 RustDesk 地址及中继后缀。
    static String normalizePeerId(CharSequence value) {
        StringBuilder id = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
                continue;
            }
            if (ch >= '０' && ch <= '９') {
                ch = (char) ('0' + (ch - '０'));
            }
            id.append(ch);
        }
        return id.toString();
    }

    static String displayPeerId(String id) {
        if (id.length() <= 3) {
            return id;
        }
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            if (ch < '0' || ch > '9') {
                return id;
            }
        }
        StringBuilder display = new StringBuilder();
        for (int i = 0; i < id.length(); i++) {
            if (i > 0 && (id.length() - i) % 3 == 0) {
                display.append(' ');
            }
            display.append(id.charAt(i));
        }
        return display.toString();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private TextView heading(String title, int size) {
        TextView view = label(title, size, INK);
        view.setTypeface(MEDIUM);
        if (Build.VERSION.SDK_INT >= 28) {
            view.setAccessibilityHeading(true);
        }
        return view;
    }

    private Button button(String text) {
        Button button = new Button(getContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(15);
        button.setTypeface(MEDIUM);
        button.setMinHeight(dp(48));
        button.setPadding(dp(18), dp(9), dp(18), dp(9));
        button.setStateListAnimator(null);
        button.setTextColor(BLUE);
        button.setBackground(touch(TINT, 10));
        return button;
    }

    private Glyph iconTile(Symbol symbol, int size) {
        Glyph tile = glyph(symbol, BLUE, size);
        tile.setBackground(shape(TINT, 12));
        return tile;
    }

    private Glyph iconControl(Symbol symbol, int color, int background, String description) {
        Glyph control = glyph(symbol, color, 22);
        control.setContentDescription(description);
        control.setBackground(touch(background, 12));
        configureAccessibleButton(control);
        return control;
    }

    private void configureAccessibleButton(View control) {
        control.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        control.setFocusable(true);
        control.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    private Glyph glyph(Symbol symbol, int color, int size) {
        return new Glyph(getContext(), symbol, color, dp(size));
    }

    private View divider() {
        View line = new View(getContext());
        line.setBackgroundColor(BORDER);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return line;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private void addBlock(LinearLayout parent, View view, int top) {
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private RippleDrawable touch(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape(color, radius),
                shape(Color.WHITE, radius));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class DeviceTitle extends LinearLayout {
        private final View title;
        private final View status;
        private final int gap = dp(8);

        DeviceTitle(Context context, View title, View status) {
            super(context);
            this.title = title;
            this.status = status;
            setBaselineAligned(false);
            setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            addView(title, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            LayoutParams statusParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            statusParams.setMarginStart(gap);
            addView(status, statusParams);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            // 按实际文字尺寸判断是否换行，大字号下也保留完整标题和状态。
            boolean stacked = false;
            if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
                int naturalSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
                title.measure(naturalSpec, naturalSpec);
                status.measure(naturalSpec, naturalSpec);
                stacked = title.getMeasuredWidth() + gap + status.getMeasuredWidth() > MeasureSpec.getSize(widthSpec);
            }
            int orientation = stacked ? VERTICAL : HORIZONTAL;
            if (getOrientation() != orientation) {
                setOrientation(orientation);
                LayoutParams statusParams = (LayoutParams) status.getLayoutParams();
                statusParams.setMarginStart(stacked ? 0 : gap);
                status.setLayoutParams(statusParams);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private final class PageColumn extends LinearLayout {
        PageColumn(Context context) {
            super(context);
            setOrientation(VERTICAL);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int maxWidth = dp(560);
            if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                    && MeasureSpec.getSize(widthSpec) > maxWidth) {
                widthSpec = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.EXACTLY);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private enum Symbol { MONITOR, GEAR, PLUS, CHEVRON, CHECK }

    // 图标以统一的 24 单位坐标绘制，按控件尺寸居中缩放。
    private static final class Glyph extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Symbol symbol;
        private final int size;

        Glyph(Context context, Symbol symbol, int color, int size) {
            super(context);
            this.symbol = symbol;
            this.size = size;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int save = canvas.save();
            canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
            float scale = size / 24f;
            canvas.scale(scale, scale);
            switch (symbol) {
                case MONITOR:
                    canvas.drawRoundRect(3, 4, 21, 17, 2, 2, paint);
                    canvas.drawLine(12, 17, 12, 20, paint);
                    canvas.drawLine(8, 20, 16, 20, paint);
                    break;
                case GEAR:
                    canvas.drawCircle(12, 12, 7, paint);
                    canvas.drawCircle(12, 12, 2.5f, paint);
                    for (int i = 0; i < 8; i++) {
                        canvas.drawLine(12, 2.6f, 12, 5, paint);
                        canvas.rotate(45, 12, 12);
                    }
                    break;
                case PLUS:
                    canvas.drawLine(5, 12, 19, 12, paint);
                    canvas.drawLine(12, 5, 12, 19, paint);
                    break;
                case CHEVRON:
                    path.reset();
                    path.moveTo(9, 5);
                    path.lineTo(16, 12);
                    path.lineTo(9, 19);
                    canvas.drawPath(path, paint);
                    break;
                case CHECK:
                    path.reset();
                    path.moveTo(5, 12);
                    path.lineTo(10, 17);
                    path.lineTo(19, 7);
                    canvas.drawPath(path, paint);
                    break;
            }
            canvas.restoreToCount(save);
        }
    }
}
