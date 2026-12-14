import 'package:flutter/services.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/consts.dart';
import 'package:flutter_hbb/desktop/pages/connection_page.dart';
import 'package:window_manager/window_manager.dart';
import 'package:flutter_hbb/generated_bridge.dart';
import 'package:flutter_hbb/utils/multi_window_manager.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:flutter_test/flutter_test.dart' hide isWindows;

class _Binding extends Fake implements RustdeskImpl {
  String closeToTray = '';
  int nativeCleanupCalls = 0;

  @override
  Future<void> mainOnMainWindowClose({dynamic hint}) async {
    nativeCleanupCalls++;
  }

  @override
  String mainGetLocalOption({required String key, dynamic hint}) =>
      key == kOptionCloseToTray ? closeToTray : '';
}

void main() {
  final binding = _Binding();
  final calls = <MethodCall>[];
  const channel = MethodChannel('window_manager');

  setUp(() {
    platformFFI.setBindingForTesting(binding);
    binding.closeToTray = '';
    binding.nativeCleanupCalls = 0;
    rustDeskWinManager.getActiveWindows().clear();
    calls.clear();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
  });
  tearDown(() {
    rustDeskWinManager.getActiveWindows().clear();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  testWidgets('closing the last visible window keeps the host in the tray',
      (tester) async {
    rustDeskWinManager.registerActiveWindowListener(onActiveWindowChanged);
    addTearDown(() => rustDeskWinManager
        .unregisterActiveWindowListener(onActiveWindowChanged));

    for (var i = 0; i < 2; i++) {
      await rustDeskWinManager.registerActiveWindow(kMainWindowId);
      await rustDeskWinManager.unregisterActiveWindow(kMainWindowId);
    }

    expect(calls.map((call) => call.method), ['hide', 'hide']);
  }, skip: !isWindows);

  testWidgets('closing the last remote window keeps a hidden host running',
      (tester) async {
    binding.closeToTray = 'Y';
    rustDeskWinManager.registerActiveWindowListener(onActiveWindowChanged);
    addTearDown(() => rustDeskWinManager
        .unregisterActiveWindowListener(onActiveWindowChanged));

    // Also covers --autostart, where the main window is never registered.
    await rustDeskWinManager.registerActiveWindow(7);
    await rustDeskWinManager.unregisterActiveWindow(7);
    await rustDeskWinManager.registerActiveWindow(kMainWindowId);

    expect(calls.map((call) => call.method), ['hide']);
    expect(rustDeskWinManager.getActiveWindows(), contains(kMainWindowId));
  }, skip: !isWindows);

  testWidgets('closing to tray preserves portable capture shared memory',
      (tester) async {
    final listener = const ConnectionPage().createState() as WindowListener;

    for (final option in ['', 'Y']) {
      binding.closeToTray = option;
      listener.onWindowClose();
      await tester.pump();
    }
    expect(binding.nativeCleanupCalls, 0);

    binding.closeToTray = 'N';
    listener.onWindowClose();
    await tester.pump();
    expect(binding.nativeCleanupCalls, 1);
  }, skip: !isWindows);

  testWidgets('disabling close to tray still permits the application to exit',
      (tester) async {
    binding.closeToTray = 'N';

    await onActiveWindowChanged();

    expect(calls.map((call) => call.method), ['setPreventClose', 'close']);
    expect(calls.first.arguments, {'isPreventClose': false});
  }, skip: !isWindows);
}
