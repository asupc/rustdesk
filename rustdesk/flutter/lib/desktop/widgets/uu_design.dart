import 'package:flutter/material.dart';

/// 同步安卓端 uuRustDesk 视觉规范的浅色 / 深色双主题调色板。
class UuPalette {
  final bool isDark;
  final Color page;
  final Color card;
  final Color cardHover;
  final Color ink;
  final Color secondary;
  final Color hint;
  final Color border;
  final Color blue;
  final Color blueHover;
  final Color tint;
  final Color brand;
  final Color brandSoft;
  final Color fieldFill;
  final Color dialogDivider;
  final Color success;
  final Color successTint;
  final Color warning;
  final Color warningTint;
  final Color error;
  final Color errorTint;
  final Color neutralTint;

  const UuPalette({
    required this.isDark,
    required this.page,
    required this.card,
    required this.cardHover,
    required this.ink,
    required this.secondary,
    required this.hint,
    required this.border,
    required this.blue,
    required this.blueHover,
    required this.tint,
    required this.brand,
    required this.brandSoft,
    required this.fieldFill,
    required this.dialogDivider,
    required this.success,
    required this.successTint,
    required this.warning,
    required this.warningTint,
    required this.error,
    required this.errorTint,
    required this.neutralTint,
  });

  static const UuPalette light = UuPalette(
    isDark: false,
    page: Color(0xFFF5F7FA),
    card: Color(0xFFFFFFFF),
    cardHover: Color(0xFFF8FAFD),
    ink: Color(0xFF192333),
    secondary: Color(0xFF566379),
    hint: Color(0xFF6D687D),
    border: Color(0xFFE5EAF1),
    blue: Color(0xFF275BD6),
    blueHover: Color(0xFF1E4BB8),
    tint: Color(0xFFE8F2FF),
    brand: Color(0xFF5149EB),
    brandSoft: Color(0xFFF7F5FF),
    fieldFill: Color(0xFFF5F4F9),
    dialogDivider: Color(0xFFE7E4EF),
    success: Color(0xFF13764A),
    successTint: Color(0xFFE5F4EC),
    warning: Color(0xFF855415),
    warningTint: Color(0xFFFFF1D9),
    error: Color(0xFFAA302C),
    errorTint: Color(0xFFFCEBE9),
    neutralTint: Color(0xFFE9EDF3),
  );

  static const UuPalette dark = UuPalette(
    isDark: true,
    page: Color(0xFF14171F),
    card: Color(0xFF1C202B),
    cardHover: Color(0xFF242A38),
    ink: Color(0xFFF1F5F9),
    secondary: Color(0xFF94A3B8),
    hint: Color(0xFF64748B),
    border: Color(0xFF2B3242),
    blue: Color(0xFF5B8DFF),
    blueHover: Color(0xFF76A0FF),
    tint: Color(0xFF1F2D4A),
    brand: Color(0xFF7C74FF),
    brandSoft: Color(0xFF25243D),
    fieldFill: Color(0xFF252A37),
    dialogDivider: Color(0xFF2E3546),
    success: Color(0xFF34D399),
    successTint: Color(0xFF163229),
    warning: Color(0xFFFBBF24),
    warningTint: Color(0xFF362A14),
    error: Color(0xFFF87171),
    errorTint: Color(0xFF3B1F22),
    neutralTint: Color(0xFF262C3B),
  );

  static UuPalette of(BuildContext context) {
    return Theme.of(context).brightness == Brightness.dark ? dark : light;
  }
}

/// 保留静态常量用于兼容，同时提供 UuColors.of(context) 自动适配深色 / 浅色主题。
class UuColors {
  static UuPalette of(BuildContext context) => UuPalette.of(context);

  static const Color page = Color(0xFFF5F7FA);
  static const Color card = Color(0xFFFFFFFF);
  static const Color ink = Color(0xFF192333);
  static const Color secondary = Color(0xFF566379);
  static const Color hint = Color(0xFF6D687D);
  static const Color border = Color(0xFFE5EAF1);
  static const Color blue = Color(0xFF275BD6);
  static const Color blueHover = Color(0xFF1E4BB8);
  static const Color tint = Color(0xFFE8F2FF);
  static const Color brand = Color(0xFF5149EB);
  static const Color brandSoft = Color(0xFFF7F5FF);
  static const Color fieldFill = Color(0xFFF5F4F9);
  static const Color dialogDivider = Color(0xFFE7E4EF);
  static const Color success = Color(0xFF13764A);
  static const Color successTint = Color(0xFFE5F4EC);
  static const Color warning = Color(0xFF855415);
  static const Color warningTint = Color(0xFFFFF1D9);
  static const Color error = Color(0xFFAA302C);
  static const Color errorTint = Color(0xFFFCEBE9);
  static const Color neutralTint = Color(0xFFE9EDF3);
}

/// 契约 2：去所有空白 -> 取首个 @ 前部分 -> 去末尾 /r 或 \r（不区分大小写）-> trim。
String normalizeUuPeerId(String raw) {
  var s = raw.replaceAll(RegExp(r'\s+'), '');
  final at = s.indexOf('@');
  if (at >= 0) s = s.substring(0, at);
  if (s.length >= 2) {
    final tail = s.substring(s.length - 2).toLowerCase();
    if (tail == '/r' || tail == r'\r') {
      s = s.substring(0, s.length - 2);
    }
  }
  return s.trim();
}

/// 合法设备 ID：规范化后 1..=64 位 ASCII 字母或数字（IP、带 @ 后缀未剥等返回 false）。
bool isValidUuPeerId(String peerId) {
  return RegExp(r'^[A-Za-z0-9]{1,64}$').hasMatch(normalizeUuPeerId(peerId));
}

/// 目标是否为本机 ID 或回环地址（比较前剥离 @server、/r、\r 后缀与空白）。
bool isUuSelfOrLoopbackTarget(String rawId, String myId) {
  final clean = normalizeUuPeerId(rawId);
  if (clean.isEmpty) return false;
  final self = normalizeUuPeerId(myId);
  if (self.isNotEmpty && clean.toLowerCase() == self.toLowerCase()) {
    return true;
  }
  final lower = clean.toLowerCase();
  return lower == 'localhost' ||
      lower == 'localhost.' ||
      lower.startsWith('127.') ||
      lower == '::1' ||
      lower == '0:0:0:0:0:0:0:1' ||
      lower.startsWith('[::1]');
}

String formatUuPeerId(String raw) {
  final clean = normalizeUuPeerId(raw);
  if (clean.length <= 3 || !RegExp(r'^\d+$').hasMatch(clean)) {
    return clean;
  }
  final buf = StringBuffer();
  for (var i = 0; i < clean.length; i++) {
    if (i > 0 && (clean.length - i) % 3 == 0) {
      buf.write(' ');
    }
    buf.write(clean[i]);
  }
  return buf.toString();
}

class UuStatusPill extends StatelessWidget {
  final String text;
  final Color color;
  final Color background;
  final IconData? icon;
  final VoidCallback? onTap;

  const UuStatusPill({
    Key? key,
    required this.text,
    required this.color,
    required this.background,
    this.icon,
    this.onTap,
  }) : super(key: key);

  @override
  Widget build(BuildContext context) {
    final child = Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: background,
        borderRadius: BorderRadius.circular(999),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (icon != null) ...[
            Icon(icon, size: 13, color: color),
            const SizedBox(width: 4),
          ],
          Text(
            text,
            style: TextStyle(
              fontSize: 11,
              fontWeight: FontWeight.w600,
              color: color,
            ),
          ),
        ],
      ),
    );
    if (onTap == null) return child;
    return InkWell(
      borderRadius: BorderRadius.circular(999),
      onTap: onTap,
      child: child,
    );
  }
}

class UuDeviceIconTile extends StatelessWidget {
  final String platform;
  final double size;

  const UuDeviceIconTile({
    Key? key,
    required this.platform,
    this.size = 42,
  }) : super(key: key);

  IconData _iconForPlatform() {
    final p = platform.toLowerCase();
    if (p.contains('android') || p.contains('ios')) {
      return Icons.smartphone_rounded;
    }
    if (p.contains('mac')) {
      return Icons.laptop_mac_rounded;
    }
    if (p.contains('linux')) {
      return Icons.terminal_rounded;
    }
    return Icons.desktop_windows_rounded;
  }

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        color: p.tint,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Icon(
        _iconForPlatform(),
        size: size * 0.48,
        color: p.blue,
      ),
    );
  }
}

InputDecoration uuDialogInputDecoration({
  BuildContext? context,
  required String hint,
  String? errorText,
}) {
  final p = context != null ? UuPalette.of(context) : UuPalette.light;
  return InputDecoration(
    hintText: hint,
    hintStyle: TextStyle(color: p.hint, fontSize: 14),
    errorText: errorText,
    errorStyle: TextStyle(color: p.error, fontSize: 12),
    filled: true,
    fillColor: p.fieldFill,
    contentPadding: const EdgeInsets.symmetric(horizontal: 13, vertical: 12),
    border: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide(color: p.border, width: 1),
    ),
    enabledBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide(color: p.border, width: 1),
    ),
    focusedBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide(color: p.brand, width: 2),
    ),
    errorBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide(color: p.error, width: 1.5),
    ),
    focusedErrorBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide(color: p.error, width: 2),
    ),
  );
}

/// 同步安卓端 ConnectionDialog 的圆角 24px 弹窗框架（底部双栏分割按钮），完整适配深浅色主题。
class UuDialogFrame extends StatelessWidget {
  final String title;
  final String? subtitle;
  final Widget? content;
  final String cancelLabel;
  final String confirmLabel;
  final bool busy;
  final bool destructive;
  final VoidCallback onCancel;
  final VoidCallback onConfirm;

  const UuDialogFrame({
    Key? key,
    required this.title,
    this.subtitle,
    this.content,
    this.cancelLabel = '取消',
    required this.confirmLabel,
    this.busy = false,
    this.destructive = false,
    required this.onCancel,
    required this.onConfirm,
  }) : super(key: key);

  @override
  Widget build(BuildContext context) {
    final p = UuPalette.of(context);
    return Dialog(
      backgroundColor: p.card,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(24),
        side: BorderSide(color: p.border, width: 1),
      ),
      insetPadding: const EdgeInsets.symmetric(horizontal: 24, vertical: 24),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 380),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(24, 24, 24, 20),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    title,
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      fontSize: 19,
                      fontWeight: FontWeight.w700,
                      color: p.ink,
                    ),
                  ),
                  if (subtitle != null && subtitle!.isNotEmpty) ...[
                    const SizedBox(height: 6),
                    Text(
                      subtitle!,
                      textAlign: TextAlign.center,
                      style: TextStyle(
                        fontSize: 13,
                        color: p.secondary,
                        height: 1.4,
                      ),
                    ),
                  ],
                  if (content != null) ...[
                    const SizedBox(height: 18),
                    content!,
                  ],
                ],
              ),
            ),
            Divider(height: 1, thickness: 1, color: p.dialogDivider),
            SizedBox(
              height: 50,
              child: Row(
                children: [
                  Expanded(
                    child: InkWell(
                      borderRadius: const BorderRadius.only(
                        bottomLeft: Radius.circular(24),
                      ),
                      onTap: busy ? null : onCancel,
                      child: Center(
                        child: Text(
                          cancelLabel,
                          style: TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w500,
                            color: p.secondary,
                          ),
                        ),
                      ),
                    ),
                  ),
                  VerticalDivider(
                    width: 1,
                    thickness: 1,
                    color: p.dialogDivider,
                  ),
                  Expanded(
                    child: InkWell(
                      borderRadius: const BorderRadius.only(
                        bottomRight: Radius.circular(24),
                      ),
                      onTap: busy ? null : onConfirm,
                      child: Center(
                        child: busy
                            ? SizedBox(
                                width: 18,
                                height: 18,
                                child: CircularProgressIndicator(
                                  strokeWidth: 2,
                                  color: destructive ? p.error : p.brand,
                                ),
                              )
                            : Text(
                                confirmLabel,
                                style: TextStyle(
                                  fontSize: 15,
                                  fontWeight: FontWeight.w700,
                                  color: destructive ? p.error : p.brand,
                                ),
                              ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 通用二次确认弹窗（自动适配深浅色主题，支持危险操作高亮确认按钮）。
Future<bool> showUuConfirmDialog(
  BuildContext context, {
  required String title,
  required String message,
  String cancelLabel = '取消',
  String confirmLabel = '确认',
  bool destructive = true,
}) async {
  final result = await showDialog<bool>(
    context: context,
    barrierDismissible: true,
    builder: (dialogContext) {
      return UuDialogFrame(
        title: title,
        subtitle: message,
        cancelLabel: cancelLabel,
        confirmLabel: confirmLabel,
        destructive: destructive,
        onCancel: () => Navigator.of(dialogContext).pop(false),
        onConfirm: () => Navigator.of(dialogContext).pop(true),
      );
    },
  );
  return result == true;
}
