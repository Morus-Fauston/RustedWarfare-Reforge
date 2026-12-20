"""Shared host sensor detection, adaptive test intensity tiers, and Windows Job Object CPU cap (stdlib only).

Single source of truth for the quick and public batch runners and workflow.py
so local L1/L2/L3 runs and cloud CI share identical intensity policies (`ADR-021`, `TEST-P015-001`).
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import math
import os
from pathlib import Path
import threading


MAX_LOCAL_TEST_JVMS = 8
LOW_MEMORY_THRESHOLD_GIB = 18.0
HIGH_MEMORY_THRESHOLD_GIB = 28.0
AUTO_ECO_TOTAL_MEMORY_GIB = 16.5
AUTO_ECO_AVAIL_MEMORY_GIB = 8.0
THROTTLE_DOWN_AVAIL_MEMORY_GIB = 4.0
THROTTLE_DOWN_MEMORY_LOAD_PERCENT = 88
THROTTLE_UP_AVAIL_MEMORY_GIB = 10.0

_MODULE_FORK_PRIORITY = ('core', 'client', 'research', 'scenario-test')

INTENSITY_MODES = ('eco', 'balanced', 'full', 'auto')
INTENSITY_PROFILES = {
    'eco': dict(
        cpuCapPercent=45,
        maxBuildWorkers=4,
        maxTestWorkers=3,
        maxTestForks=2,
        maxResidentJvms=2,
        maxScenarioWorkers=2,
        maxConcurrentTestTasks=1,
    ),
    'balanced': dict(
        cpuCapPercent=65,
        maxBuildWorkers=8,
        maxTestWorkers=6,
        maxTestForks=3,
        maxResidentJvms=4,
        maxScenarioWorkers=4,
        maxConcurrentTestTasks=2,
    ),
    'full': dict(
        cpuCapPercent=85,
        maxBuildWorkers=12,
        maxTestWorkers=8,
        maxTestForks=4,
        maxResidentJvms=8,
        maxScenarioWorkers=8,
        maxConcurrentTestTasks=3,
    ),
    'cloud': dict(
        cpuCapPercent=None,
        maxBuildWorkers=4,
        maxTestWorkers=4,
        maxTestForks=1,
        maxResidentJvms=MAX_LOCAL_TEST_JVMS,
        maxScenarioWorkers=2,
        maxConcurrentTestTasks=None,
    ),
}

TEST_JVM_THREAD_CAP_ARGS = (
    '-XX:ActiveProcessorCount=2',
    '-XX:ParallelGCThreads=2',
    '-XX:ConcGCThreads=1',
    '-XX:CICompilerCount=2',
)

_TRUE_STRINGS = frozenset({'1', 'true', 'yes', 'on'})
_FALSE_STRINGS = frozenset({'0', 'false', 'no', 'off'})


def _parse_bool_env(name):
    raw = os.environ.get(name)
    if raw is None:
        return None
    cleaned = raw.strip().lower()
    if cleaned in _TRUE_STRINGS:
        return True
    if cleaned in _FALSE_STRINGS:
        return False
    return None


def _parse_float_env(name, *, allow_zero=False):
    raw = os.environ.get(name)
    if raw is None:
        return None
    try:
        parsed = float(raw)
        if math.isfinite(parsed) and (parsed >= 0.0 if allow_zero else parsed > 0.0):
            return round(parsed, 2)
    except ValueError:
        pass
    return None


def normalize_test_intensity(value):
    if value is None:
        raw = os.environ.get('REFORGE_TEST_INTENSITY', 'auto')
    else:
        raw = str(value)
    cleaned = raw.strip().lower()
    if cleaned not in INTENSITY_MODES:
        raise ValueError(
            'Test intensity must be one of: ' + ', '.join(INTENSITY_MODES) + '; got ' + repr(value)
        )
    return cleaned


def parse_test_intensity(value):
    try:
        return normalize_test_intensity(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError(str(error)) from None


def detect_memory_status():
    """Detect total GiB, live available physical GiB, and memory load % via stdlib only."""
    total_override = _parse_float_env('REFORGE_HOST_MEMORY_GIB', allow_zero=False)
    avail_override = _parse_float_env('REFORGE_HOST_AVAIL_MEMORY_GIB', allow_zero=True)
    load_override = _parse_float_env('REFORGE_HOST_MEMORY_LOAD_PERCENT', allow_zero=True)

    total_gib = None
    avail_gib = None
    load_pct = None

    if os.name == 'nt':
        try:
            import ctypes

            class MEMORYSTATUSEX(ctypes.Structure):
                _fields_ = [
                    ('dwLength', ctypes.c_ulong),
                    ('dwMemoryLoad', ctypes.c_ulong),
                    ('ullTotalPhys', ctypes.c_ulonglong),
                    ('ullAvailPhys', ctypes.c_ulonglong),
                    ('ullTotalPageFile', ctypes.c_ulonglong),
                    ('ullAvailPageFile', ctypes.c_ulonglong),
                    ('ullTotalVirtual', ctypes.c_ulonglong),
                    ('ullAvailVirtual', ctypes.c_ulonglong),
                    ('ullAvailExtendedVirtual', ctypes.c_ulonglong),
                ]

            stat = MEMORYSTATUSEX()
            stat.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
            if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat)):
                if stat.ullTotalPhys > 0:
                    total_gib = round(stat.ullTotalPhys / (1024.0 ** 3), 2)
                    avail_gib = round(stat.ullAvailPhys / (1024.0 ** 3), 2)
                    load_pct = int(stat.dwMemoryLoad)
        except Exception:
            pass
    else:
        try:
            meminfo = Path('/proc/meminfo')
            if meminfo.is_file():
                mem_total_kb = None
                mem_avail_kb = None
                for line in meminfo.read_text(encoding='ascii', errors='ignore').splitlines():
                    if line.startswith('MemTotal:'):
                        mem_total_kb = int(line.split()[1])
                    elif line.startswith('MemAvailable:'):
                        mem_avail_kb = int(line.split()[1])
                if mem_total_kb and mem_total_kb > 0:
                    total_gib = round(mem_total_kb / (1024.0 ** 2), 2)
                if mem_avail_kb is not None and mem_avail_kb >= 0:
                    avail_gib = round(mem_avail_kb / (1024.0 ** 2), 2)
        except Exception:
            pass
        if total_gib is None:
            try:
                pages = os.sysconf('SC_PHYS_PAGES')
                page_size = os.sysconf('SC_PAGE_SIZE')
                if pages > 0 and page_size > 0:
                    total_gib = round((pages * page_size) / (1024.0 ** 3), 2)
            except Exception:
                pass

    if total_override is not None:
        total_gib = total_override
        if avail_override is None:
            # Isolate synthetic total-RAM overrides from the live host's fluctuating free-RAM sensor.
            avail_gib = None
            if load_override is None:
                load_pct = None
    if avail_override is not None:
        avail_gib = avail_override
    if load_override is not None:
        load_pct = max(0, min(100, int(round(load_override))))
    elif (total_override is not None or avail_override is not None or load_pct is None):
        if total_gib is not None and total_gib > 0 and avail_gib is not None:
            computed = (1.0 - (avail_gib / total_gib)) * 100.0
            load_pct = max(0, min(100, int(round(computed))))

    return dict(totalGiB=total_gib, availGiB=avail_gib, memoryLoadPercent=load_pct)


def detect_total_memory_gib():
    """Detect physical host RAM in GiB via stdlib only; return None if unavailable."""
    return detect_memory_status()['totalGiB']


def detect_available_memory_gib():
    """Detect live available physical RAM in GiB via stdlib only; return None if unavailable."""
    return detect_memory_status()['availGiB']


def detect_power_status():
    """Detect AC/battery and OS power-saver state via stdlib only."""
    battery_override = _parse_bool_env('REFORGE_HOST_ON_BATTERY')
    saver_override = _parse_bool_env('REFORGE_HOST_POWER_SAVER')
    on_battery = None
    power_saver = False

    if os.name == 'nt':
        try:
            import ctypes

            class SYSTEM_POWER_STATUS(ctypes.Structure):
                _fields_ = [
                    ('ACLineStatus', ctypes.c_ubyte),
                    ('BatteryFlag', ctypes.c_ubyte),
                    ('BatteryLifePercent', ctypes.c_ubyte),
                    ('SystemStatusFlag', ctypes.c_ubyte),
                    ('BatteryLifeTime', ctypes.c_ulong),
                    ('BatteryFullLifeTime', ctypes.c_ulong),
                ]

            status = SYSTEM_POWER_STATUS()
            if ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(status)):
                if status.ACLineStatus == 0:
                    on_battery = True
                elif status.ACLineStatus == 1:
                    on_battery = False
                power_saver = bool(status.SystemStatusFlag & 1)
        except Exception:
            pass
    else:
        try:
            ps_root = Path('/sys/class/power_supply')
            if ps_root.is_dir():
                online_values = []
                for supply in sorted(ps_root.iterdir()):
                    type_file = supply / 'type'
                    online_file = supply / 'online'
                    if not type_file.is_file() or not online_file.is_file():
                        continue
                    supply_type = type_file.read_text(encoding='ascii', errors='ignore').strip().lower()
                    if supply_type in ('mains', 'ac', 'usb', 'usb_pd', 'usb_c'):
                        val = online_file.read_text(encoding='ascii', errors='ignore').strip()
                        if val in ('0', '1'):
                            online_values.append(val == '1')
                if online_values:
                    on_battery = not any(online_values)
        except Exception:
            pass

    if battery_override is not None:
        on_battery = battery_override
    if saver_override is not None:
        power_saver = saver_override

    return dict(onBattery=on_battery, powerSaver=bool(power_saver))


def allow_memory_overcommit(overcommit=None):
    """Return True only when explicit memory overcommit opt-in is active."""
    if overcommit is not None:
        return bool(overcommit)
    return _parse_bool_env('REFORGE_ALLOW_MEMORY_OVERCOMMIT') is True


def compute_hard_max_resident_jvms(total_gib, avail_gib):
    """Dual-factor physical RAM clamp: clamp(min(floor((total-8)/1.25), floor((avail-2)/1.15)), 1, 8)."""
    caps = []
    if total_gib is not None:
        caps.append(math.floor((float(total_gib) - 8.0) / 1.25))
    if avail_gib is not None:
        caps.append(math.floor((float(avail_gib) - 2.0) / 1.15))
    if not caps:
        return MAX_LOCAL_TEST_JVMS
    return max(1, min(MAX_LOCAL_TEST_JVMS, min(caps)))


def resolve_test_intensity(
    requested=None,
    *,
    cloud=None,
    memory_gib=None,
    avail_memory_gib=None,
    memory_load_percent=None,
    on_battery=None,
    power_saver=None,
    allow_overcommit=None,
):
    """Resolve effective test intensity profile from CLI/env and live host sensors."""
    is_cloud = (os.environ.get('GITHUB_ACTIONS') == 'true') if cloud is None else bool(cloud)
    req_mode = normalize_test_intensity(requested)
    overcommit = allow_memory_overcommit(allow_overcommit)

    synthetic_total_only = (
        memory_gib is not None
        and avail_memory_gib is None
        and _parse_float_env('REFORGE_HOST_AVAIL_MEMORY_GIB', allow_zero=True) is None
    )
    need_mem = (memory_gib is None) or (not synthetic_total_only and (avail_memory_gib is None or memory_load_percent is None))
    mem_status = detect_memory_status() if need_mem else {}
    total_mem = round(float(memory_gib), 2) if memory_gib is not None else mem_status.get('totalGiB')
    avail_mem = (
        round(float(avail_memory_gib), 2)
        if avail_memory_gib is not None
        else (None if synthetic_total_only else mem_status.get('availGiB'))
    )
    mem_load = int(memory_load_percent) if memory_load_percent is not None else mem_status.get('memoryLoadPercent')

    need_power = (on_battery is None) or (power_saver is None)
    power_status = detect_power_status() if need_power else {}
    battery = bool(on_battery) if on_battery is not None else power_status.get('onBattery')
    saver = bool(power_saver) if power_saver is not None else bool(power_status.get('powerSaver', False))

    if is_cloud:
        effective = 'cloud'
        reason = 'github-actions-cloud'
    elif req_mode != 'auto':
        effective = req_mode
        reason = f'explicit-{req_mode}'
    else:
        if battery is True:
            effective = 'eco'
            reason = 'battery-power'
        elif saver:
            effective = 'eco'
            reason = 'power-saver'
        elif total_mem is not None and total_mem <= AUTO_ECO_TOTAL_MEMORY_GIB:
            effective = 'eco'
            reason = 'low-total-memory'
        elif avail_mem is not None and avail_mem < AUTO_ECO_AVAIL_MEMORY_GIB:
            effective = 'eco'
            reason = 'low-available-memory'
        else:
            effective = 'balanced'
            reason = 'ac-default-balanced'

    spec = dict(INTENSITY_PROFILES[effective])
    hard_max_jvms = (
        MAX_LOCAL_TEST_JVMS
        if (is_cloud or overcommit)
        else compute_hard_max_resident_jvms(total_mem, avail_mem)
    )
    if not is_cloud and not overcommit:
        spec['maxResidentJvms'] = min(spec['maxResidentJvms'], hard_max_jvms)
        spec['maxTestForks'] = min(spec['maxTestForks'], hard_max_jvms)
        spec['maxConcurrentTestTasks'] = min(spec['maxConcurrentTestTasks'], spec['maxResidentJvms'])
        if total_mem is not None and total_mem <= AUTO_ECO_TOTAL_MEMORY_GIB:
            spec['maxConcurrentTestTasks'] = 1
            per_mod_cap = 1 if (total_mem <= 12.0 or (avail_mem is not None and avail_mem < 9.0)) else 2
            worker_cap = 2 if total_mem <= 12.0 else 3
            spec['maxTestForks'] = min(spec['maxTestForks'], per_mod_cap)
            spec['maxResidentJvms'] = min(spec['maxResidentJvms'], 2, hard_max_jvms)
            spec['maxBuildWorkers'] = min(spec['maxBuildWorkers'], worker_cap)
            spec['maxTestWorkers'] = min(spec['maxTestWorkers'], worker_cap)
            spec['maxScenarioWorkers'] = min(spec['maxScenarioWorkers'], 2)

    return dict(
        requested=req_mode,
        effective=effective,
        reason=reason,
        tier=effective,
        memoryGiB=total_mem,
        availMemoryGiB=avail_mem,
        memoryLoadPercent=mem_load,
        onBattery=battery,
        powerSaver=saver,
        allowMemoryOvercommit=overcommit,
        hardMaxResidentJvms=hard_max_jvms,
        **spec,
    )


def intensity_plan_summary(profile):
    """Deterministic intensity profile summary (strips live fluctuating memory metrics for --list)."""
    return {
        key: profile[key]
        for key in (
            'requested',
            'effective',
            'reason',
            'cpuCapPercent',
            'maxBuildWorkers',
            'maxTestWorkers',
            'maxTestForks',
            'maxResidentJvms',
            'maxScenarioWorkers',
            'maxConcurrentTestTasks',
        )
        if key in profile
    }


def memory_concurrency_limits(
    memory_gib=None,
    *,
    cloud=None,
    intensity=None,
    avail_memory_gib=None,
    memory_load_percent=None,
    on_battery=None,
    power_saver=None,
    allow_overcommit=None,
):
    """Map host sensors and requested intensity to safe JVM/worker caps keeping net memory <= 9.5 GB."""
    return resolve_test_intensity(
        requested=intensity,
        cloud=cloud,
        memory_gib=memory_gib,
        avail_memory_gib=avail_memory_gib,
        memory_load_percent=memory_load_percent,
        on_battery=on_battery,
        power_saver=power_saver,
        allow_overcommit=allow_overcommit,
    )


def allocate_module_test_forks(
    modules,
    per_module_cap,
    *,
    is_cloud=False,
    max_resident_jvms=MAX_LOCAL_TEST_JVMS,
    module_weights=None,
    max_concurrent_tasks=None,
):
    """Bound per-module test JVMs and, on local hosts, peak concurrent resident JVMs across modules."""
    if isinstance(modules, dict) and module_weights is None:
        inferred = {m: len(classes) for m, classes in modules.items() if isinstance(classes, (list, tuple, set))}
        if any(inferred.values()):
            module_weights = inferred
    active = list(modules)
    if not active:
        return {}
    per_cap = max(1, int(per_module_cap))
    alloc = {}
    if 'pc' in active:
        alloc['pc'] = 1
    non_pc = [m for m in _MODULE_FORK_PRIORITY if m in active] + [
        m for m in active if m != 'pc' and m not in _MODULE_FORK_PRIORITY
    ]
    if not non_pc:
        return alloc
    if is_cloud:
        for mod in non_pc:
            alloc[mod] = per_cap
        return alloc
    for mod in non_pc:
        alloc[mod] = 1
    cap_jvms = max(len(non_pc) + alloc.get('pc', 0), int(max_resident_jvms))
    if max_concurrent_tasks is None:
        # Legacy callers assume all active modules may overlap simultaneously.
        k = len(active)
    else:
        k = min(len(active), max(1, int(max_concurrent_tasks)))
        cap_jvms = max(k, int(max_resident_jvms))

    def can_increment(mod):
        if alloc[mod] >= per_cap:
            return False
        trial = list(alloc.values())
        trial.remove(alloc[mod])
        trial.append(alloc[mod] + 1)
        trial.sort(reverse=True)
        return sum(trial[:k]) <= cap_jvms

    if module_weights and any(module_weights.get(mod, 0) > 0 for mod in non_pc):
        while True:
            eligible = [mod for mod in non_pc if can_increment(mod)]
            if not eligible:
                break
            best = max(eligible, key=lambda m: (module_weights.get(m, 0) / alloc[m], -non_pc.index(m)))
            alloc[best] += 1
        return alloc

    while True:
        progressed = False
        for mod in non_pc:
            if can_increment(mod):
                alloc[mod] += 1
                progressed = True
        if not progressed:
            break
    return alloc


def default_below_normal_priority(*, cloud=None, formal=False):
    if formal:
        return False
    is_cloud = (os.environ.get('GITHUB_ACTIONS') == 'true') if cloud is None else bool(cloud)
    if is_cloud:
        return False
    if _parse_bool_env('REFORGE_DISABLE_BELOW_NORMAL') is True:
        return False
    return True


def _load_windows_job_kernel32():
    import ctypes
    from ctypes import wintypes

    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel32.CreateJobObjectW.argtypes = [wintypes.LPVOID, wintypes.LPCWSTR]
    kernel32.CreateJobObjectW.restype = wintypes.HANDLE
    kernel32.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, wintypes.LPVOID, wintypes.DWORD]
    kernel32.SetInformationJobObject.restype = wintypes.BOOL
    kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    kernel32.AssignProcessToJobObject.restype = wintypes.BOOL
    kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel32.OpenProcess.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.CloseHandle.restype = wintypes.BOOL
    return kernel32


def _win_last_error():
    import ctypes

    getter = getattr(ctypes, 'get_last_error', None)
    return int(getter()) if callable(getter) else 0


class WindowsCpuCapJob:
    """Windows Job Object enforcing CPU_RATE_CONTROL_HARD_CAP without KILL_ON_JOB_CLOSE.

    Never sets JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE so warm Gradle daemons survive
    job handle closure. Unsupported platforms or nested-container rejections degrade
    silently with `applied == False` and a diagnostic `reason`.
    """

    JOB_OBJECT_CPU_RATE_CONTROL_INFORMATION = 15
    JOB_OBJECT_CPU_RATE_CONTROL_ENABLE = 0x00000001
    JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP = 0x00000004
    PROCESS_SET_QUOTA = 0x0100
    PROCESS_TERMINATE = 0x0001

    def __init__(self, cpu_cap_percent, *, is_windows=None, kernel32_loader=None):
        self.cpu_cap_percent = None if cpu_cap_percent is None else int(cpu_cap_percent)
        self._is_windows = (os.name == 'nt') if is_windows is None else bool(is_windows)
        self._kernel32 = None
        self._handle = None
        self.applied = False
        self.reason = 'disabled'
        self.last_assign_error = None
        self.assigned_count = 0
        self.assign_failures = 0
        self._lock = threading.Lock()
        self._closed = False

        if self.cpu_cap_percent is None:
            self.reason = 'no-cap-requested'
            return
        if not 1 <= self.cpu_cap_percent <= 100:
            raise ValueError(f'cpu_cap_percent must be 1..100, got {self.cpu_cap_percent}')
        if not self._is_windows:
            self.reason = 'non-windows-platform'
            return
        k32 = None
        handle = None
        try:
            import ctypes

            class JOBOBJECT_CPU_RATE_CONTROL_INFORMATION(ctypes.Structure):
                _fields_ = [
                    ('ControlFlags', ctypes.c_uint32),
                    ('CpuRate', ctypes.c_uint32),
                ]

            loader = kernel32_loader or _load_windows_job_kernel32
            k32 = loader()
            handle = k32.CreateJobObjectW(None, None)
            if not handle:
                err = _win_last_error()
                self.reason = f'create-job-failed:{err}'
                return
            info = JOBOBJECT_CPU_RATE_CONTROL_INFORMATION(
                self.JOB_OBJECT_CPU_RATE_CONTROL_ENABLE | self.JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP,
                self.cpu_cap_percent * 100,
            )
            ok = k32.SetInformationJobObject(
                handle,
                self.JOB_OBJECT_CPU_RATE_CONTROL_INFORMATION,
                ctypes.byref(info),
                ctypes.sizeof(info),
            )
            if not ok:
                err = _win_last_error()
                k32.CloseHandle(handle)
                handle = None
                self.reason = f'set-cpu-rate-failed:{err}'
                return
            self._kernel32 = k32
            self._handle = handle
            handle = None
            self.applied = True
            self.reason = 'ok'
        except Exception as error:
            if handle and k32 is not None:
                try:
                    k32.CloseHandle(handle)
                except Exception:
                    pass
            self.reason = f'exception:{type(error).__name__}:{error}'

    def assign_pid(self, pid):
        with self._lock:
            if not self.applied or self._closed or not self._handle or not pid:
                if self._closed:
                    self.last_assign_error = 'job-closed'
                elif not self.applied:
                    self.last_assign_error = self.reason
                return False
            import ctypes
            proc_handle = self._kernel32.OpenProcess(
                self.PROCESS_SET_QUOTA | self.PROCESS_TERMINATE, False, int(pid)
            )
            if not proc_handle:
                err = _win_last_error()
                self.assign_failures += 1
                self.last_assign_error = f'open-process-failed:{err}'
                return False
            try:
                ok = bool(self._kernel32.AssignProcessToJobObject(self._handle, proc_handle))
                if ok:
                    self.assigned_count += 1
                    self.last_assign_error = None
                else:
                    err = _win_last_error()
                    self.assign_failures += 1
                    self.last_assign_error = f'assign-process-failed:{err}'
                return ok
            finally:
                self._kernel32.CloseHandle(proc_handle)

    def status(self):
        with self._lock:
            return dict(
                cpuCapPercent=self.cpu_cap_percent,
                cpuCapApplied=bool(self.applied),
                reason=self.reason,
                assignedCount=self.assigned_count,
                assignFailures=self.assign_failures,
                lastAssignError=self.last_assign_error,
            )

    def close(self):
        with self._lock:
            if self._closed:
                return
            self._closed = True
            if self._handle and self._kernel32 is not None:
                try:
                    self._kernel32.CloseHandle(self._handle)
                except Exception:
                    pass
                self._handle = None

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


_ROOT_JOB_LOCK = threading.Lock()
_ROOT_JOB_STACK: list[WindowsCpuCapJob] = []
_THREAD_JOB_LOCAL = threading.local()


def _thread_job_stack() -> list[WindowsCpuCapJob]:
    stack = getattr(_THREAD_JOB_LOCAL, 'stack', None)
    if stack is None:
        stack = []
        _THREAD_JOB_LOCAL.stack = stack
    return stack


def current_cpu_cap_job():
    local_stack = _thread_job_stack()
    if local_stack:
        return local_stack[-1]
    with _ROOT_JOB_LOCK:
        return _ROOT_JOB_STACK[-1] if _ROOT_JOB_STACK else None


@contextmanager
def cpu_cap_context(cpu_cap_percent, *, is_windows=None, kernel32_loader=None):
    """Activate a Windows CPU cap Job Object for managed child processes without cross-thread races.

    Main-thread scopes publish to the process root stack so spawned worker threads inherit
    the outer cap; non-main worker threads only push to their own thread-local stack so a
    short-lived child scope never leaks to or closes a handle used by sibling threads.
    """
    existing = current_cpu_cap_job()
    if (
        existing is not None
        and existing.applied
        and cpu_cap_percent is not None
        and existing.cpu_cap_percent is not None
        and existing.cpu_cap_percent <= int(cpu_cap_percent)
        and is_windows is None
        and kernel32_loader is None
    ):
        yield existing
        return
    job = WindowsCpuCapJob(cpu_cap_percent, is_windows=is_windows, kernel32_loader=kernel32_loader)
    local_stack = _thread_job_stack()
    local_stack.append(job)
    is_main = threading.current_thread() is threading.main_thread()
    if is_main:
        with _ROOT_JOB_LOCK:
            _ROOT_JOB_STACK.append(job)
    try:
        yield job
    finally:
        if local_stack and local_stack[-1] is job:
            local_stack.pop()
        elif job in local_stack:
            local_stack.remove(job)
        if is_main:
            with _ROOT_JOB_LOCK:
                if _ROOT_JOB_STACK and _ROOT_JOB_STACK[-1] is job:
                    _ROOT_JOB_STACK.pop()
                elif job in _ROOT_JOB_STACK:
                    _ROOT_JOB_STACK.remove(job)
        job.close()


def subprocess_priority_options(*, is_windows=None, below_normal=True, new_process_group=True, no_window=True):
    """Build Popen keyword args with Windows BELOW_NORMAL_PRIORITY_CLASS or POSIX session flags."""
    windows = (os.name == 'nt') if is_windows is None else bool(is_windows)
    if windows:
        flags = 0
        if new_process_group:
            flags |= getattr(__import__('subprocess'), 'CREATE_NEW_PROCESS_GROUP', 0x00000200)
        if no_window:
            flags |= getattr(__import__('subprocess'), 'CREATE_NO_WINDOW', 0x08000000)
        if below_normal:
            flags |= getattr(__import__('subprocess'), 'BELOW_NORMAL_PRIORITY_CLASS', 0x00004000)
        return {'creationflags': flags}
    return {'start_new_session': True} if new_process_group else {}


def apply_child_process_controls(pid, *, job_object=None, below_normal=False):
    """Attach a newly spawned child PID to the active Windows Job Object and lower POSIX nice."""
    active_job = job_object if job_object is not None else current_cpu_cap_job()
    assigned = False
    if active_job is None:
        cap_applied = False
        cap_reason = 'no-active-job'
    elif not active_job.applied:
        cap_applied = False
        cap_reason = active_job.reason
    elif not pid:
        cap_applied = False
        cap_reason = 'missing-pid'
    else:
        assigned = active_job.assign_pid(pid)
        cap_applied = bool(assigned)
        cap_reason = 'ok' if assigned else (active_job.last_assign_error or 'assign-process-failed')
    if below_normal and os.name != 'nt' and pid:
        setpriority = getattr(os, 'setpriority', None)
        prio_process = getattr(os, 'PRIO_PROCESS', None)
        if setpriority is not None and prio_process is not None:
            try:
                setpriority(prio_process, int(pid), 10)
            except OSError:
                pass
    return dict(
        cpuCapApplied=cap_applied,
        cpuCapReason=cap_reason,
        jobAssigned=assigned,
    )
