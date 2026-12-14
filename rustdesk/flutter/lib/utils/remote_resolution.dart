import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/widgets.dart';
import 'package:window_size/window_size.dart' as window_size;

import '../common.dart';
import '../models/model.dart';
import '../models/platform_model.dart';

/// Resolves whether follow-controller resolution is active for a peer,
/// honoring per-peer overrides (`'Y'`/`'N'`) before falling back to the global default.
bool resolveFollowControllerEnabled({
  required String peerOptionValue,
  required String defaultOptionValue,
}) {
  if (peerOptionValue == 'Y') return true;
  if (peerOptionValue == 'N') return false;
  return defaultOptionValue == 'Y';
}

/// Parses `bind.mainGetMainDisplay()` JSON into a [Resolution].
Resolution? parseMainDisplayResolution(
  String mainDisplayJson, {
  bool isWeb = false,
}) {
  if (mainDisplayJson.isEmpty) return null;
  try {
    final decoded = json.decode(mainDisplayJson);
    if (decoded is! Map) return null;
    final rawW = decoded['w'];
    final rawH = decoded['h'];
    if (rawW is! num || rawH is! num) return null;
    var w = rawW.toDouble();
    var h = rawH.toDouble();
    if (isWeb) {
      final scale = decoded['scaleFactor'];
      if (scale is num && scale > 0) {
        w /= scale;
        h /= scale;
      }
    }
    final rw = w.round();
    final rh = h.round();
    if (rw <= 0 || rh <= 0) return null;
    return Resolution(rw, rh);
  } catch (e) {
    debugPrint('Failed to decode main display resolution "$mainDisplayJson": $e');
    return null;
  }
}

/// Selects the best remote resolution to follow [controllerResolution].
///
/// Virtual displays accept arbitrary dimensions directly. Otherwise picks an exact match
/// if available, or scores supported modes by aspect ratio similarity, size proximity,
/// and avoiding modes larger than the controller display.
Resolution? selectFollowControllerResolution({
  required Resolution? controllerResolution,
  required List<Resolution> supportedResolutions,
  bool isVirtualDisplay = false,
}) {
  if (controllerResolution == null ||
      controllerResolution.width <= 0 ||
      controllerResolution.height <= 0) {
    return null;
  }
  if (isVirtualDisplay) {
    return Resolution(controllerResolution.width, controllerResolution.height);
  }
  final valid = supportedResolutions
      .where((r) => r.width > 0 && r.height > 0)
      .toList(growable: false);
  if (valid.isEmpty) return null;

  for (final r in valid) {
    if (r.width == controllerResolution.width &&
        r.height == controllerResolution.height) {
      return r;
    }
  }

  final targetLandscape =
      controllerResolution.width >= controllerResolution.height;
  final sameOrientation = valid
      .where((r) => (r.width >= r.height) == targetLandscape)
      .toList(growable: false);
  final candidates = sameOrientation.isNotEmpty ? sameOrientation : valid;

  final targetRatio =
      controllerResolution.width / controllerResolution.height;
  Resolution? best;
  double bestScore = double.infinity;

  for (final r in candidates) {
    final candidateRatio = r.width / r.height;
    final ratioDiff = math.log(candidateRatio / targetRatio).abs();
    final scaleDiff =
        math.log(r.width / controllerResolution.width).abs() +
            math.log(r.height / controllerResolution.height).abs();
    final oversizePenalty =
        (r.width > controllerResolution.width ||
                r.height > controllerResolution.height)
            ? 0.35
            : 0.0;
    final score = ratioDiff * 1.5 + scaleDiff + oversizePenalty;

    if (best == null) {
      best = r;
      bestScore = score;
      continue;
    }
    final scoreDiff = (score - bestScore).abs();
    if (scoreDiff < 1e-6) {
      final area = r.width * r.height;
      final bestArea = best.width * best.height;
      if (area > bestArea || (area == bestArea && r.width > best.width)) {
        best = r;
        bestScore = score;
      }
    } else if (score < bestScore) {
      best = r;
      bestScore = score;
    }
  }
  return best;
}

/// Builds a stable deduplication key for a follow-controller resolution update.
String buildFollowResolutionDedupKey({
  required int display,
  required Resolution controllerResolution,
  required Resolution targetResolution,
}) =>
    '$display:${controllerResolution.width}x${controllerResolution.height}'
    '->${targetResolution.width}x${targetResolution.height}';

/// Resolves the controller screen resolution for the current window or device.
Future<Resolution?> resolveControllerScreenResolution({
  Future<window_size.PlatformWindow> Function()? getWindowInfo,
  String Function()? getMainDisplay,
  bool? isDesktopOverride,
  bool? isWebOverride,
}) async {
  final desktop = isDesktopOverride ?? isDesktop;
  final web = isWebOverride ?? isWeb;
  final mainDisplayFn = getMainDisplay ?? () => bind.mainGetMainDisplay();

  if (!web && desktop) {
    try {
      final window = await (getWindowInfo ?? window_size.getWindowInfo)();
      final screen = window.screen;
      if (screen != null) {
        final w = screen.frame.width.round();
        final h = screen.frame.height.round();
        if (w > 0 && h > 0) {
          return Resolution(w, h);
        }
      }
    } catch (e) {
      debugPrint('Failed to get current screen resolution: $e');
    }
    return parseMainDisplayResolution(mainDisplayFn(), isWeb: false);
  }

  if (web) {
    return parseMainDisplayResolution(mainDisplayFn(), isWeb: true);
  }

  final views = WidgetsBinding.instance.platformDispatcher.views;
  if (views.isNotEmpty) {
    final size = views.first.physicalSize;
    final w = size.width.round();
    final h = size.height.round();
    if (w > 0 && h > 0) {
      return Resolution(w, h);
    }
  }
  return parseMainDisplayResolution(mainDisplayFn(), isWeb: false);
}
