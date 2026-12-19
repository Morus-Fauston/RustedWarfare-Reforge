"""Pure plan and receipt checks. Display names are intentionally absent."""
from collections import Counter, defaultdict
import re

TAGS = {'regular', 'long-scenario', 'gl-visual', 'heavy-bench'}
CASE = re.compile(r'[a-zA-Z0-9._-]+')

def require(condition, message):
    if not condition:
        raise ValueError(message)

def inventory(module, text):
    compiled, discovered = Counter(), Counter()
    methods = {}
    for line in text.splitlines():
        kind, key, *fields = line.split('\t')
        if kind == 'compiled':
            compiled[key] += 1
            continue
        require(kind == 'discovered', 'unknown inventory record')
        owner, uid, mode, tags, ids = fields
        require(tags in TAGS - {'regular'} or not tags, f'unknown tags {tags} on {key}')
        require(uid.startswith('[engine:junit-jupiter]/') and uid not in methods, f'duplicate or unexpected engine {uid}')
        require(mode in ('test','template'), 'unknown descriptor type')
        cases = ids.split(',') if ids else []
        require(len(cases) == len(set(cases)) and all(CASE.fullmatch(c) for c in cases), f'invalid caseId on {key}')
        discovered[key] += 1
        methods[uid] = dict(module=module, owner=owner, method=key, uid=uid, mode=mode, tag=tags or 'regular', cases=cases)
    require(compiled and compiled == discovered and all(n == 1 for n in compiled.values()),
            f'{module} compiled only {compiled-discovered}, discovery only {discovered-compiled}')
    return list(methods.values())

def identity(row):
    return (row['module'], row['uid'])

def expanded(items):
    return Counter((identity(r), case) for r in items for case in r['cases'] or [''])

def reconcile(plan, lines, invocation, digest):
    by_id = {r['uid']:r for r in plan}
    require(plan and len(by_id) == len(plan), 'empty or duplicate plan')
    require(re.fullmatch('[a-f0-9]{64}', digest), 'missing fixture identity')
    observed, seen = [], set()
    for line in lines:
        actual, fixture, uid, parent, case, status, elapsed = line.split('\t')
        require(invocation == actual and fixture == digest, f'stale invocation or fixture for {uid}')
        require(status == 'SUCCESSFUL', f'{status} {uid}')
        require(uid not in seen, f'duplicate execution {uid}')
        seen.add(uid)
        node = by_id.get(uid) or by_id.get(parent)
        require(node is not None, f'extra test {uid}')
        if node['mode'] == 'template':
            require(parent == node['uid'] and CASE.fullmatch(case), f'no stable caseId {uid}')
        else:
            require(uid == node['uid'] and not case, f'unexpected invocation {uid}')
        observed.append(dict(module=node['module'], uid=node['uid'], case=case, ms=int(elapsed), status=status, invocation=actual))
    coverage(plan, observed)
    return observed

def coverage(plan, observed):
    require(plan, 'empty plan')
    for result in observed:
        require(result.get('status') == 'SUCCESSFUL', f"unexpected status {result.get('status')}")
    actual = Counter((identity(r), r['case']) for r in observed)
    require(all(v == 1 for v in actual.values()), 'duplicate case across shards')
    expected = expanded(plan)
    require(all(v == 1 for v in expected.values()), 'duplicate plan')
    for node in plan:
        if node['mode'] == 'template' and not node['cases']:
            target = identity(node)
            require(any(k[0] == target for k in actual), 'zero expansion '+node['method'])
            raise ValueError('undeclared case IDs for '+node['method'])
    require(actual == expected, f'missing {expected-actual}, extra {actual-expected}')

def partition(plan, count, weights):
    """LPT by class within compatible groups. Scenario factories can split at stable case IDs."""
    require(count > 0 and plan, 'empty partition')
    groups = defaultdict(lambda: defaultdict(list))
    for node in plan:
        group = (node['fixture'], node['environment'], node['tag'])
        for case in node['cases'] if node.get('scenario') else ['']:
            item = dict(node, cases=[case]) if case else node
            groups[group][node['module'],node['owner'],case].append(item)
    loads = [0]*count
    shards = [[] for _ in range(count)]
    for group in sorted(groups):
        jobs = groups[group]
        def cost(key):
            module, name, case = key
            return max(1, weights.get(module+'/'+name+'/'+case, 100))
        for job in sorted(jobs, key=lambda k: (-cost(k), k)):
            index = min(range(count), key=lambda i: (loads[i], i))
            shards[index].extend(jobs[job])
            loads[index] += cost(job)
    def coalesce(rows):
        merged = {}
        for node in rows:
            key = identity(node)
            if key in merged:
                require(node.get('scenario'), 'duplicate shard class')
                merged[key]['cases'].extend(node['cases'])
            else:
                merged[key] = dict(node, cases=list(node['cases']))
        return list(merged.values())
    shards = [coalesce(rows) for rows in shards]
    actual = sum((expanded(rows) for rows in shards), Counter())
    require(actual == expanded(plan) and max(actual.values()) == 1 and all(shards), 'missing, overlapping or empty shard')
    return shards, loads
