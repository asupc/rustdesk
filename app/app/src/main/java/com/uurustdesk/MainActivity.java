package com.uurustdesk;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.Rational;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity implements HomeView.Actions, RemoteView.Actions,
        RemoteControls.Actions {
    private static final int SAVE_SCREENSHOT = 14;
    private static final int RECORD_MICROPHONE = 15;
    private static final int IMPORT_MAPPING_PLAN = 16;
    private static final String MOUSE_BUTTONS_PREFERENCE = "remote_mouse_buttons";
    private static final String SESSION_PORTRAIT_PREFERENCE = "remote_session_portrait";
    private static final String KEY_MAPPING_PREFERENCE = "remote_key_mapping";
    private static final String FOLLOW_CONTROLLER_RESOLUTION_PREF_PREFIX = "remote_follow_controller_resolution_";
    private static final String CONNECTION_INTERRUPTED_MESSAGE = "远程连接已中断，请检查网络及远端设备后重试。";
    private static final long PEER_STATUS_REFRESH_INTERVAL_MS = 15_000;
    private static final String PEER_NAME_PREFERENCE_PREFIX = "peer_name_";
    private static final String ACCOUNT_TOKEN_PREF = "account_token";
    private static final String ACCOUNT_USERNAME_PREF = "account_username";
    private static final String API_SERVER_PREF = "api_server";
    private record Display(int x, int y, boolean cursorEmbedded) {}
    private record Resolution(int width, int height) {
        String label() { return width + " × " + height; }
    }
    private record CursorShape(Bitmap bitmap, int hotX, int hotY) {}

    private record ServerConfig(String address, String key) {}

    private Configuration lastConfiguration;
    private SharedPreferences preferences;
    private WindowsLoginStore windowsLoginStore;
    private String windowsLoginScope;
    private boolean windowsAutoUnlockEnabled;
    private boolean windowsLoginAttempted;
    private long lastWindowsLoginAt;
    private final Handler windowsLoginHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingWindowsLogin;
    private ServerConfig server;
    private ConnectionDialog homeDialog;
    private final ExecutorService serverChecks = Executors.newSingleThreadExecutor();
    private Future<?> pendingServerCheck;
    private int serverCheckVersion;
    private final ExecutorService peerChecks = Executors.newSingleThreadExecutor();
    private final ExecutorService accountTasks = Executors.newSingleThreadExecutor();
    private final ExecutorService ticketTasks = Executors.newCachedThreadPool();
    private volatile String accountToken = "";
    private String accountUsername = "";
    private static final String SAME_ACCOUNT_TICKET_PREFIX = "__uu_same_account__:";
    private final List<String> syncedOrder = new ArrayList<>();
    private final Map<String, String> syncedNames = new HashMap<>();
    private final Set<String> passwordlessPeerIds = new LinkedHashSet<>();
    private boolean triedSameAccountTicket;
    private boolean ticketWaiting;
    private int ticketAttemptGen;
    private boolean accountDevicesLoaded;
    private boolean accountSyncing;
    private final Handler peerStatusHandler = new Handler(Looper.getMainLooper());
    private final Runnable peerStatusRefresh = this::checkPeerStatuses;
    private Future<?> pendingPeerCheck;
    private int peerCheckVersion;
    private HomeView home;
    private RemoteView remote;
    private RemoteControls controls;
    private RemoteKeyboard keyboard;
    private RemoteKeyboardPanel keyboardPanel;
    private RemoteGamepad gamepad;
    private KeyMappingOverlay keyMapping;
    private KeyMappingPages keyMappingPages;
    private volatile KeyMappingPlan.Store keyMappingStore;
    private KeyMappingGamepad virtualGamepad;
    private boolean keyMappingEnabled;
    private boolean remoteCursorState;
    private boolean virtualGamepadSupported;
    private RemoteMicrophone microphone;
    private NativeSession microphonePermissionSession;
    private boolean voiceRequested;
    private boolean establishedFrame;
    private boolean reconnectingAfterDisconnect;
    private boolean activityResumed;
    private NativeSession connection;
    private AlertDialog sessionDialog;
    private String peerId;
    private final List<String> recent = new ArrayList<>();
    private final List<Display> displays = new ArrayList<>();
    private final List<Resolution> resolutions = new ArrayList<>();
    private final ExecutorService screenshotWriter = Executors.newSingleThreadExecutor();
    private Bitmap pendingScreenshot;
    private JSONObject sessionSettings = new JSONObject();
    private ClipboardManager clipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener clipboardListener = this::syncLocalClipboard;
    private String lastClipboardText;
    private String connectionType = "";
    private boolean encrypted;
    private boolean privacySupported;
    private boolean privacyAllowed;
    private boolean restartAllowed;
    private boolean audioAllowed;
    private boolean clipboardAllowed;
    private Integer networkDelay;
    private Integer targetBitrate;
    private int renderFps = -1;
    private String decodeFormat = "";
    private String receiveSpeed = "";
    private int remoteWidth;
    private int remoteHeight;
    private final LruCache<String, CursorShape> cursorShapes = new LruCache<>(4 * 1024 * 1024) {
        @Override protected int sizeOf(String id, CursorShape cursor) {
            return cursor.bitmap().getByteCount();
        }
    };
    private String peerPlatform = "";
    private boolean tabletTouchSupported;
    private boolean portraitSession;
    private boolean captureShortcut;
    private boolean keyboardAllowed;
    private boolean authenticated;
    private boolean hasFrame;
    private int displayIndex;
    private int originX;
    private int originY;
    private boolean followControllerResolution;
    private String lastFollowResolutionKey = "";
    private int lastFollowResolutionDisplay = -1;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        lastConfiguration = new Configuration(getResources().getConfiguration());
        preferences = getSharedPreferences("uuRustDesk", MODE_PRIVATE);
        windowsLoginStore = new WindowsLoginStore(this);
        JSONArray saved = array(preferences.getString("recent", "[]"));
        for (int i = 0; i < saved.length(); i++) {
            String id = saved.optString(i);
            if (!id.isEmpty()) recent.add(id);
        }
        accountToken = preferences.getString(ACCOUNT_TOKEN_PREF, "");
        accountUsername = preferences.getString(ACCOUNT_USERNAME_PREF, "");
        home = new HomeView(this, this);
        applyHomeInsets();
        showHome();
        String address = normalizeServerAddress(preferences.getString("id_server", "").trim());
        String key = normalizeServerKey(preferences.getString("server_key", "").trim());
        if (address == null || key == null) {
            showServerSettings();
        } else {
            server = new ServerConfig(address, key);
            checkServer();
            if (isAccountLoggedIn()) {
                refreshAccountDevices(false);
                syncAccountKeymaps(false);
            }
        }
    }

    private void showHome() {
        styleWindow(false);
        refreshHomeDeviceList();
        setContentView(home);
        applySystemBars(false);
        home.requestApplyInsets();
        startPeerChecks();
        if (isAccountLoggedIn() && server != null) {
            refreshAccountDevices(false);
        }
    }

    private void applyHomeInsets() {
        int left = home.getPaddingLeft();
        int top = home.getPaddingTop();
        int right = home.getPaddingRight();
        int bottom = home.getPaddingBottom();
        // 背景延伸到系统栏，只有首页内容避开状态栏和屏幕开孔。
        home.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(left + safe.left, top + safe.top, right + safe.right, bottom + safe.bottom);
            } else {
                int safeLeft = insets.getSystemWindowInsetLeft();
                int safeTop = insets.getSystemWindowInsetTop();
                int safeRight = insets.getSystemWindowInsetRight();
                int safeBottom = insets.getSystemWindowInsetBottom();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    DisplayCutout cutout = insets.getDisplayCutout();
                    if (cutout != null) {
                        safeLeft = Math.max(safeLeft, cutout.getSafeInsetLeft());
                        safeTop = Math.max(safeTop, cutout.getSafeInsetTop());
                        safeRight = Math.max(safeRight, cutout.getSafeInsetRight());
                        safeBottom = Math.max(safeBottom, cutout.getSafeInsetBottom());
                    }
                }
                view.setPadding(left + safeLeft, top + safeTop, right + safeRight, bottom + safeBottom);
            }
            return insets;
        });
    }

    private void styleWindow(boolean inSession) {
        Window window = getWindow();
        window.setBackgroundDrawableResource(inSession ? android.R.color.black : R.color.home_page);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(inSession);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams params = window.getAttributes();
            int cutoutMode = inSession ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            if (params.layoutInDisplayCutoutMode != cutoutMode) {
                params.layoutInDisplayCutoutMode = cutoutMode;
                window.setAttributes(params);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
        }
        window.setStatusBarColor(inSession ? Color.BLACK : Color.TRANSPARENT);
        window.setNavigationBarColor(inSession ? Color.BLACK : Color.TRANSPARENT);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void applySystemBars(boolean inSession) {
        // 冷启动时装饰视图可能尚未创建，窗口获得焦点后会再次应用系统栏样式。
        View decor = getWindow().peekDecorView();
        if (decor == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller == null) return;
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(inSession || HomeTheme.isDark(this) ? 0 : lightBars, lightBars);
            int hiddenBars = WindowInsets.Type.navigationBars();
            if (inSession) hiddenBars |= WindowInsets.Type.statusBars();
            else controller.show(WindowInsets.Type.statusBars());
            controller.hide(hiddenBars);
        } else {
            int flags = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            flags |= inSession ? View.SYSTEM_UI_FLAG_FULLSCREEN : View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!inSession && !HomeTheme.isDark(this)) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    @Override public void connect(String id) {
        if (connection != null || id.trim().isEmpty()) return;
        triedSameAccountTicket = false;
        ticketWaiting = false;
        ticketAttemptGen++;
        if (server == null) {
            showServerSettings();
            return;
        }
        if (id.contains("@")) {
            new AlertDialog.Builder(this).setMessage("请输入当前自建服务上的设备 ID。")
                    .setPositiveButton("确定", null).show();
            return;
        }
        stopPeerChecks();
        home.clearConnectionFailure();
        peerId = id;
        windowsLoginScope = WindowsLoginStore.scope(server.address(), server.key(), id);
        windowsAutoUnlockEnabled = windowsLoginStore.contains(windowsLoginScope);
        windowsLoginAttempted = false;
        lastWindowsLoginAt = 0;
        sessionSettings = new JSONObject();
        resolutions.clear();
        connectionType = "";
        encrypted = false;
        privacySupported = false;
        privacyAllowed = true;
        restartAllowed = true;
        audioAllowed = true;
        clipboardAllowed = true;
        lastClipboardText = null;
        networkDelay = null;
        targetBitrate = null;
        renderFps = -1;
        decodeFormat = "";
        receiveSpeed = "";
        remoteWidth = remoteHeight = 0;
        clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipboardListener);
        keyboardAllowed = true;
        authenticated = false;
        hasFrame = false;
        establishedFrame = false;
        reconnectingAfterDisconnect = false;
        boolean devicePortrait = getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE;
        portraitSession = preferences.getBoolean(SESSION_PORTRAIT_PREFERENCE, devicePortrait);
        followControllerResolution = preferences.getBoolean(followControllerResolutionPrefKey(id), false);
        lastFollowResolutionKey = "";
        lastFollowResolutionDisplay = -1;
        captureShortcut = false;
        peerPlatform = "";
        tabletTouchSupported = false;
        displayIndex = 0;
        originX = 0;
        originY = 0;
        displays.clear();
        remote = new RemoteView(this, this);
        remote.setStatus("正在连接 " + id);
        controls = new RemoteControls(this, this);
        setTouchpadMode(preferences.getBoolean("remote_touchpad", remote.isTouchpadMode()));
        // 旧版将鼠标按键保存为整数，较新的共用开关优先于旧模式。
        Object savedMouseButtons = preferences.getAll().get(MOUSE_BUTTONS_PREFERENCE);
        boolean legacyVisible = !(savedMouseButtons instanceof Integer mode) || mode != 0;
        boolean previousFloatingMouse = preferences.getBoolean("remote_floating_mouse", legacyVisible);
        setVirtualMouseVisible(preferences.getBoolean("remote_virtual_mouse", previousFloatingMouse));
        boolean mouseButtonsVisible = savedMouseButtons instanceof Boolean visible ? visible : previousFloatingMouse;
        setMouseButtonsMode(mouseButtonsVisible ? 2 : 0);
        remote.setMouseSensitivity(preferences.getInt("mouse_sensitivity", 50));
        remote.setMouseWheelReversed(preferences.getBoolean("mouse_wheel_reversed", false));
        controls.setControlEnabled(false);
        controls.setWindowsActionsAvailable(false);
        keyboard = new RemoteKeyboard(this, (name, mode, modifiers) -> {
            NativeSession current = connection;
            boolean allowed = canControl();
            if (keyboard != null && keyboard.inputDiagnostics().isEnabled()) {
                keyboard.inputDiagnostics().record("安卓按键转发", "模式=" + mode
                        + " 有会话=" + (current != null) + " 允许控制=" + allowed);
            }
            if (current != null && allowed) current.key(name, mode, modifiers);
        });
        keyboardPanel = new RemoteKeyboardPanel(this, keyboard);
        keyMappingEnabled = preferences.getBoolean(KEY_MAPPING_PREFERENCE, false);
        remoteCursorState = virtualGamepadSupported = false;
        KeyMappingPlan.Store.setOnSyncChanged(this::uploadAccountKeymaps);
        keyMappingStore = new KeyMappingPlan.Store(this, id);
        keyMapping = new KeyMappingOverlay(this, remote, new KeyMappingOverlay.Actions() {
            @Override public void key(Object owner, int code, boolean down) {
                if (keyboard != null) keyboard.mappingKey(owner, code, down);
            }
            @Override public void button(int button, boolean down) { remote.mappingButton(button, down); }
            @Override public void gamepad(String label, boolean down) {
                if (virtualGamepad != null) virtualGamepad.button(label, down);
            }
            @Override public void stick(boolean right, float x, float y) {
                if (virtualGamepad != null) virtualGamepad.stick(right, x, y);
            }
            @Override public void keyboard() { MainActivity.this.keyboard(); }
            @Override public void wheel(int steps) { MainActivity.this.wheel(0, steps); }
            @Override public void point(float x, float y) { remote.mappingPoint(x, y); }
            @Override public void move(float dx, float dy, boolean relative) { remote.mappingMove(dx, dy, relative); }
            @Override public void rightMouse(boolean down) { setRightMouseMode(down); }
            @Override public void zoom(float scale, boolean down) { remote.mappingQuickZoom(scale, down); }
        });
        keyMappingPages = new KeyMappingPages(this, keyMappingStore, keyMapping, new KeyMappingPages.Host() {
            @Override public void showDialog(AlertDialog dialog) { showSessionDialog(dialog); }
            @Override public void mappingChanged() { updateKeyMappingPage(); }
            @Override public void openPlanFile() {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE);
                try {
                    startActivityForResult(intent, IMPORT_MAPPING_PLAN);
                } catch (android.content.ActivityNotFoundException error) {
                    toast("此设备没有可用的文件选择器");
                }
            }
            @Override public void shareText(String text) {
                if (clipboard == null) return;
                lastClipboardText = text;
                clipboard.setPrimaryClip(ClipData.newPlainText("操控方案", text));
                toast("已复制分享码");
            }
            @Override public boolean hasVirtualGamepad() { return virtualGamepadSupported; }
            @Override public boolean hasRemoteCursorState() { return remoteCursorState; }
        });
        RemoteControls sessionControls = controls;
        RemoteKeyboard sessionInput = keyboard;
        RemoteKeyboardPanel sessionKeyboard = keyboardPanel;
        RemoteView sessionRemote = remote;
        KeyMappingPages sessionPages = keyMappingPages;
        KeyMappingOverlay sessionMapping = keyMapping;
        FrameLayout screen = new FrameLayout(this) {
            private int sideWidth;

            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
                // 横屏打开键盘时保留桌面宽度，避免右侧工具栏隐藏时改变画面比例。
                if (!landscape || !sessionKeyboard.isPanelVisible()) {
                    sideWidth = 0;
                    if (sessionControls.getVisibility() == View.VISIBLE) {
                        measureChildWithMargins(sessionControls, widthSpec, 0, heightSpec, 0);
                        sideWidth = sessionControls.getMeasuredSideControlsWidth();
                    }
                }
                sessionMapping.setSideControlsWidth(sideWidth);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        screen.setMotionEventSplittingEnabled(true);
        // 远程画面由按键映射容器挂载，在同一容器内分发多指触控。
        screen.addView(keyMapping, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        screen.addView(controls, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        screen.addView(keyMappingPages, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        screen.addView(keyboard, new FrameLayout.LayoutParams(1, 1));
        screen.addView(keyboardPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        screen.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            boolean keyboardShowing = sessionKeyboard.isPanelVisible();
            sessionControls.setKeyboardVisible(keyboardShowing);
            boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
            boolean imeVisible = sessionInput.isImeOnScreen();
            int imeOverlap = imeVisible ? sessionInput.getImeOverlap(screen) : 0;
            // 只扣除输入法实际覆盖的部分，窗口已经缩掉的高度不重复计算。
            sessionKeyboard.setTranslationY(-imeOverlap);
            int panelHeight = sessionKeyboard.isShown() ? sessionKeyboard.getHeight() : 0;
            int keyboardHeight = sessionKeyboard.coversDesktop(imeVisible) ? panelHeight + imeOverlap : imeOverlap;
            sessionRemote.setKeyboardViewport(keyboardHeight, landscape && sessionInput.isImeVisible());
            int covered = keyboardShowing ? panelHeight + imeOverlap : sessionControls.getVisibleToolbarHeight();
            sessionRemote.setFloatingMouseBottomInset(covered, keyboardShowing);
            sessionMapping.setBottomInset(sessionPages.isEditing()
                    ? Math.round(getResources().getDisplayMetrics().density * 48) : covered);
            if (sessionMapping == keyMapping) updateMappingInput();
        });
        styleWindow(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(screen);
        applySystemBars(true);
        setRequestedOrientation(portraitSession ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);

        connection = new NativeSession(keyboard.inputDiagnostics(), new NativeSession.Listener() {
            @Override public void onEvent(JSONObject event) {
                handleEvent(event);
            }
            @Override public void onFrame(RemoteFrames.Frame frame) {
                if (remote == null || !authenticated) {
                    frame.release();
                    return;
                }
                boolean formatChanged = remoteWidth != frame.bitmap().getWidth()
                        || remoteHeight != frame.bitmap().getHeight();
                remoteWidth = frame.bitmap().getWidth();
                remoteHeight = frame.bitmap().getHeight();
                remote.showFrame(frame);
                if (formatChanged) updatePictureFormat();
                if (!hasFrame) {
                    hasFrame = true;
                    establishedFrame = true;
                    reconnectingAfterDisconnect = false;
                    remote.setReconnecting(false);
                    remote.setStatus("");
                    updateControlAvailability();
                }
            }
        });
        gamepad = new RemoteGamepad(this, connection::key);
        virtualGamepad = new KeyMappingGamepad(connection);
        updateKeyMappingPage();
        String error = connection.start(this, id, server.address(), server.key());
        if (error != null) fail(error);
    }

    private void handleEvent(JSONObject event) {
        if (connection == null || remote == null) return;
        String name = event.optString("name");
        switch (name) {
            case "connection_ready" -> {
                connectionType = event.optBoolean("direct") ? "直连" : "中继";
                encrypted = event.optBoolean("secure");
                remote.setStatus("已建立" + connectionType + "，等待远端认证");
                updateConnectionStats();
            }
            case "reconnecting_after_restart", "reconnecting_after_abort", "reconnecting_after_resume",
                    "reconnecting_after_disconnect" -> {
                triedSameAccountTicket = false;
                ticketWaiting = false;
                ticketAttemptGen++;
                cancelWindowsLogin();
                windowsLoginAttempted = false;
                lastWindowsLoginAt = 0;
                encrypted = false;
                dismissDialog();
                if (authenticated) {
                    if (keyMapping != null) keyMapping.release();
                    if (virtualGamepad != null) virtualGamepad.setEnabled(false);
                    keyboardPanel.hidePanel();
                    keyboard.releaseKeys();
                    remote.resetInput();
                    stopMicrophone(false);
                    authenticated = false;
                    hasFrame = false;
                    remoteWidth = remoteHeight = 0;
                    remote.showFrame(null);
                    connection.selectFrameDisplay(-1, true);
                    updateControlAvailability();
                }
                boolean restarting = "reconnecting_after_restart".equals(name);
                reconnectingAfterDisconnect = !restarting;
                remote.setReconnecting(!restarting);
                if (restarting) remote.setStatus("等待远端设备重新连接");
            }
            case "peer_info" -> {
                authenticated = true;
                ticketWaiting = false;
                ticketAttemptGen++;
                tabletTouchSupported = event.optBoolean("tablet_touch_supported");
                remoteCursorState = event.optBoolean("cursor_state_supported");
                virtualGamepadSupported = event.optBoolean("virtual_gamepad_supported");
                if (keyMappingEnabled) applyKeyMapping();
                keyMapping.setCursorVisible(null);
                remote.setTabletTouchMode(!keyMappingEnabled && tabletTouchSupported
                        && preferences.getBoolean("remote_tablet_touch", false));
                peerPlatform = event.optString("platform");
                privacySupported = event.optBoolean("privacy_supported");
                setResolutions(event.optJSONArray("resolutions"));
                loadSessionSettings();
                keyboardPanel.setMacLayout(isMacPeer());
                controls.setWindowsActionsAvailable("Windows".equalsIgnoreCase(peerPlatform));
                dismissDialog();
                rememberPeer(peerId);
                setDisplays(array(event.optString("displays")));
                setDisplay(event.optInt("current_display"), false);
                updateControlAvailability();
                lastFollowResolutionKey = "";
                lastFollowResolutionDisplay = -1;
                applyFollowControllerResolution(false);
                if (!hasFrame) remote.setStatus("已连接，等待远程画面");
            }
            case "sync_peer_info", "update_displays" -> {
                if (event.has("displays")) setDisplays(array(event.optString("displays")));
            }
            case "switch_display" -> {
                int index = event.optInt("display", displayIndex);
                boolean changed = index != displayIndex || originX != event.optInt("x")
                        || originY != event.optInt("y");
                setDisplay(index, changed);
                originX = event.optInt("x");
                originY = event.optInt("y");
                remote.setCursorEmbedded(event.optInt("cursor_embedded") == 1);
                if (event.has("resolutions")) setResolutions(event.optJSONArray("resolutions"));
                if (displayIndex != lastFollowResolutionDisplay) {
                    lastFollowResolutionKey = "";
                }
                applyFollowControllerResolution(false);
                controls.refreshSessionActions();
            }
            case "cursor_position" -> remote.setRemoteCursorPosition(event.optInt("x") - originX,
                    event.optInt("y") - originY);
            case "cursor_visibility" -> keyMapping.setCursorVisible(event.optBoolean("visible"));
            case "gamepad_rumble" -> vibrateMappingGamepad(event.optInt("strength"));
            case "cursor_data" -> installCursorShape(event);
            case "cursor_id" -> showCursorShape(cursorShapes.get(event.optString("id")));
            case "permission" -> {
                if (event.has("restart")) restartAllowed = event.optBoolean("restart");
                if (event.has("privacy_mode")) privacyAllowed = event.optBoolean("privacy_mode");
                if (event.has("audio")) {
                    audioAllowed = event.optBoolean("audio");
                    if (!audioAllowed) stopMicrophone(true);
                }
                if (event.has("clipboard")) clipboardAllowed = event.optBoolean("clipboard");
                if (event.has("keyboard")) {
                    boolean previousAllowed = keyboardAllowed;
                    boolean allowed = event.optBoolean("keyboard");
                    if (!allowed) keyboardPanel.hidePanel();
                    keyboardAllowed = allowed;
                    updateControlAvailability();
                    if (!previousAllowed && keyboardAllowed) applyFollowControllerResolution(false);
                }
                controls.refreshSessionActions();
            }
            case "session_settings" -> loadSessionSettings();
            case "quality_status" -> {
                if (!event.isNull("delay")) networkDelay = event.optInt("delay");
                if (!event.isNull("target_bitrate")) targetBitrate = event.optInt("target_bitrate");
                if (!event.isNull("speed")) receiveSpeed = event.optString("speed");
                if (!event.isNull("codec")) {
                    String codec = event.optString("codec");
                    if (!codec.equals(decodeFormat)) {
                        decodeFormat = codec;
                        updatePictureFormat();
                    }
                }
                JSONObject rates = event.optJSONObject("fps");
                if (rates != null && rates.has(Integer.toString(displayIndex))) {
                    renderFps = rates.optInt(Integer.toString(displayIndex));
                }
                updateConnectionStats();
            }
            case "clipboard_text" -> receiveRemoteClipboard(event.optString("text"));
            case "voice_status" -> updateMicrophone(event.optString("status"));
            case "msgbox" -> handleMessage(event);
            case "set_multiple_windows_session" -> chooseWindowsSession(array(event.optString("windows_sessions")));
            case "native_closed" -> {
                String reason = event.optString("reason");
                if ("connection_aborted".equals(reason) || "connection_interrupted".equals(reason)) {
                    fail(CONNECTION_INTERRUPTED_MESSAGE, true);
                } else {
                    fail("远程会话已结束。");
                }
            }
            default -> { }
        }
    }

    private void installCursorShape(JSONObject event) {
        String id = event.optString("id");
        int width = event.optInt("width");
        int height = event.optInt("height");
        int hotX = event.optInt("hot_x");
        int hotY = event.optInt("hot_y");
        if (id.isEmpty() || width < 1 || width > 512 || height < 1 || height > 512
                || hotX < 0 || hotX >= width || hotY < 0 || hotY >= height) return;
        try {
            byte[] rgba = Base64.decode(event.optString("rgba"), Base64.NO_WRAP);
            if (rgba.length != width * height * 4) return;
            int[] pixels = new int[width * height];
            for (int i = 0, offset = 0; i < pixels.length; i++, offset += 4) {
                pixels[i] = ((rgba[offset + 3] & 255) << 24) | ((rgba[offset] & 255) << 16)
                        | ((rgba[offset + 1] & 255) << 8) | (rgba[offset + 2] & 255);
            }
            Bitmap bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
            CursorShape cursor = new CursorShape(bitmap, hotX, hotY);
            cursorShapes.put(id, cursor);
            showCursorShape(cursor);
        } catch (IllegalArgumentException | OutOfMemoryError ignored) {
            showCursorShape(null);
        }
    }

    private void showCursorShape(CursorShape cursor) {
        if (cursor == null) remote.setRemoteCursorShape(null, 0, 0);
        else remote.setRemoteCursorShape(cursor.bitmap(), cursor.hotX(), cursor.hotY());
    }

    private void setDisplays(JSONArray source) {
        displays.clear();
        for (int i = 0; i < source.length(); i++) {
            JSONObject d = source.optJSONObject(i);
            Display display = d != null
                    ? new Display(d.optInt("x"), d.optInt("y"), d.optInt("cursor_embedded") == 1)
                    : new Display(0, 0, false);
            displays.add(display);
        }
        controls.setDisplayAvailable(displays.size() > 1);
    }

    private void setDisplay(int index, boolean resetViewport) {
        connection.selectFrameDisplay(index, resetViewport);
        if (resetViewport) {
            keyMapping.release();
            remote.setControlEnabled(false);
            keyboard.releaseKeys();
            remote.showFrame(null);
            hasFrame = false;
            remoteWidth = remoteHeight = 0;
            updateControlAvailability();
        }
        displayIndex = index;
        if (index >= 0 && index < displays.size()) {
            Display display = displays.get(index);
            originX = display.x();
            originY = display.y();
            remote.setCursorEmbedded(display.cursorEmbedded());
        }
    }

    @Override public void chooseDisplay() {
        if (displays.size() < 2) return;
        String[] names = new String[displays.size()];
        for (int i = 0; i < names.length; i++) names[i] = "显示器 " + (i + 1);
        showSessionDialog(new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK).setTitle("切换显示器")
                .setSingleChoiceItems(names, displayIndex, (dialog, selected) -> {
                    requestDisplay(selected);
                    dialog.dismiss();
                }).setNegativeButton("取消", null).create());
    }

    @Override public void cycleDisplay(int direction) {
        if (displays.size() < 2 || direction == 0) return;
        requestDisplay(Math.floorMod(displayIndex + Integer.signum(direction), displays.size()));
    }

    private void requestDisplay(int index) {
        if (connection != null && index != displayIndex && index >= 0 && index < displays.size()) {
            connection.authenticate(4, Integer.toString(index), "", "");
        }
    }

    private void chooseWindowsSession(JSONArray sessions) {
        List<String> labels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject item = sessions.optJSONObject(i);
            if (item == null || !item.has("sid")) continue;
            String sid = item.optString("sid");
            ids.add(sid);
            labels.add(item.optString("name", "会话 " + sid));
        }
        if (ids.isEmpty()) return;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("选择 Windows 会话")
                .setItems(labels.toArray(new String[0]), (window, index) -> {
                    if (connection != null) connection.authenticate(3, ids.get(index), "", "");
                }).setNegativeButton("断开", (window, which) -> disconnect()).create();
        dialog.setOnCancelListener(window -> disconnect());
        showSessionDialog(dialog);
    }

    private void handleMessage(JSONObject event) {
        String type = event.optString("type");
        switch (type) {
            case "input-password" -> handlePasswordRequired();
            case "re-input-password" -> handlePasswordRequired(true);
            case "input-2fa" -> promptSecret("输入两步验证码", true);
            case "wait-remote-accept", "wait-remote-accept-nook" -> {
                dismissDialog();
                remote.setStatus("等待远端设备确认连接");
            }
            case "insecure-connection-nocancel-hasclose" -> {
                AlertDialog dialog = new AlertDialog.Builder(this).setTitle("连接未加密")
                        .setMessage("此会话无法启用端到端加密。是否继续？")
                        .setPositiveButton("继续", (d, which) -> {
                            if (connection != null) connection.authenticate(2, "yes", "", "");
                        }).setNegativeButton("断开", (d, which) -> disconnect()).create();
                dialog.setOnCancelListener(d -> disconnect());
                showSessionDialog(dialog);
            }
            case "success" -> {
                if (!hasFrame) remote.setStatus("已连接，等待远程画面");
            }
            case "error" -> {
                String text = event.optString("text");
                fail(text.isEmpty() ? event.optString("title", "远程连接失败") : text);
            }
            case "restarting", "restarting-show" -> remote.setStatus("等待远端设备重新连接");
            case "custom-error" -> {
                String detail = event.optString("text");
                toast(detail.isEmpty() ? "远端操作失败" : detail);
            }
            default -> { }
        }
    }

    private void handlePasswordRequired() {
        handlePasswordRequired(false);
    }

    private void handlePasswordRequired(boolean rejected) {
        if (connection == null || remote == null || authenticated) return;
        String targetId = AccountSyncClient.normalizeAccountPeerId(peerId);
        // 已确认目标不在账号设备列表或未开启免密（或不是合法账号设备 ID）时，直接走密码流程，不发取票请求
        if (!AccountSyncClient.isValidAccountPeerId(targetId) || (accountDevicesLoaded
                && (!isSyncedAccountPeer(targetId) || !passwordlessPeerIds.contains(targetId)))) {
            triedSameAccountTicket = true;
            promptSecret(rejected ? "密码错误，请重新输入" : "输入远程设备密码", false);
            return;
        }
        if (ticketWaiting) return;
        if (isAccountLoggedIn() && !triedSameAccountTicket) {
            String baseUrl = resolveApiBaseUrl();
            String token = accountToken;
            if (baseUrl != null && !baseUrl.isEmpty() && !token.isEmpty()) {
                triedSameAccountTicket = true;
                ticketWaiting = true;
                int gen = ++ticketAttemptGen;
                NativeSession owner = connection;
                String requesterId = localPeerId();
                remote.setStatus("正在使用同账号免密认证");
                AlertDialog waitingDialog = new AlertDialog.Builder(this)
                        .setTitle("同账号免密认证")
                        .setMessage("正在使用同账号免密认证，可跳过直接输入设备密码。")
                        .setPositiveButton("输入密码", (d, w) -> skipTicketToPassword(gen, owner))
                        .setNegativeButton("断开", (d, w) -> disconnect())
                        .create();
                waitingDialog.setOnCancelListener(d -> skipTicketToPassword(gen, owner));
                showSessionDialog(waitingDialog);
                ticketTasks.submit(() -> {
                    AccountSyncClient.TicketResult res = AccountSyncClient.requestSameAccountTicket(
                            baseUrl, token, targetId, requesterId, 4_000, 6_000);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed() || connection == null || connection != owner
                                || gen != ticketAttemptGen || authenticated) return;
                        ticketWaiting = false;
                        String currentTarget = AccountSyncClient.normalizeAccountPeerId(peerId);
                        if (!targetId.equals(currentTarget)) return;
                        if (res.unauthorized()) {
                            if (token.equals(accountToken)) {
                                clearLocalAccountState();
                                toast("登录已过期，请重新登录");
                            }
                            promptSecret("输入远程设备密码", false);
                            return;
                        }
                        if (res.ok() && !res.ticket().isEmpty()) {
                            dismissDialog();
                            remote.setStatus("正在认证");
                            owner.authenticate(0, "", "", SAME_ACCOUNT_TICKET_PREFIX + res.ticket());
                        } else {
                            dismissDialog();
                            if (passwordlessPeerIds.contains(targetId)) toast(res.error());
                            promptSecret("输入远程设备密码", false);
                        }
                    });
                });
                return;
            }
        }
        promptSecret(rejected ? "密码错误，请重新输入" : "输入远程设备密码", false);
    }

    private void skipTicketToPassword(int gen, NativeSession owner) {
        if (connection != owner || gen != ticketAttemptGen || authenticated) return;
        ticketWaiting = false;
        triedSameAccountTicket = true;
        ticketAttemptGen++;
        if (remote != null) remote.setStatus("等待输入密码");
        promptSecret("输入远程设备密码", false);
    }

    private String localPeerId() {
        return AccountSyncClient.normalizeAccountPeerId(NativeSession.localId(this));
    }

    private boolean isSyncedAccountPeer(String cleanId) {
        if (cleanId == null || cleanId.isEmpty()) return false;
        for (String id : syncedOrder) {
            if (cleanId.equals(AccountSyncClient.normalizeAccountPeerId(id))) return true;
        }
        return false;
    }

    private void promptSecret(String title, boolean twoFactor) {
        ticketWaiting = false;
        ticketAttemptGen++;
        LinearLayout form = form();
        EditText input = field(form, twoFactor ? "验证码" : "密码", "", twoFactor
                ? InputType.TYPE_CLASS_NUMBER
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(form)
                .setPositiveButton("确认", null).setNegativeButton("断开", (d, which) -> disconnect())
                .create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.setOnCancelListener(d -> disconnect());
        showSessionDialog(dialog);
        Runnable submit = () -> {
            String value = input.getText().toString();
            if (twoFactor) value = value.trim();
            if (value.isEmpty()) {
                input.setError(twoFactor ? "请输入验证码" : "请输入密码");
                return;
            }
            if (connection != null) {
                ticketWaiting = false;
                ticketAttemptGen++;
                if (!twoFactor) triedSameAccountTicket = true;
                remote.setStatus("正在认证");
                if (twoFactor) connection.authenticate(1, value, "", "");
                else connection.authenticate(0, "", "", value);
            }
            input.setText("");
            dialog.dismiss();
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit.run());
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (event == null || event.getAction() == KeyEvent.ACTION_UP) submit.run();
            return true;
        });
        input.requestFocus();
    }

    @Override public void showConnectDialog() {
        if (homeDialog != null || connection != null) return;
        if (server == null) {
            showServerSettings();
            return;
        }
        ConnectionDialog dialog = new ConnectionDialog(this, "连接设备",
                "在要控制的设备上打开 RustDesk，查看它的设备 ID。", "连接");
        EditText input = dialog.addField("设备 ID", "例如 123 456 789", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setTextDirection(View.TEXT_DIRECTION_LTR);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Runnable submit = () -> {
            String id = HomeView.normalizePeerId(input.getText());
            if (id.isEmpty()) {
                dialog.showError(input, "请输入设备 ID");
            } else if (id.contains("@")) {
                dialog.showError(input, "请输入当前自建服务上的设备 ID");
            } else {
                dialog.dismiss();
                connect(id);
            }
        };
        setSubmitAction(input, EditorInfo.IME_ACTION_GO, submit);
        input.requestFocus();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        showHomeDialog(dialog, submit);
    }

    @Override public void showRenameDialog(String id) {
        if (homeDialog != null || connection != null) return;
        String cleanId = AccountSyncClient.normalizeAccountPeerId(id);
        if (isAccountLoggedIn() && !AccountSyncClient.isValidAccountPeerId(cleanId)) {
            toast("该地址不是有效的设备 ID，无法作为账号设备同步备注");
            return;
        }
        ConnectionDialog dialog = new ConnectionDialog(this, "重命名设备",
                "设备 ID " + HomeView.displayPeerId(id), "保存");
        EditText input = dialog.addField("设备名称", "留空则显示设备 ID", readPeerName(id),
                InputType.TYPE_CLASS_TEXT);
        input.setSelectAllOnFocus(true);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Runnable performSubmit = () -> {
            String name = input.getText().toString().trim();
            String baseUrl = resolveApiBaseUrl();
            if (baseUrl == null) {
                dialog.showError(input, "请先配置自建服务地址");
                return;
            }
            String token = accountToken;
            dialog.setActionEnabled(false);
            accountTasks.submit(() -> {
                AccountSyncClient.SimpleResult result =
                        AccountSyncClient.renameDevice(baseUrl, token, cleanId, name);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    dialog.setActionEnabled(true);
                    if (result.unauthorized()) {
                        clearLocalAccountState();
                        dialog.showError(input, "登录已过期，请重新登录");
                        return;
                    }
                    if (!result.ok()) {
                        dialog.showError(input, result.error());
                        return;
                    }
                    if (!token.equals(accountToken)) return;
                    savePeerName(cleanId, name);
                    dialog.dismiss();
                    refreshAccountDevices(false);
                });
            });
        };
        Runnable submit = () -> {
            String name = input.getText().toString().trim();
            if (!isAccountLoggedIn()) {
                savePeerName(id, name);
                dialog.dismiss();
                return;
            }
            if (!AccountSyncClient.isValidAccountPeerId(cleanId)) {
                dialog.showError(input, "该地址不是有效的设备 ID，无法作为账号设备同步备注");
                return;
            }
            if (resolveApiBaseUrl() == null) {
                dialog.showError(input, "请先配置自建服务地址");
                return;
            }
            if (!isSyncedAccountPeer(cleanId)) {
                new AlertDialog.Builder(this)
                        .setTitle("重命名未绑定设备")
                        .setMessage("该设备尚未加入账号设备列表，设置备注会将其加入账号同步列表（不会开启免密连接）。是否继续？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("继续", (d, w) -> performSubmit.run())
                        .show();
                return;
            }
            performSubmit.run();
        };
        setSubmitAction(input, EditorInfo.IME_ACTION_DONE, submit);
        input.requestFocus();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        showHomeDialog(dialog, submit);
    }

    @Override public void showServerSettings() {
        if (homeDialog != null || connection != null) return;
        ConnectionDialog dialog = new ConnectionDialog(this, "连接自建服务",
                "保存后会检查服务器是否可连接，并验证 Key。", "保存");
        int inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        EditText address = dialog.addField("服务器地址", "域名或 IP，可带端口",
                preferences.getString("id_server", ""), inputType);
        EditText key = dialog.addField("服务器 Key", "粘贴服务器公钥",
                preferences.getString("server_key", ""), inputType);
        EditText api = dialog.addField("账号同步 API（可选）", "留空默认使用 21114 端口",
                preferences.getString(API_SERVER_PREF, ""), inputType);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        key.setTextDirection(View.TEXT_DIRECTION_LTR);
        api.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setNextFocusForwardId(key.getId());
        key.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        key.setNextFocusForwardId(api.getId());
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        api.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Runnable submit = () -> {
            String enteredAddress = address.getText().toString().trim();
            String normalizedAddress = normalizeServerAddress(enteredAddress);
            String normalizedKey = normalizeServerKey(key.getText().toString().trim());
            String enteredApi = api.getText().toString().trim();
            if (normalizedAddress == null) {
                dialog.showError(address, "请输入域名或 IP，可附带端口");
            } else if (normalizedKey == null) {
                dialog.showError(key, "请输入有效的服务器公钥");
            } else {
                preferences.edit().putString("id_server", enteredAddress)
                        .putString("server_key", normalizedKey)
                        .putString(API_SERVER_PREF, enteredApi)
                        .remove("relay_server").remove("approval").remove("force_relay").apply();
                server = new ServerConfig(normalizedAddress, normalizedKey);
                accountDevicesLoaded = false;
                dialog.dismiss();
                home.clearConnectionFailure();
                checkServer();
                if (isAccountLoggedIn()) {
                    refreshAccountDevices(false);
                }
            }
        };
        setSubmitAction(api, EditorInfo.IME_ACTION_DONE, submit);
        showHomeDialog(dialog, submit);
    }

    private void showHomeDialog(ConnectionDialog dialog, Runnable submit) {
        homeDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (homeDialog == dialog) homeDialog = null;
        });
        dialog.setOnAction(submit);
        dialog.show();
    }

    private void setSubmitAction(EditText input, int imeAction, Runnable submit) {
        input.setImeOptions(imeAction | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setOnEditorActionListener((view, action, event) -> {
            if (event != null) {
                int key = event.getKeyCode();
                if (key != KeyEvent.KEYCODE_ENTER && key != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) submit.run();
                return true;
            }
            if (action != imeAction && action != EditorInfo.IME_ACTION_DONE) return false;
            submit.run();
            return true;
        });
    }

    private void checkServer() {
        if (pendingServerCheck != null) pendingServerCheck.cancel(true);
        ServerConfig config = server;
        int version = ++serverCheckVersion;
        home.setServerStatus(NativeSession.ServerStatus.CHECKING);
        pendingServerCheck = serverChecks.submit(() -> {
            NativeSession.ServerStatus status = NativeSession.checkServer(this, config.address(), config.key());
            runOnUiThread(() -> {
                if (version == serverCheckVersion && !isFinishing() && !isDestroyed()) {
                    home.setServerStatus(status);
                }
            });
        });
        home.setPeerStatuses(Collections.emptyMap());
        startPeerChecks();
    }

    private void startPeerChecks() {
        stopPeerChecks();
        checkPeerStatuses();
    }

    private void stopPeerChecks() {
        peerStatusHandler.removeCallbacks(peerStatusRefresh);
        ++peerCheckVersion;
        if (pendingPeerCheck != null) {
            pendingPeerCheck.cancel(true);
            pendingPeerCheck = null;
        }
    }

    private void checkPeerStatuses() {
        List<String> allPeers = mergedPeers();
        if (!activityResumed || connection != null || server == null || allPeers.isEmpty()
                || isFinishing() || isDestroyed()) return;
        ServerConfig config = server;
        List<String> peers = new ArrayList<>();
        for (String peer : allPeers) {
            String id = HomeView.normalizePeerId(peer);
            if (!id.isEmpty() && !peers.contains(id)) peers.add(id);
        }
        if (peers.isEmpty()) return;
        int version = ++peerCheckVersion;
        home.markPeerStatusesChecking();
        pendingPeerCheck = peerChecks.submit(() -> {
            Map<String, NativeSession.PeerStatus> statuses =
                    NativeSession.checkPeers(getApplicationContext(), config.address(), peers);
            runOnUiThread(() -> {
                // 离开首页或修改服务器后，丢弃旧查询结果，避免状态串到新配置。
                if (version != peerCheckVersion || !activityResumed || connection != null
                        || isFinishing() || isDestroyed()) return;
                pendingPeerCheck = null;
                home.setPeerStatuses(statuses);
                peerStatusHandler.postDelayed(peerStatusRefresh, PEER_STATUS_REFRESH_INTERVAL_MS);
            });
        });
    }

    private static String normalizeServerAddress(String address) {
        if (!address.startsWith("[") && address.indexOf(':') != address.lastIndexOf(':')) {
            address = "[" + address + "]";
        }
        try {
            URI uri = new URI("tcp://" + address);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || address.endsWith(":") || port == 0 || port > 65535) return null;
            return host + ":" + (port < 0 ? 21116 : port);
        } catch (URISyntaxException ignored) {
            return null;
        }
    }

    private static String normalizeServerKey(String key) {
        if (!key.matches("[A-Za-z0-9+/]{43}=?")) return null;
        try {
            byte[] publicKey = Base64.decode(key, Base64.DEFAULT);
            return publicKey.length == 32 ? Base64.encodeToString(publicKey, Base64.NO_WRAP) : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private LinearLayout form() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int side = Math.round(24 * getResources().getDisplayMetrics().density);
        form.setPadding(side, 0, side, 0);
        return form;
    }

    private EditText field(LinearLayout form, String hint, String value, int inputType) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setHint(hint);
        input.setText(value);
        form.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private void rememberPeer(String id) {
        recent.remove(id);
        recent.add(0, id);
        if (recent.size() > 20) recent.remove(recent.size() - 1);
        preferences.edit().putString("recent", new JSONArray(recent).toString()).apply();
        syncConnectedDeviceToAccount(id, readPeerName(id), peerPlatform);
    }

    private void savePeerName(String id, String name) {
        preferences.edit().putString(PEER_NAME_PREFERENCE_PREFIX + id, name).apply();
        if (syncedOrder.contains(id)) syncedNames.put(id, name);
        refreshHomeDeviceList();
    }

    private String readPeerName(String id) {
        if (isAccountLoggedIn() && syncedOrder.contains(id)) {
            String remote = syncedNames.get(id);
            return remote == null ? "" : remote;
        }
        String local = preferences.getString(PEER_NAME_PREFERENCE_PREFIX + id, "");
        if (!local.isEmpty()) return local;
        String remote = syncedNames.get(id);
        return remote == null ? "" : remote;
    }

    private boolean isAccountLoggedIn() {
        return accountToken != null && !accountToken.isEmpty()
                && accountUsername != null && !accountUsername.isEmpty();
    }

    private String resolveApiBaseUrl() {
        String idAddr = server != null ? server.address() : preferences.getString("id_server", "");
        String base = AccountSyncClient.resolveApiBase(preferences.getString(API_SERVER_PREF, ""), idAddr);
        return base.isEmpty() ? null : base;
    }

    private List<String> mergedPeers() {
        Set<String> merged = new LinkedHashSet<>();
        for (String id : syncedOrder) {
            if (id != null && !id.isEmpty()) merged.add(id);
        }
        for (String id : recent) {
            if (id != null && !id.isEmpty()) merged.add(id);
        }
        return new ArrayList<>(merged);
    }

    private void refreshHomeAccountState() {
        if (home != null) {
            home.setAccountState(isAccountLoggedIn() ? accountUsername : "", syncedOrder.size(), accountSyncing);
        }
    }

    private void refreshHomeDeviceList() {
        if (home == null) return;
        refreshHomeAccountState();
        home.setSyncedPeerIds(new LinkedHashSet<>(syncedOrder));
        home.setPasswordlessPeerIds(new LinkedHashSet<>(passwordlessPeerIds));
        home.setRecentPeers(mergedPeers(), this::readPeerName);
    }

    @Override public void showAccountDialog() {
        if (homeDialog != null || connection != null) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) {
            toast("请先配置自建服务地址");
            showServerSettings();
            return;
        }
        if (isAccountLoggedIn()) {
            new AlertDialog.Builder(this)
                    .setTitle("账号同步")
                    .setMessage("当前账号：" + accountUsername
                            + "\n已同步设备：" + syncedOrder.size() + " 台"
                            + "\n\n说明：服务端同步设备列表与移动端按键映射，不保存设备验证密码；退出登录仍可使用中转服务。")
                    .setPositiveButton("立即同步", (d, w) -> {
                        refreshAccountDevices(true);
                        syncAccountKeymaps(false);
                    })
                    .setNeutralButton("退出登录", (d, w) -> confirmLogoutAccount())
                    .setNegativeButton("修改登录密码", (d, w) -> showChangePasswordDialog())
                    .show();
            return;
        }
        showAuthDialog();
    }

    private void showChangePasswordDialog() {
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null || !isAccountLoggedIn()) return;
        String token = accountToken;
        ConnectionDialog dialog = new ConnectionDialog(this, "修改登录密码",
                "修改账号登录密码后，所有客户端均需重新登录。新密码至少 6 个字符，最多 72 字节。", "修改密码");
        int passwordType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        EditText oldField = dialog.addField("原密码", "输入原密码", "", passwordType);
        EditText newField = dialog.addField("新密码", "输入新密码", "", passwordType);
        EditText confirmField = dialog.addField("确认新密码", "再次输入新密码", "", passwordType);
        boolean[] busy = {false};
        Runnable submit = () -> {
            if (busy[0]) return;
            String oldPassword = oldField.getText().toString();
            String newPassword = newField.getText().toString();
            if (oldPassword.isEmpty()) {
                dialog.showError(oldField, "请输入原密码");
                return;
            }
            int length = newPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (newPassword.codePointCount(0, newPassword.length()) < 6 || length > 72) {
                dialog.showError(newField, "新密码至少 6 个字符，最多 72 字节");
                return;
            }
            if (newPassword.equals(oldPassword)) {
                dialog.showError(newField, "新密码不能与原密码相同");
                return;
            }
            if (!newPassword.equals(confirmField.getText().toString())) {
                dialog.showError(confirmField, "两次输入的新密码不一致");
                return;
            }
            busy[0] = true;
            dialog.setActionEnabled(false);
            accountTasks.submit(() -> {
                AccountSyncClient.SimpleResult result = AccountSyncClient.changePassword(
                        baseUrl, token, oldPassword, newPassword);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!token.equals(accountToken)) { dialog.dismiss(); return; }
                    if (result.ok() || result.unauthorized()) {
                        clearLocalAccountState();
                        dialog.dismiss();
                        toast(result.ok() ? "密码已修改，请使用新密码重新登录" : "登录已过期，请重新登录");
                    } else {
                        busy[0] = false;
                        dialog.setActionEnabled(true);
                        dialog.showError(oldField, result.error());
                    }
                });
            });
        };
        setSubmitAction(confirmField, EditorInfo.IME_ACTION_DONE, submit);
        showHomeDialog(dialog, submit);
    }

    private void showAuthDialog() {
        if (homeDialog != null || connection != null) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) {
            toast("请先配置自建服务地址");
            showServerSettings();
            return;
        }
        String title = "登录同步账号";
        String desc = "账号由服务端管理员统一创建；登录后自动同步设备列表与按键映射，不保存设备验证密码。";
        ConnectionDialog dialog = new ConnectionDialog(this, title, desc, "登录");
        EditText userField = dialog.addField("账号", "输入服务端分配的用户名", accountUsername,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        EditText passField = dialog.addField("账号密码", "输入账号密码", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Runnable submit = () -> {
            String username = userField.getText().toString().trim();
            String password = passField.getText().toString();
            if (username.length() < 3) {
                dialog.showError(userField, "用户名至少 3 个字符");
                return;
            }
            if (password.length() < 6) {
                dialog.showError(passField, "账号密码至少 6 位");
                return;
            }
            dialog.setActionEnabled(false);
            accountTasks.submit(() -> {
                AccountSyncClient.AuthResult result = AccountSyncClient.login(baseUrl, username, password);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!result.ok()) {
                        dialog.setActionEnabled(true);
                        dialog.showError(passField, result.error());
                        return;
                    }
                    accountToken = result.token();
                    accountUsername = result.username();
                    preferences.edit()
                            .putString(ACCOUNT_TOKEN_PREF, accountToken)
                            .putString(ACCOUNT_USERNAME_PREF, accountUsername)
                            .apply();
                    dialog.dismiss();
                    toast("登录成功，正在同步设备与按键映射");
                    refreshAccountDevices(false);
                    syncAccountKeymaps(true);
                });
            });
        };
        setSubmitAction(passField, EditorInfo.IME_ACTION_DONE, submit);
        showHomeDialog(dialog, submit);
    }

    @Override public void refreshDevices() {
        if (connection != null || accountSyncing) return;
        if (server == null) {
            refreshHomeDeviceList();
            showServerSettings();
            return;
        }
        checkServer();
        if (isAccountLoggedIn()) {
            refreshAccountDevices(true);
            syncAccountKeymaps(false);
        } else {
            refreshHomeDeviceList();
        }
    }

    private void refreshAccountDevices(boolean showToastOnResult) {
        if (!isAccountLoggedIn()) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) return;
        String token = accountToken;
        accountSyncing = true;
        refreshHomeAccountState();
        accountTasks.submit(() -> {
            AccountSyncClient.DeviceListResult result = AccountSyncClient.fetchDevices(baseUrl, token);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                accountSyncing = false;
                if (result.unauthorized()) {
                    clearLocalAccountState();
                    toast("登录已过期，请重新登录");
                    return;
                }
                if (!result.ok()) {
                    refreshHomeAccountState();
                    if (showToastOnResult) toast(result.error());
                    return;
                }
                applySyncedDevices(result.devices());
                if (showToastOnResult) {
                    toast("已同步 " + result.devices().size() + " 台设备");
                }
            });
        });
    }

    private void applySyncedDevices(List<AccountSyncClient.SyncedDevice> devices) {
        accountDevicesLoaded = true;
        syncedOrder.clear();
        syncedNames.clear();
        passwordlessPeerIds.clear();
        Map<String, NativeSession.PeerStatus> serverStatuses = new HashMap<>();
        for (AccountSyncClient.SyncedDevice dev : devices) {
            syncedOrder.add(dev.id());
            if (!dev.deviceName().isEmpty()) {
                syncedNames.put(dev.id(), dev.deviceName());
            } else if (!dev.hostname().isEmpty()) {
                syncedNames.put(dev.id(), dev.hostname());
            }
            if (dev.allowSameAccountPasswordless()) {
                passwordlessPeerIds.add(dev.id());
            }
            serverStatuses.put(dev.id(),
                    dev.online() ? NativeSession.PeerStatus.ONLINE : NativeSession.PeerStatus.OFFLINE);
        }
        refreshHomeDeviceList();
        if (home != null) {
            home.mergePeerStatuses(serverStatuses);
        }
        startPeerChecks();
    }

    private void syncConnectedDeviceToAccount(String id, String deviceName, String platform) {
        if (!isAccountLoggedIn()) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) return;
        String cleanId = AccountSyncClient.normalizeAccountPeerId(id);
        if (!AccountSyncClient.isValidAccountPeerId(cleanId)) return;
        String token = accountToken;
        accountTasks.submit(() -> {
            AccountSyncClient.DeviceListResult result =
                    AccountSyncClient.syncDevice(baseUrl, token, cleanId, deviceName, platform);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result.unauthorized()) {
                    if (token.equals(accountToken)) {
                        clearLocalAccountState();
                        toast("登录已过期，请重新登录");
                    }
                    return;
                }
                if (result.ok()) {
                    applySyncedDevices(result.devices());
                }
            });
        });
    }

    private void syncAccountKeymaps(boolean pushMergedBack) {
        if (!isAccountLoggedIn()) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) return;
        String token = accountToken;
        accountTasks.submit(() -> {
            AccountSyncClient.KeymapSyncResult res = AccountSyncClient.fetchKeymaps(baseUrl, token);
            if (res.unauthorized()) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (token.equals(accountToken)) {
                        clearLocalAccountState();
                        toast("登录已过期，请重新登录");
                    }
                });
                return;
            }
            if (!res.ok()) {
                runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) toast(res.error()); });
                return;
            }
            if (!token.equals(accountToken)) return;
            KeyMappingPlan.Store.mergeRemoteKeymaps(MainActivity.this, res.plans(), res.selections(), keyMappingStore);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && connection != null) updateKeyMappingPage();
            });
            // 合并后将包含墓碑与本地较新修改的结果回传服务端，使云端与本地收敛一致（pushMergedBack 仅控制是否提示非 401 错误）
            String plansJson = KeyMappingPlan.Store.exportLocalPlansJson(MainActivity.this);
            String selectionsJson = KeyMappingPlan.Store.exportLocalSelectionsJson(MainActivity.this);
            AccountSyncClient.KeymapSyncResult uploaded =
                    AccountSyncClient.uploadKeymaps(baseUrl, token, plansJson, selectionsJson);
            if (!uploaded.ok()) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (uploaded.unauthorized()) {
                        if (token.equals(accountToken)) {
                            clearLocalAccountState();
                            toast("登录已过期，请重新登录");
                        }
                    } else if (pushMergedBack) {
                        toast(uploaded.error());
                    }
                });
            }
        });
    }

    private void uploadAccountKeymaps() {
        if (!isAccountLoggedIn()) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) return;
        String token = accountToken;
        String plansJson = KeyMappingPlan.Store.exportLocalPlansJson(this);
        String selectionsJson = KeyMappingPlan.Store.exportLocalSelectionsJson(this);
        accountTasks.submit(() -> {
            AccountSyncClient.KeymapSyncResult result =
                    AccountSyncClient.uploadKeymaps(baseUrl, token, plansJson, selectionsJson);
            if (!result.ok()) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (result.unauthorized()) {
                        if (token.equals(accountToken)) {
                            clearLocalAccountState();
                            toast("登录已过期，请重新登录");
                        }
                    } else {
                        toast(result.error());
                    }
                });
            }
        });
    }

    @Override public void removeSyncedDevice(String peerId) {
        if (!isAccountLoggedIn()) return;
        String displayName = syncedNames.get(peerId);
        String label = (displayName != null && !displayName.trim().isEmpty())
                ? "「" + displayName.trim() + "」（ID " + peerId + "）"
                : "设备 ID " + peerId;
        new AlertDialog.Builder(this)
                .setTitle("确认移除设备")
                .setMessage("确定要将" + label + "从账号同步列表中移除吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认移除", (d, w) -> performRemoveSyncedDevice(peerId))
                .show();
    }

    private void performRemoveSyncedDevice(String peerId) {
        if (!isAccountLoggedIn()) return;
        String baseUrl = resolveApiBaseUrl();
        if (baseUrl == null) return;
        String token = accountToken;
        accountTasks.submit(() -> {
            AccountSyncClient.SimpleResult result = AccountSyncClient.deleteDevice(baseUrl, token, peerId);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result.unauthorized()) {
                    clearLocalAccountState();
                    toast("登录已过期，请重新登录");
                } else if (result.ok()) {
                    syncedOrder.remove(peerId);
                    syncedNames.remove(peerId);
                    refreshHomeDeviceList();
                    toast("已从账号中移除设备");
                } else {
                    toast(result.error());
                }
            });
        });
    }

    private void confirmLogoutAccount() {
        new AlertDialog.Builder(this)
                .setTitle("确认退出账号")
                .setMessage("退出后将停止多端设备列表同步，仍可免登录使用自建中转服务。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认退出", (d, w) -> logoutAccount())
                .show();
    }

    private void logoutAccount() {
        String baseUrl = resolveApiBaseUrl();
        String token = accountToken;
        String myId = localPeerId();
        clearLocalAccountState();
        toast("已退出账号，仍可免登录使用中转服务");
        accountTasks.submit(() -> AccountSyncClient.logout(baseUrl, token, myId));
    }

    private void clearLocalAccountState() {
        accountToken = "";
        accountUsername = "";
        accountSyncing = false;
        accountDevicesLoaded = false;
        syncedOrder.clear();
        syncedNames.clear();
        passwordlessPeerIds.clear();
        preferences.edit().remove(ACCOUNT_TOKEN_PREF).remove(ACCOUNT_USERNAME_PREF).apply();
        refreshHomeDeviceList();
    }

    private static JSONArray array(String json) {
        try {
            return new JSONArray(json);
        } catch (org.json.JSONException ignored) {
            return new JSONArray();
        }
    }

    private void showSessionDialog(AlertDialog dialog) {
        showSessionDialog(dialog, null);
    }

    private void showSessionDialog(AlertDialog dialog, Runnable onDismiss) {
        cancelWindowsLogin();
        dismissDialog();
        sessionDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (sessionDialog == dialog) sessionDialog = null;
            if (onDismiss != null) onDismiss.run();
            updateGamepadAvailability();
        });
        dialog.show();
        updateGamepadAvailability();
    }

    private void dismissDialog() {
        if (sessionDialog != null) {
            sessionDialog.dismiss();
            sessionDialog = null;
        }
    }

    private boolean canUnlockWindows() {
        return connection != null && authenticated && hasFrame && keyboardAllowed && encrypted
                && "Windows".equalsIgnoreCase(peerPlatform) && sessionSettings.optBoolean("windows_login")
                && !sessionSettings.optBoolean("view_only");
    }

    private void maybeAutoUnlockWindows() {
        if (!windowsLoginAttempted) unlockWindows(true);
    }

    private void cancelWindowsLogin() {
        if (pendingWindowsLogin != null) {
            windowsLoginHandler.removeCallbacks(pendingWindowsLogin);
            pendingWindowsLogin = null;
        }
    }

    private void unlockWindows(boolean automatic) {
        if (!canUnlockWindows() || !windowsAutoUnlockEnabled || !activityResumed
                || isInPictureInPictureMode() || hasSessionDialog() || pendingWindowsLogin != null) return;
        long delay = 1200;
        if (lastWindowsLoginAt != 0) {
            long remaining = 5000 - (SystemClock.elapsedRealtime() - lastWindowsLoginAt);
            if (remaining > 0 && !automatic) {
                toast("密码刚刚提交，请稍后再试");
                return;
            }
            delay = Math.max(delay, remaining);
        }
        NativeSession owner = connection;
        String scope = windowsLoginScope;
        keyboard.releaseKeys();
        remote.resetInput();
        if (!owner.windowsLogin("", true)) {
            windowsLoginAttempted = true;
            toast("当前会话无法自动解锁 Windows");
            return;
        }
        // 只延后提交动作，密码到发送前才解密；断线、切换设备或后台停留均可取消。
        pendingWindowsLogin = () -> {
            pendingWindowsLogin = null;
            if (connection != owner || !scope.equals(windowsLoginScope) || !canUnlockWindows()
                    || !windowsAutoUnlockEnabled || !activityResumed || isInPictureInPictureMode()
                    || hasSessionDialog()) return;
            windowsLoginAttempted = true;
            try {
                String password = windowsLoginStore.read(scope);
                if (owner.windowsLogin(password, false)) {
                    lastWindowsLoginAt = SystemClock.elapsedRealtime();
                    toast("已提交 Windows 登录密码");
                } else {
                    toast("当前会话无法自动解锁 Windows");
                }
            } catch (GeneralSecurityException | ProviderException | IOException error) {
                toast("无法读取已保存的 Windows 登录密码，请在“操作 → 安全”中重新录入");
            }
        };
        windowsLoginHandler.postDelayed(pendingWindowsLogin, delay);
    }

    private void toggleWindowsAutoUnlock() {
        if (!windowsAutoUnlockEnabled) {
            editWindowsPassword();
            return;
        }
        cancelWindowsLogin();
        try {
            windowsLoginStore.remove(windowsLoginScope);
            windowsAutoUnlockEnabled = false;
            controls.refreshSessionActions();
            toast("已关闭自动解锁，并删除本机保存的 Windows 登录密码");
        } catch (IOException error) {
            toast("无法删除已保存的密码，请重试");
        }
    }

    private void editWindowsPassword() {
        if (!canUnlockWindows()) return;
        NativeSession owner = connection;
        String scope = windowsLoginScope;
        LinearLayout form = form();
        EditText input = field(form, "Windows 登录密码", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        CheckBox visible = new CheckBox(this);
        visible.setText("显示密码");
        visible.setOnCheckedChangeListener((button, checked) -> {
            input.setTransformationMethod(checked ? null : PasswordTransformationMethod.getInstance());
            input.setSelection(input.length());
        });
        form.addView(visible);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(windowsAutoUnlockEnabled ? "修改 Windows 登录密码" : "录入 Windows 登录密码")
                .setMessage("请输入当前 Windows 账户的登录密码，不是 PIN。未设置密码可留空。"
                        + "密码仅在本机加密保存，开启后连接此设备时自动登录系统。")
                .setView(form).setPositiveButton("保存并登录", null).setNegativeButton("取消", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        showSessionDialog(dialog, () -> input.setText(""));
        Runnable submit = () -> {
            if (connection != owner || !scope.equals(windowsLoginScope) || !canUnlockWindows()) {
                dialog.dismiss();
                return;
            }
            try {
                windowsLoginStore.save(scope, input.getText().toString());
                cancelWindowsLogin();
                windowsAutoUnlockEnabled = true;
                windowsLoginAttempted = false;
                dialog.dismiss();
                controls.refreshSessionActions();
                maybeAutoUnlockWindows();
            } catch (GeneralSecurityException | ProviderException | IOException error) {
                input.setError("无法加密保存密码，请重试");
            }
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit.run());
        input.setOnEditorActionListener((view, action, event) -> {
            if (event == null || event.getAction() == KeyEvent.ACTION_UP) submit.run();
            return true;
        });
        input.requestFocus();
    }

    private void updatePictureFormat() {
        if (connection == null || !authenticated || remoteWidth <= 0 || remoteHeight <= 0) return;
        connection.command("picture_format", decodeFormat, remoteWidth, remoteHeight, 0);
        loadSessionSettings();
    }

    @Override public JSONObject displaySettings() {
        if (connection == null || !authenticated || !hasFrame) return null;
        return sessionSettings.optJSONObject("picture");
    }

    @Override public void setDisplaySetting(String action, String value, int number) {
        JSONObject settings = displaySettings();
        if (settings == null || !settings.optBoolean("supported")) return;
        boolean allowed = switch (action) {
            case "picture_fps" -> number > 0 && number <= settings.optInt("max_fps", 120);
            case "picture_preset" -> java.util.Arrays.asList("auto", "hd", "ultra", "original").contains(value);
            case "picture_mode" -> "preset".equals(value)
                    || ("custom".equals(value) && settings.optBoolean("bitrate_supported"));
            case "picture_bitrate" -> settings.optBoolean("bitrate_supported")
                    && number >= settings.optInt("min_bitrate_kbps")
                    && number <= settings.optInt("max_bitrate_kbps");
            default -> false;
        };
        if (allowed && command(action, value, number, 0, 0)) loadSessionSettings();
    }

    private void loadSessionSettings() {
        if (connection != null) sessionSettings = connection.settings();
        if (controls != null) controls.refreshSessionActions();
    }

    private void setResolutions(JSONArray list) {
        resolutions.clear();
        if (list == null) return;
        for (int i = 0; i < list.length(); i++) {
            JSONArray size = list.optJSONArray(i);
            if (size == null) continue;
            Resolution candidate = new Resolution(size.optInt(0), size.optInt(1));
            if (candidate.width() > 0 && candidate.height() > 0 && !resolutions.contains(candidate)) {
                resolutions.add(candidate);
            }
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private boolean command(String name, String value, int first, int second, int third) {
        if (connection == null || !authenticated) return false;
        if (connection.command(name, value, first, second, third)) return true;
        toast("当前安装包的 RustDesk 核心需要更新");
        return false;
    }

    private void command(String name) {
        if (command(name, "", 0, 0, 0)) loadSessionSettings();
    }

    private NumberPicker picker(LinearLayout layout, String label, int min, int max, int value) {
        TextView title = new TextView(this);
        title.setText(label);
        layout.addView(title);
        NumberPicker picker = new NumberPicker(this);
        picker.setMinValue(min);
        picker.setMaxValue(max);
        picker.setValue(Math.max(min, Math.min(max, value)));
        picker.setWrapSelectorWheel(false);
        layout.addView(picker);
        return picker;
    }

    private String followControllerResolutionPrefKey(String id) {
        return FOLLOW_CONTROLLER_RESOLUTION_PREF_PREFIX + (id == null ? "" : id);
    }

    private void setFollowControllerResolutionEnabled(boolean enabled) {
        followControllerResolution = enabled;
        if (peerId != null && !peerId.isEmpty()) {
            preferences.edit().putBoolean(followControllerResolutionPrefKey(peerId), enabled).apply();
        }
        if (!enabled) {
            lastFollowResolutionKey = "";
            lastFollowResolutionDisplay = -1;
        }
    }

    @SuppressWarnings("deprecation")
    private int[] currentControllerResolution() {
        int w = 0;
        int h = 0;
        WindowManager wm = getWindowManager();
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect bounds = wm.getCurrentWindowMetrics().getBounds();
                w = bounds.width();
                h = bounds.height();
            } else {
                DisplayMetrics metrics = new DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(metrics);
                w = metrics.widthPixels;
                h = metrics.heightPixels;
            }
        }
        if ((w <= 0 || h <= 0) && remote != null) {
            w = remote.getWidth();
            h = remote.getHeight();
        }
        return RemoteResolutionMatcher.targetControllerSize(w, h, portraitSession, isInMultiWindowMode());
    }

    private Resolution matchFollowControllerResolution(List<Resolution> candidates, int[] controller) {
        if (controller == null || controller.length < 2 || candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<int[]> raw = new ArrayList<>(candidates.size());
        for (Resolution r : candidates) {
            raw.add(new int[]{r.width(), r.height()});
        }
        int matched = RemoteResolutionMatcher.matchBestIndex(controller[0], controller[1], raw);
        return matched >= 0 ? candidates.get(matched) : null;
    }

    private void applyFollowControllerResolution(boolean force) {
        if (connection == null || !authenticated || !canControl() || resolutions.isEmpty()) return;
        if (!force && !followControllerResolution) return;
        int[] controller = currentControllerResolution();
        Resolution target = matchFollowControllerResolution(resolutions, controller);
        if (target == null) return;
        String key = displayIndex + ":" + controller[0] + "x" + controller[1]
                + "->" + target.width() + "x" + target.height();
        if (remoteWidth == target.width() && remoteHeight == target.height()) {
            lastFollowResolutionKey = key;
            lastFollowResolutionDisplay = displayIndex;
            return;
        }
        if (!force && displayIndex == lastFollowResolutionDisplay && key.equals(lastFollowResolutionKey)) {
            return;
        }
        lastFollowResolutionKey = key;
        lastFollowResolutionDisplay = displayIndex;
        command("resolution", "", displayIndex, target.width(), target.height());
    }

    private void chooseResolution() {
        List<Resolution> choices = new ArrayList<>(resolutions);
        if (choices.isEmpty()) {
            toast("当前显示器未提供可切换的分辨率");
            return;
        }
        int display = displayIndex;
        Resolution matched = matchFollowControllerResolution(choices, currentControllerResolution());
        String[] labels = new String[choices.size() + 1];
        labels[0] = matched != null ? "跟随控制端（" + matched.label() + "）" : "跟随控制端";
        for (int i = 0; i < choices.size(); i++) labels[i + 1] = choices.get(i).label();
        int currentIdx = choices.indexOf(new Resolution(remoteWidth, remoteHeight));
        int selected = followControllerResolution ? 0 : (currentIdx >= 0 ? currentIdx + 1 : -1);
        showSessionDialog(new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK).setTitle("分辨率")
                .setSingleChoiceItems(labels, selected, (dialog, row) -> {
                    dialog.dismiss();
                    if (display != displayIndex) return;
                    if (row == 0) {
                        setFollowControllerResolutionEnabled(true);
                        applyFollowControllerResolution(true);
                        return;
                    }
                    setFollowControllerResolutionEnabled(false);
                    Resolution resolution = choices.get(row - 1);
                    command("resolution", "", display, resolution.width(), resolution.height());
                }).setNegativeButton("关闭", null).create());
    }

    private void updateConnectionStats() {
        if (controls == null) return;
        String transport = connectionType.isEmpty() ? "" : connectionType + (encrypted ? " · 已加密" : " · 未加密");
        String bandwidth = receiveSpeed;
        if (targetBitrate != null) bandwidth += "（目标 " + targetBitrate + " kb/s）";
        controls.setConnectionStats(transport, bandwidth, renderFps < 0 ? "" : renderFps + " FPS",
                networkDelay == null ? "" : networkDelay + " ms", decodeFormat);
    }

    private void syncLocalClipboard() {
        if (clipboard == null || !hasWindowFocus() || !clipboardAllowed || !canControl()
                || !sessionSettings.optBoolean("clipboard", false)) return;
        ClipData data = clipboard.getPrimaryClip();
        if (data == null || data.getItemCount() == 0) return;
        CharSequence text = data.getItemAt(0).getText();
        if (text == null || text.length() > 64 * 1024 || text.toString().equals(lastClipboardText)) return;
        lastClipboardText = text.toString();
        connection.command("clipboard_text", lastClipboardText, 0, 0, 0);
    }

    private void receiveRemoteClipboard(String text) {
        if (clipboard == null || !clipboardAllowed || !canControl()
                || !sessionSettings.optBoolean("clipboard", false)) return;
        lastClipboardText = text;
        clipboard.setPrimaryClip(ClipData.newPlainText("远程剪贴板", text));
    }

    private void enterSmallWindow() {
        if (remote == null || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            toast("此设备不支持小窗模式");
            return;
        }
        if (keyboardPanel.isPanelVisible()) keyboardPanel.hidePanel();
        int width = Math.max(remoteWidth, 1);
        int height = Math.max(remoteHeight, 1);
        Rational ratio = (width / (float) height > 2.35f || height / (float) width > 2.35f)
                ? new Rational(16, 9) : new Rational(width, height);
        try {
            if (!enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(ratio).build())) {
                toast("系统未允许进入小窗模式");
            }
        } catch (IllegalStateException | IllegalArgumentException denied) {
            toast("系统未允许进入小窗模式");
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean small, Configuration configuration) {
        super.onPictureInPictureModeChanged(small, configuration);
        if (controls == null || remote == null) return;
        if (small) {
            cancelWindowsLogin();
            stopMicrophone(true);
            controls.dismissOperations();
        }
        controls.setVisibility(small ? View.GONE : View.VISIBLE);
        if (small) {
            keyMapping.release();
            if (keyMappingPages.isOpen()) keyMappingPages.close();
            remote.resetViewport();
        }
        else {
            styleWindow(true);
            applySystemBars(true);
        }
        updateControlAvailability();
    }

    private void saveScreenshot() {
        if (remote == null || pendingScreenshot != null) return;
        try {
            pendingScreenshot = remote.copyDesktopFrame();
            if (pendingScreenshot == null) return;
            Intent document = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .setType("image/png").addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_TITLE, "远程截图-" + System.currentTimeMillis() + ".png");
            startActivityForResult(document, SAVE_SCREENSHOT);
        } catch (RuntimeException | OutOfMemoryError error) {
            if (pendingScreenshot != null) pendingScreenshot.recycle();
            pendingScreenshot = null;
            toast("无法保存截图");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == IMPORT_MAPPING_PLAN) {
            if (result == RESULT_OK && data != null && data.getData() != null && keyMappingPages != null) {
                try {
                    keyMappingPages.importFile(getContentResolver().openInputStream(data.getData()));
                } catch (IOException | SecurityException error) {
                    toast("无法读取方案文件");
                }
            }
            return;
        }
        if (request != SAVE_SCREENSHOT) return;
        Bitmap screenshot = pendingScreenshot;
        pendingScreenshot = null;
        if (screenshot == null) return;
        if (result != RESULT_OK || data == null || data.getData() == null) {
            screenshot.recycle();
            return;
        }
        android.net.Uri destination = data.getData();
        screenshotWriter.execute(() -> {
            boolean written = false;
            try (OutputStream output = getContentResolver().openOutputStream(destination)) {
                written = output != null && screenshot.compress(Bitmap.CompressFormat.PNG, 100, output);
            } catch (IOException | RuntimeException ignored) {
                written = false;
            } finally {
                screenshot.recycle();
            }
            String message = written ? "截图已保存" : "截图保存失败";
            runOnUiThread(() -> { if (!isDestroyed()) toast(message); });
        });
    }

    private void chooseCodec() {
        List<String> values = new ArrayList<>(java.util.Arrays.asList("auto", "vp9"));
        List<String> labels = new ArrayList<>(java.util.Arrays.asList("自动", "VP9"));
        for (String codec : java.util.Arrays.asList("vp8", "av1", "h264", "h265")) {
            if (!sessionSettings.optBoolean(codec)) continue;
            values.add(codec);
            labels.add(codec.toUpperCase(java.util.Locale.ROOT));
        }
        String current = sessionSettings.optString("codec");
        if (current.isEmpty()) current = "auto";
        showSessionDialog(new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK).setTitle("编解码器")
                .setSingleChoiceItems(labels.toArray(new String[0]), values.indexOf(current), (dialog, row) -> {
                    dialog.dismiss();
                    if (command("codec", values.get(row), 0, 0, 0)) loadSessionSettings();
                }).setNegativeButton("关闭", null).create());
    }

    private void chooseMouseSensitivity() {
        if (remote == null) return;
        LinearLayout layout = form();
        NumberPicker value = picker(layout, "镜头灵敏度", 0, 100, remote.getMouseSensitivity());
        showSessionDialog(new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK).setTitle("鼠标灵敏度").setView(layout)
                .setPositiveButton("应用", (dialog, which) -> {
                    if (remote == null) return;
                    value.clearFocus();
                    remote.setMouseSensitivity(value.getValue());
                    preferences.edit().putInt("mouse_sensitivity", value.getValue()).apply();
                }).setNegativeButton("取消", null).create());
    }

    private void toggleMicrophone() {
        if (voiceRequested) {
            stopMicrophone(true);
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestVoiceCall();
        } else if (microphonePermissionSession == null) {
            microphonePermissionSession = connection;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, RECORD_MICROPHONE);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != RECORD_MICROPHONE) return;
        NativeSession owner = microphonePermissionSession;
        microphonePermissionSession = null;
        if (owner == null || owner != connection || !isSessionActionAvailable("microphone")) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) requestVoiceCall();
        else toast("请允许麦克风权限后再发起语音");
    }

    private void requestVoiceCall() {
        if (command("voice_start", "", 0, 0, 0)) {
            voiceRequested = true;
            controls.refreshSessionActions();
        }
    }

    private void updateMicrophone(String status) {
        switch (status) {
            case "waiting" -> {
                if (voiceRequested) toast("等待被控端接受语音请求");
            }
            case "started" -> {
                if (!voiceRequested || !activityResumed || isInPictureInPictureMode()) {
                    stopMicrophone(true);
                    return;
                }
                if (microphone != null) return;
                NativeSession owner = connection;
                microphone = new RemoteMicrophone(owner, () -> runOnUiThread(() -> {
                    if (connection == owner && voiceRequested) {
                        stopMicrophone(true);
                        toast("无法开启麦克风");
                    }
                }));
                toast("语音已接通");
            }
            case "closed" -> {
                if (voiceRequested) toast("语音已结束或未被接受");
                stopMicrophone(false);
            }
            default -> { }
        }
    }

    private void stopMicrophone(boolean notifyRemote) {
        boolean requested = voiceRequested;
        voiceRequested = false;
        if (microphone != null) {
            microphone.close();
            microphone = null;
        }
        if (connection != null) {
            if (requested) connection.setVoiceCapture(false);
            if (requested && notifyRemote) connection.command("voice_stop", "", 0, 0, 0);
        }
        if (requested && controls != null) controls.refreshSessionActions();
    }

    @Override public boolean isSessionOptionEnabled(String action) {
        if ("auto_unlock".equals(action)) return windowsAutoUnlockEnabled;
        if ("key_mapping".equals(action)) return keyMappingEnabled;
        if ("microphone".equals(action)) return voiceRequested;
        if ("multi_touch".equals(action)) return remote != null && remote.isTabletTouchMode();
        if ("mouse_wheel_reversed".equals(action)) return remote != null && remote.isMouseWheelReversed();
        return sessionSettings.optBoolean(action, false);
    }

    @Override public boolean isSessionActionAvailable(String action) {
        boolean ready = connection != null && authenticated && hasFrame;
        if (!ready) return false;
        return switch (action) {
            case "screenshot" -> true;
            case "auto_unlock" -> windowsAutoUnlockEnabled || canUnlockWindows();
            case "windows_password" -> canUnlockWindows();
            case "unlock_windows" -> canUnlockWindows() && windowsAutoUnlockEnabled;
            case "mouse_sensitivity", "mouse_wheel_reversed" -> canControl();
            case "multi_touch" -> tabletTouchSupported && canControl() && !keyMappingEnabled && !remote.isTouchpadMode();
            case "key_mapping" -> canControl() && !remote.isTabletTouchMode();
            case "key_mapping_plan", "key_mapping_edit", "key_mapping_settings" -> canControl() && keyMappingEnabled;
            case "codec", "refresh" -> sessionSettings.has("quality");
            case "resolution" -> canControl() && !resolutions.isEmpty() && sessionSettings.has("quality");
            case "audio" -> audioAllowed && sessionSettings.has("audio");
            case "microphone" -> audioAllowed && sessionSettings.has("audio")
                    && getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
            case "clipboard" -> canControl() && clipboardAllowed && sessionSettings.has("clipboard");
            case "privacy" -> canControl() && privacySupported && privacyAllowed && sessionSettings.has("privacy");
            case "lock_after" -> canControl() && sessionSettings.has("lock_after");
            case "restart" -> canControl() && restartAllowed && sessionSettings.has("quality");
            case "view_only" -> keyboardAllowed && sessionSettings.has("view_only");
            case "pip" -> getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
            default -> false;
        };
    }

    @Override public void sessionAction(String action) {
        if (!isSessionActionAvailable(action)) return;
        switch (action) {
            case "auto_unlock" -> toggleWindowsAutoUnlock();
            case "windows_password" -> editWindowsPassword();
            case "unlock_windows" -> unlockWindows(false);
            case "codec" -> chooseCodec();
            case "resolution" -> chooseResolution();
            case "refresh" -> command("refresh", "", displayIndex, 0, 0);
            case "audio", "privacy", "lock_after", "restart" -> command(action);
            case "clipboard" -> {
                command(action);
                if (isSessionOptionEnabled(action)) syncLocalClipboard();
                else lastClipboardText = null;
            }
            case "view_only" -> {
                if (canControl()) {
                    if (gamepad != null) gamepad.releaseKeys();
                    keyMapping.release();
                    virtualGamepad.setEnabled(false);
                    keyboardPanel.hidePanel();
                    keyboard.releaseKeys();
                    remote.resetInput();
                }
                command(action);
                updateControlAvailability();
            }
            case "pip" -> enterSmallWindow();
            case "microphone" -> toggleMicrophone();
            case "screenshot" -> saveScreenshot();
            case "multi_touch" -> {
                boolean enabled = !remote.isTabletTouchMode();
                remote.setTabletTouchMode(enabled);
                preferences.edit().putBoolean("remote_tablet_touch", enabled).apply();
            }
            case "key_mapping" -> toggleKeyMapping();
            case "key_mapping_plan" -> keyMappingPages.browse();
            case "key_mapping_edit" -> keyMappingPages.editCurrent();
            case "key_mapping_settings" -> keyMappingPages.options();
            case "mouse_sensitivity" -> chooseMouseSensitivity();
            case "mouse_wheel_reversed" -> {
                boolean reversed = !remote.isMouseWheelReversed();
                remote.setMouseWheelReversed(reversed);
                preferences.edit().putBoolean("mouse_wheel_reversed", reversed).apply();
            }
            default -> { }
        }
    }

    private boolean canControl() {
        return authenticated && keyboardAllowed && hasFrame && !isSessionOptionEnabled("view_only");
    }

    private void updateControlAvailability() {
        boolean enabled = canControl();
        if (!enabled && keyMappingPages.isOpen()) keyMappingPages.close();
        updateMappingInput();
        remote.setControlEnabled(enabled && !isInPictureInPictureMode());
        controls.setSessionReady(authenticated && establishedFrame);
        controls.setControlEnabled(enabled);
        updateGamepadAvailability();
        if (!canUnlockWindows()) cancelWindowsLogin();
        maybeAutoUnlockWindows();
    }

    private void updateGamepadAvailability() {
        if (gamepad != null) {
            gamepad.setInputEnabled(activityResumed && hasWindowFocus() && canControl()
                    && !isInPictureInPictureMode() && !hasSessionDialog()
                    && (keyMappingPages == null || !keyMappingPages.isOpen()));
        }
        updateMappingInput();
    }

    private void toggleKeyMapping() {
        keyMappingEnabled = !keyMappingEnabled;
        preferences.edit().putBoolean(KEY_MAPPING_PREFERENCE, keyMappingEnabled).apply();
        applyKeyMapping();
    }

    private void applyKeyMapping() {
        if (keyMappingEnabled && keyMappingStore.current().gamepad && !virtualGamepadSupported) {
            keyMappingStore.select(keyMappingStore.builtin());
            toast("当前被控端未启用虚拟手柄，已应用编码常用方案");
        }
        remote.resetInput();
        updateKeyMappingPage();
    }

    private void updateKeyMappingPage() {
        if (keyMapping == null) return;
        boolean open = keyMappingPages.isOpen();
        if (!keyMappingPages.isEditing()) keyMapping.display(keyMappingStore.current(), keyMappingEnabled);
        keyMapping.setOptions(keyMappingStore.setting(KeyMappingPages.VIBRATE, true),
                keyMappingStore.setting(KeyMappingPages.ZOOM, true));
        controls.setToolbarHidden(keyMappingEnabled && keyMappingStore.setting(KeyMappingPages.HIDE_TOOLBAR, false));
        controls.setVisibility(open || isInPictureInPictureMode() ? View.GONE : View.VISIBLE);
        controls.refreshSessionActions();
        updateGamepadAvailability();
    }

    private void updateMappingInput() {
        if (keyMapping == null || keyMappingPages == null) return;
        boolean active = keyMappingEnabled && activityResumed && hasWindowFocus() && canControl()
                && !keyMappingPages.isOpen() && !hasSessionDialog() && !isInPictureInPictureMode()
                && !controls.operationsOpen() && !keyboardPanel.isPanelVisible();
        keyMapping.setSuspended(!active);
        if (virtualGamepad != null) {
            virtualGamepad.setEnabled(keyMappingEnabled && virtualGamepadSupported && canControl()
                    && !isInPictureInPictureMode() && keyMappingStore.current().gamepad);
        }
    }

    private void vibrateMappingGamepad(int strength) {
        if (!activityResumed || !hasWindowFocus() || !keyMappingEnabled || !virtualGamepadSupported
                || !keyMappingStore.current().gamepad || !keyMappingStore.setting(KeyMappingPages.RUMBLE, true)) return;
        Vibrator vibrator = getSystemService(Vibrator.class);
        if (vibrator == null || !vibrator.hasVibrator()) return;
        if (strength <= 0) vibrator.cancel();
        else vibrator.vibrate(VibrationEffect.createOneShot(100, Math.min(255, strength)));
    }

    @Override public String currentKeyMappingPlan() { return keyMappingStore.current().name; }
    @Override public void operationsChanged(boolean showing) { updateMappingInput(); }

    @Override public View createGamepadPage() {
        return gamepad == null ? null : gamepad.createDevicePage(this);
    }

    private boolean isMacPeer() {
        return peerPlatform.regionMatches(true, 0, "Mac", 0, 3);
    }

    @Override public void move(int x, int y) {
        if (connection != null && canControl()) connection.pointer(0, 0, x + originX, y + originY);
    }

    @Override public void moveRelative(int dx, int dy) {
        if (connection != null && canControl()) connection.pointer(4, 0, dx, dy);
    }

    @Override public void mappingButton(int button, boolean down, boolean relative, int x, int y) {
        if (connection != null && canControl()) {
            connection.mappingButton(button, down, relative, x + originX, y + originY, keyboard.heldModifiers());
        }
    }

    @Override public void button(int button, boolean down, int x, int y) {
        if (connection != null && canControl()) connection.pointer(down ? 1 : 2, button, x + originX, y + originY);
    }

    @Override public void wheel(int horizontal, int vertical) {
        if (connection != null && canControl()) connection.pointer(3, 0, horizontal, vertical);
    }

    @Override public void tabletTouch(int[] contacts, int count, boolean cancelled) {
        if (connection != null && (cancelled || canControl())) {
            connection.tabletTouch(contacts, count, originX, originY, cancelled);
        }
    }

    @Override public void keyboard() {
        if (keyboardPanel == null || !canControl()) return;
        keyMapping.release();
        remote.resetInputForKeyboard();
        if (keyboardPanel.isPanelVisible()) keyboardPanel.hidePanel();
        else keyboardPanel.showPanel();
        controls.setKeyboardVisible(keyboardPanel.isPanelVisible());
        updateMappingInput();
    }

    @Override public void showKeyboardManager() {
        if (keyboardPanel != null && canControl()) keyboardPanel.showKeyboardManager();
    }

    @Override public void rotateScreen() {
        if (remote == null) return;
        keyboardPanel.hidePanel();
        keyMapping.release();
        remote.resetViewport();
        portraitSession = !portraitSession;
        preferences.edit().putBoolean(SESSION_PORTRAIT_PREFERENCE, portraitSession).apply();
        setRequestedOrientation(portraitSession ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        applyFollowControllerResolution(false);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        int changes = lastConfiguration == null ? ActivityInfo.CONFIG_ORIENTATION
                : lastConfiguration.diff(configuration);
        lastConfiguration = new Configuration(configuration);
        super.onConfigurationChanged(configuration);
        setTheme(R.style.AppTheme);
        if (home != null) home.updateTheme();
        if (homeDialog != null) homeDialog.updateTheme();
        if (remote == null) {
            styleWindow(false);
            applySystemBars(false);
        }
        if (remote != null) {
            // 系统只切换主题时保留远程画面的缩放、位置和正在使用的按键。
            boolean viewportChanged = (changes & ~ActivityInfo.CONFIG_UI_MODE) != 0;
            if (viewportChanged) keyMapping.release();
            styleWindow(true);
            applySystemBars(true);
            if (viewportChanged) {
                remote.resetViewport();
                applyFollowControllerResolution(false);
            }
        }
    }

    @Override public void showDesktop() {
        if (!canControl() || connection == null) return;
        if (isMacPeer()) {
            connection.key("VK_F3", 2, RemoteKeyboard.META);
        } else if ("Linux".equalsIgnoreCase(peerPlatform)) {
            connection.key("VK_D", 2, RemoteKeyboard.CTRL | RemoteKeyboard.ALT);
        } else {
            connection.key("VK_D", 2, RemoteKeyboard.META);
        }
    }

    @Override public void showWindows() {
        if (!canControl() || connection == null) return;
        if (isMacPeer() || "Linux".equalsIgnoreCase(peerPlatform)) {
            connection.key("VK_UP", 2, isMacPeer() ? RemoteKeyboard.CTRL : RemoteKeyboard.META);
        } else {
            connection.key("VK_TAB", 2, RemoteKeyboard.META);
        }
    }

    @Override public void lockRemoteScreen() {
        if (connection != null && canControl()) connection.key("LOCK_SCREEN", 2, 0);
    }

    @Override public void openTaskManager() {
        if (connection != null && canControl()) {
            connection.key("VK_ESCAPE", 2, RemoteKeyboard.CTRL | RemoteKeyboard.SHIFT);
        }
    }

    @Override public void sendSecureAttention() {
        if (connection != null && canControl()) connection.key("CTRL_ALT_DEL", 2, 0);
    }

    @Override public void resetViewport() {
        if (remote != null) {
            keyMapping.release();
            remote.resetViewport();
        }
    }

    @Override public void setTouchpadMode(boolean enabled) {
        remote.setTouchpadMode(enabled);
        controls.setTouchpadMode(enabled);
        preferences.edit().putBoolean("remote_touchpad", enabled).apply();
    }

    @Override public void setMouseButtonsMode(int mode) {
        remote.setMouseButtonsMode(mode);
        int actual = remote.getMouseButtonsMode();
        controls.setMouseButtonsMode(actual);
        preferences.edit().putBoolean(MOUSE_BUTTONS_PREFERENCE, actual != 0).apply();
    }

    @Override public void setVirtualMouseVisible(boolean visible) {
        remote.setVirtualMouseVisible(visible);
        controls.setVirtualMouseVisible(visible);
        preferences.edit().putBoolean("remote_virtual_mouse", visible).apply();
    }

    @Override public void setImmersiveMouse(boolean enabled) {
        remote.setImmersiveMouse(enabled);
        controls.setImmersiveMouse(remote.isImmersiveMouse());
    }

    @Override public void setRightMouseMode(boolean held) {
        if (remote != null) remote.setRightMouseMode(held);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (gamepad != null && gamepad.isGamepadKey(event)) {
            return (!hasSessionDialog() && gamepad.handle(event)) || super.dispatchKeyEvent(event);
        }
        if (remote != null && !keyMappingPages.isOpen() && event.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
            if (captureShortcut) {
                if (event.getAction() == KeyEvent.ACTION_UP) captureShortcut = false;
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && canControl() && !hasSessionDialog()
                    && event.isCtrlPressed() && event.isAltPressed()) {
                if (event.getRepeatCount() == 0) {
                    captureShortcut = true;
                    keyboard.releaseKeys();
                    setImmersiveMouse(!remote.isImmersiveMouse());
                }
                return true;
            }
        }
        if (keyboard != null && canControl() && !hasSessionDialog() && !keyMappingPages.isOpen()
                && keyboard.handle(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (gamepad != null && !hasSessionDialog() && gamepad.handle(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        startPeerChecks();
        if (connection != null) connection.setForeground(true);
        updateGamepadAvailability();
        maybeAutoUnlockWindows();
    }

    @Override protected void onPause() {
        cancelWindowsLogin();
        if (remote != null) remote.resetInput();
        activityResumed = false;
        stopPeerChecks();
        stopMicrophone(true);
        updateGamepadAvailability();
        super.onPause();
    }

    @Override protected void onStop() {
        if (connection != null) connection.setForeground(false);
        super.onStop();
    }

    private boolean hasSessionDialog() {
        return sessionDialog != null && sessionDialog.isShowing();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateGamepadAvailability();
        if (hasFocus) {
            applySystemBars(remote != null);
            if (remote != null) syncLocalClipboard();
            maybeAutoUnlockWindows();
        } else {
            captureShortcut = false;
            if (keyboard != null) keyboard.releaseKeys();
        }
    }

    @Override public void onBackPressed() {
        if (connection != null) {
            if (keyboardPanel != null && keyboardPanel.isPanelVisible()) {
                keyboardPanel.hidePanel();
                return;
            }
            if (keyMappingPages != null && keyMappingPages.back()) return;
            if (controls != null && controls.closePanel()) return;
            if (remote != null && remote.isImmersiveMouse()) {
                setImmersiveMouse(false);
                return;
            }
            showSessionDialog(new AlertDialog.Builder(this).setTitle("断开远程连接？")
                    .setPositiveButton("断开", (dialog, which) -> disconnect())
                    .setNegativeButton("继续控制", null).create());
        } else super.onBackPressed();
    }

    @Override public void disconnect() {
        clearSession();
        showHome();
    }

    private void fail(String message) {
        String normalized = message.toLowerCase(Locale.ROOT);
        // 兼容仍然直接上报系统错误文字的旧核心。
        if (normalized.contains("(os error 103)") || normalized.contains("software caused connection abort")
                || normalized.contains("(os error 104)") || normalized.contains("connection reset")
                || normalized.contains("reset by the peer") || normalized.contains("reset by peer")
                || normalized.contains("(os error 32)") || normalized.contains("broken pipe")
                || normalized.contains("unexpected eof")) {
            fail(CONNECTION_INTERRUPTED_MESSAGE, true);
            return;
        }
        boolean timeout = normalized.contains("timeout") || normalized.contains("timed out")
                || normalized.contains("deadline has elapsed");
        if (timeout) {
            message = establishedFrame ? "远程会话超时，请重新连接。"
                    : "连接超时，请检查网络和远端设备是否在线。";
        }
        boolean showOnHome = reconnectingAfterDisconnect || (timeout && (!establishedFrame || !activityResumed));
        fail(message, showOnHome);
    }

    private void fail(String message, boolean showOnHome) {
        if (connection == null) return;
        String failedPeer = peerId;
        disconnect();
        if (isFinishing() || isDestroyed()) return;
        if (showOnHome) {
            home.showConnectionFailure(failedPeer, message);
            return;
        }
        new AlertDialog.Builder(this).setTitle("连接提示")
                .setMessage(message)
                .setPositiveButton("关闭", null).show();
    }

    private void clearSession() {
        ticketWaiting = false;
        ticketAttemptGen++;
        authenticated = false;
        cancelWindowsLogin();
        windowsLoginScope = null;
        windowsAutoUnlockEnabled = false;
        microphonePermissionSession = null;
        stopMicrophone(true);
        dismissDialog();
        if (clipboard != null) {
            clipboard.removePrimaryClipChangedListener(clipboardListener);
            clipboard = null;
        }
        if (keyMapping != null) keyMapping.close();
        if (virtualGamepad != null) virtualGamepad.setEnabled(false);
        keyMapping = null;
        keyMappingPages = null;
        keyMappingStore = null;
        virtualGamepad = null;
        if (keyboardPanel != null) keyboardPanel.hidePanel();
        if (remote != null) {
            remote.setImmersiveMouse(false);
            remote.setControlEnabled(false);
        }
        if (gamepad != null) gamepad.close();
        gamepad = null;
        if (connection != null) connection.close();
        followControllerResolution = false;
        lastFollowResolutionKey = "";
        lastFollowResolutionDisplay = -1;
        cursorShapes.evictAll();
        connection = null;
        keyboard = null;
        keyboardPanel = null;
        controls = null;
        remote = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    @Override protected void onDestroy() {
        ticketWaiting = false;
        ticketAttemptGen++;
        stopPeerChecks();
        peerChecks.shutdownNow();
        serverChecks.shutdownNow();
        accountTasks.shutdownNow();
        ticketTasks.shutdownNow();
        screenshotWriter.shutdown();
        if (pendingScreenshot != null) pendingScreenshot.recycle();
        if (homeDialog != null) homeDialog.dismiss();
        if (connection != null) clearSession();
        super.onDestroy();
    }
}
