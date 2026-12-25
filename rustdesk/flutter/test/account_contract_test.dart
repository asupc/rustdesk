import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/consts.dart';
import 'package:flutter_hbb/desktop/widgets/uu_desktop_home.dart';
import 'package:flutter_hbb/desktop/widgets/uu_design.dart';
import 'package:flutter_hbb/generated_bridge.dart';
import 'package:flutter_hbb/models/account_sync_model.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:flutter_test/flutter_test.dart';

class _Req {
  final String url;
  final String method;
  final String path;
  final Map<String, dynamic>? body;

  _Req({required this.url, required this.method, required this.body})
      : path = Uri.parse(url).path;
}

typedef _HttpHandler = FutureOr<Map<String, dynamic>> Function(_Req req);

class _Binding extends Fake implements RustdeskImpl {
  final options = <String, String>{};
  final syncOptions = <String, String>{};
  final requests = <_Req>[];
  final localWrites = <MapEntry<String, String>>[];
  final completedByUrl = <String, List<Map<String, dynamic>>>{};
  final handleRelayIds = <String>[];

  String apiServer = 'https://admin.rustdesk.com';
  String myId = '123456789';
  _HttpHandler? onRequest;

  Map<String, dynamic> jsonResp(int status, Map<String, dynamic> data) =>
      {'body': jsonEncode(data), 'headers': {}, 'status_code': status};

  Map<String, dynamic> defaultHandler(_Req req) {
    final p = req.path;
    if (p == '/api/login') {
      final name = (req.body?['username'] ?? 'user').toString();
      return jsonResp(200, {
        'access_token': 'token-$name',
        'user': {'name': name, 'display_name': name},
      });
    }
    if (p == '/api/logout') return jsonResp(200, {'status': 'ok'});
    if (p == '/api/currentUser') {
      return jsonResp(200, {'name': 'user', 'display_name': 'user'});
    }
    if (p == '/api/account/password') return jsonResp(200, {'ok': true});
    if (p == '/api/account/same-account-ticket') {
      return jsonResp(200, {'ticket': 'fresh-jwt-ticket', 'expires_in': 60});
    }
    if (p == '/api/account/devices/sync' || p == '/api/account/devices') {
      return jsonResp(200, {
        'devices': [
          {
            'id': myId,
            'device_name': 'This PC',
            'platform': 'Windows',
            'online': true,
            'allow_same_account_passwordless':
                req.body?['allow_same_account_passwordless'] == true,
          }
        ]
      });
    }
    return jsonResp(200, {'status': 'ok'});
  }

  @override
  Future<void> mainHttpRequest(
      {required String url,
      required String method,
      String? body,
      required String header,
      dynamic hint}) async {
    final req = _Req(
      url: url,
      method: method,
      body: body == null ? null : jsonDecode(body) as Map<String, dynamic>?,
    );
    requests.add(req);
    final res = await Future.sync(() => (onRequest ?? defaultHandler)(req));
    completedByUrl.putIfAbsent(url, () => []).add(res);
  }

  @override
  Future<String?> mainGetHttpStatus(
      {required String url, dynamic hint}) async {
    final list = completedByUrl[url];
    if (list == null || list.isEmpty) return ' ';
    return jsonEncode(list.removeAt(0));
  }

  @override
  String translate(
          {required String name, required String locale, dynamic hint}) =>
      name;

  @override
  String mainGetBuildinOption({required String key, dynamic hint}) => '';

  @override
  String mainGetLocalOption({required String key, dynamic hint}) =>
      key == kOptionEnableFlutterHttpOnRust ? 'Y' : (options[key] ?? '');

  @override
  Future<void> mainSetLocalOption(
      {required String key, required String value, dynamic hint}) async {
    options[key] = value;
    localWrites.add(MapEntry(key, value));
  }

  @override
  Future<String> mainGetOption({required String key, dynamic hint}) async =>
      syncOptions[key] ?? '';

  @override
  String mainGetOptionSync({required String key, dynamic hint}) =>
      syncOptions[key] ?? '';

  @override
  Future<void> mainSetOption(
      {required String key, required String value, dynamic hint}) async {
    syncOptions[key] = value;
  }

  @override
  Future<String> mainGetApiServer({dynamic hint}) async =>
      (syncOptions['api-server']?.isNotEmpty ?? false)
          ? syncOptions['api-server']!
          : apiServer;

  @override
  Future<String> mainGetMyId({dynamic hint}) async => myId;

  @override
  Future<String> mainGetUuid({dynamic hint}) async => 'uuid-1';

  @override
  Future<String> mainHandleRelayId(
      {required String id, dynamic hint}) async {
    handleRelayIds.add(id);
    return id;
  }

  @override
  bool isDisableAb({dynamic hint}) => true;

  @override
  bool isDisableGroupPanel({dynamic hint}) => true;

  @override
  bool isDisableAccount({dynamic hint}) => false;

  @override
  bool isOutgoingOnly({dynamic hint}) => false;

  @override
  bool isDisableSettings({dynamic hint}) => false;

  @override
  bool isDisableInstallation({dynamic hint}) => false;

  @override
  bool mainIsInstalled({dynamic hint}) => true;

  @override
  bool mainIsInstalledLowerVersion({dynamic hint}) => false;

  @override
  bool mainIsInstalledDaemon({required bool prompt, dynamic hint}) => true;

  @override
  String getLocalFlutterOption({required String k, dynamic hint}) => '';

  @override
  String mainGetUserDefaultOption({required String key, dynamic hint}) =>
      syncOptions['default:$key'] ?? '';

  @override
  Future<void> mainSetUserDefaultOption(
      {required String key, required String value, dynamic hint}) async {
    syncOptions['default:$key'] = value;
  }

  @override
  bool mainIsOptionFixed({required String key, dynamic hint}) => false;

  @override
  Future<void> mainClearAb({dynamic hint}) async {}

  @override
  Future<void> mainClearGroup({dynamic hint}) async {}
}

void main() {
  final binding = _Binding();

  setUpAll(() async {
    isTest = true;
    platformFFI.setBindingForTesting(binding);
    await initGlobalFFI();
  });

  setUp(() async {
    binding.options.clear();
    binding.syncOptions.clear();
    binding.requests.clear();
    binding.localWrites.clear();
    binding.completedByUrl.clear();
    binding.handleRelayIds.clear();
    binding.apiServer = 'https://admin.rustdesk.com';
    binding.myId = '123456789';
    binding.onRequest = null;
    binding.syncOptions['api-server'] = 'https://example.com';
    await gFFI.userModel.reset();
    gFFI.accountSyncModel.allowSameAccountPasswordless.value = false;
    gFFI.accountSyncModel.syncing.value = false;
    gFFI.serverModel.serverId.text = '123 456 789';
  });

  group('M1 契约 1 API base URL 推导', () {
    test('resolveUuAccountApiBase covers explicit api-server and custom-rendezvous branches', () {
      final cases = <List<String>, String>{
        // 显式 api-server 优先、保留显式 scheme 和端口（含 :21114），补 http://
        ['https://api.example.com:21114/', 'nas.example.com:22116']:
            'https://api.example.com:21114',
        [' https://api.example.com:21114/// ', '']:
            'https://api.example.com:21114',
        ['api.example.com:21114/', 'nas.example.com:22116']:
            'http://api.example.com:21114',
        ['api.example.com:21114/', '']: 'http://api.example.com:21114',
        // 两配置皆空或全空白 -> ''
        ['', '']: '',
        ['   ', '   ']: '',
        // custom-rendezvous 域名默认端口与端口 p-2
        ['', 'nas.example.com']: 'http://nas.example.com:21114',
        ['', 'nas.example.com:21116']: 'http://nas.example.com:21114',
        ['', 'nas.example.com:22116']: 'http://nas.example.com:22114',
        ['', 'https://nas.example.com:22116']: 'https://nas.example.com:22114',
        ['', 'http://nas.example.com:22116/some/path?x=1']:
            'http://nas.example.com:22114',
        ['', ' https://  nas.example.com:22116 /path ']:
            'https://nas.example.com:22114',
        // 端口 <= 2 或非纯数字 -> 21114
        ['', 'nas.example.com:2']: 'http://nas.example.com:21114',
        ['', 'nas.example.com:1']: 'http://nas.example.com:21114',
        ['', 'nas.example.com:abc']: 'http://nas.example.com:21114',
        ['', 'nas.example.com:']: 'http://nas.example.com:21114',
        // IPv6：带括号带端口、带括号无端口、裸 IPv6、端口非数字
        ['', 'https://[2001:db8::1]:22116']: 'https://[2001:db8::1]:22114',
        ['', '[2001:db8::1]:21116']: 'http://[2001:db8::1]:21114',
        ['', '[2001:db8::1]']: 'http://[2001:db8::1]:21114',
        ['', '::1']: 'http://[::1]:21114',
        ['', '2001:db8::1']: 'http://[2001:db8::1]:21114',
        ['', 'https://[2001:db8::1]:abc']: 'https://[2001:db8::1]:21114',
        // host 为空 -> ''
        ['', 'http://:21116']: '',
        ['', 'http://']: '',
        ['', 'https://']: '',
      };
      cases.forEach((input, expected) {
        expect(
          resolveUuAccountApiBase(input[0], input[1]),
          expected,
          reason: 'api=${input[0]}, cr=${input[1]}',
        );
      });
    });

    test('empty config never falls back to mainGetApiServer admin.rustdesk.com and sends zero HTTP',
        () async {
      binding.syncOptions.clear();
      binding.apiServer = 'https://admin.rustdesk.com';
      final model = gFFI.accountSyncModel;
      expect(await model.resolveApiBaseUrl(), '');

      expect(await model.login('alice', 'secret123'), isNotNull);
      expect(await model.changePassword('old', 'newpass'), isNotNull);
      expect(await model.refreshDevices(), isNotNull);
      expect(await model.syncCurrentDevice(), isNotNull);
      expect(await model.syncPeer('987654321'), isNotNull);
      expect(await model.renameDevice('987654321', 'x'), isNotNull);
      expect(await model.deleteDevice('987654321'), isNotNull);
      expect(await model.requestSameAccountTicket('987654321'), isNull);
      model.username.value = 'alice';
      expect(await model.setAllowSameAccountPasswordless(true), isNotNull);
      await model.logout();

      expect(binding.requests, isEmpty,
          reason: '未配置服务器时绝不允许发出任何账号 HTTP 请求');
    });

    test('derives custom-rendezvous port-2 and explicit api-server port for login', () async {
      binding.syncOptions.clear();
      binding.syncOptions['custom-rendezvous-server'] = 'nas.example.com:22116';
      final model = gFFI.accountSyncModel;
      expect(await model.login('alice', 'secret123'), isNull);
      expect(binding.requests.first.url,
          'http://nas.example.com:22114/api/login');
      expect(model.username.value, 'alice');

      binding.syncOptions['api-server'] = 'https://api.example.com:21114';
      binding.requests.clear();
      expect(await model.refreshDevices(), isNull);
      expect(binding.requests.single.url,
          'https://api.example.com:21114/api/account/devices');
    });
  });

  group('M4/M9 peer_id 规范化与自连拦截', () {
    test('normalizeUuPeerId and isValidUuPeerId follow contract 2', () {
      expect(normalizeUuPeerId(' 123 456 '), '123456');
      expect(normalizeUuPeerId('123456@myserver'), '123456');
      expect(normalizeUuPeerId('123456@myserver/r'), '123456');
      expect(normalizeUuPeerId('123456/R'), '123456');
      expect(normalizeUuPeerId(r'123456\r'), '123456');
      expect(normalizeUuPeerId(r'123456\R'), '123456');
      expect(normalizeUuPeerId('abc\t123@host'), 'abc123');

      expect(isValidUuPeerId('123456'), isTrue);
      expect(isValidUuPeerId('aB12 34'), isTrue);
      expect(isValidUuPeerId('a' * 64), isTrue);
      expect(isValidUuPeerId('a' * 65), isFalse);
      expect(isValidUuPeerId(''), isFalse);
      expect(isValidUuPeerId('127.0.0.1'), isFalse);
      expect(isValidUuPeerId('host:123'), isFalse);
    });

    testWidgets('connect() blocks self suffix variants and loopback targets',
        (tester) async {
      await tester.pumpWidget(const MaterialApp(home: Scaffold()));
      final context = tester.element(find.byType(Scaffold));
      gFFI.serverModel.serverId.text = '123 456 789';
      for (final target in [
        '123 456 789',
        '123456789@myserver',
        '123456789/r',
        r'123456789\r',
        '123456789/R',
        '127.0.0.1',
        'LOCALHOST',
        '::1',
        '[::1]',
      ]) {
        binding.handleRelayIds.clear();
        await connect(context, target);
        expect(binding.handleRelayIds, isEmpty,
            reason: '$target 不应进入后续连接流程');
      }
      expect(
          isUuSelfOrLoopbackTarget('123456789@myserver', '123456789'), isTrue);
    });

    testWidgets('connect() allows non-self remote ID past self-check',
        (tester) async {
      await tester.pumpWidget(const MaterialApp(home: Scaffold()));
      final context = tester.element(find.byType(Scaffold));
      gFFI.serverModel.serverId.text = '123 456 789';
      binding.handleRelayIds.clear();
      // 非自连目标不应被前置拦截；后续桌面窗口插件在测试环境可能挂起，因此不 await 其完成
      connect(context, '987 654 321').catchError((Object _) {});
      await tester.pump();
      expect(binding.handleRelayIds, isNotEmpty);
    });

    test('sync/rename/delete normalize peer_id and reject invalid IDs without HTTP',
        () async {
      binding.options['access_token'] = 'tok';
      final model = gFFI.accountSyncModel;

      expect(await model.syncPeer(' 987 654@myserver ', deviceName: 'D'), isNull);
      expect(binding.requests.single.path, '/api/account/devices/sync');
      expect(binding.requests.single.body!['id'], '987654');

      binding.requests.clear();
      expect(await model.renameDevice('987 654@myserver', 'New'), isNull);
      expect(binding.requests.first.path, '/api/account/devices/987654');
      expect(binding.requests.first.method, 'put');

      binding.requests.clear();
      expect(await model.deleteDevice('987 654@myserver'), isNull);
      expect(binding.requests.single.path, '/api/account/devices/987654');
      expect(binding.requests.single.method, 'delete');

      binding.requests.clear();
      expect(await model.syncPeer('127.0.0.1'), isNotNull);
      expect(await model.renameDevice('127.0.0.1', 'X'), isNotNull);
      expect(await model.deleteDevice('192.168.1.1:21118'), isNotNull);
      expect(binding.requests, isEmpty);

      expect(await model.requestSameAccountTicket('987 654@myserver/r'),
          'fresh-jwt-ticket');
      expect(binding.requests.single.body!['target_peer_id'], '987654');
    });
  });

  group('M3 状态联动、代次与 token 快照保护', () {
    test('userModel.reset clears AccountSyncModel session and uu-account-token without recursion',
        () async {
      final model = gFFI.accountSyncModel;
      expect(await model.login('alice', 'secret123'), isNull);
      expect(model.username.value, 'alice');
      expect(model.devices, isNotEmpty);
      expect(binding.options['uu-account-token'], 'token-alice');
      expect(binding.options['access_token'], 'token-alice');

      await gFFI.userModel.reset(resetOther: true);
      expect(model.username.value, isEmpty);
      expect(model.displayName.value, isEmpty);
      expect(model.devices, isEmpty);
      expect(model.isLoggedIn, isFalse);
      expect(gFFI.userModel.userName.value, isEmpty);
      expect(binding.options['access_token'], isEmpty);
      expect(binding.options['uu-account-token'], isEmpty);
      expect(binding.options['user_info'], isEmpty);
    });

    test('late 401 from old account A does not clear newly logged-in account B',
        () async {
      final model = gFFI.accountSyncModel;
      expect(await model.login('alice', 'secret123'), isNull);
      expect(model.username.value, 'alice');

      final stale401Comp = Completer<Map<String, dynamic>>();
      var getCount = 0;
      binding.onRequest = (req) {
        if (req.path == '/api/account/devices' && req.method == 'get') {
          getCount++;
          if (getCount == 1) return stale401Comp.future;
        }
        return binding.defaultHandler(req);
      };

      final staleRefresh = model.refreshDevices();
      await Future<void>.delayed(Duration.zero);
      // 用户登出 A 并登录 B（B 的 login 与 refreshDevices 正常完成）
      await model.logout();
      expect(await model.login('bob', 'secret456'), isNull);
      expect(model.username.value, 'bob');
      expect(binding.options['access_token'], 'token-bob');

      // A 的旧 GET devices 现在迟到返回 401
      stale401Comp.complete(binding.jsonResp(401, {'error': 'token revoked'}));
      await staleRefresh;

      expect(binding.options['access_token'], 'token-bob');
      expect(model.username.value, 'bob');
      expect(gFFI.userModel.userName.value, 'bob');
      expect(model.isLoggedIn, isTrue);
      expect(model.devices, isNotEmpty);
    });

    test('late login response after logout does not resurrect session', () async {
      final model = gFFI.accountSyncModel;
      final loginCompleter = Completer<Map<String, dynamic>>();
      binding.onRequest = (req) {
        if (req.path == '/api/login') return loginCompleter.future;
        return binding.defaultHandler(req);
      };
      final loginFuture = model.login('alice', 'secret123');
      await Future<void>.delayed(Duration.zero);
      await model.logout();
      loginCompleter.complete(binding.jsonResp(200, {
        'access_token': 'late-token',
        'user': {'name': 'alice'}
      }));
      final err = await loginFuture;
      expect(err, isNotNull);
      expect(binding.options['access_token'], isEmpty);
      expect(model.username.value, isEmpty);
      expect(model.isLoggedIn, isFalse);
    });

    testWidgets('UserModel.logOut skips reset when access_token changed during logout',
        (tester) async {
      await tester.pumpWidget(MaterialApp(
        navigatorKey: globalKey,
        home: const Scaffold(),
      ));
      addTearDown(gFFI.dialogManager.dismissAll);
      binding.options['access_token'] = 'tok-A';
      gFFI.userModel.userName.value = 'alice';
      final logoutCompleter = Completer<Map<String, dynamic>>();
      binding.onRequest = (req) {
        if (req.path == '/api/logout') return logoutCompleter.future;
        return binding.defaultHandler(req);
      };
      final fut = gFFI.userModel.logOut();
      await tester.pump();
      binding.options['access_token'] = 'tok-B';
      logoutCompleter.complete(binding.jsonResp(200, {'status': 'ok'}));
      await tester.pump();
      await fut;

      expect(binding.options['access_token'], 'tok-B');
      gFFI.dialogManager.dismissAll();
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpAndSettle();
    });

    test('UserModel.refreshCurrentUser late 401 does not clear changed token',
        () async {
      binding.options['access_token'] = 'tok-A';
      final comp = Completer<Map<String, dynamic>>();
      binding.onRequest = (req) {
        if (req.path == '/api/currentUser') return comp.future;
        return binding.defaultHandler(req);
      };
      gFFI.userModel.refreshCurrentUser();
      await Future<void>.delayed(Duration.zero);
      binding.options['access_token'] = 'tok-B';
      comp.complete(binding.jsonResp(401, {'error': 'unauthorized'}));
      await Future<void>.delayed(const Duration(milliseconds: 100));
      expect(binding.options['access_token'], 'tok-B');
    });

    testWidgets('setServerConfig awaits userModel.logOut when api server changes',
        (tester) async {
      await tester.pumpWidget(MaterialApp(
        navigatorKey: globalKey,
        home: const Scaffold(),
      ));
      addTearDown(gFFI.dialogManager.dismissAll);
      binding.syncOptions['api-server'] = 'http://old.example.com:21114';
      binding.options['access_token'] = 'tok-old';
      gFFI.userModel.userName.value = 'alice';
      final logoutComp = Completer<Map<String, dynamic>>();
      binding.onRequest = (req) {
        if (req.path == '/api/logout' &&
            req.url.startsWith('http://old.example.com:21114')) {
          return logoutComp.future;
        }
        return binding.defaultHandler(req);
      };

      var done = false;
      final fut = setServerConfig(
        null,
        null,
        ServerConfig(
          idServer: 'new.example.com',
          apiServer: 'http://new.example.com:21114',
        ),
      ).then((v) {
        done = true;
        return v;
      });

      await tester.pump(const Duration(milliseconds: 50));
      expect(done, isFalse, reason: 'setServerConfig 必须 await logOut 完成后再返回');
      expect(binding.requests.any((r) => r.path == '/api/logout'), isTrue);

      logoutComp.complete(binding.jsonResp(200, {'status': 'ok'}));
      await tester.pump();
      expect(await fut, isTrue);
      expect(gFFI.userModel.userName.value, isEmpty);
      expect(binding.options['access_token'], isEmpty);
      gFFI.dialogManager.dismissAll();
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpAndSettle();
    });

    test('account methods return non-null failure and send no HTTP when token is empty',
        () async {
      final model = gFFI.accountSyncModel;
      expect(await model.refreshDevices(), isNotNull);
      expect(await model.syncCurrentDevice(), isNotNull);
      expect(await model.syncPeer('987654321'), isNotNull);
      expect(await model.renameDevice('987654321', 'n'), isNotNull);
      expect(await model.deleteDevice('987654321'), isNotNull);
      expect(binding.requests, isEmpty);
    });

    testWidgets('login times out and reports failure without writing token',
        (tester) async {
      binding.onRequest = (req) {
        if (req.path == '/api/login') {
          return Completer<Map<String, dynamic>>().future;
        }
        return binding.defaultHandler(req);
      };
      String? err;
      gFFI.accountSyncModel
          .login('alice', 'secret123')
          .then((v) => err = v);
      await tester.pump();
      await tester.pump(const Duration(seconds: 16));
      await tester.pump();
      expect(err, isNotNull);
      expect(binding.options['access_token'] ?? '', isEmpty);
    });

    testWidgets('auth dialog cannot be dismissed by barrier or Esc while busy',
        (tester) async {
      await tester.pumpWidget(MaterialApp(
        home: Builder(builder: (ctx) {
          return Scaffold(
            body: Center(
              child: ElevatedButton(
                onPressed: () => showUuAuthDialog(ctx),
                child: const Text('open'),
              ),
            ),
          );
        }),
      ));

      final loginComp = Completer<Map<String, dynamic>>();
      binding.onRequest = (req) {
        if (req.path == '/api/login') return loginComp.future;
        return binding.defaultHandler(req);
      };

      await tester.tap(find.text('open'));
      await tester.pumpAndSettle();
      expect(find.text('登录同步账号'), findsOneWidget);

      final fields = find.byType(TextField);
      await tester.enterText(fields.at(0), 'alice');
      await tester.enterText(fields.at(1), 'secret123');
      await tester.tap(find.text('登录并同步'));
      await tester.pump();

      // busy 时点击遮罩、按 Esc 均不得关闭弹窗
      await tester.tapAt(const Offset(5, 5));
      await tester.pump(const Duration(milliseconds: 200));
      await tester.sendKeyEvent(LogicalKeyboardKey.escape);
      await tester.pump(const Duration(milliseconds: 200));
      expect(find.text('登录同步账号'), findsOneWidget);

      loginComp.complete(binding.jsonResp(200, {
        'access_token': 'token-alice',
        'user': {'name': 'alice', 'display_name': 'Alice'}
      }));
      await tester.pumpAndSettle();
      expect(find.text('登录同步账号'), findsNothing);
      expect(gFFI.accountSyncModel.username.value, 'alice');

      // 非 busy 时 Esc 仍可正常关闭
      await tester.tap(find.text('open'));
      await tester.pumpAndSettle();
      expect(find.text('登录同步账号'), findsOneWidget);
      await tester.sendKeyEvent(LogicalKeyboardKey.escape);
      await tester.pumpAndSettle();
      expect(find.text('登录同步账号'), findsNothing);
    });
  });

  group('H4 / M6 / 低危6 会话清理与免密开关', () {
    test('restoreSession cleans stale uu-account-token and service token once',
        () async {
      binding.options['access_token'] = '';
      binding.options['uu-account-token'] = 'residual-token';
      binding.options['user_info'] = jsonEncode({'name': 'stale-user'});
      final model = gFFI.accountSyncModel;
      model.username.value = 'stale-user';

      binding.localWrites.clear();
      await model.restoreSession();
      expect(binding.options['access_token'], '');
      expect(binding.options['uu-account-token'], '');
      expect(binding.options['user_info'], '');
      expect(model.username.value, isEmpty);
      expect(
          binding.localWrites.where((e) => e.key == 'access_token').length, 1);

      binding.localWrites.clear();
      await model.restoreSession();
      expect(
          binding.localWrites.where((e) => e.key == 'access_token'), isEmpty,
          reason: '已清理过的空 token 状态不应每次重建重复写盘');

      // 两边一开始都为空时也要写一次空 access_token 触发服务侧 IPC 清理
      final freshModel = AccountSyncModel(WeakReference(gFFI));
      binding.localWrites.clear();
      await freshModel.restoreSession();
      expect(
          binding.localWrites
              .any((e) => e.key == 'access_token' && e.value == ''),
          isTrue);
      binding.localWrites.clear();
      await freshModel.restoreSession();
      expect(binding.localWrites.where((e) => e.key == 'access_token'), isEmpty);
    });

    test('restoreSession writes back non-empty token once to push IPC to service', () async {
      binding.options['access_token'] = 'persisted-token';
      binding.options['user_info'] = ''; // 即使 user_info 缺失也应回灌 token
      await gFFI.accountSyncModel.restoreSession();
      expect(
        binding.localWrites.any(
            (e) => e.key == 'access_token' && e.value == 'persisted-token'),
        isTrue,
      );
      // 仅 restoreSession 执行一次回灌，后续 refreshDevices 不重复回灌
      binding.localWrites.clear();
      await gFFI.accountSyncModel.refreshDevices();
      expect(
          binding.localWrites.where((e) => e.key == 'access_token'), isEmpty);
    });

    test('refreshCurrentUser clears inconsistent uu-account-token when access_token empty',
        () async {
      binding.options['access_token'] = '';
      binding.options['uu-account-token'] = 'leftover-token';
      gFFI.userModel.refreshCurrentUser();
      await Future<void>.delayed(const Duration(milliseconds: 50));
      expect(binding.options['uu-account-token'], isEmpty);
    });

    test('logout posts normalized peer_id and clears local session', () async {
      binding.options['access_token'] = 'tok';
      binding.myId = '123 456';
      await gFFI.accountSyncModel.logout();
      final req = binding.requests.singleWhere((r) => r.path == '/api/logout');
      expect(req.body, {'peer_id': '123456'});
      expect(binding.options['access_token'], isEmpty);
      expect(binding.options['uu-account-token'], isEmpty);
    });

    test('passwordless toggle failure keeps local option and Rx unchanged', () async {
      binding.options['access_token'] = 'tok';
      binding.options['user_info'] = jsonEncode({'name': 'alice'});
      binding.syncOptions[kOptionAllowSameAccountPasswordless] = 'N';
      final model = gFFI.accountSyncModel;
      await model.restoreSession();
      expect(model.allowSameAccountPasswordless.value, isFalse);

      binding.onRequest = (req) {
        if (req.path == '/api/account/devices/sync') {
          return binding.jsonResp(500, {'error': 'Save failed'});
        }
        return binding.defaultHandler(req);
      };
      final err = await model.setAllowSameAccountPasswordless(true);
      expect(err, 'Save failed');
      expect(model.allowSameAccountPasswordless.value, isFalse);
      expect(binding.syncOptions[kOptionAllowSameAccountPasswordless], 'N');
      final syncReq = binding.requests.lastWhere(
          (r) => r.path == '/api/account/devices/sync');
      expect(syncReq.body!['allow_same_account_passwordless'], isTrue);
    });

    test('passwordless toggle out-of-order responses cannot overwrite newer switch',
        () async {
      binding.options['access_token'] = 'tok';
      final model = gFFI.accountSyncModel;
      model.username.value = 'alice';
      model.allowSameAccountPasswordless.value = false;

      final firstComp = Completer<Map<String, dynamic>>();
      var syncCount = 0;
      binding.onRequest = (req) {
        if (req.path == '/api/account/devices/sync') {
          syncCount++;
          if (syncCount == 1) return firstComp.future;
          return binding.jsonResp(200, {'devices': const []});
        }
        return binding.defaultHandler(req);
      };

      final first = model.setAllowSameAccountPasswordless(true);
      await Future<void>.delayed(Duration.zero);
      final second = model.setAllowSameAccountPasswordless(false);
      expect(await second, isNull);
      expect(model.allowSameAccountPasswordless.value, isFalse);
      expect(binding.syncOptions[kOptionAllowSameAccountPasswordless], 'N');

      // 旧请求晚到 200 也不得把本地状态改回 true
      firstComp.complete(binding.jsonResp(200, {'devices': const []}));
      await first;
      expect(model.allowSameAccountPasswordless.value, isFalse);
      expect(binding.syncOptions[kOptionAllowSameAccountPasswordless], 'N');
    });

    testWidgets('passwordless Switch stays off when server sync fails',
        (tester) async {
      tester.view.physicalSize = const Size(1200, 1000);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      binding.options['access_token'] = 'tok';
      binding.options['user_info'] = jsonEncode({'name': 'alice'});
      binding.syncOptions[kOptionAllowSameAccountPasswordless] = 'N';
      gFFI.serverModel.serverId.text = '123 456 789';

      await tester.pumpWidget(MaterialApp(
        home: const Scaffold(
          body: Align(
            alignment: Alignment.topLeft,
            child: UuDesktopLeftRail(),
          ),
        ),
      ));
      await tester.pumpAndSettle();
      Switch sw = tester.widget<Switch>(find.byType(Switch));
      expect(sw.value, isFalse);

      binding.onRequest = (req) {
        if (req.path == '/api/account/devices/sync') {
          return binding.jsonResp(500, {'error': 'Sync failed'});
        }
        return binding.defaultHandler(req);
      };
      await tester.tap(find.byType(Switch));
      await tester.pumpAndSettle();
      sw = tester.widget<Switch>(find.byType(Switch));
      expect(sw.value, isFalse, reason: '同步失败时 Switch 不得卡在开启位置');

      // 服务端恢复成功后可以正常开启
      binding.onRequest = null;
      await tester.tap(find.byType(Switch));
      await tester.pumpAndSettle();
      sw = tester.widget<Switch>(find.byType(Switch));
      expect(sw.value, isTrue);
      expect(binding.syncOptions[kOptionAllowSameAccountPasswordless], 'Y');
    });
  });
}
