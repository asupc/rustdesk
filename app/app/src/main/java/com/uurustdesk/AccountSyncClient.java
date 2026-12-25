package com.uurustdesk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 轻量级账号与设备同步 HTTP 客户端。
 * 服务端仅保存账号凭证与设备列表元数据（ID/名称/平台），绝不上传或保存设备验证密码。
 */
final class AccountSyncClient {
    private static final int CONNECT_TIMEOUT_MS = 6_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final int DEFAULT_API_PORT = 21114;

    record AuthResult(boolean ok, String token, String username, String displayName, String error) {}

    record SyncedDevice(String id, String deviceName, String platform, String hostname, boolean online,
            boolean allowSameAccountPasswordless) {}

    record DeviceListResult(boolean ok, boolean unauthorized, List<SyncedDevice> devices, String error) {}

    record SimpleResult(boolean ok, boolean unauthorized, String error) {}

    record TicketResult(boolean ok, boolean unauthorized, String ticket, String error) {}

    record KeymapSyncResult(boolean ok, boolean unauthorized, JSONArray plans, JSONObject selections, String error) {}

    private record HttpResponse(int code, String body, String error) {}

    private AccountSyncClient() {}

    /** 契约 1：显式 apiServer 优先；否则按 custom-rendezvous（ID 服务器）端口 p-2 推导；皆空返回 ""。 */
    static String resolveApiBase(String apiServer, String idServerOrCustomRendezvous) {
        String api = apiServer == null ? "" : apiServer.trim();
        while (api.endsWith("/")) {
            api = api.substring(0, api.length() - 1);
        }
        if (!api.isEmpty()) {
            if (!api.startsWith("http://") && !api.startsWith("https://")) {
                api = "http://" + api;
            }
            return api;
        }
        String cr = idServerOrCustomRendezvous == null ? "" : idServerOrCustomRendezvous.trim();
        if (cr.isEmpty()) return "";
        String scheme = cr.startsWith("https://") ? "https" : "http";
        String rest = cr;
        if (rest.startsWith("http://")) {
            rest = rest.substring("http://".length());
        } else if (rest.startsWith("https://")) {
            rest = rest.substring("https://".length());
        }
        int slash = rest.indexOf('/');
        String authority = (slash >= 0 ? rest.substring(0, slash) : rest).trim();
        if (authority.isEmpty()) return "";
        String host;
        Long port = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) return "";
            host = authority.substring(1, close).trim();
            String tail = authority.substring(close + 1);
            if (tail.startsWith(":")) port = parseDigits(tail.substring(1));
        } else {
            int firstColon = authority.indexOf(':');
            if (firstColon >= 0 && firstColon == authority.lastIndexOf(':')) {
                host = authority.substring(0, firstColon).trim();
                port = parseDigits(authority.substring(firstColon + 1));
            } else {
                host = authority.trim();
            }
        }
        if (host.isEmpty()) return "";
        long portOut = (port != null && port > 2) ? port - 2 : DEFAULT_API_PORT;
        String hostOut = host.contains(":") ? "[" + host + "]" : host;
        return scheme + "://" + hostOut + ":" + portOut;
    }

    private static Long parseDigits(String text) {
        if (text == null || text.isEmpty()) return null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String resolveApiBaseUrl(String idServerAddress, String explicitApiServer) {
        return resolveApiBase(explicitApiServer, idServerAddress);
    }

    /** 契约 2：去所有空白 -> 取首个 '@' 前部分 -> 去末尾 /r 或 \r（不区分大小写）-> trim。 */
    static String normalizeAccountPeerId(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) {
                sb.append(ch);
            }
        }
        String id = sb.toString();
        int at = id.indexOf('@');
        if (at >= 0) id = id.substring(0, at);
        while (id.length() >= 2) {
            String suffix = id.substring(id.length() - 2);
            if (suffix.equalsIgnoreCase("/r") || suffix.equalsIgnoreCase("\\r")) {
                id = id.substring(0, id.length() - 2);
            } else {
                break;
            }
        }
        return id.trim();
    }

    /** 契约 2：合法 ID 为 1..=64 位 ASCII 字母或数字。 */
    static boolean isValidAccountPeerId(String id) {
        if (id == null || id.length() < 1 || id.length() > 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (!alnum) return false;
        }
        return true;
    }

    private static boolean hasBase(String baseUrl) {
        return baseUrl != null && !baseUrl.trim().isEmpty();
    }

    private static String cleanBase(String baseUrl) {
        String base = baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    static AuthResult login(String baseUrl, String username, String password) {
        if (!hasBase(baseUrl)) return new AuthResult(false, "", "", "", "请先配置账号服务地址");
        return authRequest(cleanBase(baseUrl) + "/api/login", username, password);
    }

    private static AuthResult authRequest(String endpoint, String username, String password) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("username", username);
            payload.put("password", password);
            HttpResponse resp = request("POST", endpoint, null, payload.toString());
            if (resp.error != null) {
                return new AuthResult(false, "", "", "", resp.error);
            }
            JSONObject json = parseObject(resp.body);
            if (resp.code >= 200 && resp.code < 300) {
                String token = json.optString("access_token", "");
                JSONObject user = json.optJSONObject("user");
                String name = user != null ? user.optString("name", username) : username;
                String displayName = user != null ? user.optString("display_name", name) : name;
                if (token.isEmpty()) {
                    return new AuthResult(false, "", "", "", "服务端未返回登录凭证");
                }
                return new AuthResult(true, token, name, displayName, "");
            }
            String err = json.optString("error", "请求失败 (HTTP " + resp.code + ")");
            return new AuthResult(false, "", "", "", err);
        } catch (Exception e) {
            return new AuthResult(false, "", "", "", "无法连接账号服务，请检查服务地址");
        }
    }

    static DeviceListResult fetchDevices(String baseUrl, String token) {
        if (!hasBase(baseUrl)) {
            return new DeviceListResult(false, false, Collections.emptyList(), "请先配置账号服务地址");
        }
        try {
            HttpResponse resp = request("GET", cleanBase(baseUrl) + "/api/account/devices", token, null);
            return parseDeviceListResponse(resp);
        } catch (Exception e) {
            return new DeviceListResult(false, false, Collections.emptyList(), "同步设备列表失败");
        }
    }

    static DeviceListResult syncDevice(String baseUrl, String token, String peerId,
            String deviceName, String platform) {
        if (!hasBase(baseUrl)) {
            return new DeviceListResult(false, false, Collections.emptyList(), "请先配置账号服务地址");
        }
        String cleanId = normalizeAccountPeerId(peerId);
        if (!isValidAccountPeerId(cleanId)) {
            return new DeviceListResult(false, false, Collections.emptyList(), "设备 ID 无效，未同步到账号");
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("id", cleanId);
            payload.put("device_name", deviceName == null ? "" : deviceName);
            payload.put("platform", platform == null ? "" : platform);
            // 严禁上传任何设备验证密码
            HttpResponse resp = request("POST", cleanBase(baseUrl) + "/api/account/devices/sync", token, payload.toString());
            return parseDeviceListResponse(resp);
        } catch (Exception e) {
            return new DeviceListResult(false, false, Collections.emptyList(), "上传设备信息失败");
        }
    }

    static SimpleResult renameDevice(String baseUrl, String token, String peerId, String deviceName) {
        if (!hasBase(baseUrl)) return new SimpleResult(false, false, "请先配置账号服务地址");
        String cleanId = normalizeAccountPeerId(peerId);
        if (!isValidAccountPeerId(cleanId)) {
            return new SimpleResult(false, false, "该地址不是有效的设备 ID，无法作为账号设备同步备注");
        }
        try {
            String encoded = URLEncoder.encode(cleanId, StandardCharsets.UTF_8.name());
            JSONObject payload = new JSONObject();
            payload.put("device_name", deviceName == null ? "" : deviceName);
            HttpResponse resp = request("PUT", cleanBase(baseUrl) + "/api/account/devices/" + encoded,
                    token, payload.toString());
            return parseSimpleResponse(resp);
        } catch (Exception e) {
            return new SimpleResult(false, false, "重命名同步失败");
        }
    }

    static SimpleResult deleteDevice(String baseUrl, String token, String peerId) {
        if (!hasBase(baseUrl)) return new SimpleResult(false, false, "请先配置账号服务地址");
        String cleanId = normalizeAccountPeerId(peerId);
        if (cleanId.isEmpty()) return new SimpleResult(false, false, "设备 ID 无效");
        try {
            String encoded = URLEncoder.encode(cleanId, StandardCharsets.UTF_8.name());
            HttpResponse resp = request("DELETE", cleanBase(baseUrl) + "/api/account/devices/" + encoded, token, null);
            return parseSimpleResponse(resp);
        } catch (Exception e) {
            return new SimpleResult(false, false, "移除设备失败");
        }
    }

    static TicketResult requestSameAccountTicket(String baseUrl, String token,
            String targetPeerId, String requesterPeerId) {
        return requestSameAccountTicket(baseUrl, token, targetPeerId, requesterPeerId,
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    static TicketResult requestSameAccountTicket(String baseUrl, String token,
            String targetPeerId, String requesterPeerId, int connectTimeoutMs, int readTimeoutMs) {
        if (!hasBase(baseUrl)) return new TicketResult(false, false, "", "请先配置账号服务地址");
        try {
            JSONObject payload = new JSONObject();
            payload.put("target_peer_id", normalizeAccountPeerId(targetPeerId));
            payload.put("requester_peer_id", normalizeAccountPeerId(requesterPeerId));
            HttpResponse resp = request("POST", cleanBase(baseUrl) + "/api/account/same-account-ticket",
                    token, payload.toString(), connectTimeoutMs, readTimeoutMs);
            if (resp.error != null) {
                return new TicketResult(false, false, "", resp.error);
            }
            if (resp.code == 401) {
                return new TicketResult(false, true, "", "登录状态已过期");
            }
            JSONObject json = parseObject(resp.body);
            if (resp.code >= 200 && resp.code < 300) {
                String ticket = json.optString("ticket", "").trim();
                if (!ticket.isEmpty()) {
                    return new TicketResult(true, false, ticket, "");
                }
                return new TicketResult(false, false, "", "未获取到有效免密票据");
            }
            return new TicketResult(false, false, "",
                    json.optString("error", "获取免密票据失败 (HTTP " + resp.code + ")"));
        } catch (Exception e) {
            return new TicketResult(false, false, "", "请求免密票据失败");
        }
    }

    static KeymapSyncResult fetchKeymaps(String baseUrl, String token) {
        if (!hasBase(baseUrl)) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), "请先配置账号服务地址");
        }
        try {
            HttpResponse resp = request("GET", cleanBase(baseUrl) + "/api/account/keymaps", token, null);
            return parseKeymapResponse(resp);
        } catch (Exception e) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), "拉取按键映射失败");
        }
    }

    static KeymapSyncResult uploadKeymaps(String baseUrl, String token,
            String plansJson, String selectionsJson) {
        if (!hasBase(baseUrl)) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), "请先配置账号服务地址");
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("plans", new JSONArray(plansJson == null || plansJson.isEmpty() ? "[]" : plansJson));
            payload.put("selections", new JSONObject(selectionsJson == null || selectionsJson.isEmpty() ? "{}" : selectionsJson));
            HttpResponse resp = request("PUT", cleanBase(baseUrl) + "/api/account/keymaps", token, payload.toString());
            return parseKeymapResponse(resp);
        } catch (Exception e) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), "上传按键映射失败");
        }
    }

    private static KeymapSyncResult parseKeymapResponse(HttpResponse resp) {
        if (resp.error != null) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), resp.error);
        }
        if (resp.code == 401) {
            return new KeymapSyncResult(false, true, new JSONArray(), new JSONObject(), "登录状态已过期");
        }
        JSONObject json = parseObject(resp.body);
        if (resp.code < 200 || resp.code >= 300) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(),
                    json.optString("error", "按键映射同步失败 (HTTP " + resp.code + ")"));
        }
        JSONArray plans = json.optJSONArray("plans");
        JSONObject selections = json.optJSONObject("selections");
        return new KeymapSyncResult(true, false,
                plans != null ? plans : new JSONArray(),
                selections != null ? selections : new JSONObject(), "");
    }

    static SimpleResult changePassword(String baseUrl, String token, String oldPassword, String newPassword) {
        if (!hasBase(baseUrl)) return new SimpleResult(false, false, "请先配置账号服务地址");
        JSONObject body = new JSONObject();
        try {
            body.put("old_password", oldPassword);
            body.put("new_password", newPassword);
        } catch (org.json.JSONException error) {
            return new SimpleResult(false, false, "无法生成修改密码请求");
        }
        return parseSimpleResponse(request("POST", cleanBase(baseUrl) + "/api/account/password", token, body.toString()));
    }

    static void logout(String baseUrl, String token) {
        logout(baseUrl, token, "");
    }

    static void logout(String baseUrl, String token, String peerId) {
        if (!hasBase(baseUrl) || token == null || token.isEmpty()) return;
        try {
            JSONObject body = new JSONObject();
            String cleanId = normalizeAccountPeerId(peerId);
            if (isValidAccountPeerId(cleanId)) {
                body.put("peer_id", cleanId);
            }
            request("POST", cleanBase(baseUrl) + "/api/logout", token, body.toString());
        } catch (Exception ignored) {
        }
    }

    private static DeviceListResult parseDeviceListResponse(HttpResponse resp) {
        if (resp.error != null) {
            return new DeviceListResult(false, false, Collections.emptyList(), resp.error);
        }
        if (resp.code == 401) {
            return new DeviceListResult(false, true, Collections.emptyList(), "登录状态已过期，请重新登录");
        }
        JSONObject json = parseObject(resp.body);
        if (resp.code < 200 || resp.code >= 300) {
            return new DeviceListResult(false, false, Collections.emptyList(),
                    json.optString("error", "请求失败 (HTTP " + resp.code + ")"));
        }
        JSONArray array = json.optJSONArray("devices");
        List<SyncedDevice> devices = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String id = normalizeAccountPeerId(item.optString("id", ""));
                if (id.isEmpty()) continue;
                devices.add(new SyncedDevice(
                        id,
                        item.optString("device_name", "").trim(),
                        item.optString("platform", "").trim(),
                        item.optString("hostname", "").trim(),
                        item.optBoolean("online", false),
                        item.optBoolean("allow_same_account_passwordless", false)));
            }
        }
        return new DeviceListResult(true, false, devices, "");
    }

    private static SimpleResult parseSimpleResponse(HttpResponse resp) {
        if (resp.error != null) {
            return new SimpleResult(false, false, resp.error);
        }
        if (resp.code == 401) {
            return new SimpleResult(false, true, "登录状态已过期");
        }
        if (resp.code >= 200 && resp.code < 300) {
            return new SimpleResult(true, false, "");
        }
        JSONObject json = parseObject(resp.body);
        return new SimpleResult(false, false,
                json.optString("error", "请求失败 (HTTP " + resp.code + ")"));
    }

    private static JSONObject parseObject(String text) {
        try {
            return text == null || text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static HttpResponse request(String method, String endpoint, String token, String body) {
        return request(method, endpoint, token, body, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    private static HttpResponse request(String method, String endpoint, String token, String body,
            int connectTimeoutMs, int readTimeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            return new HttpResponse(code, sb.toString(), null);
        } catch (Exception e) {
            return new HttpResponse(0, "", "无法连接账号服务，请检查网络或 API 地址");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
