package com.uurustdesk;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class NativeSession {
    interface Listener {
        void onEvent(JSONObject event);
        void onFrame(RemoteFrames.Frame frame);
    }

    enum ServerStatus {
        UNCONFIGURED, CHECKING, VERIFIED, KEY_REJECTED, KEY_UNVERIFIED, UNREACHABLE, CORE_UNAVAILABLE
    }

    enum PeerStatus {
        CHECKING, ONLINE, OFFLINE, UNKNOWN
    }

    private static final AtomicLong NEXT_TOKEN = new AtomicLong();
    private static final boolean AVAILABLE = loadCore();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final InputDiagnostics inputDiagnostics;
    private final RemoteFrames frames;
    private final long token = NEXT_TOKEN.incrementAndGet();
    private volatile boolean open;

    NativeSession(InputDiagnostics inputDiagnostics, Listener listener) {
        this.inputDiagnostics = inputDiagnostics;
        inputDiagnostics.setRecordingListener(this::setKeyTracing);
        this.listener = listener;
        frames = new RemoteFrames(listener::onFrame);
    }

    private static boolean loadCore() {
        try {
            System.loadLibrary("rustdesk");
            return true;
        } catch (LinkageError error) {
            return false;
        }
    }

    private static boolean initialize(Context context) {
        File directory = new File(context.getFilesDir(), "rustdesk");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return false;
        nativeInit(context.getApplicationContext(), directory.getAbsolutePath());
        return true;
    }

    static ServerStatus checkServer(Context context, String address, String key) {
        if (!AVAILABLE) return ServerStatus.CORE_UNAVAILABLE;
        try {
            if (!initialize(context)) return ServerStatus.CORE_UNAVAILABLE;
            return switch (nativeCheckServer(address, key)) {
                case 0 -> ServerStatus.VERIFIED;
                case 1 -> ServerStatus.KEY_REJECTED;
                case 2 -> ServerStatus.KEY_UNVERIFIED;
                default -> ServerStatus.UNREACHABLE;
            };
        } catch (LinkageError error) {
            return ServerStatus.CORE_UNAVAILABLE;
        }
    }

    static Map<String, PeerStatus> checkPeers(Context context, String address, List<String> peers) {
        Map<String, PeerStatus> statuses = new HashMap<>();
        if (!AVAILABLE || peers.isEmpty()) return statuses;
        try {
            if (!initialize(context)) return statuses;
            String raw = nativeCheckPeers(address, new JSONArray(peers).toString());
            if (raw == null) return statuses;
            JSONObject response = new JSONObject(raw);
            for (String id : peers) {
                Object state = response.opt(id);
                if (state instanceof Boolean online) {
                    statuses.put(id, online ? PeerStatus.ONLINE : PeerStatus.OFFLINE);
                }
            }
        } catch (JSONException | LinkageError ignored) {
            // 查询失败或旧核心缺少接口时显示未知，不把网络故障当成设备离线。
        }
        return statuses;
    }

    static String localId(Context context) {
        if (!AVAILABLE) return "";
        try {
            if (!initialize(context)) return "";
            String id = nativeLocalId();
            return id == null ? "" : id;
        } catch (LinkageError ignored) {
            // 旧原生核心未导出该方法时回退为空串。
            return "";
        }
    }

    String start(Context context, String peer, String idServer, String key) {
        if (!AVAILABLE) {
            return "当前安装包缺少 RustDesk 原生核心，请先构建 arm64-v8a 核心。";
        }
        try {
            if (!initialize(context)) return "无法创建 RustDesk 配置目录。";
            open = true;
            String error = nativeOpenSelfHosted(token, peer, idServer, key);
            if (error != null) stopFrames();
            return error;
        } catch (LinkageError error) {
            stopFrames();
            return "RustDesk 原生核心与当前应用版本不匹配。";
        }
    }

    void setForeground(boolean foreground) {
        if (!open) return;
        try {
            nativeSetForeground(token, foreground);
        } catch (LinkageError ignored) {
            // 旧核心仍使用原有的断线处理。
        }
    }

    void close() {
        boolean wasOpen = open;
        stopFrames();
        if (wasOpen) nativeClose(token);
    }

    private void stopFrames() {
        open = false;
        frames.close();
    }

    void selectFrameDisplay(int display, boolean resetViewport) {
        frames.selectDisplay(display, resetViewport);
    }

    void authenticate(int kind, String first, String second, String third) {
        if (open) nativeAuthenticate(token, kind, first, second, third);
    }

    boolean windowsLogin(String password, boolean activate) {
        if (!open) return false;
        try {
            return nativeWindowsLogin(token, password, activate);
        } catch (LinkageError ignored) {
            return false;
        }
    }

    void pointer(int kind, int button, int x, int y) {
        if (open) nativePointer(token, kind, button, x, y);
    }

    void mappingButton(int button, boolean down, boolean relative, int x, int y, int modifiers) {
        if (!open) return;
        try {
            nativeMappingButton(token, button, down, relative, x, y, modifiers);
        } catch (LinkageError ignored) {
            if (!relative) pointer(down ? 1 : 2, button, x, y);
        }
    }

    void tabletTouch(int[] contacts, int count, int originX, int originY, boolean cancelled) {
        if (open) nativeTabletTouch(token, contacts, count, originX, originY, cancelled);
    }

    void key(String name, int mode, int modifiers) {
        if (!open || name.isEmpty()) {
            inputDiagnostics.record("会话拒绝输入", "会话打开=" + open + " 字符数=" + name.length());
            return;
        }
        nativeKey(token, name, mode, modifiers);
        if (inputDiagnostics.isEnabled()) inputDiagnostics.record("JNI调用返回", "模式=" + mode);
    }

    private void setKeyTracing(boolean enabled) {
        if (!open) return;
        try {
            if (!nativeSetKeyTracing(token, enabled) && enabled) {
                inputDiagnostics.record("原生诊断不可用", "当前会话未就绪");
            }
        } catch (UnsatisfiedLinkError ignored) {
            inputDiagnostics.record("原生诊断不可用", "旧核心仅记录安卓按键转发");
        }
    }

    JSONObject settings() {
        if (open) {
            try {
                String raw = nativeSettings(token);
                if (raw != null) return new JSONObject(raw);
            } catch (JSONException | LinkageError ignored) {
                // 兼容未重新构建的原生核心。
            }
        }
        return new JSONObject();
    }

    boolean command(String name, String value, int first, int second, int third) {
        if (!open) return false;
        try {
            nativeCommand(token, name, value, first, second, third);
            return true;
        } catch (LinkageError ignored) {
            return false;
        }
    }

    boolean setVoiceCapture(boolean enabled) {
        if (!open) return false;
        try {
            nativeSetVoiceCapture(token, enabled);
            return true;
        } catch (LinkageError error) {
            return false;
        }
    }

    void voiceFrame(ByteBuffer frame) {
        if (open) nativeVoiceFrame(token, frame);
    }

    @SuppressWarnings("unused")
    private void onNativeEvent(long callbackToken, String json) {
        if (!open || callbackToken != token) return;
        main.post(() -> {
            if (!open) return;
            try {
                JSONObject event = new JSONObject(json);
                String name = event.optString("name");
                if ("input_key_queue".equals(name)) {
                    inputDiagnostics.record("原生按键提交", event.isNull("queued") ? "发送队列未就绪"
                            : event.getBoolean("queued") ? "已进入发送队列" : "发送队列已关闭");
                    return;
                }
                if ("input_key_blocked".equals(name)) {
                    inputDiagnostics.record("原生按键提交", "原生层禁止键盘控制");
                    return;
                }
                if ("input_key_delivery".equals(name)) {
                    inputDiagnostics.record("网络按键发送", "模式=" + event.optInt("mode")
                            + " 发送成功=" + event.optBoolean("sent"));
                    return;
                }
                if ("peer_info".equals(name)) {
                    inputDiagnostics.setPeer(event.optString("platform"), event.optString("version", "未知"));
                }
                if ("native_closed".equals(name)) stopFrames();
                listener.onEvent(event);
            } catch (JSONException ignored) {
                // 单个上游事件缺少必要字段时保留会话。
            }
        });
    }

    @SuppressWarnings("unused")
    private void onNativeFrame(long callbackToken, int frameDisplay, int width, int height,
                               ByteBuffer pixels) {
        if (open && callbackToken == token) frames.submit(frameDisplay, width, height, pixels);
    }

    private static native void nativeInit(Context context, String directory);
    private static native int nativeCheckServer(String address, String key);
    private static native String nativeCheckPeers(String address, String peers);
    private static native String nativeLocalId();
    private native String nativeOpenSelfHosted(long token, String peer, String idServer, String key);
    private static native void nativeSetForeground(long token, boolean foreground);
    private static native void nativeClose(long token);
    private static native void nativeAuthenticate(long token, int kind, String first, String second,
                                                   String third);
    private static native boolean nativeWindowsLogin(long token, String password, boolean activate);
    private static native void nativePointer(long token, int kind, int button, int x, int y);
    private static native void nativeMappingButton(long token, int button, boolean down, boolean relative,
                                                    int x, int y, int modifiers);
    private static native void nativeTabletTouch(long token, int[] contacts, int count,
                                                  int originX, int originY, boolean cancelled);
    private static native void nativeKey(long token, String key, int mode, int modifiers);
    private static native boolean nativeSetKeyTracing(long token, boolean enabled);
    private static native String nativeSettings(long token);
    private static native void nativeSetVoiceCapture(long token, boolean enabled);
    private static native void nativeVoiceFrame(long token, ByteBuffer frame);
    private static native void nativeCommand(long token, String command, String value, int first,
                                             int second, int third);
}
