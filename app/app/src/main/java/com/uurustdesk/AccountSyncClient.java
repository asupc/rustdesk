package com.uurustdesk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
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

    static String resolveApiBaseUrl(String idServerAddress, String explicitApiServer) {
        String custom = explicitApiServer == null ? "" : explicitApiServer.trim();
        if (!custom.isEmpty()) {
            if (!custom.startsWith("http://") && !custom.startsWith("https://")) {
                custom = "http://" + custom;
            }
            while (custom.endsWith("/")) {
                custom = custom.substring(0, custom.length() - 1);
            }
            return custom;
        }
        String addr = idServerAddress == null ? "" : idServerAddress.trim();
        if (addr.isEmpty()) return null;
        if (!addr.startsWith("[") && addr.indexOf(':') != addr.lastIndexOf(':')) {
            addr = "[" + addr + "]";
        }
        try {
            URI uri = new URI("tcp://" + addr);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            return "http://" + formattedHost + ":" + DEFAULT_API_PORT;
        } catch (Exception ignored) {
            return null;
        }
    }

    static AuthResult login(String baseUrl, String username, String password) {
        return authRequest(baseUrl + "/api/login", username, password);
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
        try {
            HttpResponse resp = request("GET", baseUrl + "/api/account/devices", token, null);
            return parseDeviceListResponse(resp);
        } catch (Exception e) {
            return new DeviceListResult(false, false, Collections.emptyList(), "同步设备列表失败");
        }
    }

    static DeviceListResult syncDevice(String baseUrl, String token, String peerId,
            String deviceName, String platform) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("id", peerId);
            payload.put("device_name", deviceName == null ? "" : deviceName);
            payload.put("platform", platform == null ? "" : platform);
            // 严禁上传任何设备验证密码
            HttpResponse resp = request("POST", baseUrl + "/api/account/devices/sync", token, payload.toString());
            return parseDeviceListResponse(resp);
        } catch (Exception e) {
            return new DeviceListResult(false, false, Collections.emptyList(), "上传设备信息失败");
        }
    }

    static SimpleResult renameDevice(String baseUrl, String token, String peerId, String deviceName) {
        try {
            String encoded = URLEncoder.encode(peerId, StandardCharsets.UTF_8.name());
            JSONObject payload = new JSONObject();
            payload.put("device_name", deviceName == null ? "" : deviceName);
            HttpResponse resp = request("PUT", baseUrl + "/api/account/devices/" + encoded,
                    token, payload.toString());
            return parseSimpleResponse(resp);
        } catch (Exception e) {
            return new SimpleResult(false, false, "重命名同步失败");
        }
    }

    static SimpleResult deleteDevice(String baseUrl, String token, String peerId) {
        try {
            String encoded = URLEncoder.encode(peerId, StandardCharsets.UTF_8.name());
            HttpResponse resp = request("DELETE", baseUrl + "/api/account/devices/" + encoded, token, null);
            return parseSimpleResponse(resp);
        } catch (Exception e) {
            return new SimpleResult(false, false, "移除设备失败");
        }
    }

    static TicketResult requestSameAccountTicket(String baseUrl, String token,
            String targetPeerId, String requesterPeerId) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("target_peer_id", targetPeerId == null ? "" : targetPeerId);
            payload.put("requester_peer_id", requesterPeerId == null ? "" : requesterPeerId);
            HttpResponse resp = request("POST", baseUrl + "/api/account/same-account-ticket",
                    token, payload.toString());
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
        try {
            HttpResponse resp = request("GET", baseUrl + "/api/account/keymaps", token, null);
            return parseKeymapResponse(resp);
        } catch (Exception e) {
            return new KeymapSyncResult(false, false, new JSONArray(), new JSONObject(), "拉取按键映射失败");
        }
    }

    static KeymapSyncResult uploadKeymaps(String baseUrl, String token,
            String plansJson, String selectionsJson) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("plans", new JSONArray(plansJson == null || plansJson.isEmpty() ? "[]" : plansJson));
            payload.put("selections", new JSONObject(selectionsJson == null || selectionsJson.isEmpty() ? "{}" : selectionsJson));
            HttpResponse resp = request("PUT", baseUrl + "/api/account/keymaps", token, payload.toString());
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
        JSONObject body = new JSONObject();
        try {
            body.put("old_password", oldPassword);
            body.put("new_password", newPassword);
        } catch (org.json.JSONException error) {
            return new SimpleResult(false, false, "无法生成修改密码请求");
        }
        return parseSimpleResponse(request("POST", baseUrl + "/api/account/password", token, body.toString()));
    }

    static void logout(String baseUrl, String token) {
        if (baseUrl == null || token == null || token.isEmpty()) return;
        try {
            request("POST", baseUrl + "/api/logout", token, "{}");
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
                String id = HomeView.normalizePeerId(item.optString("id", ""));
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
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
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
