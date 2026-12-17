from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseTests(unittest.TestCase):
    def test_unset_allows_generic_host_but_not_bridge(self):
        for mode, status in (('check', 0), ('bridge', 2)):
            result = subprocess.run(['bash', 'build.sh', mode], cwd=ROOT, env={}, capture_output=True)
            self.assertEqual(result.returncode, status, result.stderr)

    def test_self_test_precedes_app_and_approval_precedes_transport(self):
        startup = (ROOT / 'Sources/KiriHost/main.swift').read_text().split('private func launchFolio()', 1)[-1]
        self.assertLess(startup.index('"--self-test"'), startup.index('NSApplication.shared'))
        self.assertLess(startup.index('guard let phone'), startup.index('TransportServer(peer: phone)'))

    def test_pairing(self):
        for ip in ('', '100.63.255.255', '100.128.0.0', '100.64.0.256',
                   '100.64.0.01', '100.64.0.1\n', '100.64.0.1"', 'localhost'):
            self.assertEqual(self.check_ip(ip), 2, ip)
        for ip in ('100.64.0.1', '100.127.255.255'):
            self.assertEqual(self.check_ip(ip), 0, ip)

    def check_ip(self, ip):
        return subprocess.run(['bash', 'build.sh', 'check'], cwd=ROOT,
                              env={'FOLIO_PHONE_IP': ip}, capture_output=True).returncode

    def test_no_synthetic_startup_display(self):
        main = (ROOT / 'Sources/KiriHost/main.swift').read_text()
        self.assertNotIn('pendingLayout = ResizeRequest(', main)
        self.assertIn('self?.pendingLayout = nil', main)
