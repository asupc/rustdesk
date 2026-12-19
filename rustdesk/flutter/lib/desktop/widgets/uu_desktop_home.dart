import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:get/get.dart';
import 'package:provider/provider.dart';

import '../../common.dart';
import '../../common/widgets/login.dart' show changeAccountPasswordDialog;
import '../../consts.dart';
import '../../models/account_sync_model.dart';
import '../../models/peer_model.dart';
import '../../models/platform_model.dart';
import '../../models/server_model.dart';
import '../../models/state_model.dart';
import '../../utils/multi_window_manager.dart';
import '../pages/desktop_setting_page.dart';
import '../pages/desktop_tab_page.dart';
import '../../mobile/widgets/dialog.dart' show showServerSettings;
import 'uu_design.dart';

Future<void> showUuServiceUpgradePrompt(BuildContext context) async {
  if (bind.isDisableInstallation() ||
      !bind.mainIsInstalled() ||
      !bind.mainIsInstalledLowerVersion()) {
    return;
  }

  const promptKey = 'uu-service-upgrade-prompt-build';
  final buildDate = await bind.mainGetBuildDate();
  if (!context.mounted || bind.mainGetLocalOption(key: promptKey) == buildDate) {
    return;
  }

  final confirmed = showDialog<bool>(
    context: context,
    builder: (dialogContext) => AlertDialog(
      title: const Text('升级系统服务'),
      content: const Text('已安装的 Windows 系统服务比当前便携版旧。是否现在升级？升级可能中断当前连接。'),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(dialogContext).pop(false),
          child: const Text('稍后'),
        ),
        FilledButton(
          onPressed: () => Navigator.of(dialogContext).pop(true),
          child: const Text('立即升级'),
        ),
      ],
    ),
  );
  await bind.mainSetLocalOption(key: promptKey, value: buildDate);
  if (await confirmed == true) {
    await rustDeskWinManager.closeAllSubWindows();
    bind.mainUpdateMe();
  }
}

/// 登录弹窗路由：busy 时动态禁止点击遮罩与 Esc 关闭（Esc 的 DismissIntent 也检查 barrierDismissible）。
class _UuAuthDialogRoute extends DialogRoute<void> {
  _UuAuthDialogRoute({
    required super.context,
    required super.builder,
    super.themes,
    required this.isBusy,
  }) : super(barrierDismissible: true);

  final bool Function() isBusy;

  @override
  bool get barrierDismissible => !isBusy();
}

/// 弹窗：账号登录（仅支持服务端管理员创建的账号，不开放客户端注册）。
Future<void> showUuAuthDialog(BuildContext context) async {
  final userCtrl = TextEditingController(
    text: gFFI.accountSyncModel.username.value,
  );
  final passCtrl = TextEditingController();
  String? errorText;
  bool busy = false;

  final navigator = Navigator.of(context);
  late final _UuAuthDialogRoute route;
  route = _UuAuthDialogRoute(
    context: context,
    themes: InheritedTheme.capture(from: context, to: navigator.context),
    isBusy: () => busy,
    builder: (dialogContext) {
      return StatefulBuilder(
        builder: (ctx, setModalState) {
          final p = UuPalette.of(ctx);
          Future<void> submit() async {
            if (busy) return;
            final u = userCtrl.text.trim();
            final p = passCtrl.text;
            if (u.length < 3) {
              setModalState(() => errorText = '用户名长度至少为 3 个字符');
              return;
            }
            if (p.length < 6) {
              setModalState(() => errorText = '账号密码长度至少为 6 位');
              return;
            }
            setModalState(() {
              busy = true;
              errorText = null;
            });
            route.changedInternalState();
            final err = await gFFI.accountSyncModel.login(u, p);
            if (!ctx.mounted || !dialogContext.mounted) return;
            if (err != null) {
              setModalState(() {
                busy = false;
                errorText = err;
              });
              route.changedInternalState();
              return;
            }
            Navigator.of(dialogContext).pop();
            showToast('登录成功，已自动同步设备列表');
          }

          return PopScope(
            canPop: !busy,
            child: UuDialogFrame(
              title: '登录同步账号',
              subtitle: '账号由服务端管理员统一创建；登录后多端自动同步设备列表，服务端不保存设备验证密码，未登录仍可正常使用中转服务。',
              confirmLabel: '登录并同步',
              busy: busy,
              onCancel: () {
                if (!busy) Navigator.of(dialogContext).pop();
              },
              onConfirm: submit,
              content: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    '账号',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      color: p.secondary,
                    ),
                  ),
                  const SizedBox(height: 6),
                  TextField(
                    controller: userCtrl,
                    style: TextStyle(color: p.ink),
                    autofocus: true,
                    decoration: uuDialogInputDecoration(context: ctx, hint: '输入服务端分配的用户名'),
                    textInputAction: TextInputAction.next,
                  ),
                  const SizedBox(height: 12),
                  Text(
                    '账号密码',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      color: p.secondary,
                    ),
                  ),
                  const SizedBox(height: 6),
                  TextField(
                    controller: passCtrl,
                    style: TextStyle(color: p.ink),
                    obscureText: true,
                    decoration: uuDialogInputDecoration(context: ctx, hint: '输入账号密码'),
                    textInputAction: TextInputAction.done,
                    onSubmitted: (_) {
                      if (!busy) submit();
                    },
                  ),
                  if (errorText != null) ...[
                    const SizedBox(height: 10),
                    Text(
                      errorText!,
                      style: TextStyle(
                        fontSize: 12,
                        color: p.error,
                      ),
                    ),
                  ],
                  const SizedBox(height: 10),
                  Text(
                    '如需新账号，请联系管理员在服务端执行 rustdesk-utils account add 创建。',
                    style: TextStyle(
                      fontSize: 11,
                      color: p.secondary,
                    ),
                  ),
                ],
              ),
            ),
          );
        },
      );
    },
  );
  await navigator.push(route);
  await route.completed;

  userCtrl.dispose();
  passCtrl.dispose();
}

/// 弹窗：连接新设备（输入 ID 与可选备注，验证密码由本地连接流程输入，绝不上传服务端）。
Future<void> showUuConnectNewDeviceDialog(BuildContext context) async {
  final idCtrl = TextEditingController();
  final aliasCtrl = TextEditingController();
  String? errorText;
  bool busy = false;

  final navigator = Navigator.of(context, rootNavigator: true);
  final route = DialogRoute<void>(
    context: context,
    themes: InheritedTheme.capture(from: context, to: navigator.context),
    barrierDismissible: true,
    builder: (dialogContext) {
      return StatefulBuilder(
        builder: (ctx, setModalState) {
          final p = UuPalette.of(ctx);
          Future<void> submit() async {
            if (busy) return;
            final cleanId = normalizeUuPeerId(idCtrl.text);
            if (cleanId.isEmpty) {
              setModalState(() => errorText = '请输入目标设备的设备 ID');
              return;
            }
            final myId = normalizeUuPeerId(gFFI.serverModel.serverId.text);
            final effectiveMyId = myId.isNotEmpty
                ? myId
                : normalizeUuPeerId(await bind.mainGetMyId());
            if (!ctx.mounted) return;
            if (isUuSelfOrLoopbackTarget(idCtrl.text, effectiveMyId)) {
              setModalState(() => errorText = '不能远程连接本机');
              return;
            }
            final alias = aliasCtrl.text.trim();
            if (gFFI.accountSyncModel.isLoggedIn && alias.isNotEmpty) {
              setModalState(() => busy = true);
              final err = await gFFI.accountSyncModel.renameDevice(cleanId, alias);
              if (!ctx.mounted) return;
              if (err != null) {
                setModalState(() {
                  busy = false;
                  errorText = err;
                });
                return;
              }
            } else if (gFFI.accountSyncModel.isLoggedIn) {
              await gFFI.accountSyncModel.syncPeer(cleanId);
            } else if (alias.isNotEmpty) {
              await bind.mainSetPeerAlias(id: cleanId, alias: alias);
            }
            if (!dialogContext.mounted) return;
            Navigator.of(dialogContext).pop();
            gFFI.accountSyncModel.connectToDevice(context, idCtrl.text.trim());
          }

          return UuDialogFrame(
            title: '连接新设备',
            subtitle: '输入目标设备 ID 即可连接；验证密码仅在本地输入校验，不上传服务端。',
            confirmLabel: '立即连接',
            busy: busy,
            onCancel: () => Navigator.of(dialogContext).pop(),
            onConfirm: submit,
            content: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  '设备 ID',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: p.secondary,
                  ),
                ),
                const SizedBox(height: 6),
                TextField(
                  controller: idCtrl,
                  style: TextStyle(color: p.ink),
                  autofocus: true,
                  decoration: uuDialogInputDecoration(
                    context: ctx,
                    hint: '例如 123 456 789',
                    errorText: errorText,
                  ),
                  textInputAction: TextInputAction.next,
                ),
                const SizedBox(height: 12),
                Text(
                  '设备备注（可选）',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: p.secondary,
                  ),
                ),
                const SizedBox(height: 6),
                TextField(
                  controller: aliasCtrl,
                  style: TextStyle(color: p.ink),
                  decoration: uuDialogInputDecoration(context: ctx, hint: '例如 办公室台式机'),
                  textInputAction: TextInputAction.done,
                  onSubmitted: (_) => submit(),
                ),
              ],
            ),
          );
        },
      );
    },
  );
  await navigator.push(route);
  await route.completed;
  idCtrl.dispose();
  aliasCtrl.dispose();
}

/// 弹窗：重命名已同步设备。
Future<void> showUuRenameDeviceDialog(
    BuildContext context, String peerId, String currentName) async {
  final nameCtrl = TextEditingController(text: currentName);
  bool busy = false;
  String? errorText;

  await showDialog<void>(
    context: context,
    barrierDismissible: true,
    builder: (dialogContext) {
      return StatefulBuilder(
        builder: (ctx, setModalState) {
          final p = UuPalette.of(ctx);
          Future<void> submit() async {
            final next = nameCtrl.text.trim();
            setModalState(() {
              busy = true;
              errorText = null;
            });
            final err = await gFFI.accountSyncModel.renameDevice(peerId, next);
            if (!ctx.mounted) return;
            if (err != null) {
              setModalState(() {
                busy = false;
                errorText = err;
              });
              return;
            }
            Navigator.of(dialogContext).pop();
            showToast('设备名称已更新');
          }

          return UuDialogFrame(
            title: '重命名设备',
            subtitle: '设备 ID ${formatUuPeerId(peerId)}',
            confirmLabel: '保存',
            busy: busy,
            onCancel: () => Navigator.of(dialogContext).pop(),
            onConfirm: submit,
            content: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  '设备名称',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: p.secondary,
                  ),
                ),
                const SizedBox(height: 6),
                TextField(
                  controller: nameCtrl,
                  style: TextStyle(color: p.ink),
                  autofocus: true,
                  decoration: uuDialogInputDecoration(
                    context: ctx,
                    hint: '留空则显示设备 ID',
                    errorText: errorText,
                  ),
                  onSubmitted: (_) {
                    if (!busy) submit();
                  },
                ),
              ],
            ),
          );
        },
      );
    },
  );
  nameCtrl.dispose();
}

/// 桌面端左侧简化侧边栏：本机设备（ID/密码仅本地校验）+ 账号同步卡片 + 快捷设置入口。
class UuDesktopLeftRail extends StatefulWidget {
  const UuDesktopLeftRail({Key? key}) : super(key: key);

  @override
  State<UuDesktopLeftRail> createState() => _UuDesktopLeftRailState();
}

class _UuDesktopLeftRailState extends State<UuDesktopLeftRail> {
  bool _showPassword = false;
  String _lastSyncedLocalId = '';

  @override
  void initState() {
    super.initState();
    _lastSyncedLocalId = normalizeUuPeerId(gFFI.serverModel.serverId.text);
    gFFI.serverModel.serverId.addListener(_onLocalIdUpdated);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      gFFI.accountSyncModel.restoreSession();
    });
  }

  void _onLocalIdUpdated() {
    final myId = normalizeUuPeerId(gFFI.serverModel.serverId.text);
    if (myId.isNotEmpty &&
        myId != _lastSyncedLocalId &&
        gFFI.accountSyncModel.isLoggedIn) {
      _lastSyncedLocalId = myId;
      gFFI.accountSyncModel.syncCurrentDevice();
    }
  }

  @override
  void dispose() {
    gFFI.serverModel.serverId.removeListener(_onLocalIdUpdated);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    final isOutgoingOnly = bind.isOutgoingOnly();
    return ChangeNotifierProvider.value(
      value: gFFI.serverModel,
      child: Container(
        width: 276,
        color: p.card,
        child: Column(
          children: [
            Expanded(
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(16, 16, 16, 12),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    _buildBrandHeader(context),
                    const SizedBox(height: 16),
                    if (!isOutgoingOnly) ...[
                      _buildLocalDeviceCard(context),
                      const SizedBox(height: 14),
                    ],
                    _buildAccountCard(context),
                  ],
                ),
              ),
            ),
            Divider(height: 1, thickness: 1, color: p.border),
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 10, 12, 12),
              child: Column(
                children: [
                  _buildServiceActionItem(context, isOutgoingOnly),
                  _SidebarActionItem(
                    icon: Icons.dns_outlined,
                    label: '自建服务设置',
                    onTap: () => showServerSettings(gFFI.dialogManager, (fn) { if (mounted) setState(fn); }),
                  ),
                  if (!bind.isDisableSettings())
                    _SidebarActionItem(
                      icon: Icons.tune_rounded,
                      label: '远程偏好设置',
                      onTap: DesktopTabPage.onAddSetting,
                    ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildServiceActionItem(BuildContext context, bool isOutgoingOnly) {
    if (!isWindows || bind.isDisableInstallation()) {
      return const SizedBox.shrink();
    }
    if (!bind.mainIsInstalled()) {
      return Tooltip(
        message: '安装为 Windows 系统服务后，支持无显示器、锁屏及关闭 mstsc 远程后持续连接',
        child: _SidebarActionItem(
          icon: Icons.install_desktop_rounded,
          label: '安装系统服务',
          onTap: () async {
            await rustDeskWinManager.closeAllSubWindows();
            bind.mainGotoInstall();
          },
        ),
      );
    }
    if (bind.mainIsInstalledLowerVersion()) {
      return Tooltip(
        message: '检测到新版程序，点击升级已安装的 Windows 系统服务',
        child: _SidebarActionItem(
          icon: Icons.system_update_alt_rounded,
          label: '升级系统服务',
          onTap: () async {
            await rustDeskWinManager.closeAllSubWindows();
            bind.mainUpdateMe();
          },
        ),
      );
    }
    if (!isOutgoingOnly &&
        !mainGetBoolOptionSync(kOptionStopService) &&
        !bind.mainIsInstalledDaemon(prompt: false)) {
      return Tooltip(
        message: '系统服务未运行，点击启动后台服务',
        child: _SidebarActionItem(
          icon: Icons.play_circle_outline_rounded,
          label: '启动系统服务',
          onTap: () async {
            await rustDeskWinManager.closeAllSubWindows();
            await start_service(true);
          },
        ),
      );
    }
    return const SizedBox.shrink();
  }

  Widget _buildBrandHeader(BuildContext context) {
    final p = UuPalette.of(context);
    return Row(
      children: [
        ClipRRect(
          borderRadius: BorderRadius.circular(9),
          child: Image.asset(
            'assets/logo.png',
            width: 32,
            height: 32,
            fit: BoxFit.cover,
            errorBuilder: (_, __, ___) => Container(
              width: 32,
              height: 32,
              decoration: BoxDecoration(
                color: p.blue,
                borderRadius: BorderRadius.circular(9),
              ),
              child: const Icon(
                Icons.desktop_windows_rounded,
                size: 17,
                color: Colors.white,
              ),
            ),
          ),
        ),
        const SizedBox(width: 9),
        Expanded(
          child: Text(
            'uuRustDesk',
            style: TextStyle(
              fontSize: 15,
              fontWeight: FontWeight.w700,
              color: p.ink,
            ),
            overflow: TextOverflow.ellipsis,
          ),
        ),
        Obx(() {
          final status = stateGlobal.svcStatus.value;
          if (status == SvcStatus.ready) {
            return UuStatusPill(
              text: '已连接',
              color: p.success,
              background: p.successTint,
              icon: Icons.check_rounded,
              onTap: () => showServerSettings(gFFI.dialogManager, (fn) { if (mounted) setState(fn); }),
            );
          }
          if (status == SvcStatus.connecting) {
            return UuStatusPill(
              text: '连接中',
              color: p.blue,
              background: p.tint,
              icon: Icons.sync_rounded,
              onTap: () => showServerSettings(gFFI.dialogManager, (fn) { if (mounted) setState(fn); }),
            );
          }
          return UuStatusPill(
            text: '未就绪',
            color: p.secondary,
            background: p.neutralTint,
            icon: Icons.settings_outlined,
            onTap: () => showServerSettings(gFFI.dialogManager, (fn) { if (mounted) setState(fn); }),
          );
        }),
      ],
    );
  }

  Widget _buildLocalDeviceCard(BuildContext context) {
    return Consumer<ServerModel>(
      builder: (context, model, _) {
        final p = UuPalette.of(context);
        final rawId = model.serverId.text;
        final displayId = rawId.trim().isEmpty ? '获取中...' : formatUuPeerId(rawId);
        final pwd = model.serverPasswd.text;
        final showOneTime = model.approveMode != 'click' &&
            model.verificationMethod != kUsePermanentPassword;
        return Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: p.page,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: p.border),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    '本机设备',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      color: p.secondary,
                    ),
                  ),
                  Obx(() {
                    final ready = stateGlobal.svcStatus.value == SvcStatus.ready;
                    return UuStatusPill(
                      text: ready ? '就绪' : '连接中',
                      color: ready ? p.success : p.blue,
                      background: ready ? p.successTint : p.tint,
                    );
                  }),
                ],
              ),
              const SizedBox(height: 10),
              Text(
                '设备 ID',
                style: TextStyle(fontSize: 11, color: p.secondary),
              ),
              const SizedBox(height: 4),
              Row(
                children: [
                  Expanded(
                    child: SelectableText(
                      displayId,
                      style: TextStyle(
                        fontSize: 20,
                        fontWeight: FontWeight.w700,
                        letterSpacing: 0.6,
                        color: p.ink,
                      ),
                    ),
                  ),
                  InkWell(
                    borderRadius: BorderRadius.circular(8),
                    onTap: () {
                      if (rawId.trim().isEmpty) return;
                      Clipboard.setData(ClipboardData(text: rawId.trim()));
                      showToast('已复制设备 ID');
                    },
                    child: Container(
                      padding: const EdgeInsets.all(6),
                      decoration: BoxDecoration(
                        color: p.tint,
                        borderRadius: BorderRadius.circular(8),
                      ),
                      child: Icon(
                        Icons.copy_rounded,
                        size: 15,
                        color: p.blue,
                      ),
                    ),
                  ),
                ],
              ),
              Padding(
                padding: EdgeInsets.symmetric(vertical: 10),
                child: Divider(height: 1, color: p.border),
              ),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    '验证密码',
                    style: TextStyle(fontSize: 11, color: p.secondary),
                  ),
                  Row(
                    children: [
                      if (showOneTime) ...[
                        _TinyLinkButton(
                          label: _showPassword ? '隐藏' : '显示',
                          onTap: () =>
                              setState(() => _showPassword = !_showPassword),
                        ),
                        const SizedBox(width: 4),
                        _TinyLinkButton(
                          label: '刷新',
                          onTap: () {
                            bind.mainUpdateTemporaryPassword();
                            showToast('已刷新本机临时密码');
                          },
                        ),
                      ],
                      if (!bind.isDisableSettings()) ...[
                        const SizedBox(width: 4),
                        _TinyLinkButton(
                          label: '设置',
                          onTap: () => DesktopSettingPage.switch2page(
                              SettingsTabKey.safety),
                        ),
                      ],
                    ],
                  ),
                ],
              ),
              const SizedBox(height: 4),
              Text(
                showOneTime
                    ? (_showPassword ? pwd : '••••••••')
                    : '已启用固定密码 / 手动确认',
                style: TextStyle(
                  fontSize: 14,
                  fontWeight: FontWeight.w600,
                  letterSpacing: 1.2,
                  color: p.ink,
                ),
              ),
              const SizedBox(height: 8),
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Padding(
                    padding: EdgeInsets.only(top: 1),
                    child: Icon(
                      Icons.verified_user_outlined,
                      size: 13,
                      color: p.success,
                    ),
                  ),
                  SizedBox(width: 5),
                  Expanded(
                    child: Text(
                      '仅本机校验，绝不上传至服务端',
                      style: TextStyle(
                        fontSize: 11,
                        color: p.secondary,
                        height: 1.3,
                      ),
                    ),
                  ),
                ],
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildAccountCard(BuildContext context) {
    final p = UuPalette.of(context);
    return Obx(() {
      final sync = gFFI.accountSyncModel;
      final loggedIn = sync.isLoggedIn;
      final count = sync.devices.length;
      final isSyncing = sync.syncing.value;

      return Container(
        padding: const EdgeInsets.all(14),
        decoration: BoxDecoration(
          color: p.card,
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: p.border),
        ),
        child: loggedIn
            ? Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      Container(
                        width: 38,
                        height: 38,
                        decoration: BoxDecoration(
                          color: p.tint,
                          borderRadius: BorderRadius.circular(11),
                        ),
                        child: Center(
                          child: Text(
                            sync.username.value.substring(0, 1).toUpperCase(),
                            style: TextStyle(
                              fontSize: 16,
                              fontWeight: FontWeight.w700,
                              color: p.blue,
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              sync.username.value,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 14,
                                fontWeight: FontWeight.w600,
                                color: p.ink,
                              ),
                            ),
                            const SizedBox(height: 2),
                            Text(
                              isSyncing
                                  ? '正在同步设备...'
                                  : '已登录 · 同步 $count 台设备',
                              style: TextStyle(
                                fontSize: 11,
                                color: p.success,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  OutlinedButton.icon(
                    onPressed: () =>
                        changeAccountPasswordDialog(desktopContext: context),
                    icon: const Icon(Icons.lock_outline, size: 14),
                    label: const Text('修改登录密码'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: p.secondary,
                      backgroundColor: p.page,
                      side: BorderSide(color: p.border),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(8),
                      ),
                      minimumSize: const Size(0, 32),
                      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                      textStyle: const TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Row(
                    children: [
                      Expanded(
                        child: InkWell(
                          borderRadius: BorderRadius.circular(8),
                          onTap: isSyncing
                              ? null
                              : () async {
                                  final err = await sync.syncCurrentDevice();
                                  showToast(err ?? '已同步账号设备列表');
                                },
                          child: Container(
                            padding: const EdgeInsets.symmetric(vertical: 7),
                            decoration: BoxDecoration(
                              color: p.tint,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text(
                              '立即同步',
                              textAlign: TextAlign.center,
                              style: TextStyle(
                                fontSize: 12,
                                fontWeight: FontWeight.w600,
                                color: p.blue,
                              ),
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      InkWell(
                        borderRadius: BorderRadius.circular(8),
                        onTap: () async {
                          final confirmed = await showUuConfirmDialog(
                            context,
                            title: '确认退出账号',
                            message:
                                '退出后将停止多端设备列表同步，本机仍可免登录使用自建中转服务。',
                            confirmLabel: '确认退出',
                            destructive: true,
                          );
                          if (!confirmed) return;
                          await sync.logout();
                          showToast('已退出账号，仍可免登录使用中转服务');
                        },
                        child: Container(
                          padding: const EdgeInsets.symmetric(
                              horizontal: 12, vertical: 7),
                          decoration: BoxDecoration(
                            color: p.page,
                            borderRadius: BorderRadius.circular(8),
                          ),
                          child: Text(
                            '退出',
                            style: TextStyle(
                              fontSize: 12,
                              fontWeight: FontWeight.w500,
                              color: p.secondary,
                            ),
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  Container(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                    decoration: BoxDecoration(
                      color: p.page,
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(color: p.border),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                '同账号免密登录本机',
                                style: TextStyle(
                                  fontSize: 12,
                                  fontWeight: FontWeight.w600,
                                  color: p.ink,
                                ),
                              ),
                              SizedBox(height: 1),
                              Text(
                                '允许同一账号的其他设备免输设备密码连接本机',
                                style: TextStyle(
                                  fontSize: 10,
                                  color: p.secondary,
                                ),
                              ),
                            ],
                          ),
                        ),
                        Transform.scale(
                          scale: 0.82,
                          child: Switch(
                            value: sync.allowSameAccountPasswordless.value,
                            activeColor: p.blue,
                            onChanged: (val) async {
                              final err =
                                  await sync.setAllowSameAccountPasswordless(val);
                              if (err != null) {
                                showToast(err);
                              } else if (sync.allowSameAccountPasswordless.value ==
                                  val) {
                                showToast(val
                                    ? '已开启同账号免密远程登录本机'
                                    : '已关闭同账号免密远程登录本机');
                              }
                            },
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              )
            : Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      Container(
                        width: 36,
                        height: 36,
                        decoration: BoxDecoration(
                          color: p.page,
                          borderRadius: BorderRadius.circular(10),
                        ),
                        child: Icon(
                          Icons.person_outline_rounded,
                          size: 19,
                          color: p.secondary,
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              '未登录账号',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w600,
                                color: p.ink,
                              ),
                            ),
                            SizedBox(height: 2),
                            Text(
                              '免登录可用中转，登录同步设备',
                              style: TextStyle(
                                fontSize: 11,
                                color: p.secondary,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  InkWell(
                    borderRadius: BorderRadius.circular(10),
                    onTap: () => showUuAuthDialog(context),
                    child: Container(
                      padding: const EdgeInsets.symmetric(vertical: 8),
                      decoration: BoxDecoration(
                        color: p.tint,
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Text(
                        '登录账号',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          fontSize: 12,
                          fontWeight: FontWeight.w600,
                          color: p.blue,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
      );
    });
  }
}

class _TinyLinkButton extends StatelessWidget {
  final String label;
  final VoidCallback onTap;

  const _TinyLinkButton({required this.label, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return InkWell(
      borderRadius: BorderRadius.circular(6),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 2),
        child: Text(
          label,
          style: TextStyle(
            fontSize: 11,
            fontWeight: FontWeight.w500,
            color: p.blue,
          ),
        ),
      ),
    );
  }
}

class _SidebarActionItem extends StatelessWidget {
  final IconData icon;
  final String label;
  final VoidCallback onTap;

  const _SidebarActionItem({
    required this.icon,
    required this.label,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return InkWell(
      borderRadius: BorderRadius.circular(10),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
        child: Row(
          children: [
            Icon(icon, size: 17, color: p.secondary),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                label,
                style: TextStyle(
                  fontSize: 13,
                  fontWeight: FontWeight.w500,
                  color: p.ink,
                ),
              ),
            ),
            Icon(
              Icons.chevron_right_rounded,
              size: 16,
              color: p.secondary,
            ),
          ],
        ),
      ),
    );
  }
}

/// 桌面端右侧主内容区：同步安卓 HomeView 的「我的设备」极简卡片列表。
class UuDesktopDevicePane extends StatefulWidget {
  const UuDesktopDevicePane({Key? key}) : super(key: key);

  @override
  State<UuDesktopDevicePane> createState() => _UuDesktopDevicePaneState();
}

class _UuDesktopDevicePaneState extends State<UuDesktopDevicePane> {
  final TextEditingController _searchCtrl = TextEditingController();
  late final Peers _recentPeers;
  String _filter = 'all'; // all | online | synced | recent
  String _query = '';
  Timer? _pollTimer;

  @override
  void initState() {
    super.initState();
    _recentPeers = Peers(
      name: 'uu_recent_peers',
      getInitPeers: null,
      loadEvent: 'load_recent_peers',
    );
    _recentPeers.addListener(_onRecentUpdated);
    gFFI.serverModel.serverId.addListener(_onRecentUpdated);
    bind.mainLoadRecentPeers();
    _pollTimer = Timer.periodic(const Duration(seconds: 20), (_) {
      if (gFFI.accountSyncModel.isLoggedIn) {
        gFFI.accountSyncModel.refreshDevices();
      }
      bind.mainLoadRecentPeers();
    });
  }

  void _onRecentUpdated() {
    if (_recentPeers.event == UpdateEvent.load && _recentPeers.peers.isNotEmpty) {
      bind.queryOnlines(ids: _recentPeers.peers.map((p) => p.id).toList());
    }
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    _recentPeers.removeListener(_onRecentUpdated);
    gFFI.serverModel.serverId.removeListener(_onRecentUpdated);
    _recentPeers.dispose();
    _searchCtrl.dispose();
    super.dispose();
  }

  List<_DisplayDevice> _buildMergedDevices(
      List<SyncedDevice> synced, bool loggedIn) {
    final byId = <String, _DisplayDevice>{};

    if (loggedIn) {
      for (final d in synced) {
        if (d.id.isEmpty) continue;
        byId[d.id] = _DisplayDevice(
          id: d.id,
          name: d.displayTitle,
          platform: d.platform,
          online: d.online,
          synced: true,
          recent: false,
          allowSameAccountPasswordless: d.allowSameAccountPasswordless,
        );
      }
    }

    for (final p in _recentPeers.peers) {
      final id = normalizeUuPeerId(p.id);
      if (id.isEmpty) continue;
      final existing = byId[id];
      final localName = p.alias.trim().isNotEmpty
          ? p.alias.trim()
          : (p.hostname.trim().isNotEmpty ? p.hostname.trim() : '');
      if (existing != null) {
        byId[id] = existing.copyWith(
          name: existing.name == formatUuPeerId(id) && localName.isNotEmpty
              ? localName
              : existing.name,
          platform: existing.platform.isEmpty ? p.platform : existing.platform,
          recent: true,
        );
      } else {
        byId[id] = _DisplayDevice(
          id: id,
          name: localName.isNotEmpty ? localName : formatUuPeerId(id),
          platform: p.platform,
          online: p.online,
          synced: false,
          recent: true,
        );
      }
    }

    final q = _query.trim().toLowerCase();
    return byId.values.where((d) {
      if (_filter == 'online' && !d.online) return false;
      if (_filter == 'synced' && !d.synced) return false;
      if (_filter == 'recent' && !d.recent) return false;
      if (q.isNotEmpty) {
        final hay = '${d.name} ${d.id} ${formatUuPeerId(d.id)}'.toLowerCase();
        if (!hay.contains(q)) return false;
      }
      return true;
    }).toList();
  }

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return Container(
      color: p.page,
      padding: const EdgeInsets.fromLTRB(24, 22, 24, 16),
      child: Obx(() {
        final sync = gFFI.accountSyncModel;
        final loggedIn = sync.isLoggedIn;
        final syncedList = sync.devices.toList();
        final devices = _buildMergedDevices(syncedList, loggedIn);
        final localId = normalizeUuPeerId(gFFI.serverModel.serverId.text);
        final localDevices = devices.where((d) => d.id == localId).toList();
        final otherDevices = devices.where((d) => d.id != localId).toList();
        final groupedDevices = <_DisplayDevice?>[
          if (localDevices.isNotEmpty) ...[null, ...localDevices],
          if (otherDevices.isNotEmpty) ...[null, ...otherDevices],
        ];

        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            // 顶部标题与连接按钮
            Row(
              children: [
                Text(
                  '我的设备',
                  style: TextStyle(
                    fontSize: 24,
                    fontWeight: FontWeight.w600,
                    color: p.ink,
                  ),
                ),
                const SizedBox(width: 10),
                UuStatusPill(
                  text: loggedIn
                      ? '账号已同步 · ${syncedList.length} 台'
                      : '未登录 · 仅本机记录',
                  color: loggedIn ? p.blue : p.secondary,
                  background: loggedIn ? p.tint : p.neutralTint,
                ),
                const Spacer(),
                ElevatedButton.icon(
                  onPressed: () => showUuConnectNewDeviceDialog(context),
                  icon: const Icon(Icons.add_rounded, size: 18),
                  label: const Text(
                    '连接新设备',
                    style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                  ),
                  style: ElevatedButton.styleFrom(
                    backgroundColor: p.blue,
                    foregroundColor: Colors.white,
                    elevation: 0,
                    padding: const EdgeInsets.symmetric(
                        horizontal: 16, vertical: 12),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(12),
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 16),

            // 搜索框与筛选标签
            Row(
              children: [
                Expanded(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 340),
                    child: TextField(
                      controller: _searchCtrl,
                      onChanged: (v) => setState(() => _query = v),
                      style:
                          TextStyle(fontSize: 13, color: p.ink),
                      decoration: InputDecoration(
                        hintText: '搜索设备名称或设备 ID...',
                        hintStyle: TextStyle(
                            fontSize: 13, color: p.hint),
                        prefixIcon: Icon(Icons.search_rounded,
                            size: 18, color: p.secondary),
                        filled: true,
                        fillColor: p.card,
                        isDense: true,
                        contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 11),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide:
                              BorderSide(color: p.border),
                        ),
                        enabledBorder: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide:
                              BorderSide(color: p.border),
                        ),
                        focusedBorder: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide: BorderSide(
                              color: p.blue, width: 1.5),
                        ),
                      ),
                    ),
                  ),
                ),
                const SizedBox(width: 12),
                Wrap(
                  spacing: 6,
                  children: [
                    _FilterChip(
                      label: '全部',
                      active: _filter == 'all',
                      onTap: () => setState(() => _filter = 'all'),
                    ),
                    _FilterChip(
                      label: '在线',
                      active: _filter == 'online',
                      onTap: () => setState(() => _filter = 'online'),
                    ),
                    if (loggedIn)
                      _FilterChip(
                        label: '账号同步',
                        active: _filter == 'synced',
                        onTap: () => setState(() => _filter = 'synced'),
                      ),
                    _FilterChip(
                      label: '最近连接',
                      active: _filter == 'recent',
                      onTap: () => setState(() => _filter = 'recent'),
                    ),
                  ],
                ),
              ],
            ),
            const SizedBox(height: 16),

            // 列表分组栏
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Text(
                  '设备列表',
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w600,
                    color: p.ink,
                  ),
                ),
                InkWell(
                  borderRadius: BorderRadius.circular(8),
                  onTap: () async {
                    bind.mainLoadRecentPeers();
                    String? err;
                    if (loggedIn) {
                      err = await sync.refreshDevices();
                    }
                    showToast(err ?? '设备列表与状态已刷新');
                  },
                  child: Padding(
                    padding: EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                    child: Row(
                      children: [
                        Icon(Icons.refresh_rounded,
                            size: 14, color: p.secondary),
                        SizedBox(width: 4),
                        Text(
                          '刷新状态',
                          style: TextStyle(
                              fontSize: 12, color: p.secondary),
                        ),
                      ],
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),

            // 设备列表主卡片
            Expanded(
              child: Container(
                decoration: BoxDecoration(
                  color: p.card,
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: p.border),
                ),
                clipBehavior: Clip.antiAlias,
                child: devices.isEmpty
                    ? _buildEmptyState(context, loggedIn)
                    : ListView.separated(
                        itemCount: groupedDevices.length,
                        separatorBuilder: (_, __) => Padding(
                          padding: EdgeInsets.only(left: 70, right: 16),
                          child: Divider(
                              height: 1,
                              thickness: 1,
                              color: p.border),
                        ),
                        itemBuilder: (_, index) {
                          final device = groupedDevices[index];
                          if (device != null) {
                            return _buildDeviceRow(context, device);
                          }
                          return Padding(
                            padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
                            child: Text(
                              index == 0 && localDevices.isNotEmpty
                                  ? '本机' : '其它设备',
                              style: TextStyle(fontSize: 12, color: p.secondary),
                            ),
                          );
                        },
                      ),
              ),
            ),
            const SizedBox(height: 10),
            Text(
              '提示：点击其它设备即可发起连接；服务端仅同步设备 ID、名称与在线状态，不保存设备验证密码。',
              style: TextStyle(fontSize: 11, color: p.secondary),
            ),
          ],
        );
      }),
    );
  }

  Widget _buildEmptyState(BuildContext context, bool loggedIn) {
    final p = UuPalette.of(context);
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const UuDeviceIconTile(platform: 'windows', size: 62),
            const SizedBox(height: 14),
            Text(
              '暂无设备记录',
              style: TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.w600,
                color: p.ink,
              ),
            ),
            const SizedBox(height: 6),
            Text(
              loggedIn ? '尝试切换筛选条件，或添加新设备' : '免登录可直接连接设备，登录后可同步名下设备',
              style: TextStyle(fontSize: 12, color: p.secondary),
            ),
            const SizedBox(height: 16),
            InkWell(
              borderRadius: BorderRadius.circular(10),
              onTap: () => showUuConnectNewDeviceDialog(context),
              child: Container(
                padding:
                    const EdgeInsets.symmetric(horizontal: 18, vertical: 10),
                decoration: BoxDecoration(
                  color: p.tint,
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Text(
                  '连接新设备',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w600,
                    color: p.blue,
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildDeviceRow(BuildContext context, _DisplayDevice dev) {
    final p = UuPalette.of(context);
    final displayId = formatUuPeerId(dev.id);
    final isLocal = dev.id == normalizeUuPeerId(gFFI.serverModel.serverId.text);
    final canConnect = !isLocal && dev.online;
    return InkWell(
      onTap: canConnect
          ? () => gFFI.accountSyncModel.connectToDevice(context, dev.id)
          : null,
      hoverColor: canConnect ? p.cardHover : Colors.transparent,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 13),
        child: Row(
          children: [
            UuDeviceIconTile(platform: dev.platform, size: 42),
            const SizedBox(width: 14),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Flexible(
                        child: Text(
                          dev.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w600,
                            color: p.ink,
                          ),
                        ),
                      ),
                      if (dev.synced) ...[
                        const SizedBox(width: 8),
                        Container(
                          padding: const EdgeInsets.symmetric(
                              horizontal: 6, vertical: 2),
                          decoration: BoxDecoration(
                            color: p.page,
                            borderRadius: BorderRadius.circular(5),
                            border: Border.all(color: p.border),
                          ),
                          child: Text(
                            '账号同步',
                            style: TextStyle(
                              fontSize: 10,
                              fontWeight: FontWeight.w500,
                              color: p.secondary,
                            ),
                          ),
                        ),
                      ],
                      if (dev.allowSameAccountPasswordless) ...[
                        const SizedBox(width: 6),
                        Container(
                          padding: const EdgeInsets.symmetric(
                              horizontal: 6, vertical: 2),
                          decoration: BoxDecoration(
                            color: p.successTint,
                            borderRadius: BorderRadius.circular(5),
                          ),
                          child: Text(
                            '免密',
                            style: TextStyle(
                              fontSize: 10,
                              fontWeight: FontWeight.w600,
                              color: p.success,
                            ),
                          ),
                        ),
                      ],
                    ],
                  ),
                  const SizedBox(height: 3),
                  Text(
                    '设备 ID $displayId',
                    style: TextStyle(
                      fontSize: 12,
                      color: p.secondary,
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 12),
            UuStatusPill(
              text: dev.online ? '在线' : '离线',
              color: dev.online ? p.success : p.secondary,
              background:
                  dev.online ? p.successTint : p.neutralTint,
            ),
            if (!isLocal) ...[
              const SizedBox(width: 10),
              Tooltip(
                message: dev.online ? '' : '设备已离线，无法连接',
                child: InkWell(
                  borderRadius: BorderRadius.circular(8),
                  mouseCursor: dev.online
                      ? SystemMouseCursors.click
                      : SystemMouseCursors.forbidden,
                  onTap: dev.online
                      ? () =>
                          gFFI.accountSyncModel.connectToDevice(context, dev.id)
                      : null,
                  child: Container(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                    decoration: BoxDecoration(
                      color: dev.online ? p.tint : p.neutralTint,
                      borderRadius: BorderRadius.circular(8),
                    ),
                    child: Text(
                      '连接',
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w600,
                        color: dev.online ? p.blue : p.hint,
                      ),
                    ),
                  ),
                ),
              ),
            ],
            if (dev.synced) ...[
              const SizedBox(width: 6),
              IconButton(
                tooltip: '重命名',
                icon: Icon(Icons.edit_outlined,
                    size: 16, color: p.secondary),
                onPressed: () =>
                    showUuRenameDeviceDialog(context, dev.id, dev.name),
              ),
              IconButton(
                tooltip: '从账号移除',
                icon: Icon(Icons.delete_outline_rounded,
                    size: 16, color: p.secondary),
                onPressed: () async {
                  final confirmed = await showUuConfirmDialog(
                    context,
                    title: '确认移除设备',
                    message:
                        '确定要将「${dev.name}」（ID $displayId）从账号同步列表中移除吗？',
                    confirmLabel: '确认移除',
                    destructive: true,
                  );
                  if (!confirmed) return;
                  final err =
                      await gFFI.accountSyncModel.deleteDevice(dev.id);
                  if (err != null) {
                    showToast(err);
                  } else {
                    showToast('已从账号中移除设备');
                  }
                },
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _FilterChip extends StatelessWidget {
  final String label;
  final bool active;
  final VoidCallback onTap;

  const _FilterChip({
    required this.label,
    required this.active,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return InkWell(
      borderRadius: BorderRadius.circular(8),
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
        decoration: BoxDecoration(
          color: active ? p.tint : Colors.transparent,
          borderRadius: BorderRadius.circular(8),
        ),
        child: Text(
          label,
          style: TextStyle(
            fontSize: 12,
            fontWeight: active ? FontWeight.w600 : FontWeight.w500,
            color: active ? p.blue : p.secondary,
          ),
        ),
      ),
    );
  }
}

class _DisplayDevice {
  final String id;
  final String name;
  final String platform;
  final bool online;
  final bool synced;
  final bool recent;
  final bool allowSameAccountPasswordless;

  const _DisplayDevice({
    required this.id,
    required this.name,
    required this.platform,
    required this.online,
    required this.synced,
    required this.recent,
    this.allowSameAccountPasswordless = false,
  });

  _DisplayDevice copyWith({
    String? name,
    String? platform,
    bool? online,
    bool? synced,
    bool? recent,
    bool? allowSameAccountPasswordless,
  }) {
    return _DisplayDevice(
      id: id,
      name: name ?? this.name,
      platform: platform ?? this.platform,
      online: online ?? this.online,
      synced: synced ?? this.synced,
      recent: recent ?? this.recent,
      allowSameAccountPasswordless:
          allowSameAccountPasswordless ?? this.allowSameAccountPasswordless,
    );
  }
}
