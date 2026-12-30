import 'dart:async';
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

/// 契约 1：统一推导账号 API Base URL（纯函数）。
/// 优先使用原始 api-server（补全 http:// scheme，保留显式 scheme 与端口）；
/// 否则从 custom-rendezvous-server 解析 host，端口按 p-2（默认 21114）推导；
/// 两者皆空时返回 ''，绝不回退到官方 admin.rustdesk.com。
String resolveUuAccountApiBase(String apiServerOption, String customRendezvousOption) {
  var api = apiServerOption.trim();
  while (api.endsWith('/') && !api.endsWith('://')) {
    api = api.substring(0, api.length - 1);
  }
  if (api.isNotEmpty) {
    final lower = api.toLowerCase();
    if (!lower.startsWith('http://') && !lower.startsWith('https://')) {
      api = 'http://$api';
    }
    return api;
  }

  final cr = customRendezvousOption.trim();
  if (cr.isEmpty) return '';
  final crLower = cr.toLowerCase();
  final scheme = crLower.startsWith('https://') ? 'https' : 'http';
  var rest = cr;
  if (crLower.startsWith('https://')) {
    rest = cr.substring('https://'.length);
  } else if (crLower.startsWith('http://')) {
    rest = cr.substring('http://'.length);
  }
  final slash = rest.indexOf('/');
  final authority = (slash >= 0 ? rest.substring(0, slash) : rest).trim();
  if (authority.isEmpty) return '';

  var host = '';
  int? p;
  bool isDigits(String s) => s.isNotEmpty && RegExp(r'^\d+$').hasMatch(s);

  if (authority.startsWith('[')) {
    final end = authority.indexOf(']');
    if (end < 0) {
      host = authority.substring(1);
    } else {
      host = authority.substring(1, end);
      if (end + 1 < authority.length && authority[end + 1] == ':') {
        final portPart = authority.substring(end + 2);
        if (isDigits(portPart)) p = int.tryParse(portPart);
      }
    }
  } else {
    final firstColon = authority.indexOf(':');
    if (firstColon >= 0 && firstColon == authority.lastIndexOf(':')) {
      host = authority.substring(0, firstColon);
      final portPart = authority.substring(firstColon + 1);
      if (isDigits(portPart)) p = int.tryParse(portPart);
    } else {
      host = authority;
    }
  }

  if (host.isEmpty) return '';
  final port = (p != null && p > 2) ? p - 2 : 21114;
  final hostOut = host.contains(':') ? '[$host]' : host;
  return '$scheme://$hostOut:$port';
}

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
  final WeakReference<FFI> parent;
  final RxString username = ''.obs;
  final RxString displayName = ''.obs;
  final RxBool syncing = false.obs;
  final RxString errorMessage = ''.obs;
  final RxBool allowSameAccountPasswordless = false.obs;
  final RxList<SyncedDevice> devices = <SyncedDevice>[].obs;

  int _gen = 0;
  int _passwordlessSeq = 0;
  bool _clearedEmptyToken = false;
  DateTime? _lastServiceTokenSyncAt;

  static const Duration _serviceTokenSyncInterval = Duration(minutes: 3);

  Future<void> _syncTokenToService(String token, {bool force = false}) async {
    if (token.isEmpty) return;
    final now = DateTime.now();
    if (!force &&
        _lastServiceTokenSyncAt != null &&
        now.difference(_lastServiceTokenSyncAt!) < _serviceTokenSyncInterval) {
      return;
    }
    try {
      await bind.mainSetLocalOption(key: 'access_token', value: token);
      _lastServiceTokenSyncAt = now;
    } catch (_) {}
  }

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
    // mainGetOption 对应 Rust get_option，直接返回未加工原始配置（不走 get_api_server 兜底）。
    final apiOption = await bind.mainGetOption(key: 'api-server');
    final rendezvousOption =
        await bind.mainGetOption(key: 'custom-rendezvous-server');
    return resolveUuAccountApiBase(apiOption, rendezvousOption);
  }

  bool _isSessionCurrent(int gen, String token) {
    return gen == _gen &&
        token.isNotEmpty &&
        bind.mainGetLocalOption(key: 'access_token').trim() == token;
  }

  /// UserModel.reset() 联动入口：只清理本模型自身状态并递增代次，不再回调 UserModel，避免循环调用。
  void onUserModelReset() {
    _gen++;
    _lastServiceTokenSyncAt = null;
    _passwordlessSeq++;
    username.value = '';
    displayName.value = '';
    errorMessage.value = '';
    syncing.value = false;
    if (devices.isNotEmpty) devices.clear();
  }

  Future<void> restoreSession() async {
    final gen = _gen;
    final savedAllow = (await bind.mainGetOption(
            key: kOptionAllowSameAccountPasswordless))
        .trim();
    if (gen != _gen) return;
    allowSameAccountPasswordless.value = savedAllow == 'Y';
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) {
      username.value = '';
      displayName.value = '';
      errorMessage.value = '';
      if (devices.isNotEmpty) devices.clear();
      // 本地 token 为空时向本地/服务侧写一次空 token 清理残留（含 IPC 推送），并清掉不一致的 uu-account-token。
      if (!_clearedEmptyToken ||
          bind.mainGetLocalOption(key: 'uu-account-token').trim().isNotEmpty) {
        await bind.mainSetLocalOption(key: 'access_token', value: '');
        await bind.mainSetLocalOption(key: 'uu-account-token', value: '');
        _clearedEmptyToken = true;
      }
      if (bind.mainGetLocalOption(key: 'user_info').trim().isNotEmpty) {
        await bind.mainSetLocalOption(key: 'user_info', value: '');
      }
      return;
    }
    _clearedEmptyToken = false;
    final rawInfo = bind.mainGetLocalOption(key: 'user_info').trim();
    if (rawInfo.isNotEmpty) {
      try {
        final info = jsonDecode(rawInfo) as Map<String, dynamic>;
        username.value = (info['name'] ?? '').toString();
        displayName.value = (info['display_name'] ?? username.value).toString();
      } catch (_) {}
    }
    // 非空 token 在每次 restoreSession 幂等回灌一次，经 IPC 推给仅内存保存 token 的服务进程。
    await _syncTokenToService(token, force: true);
    await bind.mainSetLocalOption(key: 'uu-account-token', value: token);
    if (isLoggedIn &&
        gen == _gen &&
        bind.mainGetLocalOption(key: 'access_token').trim() == token) {
      final ffi = parent.target;
      if (ffi != null) {
        ffi.userModel.userName.value = username.value;
        ffi.userModel.displayName.value = displayName.value;
      }
      await syncCurrentDevice();
    }
  }

  Future<String?> setAllowSameAccountPasswordless(bool enabled) async {
    final seq = ++_passwordlessSeq;
    if (!isLoggedIn) {
      allowSameAccountPasswordless.value = enabled;
      await bind.mainSetOption(
        key: kOptionAllowSameAccountPasswordless,
        value: enabled ? 'Y' : 'N',
      );
      return null;
    }
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    if (seq != _passwordlessSeq || !_isSessionCurrent(gen, token)) return null;
    final myId = normalizeUuPeerId(await bind.mainGetMyId());
    // 先上传服务端，2xx 成功且未被后续切换/新会话覆盖后再提交本地 option 与 Rx。
    final err = await syncPeer(
      myId,
      deviceName: _currentHostname(),
      platform: _currentPlatformName(),
      hostname: _currentHostname(),
      allowSameAccountPasswordless: enabled,
    );
    if (seq != _passwordlessSeq) return null;
    if (err != null) return err;
    if (!_isSessionCurrent(gen, token)) return null;
    allowSameAccountPasswordless.value = enabled;
    await bind.mainSetOption(
      key: kOptionAllowSameAccountPasswordless,
      value: enabled ? 'Y' : 'N',
    );
    return null;
  }

  Future<String?> requestSameAccountTicket(String targetPeerId) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    final gen = _gen;
    final cleanTarget = normalizeUuPeerId(targetPeerId);
    if (token.isEmpty || !isValidUuPeerId(cleanTarget)) return null;
    final myId = normalizeUuPeerId(await bind.mainGetMyId());
    if (myId.isNotEmpty && cleanTarget == myId) return null;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty || !_isSessionCurrent(gen, token)) return null;
    for (var attempt = 0; attempt < 2; attempt++) {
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
          if (_isSessionCurrent(gen, token)) {
            await _clearLocalSession();
          }
          return null;
        }
        if (!_isSessionCurrent(gen, token)) return null;
        if (resp.statusCode >= 200 && resp.statusCode < 300) {
          final body = _decodeJsonMap(resp);
          final ticket = (body['ticket'] ?? '').toString().trim();
          if (ticket.isNotEmpty) return ticket;
          return null;
        }
        final errBody = _decodeJsonMap(resp);
        final errMsg = (errBody['error'] ?? '').toString().trim();
        debugPrint(
          'AccountSyncModel requestSameAccountTicket rejected: HTTP ${resp.statusCode}'
          '${errMsg.isNotEmpty ? ' ($errMsg)' : ''}',
        );
        if (resp.statusCode < 500 || attempt > 0) {
          return null;
        }
      } catch (e) {
        debugPrint('AccountSyncModel requestSameAccountTicket attempt ${attempt + 1} failed: $e');
        if (attempt > 0) return null;
      }
      if (!_isSessionCurrent(gen, token)) return null;
      await Future.delayed(const Duration(milliseconds: 300));
    }
    return null;
  }

  Future<void> connectToDevice(BuildContext context, String peerId) async {
    final cleanId = normalizeUuPeerId(peerId);
    if (cleanId.isEmpty) return;
    var myId = normalizeUuPeerId(gFFI.serverModel.serverId.text);
    if (myId.isEmpty) {
      try {
        myId = normalizeUuPeerId(await bind.mainGetMyId());
      } catch (_) {}
    }
    if (isUuSelfOrLoopbackTarget(peerId, myId)) {
      showToast('不能远程连接本机');
      return;
    }
    await connect(context, peerId.trim());
  }

  Future<String?> login(String user, String password) async {
    return _authenticate('/api/login', user, password);
  }

  Future<String?> _authenticate(
      String path, String user, String password) async {
    final gen = ++_gen;
    final baseUrl = await resolveApiBaseUrl();
    if (gen != _gen) return '登录已取消';
    if (baseUrl.isEmpty) {
      return '请先配置 ID/中继服务器后再登录账号';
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
      final resp = await http
          .post(
            Uri.parse('$baseUrl$path'),
            headers: {'Content-Type': 'application/json'},
            body: jsonEncode(payload),
          )
          .timeout(const Duration(seconds: 15));
      if (gen != _gen) return '登录已超时或已被新的操作取消';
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
      if (gen != _gen) return '登录已取消';
      username.value = (userObj['name'] ?? user.trim()).toString();
      displayName.value =
          (userObj['display_name'] ?? username.value).toString();
      _clearedEmptyToken = false;
      final ffi = parent.target;
      if (ffi != null) {
        ffi.userModel.userName.value = username.value;
        ffi.userModel.displayName.value = displayName.value;
      }
      errorMessage.value = '';
      await refreshDevices();
      return gen == _gen ? null : '登录已取消';
    } on TimeoutException {
      return '登录请求超时，请检查服务器地址与网络后重试';
    } catch (e) {
      debugPrint('AccountSyncModel auth failed: $e');
      return '无法连接账号同步服务，请检查服务器地址与端口 (21114)';
    }
  }

  Future<String?> changePassword(String oldPassword, String newPassword) async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置账号服务地址';
    if (!_isSessionCurrent(gen, token)) return '登录状态已变更，请重新操作';
    try {
      final resp = await http
          .post(
            Uri.parse('$baseUrl/api/account/password'),
            headers: {
              'Content-Type': 'application/json',
              'Authorization': 'Bearer $token',
            },
            body: jsonEncode({
              'old_password': oldPassword,
              'new_password': newPassword,
            }),
          )
          .timeout(const Duration(seconds: 15));
      if (resp.statusCode == 401) {
        if (_isSessionCurrent(gen, token)) {
          await _clearLocalSession();
          return '登录已过期，请重新登录';
        }
        return '登录状态已变更，请重新操作';
      }
      if (!_isSessionCurrent(gen, token)) return '当前会话已变更，请重新登录';
      final body = _decodeJsonMap(resp);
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
    var myId = '';
    try {
      myId = normalizeUuPeerId(await bind.mainGetMyId());
    } catch (_) {}
    final baseUrl = await resolveApiBaseUrl();
    // 先递增代次并清理本地会话，防止慢登出响应覆盖期间完成的新登录。
    await _clearLocalSession();
    if (baseUrl.isNotEmpty && token.isNotEmpty) {
      try {
        await http
            .post(
              Uri.parse('$baseUrl/api/logout'),
              headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer $token',
              },
              body: myId.isNotEmpty ? jsonEncode({'peer_id': myId}) : '{}',
            )
            .timeout(const Duration(seconds: 5));
      } catch (_) {}
    }
  }

  Future<void> _clearLocalSession() async {
    final gen = ++_gen;
    _passwordlessSeq++;
    username.value = '';
    displayName.value = '';
    devices.clear();
    errorMessage.value = '';
    syncing.value = false;
    await bind.mainSetLocalOption(key: 'access_token', value: '');
    await bind.mainSetLocalOption(key: 'uu-account-token', value: '');
    await bind.mainSetLocalOption(key: 'user_info', value: '');
    _clearedEmptyToken = true;
    _lastServiceTokenSyncAt = null;
    if (gen != _gen) return;
    final ffi = parent.target;
    if (ffi != null) {
      ffi.userModel.userName.value = '';
      ffi.userModel.displayName.value = '';
      ffi.userModel.avatar.value = '';
    }
  }

  Future<String?> refreshDevices() async {
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    if (!_isSessionCurrent(gen, token)) return null;
    // 按节流间隔幂等同步当前 token 到后台服务进程，防止 Windows 服务重启后内存中 token 丢失，同时避免每 20s 轮询频繁写盘/发 IPC。
    await _syncTokenToService(token);
    syncing.value = true;
    try {
      final resp = await http
          .get(
            Uri.parse('$baseUrl/api/account/devices'),
            headers: {
              'Accept': 'application/json',
              'Authorization': 'Bearer $token',
            },
          )
          .timeout(const Duration(seconds: 8));
      if (resp.statusCode == 401) {
        if (_isSessionCurrent(gen, token)) {
          await _clearLocalSession();
          return '登录状态已过期，请重新登录';
        }
        return null;
      }
      if (!_isSessionCurrent(gen, token)) return null;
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
      if (!_isSessionCurrent(gen, token)) return null;
      debugPrint('AccountSyncModel refreshDevices failed: $e');
      errorMessage.value = '同步设备列表失败';
      return '同步设备列表失败';
    } finally {
      if (gen == _gen) syncing.value = false;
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
    final cleanId = normalizeUuPeerId(peerId);
    if (!isValidUuPeerId(cleanId)) return '无效的设备 ID';
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final pwSeq = _passwordlessSeq;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    if (!_isSessionCurrent(gen, token)) return null;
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
        if (_isSessionCurrent(gen, token)) {
          await _clearLocalSession();
          return '登录状态已过期，请重新登录';
        }
        return null;
      }
      if (!_isSessionCurrent(gen, token)) return null;
      final body = _decodeJsonMap(resp);
      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        if (allowSameAccountPasswordless == null || pwSeq == _passwordlessSeq) {
          _applyDevicesFromBody(body);
        }
        errorMessage.value = '';
        return null;
      }
      final msg =
          (body['error'] ?? '同步失败 (HTTP ${resp.statusCode})').toString();
      errorMessage.value = msg;
      return msg;
    } catch (e) {
      if (!_isSessionCurrent(gen, token)) return null;
      debugPrint('AccountSyncModel syncPeer failed: $e');
      errorMessage.value = '同步设备信息失败';
      return '同步设备信息失败';
    } finally {
      if (gen == _gen) syncing.value = false;
    }
  }

  Future<String?> renameDevice(String peerId, String newName) async {
    final cleanId = normalizeUuPeerId(peerId);
    if (!isValidUuPeerId(cleanId)) return '无效的设备 ID';
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    if (!_isSessionCurrent(gen, token)) return null;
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
        if (_isSessionCurrent(gen, token)) {
          await _clearLocalSession();
          return '登录状态已过期';
        }
        return null;
      }
      if (!_isSessionCurrent(gen, token)) return null;
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        final body = _decodeJsonMap(resp);
        return (body['error'] ?? '重命名失败').toString();
      }
      await refreshDevices();
      return _isSessionCurrent(gen, token) ? null : '登录状态已变更';
    } catch (_) {
      if (!_isSessionCurrent(gen, token)) return null;
      return '重命名同步失败';
    }
  }

  Future<String?> deleteDevice(String peerId) async {
    final cleanId = normalizeUuPeerId(peerId);
    if (!isValidUuPeerId(cleanId)) return '无效的设备 ID';
    final token = bind.mainGetLocalOption(key: 'access_token').trim();
    if (token.isEmpty) return '请先登录账号';
    final gen = _gen;
    final baseUrl = await resolveApiBaseUrl();
    if (baseUrl.isEmpty) return '未配置自建服务地址';
    if (!_isSessionCurrent(gen, token)) return null;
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
        if (_isSessionCurrent(gen, token)) {
          await _clearLocalSession();
          return '登录状态已过期';
        }
        return null;
      }
      if (!_isSessionCurrent(gen, token)) return null;
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        final body = _decodeJsonMap(resp);
        return (body['error'] ?? '移除设备失败').toString();
      }
      devices.removeWhere((d) => d.id == cleanId);
      return null;
    } catch (_) {
      if (!_isSessionCurrent(gen, token)) return null;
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
