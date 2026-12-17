"""Source-level regression guards; these do not exercise macOS capture or TCC."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2] / 'Sources' / 'KiriHost'


class VideoGuards(unittest.TestCase):
    def test_capture_matches_only_requested_display_and_mode(self):
        source = (ROOT / 'CaptureEncodePipeline.swift').read_text()
        self.assertIn('$0.displayID == displayID', source)
        self.assertIn('CGDisplayPixelsWide(displayID) == width', source)
        self.assertIn('CGDisplayPixelsHigh(displayID) == height', source)
        self.assertIn('CGDisplayIsInMirrorSet(displayID) == 0', source)
        self.assertNotIn('content.displays.first!', source)

    def test_stale_revisions_and_recovery_are_guarded(self):
        source = (ROOT / 'main.swift').read_text()
        self.assertIn('frame.layoutRev < clientRevision', source)
        self.assertIn('frame.layoutRev == clientRevision', source)
        self.assertIn('self.recoveryAttempts < 3', source)
        self.assertIn('guard generation == epoch else', source)

    def test_permission_poll_does_not_repeat_request(self):
        source = (ROOT / 'main.swift').read_text()
        start = source.index('private func waitForScreenRecording')
        end = source.index('private func scheduleLayout', start)
        method = source[start:end]
        self.assertEqual(method.count('CGRequestScreenCaptureAccess()'), 1)
        self.assertIn('while !Task.isCancelled', method)
        self.assertIn('CGPreflightScreenCaptureAccess()', method)

    def test_keyframe_and_capture_recovery_guards_exist(self):
        source = (ROOT / 'CaptureEncodePipeline.swift').read_text()
        self.assertIn('self.pendingForceIdr = true', source)
        self.assertIn('!force || key', source)
        self.assertIn('self.failCapture()', source)
        self.assertIn('guard !self.usedSoftwareFallback', source)
        transport = (ROOT / 'TransportServer.swift').read_text()
        self.assertIn('!self.needsKeyframe || unit.isKeyframe', transport)


if __name__ == '__main__':
    unittest.main()