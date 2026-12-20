"""Single-root JUnit inventory, scheduling and exact execution reconciliation."""
import argparse
from collections import defaultdict
import fnmatch
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import uuid

CI = Path(__file__).resolve().parent
ROOT = CI.parents[1]
ENGINE = ROOT/'Engine'
PUBLIC = ROOT/'SimulationTest/public'
MODULES = ('core','client','pc','android','research','scenario-test')
BASE = 'platform-basics'
FORMATS = 'content-three-formats'
SCENARIOS = 'com.rustedwarfare.reforge.testing.PublicScenariosTest'
TAGS = {'pr':['regular'], 'long':['long-scenario'], 'all':['regular','long-scenario'],
        'heavy-bench':['heavy-bench'], 'gl-visual':['gl-visual']}
sys.path.insert(0,str(ROOT/'SimulationTest/tools'))
import workflow as wf
from host_memory_limits import allocate_module_test_forks, cpu_cap_context, resolve_test_intensity
from ledger_checks import inventory, require, reconcile, partition, coverage, identity

def load(path):
    return json.loads(path.read_text(encoding='utf8'))

def save(path,data):
    with path.open('x',encoding='utf8') as stream:
        json.dump(data,stream,ensure_ascii=False,indent=1,sort_keys=True)
        stream.write('\n')

def suite(name):
    require(re.fullmatch('[a-z0-9][a-z0-9-]*',name), 'invalid suite')
    value = load(PUBLIC/'suites'/(name+'.json'))
    require(value['schemaVersion']==1 and value['inputScope']=='public','public selection requires a public suite')
    expected = ('inputs/three-format-tanks/ini' if name == FORMATS else
                'inputs/content-movement-knowledge/P001-移动沙盒输入')
    if name != 'tooling' or 'fixture' in value:
        require(value.get('fixture') == expected, f'invalid fixture for {name}')
    for module, names in value['tests'].items():
        require(module in MODULES and isinstance(names,list) and len(names)==len(set(names)),
                f'invalid test selection in {name}/{module}')
    return value

def scenarios(tier, all_formats, suites):
    result = {}
    for name in suites or [p.stem for p in sorted((PUBLIC/'suites').glob('*.json')) if load(p).get('inputScope')=='public'
                           and p.stem!='pr-first-loop']:
        for case in suite(name).get(tier,[]):
            if not all_formats and 'equivalentTo' in case:
                continue
            key = case['id']
            require(key not in result,'duplicate scenario '+key)
            result[key] = case
    return sorted(result)

def selections(args, methods):
    formats = {(m,k) for m,names in suite(FORMATS)['tests'].items() for k in names}
    wanted = {(m,c) for name in args.suite for m,classes in suite(name)['tests'].items() for c in classes}
    filters = {(m,p) for m in MODULES for p in getattr(args,m,[])}
    requested = set(filters)
    available = {(n['module'],n['owner']) for n in methods}
    require(not wanted - available, f'undiscovered suite tests {wanted - available}')
    plan=[]
    for row in methods:
        module, owner, tag = row['module'],row['owner'],row['tag']
        if tag not in TAGS[args.kind]:
            continue
        matches = {k for k in filters if k[0]==module and (
            fnmatch.fnmatchcase(owner,k[1]) or fnmatch.fnmatchcase(owner.split('.')[-1],k[1]))}
        requested -= matches
        special = owner == SCENARIOS
        if args.suite or filters:
            if not matches and (module,owner) not in wanted and not (args.suite and special):
                continue
        if special:
            ids = scenarios('long' if tag=='long-scenario' else 'short', args.all_formats, args.suite)
            if not ids:
                continue
            require(row['mode']=='template', 'scenario test must be a factory')
            row=dict(row,scenario=True,cases=ids)
        if row['mode']=='template':
            require(row['cases'], 'declare stable case IDs via @ValueSource(strings=...) or @CaseIds on '+row['method'])
        fixture = FORMATS if (module,owner) in formats else BASE
        environment = 'android-jvm' if module=='android' else ('desktop' if tag=='gl-visual' else 'jvm')
        plan.append(dict(row,fixture=fixture,environment=environment))
    require(not requested, f'no tests match {requested} in {args.kind}')
    require(plan,'empty selection')
    return sorted(plan,key=identity)

def input_digest():
    digest = hashlib.sha256()
    folder = PUBLIC/'inputs'
    for name in sorted(f.relative_to(folder).as_posix() for f in folder.rglob('*') if f.is_file()):
        digest.update(name.encode()+b'\0'+hashlib.sha256((folder/name).read_bytes()).digest())
    return digest.hexdigest()

def fixture_metadata(folder, members=None):
    """Use directory entries so a local hit never opens every input on Windows."""
    rows = []
    def walk(directory, prefix):
        with os.scandir(directory) as entries:
            for entry in entries:
                path = prefix + entry.name
                info = entry.stat(follow_symlinks=False)
                require(not entry.is_symlink() and not (getattr(info, 'st_file_attributes', 0) & 0x400),
                        'redirected fixture ' + path)
                if entry.is_dir(follow_symlinks=False):
                    walk(entry.path, path + '/')
                else:
                    require(entry.is_file(follow_symlinks=False), 'not a file ' + path)
                    require('\n' not in path and '\r' not in path, 'invalid input name')
                    if members is not None:
                        members.append(path)
                    rows.append(f'{path}\0{info.st_size}\0{info.st_mtime_ns}\n')
    require(folder.resolve(strict=True) == folder.absolute(), 'redirected fixture root')
    walk(folder, '')
    return hashlib.sha256(''.join(sorted(rows)).encode()).hexdigest()


def quick_digest(cache):
    folder = PUBLIC/'inputs'
    stamp = fixture_metadata(folder)
    if cache.exists():
        parts = cache.read_bytes().splitlines()
        if len(parts) == 3 and parts[0] == stamp.encode() and re.fullmatch(b'[0-9a-f]{64}', parts[1]):
            if hashlib.sha256(parts[0]+parts[1]).hexdigest().encode() == parts[2]:
                return parts[1].decode(), stamp
    digest = input_digest()
    require(stamp == fixture_metadata(folder), 'fixture changed while hashing')
    checksum = hashlib.sha256((stamp+digest).encode()).hexdigest()
    temporary = cache.with_suffix('.tmp')
    temporary.write_text(f'{stamp}\n{digest}\n{checksum}\n', encoding='ascii')
    temporary.replace(cache)
    return digest, stamp


def schedule(plan, total, mechanisms, weights):
    """Keep scene factories separate from ordinary mechanism tests in parallel CI."""
    if mechanisms is None:
        return partition(plan, total, weights)
    require(0 < mechanisms < total, 'invalid mechanism shard count')
    batches, loads = partition([n for n in plan if not n.get('scenario')], mechanisms, weights)
    cases, costs = partition([n for n in plan if n.get('scenario')], total-mechanisms, weights)
    return batches+cases, loads+costs


def task_cost(nodes, weights, forks):
    """Only different classes can run in separate forks of the same Test task."""
    classes = defaultdict(int)
    for node in nodes:
        owner = node['owner']
        prefix = node['module']+'/'+owner+'/'
        if node.get('scenario'):
            classes[owner] += sum(weights.get(prefix+case, 100) for case in node['cases'])
        else:
            classes[owner] = weights.get(prefix, 100)
    lanes = [0]*forks
    for cost in sorted(classes.values(), reverse=True):
        lanes[lanes.index(min(lanes))] += cost
    return max(lanes)


def execution_budget(args, tasks, execution=True):
    profile = args.profile
    resident = min(profile['maxResidentJvms'],profile['hardMaxResidentJvms'])
    worker_limit = profile['maxTestWorkers' if execution else 'maxBuildWorkers']
    static = getattr(args,'schedule_mode','unified') == 'static'
    workers = min(args.gradle_workers or (4 if static else worker_limit), worker_limit, resident)
    concurrency = min(workers, profile['maxConcurrentTestTasks'] or workers)
    if not execution:
        return workers, concurrency, {}
    modules = sorted({task.split(':')[1] for task in tasks})
    cap = min(args.test_forks or (2 if static else profile['maxTestForks']), profile['maxTestForks'], workers)
    forks = allocate_module_test_forks(modules, cap, max_resident_jvms=resident, max_concurrent_tasks=concurrency)
    if static and 'scenario-test' in forks:
        forks['scenario-test'] = 1
    if 'android' in forks:
        forks['android'] = 1
    return workers, concurrency, forks


def gradle_budget(args, tasks, execution):
    workers, concurrency, forks = execution_budget(args, tasks, execution)
    options = [f'--max-workers={workers}']
    if execution:
        options.append(f'-Preforge.test.maxConcurrentTasks={concurrency}')
        options.extend(f'-P{module}.test.maxParallelForks={forks[module]}'
                       for module in sorted(forks) if module not in ('pc','android'))
    return options


def local_filter(args):
    """Only local, targeted regular tests are eligible for metadata-based fixture binding."""
    return (not args.suite and not args.prepare and not args.all_formats and args.shards == 1 and
            args.shard is None and args.mechanism_shards is None and args.kind == 'pr' and
            not os.getenv('CI') and not os.getenv('GITHUB_ACTIONS') and not any(batch_identity()) and
            any(getattr(args, module) for module in MODULES))


def quick_group(args):
    """Combine discovery and execution only when the task fixture is known before compilation."""
    if not local_filter(args):
        return None
    formats = suite(FORMATS)['tests']
    groups = set()
    for module in MODULES:
        for pattern in getattr(args, module):
            def matches(owner):
                return any(fnmatch.fnmatchcase(name, pattern) for name in (owner, owner.split('.')[-1]))
            if matches(SCENARIOS) and module == 'scenario-test':
                return None
            special = any(map(matches, formats.get(module, [])))
            if special and any(ch in pattern for ch in '*?['):
                return None
            groups.add((FORMATS if special else BASE, 'android-jvm' if module == 'android' else 'jvm', 'regular'))
    return next(iter(groups)) if len(groups) == 1 else None


def test_task(module):
    return ':android:testDebugUnitTest' if module == 'android' else f':{module}:test'


def write_classes(location, nodes, module):
    names = sorted({n['owner'] for n in nodes if n['module'] == module})
    require(names, 'empty test selection for ' + module)
    (location/'classes.txt').write_text('\n'.join(names)+'\n', encoding='utf8')


def write_snapshot(run, expected, digest):
    members = []
    stamp = fixture_metadata(PUBLIC/'inputs', members)
    require(stamp == expected, 'fixture changed before execution')
    (run/'inputs.txt').write_text('\n'.join([stamp, digest, *members]), encoding='utf8')


def prepare_quick(run):
    """Called by the same Gradle build after discovery and before its Test tasks."""
    request = load(run/'request.json')
    args = argparse.Namespace(**request['options'])
    require(quick_group(args) == tuple(request['group']), 'invalid quick selection')
    write_snapshot(run, request['stamp'], request['digest'])
    group = tuple(request['group'])
    modules = [m for m in MODULES if getattr(args, m)]
    selection = build_plan(args, modules, run, Path(request['out']), request['digest'])
    require(set(map(group_key, selection['plan'])) == {group}, 'unexpected quick fixture group')
    execution = group_invocation(run.name, selection, 0, group)
    for module in modules:
        write_classes(run/module, selection['plan'], module)
    (run/'execution.txt').write_text(execution, encoding='ascii')


def test_weights():
    weights = load(CI/'durations.json')
    for module, times in load(CI/'public_mechanism_timings.json')['jvmSeconds'].items():
        for owner, seconds in times.items():
            weights[f'{module}/{owner}/'] = max(1, round(seconds * 1000))
    return weights


def build_plan(args, mods, run, out, digest):
    methods = [r for m in mods for r in inventory(m,(run/m/'plan.tsv').read_text(encoding='utf8'))]
    methods.sort(key=identity)
    save(out/'inventory.json',methods)
    plan = selections(args,methods)
    weights = test_weights()
    shards,loads = schedule(plan,args.shards,args.mechanism_shards,weights)
    selection = dict(plan=plan, shards=shards, loads=loads, digest=digest, batch=batch_identity(),
                     inventory=fingerprint(methods))
    save(out/'plan.json', selection)
    save(out/'invocation.json', dict(id=run.name))
    print(f'{len(methods)} discovered, {len(plan)} selected, loads {loads}',flush=True)
    return selection


class Batch:
    def __init__(self,args,job):
        self.args = args
        self.id = uuid.uuid4().hex
        self.job = job
        self.run = ENGINE/'build/ledger/runs'/self.id
        self.run.mkdir(parents=True)
        self.out = args.output.resolve() if args.output else self.run/'summary'
        self.out.mkdir(parents=True)
        print('Ledger',self.out,flush=True)
        self.env = dict(os.environ, REFORGE_TEST_INTENSITY=args.profile['effective'])
        temp = ENGINE/'build/host-temp'
        temp.mkdir(exist_ok=True)
        self.env.update(TEMP=str(temp),TMP=str(temp),TMPDIR=str(temp))

    def gradle(self, name, tasks, flags=(), execution=None):
        wrapper = ENGINE/('gradlew.bat' if os.name=='nt' else 'gradlew')
        argv = ([] if os.name=='nt' else ['sh']) + [wrapper,'--build-cache','-p','Engine','--console=plain',*gradle_budget(self.args, tasks, execution),
                '-Dledger.invocation='+(execution or self.id),*flags,*tasks]
        opts = os.getenv('REFORGE_TEST_JVMARGS')
        if opts:
            argv.append('-Dorg.gradle.jvmargs='+opts)
        print(name,' '.join(tasks),flush=True)
        target = self.run/name
        result = wf.execute_step(argv,ROOT,target,timeout=self.args.command_timeout,env=self.env,job_object=self.job)
        if not result['passed']:
            for stream in ('stdout','stderr'):
                print((target/(stream+'.log')).read_text(encoding='utf8',errors='replace')[-4000:])
            raise RuntimeError('Gradle failed in '+str(target))
        return (target/'stdout.log').read_text(encoding='utf8',errors='replace')

    def execute(self, index, group, nodes, digest, execution, stamp):
        fixture, environment, tag = group
        modules = sorted({row['module'] for row in nodes})
        tasks = []
        flags = ['-Dfixture.scope=PUBLIC','-Dfixture.suite='+fixture,'-Dledger.tag='+tag,
                 '-Dscenario.allFormats='+str(self.args.all_formats).lower()]
        cases = [c for n in nodes if n.get('scenario') for c in n['cases']]
        if cases:
            require(all(re.fullmatch('[a-z0-9][a-z0-9-]*',i) for i in cases),'invalid scenario case id')
            flags += ['-Dscenario.cases='+','.join(cases),'-Dscenario.measureWrites=true']
        if tag == 'gl-visual':
            flags.append('-DincludeGlVisual=true')
        if tag == 'heavy-bench':
            flags.append('-DincludeHeavyBench=true')
        folder = self.run.parent/execution
        for module in modules:
            (folder/module).mkdir(parents=True)
            write_classes(folder/module, nodes, module)
            tasks.append(test_task(module))
        if stamp:
            write_snapshot(folder, stamp, digest)
            flags.extend(['-Dfixture.metadata='+stamp, '-Dfixture.digest='+digest])
        log = self.gradle(f'group-{index}',tasks,flags,execution)
        if cases:
            require('SCENARIO_WRITES jsonlBytes=0 witnessed=true' in log, 'missing zero-write witness')
        yield from self.collect(folder, modules, fixture, nodes, digest, execution)

    def unified(self, idx, groups, selection):
        jobs = {}
        for group, nodes in sorted(groups.items()):
            fixture, environment, tag = group
            execution = group_invocation(self.id, selection, idx, group)
            for module in sorted({row['module'] for row in nodes}):
                task = test_task(module)
                if fixture == FORMATS:
                    task = f':{module}:ledgerTestFormats'
                elif tag == 'long-scenario':
                    task = f':{module}:ledgerTestLong'
                require(task not in jobs and (module!='android' or task==test_task(module)), 'conflicting task '+task)
                subset = [r for r in nodes if r['module']==module]
                folder = self.run.parent/execution/module
                folder.mkdir(parents=True)
                write_classes(folder, subset, module)
                cases = [c for n in subset if n.get('scenario') for c in n['cases']]
                require(all(re.fullmatch('[a-z0-9][a-z0-9-]*',c) for c in cases),'invalid scenario case id')
                jobs[task] = (execution, fixture, tag, ','.join(cases) or '-', subset)

        weights = test_weights()
        _, _, forks = execution_budget(self.args, jobs)
        costs = {task:task_cost(job[-1], weights, forks[task.split(':')[1]]) for task, job in jobs.items()}
        order = sorted(jobs, key=lambda task: (-costs[task],task))
        manifest = self.run/f'jobs-{idx}.tsv'
        with manifest.open('x', encoding='utf8') as stream:
            for task in order:
                stream.write('\t'.join([task,*jobs[task][:4]])+'\n')
        flags = ['-Dfixture.scope=PUBLIC', '-Dledger.jobs='+manifest.name,
                 '-Dscenario.allFormats='+str(self.args.all_formats).lower()]
        log = self.gradle(f'unified-{idx}',order,flags,self.id)
        factories = sum(job[3]!='-' for job in jobs.values())
        require(log.count('SCENARIO_WRITES jsonlBytes=0 witnessed=true')==factories, 'unexpected zero-write witness count')
        for task in order:
            execution, fixture, _, _, nodes = jobs[task]
            _, module, name = task.split(':')
            yield from self.collect(self.run.parent/execution,[module],fixture,nodes,selection['digest'],execution,name)

    def collect(self, folder, modules, fixture, nodes, digest, execution, task_name=None):
        for module in modules:
            task = task_name or test_task(module).split(':')[-1]
            receipt = (ENGINE/module/'build/reports/fixtures'/(task+'.txt')).read_text(encoding='utf8')
            require(f'scope=PUBLIC, suite={fixture},' in receipt and 'digest='+digest in receipt,'unexpected fixture '+receipt)
            files = (folder/module/'actual').glob('*.tsv')
            lines = [line for file in files for line in file.read_text(encoding='utf8').splitlines()]
            subset = [r for r in nodes if r['module']==module]
            yield from reconcile(subset,lines,execution,digest)

    def quick(self, mods, group):
        cache = ENGINE/'build/ledger/inputs.sha256'
        digest, stamp = quick_digest(cache)
        options = {m: getattr(self.args, m) for m in MODULES}
        options.update(kind='pr', suite=[], shards=1, shard=None, prepare=False,
                       mechanism_shards=None, all_formats=self.args.all_formats)
        save(self.run/'request.json', dict(options=options, out=str(self.out), group=group, digest=digest, stamp=stamp))
        flags = ['-Dfixture.scope=PUBLIC', '-Dfixture.suite='+group[0], '-Dledger.tag=regular',
                 '-Dscenario.allFormats='+str(self.args.all_formats).lower(), '-Dledger.quick='+','.join(mods),
                 '-Dfixture.metadata='+stamp, '-Dfixture.digest='+digest, '-Dledger.python='+sys.executable]
        self.gradle('quick', [test_task(m) for m in mods], flags, self.id)
        selection = load(self.out/'plan.json')
        execution = group_invocation(self.id, selection, 0, group)
        actual = list(self.collect(self.run, mods, group[0], selection['plan'], digest, execution))
        require(quick_digest(cache) == (digest, stamp), 'fixture changed during execution')
        self.record(selection, 0, actual)
        print('Verified', len(actual), 'executions, zero skipped', flush=True)

    def record(self, selection, idx, actual):
        receipt = dict(id=self.id, index=idx, actual=actual, fingerprint=fingerprint(selection))
        checked_shard(selection, receipt, self.id)
        save(self.out/f'shard-{idx}.json', receipt)
        print(f'shard {idx} verified {len(actual)}', flush=True)

    def run_tests(self):
        args = self.args
        mods = [m for m in MODULES if getattr(args,m)]
        group = quick_group(args)
        if group:
            return self.quick(mods, group)
        if not mods or args.suite:
            mods = list(MODULES)
        self.gradle('discover',[f':{m}:discoverTests' for m in mods])
        cache = ENGINE/'build/ledger/inputs.sha256'
        digest, stamp = quick_digest(cache) if local_filter(args) else (input_digest(), None)
        selection = build_plan(args, mods, self.run, self.out, digest)
        plan, shards = selection['plan'], selection['shards']
        if args.prepare:
            return
        observed = []
        for idx,rows in enumerate(shards):
            if args.shard is not None and args.shard != idx:
                continue
            groups = defaultdict(list)
            for row in rows:
                groups[group_key(row)].append(row)
            if args.schedule_mode == 'unified' and not stamp:
                actual = list(self.unified(idx, groups, selection))
            else:
                actual = []
                for n,group in enumerate(sorted(groups)):
                    invocation = group_invocation(self.id, selection, idx, group)
                    actual.extend(self.execute(f'{idx}-{n}',group,groups[group],digest,invocation,stamp))
            self.record(selection, idx, actual)
            observed.extend(actual)
        current = quick_digest(cache) if stamp else (input_digest(), None)
        require(current == (digest, stamp), 'fixture changed during execution')
        if args.shard is None:
            coverage(plan,observed)
        print('Verified',len(observed),'executions, zero skipped',flush=True)

def batch_identity():
    return [os.getenv(v,'') for v in ('GITHUB_SHA','GITHUB_RUN_ID','GITHUB_RUN_ATTEMPT','REFORGE_BATCH_ID')]

def fingerprint(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(',',':')).encode()).hexdigest()

def group_key(row):
    return (row['fixture'],row['environment'],row['tag'])

def group_invocation(run, selection, index, group):
    # Independently reconstruct the Gradle invocation from the pre-execution plan and fresh run nonce.
    return fingerprint([run, fingerprint(selection), index, group])[:32]

def checked_shard(plan, receipt, invocation):
    idx = receipt['index']
    require(receipt['fingerprint']==fingerprint(plan) and receipt['id']==invocation and
            re.fullmatch('[0-9a-f]{32}',invocation), 'stale shard')
    require(type(idx) is int and 0<=idx<len(plan['shards']), 'invalid shard')
    rows = plan['shards'][idx]
    coverage(rows,receipt['actual'])
    executions = {group:group_invocation(invocation,plan,idx,group) for group in set(map(group_key,rows))}
    expected = {identity(node):executions[group_key(node)] for node in rows}
    for row in receipt['actual']:
        require(row.get('invocation') == expected[identity(row)], 'stale execution '+row['uid'])
    return idx

def merge(folders):
    plan = load(folders[0]/'plan.json')
    require(any(batch_identity()) and plan['batch']==batch_identity(),'stale batch or missing batch identity')
    require(plan['digest']==input_digest(), 'different public fixtures')
    seen, actual, runs = set(), [], set()
    for folder in folders:
        require(load(folder/'plan.json')==plan,'different plans')
        require(fingerprint(load(folder/'inventory.json'))==plan['inventory'],'different inventories')
        invocation = load(folder/'invocation.json')['id']
        require(invocation not in runs, 'duplicate run')
        runs.add(invocation)
        paths = list(folder.glob('shard-*.json'))
        require(paths or folder==folders[0], 'missing shard receipt')
        for path in paths:
            receipt = load(path)
            idx = checked_shard(plan,receipt,invocation)
            require(idx not in seen and path.name==f'shard-{idx}.json','duplicate or invalid shard')
            seen.add(idx)
            actual.extend(receipt['actual'])
    require(len(seen)==len(plan['shards']),'missing shard')
    coverage(plan['plan'],actual)
    print('Verified',len(actual),'executions across',len(seen),'shards')

class UnconfirmedExit(RuntimeError):
    """The live process may still own both its scratch and its budget slot."""


def dispatch_python(sources, weights, workers, execute, root):
    """Preserve source indices and record every attempt, including a failed worker."""
    from concurrent.futures import ThreadPoolExecutor
    import time
    from threading import Event

    stopped = Event()
    order = list(enumerate(sources))
    if workers > 1:
        order.sort(key=lambda item: (-weights.get(item[1], 0), item[1]))

    def run(item):
        index, source = item
        trace = dict(index=index, source=source, dispatched=not stopped.is_set(), ok=False)
        if not trace['dispatched']:
            trace['error'] = 'cancelled after unconfirmed exit'
            return trace, None
        trace['start'] = time.monotonic_ns()
        receipt = None
        try:
            receipt = execute(index, source)
            trace['ok'] = True
        except Exception as error:
            if isinstance(error, UnconfirmedExit):
                stopped.set()
            trace['error'] = str(error)
        trace['end'] = time.monotonic_ns()
        return trace, receipt

    if workers == 1:
        results = list(map(run, order))
    else:
        normal, exclusive = [], []
        for item in order:
            (exclusive if Path(item[1]).name.startswith('test_workflow') else normal).append(item)
        with ThreadPoolExecutor(max_workers=workers) as pool:
            results = list(pool.map(run, normal))
        results.extend(map(run, exclusive))
    save(root/'trace.json', [row for row, _ in results])
    errors = {r['source']:r['error'] for r,_ in results if not r['ok']}
    require(not errors, f'Python worker failures: {errors}')
    return [(row['source'],receipt) for row,receipt in results]


def verify_python(sources, results, invocation):
    observed = {}
    for source, stats in results:
        require(source in sources and source not in observed, 'unexpected or duplicate Python receipt '+source)
        require(stats['invocation']==invocation and stats['status']=='passed' and stats['sourceUnchanged'] and
                stats['tests']==len(stats['cases'])==len(set(stats['cases']))>0 and
                sorted(stats['inventory'])==sorted(stats['cases']) and
                stats['skipped']==stats['errors']==stats['failures']==0, 'invalid Python receipt '+source)
        observed[source] = stats['tests']
    require(set(observed)==set(sources), f'missing Python tests {set(sources)-set(observed)}')
    return observed


def python_tests(args, job):
    names = args.suite or [path.stem for path in sorted((PUBLIC/'suites').glob('*.json'))]
    sources = sorted({s for name in names for s in suite(name).get('pythonTests',[])})
    require(sources, 'empty Python suite')
    batch = Batch(args, job)
    root = batch.out
    if any(s.startswith('Engine/research/python/') for s in sources):
        # Resolve against this exact checkout and daemon before the Python client can auto-build.
        batch.gradle('worker-classpath', [':research:writeWorkerClasspath'])
    print('Python ledger', root, flush=True)
    save(root/'plan.json',sources)
    import tempfile
    import shutil

    def execute(i, source):
        test = (ROOT/source).resolve(strict=True)
        require(test.relative_to(ROOT).as_posix()==source and test.match('test_*.py'),'invalid test source')
        receipt = root/f'{i}.json'
        cmd = [sys.executable,'-B','-X','utf8',CI/'python_check.py','--test',test,'--output',receipt,'--invocation',batch.id]
        scratch = tempfile.mkdtemp(dir=batch.env['TEMP'], prefix='py-')
        env = dict(batch.env, TEMP=scratch, TMP=scratch, TMPDIR=scratch, PYTHONUTF8='1')
        try:
            result = wf.execute_step(cmd,ROOT,root/str(i),timeout=args.command_timeout,env=env,job_object=job)
        except Exception as error:
            raise UnconfirmedExit(f'unconfirmed exit, preserved {scratch}: {error}') from error
        # The process can be live before its PID was successfully registered.
        unresolved_timeout = result.get('timedOut') and (
            result.get('observedProcessExitCode') is None or result.get('preservationErrors'))
        if unresolved_timeout or result.get('error') or result.get('exitCode') is None:
            raise UnconfirmedExit(f'unconfirmed exit, preserved {scratch}')
        require(Path(scratch).resolve(strict=True) == Path(scratch).absolute() and
                Path(scratch).parent == Path(batch.env['TEMP']), 'redirected Python scratch')
        shutil.rmtree(scratch)
        if not result['passed'] or not receipt.is_file():
            tail = (root/str(i)/'stderr.log').read_text(encoding='utf8',errors='replace')[-1600:]
            raise RuntimeError(f'failed or missing receipt for {source}: {tail}')
        stats = load(receipt)
        require(stats['source']['sha256']==hashlib.sha256(test.read_bytes()).hexdigest() and
                Path(stats['source']['path'])==test, 'unexpected Python source '+source)
        return stats

    workers = 1 if args.schedule_mode == 'static' else min(args.profile[k] for k in (
        'maxTestWorkers','maxScenarioWorkers','maxResidentJvms','hardMaxResidentJvms'))
    weights = load(CI/'public_mechanism_timings.json')['pythonSeconds']
    results = dispatch_python(sources, weights, workers, execute, root)
    observed = verify_python(sources,results,batch.id)
    save(root/'observed.json',observed)
    print('Verified',sum(observed.values()),'Python tests in',len(observed),'files, zero skipped')

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kind',choices=[*TAGS,'python'],default='pr')
    parser.add_argument('--suite',action='append',default=[])
    parser.add_argument('--output', type=Path)
    parser.add_argument('--merge',type=Path,nargs='+')
    parser.add_argument('--shards',type=int,default=1)
    parser.add_argument('--shard',type=int)
    parser.add_argument('--prepare', action='store_true', help='compile and retain the expected inventory and plan')
    parser.add_argument('--mechanism-shards',type=int,help='reserve leading shards for non-scenario mechanisms')
    parser.add_argument('--all-formats',action='store_true')
    parser.add_argument('--intensity')
    parser.add_argument('--test-forks',type=int,choices=[1,2,3,4])
    parser.add_argument('--schedule-mode',choices=['static','unified'],default='unified')
    parser.add_argument('--gradle-workers',type=int,choices=range(1,17))
    parser.add_argument('--command-timeout',type=int,default=2400)
    parser.add_argument('--lock-wait-seconds',type=int,default=1800)
    for module in MODULES:
        aliases = ['--tools'] if module=='scenario-test' else []
        parser.add_argument('--'+module,*aliases,nargs='+',dest=module,default=[])
    args = parser.parse_args()
    if args.merge:
        return merge(args.merge)
    if args.prepare:
        require(args.shard is None and args.kind in TAGS, 'preparation requires a full JUnit plan')
    if args.shard is not None:
        require(any(batch_identity()), 'set REFORGE_BATCH_ID for independent shard receipts')
    require(args.shards>0 and (args.shard is None or 0<=args.shard<args.shards),'invalid shard selection')
    domain = wf.lock_domain_identity(allow_env_override=False)['domainId']
    from contextlib import ExitStack
    with wf.resources([wf.HOST_HEAVY_LOCK],wait_seconds=args.lock_wait_seconds,expected_domain_id=domain), ExitStack() as stack:
        args.profile = resolve_test_intensity(args.intensity)
        job = stack.enter_context(cpu_cap_context(args.profile['cpuCapPercent']))
        if args.kind=='python':
            require(args.shards==1 and args.shard is None and not any(getattr(args,m) for m in MODULES),
                    'Python uses its own complete suite')
            return python_tests(args,job)
        Batch(args,job).run_tests()

if __name__ == '__main__':
    main()
