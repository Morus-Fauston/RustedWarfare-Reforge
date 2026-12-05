"""Run a fixed complete public test layer locally or in CI; keep every child receipt."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time

from public_check import (
    REPO, identities, plan_suite, python_source_closure, repo_metadata_snapshot,
    source_files, build_shared_distribution, command_timeout, test_forks, gradle_workers, test_concurrency,
    memory_concurrency_limits, parse_test_intensity, resolve_test_intensity, intensity_plan_summary,
    cpu_cap_context,
)
from public_check import scenario_workers, scenario_concurrency, lock_wait_seconds


SUITES = ('content-movement-knowledge', 'production-combat', 'build-economy',
          'maintenance-defense', 'platform-basics', 'content-three-formats', 'tooling')
LAYERS = {
    'mechanism': SUITES,
    'short': SUITES[:-1],
    'pr': SUITES,
    'long': SUITES[:4],
}


def plan_layer(repo, kind, *, all_formats=False):
    rows = []
    public_sources = python_source_closure(repo) if kind in ('mechanism', 'pr') else set()
    for name in LAYERS[kind]:
        selected_kind = 'mechanism' if name == 'tooling' and kind == 'pr' else kind
        plan = plan_suite(repo, name, selected_kind, public_sources, all_formats=all_formats)
        if plan['inputScope'] != 'public':
            raise ValueError('Public layer contains private suite: ' + name)
        rows.append(dict(name=name, plan=plan))
    out = dict(schemaVersion=1, kind=kind, suites=rows,
               exclusions=['original-runtime', 'device', 'real-platform-input', 'formal-performance'])
    if all_formats:
        out['allFormats'] = True
    return out


def verify_mechanism_receipt(repo, folder, plan, source):
    from development_check import collect_tests, method_owners
    from public_distribution import digest

    measured = json.loads((folder/'result.json').read_text(encoding='utf8'))
    if (measured['status'] != 'passed' or measured['selection'] != plan or measured['source'] != source
            or len(measured['groups']) != len(plan['groups'])
            or [row['path'] for row in measured['pythonCoverage']] != plan['pythonTests']):
        raise ValueError('Current batch mechanisms are incomplete or changed')
    for index, (group, record) in enumerate(zip(plan['groups'], measured['groups'])):
        leaf = folder/('group-'+str(index))
        if record['path'] != leaf.name or record['selection'] != group:
            raise ValueError('Current batch group selection differs')
        actual = collect_tests(leaf, group['tests'])
        process = json.loads((leaf/'command/result.json').read_text(encoding='utf8'))
        if (not process['passed'] or actual['status'] != 'passed' or actual != record['tests']
                or method_owners(group, actual) != record['methodOwners']):
            raise ValueError('Current batch method evidence is incomplete')
    for index, row in enumerate(measured['pythonCoverage']):
        receipt = json.loads((folder/('python-'+str(index)+'.json')).read_text(encoding='utf8'))
        process = json.loads((folder/('python-'+str(index))/'result.json').read_text(encoding='utf8'))
        script = repo/row['path']
        if (not process['passed'] or process != row['command']
                or row['suites'] != plan['pythonOwners'][row['path']] or row['result'] != receipt
                or receipt['status'] != 'passed' or receipt['tests'] < 1 or not receipt['sourceUnchanged']
                or receipt['source'] != dict(path=str(script.resolve()), sha256=digest(script))):
            raise ValueError('Current batch Python evidence is incomplete')
    return measured


def run_layer(repo, output, plan, isolated, command_timeout_seconds=1200, forks=None, workers=2, lock_wait=1800,
              workers_gradle=None, *, reuse_distribution=True, intensity=None):
    output.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    measured_checks = {}
    check_lock = threading.Lock()

    def measure_check(phase, fn):
        t0 = time.monotonic()
        try:
            return fn()
        finally:
            elapsed = time.monotonic() - t0
            with check_lock:
                slot = measured_checks.setdefault(phase, dict(count=0, elapsedSeconds=0.0))
                slot['count'] += 1
                slot['elapsedSeconds'] += elapsed

    source = measure_check('initial-source-sha256', lambda: identities(repo))
    base_source_meta = measure_check('initial-source-meta', lambda: repo_metadata_snapshot(repo))
    profile = resolve_test_intensity(requested=intensity)
    locked_intensity = profile['requested'] if profile['effective'] == 'cloud' else profile['effective']
    concurrency = test_concurrency(
        {m: [] for row in plan['suites'] for m in row['plan']['tests']}, forks, workers_gradle, intensity=locked_intensity)
    effective_forks = concurrency['requested']
    effective_gradle_workers = concurrency['maxWorkers']
    result = dict(schemaVersion=1, status='execution-failed', selection=plan, source=source,
                  isolated=isolated, suites=[], cloudRun=os.environ.get('GITHUB_ACTIONS') == 'true',
                  commandTimeoutSeconds=command_timeout_seconds,
                  allFormats=bool(plan.get('allFormats', False)),
                  intensityProfile=intensity_plan_summary(profile),
                  cpuCapApplied=False,
                  cpuCapReason='not-started',
                  scenarioConcurrency=scenario_concurrency(workers),
                  testConcurrency=concurrency)
    try:
        with cpu_cap_context(profile['cpuCapPercent']) as cpu_job:
            result['cpuCapApplied'] = bool(cpu_job.applied)
            result['cpuCapReason'] = cpu_job.reason
            shared = None
            pinned_artifact_meta = None
            pinned_package_meta = None
            if plan['kind'] in ('short', 'pr', 'long'):
                if plan['kind'] in ('short', 'long') and any(row['plan']['tests'] or row['plan'].get('pythonTests') for row in plan['suites']):
                    raise ValueError(f"Shared {plan['kind']} distribution cannot skip selected mechanism tests")
                sys.path.insert(0, str(REPO/'SimulationTest/tools'))
                from workflow import resources
                from public_distribution import (
                    artifact_metadata_snapshot, package_metadata_snapshot,
                    publish_sealed_cache, try_reuse_sealed_cache, toolchain_identity,
                )
                cache_dir = repo / 'SimulationTest/build/public-sealed-distribution'
                with resources(['host:heavy-verification', 'build:'+str(repo/'Engine'), 'build:'+str(repo/'SimulationTest')],
                               wait_seconds=lock_wait):
                    reuse_reason = 'disabled'
                    if reuse_distribution and not isolated:
                        shared, reuse_reason = measure_check(
                            'sealed-cache-reuse',
                            lambda: try_reuse_sealed_cache(
                                cache_dir, output/'shared-distribution', source, toolchain_identity(),
                                kind=plan['kind'], preparation_plan=plan if plan['kind'] == 'pr' else None, repo=repo,
                            ),
                        )
                    if shared is None:
                        shared = build_shared_distribution(
                            repo, output/'shared-distribution', source, command_timeout_seconds,
                            preparation_plan=plan if plan['kind'] == 'pr' else None, forks=effective_forks,
                            kind=plan['kind'], workers_gradle=workers_gradle, source_meta=base_source_meta,
                            intensity=locked_intensity)
                        shared['reused'] = False
                        shared['reuseMissReason'] = reuse_reason
                        if shared['status'] == 'passed' and not isolated:
                            try:
                                cache_info = measure_check(
                                    'sealed-cache-publish',
                                    lambda: publish_sealed_cache(
                                        cache_dir, Path(shared['receipt']).parent / 'package', source,
                                        shared.get('toolchainAfter'), kind=plan['kind'],
                                        preparation=shared.get('preparation'),
                                    ),
                                )
                                shared['publishedCache'] = cache_info
                            except OSError:
                                pass
                result['sharedBuild'] = shared
                if shared['status'] != 'passed':
                    raise RuntimeError(shared.get('error', 'Shared distribution build failed'))
                if shared.get('preparation'):
                    pinned_artifact_meta = artifact_metadata_snapshot(
                        r['path'] for r in shared['preparation']['artifacts'])
                pinned_package_meta = package_metadata_snapshot(Path(shared['receipt']).parent / 'package')

            def verify_mid_batch(suite_plan):
                from public_distribution import verify_fast, toolchain_identity
                def _check():
                    if repo_metadata_snapshot(repo) != base_source_meta:
                        raise ValueError('Public source changed during batch')
                    if shared is not None:
                        verify_fast(shared['receipt'], shared['sha256'], source, toolchain_identity(),
                                    kind=plan['kind'], plan=suite_plan, repo=repo,
                                    expected_artifact_meta=pinned_artifact_meta,
                                    expected_package_meta=pinned_package_meta)
                measure_check('mid-batch-fast', _check)

            if plan['kind'] == 'pr':
                from development_check import plan_mechanisms, run_development
                mechanisms = plan_mechanisms((row['name'], row['plan']) for row in plan['suites'])
                proof_directory = output/'mechanisms'
                pin = shared['receipt'], shared['sha256']
                def admit_mechanisms():
                    verify_mid_batch(plan['suites'][0]['plan'])
                code = run_development(
                    repo, proof_directory, mechanisms, False, effective_forks, command_timeout_seconds,
                    admit=admit_mechanisms, prepared=True,
                    session_distribution=(Path(shared['receipt']).parent / 'package') if shared is not None else None,
                    lock_wait_seconds=lock_wait, host_lock=True,
                    workers_gradle=effective_gradle_workers, pinned_source=(source, base_source_meta),
                    intensity=locked_intensity)
                result['mechanisms'] = dict(result='mechanisms/result.json', exitCode=code)
                if code:
                    raise RuntimeError('Current batch mechanisms failed')
                measured = verify_mechanism_receipt(repo, proof_directory, mechanisms, source)
                mechanism_checks = {suite['name']: [] for suite in plan['suites']}
                for group in measured['groups']:
                    for method in group['methodOwners']:
                        for suite in method['suites']:
                            mechanism_checks[suite].append(dict(kind='junit', fixture=group['selection']['fixture'],
                                module=method['module'], className=method['className'], method=method['method'],
                                receipt='mechanisms/'+group['path']+'/'+method['module']+'/methods.json'))
                for index, script in enumerate(measured['pythonCoverage']):
                    for suite in script['suites']:
                        mechanism_checks[suite].append(dict(kind='python', script=script['path'],
                            receipt='mechanisms/python-'+str(index)+'.json'))
            has_any_scenarios = any(row['plan']['scenarios'] for row in plan['suites'])
            shared_pkg_dir = (Path(shared['receipt']).parent / 'package') if shared is not None else None
            batch_worker_pool = None
            if shared_pkg_dir is not None and has_any_scenarios and (shared_pkg_dir / 'lib/simulation-test.jar').is_file():
                from public_scenarios import PersistentScenarioWorkerPool
                batch_worker_pool = PersistentScenarioWorkerPool(
                    repo, shared_pkg_dir, workers,
                    adaptive=(profile['requested'] == 'auto' and profile['effective'] != 'cloud'),
                    job_object=cpu_job,
                )
            try:
                def validate_completed_suite(row, record):
                    name = row['name']
                    child = output / name
                    if record['exitCode'] != 0:
                        raise RuntimeError(name + ': child failed; see ' + name + '.log')
                    measured = json.loads((child/'result.json').read_text(encoding='utf8'))
                    if (measured['status'] != 'passed' or measured['selection'] != row['plan'] or
                            measured['source'] != source):
                        raise RuntimeError(name + ': incomplete, mismatched or changed-source receipt')
                    scenarios = json.loads((child/'scenario-execution.json').read_text(encoding='utf8'))
                    if (scenarios != measured.get('scenarioExecution') or scenarios['status'] != 'passed' or
                            scenarios['requestedWorkers'] != workers or scenarios['peakRunning'] > workers or
                            [r['id'] for r in scenarios['items']] != [c['id'] for c in row['plan']['scenarios']] or
                            any(r['status'] != 'passed' for r in scenarios['items']) or
                            measured['archives'] != [r['archive'] for r in scenarios['items']]):
                        raise RuntimeError(name + ': scenario selection or terminal evidence is incomplete')
                    if scenarios['items']:
                        first_start = min(r['startedUnix'] for r in scenarios['items'])
                        scene_names = {c['name'] for r in scenarios['items'] for c in r['commands']}
                        for command in measured['commands']:
                            if command['name'] not in scene_names:
                                process = json.loads((child/command['receipt']).read_text(encoding='utf8'))
                                if process['endedUnix'] > first_start:
                                    raise RuntimeError(name + ': scenario phase overlaps build or mechanism execution')
                    if shared is not None and plan['kind'] == 'pr':
                        if measured.get('preparedDistribution') != dict(receipt=shared['receipt'], sha256=shared['sha256']):
                            raise RuntimeError(name + ': fixed preparation pin differs')
                        if not measured.get('mechanismsInBatch') or measured['pythonCoverage'] or measured['coverage']:
                            raise RuntimeError(name + ': expected batch mechanism evidence')
                        record['mechanismCoverage'] = mechanism_checks[name]
                    record.update(status='passed', elapsedSeconds=measured['elapsedSeconds'])
                    if shared is not None:
                        verify_mid_batch(row['plan'])

                intensity_cli = profile['requested'] if profile['effective'] == 'cloud' else profile['effective']
                if shared is not None and plan['kind'] in ('pr', 'short', 'long'):
                    from public_check import run as run_suite
                    suite_priority = {
                        'production-combat': 0,
                        'maintenance-defense': 1,
                        'platform-basics': 2,
                        'content-three-formats': 3,
                        'build-economy': 4,
                        'content-movement-knowledge': 5,
                        'tooling': 6,
                    }
                    suite_records = {}
                    for row in plan['suites']:
                        name = row['name']
                        child = output / name
                        argv = [sys.executable, '-B', str(repo/'SimulationTest/ci/public_check.py'),
                                '--suite', name, '--kind', row['plan']['kind'], '--output', str(child),
                                '--command-timeout', str(command_timeout_seconds), '--test-forks', str(effective_forks),
                                '--gradle-workers', str(effective_gradle_workers),
                                '--intensity', intensity_cli,
                                '--scenario-workers', str(workers), '--lock-wait-seconds', str(lock_wait),
                                '--distribution-receipt', shared['receipt'], '--distribution-sha256', shared['sha256']]
                        if plan.get('allFormats'):
                            argv.append('--all-formats')
                        verify_mid_batch(row['plan'])
                        record = dict(name=name, result=name+'/result.json', exitCode=None)
                        if plan['kind'] != 'pr':
                            record['argv'] = argv
                        suite_records[name] = record

                    def execute_suite_inproc(row):
                        name = row['name']
                        child = output / name
                        rec = suite_records[name]
                        with (output/(name+'.log')).open('w', encoding='utf8') as log:
                            rec['exitCode'] = run_suite(
                                repo, child, row['plan'],
                                (shared['receipt'], shared['sha256']),
                                command_timeout_seconds, effective_forks, workers,
                                scenarios_only=(plan['kind'] == 'pr'), lock_wait=lock_wait,
                                workers_gradle=effective_gradle_workers,
                                pinned_source=(source, base_source_meta),
                                shared_worker_pool=batch_worker_pool,
                                lock_held=True, log_stream=log, intensity=locked_intensity)

                    ordered_rows = sorted(
                        plan['suites'],
                        key=lambda r: (suite_priority.get(r['name'], 99), -len(r['plan']['scenarios'])),
                    )
                    with resources(['host:heavy-verification', 'build:'+str(repo/'Engine'), 'build:'+str(repo/'SimulationTest')],
                                   wait_seconds=lock_wait):
                        if plan['kind'] in ('pr', 'short', 'long') and len(ordered_rows) > 1 and batch_worker_pool is not None:
                            with ThreadPoolExecutor(max_workers=len(ordered_rows)) as suite_pool:
                                futures = [suite_pool.submit(execute_suite_inproc, r) for r in ordered_rows]
                                for fut in futures:
                                    fut.result()
                        else:
                            for r in ordered_rows:
                                execute_suite_inproc(r)

                    for row in plan['suites']:
                        record = suite_records[row['name']]
                        result['suites'].append(record)
                        validate_completed_suite(row, record)
                else:
                    for row in plan['suites']:
                        name = row['name']
                        child = output / name
                        argv = [sys.executable, '-B', str(repo/'SimulationTest/ci/public_check.py'),
                                '--suite', name, '--kind', row['plan']['kind'], '--output', str(child),
                                '--command-timeout', str(command_timeout_seconds), '--test-forks', str(effective_forks),
                                '--gradle-workers', str(effective_gradle_workers),
                                '--intensity', intensity_cli,
                                '--scenario-workers', str(workers), '--lock-wait-seconds', str(lock_wait)]
                        if plan.get('allFormats'):
                            argv.append('--all-formats')
                        if shared is not None:
                            verify_mid_batch(row['plan'])
                            argv += ['--distribution-receipt', shared['receipt'], '--distribution-sha256', shared['sha256']]
                        record = dict(name=name, result=name+'/result.json', exitCode=None)
                        if plan['kind'] != 'pr':
                            record['argv'] = argv
                        result['suites'].append(record)
                        with (output/(name+'.log')).open('w', encoding='utf8') as log:
                            process = subprocess.run(argv, cwd=repo, stdout=log, stderr=subprocess.STDOUT)
                            record['exitCode'] = process.returncode
                        validate_completed_suite(row, record)
            finally:
                if batch_worker_pool is not None:
                    result['adaptiveThrottling'] = batch_worker_pool.adaptive_stats()
                    batch_worker_pool.close()
            final_source = measure_check('final-source-sha256', lambda: identities(repo))
            if final_source != source:
                raise RuntimeError('Public source changed during batch')
            if shared is not None:
                from public_distribution import verify
                measure_check('final-distribution-sha256', lambda: verify(
                    shared['receipt'], shared['sha256'], final_source, kind=plan['kind'],
                    plan=plan['suites'][0]['plan'], repo=repo))
            result['cpuCapApplied'] = bool(cpu_job.applied)
            result['cpuCapReason'] = cpu_job.reason
            result['status'] = 'passed'
    except Exception as error:
        result['error'] = str(error)
    result['identityChecks'] = measured_checks
    result['elapsedSeconds'] = time.monotonic() - started
    (output/'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n', encoding='utf8')
    print(json.dumps(dict(status=result['status'], output=str(output), error=result.get('error'))))
    return 0 if result['status'] == 'passed' else 1


def default_scenario_workers(kind, requested, *, cloud=None, cpu_count=None, memory_gib=None, intensity=None,
                             avail_memory_gib=None, on_battery=None, power_saver=None):
    if requested is not None:
        return requested
    is_cloud = (os.environ.get('GITHUB_ACTIONS') == 'true') if cloud is None else bool(cloud)
    cores = (os.cpu_count() or 2) if cpu_count is None else cpu_count
    limits = memory_concurrency_limits(
        memory_gib, cloud=is_cloud, intensity=intensity,
        avail_memory_gib=avail_memory_gib, on_battery=on_battery, power_saver=power_saver,
    )
    if is_cloud or cores <= 4:
        base = 2
    elif kind != 'long' and cores >= 16:
        base = 8
    elif cores >= 12:
        base = 6
    else:
        base = 4
    return min(base, limits['maxScenarioWorkers'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kind', required=True, choices=tuple(LAYERS))
    parser.add_argument('--output', type=Path, help='New immutable batch directory')
    parser.add_argument('--list', action='store_true', help='List fixed complete layer without execution')
    parser.add_argument('--isolated', action='store_true', help='Copy only authored public source closure')
    parser.add_argument('--no-reuse-distribution', action='store_true',
                        help='Force a fresh shared distribution rebuild instead of reusing a same-SHA sealed cache')
    parser.add_argument('--test-forks', type=test_forks, default=None, help='Bound independent test JVMs: 1, 2, 3, 4 or 8; PC stays serial')
    parser.add_argument('--gradle-workers', type=gradle_workers, default=None, help='Bound Gradle max workers independently (1..16)')
    parser.add_argument('--intensity', type=parse_test_intensity, default=None,
                        help='Adaptive test intensity profile: eco, balanced, full or auto')
    parser.add_argument('--all-formats', action='store_true',
                        help='Expand all equivalentTo aliases and execute all three-format scenarios')
    parser.add_argument('--scenario-workers', type=scenario_workers, default=None, help='Bound independent headless scenarios after tests: 1, 2, 4, 6 or 8')
    parser.add_argument('--command-timeout',type=command_timeout,default=1200,
                        help='Per-command seconds forwarded to every suite and shared build; at most 3600')
    parser.add_argument('--lock-wait-seconds', type=lock_wait_seconds, default=1800,
                        help='Max seconds to wait on host:heavy-verification queue (0 fails fast); default 1800')
    args = parser.parse_args()
    workers = default_scenario_workers(args.kind, args.scenario_workers, intensity=args.intensity)
    try:
        plan = plan_layer(REPO, args.kind, all_formats=args.all_formats)
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.error(str(error))
    if args.list:
        tc = test_concurrency(
            {m: [] for row in plan['suites'] for m in row['plan']['tests']},
            args.test_forks, args.gradle_workers, intensity=args.intensity)
        print(json.dumps(dict(plan, intensityProfile=tc['intensityProfile'], testConcurrency=tc,
            scenarioConcurrency=scenario_concurrency(workers))))
        return 0
    if args.output is None:
        parser.error('--output is required for execution')
    output = args.output.resolve()
    if output.exists():
        parser.error('Output must be new: ' + str(output))
    repo = REPO
    if args.isolated:
        repo = Path(tempfile.mkdtemp(prefix='reforge-public-layer-'))
        for source in source_files(REPO):
            target = repo/source.relative_to(REPO)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        # The batch also imports its executor from the frozen public closure.
        bootstrap = ('import sys; from pathlib import Path; '
                     'from public_batch import REPO, plan_layer, run_layer; '
                     'kind, output, timeout, forks, workers, lock_wait, gw, intensity, all_fmt = sys.argv[1:]; '
                     'raise SystemExit(run_layer(REPO, Path(output), plan_layer(REPO, kind, all_formats=(all_fmt == "1")), '
                     'True, float(timeout), None if forks == "none" else int(forks), '
                     'int(workers), float(lock_wait), None if gw == "none" else int(gw), '
                     'reuse_distribution=False, intensity=None if intensity == "none" else intensity))')
        return subprocess.run([sys.executable, '-B', '-c', bootstrap, args.kind, str(output),
                               str(args.command_timeout),
                               'none' if args.test_forks is None else str(args.test_forks),
                               str(workers), str(args.lock_wait_seconds),
                               'none' if args.gradle_workers is None else str(args.gradle_workers),
                               'none' if args.intensity is None else str(args.intensity),
                               '1' if args.all_formats else '0'],
                              cwd=repo/'SimulationTest/ci').returncode
    return run_layer(repo, output, plan, args.isolated, args.command_timeout, args.test_forks, workers,
                     args.lock_wait_seconds, args.gradle_workers,
                     reuse_distribution=not args.no_reuse_distribution, intensity=args.intensity)


if __name__ == '__main__':
    raise SystemExit(main())
