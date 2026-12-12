import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter_hbb/common/widgets/api_server_warning.dart';
import 'package:flutter_hbb/common/widgets/setting_widgets.dart';
import 'package:flutter_hbb/common/widgets/toolbar.dart';
import 'package:flutter_hbb/desktop/widgets/uu_design.dart';
import 'package:get/get.dart';

import '../../common.dart';
import '../../models/platform_model.dart';

void _showSuccess() {
  showToast(translate("Successful"));
}

void setTemporaryPasswordLengthDialog(
    OverlayDialogManager dialogManager) async {
  List<String> lengths = ['6', '8', '10'];
  String length = await bind.mainGetOption(key: "temporary-password-length");
  var index = lengths.indexOf(length);
  if (index < 0) index = 0;
  length = lengths[index];
  dialogManager.show((setState, close, context) {
    setLength(newValue) {
      final oldValue = length;
      if (oldValue == newValue) return;
      setState(() {
        length = newValue;
      });
      bind.mainSetOption(key: "temporary-password-length", value: newValue);
      bind.mainUpdateTemporaryPassword();
      Future.delayed(Duration(milliseconds: 200), () {
        close();
        _showSuccess();
      });
    }

    return CustomAlertDialog(
      title: Text(translate("Set one-time password length")),
      content: Row(
          mainAxisAlignment: MainAxisAlignment.spaceEvenly,
          children: lengths
              .map(
                (value) => Row(
                  children: [
                    Text(value),
                    Radio(
                        value: value, groupValue: length, onChanged: setLength),
                  ],
                ),
              )
              .toList()),
    );
  }, backDismiss: true, clickMaskDismiss: true);
}

class _ServerProbeResult {
  final String label;
  final String target;
  final bool ok;
  final int? latencyMs;
  final String? error;

  const _ServerProbeResult({
    required this.label,
    required this.target,
    required this.ok,
    this.latencyMs,
    this.error,
  });
}

(String, int)? _parseHostAndPort(String raw, int defaultPort) {
  var text = raw.trim();
  if (text.isEmpty) return null;

  // Strip accidental http:// or https:// prefix for ID/Relay server inputs
  if (text.startsWith('http://') || text.startsWith('https://')) {
    final uri = Uri.tryParse(text);
    if (uri != null && uri.host.isNotEmpty) {
      return (uri.host, uri.hasPort ? uri.port : defaultPort);
    }
    return null;
  }

  // Handle [IPv6]:port or [IPv6]
  if (text.startsWith('[')) {
    final closeIdx = text.indexOf(']');
    if (closeIdx <= 1) return null;
    final host = text.substring(1, closeIdx);
    final rest = text.substring(closeIdx + 1);
    if (rest.isEmpty) {
      return (host, defaultPort);
    }
    if (rest.startsWith(':')) {
      final port = int.tryParse(rest.substring(1));
      if (port == null || port <= 0 || port > 65535) return null;
      return (host, port);
    }
    return null;
  }

  // Handle bare IPv6 (multiple colons)
  final firstColon = text.indexOf(':');
  final lastColon = text.lastIndexOf(':');
  if (firstColon != -1 && firstColon != lastColon) {
    return (text, defaultPort);
  }

  // Handle host:port
  if (lastColon != -1) {
    final host = text.substring(0, lastColon).trim();
    final port = int.tryParse(text.substring(lastColon + 1).trim());
    if (host.isEmpty || port == null || port <= 0 || port > 65535) return null;
    return (host, port);
  }

  return (text, defaultPort);
}

(String, int)? _parseApiHostAndPort(String raw) {
  final text = raw.trim();
  if (text.isEmpty) return null;
  final uri = Uri.tryParse(text);
  if (uri == null || uri.host.isEmpty) return null;
  if (uri.scheme != 'http' && uri.scheme != 'https') return null;
  final port = uri.hasPort ? uri.port : (uri.scheme == 'https' ? 443 : 80);
  if (port <= 0 || port > 65535) return null;
  return (uri.host, port);
}

Future<_ServerProbeResult> _probeTcpEndpoint({
  required String label,
  required String host,
  required int port,
}) async {
  final target = host.contains(':') ? '[$host]:$port' : '$host:$port';
  final sw = Stopwatch()..start();
  try {
    final socket = await Socket.connect(
      host,
      port,
      timeout: const Duration(seconds: 4),
    );
    sw.stop();
    socket.destroy();
    return _ServerProbeResult(
      label: label,
      target: target,
      ok: true,
      latencyMs: sw.elapsedMilliseconds,
    );
  } on SocketException catch (e) {
    sw.stop();
    final msg = e.message.toLowerCase();
    String reason = '连接失败';
    if (msg.contains('timed out')) {
      reason = '连接超时';
    } else if (msg.contains('refused')) {
      reason = '端口拒绝连接';
    } else if (msg.contains('failed host lookup') ||
        msg.contains('no such host') ||
        msg.contains('name or service not known')) {
      reason = '无法解析域名';
    } else if (e.osError?.message.isNotEmpty == true) {
      reason = e.osError!.message;
    }
    return _ServerProbeResult(
      label: label,
      target: target,
      ok: false,
      error: reason,
    );
  } on TimeoutException {
    sw.stop();
    return _ServerProbeResult(
      label: label,
      target: target,
      ok: false,
      error: '连接超时',
    );
  } catch (e) {
    sw.stop();
    return _ServerProbeResult(
      label: label,
      target: target,
      ok: false,
      error: e.toString(),
    );
  }
}

void showServerSettings(OverlayDialogManager dialogManager,
    void Function(VoidCallback) setState) async {
  Map<String, dynamic> options = {};
  try {
    options = jsonDecode(await bind.mainGetOptions());
  } catch (e) {
    print("Invalid server config: $e");
  }
  showServerSettingsWithValue(
      ServerConfig.fromOptions(options), dialogManager, setState);
}

void showServerSettingsWithValue(
    ServerConfig serverConfig,
    OverlayDialogManager dialogManager,
    void Function(VoidCallback)? upSetState) async {
  const labelWidth = 120.0;
  const labelSpacing = 8.0;
  var isInProgress = false;
  var isTesting = false;
  var closed = false;
  List<_ServerProbeResult> probeResults = [];
  String? testWarning;

  final idCtrl = TextEditingController(text: serverConfig.idServer);
  final relayCtrl = TextEditingController(text: serverConfig.relayServer);
  final apiCtrl = TextEditingController(text: serverConfig.apiServer);
  final keyCtrl = TextEditingController(text: serverConfig.key);

  RxString idServerMsg = ''.obs;
  RxString relayServerMsg = ''.obs;
  RxString apiServerMsg = ''.obs;

  final errMsgs = [
    idServerMsg,
    relayServerMsg,
    apiServerMsg,
  ];

  dialogManager.show((setState, close, context) {
    void safeSetState(VoidCallback fn) {
      if (!closed) {
        setState(fn);
      }
    }

    Future<bool> submit() async {
      safeSetState(() {
        isInProgress = true;
      });
      bool ret = await setServerConfig(
          null,
          errMsgs,
          ServerConfig(
              idServer: idCtrl.text.trim(),
              relayServer: relayCtrl.text.trim(),
              apiServer: apiCtrl.text.trim(),
              key: keyCtrl.text.trim()));
      safeSetState(() {
        isInProgress = false;
      });
      return ret;
    }

    Future<void> testConnection() async {
      if (isTesting || isInProgress) return;
      final idRaw = idCtrl.text.trim();
      final relayRaw = relayCtrl.text.trim();
      final apiRaw = apiCtrl.text.trim();

      if (idRaw.isEmpty && relayRaw.isEmpty && apiRaw.isEmpty) {
        safeSetState(() {
          probeResults = [];
          testWarning = '请先填写 ID 服务器或中继服务器地址';
        });
        return;
      }

      safeSetState(() {
        isTesting = true;
        testWarning = null;
        probeResults = [];
      });

      final futures = <Future<_ServerProbeResult>>[];
      String? parsedIdHost;

      if (idRaw.isNotEmpty) {
        final parsed = _parseHostAndPort(idRaw, 21116);
        if (parsed == null) {
          futures.add(Future.value(_ServerProbeResult(
            label: 'ID 服务器',
            target: idRaw,
            ok: false,
            error: '地址格式无效',
          )));
        } else {
          parsedIdHost = parsed.$1;
          futures.add(_probeTcpEndpoint(
            label: 'ID 服务器',
            host: parsed.$1,
            port: parsed.$2,
          ));
        }
      }

      if (relayRaw.isNotEmpty) {
        final parsed = _parseHostAndPort(relayRaw, 21117);
        if (parsed == null) {
          futures.add(Future.value(_ServerProbeResult(
            label: '中继服务器',
            target: relayRaw,
            ok: false,
            error: '地址格式无效',
          )));
        } else {
          futures.add(_probeTcpEndpoint(
            label: '中继服务器',
            host: parsed.$1,
            port: parsed.$2,
          ));
        }
      } else if (parsedIdHost != null) {
        futures.add(_probeTcpEndpoint(
          label: '中继服务器 (默认)',
          host: parsedIdHost,
          port: 21117,
        ));
      }

      if (apiRaw.isNotEmpty) {
        final parsed = _parseApiHostAndPort(apiRaw);
        if (parsed == null) {
          futures.add(Future.value(_ServerProbeResult(
            label: 'API 服务器',
            target: apiRaw,
            ok: false,
            error: '需以 http:// 或 https:// 开头',
          )));
        } else {
          futures.add(_probeTcpEndpoint(
            label: 'API 服务器',
            host: parsed.$1,
            port: parsed.$2,
          ));
        }
      } else if (parsedIdHost != null) {
        futures.add(_probeTcpEndpoint(
          label: 'API 服务器 (默认)',
          host: parsedIdHost,
          port: 21114,
        ));
      }

      final results = await Future.wait(futures);
      safeSetState(() {
        isTesting = false;
        probeResults = results;
      });
    }

    Widget buildField(
        String label, TextEditingController controller, String errorMsg,
        {String? Function(String?)? validator, bool autofocus = false}) {
      if (isDesktop || isWeb) {
        return Row(
          children: [
            SizedBox(
              width: labelWidth,
              child: Text(label),
            ),
            SizedBox(width: labelSpacing),
            Expanded(
              child: serverSettingsTextFormField(
                label: label,
                controller: controller,
                errorMsg: errorMsg,
                contentPadding:
                    EdgeInsets.symmetric(horizontal: 8, vertical: 12),
                showLabelText: false,
                validator: validator,
                autofocus: autofocus,
              ).workaroundFreezeLinuxMint(),
            ),
          ],
        );
      }

      return serverSettingsTextFormField(
        label: label,
        controller: controller,
        errorMsg: errorMsg,
        validator: validator,
      ).workaroundFreezeLinuxMint();
    }

    Widget buildTestResults(BuildContext context) {
      final p = UuPalette.of(context);
      if (testWarning != null) {
        return Container(
          width: double.infinity,
          margin: const EdgeInsets.only(top: 12),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          decoration: BoxDecoration(
            color: p.warningTint,
            borderRadius: BorderRadius.circular(10),
            border: Border.all(color: p.warning.withOpacity(0.35)),
          ),
          child: Row(
            children: [
              Icon(Icons.info_outline_rounded, size: 16, color: p.warning),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  testWarning!,
                  style: TextStyle(fontSize: 12, color: p.warning),
                ),
              ),
            ],
          ),
        );
      }
      if (probeResults.isEmpty) {
        return const SizedBox.shrink();
      }
      return Container(
        width: double.infinity,
        margin: const EdgeInsets.only(top: 12),
        padding: const EdgeInsets.all(12),
        decoration: BoxDecoration(
          color: p.page,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: p.border),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (var i = 0; i < probeResults.length; i++) ...[
              if (i > 0)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 6),
                  child: Divider(height: 1, thickness: 1, color: p.border),
                ),
              Row(
                children: [
                  Icon(
                    probeResults[i].ok
                        ? Icons.check_circle_rounded
                        : Icons.cancel_rounded,
                    size: 16,
                    color: probeResults[i].ok ? p.success : p.error,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          probeResults[i].label,
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: p.ink,
                          ),
                        ),
                        Text(
                          probeResults[i].target,
                          style: TextStyle(
                            fontSize: 11,
                            color: p.secondary,
                          ),
                          overflow: TextOverflow.ellipsis,
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(width: 8),
                  UuStatusPill(
                    text: probeResults[i].ok
                        ? '${probeResults[i].latencyMs} ms'
                        : (probeResults[i].error ?? '连接失败'),
                    color: probeResults[i].ok ? p.success : p.error,
                    background:
                        probeResults[i].ok ? p.successTint : p.errorTint,
                  ),
                ],
              ),
            ],
          ],
        ),
      );
    }

    return CustomAlertDialog(
      title: Text(translate('ID/Relay Server')),
      content: ConstrainedBox(
        constraints: const BoxConstraints(minWidth: 500),
        child: Form(
          child: Obx(() => Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  buildField(translate('ID Server'), idCtrl, idServerMsg.value,
                      autofocus: true),
                  SizedBox(height: 8),
                  if (!isIOS && !isWeb) ...[
                    buildField(translate('Relay Server'), relayCtrl,
                        relayServerMsg.value),
                    SizedBox(height: 8),
                  ],
                  buildField(
                    translate('API Server'),
                    apiCtrl,
                    apiServerMsg.value,
                    validator: (v) {
                      if (v != null && v.isNotEmpty) {
                        if (!(v.startsWith('http://') ||
                            v.startsWith("https://"))) {
                          return translate("invalid_http");
                        }
                      }
                      return null;
                    },
                  ),
                  Padding(
                    padding: EdgeInsetsDirectional.only(
                      start: isDesktop || isWeb ? labelWidth + labelSpacing : 0,
                    ),
                    child: ApiServerWarning(
                      controller: apiCtrl,
                      idController: idCtrl,
                      message: translate('api_server_connection_tip'),
                      emptyMessage: translate('api_server_empty_tip'),
                    ),
                  ),
                  SizedBox(height: 8),
                  buildField('Key', keyCtrl, ''),
                  if (isInProgress || isTesting)
                    Padding(
                      padding: const EdgeInsets.only(top: 10),
                      child: const LinearProgressIndicator(),
                    ),
                  buildTestResults(context),
                ],
              )),
        ),
      ),
      actions: [
        if (!isWeb)
          dialogButton(
            isTesting ? '测试中...' : '测试连接',
            onPressed: isTesting || isInProgress ? null : testConnection,
            isOutline: true,
          ),
        dialogButton('Cancel', onPressed: () {
          closed = true;
          close();
        }, isOutline: true),
        dialogButton(
          'OK',
          onPressed: isInProgress
              ? null
              : () async {
                  if (await submit()) {
                    closed = true;
                    close();
                    showToast(translate('Successful'));
                    upSetState?.call(() {});
                  } else {
                    showToast(translate('Failed'));
                  }
                },
        ),
      ],
    );
  });
}

TextFormField serverSettingsTextFormField({
  required String label,
  required TextEditingController controller,
  required String errorMsg,
  String? Function(String?)? validator,
  bool autofocus = false,
  bool showLabelText = true,
  EdgeInsetsGeometry? contentPadding,
}) {
  return TextFormField(
    controller: controller,
    decoration: InputDecoration(
      labelText: showLabelText ? label : null,
      errorText: errorMsg.isEmpty ? null : errorMsg,
      contentPadding: contentPadding,
    ),
    validator: validator,
    autofocus: autofocus,
    keyboardType: TextInputType.visiblePassword,
    textCapitalization: TextCapitalization.none,
    autocorrect: false,
    enableSuggestions: false,
    smartDashesType: SmartDashesType.disabled,
    smartQuotesType: SmartQuotesType.disabled,
    enableIMEPersonalizedLearning: false,
    spellCheckConfiguration: const SpellCheckConfiguration.disabled(),
  );
}

void setPrivacyModeDialog(
  OverlayDialogManager dialogManager,
  List<TToggleMenu> privacyModeList,
  RxString privacyModeState,
) async {
  dialogManager.dismissAll();
  dialogManager.show((setState, close, context) {
    return CustomAlertDialog(
      title: Text(translate('Privacy mode')),
      content: Column(
          mainAxisAlignment: MainAxisAlignment.spaceEvenly,
          children: privacyModeList
              .map((value) => CheckboxListTile(
                    contentPadding: EdgeInsets.zero,
                    visualDensity: VisualDensity.compact,
                    title: value.child,
                    value: value.value,
                    onChanged: value.onChanged,
                  ))
              .toList()),
    );
  }, backDismiss: true, clickMaskDismiss: true);
}
