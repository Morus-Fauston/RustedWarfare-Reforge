"""JSONL archive reader, digest verification, and locked archive comparison for platform_scenario."""
from array import array as _uint_array
from collections import OrderedDict
import hashlib
import json
import math
from contextlib import ExitStack
from fnmatch import fnmatch
from pathlib import Path
import xml.etree.ElementTree as ET
from platform_scenario_contracts import *
from platform_scenario_history_compare import compare_run

def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def save(path, document):
    with Path(path).open('x', encoding='utf8') as stream:
        json.dump(document, stream, indent=2, ensure_ascii=False, allow_nan=False)
        stream.write('\n')


def read(path):
    return read_document(Path(path).read_text(encoding='utf8'))


def read_document(data):
    document = json.loads(data)
    if isinstance(document, dict) and document.get('kind') == 'behavior-contract' and 'platform' in document:
        return document['platform']
    return document


def tree_paths(root):
    root = Path(root)
    paths = sorted(root.rglob('*'), key=lambda path: path.relative_to(root).as_posix())
    if any(path.is_symlink() for path in paths) or root.is_symlink():
        raise PlatformError('input-identity', 'Symbolic links are not fixed input files', 1)
    return {path.relative_to(root).as_posix(): path for path in paths if path.is_file()}


def tree(root):
    return [dict(path=name, sha256=sha(path)) for name, path in tree_paths(root).items()]


def _check_diagnostic_newline(path):
    path = Path(path)
    size = path.stat().st_size
    if size == 0:
        return False
    with path.open('rb') as stream:
        stream.seek(size - 1)
        if stream.read(1) != b'\n':
            raise PlatformError('incomplete-run', 'Diagnostic final line is truncated')
    return True


def iter_jsonl_records(path):
    path = Path(path)
    if not _check_diagnostic_newline(path):
        return
    with path.open('rb') as stream:
        for line in stream:
            yield json.loads(line)


class JsonlRecordSequence:
    """Replayable file-backed JSONL sequence with O(1) row memory and compact offset index."""

    def __init__(self, path=None, cache_size=16, *, stream=None, offsets=None):
        self.path = Path(path) if path is not None else None
        self._stream = stream
        self._cache_size = cache_size
        self._cache = OrderedDict()
        if offsets is not None:
            self._offsets = offsets
            return
        self._offsets = _uint_array('Q')
        if not _check_diagnostic_newline(self.path):
            return
        with self.path.open('rb') as handle:
            offset = 0
            for line in handle:
                self._offsets.append(offset)
                offset += len(line)

    @classmethod
    def from_open_stream_with_sha256(cls, stream, cache_size=16):
        hasher = hashlib.sha256()
        offsets = _uint_array('Q')
        offset = 0
        last_byte = None
        while True:
            line = stream.readline()
            if not line:
                break
            hasher.update(line)
            offsets.append(offset)
            offset += len(line)
            last_byte = line[-1:]
        return cls(stream=stream, offsets=offsets, cache_size=cache_size), hasher.hexdigest(), last_byte == b'\n'

    def __len__(self):
        return len(self._offsets)

    def __bool__(self):
        return bool(self._offsets)

    def __iter__(self):
        if not self._offsets:
            return
        if self._stream is not None:
            for idx in range(len(self._offsets)):
                self._stream.seek(self._offsets[idx])
                yield json.loads(self._stream.readline())
            return
        with self.path.open('rb') as handle:
            for line in handle:
                yield json.loads(line)

    def __reversed__(self):
        if not self._offsets:
            return
        if self._stream is not None:
            for idx in range(len(self._offsets) - 1, -1, -1):
                self._stream.seek(self._offsets[idx])
                yield json.loads(self._stream.readline())
            return
        with self.path.open('rb') as handle:
            for idx in range(len(self._offsets) - 1, -1, -1):
                handle.seek(self._offsets[idx])
                yield json.loads(handle.readline())

    def _read_at(self, idx):
        cached = self._cache.get(idx)
        if cached is not None:
            self._cache.move_to_end(idx)
            return cached
        if self._stream is not None:
            self._stream.seek(self._offsets[idx])
            row = json.loads(self._stream.readline())
        else:
            with self.path.open('rb') as handle:
                handle.seek(self._offsets[idx])
                row = json.loads(handle.readline())
        self._cache[idx] = row
        if len(self._cache) > self._cache_size:
            self._cache.popitem(last=False)
        return row

    def __getitem__(self, item):
        n = len(self._offsets)
        if isinstance(item, slice):
            indices = range(*item.indices(n))
            if not indices:
                return []
            if self._stream is not None:
                rows = []
                for idx in indices:
                    self._stream.seek(self._offsets[idx])
                    rows.append(json.loads(self._stream.readline()))
                return rows
            with self.path.open('rb') as handle:
                rows = []
                for idx in indices:
                    handle.seek(self._offsets[idx])
                    rows.append(json.loads(handle.readline()))
                return rows
        idx = item + n if item < 0 else item
        if not 0 <= idx < n:
            raise IndexError('Diagnostic record index out of range')
        return self._read_at(idx)


def _streams_equal(left_stream, right_stream):
    left_stream.seek(0)
    right_stream.seek(0)
    while True:
        ca, cb = left_stream.read(65536), right_stream.read(65536)
        if ca != cb:
            return False
        if not ca:
            return True


def session_anchors(records):
    markers = [r for r in records if r.get('kind') in ('intent-start', 'intent-end')]
    if len(markers) % 2:
        raise PlatformError('incomplete-run', 'Interrupted client intention')
    anchors = []
    for start, end in zip(markers[::2], markers[1::2]):
        if (start['kind'] != 'intent-start' or end['kind'] != 'intent-end' or
                start.get('intentId') != end.get('intentId')):
            raise PlatformError('intent-boundary', 'Invalid start/end pairing')
        anchors.append(dict(intentId=start['intentId'], afterSequence=start['sequence'], endSequence=end['sequence']-1))
    return anchors


def windows_geometry(output, records, maps=None):
    graphics=[r for r in records if r.get('kind')=='load-graphics-ready']
    ready=[r for r in records if r.get('kind')=='load-ready']
    if not graphics:
        # Preserve pre-instrumentation short archives without inventing a new map choice.
        maps = maps if maps is not None else {
            path.name: path.read_bytes() for path in (Path(output)/'inputSnapshot/maps').glob('*.tmx')
        }
        legacy = next((data for name, data in maps.items() if Path(name) == Path('p001-controlled.tmx')), None)
        if legacy is None:
            raise PlatformError('input-geometry','Legacy archive has no fixed controlled map')
        root = ET.fromstring(legacy)
        return dict(worldWidth=int(root.get('width'))*int(root.get('tilewidth')),
                    worldHeight=int(root.get('height'))*int(root.get('tileheight')))
    if len(graphics)!=1 or len(ready)!=1 or graphics[0].get('generation')!=ready[0].get('generation'):
        raise PlatformError('input-geometry','One successful graphics/map generation required')
    g,r=graphics[0],ready[0]
    width,height=g.get('worldWidth'),g.get('worldHeight')
    if any(type(v) not in (int,float) or not math.isfinite(v) or v<=0 for v in (width,height)):
        raise PlatformError('input-geometry','Finite positive loaded map dimensions required')
    maps = maps if maps is not None else {
        path.name: path.read_bytes() for path in (Path(output)/'inputSnapshot/maps').glob('*.tmx')
    }
    for name in sorted(maps):
        root = ET.fromstring(maps[name])
        if (int(root.get('width'))==r.get('mapWidth') and int(root.get('height'))==r.get('mapHeight') and
                int(root.get('width'))*int(root.get('tilewidth'))==width and
                int(root.get('height'))*int(root.get('tileheight'))==height):
            fill=g.get('battlefieldFill',False)
            if type(fill) is not bool:
                raise PlatformError('input-geometry','Invalid battlefield projection mode')
            return dict(worldWidth=width,worldHeight=height,**({'battlefieldFill': True} if fill else {}))
    raise PlatformError('input-geometry','Loaded graphics geometry has no matching frozen input map')


def compare_archive(output, expected_scenario=None, expected_contract=None, started_after=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        return compare_archive_locked(output, expected_scenario, expected_contract, started_after)


def verify_frozen_transport(plan, contract, files, digests, *, read_only_root=None, input_digests=None):
    settings=plan.get('transportTypes',{})
    if not settings:
        return
    prefix=plan['inputs'].rstrip('/')+'/'
    variants={ref['id']:ref for ref in plan['content']['unitVariants']}
    owners={unit['unitId']:unit['type'] for unit in plan['units']}
    loaded_defs={}

    def definition(identity):
        if identity in loaded_defs:
            return loaded_defs[identity]
        ref=variants[identity]
        if not ref['path'].startswith(prefix):
            raise PlatformError('input-contract','Transport definition is outside the fixed input root',1)
        rel=ref['path'].removeprefix(prefix)
        if read_only_root is not None:
            if (input_digests or {}).get(rel)!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            target=(read_only_root/rel).resolve()
            if not target.is_relative_to(read_only_root) or not target.is_file():
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            raw=target.read_bytes()
            if hashlib.sha256(raw).hexdigest()!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition changed during comparison')
        else:
            name='inputSnapshot/'+rel
            if name not in files or digests[name]!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            raw=files[name].read_bytes()
            if hashlib.sha256(raw).hexdigest()!=digests[name]:
                raise PlatformError('archive-identity','Frozen transport definition changed during comparison')
        document=read_document(raw)
        if document.get('copyFrom') or document.get('core',{}).get('name')!=identity:
            raise PlatformError('input-contract','Authored transport archive requires a direct, fixed unit definition',1)
        loaded_defs[identity]=document
        return document

    for identity, expected in settings.items():
        document=definition(identity)
        abilities=[item for item in document.get('abilities',[]) if item.get('type')=='transport']
        if len(abilities)!=1 or {key:abilities[0].get(key) for key in ('capacity','unloadTicks')}!=expected:
            raise PlatformError('input-contract','Archived transport capacity or timing differs from the frozen definition',1)
    passengers=contract.get('history',{}).get('transportPassengerSlots',{})
    for identity, expected in passengers.items():
        if identity not in owners or definition(owners[identity]).get('core',{}).get('transportSlotsNeeded',1)!=expected:
            raise PlatformError('input-contract','Archived passenger slot cost differs from the frozen definition',1)


def compare_archive_locked(output, expected_scenario=None, expected_contract=None, started_after=None, *, verified_input_files=None):
    output = Path(output)
    if (expected_scenario is None) != (expected_contract is None):
        raise PlatformError('input-contract', 'Expected scenario and contract must be supplied together', 1)
    archive = read(output / 'archive.json')
    if archive.get('complete') is not True:
        raise PlatformError('incomplete-run', 'Adapter did not finish normally')
    backend = archive.get('backend')
    files = archive.get('files')
    if (backend not in ('session', 'windows-input') or not isinstance(files, list) or not files or
            any(not isinstance(item, dict) or not isinstance(item.get('path'), str) or
                not isinstance(item.get('sha256'), str) for item in files)):
        raise PlatformError('archive-identity', 'A registered backend and nonempty file identities are required')
    names = [item['path'] for item in files]
    required = {'manifest.json', 'scenario.json', 'contract.json', 'intents.json',
                'session/client-diagnostic.jsonl', 'stdout.log', 'stderr.log'}
    actual = tree_paths(output)
    actual.pop('archive.json', None)
    actual.pop('result.json', None)
    if len(names) != len(set(names)) or set(names) != actual.keys() or not required <= actual.keys():
        raise PlatformError('archive-identity', 'Archive file closure is incomplete or duplicated')
    consume = {'manifest.json', 'scenario.json', 'contract.json', 'intents.json'}
    if started_after is not None:
        if not math.isfinite(started_after):
            raise PlatformError('input-contract', 'Expected finite current scenario start time', 1)
        consume.add('execution.json')
    maps = {}
    if backend == 'windows-input':
        consume.add('input.jsonl')
        maps = {name: Path(name).name for name in actual
                if Path(name).parent == Path('inputSnapshot/maps') and fnmatch(Path(name).name, '*.tmx')}
        consume.update(maps)
    with ExitStack() as stack:
        captured, digests = {}, {}
        diag_records, diag_newline_ok = None, False
        diag_stream, runtime_stream = None, None
        resolved_output = output.resolve()
        for item in files:
            name = item['path']
            path = actual[name].resolve()
            if not path.is_relative_to(resolved_output) or path.relative_to(resolved_output).as_posix() != name:
                raise PlatformError('archive-identity', 'Archived evidence differs: '+name)
            if name == 'session/client-diagnostic.jsonl':
                diag_stream = stack.enter_context(path.open('rb'))
                diag_records, digest, diag_newline_ok = JsonlRecordSequence.from_open_stream_with_sha256(diag_stream)
            elif backend == 'windows-input' and name == 'runtime/reforge/client-diagnostic.jsonl':
                runtime_stream = stack.enter_context(path.open('rb'))
                digest = hashlib.file_digest(runtime_stream, 'sha256').hexdigest()
            elif name in consume:
                captured[name] = path.read_bytes()
                digest = hashlib.sha256(captured[name]).hexdigest()
            else:
                with path.open('rb') as stream:
                    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
            if digest != item['sha256']:
                raise PlatformError('archive-identity', 'Archived evidence differs: '+name)
            digests[name] = digest
        has_snapshot = any(name.startswith('inputSnapshot/') for name in digests)
        manifest = read_document(captured['manifest.json'])
        ro_root_str = manifest.get('readOnlyInputRoot')
        if ro_root_str is not None:
            if backend != 'session' or not isinstance(ro_root_str, str) or not ro_root_str or has_snapshot:
                raise PlatformError('archive-identity', 'Invalid read-only input archive manifest')
            ro_root = Path(ro_root_str).resolve()
            if ro_root.is_symlink() or not ro_root.is_dir():
                raise PlatformError('archive-identity', 'Read-only input root is missing or invalid')
            inputs = verified_input_files if verified_input_files is not None else tree(ro_root)
            ro_digests = {item['path']: item['sha256'] for item in inputs}
        else:
            ro_root, ro_digests = None, None
            inputs = [dict(path=name.removeprefix('inputSnapshot/'), sha256=digests[name])
                      for name in sorted(digests) if name.startswith('inputSnapshot/')]
        if (manifest.get('backend') != backend or not manifest.get('packageFiles') or
                manifest.get('scenarioSha256') != digests['scenario.json'] or
                manifest.get('contractSha256') != digests['contract.json'] or
                not manifest.get('inputFiles') or
                sorted(manifest['inputFiles'], key=lambda item: item['path']) != inputs):
            raise PlatformError('archive-identity', 'Manifest, fixed inputs, scenario or contract identity differs')
        if expected_scenario is not None and (sha(expected_scenario) != digests['scenario.json']
                or sha(expected_contract) != digests['contract.json']):
            raise PlatformError('archive-identity', 'Archive differs from the current scenario or contract')
        if started_after is not None:
            execution = read_document(captured.get('execution.json', b'{}'))
            start = execution.get('startedUnix')
            if (backend != 'session' or execution.get('status') != 'passed' or execution.get('exitCode') != 0 or
                    type(start) not in (int, float) or not math.isfinite(start) or start < started_after):
                raise PlatformError('archive-identity', 'Archive execution predates the current scenario command')
        plan = read_document(captured['scenario.json'])
        if backend == 'windows-input':
            pictures = {intent['intentId']+'.png' for intent in plan['intents']}
            pictures |= {intent['intentId']+'-preview.png' for intent in plan['intents'] if intent['kind'] == 'build'}
            if not {'input.jsonl', 'runtime/reforge/client-diagnostic.jsonl', *pictures} <= set(names):
                raise PlatformError('archive-identity', 'Windows input, screenshots or runtime diagnostic is missing')
            if (digests['runtime/reforge/client-diagnostic.jsonl'] != digests['session/client-diagnostic.jsonl'] or
                    not _streams_equal(runtime_stream, diag_stream)):
                raise PlatformError('archive-identity', 'Runtime and compared diagnostic differ')
            input_rows = [json.loads(line) for line in captured['input.jsonl'].decode('utf8').splitlines()]
            if [r.get('intentId') for r in input_rows if r.get('kind') == 'intent-dispatch'] != [i['intentId'] for i in plan['intents']]:
                raise PlatformError('archive-identity', 'Actual input delivery records differ from the fixed intents')
            captures = {Path(r['path']).name for r in input_rows if r.get('kind') == 'captured-owned-no-activation'}
            if not pictures <= captures or not any(r.get('kind') == 'owned-input-down' for r in input_rows):
                raise PlatformError('archive-identity', 'Actual input or capture receipts are missing')
            restored = [r for r in input_rows if r.get('kind') == 'foreground-restoration']
            if len(restored) != 1 or restored[0].get('restored') is False:
                raise PlatformError('closing-tail', 'Missing or failed foreground restoration')
        if not diag_newline_ok:
            raise PlatformError('incomplete-run', 'Diagnostic final line is truncated')
        records = diag_records
        geometry = None
        if backend == 'windows-input':
            geometry = windows_geometry(output, records, {name: captured[path] for path, name in maps.items()})
        contract = read_document(captured['contract.json'])
        verify_frozen_transport(plan, contract, actual, digests, read_only_root=ro_root, input_digests=ro_digests)
        anchors = read_document(captured['intents.json'])
        return compare_run(records, plan, contract, anchors, geometry)


