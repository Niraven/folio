"""Source-level regression checks. These do not replace macOS runtime tests."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = (ROOT / 'Sources/KiriHost/main.swift').read_text()
TRANSPORT = (ROOT / 'Sources/KiriHost/TransportServer.swift').read_text()
CAPTURE = (ROOT / 'Sources/KiriHost/CaptureEncodePipeline.swift').read_text()
PACKAGE = (ROOT / 'Info.plist').read_text()


class ReliabilitySourceTests(unittest.TestCase):
    def test_key_revision_matches_pointer(self):
        key = MAIN.split('case .inputKey:', 1)[1].split('case .releaseAllInput:', 1)[0]
        self.assertIn('frame.layoutRev == currentLayoutRev', key)

    def test_startup_retries_are_bounded_and_generation_guarded(self):
        self.assertIn('startupAttempts < 3', MAIN)
        self.assertIn('generation == epoch, pendingLayout == nil', MAIN)
        self.assertIn('Task.sleep(for: .milliseconds(500))', MAIN)

    def test_control_buffer_bounded_and_watchdog_disconnects(self):
        self.assertIn('maxControlBufferBytes', TRANSPORT)
        self.assertIn('data.count <= Self.maxControlBufferBytes - self.rxBuffer.count', TRANSPORT)
        watchdog = TRANSPORT.split('private func startHeartbeatWatchdog()', 1)[1]
        self.assertIn('self.disconnect()', watchdog)

    def test_dimensions_have_diagnostic(self):
        self.assertIn('Capture dimensions mismatch', CAPTURE)
        self.assertIn('CVPixelBufferGetWidth(pixel)', CAPTURE)
        self.assertIn('CVPixelBufferGetHeight(pixel)', CAPTURE)

    def test_package_and_permission_and_fold_restrictions_unchanged(self):
        self.assertIn('<string>dev.folio.host</string>', PACKAGE)
        self.assertEqual(MAIN.count('CGRequestScreenCaptureAccess()'), 1)
        self.assertIn('IPv4Address(peerIP)', TRANSPORT)
        self.assertIn('private let peerIP: String', TRANSPORT)
        self.assertEqual(TRANSPORT.count('guard allowed(conn) else { conn.cancel(); return }'), 2)
        bridge = (ROOT / 'bridge/Sources/FolioMicBridge/main.swift').read_text()
        self.assertIn('sender.sin_addr.s_addr == peer.s_addr', bridge)
        self.assertIn('let prefix = peerIP + "."', bridge)


if __name__ == '__main__':
    unittest.main()