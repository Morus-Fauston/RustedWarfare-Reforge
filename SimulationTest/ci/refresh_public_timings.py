"""Rebuild LPT weights from verified public_batch summary directories."""
import argparse
import json
import hashlib
from collections import Counter, defaultdict
from math import isfinite
from pathlib import Path

from ledger_checks import coverage, identity, require
from public_batch import CI, PUBLIC, ROOT, checked_shard, fingerprint, load, suite, verify_python

TIMINGS = CI / 'public_mechanism_timings.json'


def registrations():
    classes, sources = set(), set()
    for path in (PUBLIC / 'suites').glob('*.json'):
        spec = suite(path.stem)
        classes.update((module, owner) for module, owners in spec['tests'].items() for owner in owners)
        sources.update(spec.get('pythonTests', []))
    require(classes and sources, 'empty public suite registry')
    return classes, sources


def check_timings(table):
    classes, sources = registrations()
    java = {(module, owner): seconds for module, owners in table['jvmSeconds'].items()
            for owner, seconds in owners.items()}
    python = table['pythonSeconds']
    missing = classes - java.keys()
    require(not missing, f'missing {len(missing)} JVM timings: {sorted(missing)}')
    require(sources == python.keys(), f'missing Python: {sources - python.keys()}, extra: {python.keys() - sources}')
    for source in sources:
        path = (ROOT / source).resolve()
        require(path.is_file() and path.is_relative_to(ROOT) and path.relative_to(ROOT).as_posix() == source
                and path.match('test_*.py'), f'invalid Python test: {source}')
    for times in (java, python):
        for name, seconds in times.items():
            require(type(seconds) in (int, float) and isfinite(seconds) and seconds > 0,
                    f'invalid duration: {name} = {seconds}')


def junit_seconds(folder, *, full=False):
    plan = load(folder / 'plan.json')
    inventory = load(folder / 'inventory.json')
    require(fingerprint(inventory) == plan['inventory'], 'wrong inventory')
    if full:
        registered, _ = registrations()
        discovered = {(row['module'], row['owner']) for row in inventory}
        require(registered <= discovered, f'undiscovered classes: {registered - discovered}')
        regular = {identity(row) for row in inventory if row['tag'] == 'regular'}
        require(regular and regular <= {identity(row) for row in plan['plan']}, 'incomplete regular run')
    invocation = load(folder / 'invocation.json')['id']
    nodes = {identity(row): row for row in plan['plan']}
    totals = Counter()
    results = []
    for index in range(len(plan['shards'])):
        receipt = load(folder / f'shard-{index}.json')
        require(checked_shard(plan, receipt, invocation) == index, 'wrong shard number')
        results.extend(receipt['actual'])
    coverage(plan['plan'], results)
    for result in results:
        row = nodes[identity(result)]
        if row.get('scenario'):
            continue  # Case keys are scheduled separately using durations.json.
        ms = result['ms']
        require(type(ms) is int and ms >= 0, 'invalid elapsed milliseconds')
        totals[row['module'], row['owner']] += ms
    # JUnit durations have millisecond resolution, including sub-millisecond classes.
    return {key: max(1, ms) / 1000 for key, ms in totals.items()}


def python_seconds(folder):
    sources = load(folder / 'plan.json')
    trace = load(folder / 'trace.json')
    require(sources and len(sources) == len(set(sources)) == len(trace), 'incomplete Python plan')
    _, registered = registrations()
    require(set(sources) == registered, 'expected a complete Python run')
    receipts = []
    times = {}
    for row in trace:
        index = row['index']
        source = row['source']
        require(type(index) is int and 0 <= index < len(sources) and sources[index] == source
                and row['dispatched'] and row['ok'] and row['end'] > row['start'], 'invalid Python trace')
        receipt = load(folder / f'{index}.json')
        path = receipt['source']['path'].replace('\\', '/')
        require(path.endswith('/' + source), f'wrong Python receipt: {source}')
        digest = hashlib.sha256((ROOT / source).read_bytes()).hexdigest()
        require(receipt['source']['sha256'] == digest, f'stale Python source: {source}')
        receipts.append((source, receipt))
        times[source] = (row['end'] - row['start']) / 1e9
    observed = verify_python(sources, receipts, receipts[0][1]['invocation'])
    require(observed == load(folder / 'observed.json'), 'Python observation mismatch')
    return times


def refresh(junit, python, source):
    classes, _ = registrations()
    previous = load(TIMINGS)
    java = defaultdict(dict)
    # Preserve registered non-default groups (e.g. visual tests) unless explicitly measured.
    for module, owner in sorted(classes):
        prior = previous['jvmSeconds'].get(module, {}).get(owner)
        if prior is not None:
            java[module][owner] = prior
    for index, folder in enumerate(junit):
        for (module, owner), seconds in junit_seconds(folder, full=index == 0).items():
            java[module][owner] = seconds
    times = python_seconds(python)
    result = dict(schemaVersion=1, source=source,
                  jvmSeconds={m: dict(sorted(d.items())) for m, d in sorted(java.items())},
                  pythonSeconds=dict(sorted(times.items())))
    check_timings(result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--junit', type=Path, nargs='+', required=True,
                        help='full unified summary followed by optional additional groups (last class sample wins)')
    parser.add_argument('--python', type=Path, required=True, help='complete --kind python summary')
    parser.add_argument('--source', required=True, help='public measurement label including retained samples')
    args = parser.parse_args()
    table = refresh(args.junit, args.python, args.source)
    TIMINGS.write_text(json.dumps(table, indent=2, allow_nan=False) + '\n', encoding='utf8', newline='\n')


if __name__ == '__main__':
    main()
