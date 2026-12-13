"""Run named public mechanisms with warm compilation and fresh test evidence."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
from pathlib import Path
import shutil
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

from public_check import (
    REPO, MODULES, identities, plan_suite, prepare_research_worker_classpath, python_source_closure,
    repo_metadata_snapshot, source_files, test_forks, gradle_workers, test_concurrency,
    parse_test_intensity, resolve_test_intensity, intensity_plan_summary, cpu_cap_context,
)
from public_distribution import toolchain_identity

sys.path.insert(0, str(REPO/'SimulationTest/tools'))
from workflow import execute_step, resources


def plan_mechanisms(selections):
    groups, deduplicated, python_owners = [], [], {}
    for name, selected in selections:
        if selected['inputScope'] != 'public':
            raise ValueError('Developer checks require public inputs')
        group = next((g for g in groups if g['fixture'] == selected['fixture']), None)
        if selected['tests'] and group is None:
            group = dict(fixture=selected['fixture'], tests={}, suites=[], owners={})
            groups.append(group)
        if selected['tests']:
            group['suites'].append(name)
        for module, classes in selected['tests'].items():
            target = group['tests'].setdefault(module, [])
            owners = group['owners'].setdefault(module, {})
            for cls in classes:
                claims = owners.setdefault(cls, [])
                if name not in claims:
                    claims.append(name)
                if cls in target:
                    deduplicated.append(dict(suite=name, module=module, testClass=cls,
                                             fixture=selected['fixture']))
                else:
                    target.append(cls)
        for path in selected['pythonTests']:
            claims = python_owners.setdefault(path, [])
            if name not in claims:
                claims.append(name)
    return dict(groups=groups, pythonTests=list(python_owners),
                pythonOwners=python_owners, deduplicated=deduplicated)


def plan_development(repo, names):
    sources = python_source_closure(repo)
    return dict(schemaVersion=1, suites=names, **plan_mechanisms(
        (name, plan_suite(repo, name, 'mechanism', sources)) for name in names))


def collect_tests(folder, selected):
    """Only this invocation's new task/XML receipts can establish execution."""
    coverage = []
    effective = json.loads((folder/'effective.json').read_text(encoding='utf8'))
    executions = json.loads((folder/'task-executions.json').read_text(encoding='utf8'))
    selection_control = json.loads((folder/'selection.json').read_text(encoding='utf8')) if (folder/'selection.json').exists() else None
    for module, expected in selected.items():
        task = MODULES[module][0]
        leaf = folder/module
        rows = []
        for path in sorted((leaf/'xml').glob('TEST-*.xml')):
            suite = ET.parse(path).getroot()
            methods = [dict(className=c.get('classname'), name=c.get('name'),
                            skipped=c.find('skipped') is not None,
                            failed=c.find('failure') is not None or c.find('error') is not None)
                       for c in suite.findall('testcase')]
            rows.append(dict(name=suite.get('name'), tests=int(suite.get('tests', 0)),
                failures=int(suite.get('failures', 0)), errors=int(suite.get('errors', 0)),
                skipped=int(suite.get('skipped', 0)), methods=methods))
        started = json.loads((leaf/'started.json').read_text(encoding='utf8')) if (leaf/'started.json').exists() else None
        completed = json.loads((leaf/'completed.json').read_text(encoding='utf8')) if (leaf/'completed.json').exists() else None
        execution = next((x for x in executions if x['task'] == task), None)
        config = next((x for x in effective['tests'] if x['task'] == task), None)
        methods = json.loads((leaf/'methods.json').read_text(encoding='utf8')) if (leaf/'methods.json').exists() else []
        expected_methods = json.loads((leaf/'expected-methods.json').read_text(encoding='utf8')) if (leaf/'expected-methods.json').exists() else []
        observed = [(m['className'], m['name']) for r in rows for m in r['methods']]
        executed = [(m['className'], m['name']) for m in methods]
        discovered = [(m['className'], m['name']) for m in expected_methods]
        valid = (set(r['name'] for r in rows) == set(expected) and len(rows) == len(expected)
                 and discovered and len(discovered) == len(set(discovered)) and sorted(discovered) == sorted(executed)
                 and len(executed) == len(set(executed)) and sorted(executed) == sorted(observed)
                 and all(m.get('started') and m.get('completed', 0) >= m['started'] and
                         m.get('result') == 'SUCCESS' for m in methods)
                 and all(r['tests'] > 0 and r['tests'] == len(r['methods']) and
                         not any(r[k] for k in ('failures', 'errors', 'skipped')) and
                         len({m['name'] for m in r['methods']}) == len(r['methods']) and
                         all(m['name'] and m['className'] == r['name'] and not m['skipped'] and not m['failed'] for m in r['methods'])
                         for r in rows)
                 and started and completed and completed['tests'] == sum(r['tests'] for r in rows)
                 and completed['failures'] == 0 and completed['skipped'] == 0
                 and execution and not execution['skipped'] and not execution['upToDate']
                 and not execution['noSource'] and not execution['failure']
                 and config and set(config['classes']) == set(expected)
                 and all(config.get(key) == [] for key in ('excludePatterns','commandLineIncludePatterns','fileIncludes','fileExcludes'))
                 and config.get('junitOptions') == {key:[] for key in ('includeTags','excludeTags','includeEngines','excludeEngines')}
                 and type(effective.get('testForks')) is int and effective.get('testForks') in (1, 2, 3, 4, 8)
                 and type(effective.get('gradleWorkers', effective.get('testForks'))) is int
                 and 1 <= effective.get('gradleWorkers', effective['testForks']) <= 16
                 and type(effective.get('maxWorkers')) is int
                 and effective.get('maxWorkers') == effective.get('gradleWorkers', effective['testForks'])
                 and type(config.get('maxParallelForks')) is int
                 and (module != 'pc' or config.get('maxParallelForks') == 1)
                 and (selection_control is None or (
                     task in selection_control.get('tasks', {}) and
                     config.get('maxParallelForks') == selection_control['tasks'][task].get(
                         'maxParallelForks', config.get('maxParallelForks'))))
                 and config.get('maxParallelForks') == (
                     (effective.get('moduleMaxParallelForks') or {}).get(
                         task, 1 if module == 'pc' else min(effective['testForks'], effective['maxWorkers'])))
                 and 1 <= config.get('maxParallelForks', 0) <= (1 if module == 'pc' else min(effective['testForks'], effective['maxWorkers']))
                 and config.get('forkEvery') == 0)
        coverage.append(dict(module=module, task=task, status='passed' if valid else 'incomplete',
                             classes=rows, methods=methods, expectedMethods=expected_methods,
                             started=started, completed=completed, execution=execution))
    return dict(status='passed' if coverage and all(r['status']=='passed' for r in coverage) else 'incomplete',
                coverage=coverage, effective=effective, tasks=executions)


def gradle_failure(folder, stage):
    """Summarize Gradle diagnostics without echoing URLs, arguments or user paths."""
    text = '\n'.join(path.read_text(encoding='utf8', errors='replace')
                     for path in (folder/'stderr.log', folder/'stdout.log') if path.is_file())
    if 'There were failing tests' in text or re.search(r'\d+ tests? completed, [1-9]\d* failed', text):
        return f'{stage}: test failure (inspect JUnit XML)'
    coordinate = re.search(r'(?:Could not (?:resolve|find)|No cached version of) ([\w.-]+:[\w.-]+:[\w.+-]+)', text)
    reason = ('HTTP 429' if 'status code 429' in text or '429 Too Many Requests' in text else
              'missing offline dependency' if 'offline mode' in text else 'resolution failed')
    if coordinate or reason != 'resolution failed':
        name = coordinate.group(1).rstrip('.') if coordinate else 'see Gradle log'
        return f'{stage}: dependency {reason} ({name})'
    return f'{stage}: Gradle execution or test evidence incomplete'


def execute_test_group(repo, folder, group, cold, forks=None, package=False, timeout=600,
                       *, gradle_workers=None, intensity=None, precompiled=False):
    """One selected Test execution; compilation may stay warm, results never do."""
    folder.mkdir()
    project = repo/'SimulationTest'
    concurrency = test_concurrency(group['tests'], forks, gradle_workers, intensity=intensity)
    effective_forks = concurrency['requested']
    max_workers = concurrency['maxWorkers']
    effective_intensity = concurrency['intensityProfile']['effective']
    control = dict(group, output=str(folder), repo=str(repo), testForks=effective_forks, gradleWorkers=max_workers,
                   precompiled=bool(precompiled),
                   archiveRun=uuid.uuid4().hex,
                   tasks={MODULES[m][0]:dict(module=m, classes=classes,
                                             maxParallelForks=concurrency['modules'][m]['maxParallelForks'])
                          for m, classes in group['tests'].items()})
    (folder/'selection.json').write_text(json.dumps(control, ensure_ascii=True, indent=2), encoding='utf8')
    record = dict(selection=group, path=folder.name,
        ignoredPreviousXml=[str(p.relative_to(project)) for m in group['tests']
                            for p in sorted((project/MODULES[m][1]).glob('TEST-*.xml'))])
    wrapper = [str(project/'gradlew.bat')] if os.name=='nt' else ['sh', str(project/'gradlew')]
    argv = wrapper + list(control['tasks']) + ([':installDist'] if package else []) + [
        '--console=plain', '--max-workers='+str(max_workers),
        '-Preforge.test.intensity='+effective_intensity, '--no-build-cache', '--init-script',
        str(repo/'SimulationTest/ci/development_tests.gradle'), '-Ddevelopment.selection='+str(folder/'selection.json')]
    argv += ['--no-daemon', '--rerun-tasks'] if cold else ['--daemon']
    if precompiled:
        argv.append('--offline')
    record['command'] = execute_step(argv, project, folder/'command', timeout=timeout)
    try:
        record['tests'] = collect_tests(folder, group['tests'])
    except (OSError, ValueError, KeyError, ET.ParseError) as error:
        record['tests'] = dict(status='incomplete', error=str(error))
    return record


def method_owners(group, tests):
    return [
        dict(module=coverage['module'], className=method['className'], method=method['name'],
             suites=group['owners'][coverage['module']][method['className']])
        for coverage in tests['coverage'] for method in coverage['methods']
    ]


def run_development(repo, output, plan, cold, forks=None, timeout=600, *, admit=None, prepared=False,
                    precompiled=False, session_distribution=None, lock_wait_seconds=0, host_lock=False,
                    workers_gradle=None, pinned_source=None, intensity=None):
    output.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    profile = resolve_test_intensity(requested=intensity)
    locked_intensity = profile['requested'] if profile['effective'] == 'cloud' else profile['effective']
    concurrency = test_concurrency(
        {m: [] for g in plan['groups'] for m in g['tests']}, forks, workers_gradle, intensity=locked_intensity)
    effective_forks = concurrency['requested']
    max_workers = concurrency['maxWorkers']
    if pinned_source is not None:
        initial, initial_meta = pinned_source
        if repo_metadata_snapshot(repo) != initial_meta:
            raise RuntimeError('Source changed before development check')
    else:
        initial = identities(repo)
        initial_meta = None
    result = dict(schemaVersion=1, status='execution-failed', selection=plan, cold=cold,
                  source=initial, intensityProfile=intensity_plan_summary(profile),
                  cpuCapApplied=False, cpuCapReason='not-started', testConcurrency=concurrency,
                  groups=[], pythonCoverage=[], exclusions=['scenario-execution',
                  'distribution-packaging', 'platform-input', 'formal-performance'])
    try:
        with cpu_cap_context(profile['cpuCapPercent']) as cpu_job:
            result['cpuCapApplied'] = bool(cpu_job.applied)
            result['cpuCapReason'] = cpu_job.reason
            toolchain = toolchain_identity()
            result['toolchainBefore'] = toolchain
            for index, group in enumerate(plan['groups']):
                folder = output/('group-'+str(index))
                lock_names = (['host:heavy-verification'] if host_lock else []) + [
                    'build:'+str(repo/'Engine'), 'build:'+str(repo/'SimulationTest')]
                lock_ctx = resources(lock_names, wait_seconds=lock_wait_seconds) if host_lock else resources(lock_names)
                with lock_ctx:
                    if admit is not None:
                        admit()
                    record = execute_test_group(repo, folder, group, cold, effective_forks, timeout=timeout,
                                                gradle_workers=max_workers, intensity=locked_intensity,
                                                precompiled=precompiled)
                    result['groups'].append(record)
                    if admit is not None:
                        admit()
                if not record['command']['passed'] or record['tests']['status'] != 'passed':
                    raise RuntimeError(gradle_failure(folder/'command', folder.name))
                tasks = {MODULES[module][0] for module in group['tests']}
                if (prepared or precompiled) and any(row.get('didWork') for row in record['tests']['tasks'] if row['task'] not in tasks):
                    raise RuntimeError('Prepared compilation or packaging executed again')
                record['methodOwners'] = method_owners(group, record['tests'])
            if plan['pythonTests']:
                if any(p.startswith('Engine/research/python/tests/') for p in plan['pythonTests']):
                    prepare_research_worker_classpath(
                        repo,
                        effective_records=[r.get('tests', {}).get('effective') for r in result['groups']],
                        session_distribution=session_distribution,
                        lock_already_held=False,
                        lock_wait_seconds=lock_wait_seconds,
                        host_lock=host_lock,
                        build_workers=max_workers,
                        intensity=locked_intensity,
                        timeout=timeout,
                        output=output,
                        cold=cold,
                    )
                if admit is not None:
                    admit()

                def run_python_item(index_and_path):
                    index, path = index_and_path
                    summary = output/('python-'+str(index)+'.json')
                    argv = [sys.executable, '-B', str(repo/'SimulationTest/ci/python_check.py'),
                            '--test', str(repo/path), '--output', str(summary)]
                    env = None
                    if session_distribution is not None and path == 'SimulationTest/tools/test_platform_session_cli.py':
                        env = dict(os.environ, REFORGE_SESSION_TEST_DISTRIBUTION=str(session_distribution))
                    command = execute_step(argv, repo, output/('python-'+str(index)), timeout=timeout, env=env)
                    measured = json.loads(summary.read_text(encoding='utf8')) if summary.exists() else dict(status='execution-failed')
                    return index, path, command, measured

                items = list(enumerate(plan['pythonTests']))
                py_workers = min(max_workers, len(items))
                if py_workers > 1 and len(items) > 1:
                    with ThreadPoolExecutor(max_workers=py_workers) as pool:
                        completed_py = list(pool.map(run_python_item, items))
                else:
                    completed_py = [run_python_item(item) for item in items]

                completed_py.sort(key=lambda row: row[0])
                for _, path, command, measured in completed_py:
                    result['pythonCoverage'].append(dict(path=path, command=command, result=measured,
                                                         suites=plan['pythonOwners'][path]))
                if admit is not None:
                    admit()
                for _, path, command, measured in completed_py:
                    if not command['passed'] or measured.get('status') != 'passed':
                        raise RuntimeError('Python mechanism did not pass: '+path)
            result['toolchainAfter'] = toolchain_identity()
            source_drifted = (repo_metadata_snapshot(repo) != initial_meta) if initial_meta is not None else (identities(repo) != initial)
            if source_drifted or result['toolchainAfter'] != toolchain:
                raise RuntimeError('Source, input or toolchain changed during development check')
            result['cpuCapApplied'] = bool(cpu_job.applied)
            result['cpuCapReason'] = cpu_job.reason
            result['status'] = 'passed'
    except Exception as error:
        result['error'] = str(error)
    result['elapsedSeconds'] = time.monotonic()-started
    (output/'result.json').write_text(json.dumps(result, ensure_ascii=True, indent=2)+'\n', encoding='utf8')
    print(json.dumps(dict(status=result['status'], output=str(output), error=result.get('error')), ensure_ascii=True))
    return 0 if result['status']=='passed' else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--suite', action='append', required=True, help='Public named mechanism suite; repeat to combine')
    parser.add_argument('--list', action='store_true', help='List exact selection without execution')
    parser.add_argument('--output', type=Path, help='New result directory; previous results are never consumed')
    parser.add_argument('--cold', action='store_true', help='Single-use daemon and full task rebuild')
    parser.add_argument('--isolated', action='store_true', help='Cold check in a fresh public source/project copy')
    parser.add_argument('--test-forks', type=test_forks, default=None, help='Bound independent test JVMs: 1, 2, 3, 4 or 8; PC stays serial')
    parser.add_argument('--gradle-workers', type=gradle_workers, default=None, help='Bound Gradle max workers independently (1..16)')
    parser.add_argument('--intensity', type=parse_test_intensity, default=None,
                        help='Adaptive test intensity profile: eco, balanced, full or auto')
    args = parser.parse_args()
    try:
        plan = plan_development(REPO, args.suite)
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.error(str(error))
    if args.list:
        tc = test_concurrency(
            {m: [] for g in plan['groups'] for m in g['tests']}, args.test_forks, args.gradle_workers,
            intensity=args.intensity)
        print(json.dumps(dict(plan, intensityProfile=tc['intensityProfile'], testConcurrency=tc), ensure_ascii=True))
        return 0
    if args.output is None or args.output.exists():
        parser.error('--output must name a new result directory')
    if args.isolated and not args.cold:
        parser.error('--isolated requires --cold; warm checks reuse the current project build')
    repo = REPO
    if args.isolated:
        repo = Path(tempfile.mkdtemp(prefix='reforge-development-cold-'))
        for path in source_files(REPO):
            target = repo/path.relative_to(REPO); target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
    return run_development(repo, args.output.resolve(), plan, args.cold, args.test_forks,
                           workers_gradle=args.gradle_workers, intensity=args.intensity)


if __name__ == '__main__':
    raise SystemExit(main())
