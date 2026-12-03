"""Unit tests verifying shared host_memory_limits parity across quick_test and public_check."""
import os
from pathlib import Path
import sys
import unittest
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
CI_DIR = TOOLS_DIR.parent / 'ci'
for p in (str(TOOLS_DIR), str(CI_DIR)):
    if p not in sys.path:
        sys.path.insert(0, p)

import host_memory_limits  # noqa: E402
import public_check  # noqa: E402
import quick_test  # noqa: E402


class HostMemoryLimitsParityTest(unittest.TestCase):
    def test_quick_test_and_public_check_share_exact_functions(self):
        self.assertIs(host_memory_limits.detect_total_memory_gib, quick_test.detect_total_memory_gib)
        self.assertIs(host_memory_limits.detect_total_memory_gib, public_check.detect_total_memory_gib)
        self.assertIs(host_memory_limits.memory_concurrency_limits, quick_test.memory_concurrency_limits)
        self.assertIs(host_memory_limits.memory_concurrency_limits, public_check.memory_concurrency_limits)
        self.assertIs(host_memory_limits.allocate_module_test_forks, quick_test.allocate_module_test_forks)
        self.assertIs(host_memory_limits.allocate_module_test_forks, public_check.allocate_module_test_forks)

    def test_cloud_tier_aligned_across_quick_test_and_public_check(self):
        cloud_qt = quick_test.memory_concurrency_limits(32.0, cloud=True)
        cloud_pc = public_check.memory_concurrency_limits(32.0, cloud=True)
        self.assertEqual(cloud_qt, cloud_pc)
        self.assertEqual('cloud', cloud_qt['tier'])
        self.assertEqual(1, cloud_qt['maxTestForks'])
        self.assertEqual(4, cloud_qt['maxBuildWorkers'])
        self.assertEqual(4, cloud_qt['maxTestWorkers'])
        self.assertEqual(2, cloud_qt['maxScenarioWorkers'])
        self.assertEqual(1, quick_test.default_test_forks(16, memory_gib=32.0, cloud=True))
        self.assertEqual(1, public_check.default_test_forks(cpu_count=16, memory_gib=32.0, cloud=True))

    def test_env_override_and_all_ram_tiers(self):
        with mock.patch.dict(os.environ, {'REFORGE_HOST_MEMORY_GIB': '16.5'}, clear=False):
            self.assertEqual(16.5, host_memory_limits.detect_total_memory_gib())
            limits = host_memory_limits.memory_concurrency_limits(cloud=False)
            self.assertEqual('low-ram', limits['tier'])
            self.assertEqual(2, limits['maxTestForks'])
            self.assertEqual(3, limits['maxResidentJvms'])
        self.assertEqual(1, host_memory_limits.memory_concurrency_limits(12.0, cloud=False)['maxTestForks'])
        self.assertEqual(2, host_memory_limits.memory_concurrency_limits(18.0, cloud=False)['maxTestForks'])
        self.assertEqual(3, host_memory_limits.memory_concurrency_limits(24.0, cloud=False)['maxTestForks'])
        self.assertEqual(4, host_memory_limits.memory_concurrency_limits(32.0, cloud=False)['maxTestForks'])

    def test_shared_module_registered_in_public_source_closure(self):
        self.assertIn('host_memory_limits.py', public_check._EXPLICIT_TOOL_NAMES)
        self.assertIn('test_host_memory_limits.py', public_check._EXPLICIT_TOOL_NAMES)


if __name__ == '__main__':
    unittest.main()
