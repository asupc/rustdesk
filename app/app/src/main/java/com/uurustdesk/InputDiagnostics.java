package com.uurustdesk;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;
import java.util.ArrayDeque;
import java.util.function.Consumer;

/** 仅在手动开启时保留输入链路状态，不保存文字、按键内容或设备连接凭据。 */
final class InputDiagnostics {
    private static final int MAX_EVENTS = 240;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private Consumer<Boolean> recordingListener;
    private boolean enabled;
    private long started;
    private String environment = "";
    private String peer = "未知";

    synchronized void setRecordingListener(Consumer<Boolean> listener) {
        recordingListener = listener;
    }

    synchronized boolean isEnabled() {
        return enabled;
    }

    synchronized void record(String stage, String detail) {
        if (!enabled) return;
        if (events.size() == MAX_EVENTS) events.removeFirst();
        events.addLast((SystemClock.elapsedRealtime() - started) + "ms " + stage + " " + detail);
    }

    synchronized void setPeer(String platform, String version) {
        peer = platform + " / " + version;
    }

    private synchronized void start(Context context) {
        events.clear();
        started = SystemClock.elapsedRealtime();
        String version;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            version = info.versionName + " (" + code + ")";
        } catch (PackageManager.NameNotFoundException ignored) {
            version = "未知";
        }
        environment = "客户端：" + version + "\n手机：" + Build.MANUFACTURER + " " + Build.MODEL
                + "\n安卓：" + Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT
                + "\n输入法：" + Settings.Secure.getString(context.getContentResolver(),
                        Settings.Secure.DEFAULT_INPUT_METHOD);
        enabled = true;
        record("诊断", "开始记录");
        if (recordingListener != null) recordingListener.accept(true);
    }

    private synchronized void stop() {
        record("诊断", "停止记录");
        enabled = false;
        if (recordingListener != null) recordingListener.accept(false);
    }

    private synchronized String snapshot() {
        StringBuilder report = new StringBuilder("uuRustDesk 输入诊断 v3\n");
        report.append(environment).append("\n被控端：").append(peer)
                .append("\n状态：").append(enabled ? "记录中" : "已停止")
                .append("\n网络发送成功仅代表交给连接，不能证明电脑已经输入。\n");
        for (String event : events) report.append(event).append('\n');
        return report.toString();
    }

    void show(Context context) {
        new AlertDialog.Builder(context)
                .setTitle("输入诊断")
                .setMessage("开始记录后，回到远程输入框，先用手机输入法输入 abc123 并选定中文候选词，"
                        + "再用电脑键盘输入几个字母。随后回到这里复制记录。\n"
                        + "仅记录调用状态和字符数量，不记录输入内容。\n\n" + snapshot())
                .setPositiveButton(isEnabled() ? "停止记录" : "开始记录", (dialog, which) -> {
                    if (isEnabled()) stop();
                    else start(context);
                    Toast.makeText(context, isEnabled() ? "已开始记录，请返回远控画面输入"
                            : "已停止记录", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("复制记录", (dialog, which) -> {
                    ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("输入诊断", snapshot()));
                        Toast.makeText(context, "输入诊断已复制", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }
}
