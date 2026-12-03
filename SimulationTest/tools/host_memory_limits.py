"""Shared host physical-memory detection and safe JVM/Gradle concurrency tiers (stdlib only).

Single source of truth imported by both `SimulationTest/tools/quick_test.py` and
`SimulationTest/ci/public_check.py` so local L1/L2 runs and public CI runs share
identical RAM tiers and `cloud` parameters without drift (`ENG-P024-010`).
"""
from __future__ import annotations

import math
import os
from pathlib import Path


MAX_LOCAL_TEST_JVMS = 8
LOW_MEMORY_THRESHOLD_GIB = 18.0
HIGH_MEMORY_THRESHOLD_GIB = 28.0
_MODULE_FORK_PRIORITY = ('core', 'client', 'tools')


def detect_total_memory_gib():
    """Detect physical host RAM in GiB via stdlib only; return None if unavailable."""
    override = os.environ.get('REFORGE_HOST_MEMORY_GIB')
    if override is not None:
        try:
            parsed = float(override)
            if math.isfinite(parsed) and parsed > 0:
                return round(parsed, 2)
        except ValueError:
            pass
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
            if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat)) and stat.ullTotalPhys > 0:
                return round(stat.ullTotalPhys / (1024.0 ** 3), 2)
        except Exception:
            pass
    else:
        try:
            meminfo = Path('/proc/meminfo')
            if meminfo.is_file():
                for line in meminfo.read_text(encoding='ascii', errors='ignore').splitlines():
                    if line.startswith('MemTotal:'):
                        kb = int(line.split()[1])
                        if kb > 0:
                            return round(kb / (1024.0 ** 2), 2)
        except Exception:
            pass
        try:
            pages = os.sysconf('SC_PHYS_PAGES')
            page_size = os.sysconf('SC_PAGE_SIZE')
            if pages > 0 and page_size > 0:
                return round((pages * page_size) / (1024.0 ** 3), 2)
        except Exception:
            pass
    return None


def memory_concurrency_limits(memory_gib=None, *, cloud=None):
    """Map host physical RAM to safe JVM/worker caps keeping net memory <= 9.5 GB."""
    is_cloud = (os.environ.get('GITHUB_ACTIONS') == 'true') if cloud is None else bool(cloud)
    mem = detect_total_memory_gib() if memory_gib is None else float(memory_gib)
    if is_cloud:
        return dict(
            memoryGiB=mem,
            tier='cloud',
            maxResidentJvms=MAX_LOCAL_TEST_JVMS,
            maxTestForks=1,
            maxBuildWorkers=4,
            maxTestWorkers=4,
            maxScenarioWorkers=2,
        )
    if mem is not None and mem <= 12.0:
        return dict(
            memoryGiB=mem,
            tier='low-ram',
            maxResidentJvms=2,
            maxTestForks=1,
            maxBuildWorkers=2,
            maxTestWorkers=2,
            maxScenarioWorkers=2,
        )
    if mem is not None and mem <= LOW_MEMORY_THRESHOLD_GIB:
        return dict(
            memoryGiB=mem,
            tier='low-ram',
            maxResidentJvms=3,
            maxTestForks=2,
            maxBuildWorkers=4,
            maxTestWorkers=3,
            maxScenarioWorkers=2,
        )
    if mem is not None and mem < HIGH_MEMORY_THRESHOLD_GIB:
        return dict(
            memoryGiB=mem,
            tier='mid-ram',
            maxResidentJvms=6,
            maxTestForks=3,
            maxBuildWorkers=8,
            maxTestWorkers=6,
            maxScenarioWorkers=4,
        )
    return dict(
        memoryGiB=mem,
        tier='high-ram',
        maxResidentJvms=MAX_LOCAL_TEST_JVMS,
        maxTestForks=4,
        maxBuildWorkers=12,
        maxTestWorkers=8,
        maxScenarioWorkers=8,
    )


def allocate_module_test_forks(
    modules,
    per_module_cap,
    *,
    is_cloud=False,
    max_resident_jvms=MAX_LOCAL_TEST_JVMS,
    module_weights=None,
):
    """Bound per-module test JVMs and, on local hosts, total resident JVMs across modules."""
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
    budget = max(len(non_pc), int(max_resident_jvms) - alloc.get('pc', 0))
    for mod in non_pc:
        alloc[mod] = 1
    remaining = budget - len(non_pc)
    if module_weights and any(module_weights.get(mod, 0) > 0 for mod in non_pc):
        while remaining > 0:
            eligible = [mod for mod in non_pc if alloc[mod] < per_cap]
            if not eligible:
                break
            best = max(eligible, key=lambda m: (module_weights.get(m, 0) / alloc[m], -non_pc.index(m)))
            alloc[best] += 1
            remaining -= 1
        return alloc
    while remaining > 0:
        progressed = False
        for mod in non_pc:
            if remaining <= 0:
                break
            if alloc[mod] < per_cap:
                alloc[mod] += 1
                remaining -= 1
                progressed = True
        if not progressed:
            break
    return alloc
