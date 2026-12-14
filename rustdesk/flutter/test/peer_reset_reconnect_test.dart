import 'package:flutter_hbb/models/model.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('shouldSilentlyReconnectOnPeerReset only suppresses first established reset',
      () {
    final t0 = DateTime(2026, 12, 14, 14, 0, 0);

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Reset by the peer',
        hasRetry: true,
        peerInfoSet: true,
        lastSilentResetAt: null,
        now: t0,
      ),
      isTrue,
    );

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Closed manually by the peer',
        hasRetry: false,
        peerInfoSet: true,
        lastSilentResetAt: null,
        now: t0,
      ),
      isFalse,
    );

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Reset by the peer',
        hasRetry: true,
        peerInfoSet: false,
        lastSilentResetAt: null,
        now: t0,
      ),
      isFalse,
    );

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Reset by the peer',
        hasRetry: false,
        peerInfoSet: true,
        lastSilentResetAt: null,
        now: t0,
      ),
      isFalse,
    );

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Reset by the peer',
        hasRetry: true,
        peerInfoSet: true,
        lastSilentResetAt: t0,
        now: t0.add(const Duration(seconds: 6)),
      ),
      isFalse,
    );

    expect(
      shouldSilentlyReconnectOnPeerReset(
        type: 'error',
        title: 'Connection Error',
        text: 'Reset by the peer',
        hasRetry: true,
        peerInfoSet: true,
        lastSilentResetAt: t0,
        now: t0.add(kSilentPeerResetCooldown),
      ),
      isTrue,
    );
  });
}
