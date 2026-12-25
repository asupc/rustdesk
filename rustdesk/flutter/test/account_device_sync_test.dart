import 'dart:convert';
import 'dart:io' show Platform;

import 'package:flutter/material.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/common/widgets/login.dart';
import 'package:flutter_hbb/common/widgets/setting_widgets.dart';
import 'package:flutter_hbb/consts.dart';
import 'package:flutter_hbb/desktop/widgets/uu_desktop_home.dart';
import 'package:flutter_hbb/desktop/widgets/uu_design.dart';
import 'package:flutter_hbb/generated_bridge.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:flutter_test/flutter_test.dart';

class _Binding extends Fake implements RustdeskImpl {
  final options = <String, String>{};
  final syncOptions = <String, String>{};
  final userDefaultOptions = <String, String>{};
  final requests = <Map<String, dynamic>>[];
  final setLocalOptionCalls = <MapEntry<String, String>>[];
  List<String> queriedIds = [];
  String deviceName = 'Office PC';
  bool rejectRename = false;
  bool rejectSync = false;
  bool disableInstallation = false;
  bool outgoingOnly = false;
  bool disableSettings = false;
  bool installed = false;
  bool installedLowerVersion = false;
  bool installedDaemon = false;
  String buildDate = 'build-a';
  int gotoInstallCalls = 0;
  int updateMeCalls = 0;
  int startServiceCalls = 0;
  int passwordStatus = 200;
  Map<String, dynamic> response = {};

  @override
  String translate(
          {required String name, required String locale, dynamic hint}) =>
      name;
  @override
  String mainGetBuildinOption({required String key, dynamic hint}) => '';
  @override
  String mainGetLocalOption({required String key, dynamic hint}) =>
      key == kOptionEnableFlutterHttpOnRust ? 'Y' : options[key] ?? '';
  @override
  Future<void> mainSetLocalOption(
      {required String key, required String value, dynamic hint}) async {
    options[key] = value;
    setLocalOptionCalls.add(MapEntry(key, value));
  }

  @override
  Future<String> mainGetOption({required String key, dynamic hint}) async =>
      syncOptions[key] ?? '';
  @override
  String mainGetOptionSync({required String key, dynamic hint}) =>
      syncOptions[key] ?? '';
  @override
  bool isDisableInstallation({dynamic hint}) => disableInstallation;
  @override
  bool isOutgoingOnly({dynamic hint}) => outgoingOnly;
  @override
  bool isDisableSettings({dynamic hint}) => disableSettings;
  @override
  bool mainIsInstalled({dynamic hint}) => installed;
  @override
  bool mainIsInstalledLowerVersion({dynamic hint}) => installedLowerVersion;
  @override
  bool mainIsInstalledDaemon({required bool prompt, dynamic hint}) =>
      installedDaemon;
  @override
  bool mainGotoInstall({dynamic hint}) {
    gotoInstallCalls += 1;
    return true;
  }

  @override
  Future<String> mainGetBuildDate({dynamic hint}) async => buildDate;

  @override
  bool mainUpdateMe({dynamic hint}) {
    updateMeCalls += 1;
    return true;
  }

  @override
  Future<void> mainStartService({dynamic hint}) async {
    startServiceCalls += 1;
  }
  @override
  String mainGetUserDefaultOption({required String key, dynamic hint}) =>
      userDefaultOptions[key] ?? '';
  @override
  Future<void> mainSetUserDefaultOption(
      {required String key, required String value, dynamic hint}) async {
    userDefaultOptions[key] = value;
  }
  @override
  bool mainIsOptionFixed({required String key, dynamic hint}) => false;
  @override
  String getLocalFlutterOption({required String k, dynamic hint}) => '';
  @override
  bool isDisableAb({dynamic hint}) => false;
  @override
  bool isDisableAccount({dynamic hint}) => false;
  @override
  bool isDisableGroupPanel({dynamic hint}) => false;
  @override
  Future<String> mainGetApiServer({dynamic hint}) async =>
      'https://example.com';
  @override
  Future<String> mainGetMyId({dynamic hint}) async => '123456789';
  @override
  Future<void> mainLoadRecentPeers({dynamic hint}) async {}
  @override
  Future<void> queryOnlines({required List<String> ids, dynamic hint}) async {
    queriedIds = ids;
  }

  @override
  Future<void> mainHttpRequest(
      {required String url,
      required String method,
      String? body,
      required String header,
      dynamic hint}) async {
    requests.add({
      'method': method,
      'path': Uri.parse(url).path,
      'body': body == null ? null : jsonDecode(body)
    });
    var status = 200;
    Map<String, dynamic> data;
    final path = Uri.parse(url).path;
    if (path == '/api/login') {
      data = {
        'access_token': 'account-api-token',
        'user': {'name': 'test-user'}
      };
    } else if (path == '/api/account/password') {
      status = passwordStatus;
      data = status == 200 ? {'ok': true} : {'error': 'Incorrect old password'};
    } else if (path == '/api/account/same-account-ticket') {
      data = {'ticket': 'fresh-jwt-ticket', 'expires_in': 60};
    } else if (method == 'put') {
      if (rejectRename) {
        status = 500;
        data = {'error': 'Save failed'};
      } else {
        deviceName = jsonDecode(body!)['device_name'];
        data = {'status': 'ok'};
      }
    } else if (rejectSync &&
        (path == '/api/account/devices/sync' ||
            path == '/api/account/devices')) {
      status = 500;
      data = {'error': 'Sync failed'};
    } else {
      data = {
        'devices': [
          {'id': '987654321', 'device_name': deviceName}
        ]
      };
    }
    response = {'body': jsonEncode(data), 'headers': {}, 'status_code': status};
  }

  @override
  Future<String?> mainGetHttpStatus(
          {required String url, dynamic hint}) async =>
      jsonEncode(response);
}

void main() {
  final binding = _Binding();
  setUpAll(() async {
    isTest = true;
    platformFFI.setBindingForTesting(binding);
    await initGlobalFFI();
  });
  setUp(() {
    binding.options.clear();
    binding.syncOptions.clear();
    binding.syncOptions['api-server'] = 'https://example.com';
    binding.userDefaultOptions.clear();
    binding.requests.clear();
    binding.setLocalOptionCalls.clear();
    binding.queriedIds = [];
    binding.rejectRename = false;
    binding.rejectSync = false;
    binding.disableInstallation = false;
    binding.outgoingOnly = false;
    binding.disableSettings = false;
    binding.installed = false;
    binding.installedLowerVersion = false;
    binding.installedDaemon = false;
    binding.gotoInstallCalls = 0;
    binding.updateMeCalls = 0;
    binding.startServiceCalls = 0;
    binding.passwordStatus = 200;
    binding.deviceName = 'Office PC';
    gFFI.accountSyncModel.username.value = '';
    gFFI.accountSyncModel.devices.clear();
  });

  test('password change sends exact passwords and clears the local session', () async {
    final model = gFFI.accountSyncModel;
    await model.login('test-user', 'old password');
    binding.requests.clear();
    expect(await model.changePassword('old password', ' new password '), isNull);
    expect(binding.requests.single, {
      'method': 'post',
      'path': '/api/account/password',
      'body': {'old_password': 'old password', 'new_password': ' new password '},
    });
    expect(binding.options['access_token'], isEmpty);
    expect(binding.options['uu-account-token'], isEmpty);
    expect(binding.options['user_info'], isEmpty);
    expect(model.username.value, isEmpty);
    expect(model.devices, isEmpty);
    expect(gFFI.userModel.userName.value, isEmpty);
  });

  test('wrong old password keeps the session, expired token clears it', () async {
    final model = gFFI.accountSyncModel;
    await model.login('test-user', 'old password');
    binding.passwordStatus = 400;
    expect(await model.changePassword('wrong', 'new password'), 'Incorrect old password');
    expect(binding.options['access_token'], 'account-api-token');
    expect(model.username.value, 'test-user');
    binding.passwordStatus = 401;
    expect(await model.changePassword('old password', 'new password'), '登录已过期，请重新登录');
    expect(binding.options['access_token'], isEmpty);
    expect(model.username.value, isEmpty);
  });

  test('password change requires a logged in account', () async {
    expect(await gFFI.accountSyncModel.changePassword('old', 'new password'), '请先登录账号');
    expect(binding.requests, isEmpty);
  });

  testWidgets('password form validates confirmation before sending a request', (tester) async {
    await tester.pumpWidget(MaterialApp(navigatorKey: globalKey, home: const Scaffold()));
    final dialog = changeAccountPasswordDialog();
    addTearDown(gFFI.dialogManager.dismissAll);
    await tester.pumpAndSettle();
    final fields = find.byType(TextField);
    expect(fields, findsNWidgets(3));
    for (final field in tester.widgetList<TextField>(fields)) {
      expect(field.obscureText, isTrue);
    }
    await tester.enterText(fields.at(0), 'old password');
    await tester.enterText(fields.at(1), 'new password');
    await tester.enterText(fields.at(2), 'different password');
    await tester.tap(find.text('修改密码'));
    await tester.pumpAndSettle();
    expect(find.text('两次输入的新密码不一致'), findsOneWidget);
    expect(binding.requests, isEmpty);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    await dialog;
  });

  test('设备列表内容相同时不重复通知，改名后仍更新', () async {
    final model = gFFI.accountSyncModel;
    expect(await model.login('test-user', 'test-password'), isNull);
    expect(await model.refreshDevices(), isNull);
    final titles = <String>[];
    final subscription = model.devices.listen(
        (items) => titles.add(items.map((d) => d.displayTitle).join(',')));
    addTearDown(subscription.cancel);
    expect(await model.refreshDevices(), isNull);
    binding.deviceName = 'Home PC';
    expect(await model.refreshDevices(), isNull);
    await Future<void>.delayed(Duration.zero);
    expect(titles, ['Home PC']);
  });

  test('account login and remark save use the account API', () async {
    final model = gFFI.accountSyncModel;
    expect(await model.login('test-user', 'test-password'), isNull);
    expect(
        binding.options['uu-account-token'], binding.options['access_token']);
    expect(await model.renameDevice('987 654 321', '  Home PC  '), isNull);
    expect(binding.requests.where((r) => r['method'] == 'put').single, {
      'method': 'put',
      'path': '/api/account/devices/987654321',
      'body': {'device_name': 'Home PC'},
    });
    expect(model.devices.single.displayTitle, 'Home PC');
  });

  testWidgets(
      'new device remark uses rename and a failed save keeps the dialog open',
      (tester) async {
    binding.options['access_token'] = 'account-api-token';
    binding.rejectRename = true;
    gFFI.accountSyncModel.username.value = 'test-user';
    gFFI.serverModel.serverId.text = '123 456 789';
    await tester
        .pumpWidget(const MaterialApp(home: Scaffold(body: SizedBox())));
    final context = tester.element(find.byType(Scaffold));
    final dialog = showUuConnectNewDeviceDialog(context);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField).at(0), '987 654 321');
    await tester.enterText(find.byType(TextField).at(1), '  Home PC  ');
    await tester.tap(find.text('立即连接'));
    await tester.pumpAndSettle();
    expect(find.text('Save failed'), findsOneWidget);
    expect(binding.requests.single, {
      'method': 'put',
      'path': '/api/account/devices/987654321',
      'body': {'device_name': 'Home PC'},
    });
    expect(find.byType(TextField), findsNWidgets(2));
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    await dialog;
  });

  testWidgets(
      'recent devices load online state and the local device cannot connect',
      (tester) async {
    tester.view.physicalSize = const Size(1200, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    gFFI.serverModel.serverId.text = '123 456 789';
    await tester.pumpWidget(
        const MaterialApp(home: Scaffold(body: UuDesktopDevicePane())));
    await platformFFI.tryHandle({
      'name': 'load_recent_peers',
      'peers': jsonEncode([
        {'id': '123456789', 'alias': 'This PC', 'platform': 'Windows'},
        {'id': '987654321', 'alias': 'Remote PC', 'platform': 'Windows'},
      ]),
    });
    await tester.pump();
    expect(binding.queriedIds, ['123456789', '987654321']);
    await platformFFI.tryHandle({
      'name': 'callback_query_onlines',
      'onlines': '123456789,987654321',
      'offlines': '',
    });
    await tester.pump();
    expect(find.text('本机'), findsOneWidget);
    expect(find.text('其它设备'), findsOneWidget);
    expect(find.text('This PC'), findsOneWidget);
    expect(find.text('Remote PC'), findsOneWidget);
    expect(
        find.descendant(
            of: find.byType(UuStatusPill), matching: find.text('在线')),
        findsNWidgets(2));
    expect(find.text('连接'), findsOneWidget);
    final context = tester.element(find.byType(UuDesktopDevicePane));
    await gFFI.accountSyncModel.connectToDevice(context, '123 456 789');
    expect(binding.requests, isEmpty);
    expect(find.text('Remote PC'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  test('same-account ticket bypasses stale cache and skips self', () async {
    binding.options['access_token'] = 'account-api-token';
    final model = gFFI.accountSyncModel;
    model.username.value = 'test-user';
    expect(model.devices, isEmpty);

    expect(await model.requestSameAccountTicket('123 456 789'), isNull);
    expect(binding.requests, isEmpty);

    expect(
        await model.requestSameAccountTicket('987 654 321'), 'fresh-jwt-ticket');
    expect(binding.requests.single['path'], '/api/account/same-account-ticket');
  });

  test('syncCurrentDevice and refreshDevices return errors instead of hiding them',
      () async {
    binding.options['access_token'] = 'account-api-token';
    binding.rejectSync = true;
    final model = gFFI.accountSyncModel;
    model.username.value = 'test-user';

    expect(await model.syncCurrentDevice(), 'Sync failed');
    expect(await model.refreshDevices(), 'Sync failed');
  });

  testWidgets('144 FPS preset saves integer string without trailing decimal',
      (tester) async {
    await tester.pumpWidget(
      MaterialApp(home: Scaffold(body: customImageQualitySetting())),
    );
    await tester.tap(find.text('144 FPS'));
    await tester.pump(const Duration(milliseconds: 1100));

    expect(binding.userDefaultOptions['custom-fps'], '144');
    await tester.pumpWidget(const SizedBox());
  });

  test('restoreSession pushes access_token and uu-account-token to local options',
      () async {
    binding.options['access_token'] = 'persisted-account-token';
    binding.options['user_info'] = jsonEncode({
      'name': 'test-user',
      'display_name': 'Test User',
    });

    await gFFI.accountSyncModel.restoreSession();

    expect(
      binding.setLocalOptionCalls.any(
        (entry) =>
            entry.key == 'uu-account-token' &&
            entry.value == 'persisted-account-token',
      ),
      isTrue,
    );
    expect(
      binding.setLocalOptionCalls.any(
        (entry) =>
            entry.key == 'access_token' &&
            entry.value == 'persisted-account-token',
      ),
      isTrue,
    );
  });

  testWidgets('asks once per build before upgrading an older Windows service',
      (tester) async {
    final navigatorKey = GlobalKey<NavigatorState>();
    await tester.pumpWidget(
      MaterialApp(navigatorKey: navigatorKey, home: const SizedBox()),
    );
    final context = navigatorKey.currentContext!;
    final title = find.text('升级系统服务');
    binding.installed = true;
    await showUuServiceUpgradePrompt(context);
    await tester.pumpAndSettle();
    expect(title, findsNothing);

    binding.installedLowerVersion = true;
    final firstPrompt = showUuServiceUpgradePrompt(context);
    await tester.pumpAndSettle();
    expect(title, findsOneWidget);
    expect(binding.updateMeCalls, 0);
    await tester.tap(find.text('稍后'));
    await tester.pumpAndSettle();
    await firstPrompt;
    await showUuServiceUpgradePrompt(context);
    await tester.pumpAndSettle();
    expect(title, findsNothing);
    expect(binding.updateMeCalls, 0);

    binding.buildDate = 'build-b';
    final nextPrompt = showUuServiceUpgradePrompt(context);
    await tester.pumpAndSettle();
    expect(title, findsOneWidget);
    await tester.tap(find.text('立即升级'));
    await tester.pumpAndSettle();
    await nextPrompt;
    expect(binding.updateMeCalls, 1);
  });

  testWidgets(
      'desktop left rail exposes Windows service install, upgrade and start actions',
      (tester) async {
    if (!Platform.isWindows) {
      return;
    }
    tester.view.physicalSize = const Size(1200, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    gFFI.serverModel.serverId.text = '123 456 789';

    binding.installed = false;
    await tester.pumpWidget(
      const MaterialApp(home: Scaffold(body: UuDesktopLeftRail())),
    );
    await tester.pumpAndSettle();
    expect(find.text('安装系统服务'), findsOneWidget);
    await tester.tap(find.text('安装系统服务'));
    await tester.pumpAndSettle();
    expect(binding.gotoInstallCalls, 1);

    binding.installed = true;
    binding.installedLowerVersion = true;
    await tester.pumpWidget(
      const MaterialApp(key: ValueKey('upgrade'), home: Scaffold(body: UuDesktopLeftRail())),
    );
    await tester.pumpAndSettle();
    expect(find.text('升级系统服务'), findsOneWidget);

    binding.installedLowerVersion = false;
    binding.installedDaemon = false;
    await tester.pumpWidget(
      const MaterialApp(key: ValueKey('start'), home: Scaffold(body: UuDesktopLeftRail())),
    );
    await tester.pumpAndSettle();
    expect(find.text('启动系统服务'), findsOneWidget);

    binding.installedDaemon = true;
    await tester.pumpWidget(
      const MaterialApp(key: ValueKey('ready'), home: Scaffold(body: UuDesktopLeftRail())),
    );
    await tester.pumpAndSettle();
    expect(find.text('安装系统服务'), findsNothing);
    expect(find.text('升级系统服务'), findsNothing);
    expect(find.text('启动系统服务'), findsNothing);

    await tester.pumpWidget(const SizedBox());
  });
}
