"""Unit tests verifying adaptive intensity tiers, Windows Job Object cap, and pool throttling."""
import ctypes
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
CI_DIR = TOOLS_DIR.parent / 'ci'
for p in (str(TOOLS_DIR), str(CI_DIR)):
    if p not in sys.path:
        sys.path.insert(0, p)

import host_memory_limits  # noqa: E402
import public_check  # noqa: E402
import public_scenarios  # noqa: E402
import quick_test  # noqa: E402
import workflow  # noqa: E402


class HostMemoryLimitsParityTest(unittest.TestCase):
    def test_quick_test_and_public_check_share_exact_functions(self):
        self.assertIs(host_memory_limits.detect_total_memory_gib, quick_test.detect_total_memory_gib)
        self.assertIs(host_memory_limits.detect_total_memory_gib, public_check.detect_total_memory_gib)
        self.assertIs(host_memory_limits.memory_concurrency_limits, quick_test.memory_concurrency_limits)
        self.assertIs(host_memory_limits.memory_concurrency_limits, public_check.memory_concurrency_limits)
        self.assertIs(host_memory_limits.allocate_module_test_forks, quick_test.allocate_module_test_forks)
        self.assertIs(host_memory_limits.allocate_module_test_forks, public_check.allocate_module_test_forks)
        self.assertIs(host_memory_limits.resolve_test_intensity, quick_test.resolve_test_intensity)
        self.assertIs(host_memory_limits.resolve_test_intensity, public_check.resolve_test_intensity)

    def test_cloud_tier_aligned_across_quick_test_and_public_check(self):
        cloud_qt = quick_test.memory_concurrency_limits(32.0, cloud=True)
        cloud_pc = public_check.memory_concurrency_limits(32.0, cloud=True)
        self.assertEqual(cloud_qt, cloud_pc)
        self.assertEqual('cloud', cloud_qt['tier'])
        self.assertEqual('cloud', cloud_qt['effective'])
        self.assertIsNone(cloud_qt['cpuCapPercent'])
        self.assertEqual(1, cloud_qt['maxTestForks'])
        self.assertEqual(4, cloud_qt['maxBuildWorkers'])
        self.assertEqual(4, cloud_qt['maxTestWorkers'])
        self.assertEqual(2, cloud_qt['maxScenarioWorkers'])
        self.assertEqual(1, quick_test.default_test_forks(16, memory_gib=32.0, cloud=True))
        self.assertEqual(1, public_check.default_test_forks(cpu_count=16, memory_gib=32.0, cloud=True))

    def test_five_intensity_states_and_sensor_overrides(self):
        base_env = {
            'REFORGE_TEST_INTENSITY': 'auto',
            'REFORGE_HOST_MEMORY_GIB': '32',
            'REFORGE_HOST_AVAIL_MEMORY_GIB': '18',
            'REFORGE_HOST_ON_BATTERY': '0',
            'REFORGE_HOST_POWER_SAVER': '0',
        }
        with mock.patch.dict(os.environ, base_env, clear=False):
            # AC + sufficient RAM defaults to balanced (never auto-full)
            bal = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('balanced', bal['effective'])
            self.assertEqual('ac-default-balanced', bal['reason'])
            self.assertEqual(65, bal['cpuCapPercent'])
            self.assertEqual(8, bal['maxBuildWorkers'])
            self.assertEqual(6, bal['maxTestWorkers'])
            self.assertEqual(3, bal['maxTestForks'])
            self.assertEqual(4, bal['maxResidentJvms'])
            self.assertEqual(4, bal['maxScenarioWorkers'])

            # Explicit full
            full = host_memory_limits.resolve_test_intensity('full', cloud=False)
            self.assertEqual('full', full['effective'])
            self.assertEqual(85, full['cpuCapPercent'])
            self.assertEqual(12, full['maxBuildWorkers'])
            self.assertEqual(8, full['maxTestWorkers'])
            self.assertEqual(4, full['maxTestForks'])
            self.assertEqual(8, full['maxResidentJvms'])
            self.assertEqual(8, full['maxScenarioWorkers'])

            # Explicit eco
            eco = host_memory_limits.resolve_test_intensity('eco', cloud=False)
            self.assertEqual('eco', eco['effective'])
            self.assertEqual(45, eco['cpuCapPercent'])
            self.assertEqual(4, eco['maxBuildWorkers'])
            self.assertEqual(3, eco['maxTestWorkers'])
            self.assertEqual(2, eco['maxTestForks'])
            self.assertEqual(2, eco['maxResidentJvms'])
            self.assertEqual(2, eco['maxScenarioWorkers'])

            # Cloud locks to cloud even when full requested
            cloud = host_memory_limits.resolve_test_intensity('full', cloud=True)
            self.assertEqual('cloud', cloud['effective'])
            self.assertIsNone(cloud['cpuCapPercent'])

        # Auto -> eco triggers: battery, power saver, total <= 16 GiB, avail < 8 GiB
        with mock.patch.dict(os.environ, {**base_env, 'REFORGE_HOST_ON_BATTERY': '1'}, clear=False):
            p = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('eco', p['effective'])
            self.assertEqual('battery-power', p['reason'])

        with mock.patch.dict(os.environ, {**base_env, 'REFORGE_HOST_POWER_SAVER': 'true'}, clear=False):
            p = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('eco', p['effective'])
            self.assertEqual('power-saver', p['reason'])

        with mock.patch.dict(os.environ, {**base_env, 'REFORGE_HOST_MEMORY_GIB': '16'}, clear=False):
            self.assertEqual(16.0, host_memory_limits.detect_total_memory_gib())
            p = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('eco', p['effective'])
            self.assertEqual('low-total-memory', p['reason'])
            self.assertEqual(2, p['maxTestForks'])

        with mock.patch.dict(os.environ, {**base_env, 'REFORGE_HOST_MEMORY_GIB': '12'}, clear=False):
            p = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('eco', p['effective'])
            self.assertEqual(1, p['maxTestForks'])
            self.assertEqual(2, p['maxBuildWorkers'])

        with mock.patch.dict(os.environ, {**base_env, 'REFORGE_HOST_AVAIL_MEMORY_GIB': '7.5'}, clear=False):
            self.assertEqual(7.5, host_memory_limits.detect_available_memory_gib())
            p = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('eco', p['effective'])
            self.assertEqual('low-available-memory', p['reason'])

        with self.assertRaises(ValueError):
            host_memory_limits.normalize_test_intensity('turbo')

    def test_windows_job_object_creation_and_graceful_fallback(self):
        # Non-Windows degrades silently
        non_win = host_memory_limits.WindowsCpuCapJob(65, is_windows=False)
        self.assertFalse(non_win.applied)
        self.assertEqual('non-windows-platform', non_win.reason)
        self.assertFalse(non_win.assign_pid(os.getpid()))
        non_win.close()

        # No cap requested degrades cleanly
        no_cap = host_memory_limits.WindowsCpuCapJob(None, is_windows=True)
        self.assertFalse(no_cap.applied)
        self.assertEqual('no-cap-requested', no_cap.reason)

        # Simulated SetInformationJobObject failure closes handle and degrades cleanly
        # (also verify POSIX/Linux runners lacking ctypes.get_last_error still report set-cpu-rate-failed:0)
        fake_k32 = mock.MagicMock()
        fake_k32.CreateJobObjectW.return_value = 999
        fake_k32.SetInformationJobObject.return_value = 0
        with mock.patch.object(host_memory_limits, '_win_last_error', return_value=0):
            failed_job = host_memory_limits.WindowsCpuCapJob(65, is_windows=True, kernel32_loader=lambda: fake_k32)
        self.assertFalse(failed_job.applied)
        self.assertTrue(failed_job.reason.startswith('set-cpu-rate-failed:'))
        fake_k32.CloseHandle.assert_called_once_with(999)

        # Simulated SetInformationJobObject raising exception closes handle cleanly
        err_k32 = mock.MagicMock()
        err_k32.CreateJobObjectW.return_value = 888
        err_k32.SetInformationJobObject.side_effect = RuntimeError('boom')
        exc_job = host_memory_limits.WindowsCpuCapJob(65, is_windows=True, kernel32_loader=lambda: err_k32)
        self.assertFalse(exc_job.applied)
        self.assertIn('exception:RuntimeError', exc_job.reason)
        err_k32.CloseHandle.assert_called_once_with(888)

        # Simulated success verifies ControlFlags == 0x5, CpuRate == 6500, and ONLY info class 15 (never KILL_ON_JOB_CLOSE)
        captured_info = {}
        ok_k32 = mock.MagicMock()
        ok_k32.CreateJobObjectW.return_value = 1234

        def capture_set_info(handle, info_class, ptr, size):
            captured_info['class'] = info_class
            captured_info['size'] = size
            raw = (ctypes.c_uint32 * 2).from_address(ctypes.addressof(ptr._obj))
            captured_info['flags'] = raw[0]
            captured_info['rate'] = raw[1]
            return 1

        ok_k32.SetInformationJobObject.side_effect = capture_set_info
        ok_k32.OpenProcess.return_value = 5678
        ok_k32.AssignProcessToJobObject.return_value = 1
        with host_memory_limits.WindowsCpuCapJob(65, is_windows=True, kernel32_loader=lambda: ok_k32) as ok_job:
            self.assertTrue(ok_job.applied)
            self.assertEqual('ok', ok_job.reason)
            self.assertEqual(1, ok_k32.SetInformationJobObject.call_count)
            self.assertEqual(host_memory_limits.WindowsCpuCapJob.JOB_OBJECT_CPU_RATE_CONTROL_INFORMATION, captured_info['class'])
            self.assertEqual(0x5, captured_info['flags'])
            self.assertEqual(6500, captured_info['rate'])
            self.assertTrue(ok_job.assign_pid(4242))
            self.assertEqual(1, ok_job.status()['assignedCount'])
            # AssignProcessToJobObject rejection must report cpuCapApplied=False with reason
            ok_k32.AssignProcessToJobObject.return_value = 0
            controls = host_memory_limits.apply_child_process_controls(4243, job_object=ok_job)
            self.assertFalse(controls['cpuCapApplied'])
            self.assertFalse(controls['jobAssigned'])
            self.assertTrue(controls['cpuCapReason'].startswith('assign-process-failed:'))
            with tempfile.TemporaryDirectory(prefix='reforge-step-assign-fail-') as tmp:
                receipt = workflow.execute_step(
                    [sys.executable, '-B', '-c', 'print("ok")'],
                    tmp, Path(tmp) / 'step', job_object=ok_job,
                )
                self.assertTrue(receipt['passed'])
                self.assertFalse(receipt['cpuCapApplied'])
                self.assertTrue(receipt['cpuCapReason'].startswith('assign-process-failed:'))
        ok_k32.CloseHandle.assert_any_call(1234)

        # Real Windows smoke check when running on Windows
        if os.name == 'nt':
            with host_memory_limits.cpu_cap_context(65) as real_job:
                self.assertTrue(real_job.applied, real_job.reason)
                self.assertIs(real_job, host_memory_limits.current_cpu_cap_job())

    def test_multithreaded_cpu_cap_context_isolates_worker_thread_jobs_from_siblings(self):
        def make_k32(handle_id):
            k = mock.MagicMock()
            k.CreateJobObjectW.return_value = handle_id
            k.SetInformationJobObject.return_value = 1
            k.OpenProcess.return_value = 9001
            k.AssignProcessToJobObject.return_value = 1
            return k

        entered_a = threading.Event()
        release_a = threading.Event()
        seen_by_b_during = []
        seen_by_b_after = []

        with host_memory_limits.cpu_cap_context(65, is_windows=True, kernel32_loader=lambda: make_k32(100)) as root_job:
            def thread_a():
                with host_memory_limits.cpu_cap_context(45, is_windows=True, kernel32_loader=lambda: make_k32(200)) as inner_job:
                    self.assertIs(inner_job, host_memory_limits.current_cpu_cap_job())
                    entered_a.set()
                    release_a.wait(timeout=5)

            def thread_b():
                entered_a.wait(timeout=5)
                seen_by_b_during.append(host_memory_limits.current_cpu_cap_job())
                release_a.set()

            ta = threading.Thread(target=thread_a)
            tb = threading.Thread(target=thread_b)
            ta.start()
            tb.start()
            ta.join(timeout=5)
            tb.join(timeout=5)
            seen_by_b_after.append(host_memory_limits.current_cpu_cap_job())

            self.assertIs(root_job, seen_by_b_during[0])
            self.assertIs(root_job, seen_by_b_after[0])
            self.assertFalse(root_job._closed)
            self.assertTrue(root_job.assign_pid(7777))

    def test_below_normal_priority_flags_and_formal_opt_out(self):
        self.assertTrue(host_memory_limits.default_below_normal_priority(cloud=False, formal=False))
        self.assertFalse(host_memory_limits.default_below_normal_priority(cloud=True, formal=False))
        self.assertFalse(host_memory_limits.default_below_normal_priority(cloud=False, formal=True))

        below_flag = getattr(subprocess, 'BELOW_NORMAL_PRIORITY_CLASS', 0x00004000)
        win_on = host_memory_limits.subprocess_priority_options(is_windows=True, below_normal=True)
        win_off = host_memory_limits.subprocess_priority_options(is_windows=True, below_normal=False)
        self.assertTrue(bool(win_on['creationflags'] & below_flag))
        self.assertFalse(bool(win_off['creationflags'] & below_flag))

    def test_persistent_scenario_pool_adaptive_debounce_and_jvm_thread_caps(self):
        samples = iter([
            # 1 low-mem sample -> no shrink yet
            dict(availGiB=3.5, memoryLoadPercent=90, onBattery=False, powerSaver=False),
            # Healthy resets streak
            dict(availGiB=12.0, memoryLoadPercent=60, onBattery=False, powerSaver=False),
            # 2 consecutive low-mem samples -> shrink 4 -> 2
            dict(availGiB=3.8, memoryLoadPercent=85, onBattery=False, powerSaver=False),
            dict(availGiB=3.2, memoryLoadPercent=89, onBattery=False, powerSaver=False),
            # 4..10 GiB hysteresis band keeps throttled state and resets recovery streak
            dict(availGiB=6.5, memoryLoadPercent=72, onBattery=False, powerSaver=False),
            # 2 healthy samples -> still throttled (need 3 consecutive)
            dict(availGiB=11.0, memoryLoadPercent=55, onBattery=False, powerSaver=False),
            dict(availGiB=11.5, memoryLoadPercent=54, onBattery=False, powerSaver=False),
            # 3rd healthy sample -> recover 2 -> 4
            dict(availGiB=12.0, memoryLoadPercent=50, onBattery=False, powerSaver=False),
            # 2 consecutive dwMemoryLoad >= 88% samples (even if availGiB >= 4) -> shrink 4 -> 2
            dict(availGiB=5.0, memoryLoadPercent=88, onBattery=False, powerSaver=False),
            dict(availGiB=5.0, memoryLoadPercent=91, onBattery=False, powerSaver=False),
            # Immediate drop on battery (already at 2, stays 2 without duplicate count)
            dict(availGiB=16.0, memoryLoadPercent=40, onBattery=True, powerSaver=False),
        ])
        with tempfile.TemporaryDirectory(prefix='reforge-pool-debounce-') as tmp:
            repo = Path(tmp) / 'repo'
            dist = Path(tmp) / 'dist'
            out = Path(tmp) / 'out'
            (repo / 'SimulationTest/tools').mkdir(parents=True)
            (dist / 'lib').mkdir(parents=True)
            out.mkdir(parents=True)
            with public_scenarios.PersistentScenarioWorkerPool(
                repo, dist, workers=4, adaptive=False, eco_workers=2, sensor_fn=lambda: next(samples),
            ) as pool:
                for flag in host_memory_limits.TEST_JVM_THREAD_CAP_ARGS:
                    self.assertIn(flag, pool.jvm_argv)
                self.assertEqual(4, pool.poll_once())
                self.assertEqual(4, pool.poll_once())
                self.assertEqual(4, pool.poll_once())
                self.assertEqual(2, pool.poll_once())
                self.assertEqual(2, pool.poll_once())  # hysteresis 6.5 GiB
                self.assertEqual(2, pool.poll_once())
                self.assertEqual(2, pool.poll_once())
                self.assertEqual(4, pool.poll_once())
                self.assertEqual(4, pool.poll_once())  # 1st high load
                self.assertEqual(2, pool.poll_once())  # 2nd high load -> shrink
                self.assertEqual(2, pool.poll_once())  # battery while already eco
                stats = pool.adaptive_stats()
                self.assertEqual(2, stats['throttleDownCount'])
                self.assertEqual(1, stats['throttleUpCount'])
                self.assertEqual(2, stats['minEffectiveWorkers'])
                self.assertEqual(2, stats['currentEffectiveWorkers'])
                # Verify run_scenarios persists adaptiveThrottling into scenario-execution.json
                res = public_scenarios.run_scenarios(
                    repo, out, [], dist, 4, 30, lambda _: None, lambda *a: None, shared_worker_pool=pool,
                )
                saved = json.loads((out / 'scenario-execution.json').read_text(encoding='utf8'))
                self.assertEqual(stats, res['adaptiveThrottling'])
                self.assertEqual(stats, saved['adaptiveThrottling'])

    def test_allocate_module_test_forks_respects_max_concurrent_tasks_top_k_invariant(self):
        weights = {'core': 410, 'client': 213, 'tools': 64, 'pc': 16}
        # balanced: maxResidentJvms=4, maxConcurrentTestTasks=2, per_cap=3 -> top-2 concurrent JVMs <= 4
        bal = host_memory_limits.allocate_module_test_forks(
            weights, 3, is_cloud=False, max_resident_jvms=4, module_weights=weights, max_concurrent_tasks=2,
        )
        self.assertEqual({'core': 2, 'client': 2, 'tools': 2, 'pc': 1}, bal)
        self.assertLessEqual(sum(sorted(bal.values(), reverse=True)[:2]), 4)

        # full weighted: maxResidentJvms=8, maxConcurrentTestTasks=3, per_cap=4 -> core=4, client=3, tools=1, pc=1
        full_w = host_memory_limits.allocate_module_test_forks(
            weights, 4, is_cloud=False, max_resident_jvms=8, module_weights=weights, max_concurrent_tasks=3,
        )
        self.assertEqual({'core': 4, 'client': 3, 'tools': 1, 'pc': 1}, full_w)
        self.assertLessEqual(sum(sorted(full_w.values(), reverse=True)[:3]), 8)

        # full unweighted: round-robin by priority -> core=3, client=3, tools=2, pc=1 (top-3 == 8)
        full_u = host_memory_limits.allocate_module_test_forks(
            tuple(weights), 4, is_cloud=False, max_resident_jvms=8, max_concurrent_tasks=3,
        )
        self.assertEqual({'core': 3, 'client': 3, 'tools': 2, 'pc': 1}, full_u)
        self.assertLessEqual(sum(sorted(full_u.values(), reverse=True)[:3]), 8)

        # eco: maxResidentJvms=2, maxConcurrentTestTasks=1, per_cap=2 -> only 1 task runs at a time, top-1 == 2
        eco = host_memory_limits.allocate_module_test_forks(
            weights, 2, is_cloud=False, max_resident_jvms=2, module_weights=weights, max_concurrent_tasks=1,
        )
        self.assertEqual({'core': 2, 'client': 2, 'tools': 2, 'pc': 1}, eco)
        self.assertLessEqual(sum(sorted(eco.values(), reverse=True)[:1]), 2)

    def test_shared_module_registered_in_public_source_closure(self):
        self.assertIn('host_memory_limits.py', public_check._EXPLICIT_TOOL_NAMES)
        self.assertIn('test_host_memory_limits.py', public_check._EXPLICIT_TOOL_NAMES)
        self.assertIn('research', host_memory_limits._MODULE_FORK_PRIORITY)

    def test_dual_factor_physical_memory_hard_clamp_15_8_16_2_32_0_and_low_avail(self):
        # 1) 15.8 GiB & 16.2 GiB (16 GB hosts with BIOS/iGPU carve-out or cloud slight over-report):
        #    auto -> eco; even explicit balanced/full clamps maxConcurrentTestTasks=1, maxBuildWorkers<=3, resident<=2
        for total_gib in (15.8, 16.2):
            auto_hi_avail = host_memory_limits.resolve_test_intensity(
                'auto', cloud=False, memory_gib=total_gib, avail_memory_gib=10.5, on_battery=False, power_saver=False,
            )
            self.assertEqual('eco', auto_hi_avail['effective'])
            self.assertEqual('low-total-memory', auto_hi_avail['reason'])
            self.assertEqual(1, auto_hi_avail['maxConcurrentTestTasks'])
            self.assertEqual(2, auto_hi_avail['maxTestForks'])
            self.assertEqual(2, auto_hi_avail['maxResidentJvms'])
            self.assertEqual(3, auto_hi_avail['maxBuildWorkers'])

            # Explicit full on <= 16.5 GiB with moderate avail (< 9.0 GiB) clamps perModuleMaxForks to 1
            full_mid_avail = host_memory_limits.resolve_test_intensity(
                'full', cloud=False, memory_gib=total_gib, avail_memory_gib=8.2, on_battery=False, power_saver=False,
            )
            self.assertEqual('full', full_mid_avail['effective'])
            self.assertEqual(1, full_mid_avail['maxConcurrentTestTasks'])
            self.assertEqual(1, full_mid_avail['maxTestForks'])
            self.assertLessEqual(full_mid_avail['maxResidentJvms'], 2)
            self.assertEqual(3, full_mid_avail['maxBuildWorkers'])
            self.assertEqual(2, full_mid_avail['maxScenarioWorkers'])

            # Severely low availGiB (2.8 GiB) clamps hardMaxResidentJvms to 1
            full_low_avail = host_memory_limits.resolve_test_intensity(
                'full', cloud=False, memory_gib=total_gib, avail_memory_gib=2.8, on_battery=False, power_saver=False,
            )
            self.assertEqual(1, full_low_avail['hardMaxResidentJvms'])
            self.assertEqual(1, full_low_avail['maxResidentJvms'])
            self.assertEqual(1, full_low_avail['maxTestForks'])
            self.assertEqual(1, full_low_avail['maxConcurrentTestTasks'])

        # 2) 32.0 GiB workstation: healthy availGiB keeps balanced=4 / full=8 with zero slowdown;
        #    low availGiB (4.0 GiB -> floor((4.0-2.0)/1.15) == 1) clamps resident JVMs via avail factor
        bal_32 = host_memory_limits.resolve_test_intensity(
            'auto', cloud=False, memory_gib=32.0, avail_memory_gib=18.0, on_battery=False, power_saver=False,
        )
        self.assertEqual('balanced', bal_32['effective'])
        self.assertEqual(8, bal_32['hardMaxResidentJvms'])
        self.assertEqual(4, bal_32['maxResidentJvms'])
        self.assertEqual(2, bal_32['maxConcurrentTestTasks'])
        self.assertEqual(8, bal_32['maxBuildWorkers'])

        full_32 = host_memory_limits.resolve_test_intensity(
            'full', cloud=False, memory_gib=32.0, avail_memory_gib=18.0, on_battery=False, power_saver=False,
        )
        self.assertEqual('full', full_32['effective'])
        self.assertEqual(8, full_32['hardMaxResidentJvms'])
        self.assertEqual(8, full_32['maxResidentJvms'])
        self.assertEqual(3, full_32['maxConcurrentTestTasks'])
        self.assertEqual(4, full_32['maxTestForks'])
        self.assertEqual(12, full_32['maxBuildWorkers'])

        full_32_low_avail = host_memory_limits.resolve_test_intensity(
            'full', cloud=False, memory_gib=32.0, avail_memory_gib=4.0, on_battery=False, power_saver=False,
        )
        self.assertEqual(1, full_32_low_avail['hardMaxResidentJvms'])
        self.assertEqual(1, full_32_low_avail['maxResidentJvms'])
        self.assertEqual(1, full_32_low_avail['maxTestForks'])

        # 3) Explicit overcommit opt-in bypasses physical clamp
        overcommit_16 = host_memory_limits.resolve_test_intensity(
            'full', cloud=False, memory_gib=16.2, avail_memory_gib=4.0,
            on_battery=False, power_saver=False, allow_overcommit=True,
        )
        self.assertTrue(overcommit_16['allowMemoryOvercommit'])
        self.assertEqual(8, overcommit_16['maxResidentJvms'])
        self.assertEqual(3, overcommit_16['maxConcurrentTestTasks'])
        self.assertEqual(12, overcommit_16['maxBuildWorkers'])

        # 4) Single-factor REFORGE_HOST_MEMORY_GIB override without REFORGE_HOST_AVAIL_MEMORY_GIB
        #    must isolate synthetic total RAM from live host available-RAM sensors
        env_without_avail = {
            k: v for k, v in os.environ.items()
            if k not in ('REFORGE_HOST_AVAIL_MEMORY_GIB', 'REFORGE_HOST_MEMORY_LOAD_PERCENT')
        }
        env_without_avail.update({
            'REFORGE_HOST_MEMORY_GIB': '32',
            'REFORGE_HOST_ON_BATTERY': '0',
            'REFORGE_HOST_POWER_SAVER': '0',
            'REFORGE_TEST_INTENSITY': 'full',
        })
        with mock.patch.dict(os.environ, env_without_avail, clear=True):
            mem_only = host_memory_limits.detect_memory_status()
            self.assertEqual(32.0, mem_only['totalGiB'])
            self.assertIsNone(mem_only['availGiB'])
            resolved_only = host_memory_limits.resolve_test_intensity(cloud=False)
            self.assertEqual('full', resolved_only['effective'])
            self.assertEqual(8, resolved_only['hardMaxResidentJvms'])
            self.assertEqual(8, resolved_only['maxResidentJvms'])

        # 5) Verify dual-root Gradle scripts share the 16.5 GiB threshold, dual-factor formula, and overcommit opt-in
        repo_root = TOOLS_DIR.parents[1]
        for rel in (
            'Engine/build.gradle.kts',
            'Engine/core/build.gradle.kts',
            'Engine/client/build.gradle.kts',
            'Engine/research/build.gradle.kts',
            'SimulationTest/build.gradle.kts',
        ):
            script_text = (repo_root / rel).read_text(encoding='utf8')
            self.assertIn('16.5', script_text, f'{rel} missing <= 16.5 GiB threshold')
            self.assertIn('1.25', script_text, f'{rel} missing (totalGiB - 8.0) / 1.25 factor')
            self.assertIn('1.15', script_text, f'{rel} missing (availGiB - 2.0) / 1.15 factor')
            self.assertIn('reforge.allow.memory.overcommit', script_text, f'{rel} missing overcommit opt-in')


if __name__ == '__main__':
    unittest.main()
