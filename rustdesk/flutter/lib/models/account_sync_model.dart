import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:get/get.dart';

import '../common.dart';
import '../consts.dart';
import '../desktop/widgets/uu_design.dart';
import '../utils/http_service.dart' as http;
import 'model.dart';
import 'platform_model.dart';

class SyncedDevice {
  final String id;
  final String deviceName;
  final String platform;
  final String hostname;
  final String username;
  final bool online;
  final bool allowSameAccountPasswordless;
  final String updatedAt;

  const SyncedDevice({
    required this.id,
    required this.deviceName,
    required this.platform,
    required this.hostname,
    required this.username,
    required this.online,
    this.allowSameAccountPasswordless = false,
    required this.updatedAt,
  });

  String get displayTitle {
    if (deviceName.trim().isNotEmpty) return deviceName.trim();
    if (hostname.trim().isNotEmpty) return hostname.trim();
    return formatUuPeerId(id);
  }

  factory SyncedDevice.fromJson(Map<String, dynamic> json) {
    return SyncedDevice(
      id: normalizeUuPeerId((json['id'] ?? '').toString()),
      deviceName: (json['device_name'] ?? '').toString(),
      platform: (json['platform'] ?? '').toString(),
      hostname: (json['hostname'] ?? '').toString(),
      username: (json['username'] ?? '').toString(),
      online: json['online'] == true,
      allowSameAccountPasswordless:
          json['allow_same_account_passwordless'] == true,
      updatedAt: (json['updated_at'] ?? '').toString(),
    );
  }
}

/// 账号登录与设备同步状态管理（严格不上传或保存任何设备验证密码）。
/// 未登录时不影响中转/直连远程功能正常使用。
class AccountSyncModel {
  static const int _defaultApiPort = 21114;

  final WeakReference<FFI> parent;
  final RxString username = ''.obs;
  final RxString displayName = ''.obs;
  final RxBool syncing = false.obs;
  final RxString errorMessage = ''.obs;
  final RxBool allowSameAccountPasswordless = false.obs;
  final RxList<SyncedDevice> devices = <SyncedDevice>[].obs;

  bool get isLoggedIn => username.value.trim().isNotEmpty;

  AccountSyncModel(this.parent);

  String _currentPlatformName() {
    if (kIsWeb) return 'Web';
    if (Platform.isWindows) return 'Windows';
    if (Platform.isMacOS) return 'macOS';
    if (Platform.isLinux) return 'Linux';
    if (Platform.isAndroid) return 'Android';
    if (Platform.isIOS) return 'iOS';
    return 'Desktop';
  }

  String _currentHostname() {
    if (kIsWeb) return '';
    try {
      return Platform.localHostname;
    } catch (_) {
      return '';
    }
  }

  Future<String> resolveApiBaseUrl() async {
    var api = (await bind.mainGetApiServer()).trim();
    if (api.isEmpty) {
      api = (await bind.mainGetOption(key: 'api-server')).trim();
    }
    if (api.isEmpty) {
      final idServer =
          (await bind.mainGetOption(key: 'custom-rendezvous-server')).trim();
      if (idServer.isNotEmpty) {
        api = _deriveApiFromIdServer(idServer);
      }
    }
    if (api.isEmpty) return '';
    if (!api.startsWith('http://') && !api.startsWith('https://')) {
      api = 'http://$api';
    }
    while (api.endsWith('/')) {
      api = api.substring(0, api.length - 1);
    }
    return api;
  }

  static String _deriveApiFromIdServer(String idServer) {
    var addr = idServer.trim();
    if (addr.isEmpty) return '';
    if (addr.startsWith('http://') || addr.startsWith('https://')) {
      final parsed = Uri.tryParse(addr);
      if (parsed != null && parsed.host.isNotEmpty) {
        return 'http://${parsed.host}:$_defaultApiPort';
      }
    }
    if (!addr.startsWith('[') &&
        addr.indexOf(':') != addr.lastIndexOf(':')) {
      addr = '[$addr]';
    }
    final parsed = Uri.tryParse('tcp://$addr');
    if (parsed == null || parsed.host.isEmpty) return '';
    final host = parsed.host.contains(':') && !parsed.host.startsWith('[')
        ? '[${parsed.host}]'
        : parsed.host;
    return 'http://$host:$_defaultApiPort';
  }

  Future<void> restoreSession() async {
    final savedAllow = (await bind.mainGetOption(
            key: kOptionAllowSameAccountPasswordless))
        .trim();
    allowSameAccountPasswordless.value = savedAllow == 'Y';
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) {
      username.value = '';
      displayName.value = '';
      devices.clear();
      return;
    }
    final rawInfo = bind.mainGetLocalOption(key: 'user_info').trim();
    if (rawInfo.isNotEmpty) {
      try {
        final info = jsonDecode(rawInfo) as Map<String, dynamic>;
        username.value = (info['name'] ?? '').toString();
        displayName.value = (info['display_name'] ?? username.value).toString();
      } catch (_) {}
    }
    if (isLoggedIn) {
      await bind.mainSetLocalOption(key: 'uu-account-token', value: token);
      await bind.mainSetLocalOption(key: 'access_token', value: token);
      await syncCurrentDevice();
    }
  }

  Future<String?> setAllowSameAccountPasswordless(bool enabled) async {
    allowSameAccountPasswordless.value = enabled;
    await bind.mainSetOption(
      key: kOptionAllowSameAccountPasswordless,
      value: enabled ? 'Y' : 'N',
    );
    if (isLoggedIn) {
      return await syncCurrentDevice();
    }
    return null;
  }

  Future<String?> requestSameAccountTicket(String targetPeerId) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final cleanTarget = normalizeUuPeerId(targetPeerId);
    if (token.isEmpty || cleanTarget.isEmpty) return null;
    final myId = normalizeUuPeerId(await bind.mainGetMyId());
    if (myId.isNotEmpty && cleanTarget == myId) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return null;
    try {
      final resp = await http
          .post(
            Uri.parse('$baseUrl/api/account/same-account-ticket'),
            headers: {
              'Content-Type': 'application/json',
              'Authorization': 'Bearer $token',
            },
            body: jsonEncode({
              'target_peer_id': cleanTarget,
              'requester_peer_id': myId,
            }),
          )
          .timeout(const Duration(seconds: 4));
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return null;
      }
      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        final body = _decodeJsonMap(resp);
        final ticket = (body['ticket'] ?? '').toString().trim();
        if (ticket.isNotEmpty) return ticket;
      }
    } catch (e) {
      debugPrint('AccountSyncModel requestSameAccountTicket failed: $e');
    }
    return null;
  }

  Future<void> connectToDevice(BuildContext context, String peerId) async {
    final cleanId = normalizeUuPeerId(peerId);
    if (cleanId.isEmpty) return;
    final myId = normalizeUuPeerId(await bind.mainGetMyId());
    if (myId.isNotEmpty && cleanId == myId) {
      showToast('不能远程连接本机');
      return;
    }
    await connect(context, cleanId);
  }

  Future<String?> login(String user, String password) async {
    return _authenticate('/api/login', user, password);
  }

  Future<String?> _authenticate(
      String path, String user, String password) async {
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) {
      return '请先在「自建服务设置」中配置 ID 服务器或 API 服务器地址';
    }
    try {
      final myId = normalizeUuPeerId(await bind.mainGetMyId());
      final hostname = _currentHostname();
      final platform = _currentPlatformName();
      final payload = <String, dynamic>{
        'username': user.trim(),
        'password': password,
        'id': myId,
        'platform': platform,
        'deviceInfo': {
          'name': hostname,
          'os': platform,
          'username': '',
        },
        'allow_same_account_passwordless': allowSameAccountPasswordless.value,
      };
      // 严禁在账号登录/注册请求中携带本机验证密码
      final resp = await http.post(
        Uri.parse('$baseUrl$path'),
        headers: {'Content-Type': 'application/json'},
        body: jsonEncode(payload),
      );
      final body = _decodeJsonMap(resp);
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        return (body['error'] ?? '请求失败 (HTTP ${resp.statusCode})').toString();
      }
      final token = (body['access_token'] ?? '').toString();
      if (token.isEmpty) {
        return '服务端未返回有效登录凭证';
      }
      final userObj = (body['user'] is Map<String, dynamic>)
          ? body['user'] as Map<String, dynamic>
          : <String, dynamic>{'name': user.trim(), 'display_name': user.trim()};
      await bind.mainSetLocalOption(key: 'uu-account-token', value: token);
      await bind.mainSetLocalOption(key: 'access_token', value: token);
      await bind.mainSetLocalOption(
          key: 'user_info', value: jsonEncode(userObj));
      username.value = (userObj['name'] ?? user.trim()).toString();
      displayName.value =
          (userObj['display_name'] ?? username.value).toString();
      gFFI.userModel.userName.value = username.value;
      gFFI.userModel.displayName.value = displayName.value;
      errorMessage.value = '';
      await refreshDevices();
      return null;
    } catch (e) {
      debugPrint('AccountSyncModel auth failed: $e');
      return '无法连接账号同步服务，请检查服务器地址与端口 (21114)';
    }
  }

  Future<String?> changePassword(String oldPassword, String newPassword) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置账号服务地址';
    try {
      final resp = await http.post(
        Uri.parse('$baseUrl/api/account/password'),
        headers: {
          'Content-Type': 'application/json',
          'Authorization': 'Bearer $token',
        },
        body: jsonEncode({
          'old_password': oldPassword,
          'new_password': newPassword,
        }),
      );
      final body = _decodeJsonMap(resp);
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return '登录已过期，请重新登录';
      }
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        return (body['error'] ?? '请求失败 (HTTP ${resp.statusCode})').toString();
      }
      await _clearLocalSession();
      return null;
    } catch (e) {
      return '无法连接账号服务，请检查网络后重试';
    }
  }

  Future<void> logout() async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isNotEmpty && token.isNotEmpty) {
      try {
        await http.post(
          Uri.parse('$baseUrl/api/logout'),
          headers: {
            'Content-Type': 'application/json',
            'Authorization': 'Bearer $token',
          },
          body: '{}',
        );
      } catch (_) {}
    }
    await _clearLocalSession();
  }

  Future<void> _clearLocalSession() async {
    await bind.mainSetLocalOption(key: 'access_token', value: '');
    await bind.mainSetLocalOption(key: 'uu-account-token', value: '');
    await bind.mainSetLocalOption(key: 'user_info', value: '');
    username.value = '';
    displayName.value = '';
    devices.clear();
    errorMessage.value = '';
    gFFI.userModel.userName.value = '';
    gFFI.userModel.displayName.value = '';
  }

  Future<String?> refreshDevices() async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    syncing.value = true;
    try {
      final resp = await http.get(
        Uri.parse('$baseUrl/api/account/devices'),
        headers: {
          'Accept': 'application/json',
          'Authorization': 'Bearer $token',
        },
      );
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return '登录状态已过期，请重新登录';
      }
      final body = _decodeJsonMap(resp);
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        final msg = (body['error'] ?? '同步失败 (HTTP ${resp.statusCode})').toString();
        errorMessage.value = msg;
        return msg;
      }
      _applyDevicesFromBody(body);
      errorMessage.value = '';
      return null;
    } catch (e) {
      debugPrint('AccountSyncModel refreshDevices failed: $e');
      errorMessage.value = '同步设备列表失败';
      return '同步设备列表失败';
    } finally {
      syncing.value = false;
    }
  }

  Future<String?> syncCurrentDevice() async {
    final myId = normalizeUuPeerId(await bind.mainGetMyId());
    if (myId.isEmpty) {
      return await refreshDevices();
    }
    return await syncPeer(
      myId,
      deviceName: _currentHostname(),
      platform: _currentPlatformName(),
      hostname: _currentHostname(),
      allowSameAccountPasswordless: allowSameAccountPasswordless.value,
    );
  }

  Future<String?> syncPeer(
    String peerId, {
    String deviceName = '',
    String platform = '',
    String hostname = '',
    bool? allowSameAccountPasswordless,
  }) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final cleanId = normalizeUuPeerId(peerId);
    if (token.isEmpty || cleanId.isEmpty) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    syncing.value = true;
    try {
      // 严禁上传任何设备验证密码
      final resp = await http.post(
        Uri.parse('$baseUrl/api/account/devices/sync'),
        headers: {
          'Content-Type': 'application/json',
          'Authorization': 'Bearer $token',
        },
        body: jsonEncode({
          'id': cleanId,
          'device_name': deviceName,
          'platform': platform,
          'hostname': hostname,
          if (allowSameAccountPasswordless != null)
            'allow_same_account_passwordless': allowSameAccountPasswordless,
        }),
      );
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return '登录状态已过期，请重新登录';
      }
      final body = _decodeJsonMap(resp);
      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        _applyDevicesFromBody(body);
        errorMessage.value = '';
        return null;
      }
      final msg =
          (body['error'] ?? '同步失败 (HTTP ${resp.statusCode})').toString();
      errorMessage.value = msg;
      return msg;
    } catch (e) {
      debugPrint('AccountSyncModel syncPeer failed: $e');
      errorMessage.value = '同步设备信息失败';
      return '同步设备信息失败';
    } finally {
      syncing.value = false;
    }
  }

  Future<String?> renameDevice(String peerId, String newName) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final cleanId = normalizeUuPeerId(peerId);
    if (token.isEmpty || cleanId.isEmpty) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    try {
      final encoded = Uri.encodeComponent(cleanId);
      final resp = await http.put(
        Uri.parse('$baseUrl/api/account/devices/$encoded'),
        headers: {
          'Content-Type': 'application/json',
          'Authorization': 'Bearer $token',
        },
        body: jsonEncode({'device_name': newName.trim()}),
      );
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return '登录状态已过期';
      }
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        final body = _decodeJsonMap(resp);
        return (body['error'] ?? '重命名失败').toString();
      }
      await refreshDevices();
      return null;
    } catch (_) {
      return '重命名同步失败';
    }
  }

  Future<String?> deleteDevice(String peerId) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final cleanId = normalizeUuPeerId(peerId);
    if (token.isEmpty || cleanId.isEmpty) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    try {
      final encoded = Uri.encodeComponent(cleanId);
      final resp = await http.delete(
        Uri.parse('$baseUrl/api/account/devices/$encoded'),
        headers: {
          'Accept': 'application/json',
          'Authorization': 'Bearer $token',
        },
      );
      if (resp.statusCode == 401) {
        await _clearLocalSession();
        return '登录状态已过期';
      }
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        final body = _decodeJsonMap(resp);
        return (body['error'] ?? '移除设备失败').toString();
      }
      devices.removeWhere((d) => d.id == cleanId);
      return null;
    } catch (_) {
      return '移除设备失败';
    }
  }

  void _applyDevicesFromBody(Map<String, dynamic> body) {
    final rawList = body['devices'];
    if (rawList is! List) return;
    final parsed = <SyncedDevice>[];
    for (final item in rawList) {
      if (item is Map<String, dynamic>) {
        final dev = SyncedDevice.fromJson(item);
        if (dev.id.isNotEmpty) {
          parsed.add(dev);
        }
      }
    }
    if (!_sameDevices(parsed)) devices.value = parsed;
  }

  bool _sameDevices(List<SyncedDevice> parsed) {
    if (devices.length != parsed.length) return false;
    for (var i = 0; i < parsed.length; i++) {
      final a = devices[i];
      final b = parsed[i];
      if (a.id != b.id ||
          a.deviceName != b.deviceName ||
          a.platform != b.platform ||
          a.hostname != b.hostname ||
          a.username != b.username ||
          a.online != b.online ||
          a.allowSameAccountPasswordless != b.allowSameAccountPasswordless ||
          a.updatedAt != b.updatedAt) return false;
    }
    return true;
  }

  Map<String, dynamic> _decodeJsonMap(http.Response resp) {
    try {
      final text = decode_http_response(resp);
      if (text.trim().isEmpty) return {};
      final decoded = jsonDecode(text);
      return decoded is Map<String, dynamic> ? decoded : {};
    } catch (_) {
      return {};
    }
  }
}
