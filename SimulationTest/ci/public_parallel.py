"""Freeze and check one public CI plan across independent workspaces."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import re
import shutil
from statistics import median
import subprocess
import tarfile
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener, urlopen
import zipfile

from development_check import gradle_failure, plan_mechanisms, resources, run_development
from public_batch import plan_layer, verify_mechanism_receipt
from public_check import (
    REPO, build_shared_distribution, execute_command, identities, verify_scenario_sources,
)
from public_distribution import digest, package_files, toolchain_identity
from public_scenarios import run_scenarios


MECHANISMS = ('mechanisms-1', 'mechanisms-2', 'mechanisms-3', 'mechanisms-4', 'mechanisms-5', 'mechanisms-6')
KNOWN_MECHANISM_MODULES = ('core', 'client', 'pc', 'research', 'tools')
PRECOMPILED_BUILD_SUBTREES = tuple(
    f'{prefix}{leaf}'
    for prefix in ('', 'core/', 'client/', 'pc/', 'research/')
    for leaf in ('classes', 'resources', 'libs')
)
PRODUCTION = ('production-1', 'production-2', 'production-3')
SCENARIOS = (*PRODUCTION, 'other-short', 'content-three-formats')
LONG_SHARDS = ('long-1', 'long-2', 'long-3')
COLD_BUILD_TIMEOUT = 900
MECHANISM_COMMAND_TIMEOUT = 1500
COMMAND_TIMEOUT = 600
LONG_COMMAND_TIMEOUT = 900
FORKS = 4
# Wall-clock assertions need an exclusive test worker. These classes retain
# their fixture and ownership but run in a separate invocation on the shard.
EXCLUSIVE_TESTS = {
    ('core', 'com.rustedwarfare.reforge.core.sim.EngP029002FactoryRowSaturationAndEscapeTest'),
}
WORKERS = 4


def is_mechanism_shard(shard):
    return shard == 'mechanisms' or shard in MECHANISMS


def mechanism_plan_for_shard(bundle, shard):
    if shard in MECHANISMS and 'mechanismShards' in bundle:
        return bundle['mechanismShards'][shard]
    return bundle['mechanisms']


def _validate_positive_timing_map(mapping, label):
    for key, seconds in mapping.items():
        if not isinstance(seconds, (int, float)) or isinstance(seconds, bool) or not math.isfinite(seconds) or seconds <= 0:
            raise ValueError(f'{label} timing values must be positive finite numbers: {key}={seconds!r}')


def load_mechanism_timings(repo):
    path = Path(repo) / 'SimulationTest/ci/public_mechanism_timings.json'
    if not path.is_file():
        return dict(source='uniform-fallback-v1', jvmSeconds={}, pythonSeconds={})
    return read_json(path)


def allocate_mechanisms(mechanisms, timing=None, *, return_weights=False):
    known_modules = set(KNOWN_MECHANISM_MODULES)
    for group in mechanisms['groups']:
        unknown = set(group['tests']) - known_modules
        if unknown:
            raise ValueError('Unassigned mechanism module(s): ' + ', '.join(sorted(unknown)))

    if timing is None:
        timing = load_mechanism_timings(REPO)
    jvm_timings = timing.get('jvmSeconds', {})
    py_timings = timing.get('pythonSeconds', {})
    if not isinstance(jvm_timings, dict) or not isinstance(py_timings, dict):
        raise ValueError('Mechanism timings must provide jvmSeconds and pythonSeconds dictionaries')
    _validate_positive_timing_map(py_timings, 'Python mechanism')

    module_exact = {}
    module_short = {}
    module_median = {}
    for mod in KNOWN_MECHANISM_MODULES:
        raw_mod = jvm_timings.get(mod, {})
        if not isinstance(raw_mod, dict):
            raise ValueError(f'JVM timing table for {mod} must be a dictionary')
        _validate_positive_timing_map(raw_mod, f'JVM ({mod})')
        module_exact[mod] = raw_mod
        module_median[mod] = float(median(raw_mod.values())) if raw_mod else 1.0
        short_buckets = {}
        for fqcn, sec in raw_mod.items():
            short_buckets.setdefault(fqcn.rsplit('.', 1)[-1], []).append(float(sec))
        module_short[mod] = {short: float(median(vals)) for short, vals in short_buckets.items()}

    py_median = float(median(py_timings.values())) if py_timings else 1.0

    def resolve_jvm_weight(mod, cls):
        exact = module_exact[mod].get(cls)
        if exact is not None:
            return float(exact)
        short = cls.rsplit('.', 1)[-1]
        by_short = module_short[mod].get(short)
        if by_short is not None:
            return by_short
        return module_median[mod]

    def resolve_py_weight(rel_path):
        exact = py_timings.get(rel_path)
        return float(exact) if exact is not None else py_median

    serial_items = []
    parallel_items = []
    expected_pairs = []
    for g_idx, group in enumerate(mechanisms['groups']):
        fixture = group['fixture']
        for mod, classes in group['tests'].items():
            for cls in classes:
                expected_pairs.append((fixture, mod, cls))
                w = resolve_jvm_weight(mod, cls)
                if (mod, cls) in EXCLUSIVE_TESTS:
                    # Count occupied worker-seconds, including slots held idle.
                    w *= FORKS
                tie = f"0:{fixture or ''}:{mod}:{cls}"
                entry = (w, tie, 'jvm', (g_idx, fixture, mod, cls))
                if mod == 'pc':
                    serial_items.append(entry)
                else:
                    parallel_items.append(entry)
    expected_py = list(mechanisms['pythonTests'])
    for rel_path in expected_py:
        w = resolve_py_weight(rel_path)
        parallel_items.append((w, f'1:{rel_path}', 'py', rel_path))

    shard_weights = {shard: 0.0 for shard in MECHANISMS}
    jvm_assignments = {shard: set() for shard in MECHANISMS}
    py_assignments = {shard: set() for shard in MECHANISMS}

    # Stage 1: Balance serial (:pc:test maxParallelForks=1) items first so no shard hits a 1-core serial tail.
    # Stage 2: Balance all parallel (core/client/research/tools/python) items on top of the seeded shard weights.
    for batch in (serial_items, parallel_items):
        for weight, _, kind, payload in sorted(batch, key=lambda row: (-round(row[0], 6), row[1])):
            target_shard = min(MECHANISMS, key=lambda name: (round(shard_weights[name], 6), name))
            shard_weights[target_shard] += weight
            if kind == 'jvm':
                jvm_assignments[target_shard].add(payload)
            else:
                py_assignments[target_shard].add(payload)

    shards = {}
    assigned_pairs = []
    assigned_py = []
    for shard in MECHANISMS:
        picked_jvm = jvm_assignments[shard]
        picked_py_set = py_assignments[shard]
        groups = []
        for g_idx, group in enumerate(mechanisms['groups']):
            fixture = group['fixture']
            sub_tests = {}
            sub_owners = {}
            claimed_suites = set()
            for mod, classes in group['tests'].items():
                picked = [cls for cls in classes if (g_idx, fixture, mod, cls) in picked_jvm]
                for cls in picked:
                    if (mod, cls) in EXCLUSIVE_TESTS:
                        owners = list(group['owners'][mod][cls])
                        groups.append(dict(fixture=fixture, tests={mod: [cls]},
                                           suites=[s for s in group['suites'] if s in owners],
                                           owners={mod: {cls: owners}}))
                        assigned_pairs.append((fixture, mod, cls))
                picked = [cls for cls in picked if (mod, cls) not in EXCLUSIVE_TESTS]
                if picked:
                    sub_tests[mod] = picked
                    sub_owners[mod] = {cls: list(group['owners'][mod][cls]) for cls in picked}
                    for cls in picked:
                        claimed_suites.update(group['owners'][mod][cls])
                        assigned_pairs.append((fixture, mod, cls))
            if sub_tests:
                groups.append(dict(
                    fixture=fixture,
                    tests=sub_tests,
                    suites=[s for s in group['suites'] if s in claimed_suites],
                    owners=sub_owners,
                ))
        py_tests = [p for p in expected_py if p in picked_py_set]
        assigned_py.extend(py_tests)
        py_owners = {p: list(mechanisms['pythonOwners'][p]) for p in py_tests}
        if not groups and not py_tests:
            raise ValueError(f'Public mechanism shard is empty: {shard}')
        dedup = [
            row for row in mechanisms.get('deduplicated', [])
            if any(g['fixture'] == row['fixture'] and row['testClass'] in g['tests'].get(row['module'], ())
                   for g in groups)
        ]
        shards[shard] = dict(groups=groups, pythonTests=py_tests, pythonOwners=py_owners, deduplicated=dedup)

    if len(assigned_pairs) != len(expected_pairs) or set(assigned_pairs) != set(expected_pairs):
        raise ValueError('Mechanism shard partition lost or duplicated test classes')
    if len(assigned_py) != len(expected_py) or set(assigned_py) != set(expected_py):
        raise ValueError('Mechanism shard partition lost or duplicated Python scripts')
    if return_weights:
        return shards, {k: round(v, 3) for k, v in shard_weights.items()}
    return shards


def write_json(path, value):
    with path.open('x', encoding='utf8', newline='\n') as stream:
        json.dump(value, stream, ensure_ascii=True, separators=(',', ':'))
        stream.write('\n')


def read_json(path):
    return json.loads(path.read_bytes())


def checked_json(path, expected):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f'JSON digest differs: {path}')
    return json.loads(data)


def git(repo, *args):
    return subprocess.check_output(['git', *args], cwd=repo, text=True, timeout=30).strip()


def candidate(repo):
    checkout, tree = git(repo, 'rev-parse', 'HEAD', 'HEAD^{tree}').splitlines()
    head, base = checkout, None
    cloud = os.environ.get('GITHUB_ACTIONS') == 'true'
    event = os.environ.get('GITHUB_EVENT_NAME') if cloud else 'local'
    if cloud:
        if checkout != os.environ['GITHUB_SHA'] or git(repo, 'status', '--porcelain', '--untracked-files=no'):
            raise ValueError('Cloud checkout differs from the designated clean commit')
        if event == 'pull_request':
            pr = read_json(Path(os.environ['GITHUB_EVENT_PATH']))['pull_request']
            head, base = pr['head']['sha'], pr['base']['sha']
            parents = [line.split()[1] for line in git(repo, 'cat-file', 'commit', checkout).split('\n\n', 1)[0].splitlines()
                       if line.startswith('parent ')]
            if parents != [base, head]:
                raise ValueError('Checkout merge parents differ from the PR base and head')
    return dict(head=head, base=base, checkout=checkout, tree=tree, event=event,
                run=os.environ['GITHUB_RUN_ID'] if cloud else 'local',
                attempt=os.environ['GITHUB_RUN_ATTEMPT'] if cloud else '1')


def toolchain(repo):
    java = toolchain_identity()
    wrapper = repo/'SimulationTest/gradle/wrapper'
    return dict(java={key: java[key]['sha256'] for key in ('java', 'javac', 'release')},
                javaVersion=(Path(java['release']['path']).read_text(encoding='utf8').splitlines()),
                python=platform.python_version(), runnerOS=platform.system(), architecture=platform.machine(),
                gradleWrapper=digest(wrapper/'gradle-wrapper.jar'),
                gradleProperties=digest(wrapper/'gradle-wrapper.properties'),
                gradleDistribution=next(line.split('=', 1)[1] for line in
                    (wrapper/'gradle-wrapper.properties').read_text(encoding='utf8').splitlines()
                    if line.startswith('distributionUrl=')),
                gradleUserConfig=[row['sha256'] for row in java['gradleUserConfig']])


def gradle_version(text):
    header = re.findall(r'^Gradle (\S+)\s*$', text, re.MULTILINE)
    fields = dict(re.findall(r'^(Build time|Revision|Kotlin|Groovy|Ant):\s+([^\r\n]+)', text, re.MULTILINE))
    if len(header) != 1 or len(fields) != 5 or not re.fullmatch(r'[0-9a-f]{40}', fields['Revision']):
        raise ValueError('Incomplete actual Gradle version receipt')
    return dict(version=header[0], **fields)


def measure_gradle(repo, output):
    project = repo/'SimulationTest'
    wrapper = [str(project/'gradlew.bat')] if os.name == 'nt' else ['sh', str(project/'gradlew')]
    process = execute_command(output, 'gradle-version', wrapper+['--version'], project, COLD_BUILD_TIMEOUT)
    if not process['passed']:
        raise ValueError('Could not resolve the actual Gradle distribution')
    return gradle_version((output/'gradle-version-process/stdout.log').read_text(encoding='utf8'))


def allocate(cases, timing):
    rows = {name: [] for name in SCENARIOS}
    weights = {name: 0 for name in PRODUCTION}
    for values in timing.values():
        if not values or any(not math.isfinite(seconds) or seconds <= 0 for seconds in values.values()):
            raise ValueError('Scenario timing values must be positive and finite')
    fallback = {backend: median(values.values()) for backend, values in timing.items()}
    production = []
    for case in cases:
        suite = case['suite']
        if suite == 'production-combat':
            backend, key = case.get('backend', 'core'), case['id']
            production.append((timing[backend].get(key, fallback[backend]), key, case))
        else:
            rows[suite if suite == 'content-three-formats' else 'other-short'].append(case)
    for seconds, _, case in sorted(production, key=lambda row: (-row[0], row[1])):
        shard = min(PRODUCTION, key=lambda name: (weights[name], name))
        rows[shard].append(case)
        weights[shard] += seconds
    return rows


def copy_distribution(package, archive, files):
    with tarfile.open(archive, 'x') as output:
        for row in files:
            output.add(package/row['path'], arcname=row['path'], recursive=False)
    if package_files(package) != files:
        raise ValueError('Package members changed during transfer creation')


def verify_distribution(archive, expected_sha, destination, files):
    if digest(archive) != expected_sha:
        raise ValueError('Transferred distribution archive digest differs')
    with tarfile.open(archive, 'r') as incoming:
        members = incoming.getmembers()
        expected_names = [row['path'] for row in files]
        if [member.name for member in members] != expected_names:
            raise ValueError('Transferred distribution member names differ')
        if any(not member.isfile() for member in members):
            raise ValueError('Transferred distribution must contain only ordinary files')
        destination.mkdir()
        incoming.extractall(destination, members=members, filter='data')
    if package_files(destination) != files:
        raise ValueError('Relocated distribution member bytes differ')
    return destination


def allocate_long(cases):
    rows = {name: [] for name in LONG_SHARDS}
    session_cases = [case for case in cases if case.get('backend') == 'session']
    core_cases = [case for case in cases if case.get('backend') != 'session']
    ordered = [*session_cases, *core_cases]
    for index, case in enumerate(ordered):
        rows[LONG_SHARDS[index % len(LONG_SHARDS)]].append(case)
    if any(not rows[name] for name in LONG_SHARDS):
        raise ValueError('A public long scenario shard is empty')
    return rows


def checked_plan(transfer, expected):
    if transfer is None or not (transfer/'plan.json').is_file():
        raise ValueError('Missing current-attempt public-plan. Re-run all jobs for the same SHA.')
    return checked_json(transfer/'plan.json', expected)


def dependency_member(name, version):
    dist = f'wrapper/dists/gradle-{version}-bin/'
    return ('\\' not in name and '..' not in name.split('/') and not name.endswith(('.lock', '.lck', '/gc.properties'))
            and (name.startswith(('caches/modules-2/files-2.1/', 'caches/modules-2/metadata-2.',
                                  'caches/modules-2/resources-2.1/'))
                 or (name.startswith(dist) and not name.endswith('.zip'))))


def require_gradle_files(names, version):
    marker = f'/gradle-{version}-bin.zip.ok'
    launcher = f'/gradle-{version}/lib/gradle-launcher-{version}.jar'
    if not any(name.endswith(marker) and name[:-len(marker)] + launcher in names for name in names):
        raise ValueError(f'Gradle dependency transfer: missing wrapper {version}')
    if not any(name.startswith('caches/modules-2/files-2.1/') for name in names):
        raise ValueError('Gradle dependency transfer: missing modules-2 artifacts')


def pack_gradle(home, archive, version):
    # Resolve the test runtime classpaths in prepare before taking this snapshot, even on a cache hit.
    names = set()
    with tarfile.open(archive, 'x', dereference=True) as output:
        for prefix in (f'wrapper/dists/gradle-{version}-bin', 'caches/modules-2'):
            for path in sorted((home/prefix).rglob('*')):
                name = path.relative_to(home).as_posix()
                if path.is_file() and dependency_member(name, version):
                    if path.is_symlink() or not path.resolve().is_relative_to((home/prefix).absolute()):
                        raise ValueError('Unexpected redirected Gradle dependency')
                    output.add(path, arcname=name, recursive=False)
                    names.add(name)
    require_gradle_files(names, version)
    return digest(archive)


def install_gradle(archive, expected, home, version):
    if not archive.is_file():
        raise ValueError('Gradle dependency transfer: missing current-attempt archive')
    if digest(archive) != expected:
        raise ValueError('Gradle dependency transfer: archive digest differs')
    with tarfile.open(archive, 'r') as incoming:
        members = incoming.getmembers()
        names = {m.name for m in members}
        if len(names) != len(members) or any(not m.isfile() or not dependency_member(m.name, version) for m in members):
            raise ValueError('Unexpected Gradle dependency member')
        require_gradle_files(names, version)
        home.mkdir(parents=True, exist_ok=False)
        incoming.extractall(home, members=members, filter='data')


def stage_precompiled_test_build(sim_build_dir, stage_dir):
    stage_dir.mkdir(parents=True)
    copied_any = False
    for subtree in PRECOMPILED_BUILD_SUBTREES:
        src = sim_build_dir / subtree
        if src.is_dir():
            dst = stage_dir / subtree
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copytree(src, dst)
            copied_any = True
    if not copied_any:
        raise ValueError('No precompiled test classes/libs found under SimulationTest/build')
    return package_files(stage_dir)


def install_precompiled_test_build(archive, expected_sha, stage_dir, sim_build_dir, expected_files):
    if archive is None or not Path(archive).is_file():
        raise ValueError('Missing precompiled test-build transfer archive')
    allowed_prefixes = tuple(sub + '/' for sub in PRECOMPILED_BUILD_SUBTREES)
    for row in expected_files:
        rel = row.get('path', '')
        if not rel.startswith(allowed_prefixes) or '/..' in rel or rel.startswith('..'):
            raise ValueError(f'Unexpected precompiled test-build member path: {rel}')
    verified_stage = verify_distribution(archive, expected_sha, stage_dir, expected_files)
    sim_build_dir.mkdir(parents=True, exist_ok=True)
    for subtree in PRECOMPILED_BUILD_SUBTREES:
        src = verified_stage / subtree
        dst = sim_build_dir / subtree
        if dst.exists():
            shutil.rmtree(dst)
        if src.is_dir():
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copytree(src, dst)
    shutil.rmtree(verified_stage)


def run_engine_detekt(repo, output):
    engine_dir = repo / 'Engine'
    wrapper = [str(engine_dir / 'gradlew.bat')] if os.name == 'nt' else ['sh', str(engine_dir / 'gradlew')]
    daemon_flag = '--no-daemon' if os.environ.get('GITHUB_ACTIONS') == 'true' else '--daemon'
    measured = execute_command(
        output,
        'engine-detekt',
        wrapper + ['detekt', daemon_flag, '--console=plain'],
        engine_dir,
        COLD_BUILD_TIMEOUT,
    )
    if not measured['passed']:
        raise ValueError('Engine 5-module detekt failed during preparation')
    return measured


def new_plan(repo, layer_kind='pr', *, all_formats=False):
    if layer_kind not in ('pr', 'long'):
        raise ValueError(f'Unsupported parallel layer: {layer_kind}')
    layer = plan_layer(repo, layer_kind, all_formats=all_formats)
    suites = [(row['name'], row['plan']) for row in layer['suites']]
    cases = [dict(case, suite=suite) for suite, selection in suites for case in selection['scenarios']]
    keys = [(case['suite'], case['id']) for case in cases]
    if len(set(keys)) != len(keys) or len({case['id'] for case in cases}) != len(cases):
        raise ValueError('Scenario identities must be unique across the public matrix')
    extra = dict(allFormats=True) if all_formats else {}
    if layer_kind == 'long':
        if any(selection['tests'] or selection.get('pythonTests') for _, selection in suites):
            raise ValueError('Continuous long layer cannot skip selected mechanism tests')
        shards = allocate_long(cases)
        return dict(layer=layer, mechanisms=None, shards=shards, timing='balanced-backend-round-robin-v1', **extra)
    timing = read_json(repo/'SimulationTest/ci/public_scenario_timings.json')
    mech_timing = load_mechanism_timings(repo)
    mechanisms = plan_mechanisms(suites)
    mechanism_shards, mechanism_weights = allocate_mechanisms(mechanisms, mech_timing, return_weights=True)
    shards = {**{name: [] for name in MECHANISMS}, **allocate(cases, timing['seconds'])}
    if any(not shards[shard] for shard in SCENARIOS):
        raise ValueError('A public scenario shard is empty')
    return dict(layer=layer, mechanisms=mechanisms, mechanismShards=mechanism_shards,
                mechanismWeights=mechanism_weights, mechanismTiming=mech_timing.get('source', 'lpt-v1'),
                shards=shards, timing=timing['source'], **extra)


def prepare(repo, output, layer_kind='pr', *, all_formats=False, run_detekt=True, transfer_gradle=False):
    output.mkdir(parents=True)
    transfer = output/'transfer'
    transfer.mkdir()
    started = time.monotonic()
    identity, sources, tools = candidate(repo), identities(repo), toolchain(repo)
    plan = new_plan(repo, layer_kind=layer_kind, all_formats=all_formats)
    detekt_receipt = None
    with resources(['build:'+str(repo/'Engine'), 'build:'+str(repo/'SimulationTest')]):
        gradle = measure_gradle(repo, output)
        if layer_kind == 'pr' and run_detekt:
            detekt_receipt = run_engine_detekt(repo, output)
        built = build_shared_distribution(
            repo,
            output/'build',
            sources,
            COLD_BUILD_TIMEOUT,
            preparation_plan=plan['layer'] if layer_kind == 'pr' else None,
        )
    if built['status'] != 'passed':
        if built.get('exitCode') != 0:
            raise ValueError(gradle_failure(output/'build/build-process', 'prepare'))
        raise ValueError(built.get('error', 'Distribution preparation failed'))
    package = output/'build/package'
    files = package_files(package)
    archive = transfer/'distribution.tar'
    packaged = time.monotonic()
    copy_distribution(package, archive, files)
    archive_sha = digest(archive)
    test_build_extra = {}
    test_archive_bytes = 0
    dependency_bytes = 0
    if layer_kind == 'pr':
        test_stage = output/'test-build-stage'
        test_files = stage_precompiled_test_build(repo/'SimulationTest/build', test_stage)
        test_archive = transfer/'test-build.tar'
        copy_distribution(test_stage, test_archive, test_files)
        shutil.rmtree(test_stage)
        test_archive_sha = digest(test_archive)
        test_archive_bytes = test_archive.stat().st_size
        test_build_extra = dict(testBuildFiles=test_files, testArchiveSha256=test_archive_sha)
        if transfer_gradle:
            home = Path(os.environ.get('GRADLE_USER_HOME', Path.home()/'.gradle')).resolve()
            dependency_archive = transfer/'gradle-dependencies.tar'
            test_build_extra['dependencySha256'] = pack_gradle(home, dependency_archive, gradle['version'])
            dependency_bytes = dependency_archive.stat().st_size
    if candidate(repo) != identity or identities(repo) != sources or toolchain(repo) != tools:
        raise ValueError('Identity changed during preparation')
    bundle = dict(plan, schemaVersion=1, identity=identity, source=sources, toolchain=tools, gradle=gradle, files=files,
                  archiveSha256=archive_sha, **test_build_extra)
    write_json(transfer/'plan.json', bundle)
    write_json(output/'preparation.json', dict(identity=identity, toolchain=tools, gradle=gradle,
        detekt=detekt_receipt, build=built,
        archiveBytes=archive.stat().st_size, testArchiveBytes=test_archive_bytes, dependencyBytes=dependency_bytes,
        packingSeconds=time.monotonic()-packaged,
        elapsedSeconds=time.monotonic()-started))
    return digest(transfer/'plan.json')


def scenario_coverage(cases, execution):
    if (execution['status'] != 'passed' or execution['firstError'] is not None
            or execution['requestedWorkers'] != WORKERS or execution['peakRunning'] > WORKERS
            or [row['id'] for row in execution['items']] != [case['id'] for case in cases]):
        raise ValueError('Current scenario execution is incomplete')
    current = []
    for case, row in zip(cases, execution['items']):
        name = case['id']
        commands = scenario_commands(case)
        if (row['status'] != 'passed' or row['archive']['id'] != name or row['kind'] != case['kind']
                or not row['endedUnix'] >= row['startedUnix']
                or [command['name'] for command in row['commands']] != commands
                or any(command['exitCode'] != 0 or command['firstError'] is not None for command in row['commands'])):
            raise ValueError(f'Incomplete scenario receipt: {name}')
        current.append(dict(suite=case['suite'], id=row['id'], kind=row['kind'], status=row['status'],
                            elapsedSeconds=row['endedUnix']-row['startedUnix'], commands=commands,
                            archive=row['archive']))
    return dict(scenarios=current)


def scenario_commands(case):
    name = case['id']
    commands = [name]
    if case.get('recompare'):
        commands.append(name+'-recompare')
    if case.get('archiveAssertions'):
        commands.append(name+'-assertions')
    return commands


def verify_scenario_coverage(coverage, cases):
    current = coverage['scenarios']
    if len(current) != len(cases):
        raise ValueError('Scenario coverage differs')
    for row, case in zip(current, cases):
        if (any(row[key] != case[key] for key in ('suite', 'id', 'kind'))
                or row['status'] != 'passed' or row['commands'] != scenario_commands(case)
                or row['archive']['id'] != case['id'] or row['archive']['kind'] != case['kind']
                or not math.isfinite(row['elapsedSeconds']) or row['elapsedSeconds'] < 0):
            raise ValueError(f'Scenario receipt differs: {case["id"]}')


def mechanism_coverage(measured):
    return dict(groups=[dict(fixture=group['selection']['fixture'], methods=group['methodOwners'])
                        for group in measured['groups']],
                python=[dict(path=row['path'], suites=row['suites'], tests=row['result']['tests'])
                        for row in measured['pythonCoverage']])


def verify_mechanism_coverage(coverage, plan):
    groups = coverage['groups']
    if len(groups) != len(plan['groups']) or [row['path'] for row in coverage['python']] != plan['pythonTests']:
        raise ValueError('Mechanism group or Python script coverage differs')
    for row in coverage['python']:
        if row['suites'] != plan['pythonOwners'][row['path']] or row['tests'] < 1:
            raise ValueError('Python script execution or owners differ')
    for actual, expected in zip(groups, plan['groups']):
        methods = actual['methods']
        classes = {(module, name) for module, names in expected['tests'].items() for name in names}
        counts = {(row['module'], row['className'], row['method']) for row in methods}
        if (actual['fixture'] != expected['fixture'] or len(counts) != len(methods)
                or {(module, name) for module, name, _ in counts} != classes
                or any(not row['method'] or row['suites'] != expected['owners'][row['module']][row['className']]
                       for row in methods)):
            raise ValueError('JVM fixture, class, method or suite owner coverage differs')


def verify_sharded_mechanism_conservation(receipts, full_plan):
    expected_classes = {(g['fixture'], mod, cls): g['owners'][mod][cls]
                        for g in full_plan['groups'] for mod, classes in g['tests'].items() for cls in classes}
    seen_methods = set()
    seen_classes = {}
    seen_python = []
    seen_python_set = set()
    for shard in MECHANISMS:
        coverage = receipts[shard]['coverage']
        for row in coverage['python']:
            if row['suites'] != full_plan['pythonOwners'].get(row['path']) or row['tests'] < 1:
                raise ValueError('Sharded Python script execution or owners differ')
            if row['path'] in seen_python_set:
                raise ValueError('Duplicate Python script across mechanism shards')
            seen_python_set.add(row['path'])
            seen_python.append(row['path'])
        for group in coverage['groups']:
            fixture = group['fixture']
            shard_group_classes = set()
            for method in group['methods']:
                key = (fixture, method['module'], method['className'], method['method'])
                if not method['method'] or key in seen_methods:
                    raise ValueError('Duplicate or empty JVM method across mechanism shards')
                seen_methods.add(key)
                cls_key = (fixture, method['module'], method['className'])
                shard_group_classes.add(cls_key)
                if method['suites'] != expected_classes.get(cls_key):
                    raise ValueError('Sharded JVM suite owner coverage differs')
            for cls_key in shard_group_classes:
                if cls_key in seen_classes:
                    raise ValueError('Duplicate JVM test class across mechanism shards')
                seen_classes[cls_key] = shard
    expected_py = full_plan['pythonTests']
    if (set(seen_classes) != set(expected_classes)
            or len(seen_python) != len(expected_py)
            or seen_python_set != set(expected_py)):
        raise ValueError('Total sharded mechanism coverage does not conserve planned JVM/Python selection')


def run_shard(repo, bundle, plan_sha, shard, archive, output, *, test_archive=None):
    output.mkdir(parents=True)
    started = time.monotonic()
    receipt = dict(shard=shard, planSha256=plan_sha, status='execution-failed', archiveSha256=None, gradle=None)
    try:
        receipt.update(identity=candidate(repo), toolchain=toolchain(repo))
        sources = identities(repo)
        if receipt['identity'] != bundle['identity'] or sources != bundle['source']:
            raise ValueError('Shard checkout, attempt or authored input differs')
        if receipt['toolchain'] != bundle['toolchain']:
            raise ValueError('Shard toolchain differs')
        cases = bundle['shards'][shard]
        distribution = verify_distribution(archive, bundle['archiveSha256'], output/'package', bundle['files'])
        receipt['archiveSha256'] = bundle['archiveSha256']

        def admit_distribution():
            if package_files(distribution) != bundle['files']:
                raise ValueError('Relocated distribution changed during verification')

        if is_mechanism_shard(shard):
            folder = output/'mechanisms'
            plan = mechanism_plan_for_shard(bundle, shard)
            if 'dependencySha256' in bundle:
                home = Path(os.environ['GRADLE_USER_HOME'])
                install_gradle(archive.with_name('gradle-dependencies.tar'), bundle['dependencySha256'],
                               home, bundle['gradle']['version'])
                receipt['dependencySha256'] = bundle['dependencySha256']
            receipt['gradle'] = measure_gradle(repo, output)
            if receipt['gradle'] != bundle['gradle']:
                raise ValueError('Actual Gradle distribution differs')
            use_precompiled = bool(bundle.get('testArchiveSha256'))
            if use_precompiled:
                with resources(['build:'+str(repo/'Engine'), 'build:'+str(repo/'SimulationTest')]):
                    install_precompiled_test_build(
                        test_archive,
                        bundle['testArchiveSha256'],
                        output/'precompiled-stage',
                        repo/'SimulationTest/build',
                        bundle['testBuildFiles'],
                    )
                receipt['testArchiveSha256'] = bundle['testArchiveSha256']
            def admit_mechanisms():
                admit_distribution()
                if identities(repo) != sources or candidate(repo) != bundle['identity'] or toolchain(repo) != receipt['toolchain']:
                    raise ValueError('Authored input, checkout or toolchain changed during mechanisms')
            if run_development(repo, folder, plan, False, FORKS, MECHANISM_COMMAND_TIMEOUT,
                               admit=admit_mechanisms, prepared=use_precompiled, precompiled=use_precompiled,
                               session_distribution=distribution):
                failure = read_json(folder/'result.json').get('error') if (folder/'result.json').is_file() else None
                raise ValueError(f'Fresh mechanisms failed: {failure or "missing execution receipt"}')
            receipt['coverage'] = mechanism_coverage(verify_mechanism_receipt(repo, folder, plan, sources))
        else:
            expected = {row['path']: row['sha256'] for row in sources}
            def admit(case):
                verify_scenario_sources(repo, case, expected)
                admit_distribution()
            folder = output/'scenarios'
            folder.mkdir()
            timeout = LONG_COMMAND_TIMEOUT if shard in LONG_SHARDS else COMMAND_TIMEOUT
            execution = run_scenarios(repo, folder, cases, distribution, WORKERS, timeout, admit, execute_command)
            if execution['status'] != 'passed':
                raise ValueError(f'Current scenarios failed: {execution["firstError"]}')
            receipt['coverage'] = scenario_coverage(cases, execution)
        if candidate(repo) != bundle['identity'] or identities(repo) != sources or toolchain(repo) != receipt['toolchain']:
            raise ValueError('Shard identity changed during execution')
        receipt['status'] = 'passed'
    except Exception as error:
        receipt['error'] = str(error)
    receipt['elapsedSeconds'] = time.monotonic()-started
    write_json(output/'receipt.json', receipt)
    return receipt


def inspect_raw_evidence(path, expected, receipt, bundle):
    if digest(path) != expected:
        raise ValueError('Raw artifact bytes differ from upload digest')
    mechanism = is_mechanism_shard(receipt['shard'])
    member = 'mechanisms/result.json' if mechanism else 'scenario-execution.json'
    with zipfile.ZipFile(path) as archive:
        if archive.namelist().count(member) != 1:
            raise ValueError(f'Raw artifact must contain a unique {member}')
        actual = json.loads(archive.read(member))
    if actual['status'] != 'passed':
        raise ValueError('Raw artifact reported a failed execution')
    if mechanism:
        expected_plan = mechanism_plan_for_shard(bundle, receipt['shard'])
        if (actual['selection'] != expected_plan or actual['source'] != bundle['source']
                or mechanism_coverage(actual) != receipt['coverage']):
            raise ValueError('Raw JVM/Python evidence does not match the shard receipt')
    elif scenario_coverage(bundle['shards'][receipt['shard']], actual) != receipt['coverage']:
        raise ValueError('Raw scenario evidence does not match the shard receipt')


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def download_raw(artifact_id, output):
    api = os.environ['GITHUB_API_URL']
    repo = os.environ['GITHUB_REPOSITORY']
    url = f'{api}/repos/{repo}/actions/artifacts/{artifact_id}/zip'
    request = Request(url, headers={'Authorization': 'Bearer '+os.environ['GH_TOKEN'],
                                    'Accept': 'application/vnd.github+json'})
    try:
        with build_opener(NoRedirect()).open(request, timeout=30):
            raise ValueError('Raw artifact API did not return an archive redirect')
    except HTTPError as response:
        with response:
            redirect = response.headers.get('Location')
            if response.code != 302 or not redirect or urlsplit(redirect).scheme != 'https':
                raise ValueError(f'Raw artifact unavailable (HTTP {response.code})') from None
    try:
        with urlopen(redirect, timeout=60) as archive, output.open('xb') as stream:
            shutil.copyfileobj(archive, stream, length=1024*1024)
    except OSError:
        raise ValueError('Could not download the raw artifact archive') from None


def verify_raw_artifacts(bundle, receipts, artifacts, folder, *, raw_prefix='public-raw'):
    if not receipts:
        return {}, []
    attempt = bundle['identity']['attempt']
    api = os.environ['GITHUB_API_URL']
    repo = os.environ['GITHUB_REPOSITORY']
    run = bundle['identity']['run']
    items = {}
    page = 1
    while True:
        url = f'{api}/repos/{repo}/actions/runs/{run}/artifacts?per_page=100&page={page}'
        headers = {'Authorization': 'Bearer '+os.environ['GH_TOKEN'], 'Accept': 'application/vnd.github+json'}
        with urlopen(Request(url, headers=headers), timeout=30) as response:
            batch = json.load(response)['artifacts']
        for artifact in batch:
            name = artifact['name']
            if name.startswith(f'{raw_prefix}-{attempt}-'):
                if name in items:
                    raise ValueError('Duplicate raw evidence artifact')
                items[name] = artifact
        if len(batch) < 100:
            break
        page += 1

    def verify(shard):
        artifact = items[f'{raw_prefix}-{attempt}-{shard}']
        expected = artifacts[shard]
        if artifact['expired'] or artifact['digest'] != 'sha256:'+expected:
            raise ValueError('Raw artifact missing, expired or disagrees with the upload digest')
        path = folder/(shard+'.zip')
        download_raw(artifact['id'], path)
        inspect_raw_evidence(path, expected, receipts[shard], bundle)
        return dict(id=artifact['id'], bytes=path.stat().st_size, sha256=expected)

    results, errors = {}, []
    with ThreadPoolExecutor(max_workers=6) as pool:
        futures = {shard: pool.submit(verify, shard) for shard in receipts}
        for shard, future in futures.items():
            try:
                results[shard] = future.result()
            except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
                errors.append(f'{shard} raw evidence: {error}')
    unexpected = set(items) - {f'{raw_prefix}-{attempt}-{shard}' for shard in bundle['shards']}
    if unexpected:
        errors.append('Unexpected raw artifacts: '+', '.join(sorted(unexpected)))
    return results, errors


def aggregate(bundle, plan_sha, folder, pins, jobs, artifacts, admit_raw, *, receipt_prefix='public-receipt', layer_kind=None):
    receipts, errors = {}, []
    attempt = bundle['identity']['attempt']
    expected = bundle['shards']
    effective_layer = layer_kind or bundle.get('layer', {}).get('kind', 'pr')
    required_jobs = ('prepare', 'scenarios') if effective_layer == 'long' else (
        'prepare', 'detekt', 'mechanism', 'scenarios'
    )
    inputs = {}
    for path in sorted(folder.glob('*/receipt.json')):
        try:
            receipt = read_json(path)
            shard = receipt['shard']
            if shard not in expected or shard in inputs:
                raise ValueError('Unexpected or duplicate shard')
            inputs[shard] = path
            receipts[shard] = receipt
        except (OSError, ValueError, KeyError, TypeError) as error:
            errors.append(f'{path.parent.name}: {error}')
    for job in required_jobs:
        if jobs.get(job) != 'success':
            errors.append(f'{job} job conclusion: {jobs.get(job)}')
    for shard, cases in expected.items():
        try:
            path = inputs[shard]
            if not re.fullmatch(r'[0-9a-f]{64}', artifacts.get(shard, '')):
                raise ValueError('Raw evidence artifact has no platform digest')
            if path.parent.name != f'{receipt_prefix}-{attempt}-{shard}':
                raise ValueError('Unexpected artifact name')
            row = checked_json(path, pins[shard])
            if row != receipts[shard]:
                raise ValueError('Receipt changed during summary')
            package = bundle['archiveSha256']
            if (row['identity'] != bundle['identity'] or row['toolchain'] != bundle['toolchain']
                    or row['planSha256'] != plan_sha or row['archiveSha256'] != package or row['status'] != 'passed'
                    or row['gradle'] != (bundle['gradle'] if is_mechanism_shard(shard) else None)):
                raise ValueError('Failed shard or receipt identity differs')
            if is_mechanism_shard(shard) and 'testArchiveSha256' in bundle:
                if row.get('testArchiveSha256') != bundle['testArchiveSha256']:
                    raise ValueError('Mechanism shard precompiled test-build digest differs')
            if is_mechanism_shard(shard):
                if row.get('dependencySha256') != bundle.get('dependencySha256'):
                    raise ValueError('Mechanism shard dependency digest differs')
                verify_mechanism_coverage(row['coverage'], mechanism_plan_for_shard(bundle, shard))
            else:
                verify_scenario_coverage(row['coverage'], cases)
            admit_raw(shard, row)
        except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
            errors.append(f'{shard}: {error}')
    if 'mechanismShards' in bundle and all(shard in receipts for shard in MECHANISMS):
        try:
            verify_sharded_mechanism_conservation(receipts, bundle['mechanisms'])
        except (ValueError, KeyError, TypeError) as error:
            errors.append(f'mechanisms-conservation: {error}')
    return dict(identity=bundle['identity'], planSha256=plan_sha, jobs=jobs, receipts=receipts, evidenceArtifacts=artifacts, errors=errors,
                status='execution-failed' if errors else 'passed')


def output_pin(name, sha):
    if path := os.environ.get('GITHUB_OUTPUT'):
        with Path(path).open('a', encoding='utf8') as stream:
            stream.write(f'{name}={sha}\n')
    print(f'{name}={sha}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['prepare', 'shard', 'summary'])
    parser.add_argument('--layer', choices=['pr', 'long'], default='pr')
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--transfer', type=Path)
    parser.add_argument('--transfer-gradle', action='store_true', help='Package the prepared CI dependency cache for offline shards')
    parser.add_argument('--plan-sha', default=os.environ.get('PUBLIC_PLAN_SHA'))
    parser.add_argument('--shard', choices=('mechanisms', *MECHANISMS, *SCENARIOS, *LONG_SHARDS))
    parser.add_argument('--receipts', type=Path)
    parser.add_argument('--all-formats', action='store_true',
                        help='Expand all equivalentTo aliases and execute all three-format scenarios')
    parser.add_argument('--skip-detekt', action='store_true',
                        help='Skip running Engine detekt inside prepare when a dedicated parallel detekt job runs it')
    args = parser.parse_args()
    output = args.output.resolve()
    if args.action == 'prepare':
        output_pin(
            'plan_sha',
            prepare(REPO, output, layer_kind=args.layer, all_formats=args.all_formats, run_detekt=not args.skip_detekt,
                    transfer_gradle=args.transfer_gradle),
        )
        return 0
    if args.action == 'shard':
        try:
            bundle = checked_plan(args.transfer, args.plan_sha)
        except (OSError, ValueError, TypeError) as error:
            output.mkdir(parents=True)
            write_json(output/'receipt.json', dict(shard=args.shard, planSha256=args.plan_sha,
                                                  status='execution-failed', error=str(error)))
            print(str(error))
            return 1
        test_archive = args.transfer/'test-build.tar' if args.transfer is not None else None
        receipt = run_shard(REPO, bundle, args.plan_sha, args.shard, args.transfer/'distribution.tar', output,
                            test_archive=test_archive)
        output_pin(args.shard.replace('-', '_'), digest(output/'receipt.json'))
        if receipt['status'] != 'passed':
            print(receipt['error'])
        return int(receipt['status'] != 'passed')
    output.mkdir(parents=True)
    jobs = json.loads(os.environ['PUBLIC_JOBS'])
    receipt_prefix = 'public-long-receipt' if args.layer == 'long' else 'public-receipt'
    raw_prefix = 'public-long-raw' if args.layer == 'long' else 'public-raw'
    try:
        bundle = checked_plan(args.transfer, args.plan_sha)
        if (bundle['identity'] != candidate(REPO) or bundle['source'] != identities(REPO)
                or bundle.get('layer', {}).get('kind') != args.layer
                or bool(bundle.get('allFormats', False)) != bool(args.all_formats)
                or any(bundle[key] != value for key, value in new_plan(REPO, layer_kind=args.layer, all_formats=args.all_formats).items())):
            raise ValueError('Summary checkout, attempt or planned coverage differs')
        admitted = {}
        artifacts = json.loads(os.environ['PUBLIC_ARTIFACTS'])
        result = aggregate(bundle, args.plan_sha, args.receipts, json.loads(os.environ['PUBLIC_PINS']), jobs,
                           artifacts, admitted.__setitem__, receipt_prefix=receipt_prefix, layer_kind=args.layer)
        try:
            with tempfile.TemporaryDirectory(prefix='public-raw-evidence-') as raw:
                verified, errors = verify_raw_artifacts(bundle, admitted, artifacts, Path(raw), raw_prefix=raw_prefix)
        except (OSError, ValueError, KeyError, TypeError) as error:
            verified, errors = {}, [f'Raw artifact enumeration failed: {error}']
        result['verifiedRawEvidence'] = verified
        result['errors'].extend(errors)
        if set(verified) != set(bundle['shards']):
            result['errors'].append('Raw evidence did not verify for all shards')
        if result['errors']:
            result['status'] = 'execution-failed'
    except (OSError, ValueError, KeyError, TypeError) as error:
        result = dict(status='execution-failed', jobs=jobs, errors=[str(error)])
    write_json(output/'result.json', result)
    print(json.dumps(dict(status=result['status'], errors=result['errors'])))
    return int(result['status'] != 'passed')


if __name__ == '__main__':
    raise SystemExit(main())
