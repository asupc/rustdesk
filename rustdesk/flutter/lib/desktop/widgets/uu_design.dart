import 'package:flutter/material.dart';

/// 同步安卓端 uuRustDesk 视觉规范的设计常量与通用组件。
class UuColors {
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

String normalizeUuPeerId(String raw) {
  return raw.replaceAll(RegExp(r'\s+'), '');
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
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        color: UuColors.tint,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Icon(
        _iconForPlatform(),
        size: size * 0.48,
        color: UuColors.blue,
      ),
    );
  }
}

InputDecoration uuDialogInputDecoration({
  required String hint,
  String? errorText,
}) {
  return InputDecoration(
    hintText: hint,
    hintStyle: const TextStyle(color: UuColors.hint, fontSize: 14),
    errorText: errorText,
    filled: true,
    fillColor: UuColors.fieldFill,
    contentPadding: const EdgeInsets.symmetric(horizontal: 13, vertical: 12),
    border: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide.none,
    ),
    enabledBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: BorderSide.none,
    ),
    focusedBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: const BorderSide(color: UuColors.brand, width: 2),
    ),
    errorBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: const BorderSide(color: UuColors.error, width: 1.5),
    ),
    focusedErrorBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(12),
      borderSide: const BorderSide(color: UuColors.error, width: 2),
    ),
  );
}

/// 同步安卓端 ConnectionDialog 的圆角 24px 弹窗框架（底部双栏分割按钮）。
class UuDialogFrame extends StatelessWidget {
  final String title;
  final String? subtitle;
  final Widget content;
  final String cancelLabel;
  final String confirmLabel;
  final bool busy;
  final VoidCallback onCancel;
  final VoidCallback onConfirm;

  const UuDialogFrame({
    Key? key,
    required this.title,
    this.subtitle,
    required this.content,
    this.cancelLabel = '取消',
    required this.confirmLabel,
    this.busy = false,
    required this.onCancel,
    required this.onConfirm,
  }) : super(key: key);

  @override
  Widget build(BuildContext context) {
    return Dialog(
      backgroundColor: UuColors.card,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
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
                    style: const TextStyle(
                      fontSize: 19,
                      fontWeight: FontWeight.w700,
                      color: Color(0xFF211E2E),
                    ),
                  ),
                  if (subtitle != null && subtitle!.isNotEmpty) ...[
                    const SizedBox(height: 6),
                    Text(
                      subtitle!,
                      textAlign: TextAlign.center,
                      style: const TextStyle(
                        fontSize: 13,
                        color: Color(0xFF585468),
                        height: 1.4,
                      ),
                    ),
                  ],
                  const SizedBox(height: 18),
                  content,
                ],
              ),
            ),
            const Divider(height: 1, thickness: 1, color: UuColors.dialogDivider),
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
                          style: const TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w500,
                            color: Color(0xFF585468),
                          ),
                        ),
                      ),
                    ),
                  ),
                  const VerticalDivider(
                    width: 1,
                    thickness: 1,
                    color: UuColors.dialogDivider,
                  ),
                  Expanded(
                    child: InkWell(
                      borderRadius: const BorderRadius.only(
                        bottomRight: Radius.circular(24),
                      ),
                      onTap: busy ? null : onConfirm,
                      child: Center(
                        child: busy
                            ? const SizedBox(
                                width: 18,
                                height: 18,
                                child: CircularProgressIndicator(
                                  strokeWidth: 2,
                                  color: UuColors.brand,
                                ),
                              )
                            : Text(
                                confirmLabel,
                                style: const TextStyle(
                                  fontSize: 15,
                                  fontWeight: FontWeight.w700,
                                  color: UuColors.brand,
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
