import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/consts.dart';
import 'package:flutter_hbb/desktop/widgets/uu_desktop_home.dart';
import 'package:flutter_hbb/desktop/widgets/uu_design.dart';
import 'package:flutter_hbb/generated_bridge.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:flutter_test/flutter_test.dart';

class _Binding extends Fake implements RustdeskImpl {
  final options = <String, String>{};
  final requests = <Map<String, dynamic>>[];
  List<String> queriedIds = [];
  String deviceName = 'Office PC';
  bool rejectRename = false;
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
  }

  @override
  Future<String> mainGetOption({required String key, dynamic hint}) async => '';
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
    if (Uri.parse(url).path == '/api/login') {
      data = {
        'access_token': 'account-api-token',
        'user': {'name': 'test-user'}
      };
    } else if (method == 'put') {
      if (rejectRename) {
        status = 500;
        data = {'error': 'Save failed'};
      } else {
        deviceName = jsonDecode(body!)['device_name'];
        data = {'status': 'ok'};
      }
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
    binding.requests.clear();
    binding.queriedIds = [];
    binding.rejectRename = false;
    binding.deviceName = 'Office PC';
    gFFI.accountSyncModel.username.value = '';
    gFFI.accountSyncModel.devices.clear();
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
}
