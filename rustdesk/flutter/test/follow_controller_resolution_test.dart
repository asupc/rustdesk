import 'dart:ui';

import 'package:flutter_hbb/models/model.dart';
import 'package:flutter_hbb/utils/remote_resolution.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:window_size/window_size.dart' as window_size;

void main() {
  group('selectFollowControllerResolution', () {
    final commonModes = [
      Resolution(3840, 2160),
      Resolution(2560, 1440),
      Resolution(1920, 1200),
      Resolution(1920, 1080),
      Resolution(1600, 900),
      Resolution(1280, 800),
      Resolution(1280, 720),
    ];

    test('returns exact match when supported', () {
      final res = selectFollowControllerResolution(
        controllerResolution: Resolution(1920, 1080),
        supportedResolutions: commonModes,
      );
      expect(res?.width, 1920);
      expect(res?.height, 1080);
    });

    test('returns controller resolution directly on virtual display', () {
      final res = selectFollowControllerResolution(
        controllerResolution: Resolution(2400, 1080),
        supportedResolutions: commonModes,
        isVirtualDisplay: true,
      );
      expect(res?.width, 2400);
      expect(res?.height, 1080);
    });

    test('selects best-fit 16:9 / 16:10 / 20:9 modes without exceeding bounds',
        () {
      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(2560, 1440),
          supportedResolutions: [
            Resolution(3840, 2160),
            Resolution(1920, 1080),
            Resolution(1280, 720),
          ],
        )?.toString(),
        'Resolution(1920,1080)',
      );

      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(2560, 1600),
          supportedResolutions: [
            Resolution(3840, 2160),
            Resolution(1920, 1200),
            Resolution(1920, 1080),
            Resolution(1600, 900),
          ],
        )?.toString(),
        'Resolution(1920,1200)',
      );

      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(2560, 1600),
          supportedResolutions: [
            Resolution(3840, 2160),
            Resolution(2560, 1440),
            Resolution(1920, 1080),
          ],
        )?.toString(),
        'Resolution(2560,1440)',
      );

      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(2400, 1080),
          supportedResolutions: commonModes,
        )?.toString(),
        'Resolution(1920,1080)',
      );

      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(1440, 900),
          supportedResolutions: commonModes,
        )?.toString(),
        'Resolution(1280,800)',
      );
    });

    test('prefers portrait mode for portrait controller when available', () {
      final res = selectFollowControllerResolution(
        controllerResolution: Resolution(1080, 2400),
        supportedResolutions: [
          Resolution(1920, 1080),
          Resolution(1080, 1920),
          Resolution(720, 1280),
        ],
      );
      expect(res?.toString(), 'Resolution(1080,1920)');

      final fallback = selectFollowControllerResolution(
        controllerResolution: Resolution(1080, 2400),
        supportedResolutions: [
          Resolution(1920, 1080),
          Resolution(1280, 720),
        ],
      );
      expect(fallback, isNotNull);
      expect(fallback!.width > 0 && fallback.height > 0, isTrue);
    });

    test('handles invalid or empty inputs safely', () {
      expect(
        selectFollowControllerResolution(
          controllerResolution: null,
          supportedResolutions: commonModes,
        ),
        isNull,
      );
      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(0, 1080),
          supportedResolutions: commonModes,
        ),
        isNull,
      );
      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(1920, -1),
          supportedResolutions: commonModes,
          isVirtualDisplay: true,
        ),
        isNull,
      );
      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(1920, 1080),
          supportedResolutions: [],
        ),
        isNull,
      );
      expect(
        selectFollowControllerResolution(
          controllerResolution: Resolution(1920, 1080),
          supportedResolutions: [Resolution(0, 0), Resolution(1280, 720)],
        )?.toString(),
        'Resolution(1280,720)',
      );
    });
  });

  test('resolveFollowControllerEnabled handles all override combinations', () {
    const values = ['Y', 'N', ''];
    for (final peer in values) {
      for (final def in values) {
        final expected = peer == 'Y'
            ? true
            : peer == 'N'
                ? false
                : def == 'Y';
        expect(
          resolveFollowControllerEnabled(
            peerOptionValue: peer,
            defaultOptionValue: def,
          ),
          expected,
        );
      }
    }
  });

  test('parseMainDisplayResolution parses desktop, web, and invalid JSON', () {
    expect(parseMainDisplayResolution('')?.toString(), isNull);
    expect(parseMainDisplayResolution('not json')?.toString(), isNull);
    expect(parseMainDisplayResolution('{"w":0,"h":1080}')?.toString(), isNull);
    expect(
      parseMainDisplayResolution('{"w":2560,"h":1440}')?.toString(),
      'Resolution(2560,1440)',
    );
    expect(
      parseMainDisplayResolution(
        '{"w":3840,"h":2160,"scaleFactor":2.0}',
        isWeb: true,
      )?.toString(),
      'Resolution(1920,1080)',
    );
  });

  test(
      'resolveControllerScreenResolution prefers current window screen and falls back safely',
      () async {
    final fromWindow = await resolveControllerScreenResolution(
      isDesktopOverride: true,
      isWebOverride: false,
      getWindowInfo: () async => window_size.PlatformWindow(
        const Rect.fromLTWH(0, 0, 1280, 720),
        1.5,
        window_size.Screen(
          const Rect.fromLTWH(1920, 0, 2560, 1440),
          const Rect.fromLTWH(1920, 0, 2560, 1400),
          1.5,
        ),
      ),
      getMainDisplay: () => '{"w":1920,"h":1080}',
    );
    expect(fromWindow?.toString(), 'Resolution(2560,1440)');

    final fallbackNullScreen = await resolveControllerScreenResolution(
      isDesktopOverride: true,
      isWebOverride: false,
      getWindowInfo: () async => window_size.PlatformWindow(
        const Rect.fromLTWH(0, 0, 1280, 720),
        1.0,
        null,
      ),
      getMainDisplay: () => '{"w":1920,"h":1080}',
    );
    expect(fallbackNullScreen?.toString(), 'Resolution(1920,1080)');

    final fallbackError = await resolveControllerScreenResolution(
      isDesktopOverride: true,
      isWebOverride: false,
      getWindowInfo: () async => throw Exception('window_size unavailable'),
      getMainDisplay: () => '{"w":3440,"h":1440}',
    );
    expect(fallbackError?.toString(), 'Resolution(3440,1440)');
  });
}
