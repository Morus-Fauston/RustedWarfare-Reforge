"""Build, test and smoke-check current source; see workflow.md."""
import json
import os
from pathlib import Path
import signal
import subprocess
import time
import hashlib
import tempfile
import argparse
import sys
import shutil
import uuid
import xml.etree.ElementTree as ET
from contextlib import contextmanager, ExitStack
from concurrent.futures import ThreadPoolExecutor
import threading

from workflow_inputs import sha, verify, prepare, freeze
from host_memory_limits import (
    apply_child_process_controls,
    default_below_normal_priority,
    subprocess_priority_options,
)


def save_json(path, value):
    with Path(path).open('x', encoding='utf-8') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)


def preserve_result(path, result):
    """Never replace a process/behavior first error with a receipt failure."""
    try:
        save_json(path,result)
    except OSError as error:
        result.setdefault('preservationErrors',[]).append(str(error))
        result['firstError']=result.get('firstError') or dict(kind='receipt-write',message=str(error))
        result['passed']=False
        try:save_json(Path(path).with_name('receipt-fallback.json'),result)
        except OSError as secondary:
            result['preservationErrors'].append(str(secondary))
            print(json.dumps(result,ensure_ascii=True),file=sys.stderr)
    return result


def canonical(path):
    value = Path(path)
    if not value.is_absolute() or '..' in value.parts or value.resolve() != value or any(part.rstrip(' .')!=part for part in value.parts):
        raise ValueError(f'Non-canonical absolute path: {path}')
    return value.resolve()


def execute_step(argv, cwd, output, timeout=600, expected=0, env=None, cwd_is_output=False,
                 *, below_normal=None, job_object=None):
    """Run one process and return its preserved receipt."""
    output = canonical(output)
    if timeout <= 0:
        raise ValueError('Timeout must be positive')
    output.mkdir()  # A previous attempt is never overwritten.
    argv = [str(a) for a in argv]
    use_below_normal = default_below_normal_priority() if below_normal is None else bool(below_normal)
    result = dict(argv=argv, cwd=str(Path(cwd).resolve()), expectedExitCode=expected,
                  timeoutSeconds=timeout, startedUnix=time.time(), exitCode=None,
                  firstError=None, preservationErrors=[],
                  belowNormalPriority=use_below_normal, cpuCapApplied=False, cpuCapReason='not-started')
    proc = None
    try:
        with ExitStack() as stack:
            out = stack.enter_context((output/'stdout.log').open('xb'))
            err = stack.enter_context((output/'stderr.log').open('xb'))
            save_json(output/'start.json',result)
            options = subprocess_priority_options(below_normal=use_below_normal)
            begin_active_child_spawn()
            registered_pid = None
            try:
                proc = subprocess.Popen(argv, cwd=cwd, env=env, stdout=out, stderr=err,
                                        shell=False, **options)
            except OSError:
                end_active_child_spawn()
                raise
            registered_pid = proc.pid
            register_active_child(registered_pid)
            end_active_child_spawn()
            result['pid'] = proc.pid
            controls = apply_child_process_controls(proc.pid, job_object=job_object, below_normal=use_below_normal)
            result['cpuCapApplied'] = controls['cpuCapApplied']
            result['cpuCapReason'] = controls['cpuCapReason']
            try:
                try:
                    result['exitCode'] = proc.wait(timeout=timeout)
                except subprocess.TimeoutExpired:
                    result.update(exitCode=124, timedOut=True, firstError={'kind':'timeout','exitCode':124})
                    if proc.poll() is None:
                        try:
                            if os.name == 'nt':
                                killed = subprocess.run(
                                    [str(Path(os.environ['SystemRoot'])/'System32/taskkill.exe'),
                                     '/PID', str(proc.pid), '/T', '/F'], capture_output=True, timeout=30)
                                result['terminationExitCode'] = killed.returncode
                                if killed.returncode:
                                    result['preservationErrors'].append('Owned process termination returned '+str(killed.returncode))
                            else:
                                os.killpg(proc.pid, signal.SIGKILL)
                        except (OSError, subprocess.SubprocessError) as cleanup:
                            result['preservationErrors'].append('Owned process termination: '+str(cleanup))
                    try:
                        result['observedProcessExitCode'] = proc.wait(timeout=30)
                    except subprocess.TimeoutExpired:
                        result['preservationErrors'].append('Owned process did not terminate')
            finally:
                if registered_pid is not None and (proc is None or proc.poll() is not None):
                    unregister_active_child(registered_pid)
    except (OSError, subprocess.SubprocessError) as error:
        result.update(exitCode=125, error=f'{type(error).__name__}: {error}')
    result.update(endedUnix=time.time(), elapsedSeconds=time.time()-result['startedUnix'],
                  passed=result['exitCode'] == expected and not result.get('timedOut', False) and not result['preservationErrors'])
    if not result['passed']:
        result['firstError'] = result['firstError'] or {'kind': 'timeout' if result.get('timedOut') else 'process-exit',
                                'exitCode': result['exitCode'], 'message': result.get('error')}
    try:
        save_json(output/'result.json', result)
    except OSError as error:
        result['preservationErrors'].append(str(error))
        result['firstError'] = result['firstError'] or {'kind': 'receipt-write', 'message': str(error)}
        result['passed'] = False
        try:
            save_json(output/'receipt-fallback.json', result)
        except OSError as secondary:
            result['preservationErrors'].append(str(secondary))
    return result


HOST_HEAVY_LOCK = 'host:heavy-verification'
LOCK_PROTOCOL_VERSION = 2
LOCK_DIR_ENV = 'RWRE_WORKFLOW_LOCK_DIR'
LEGACY_LOCK_DIR_NAME = 'rw-reforge-workflow-locks'


class LockTimeoutError(ValueError):
    """Raised when waiting on a managed resource lock exhausts its timeout budget."""


class LockCancelledError(RuntimeError):
    """Raised when a cooperative cancellation signal fires while waiting for a resource lock."""


_ACTIVE_LEASES_LOCK = threading.RLock()
_ACTIVE_LEASES = []


def sanitize_resource_display(name):
    """Return a path-free public resource label safe for lock bodies, logs, and status output."""
    text = str(name or '').strip()
    if not text:
        return 'resource:unknown'
    lower = text.lower()
    if lower == HOST_HEAVY_LOCK:
        return HOST_HEAVY_LOCK
    if lower.startswith('build:'):
        return 'build:workspace'
    if lower.startswith('mumu:'):
        return 'device:emulator'
    if lower.startswith('adb-server:'):
        return 'device:adb-server'
    if lower.startswith('windows:'):
        return 'ui:window'
    if lower.startswith('cpu:'):
        # Preserve pure category labels with no filesystem path characters.
        suffix = text[4:]
        if suffix and not any(ch in suffix for ch in ('/', '\\', ':', ' ')) and len(suffix) <= 48:
            return 'cpu:' + suffix
        return 'cpu:exclusive'
    if any(ch in text for ch in ('/', '\\', ' ')) or text.count(':') > 1:
        prefix = text.split(':', 1)[0] if ':' in text else 'resource'
        safe_prefix = ''.join(c for c in prefix.lower() if c.isalnum() or c in ('-', '_')) or 'resource'
        return f'{safe_prefix}:redacted'
    if len(text) > 64:
        return 'resource:redacted'
    return text


def resolve_lock_directory(*, allow_env_override=True):
    """Resolve the fixed per-OS-user machine lock directory decoupled from TMP/TEMP."""
    if allow_env_override:
        override = os.environ.get(LOCK_DIR_ENV)
        if override is not None:
            stripped = override.strip()
            if not stripped:
                raise ValueError(f'{LOCK_DIR_ENV} must not be empty')
            path = Path(stripped)
            if not path.is_absolute():
                raise ValueError(f'{LOCK_DIR_ENV} must be an absolute path')
            return path.resolve()
    if os.name == 'nt':
        local_app_data = (os.environ.get('LOCALAPPDATA') or '').strip()
        if local_app_data:
            base = Path(local_app_data)
        else:
            user_profile = (os.environ.get('USERPROFILE') or '').strip()
            base = (Path(user_profile) if user_profile else Path.home()) / 'AppData' / 'Local'
        if not base.is_absolute():
            raise ValueError('Unable to resolve fixed Windows local application data directory')
        return (base / LEGACY_LOCK_DIR_NAME).resolve()
    xdg_runtime = (os.environ.get('XDG_RUNTIME_DIR') or '').strip()
    if xdg_runtime:
        base = Path(xdg_runtime)
        if not base.is_absolute():
            raise ValueError('XDG_RUNTIME_DIR must be an absolute path')
        return (base / LEGACY_LOCK_DIR_NAME).resolve()
    return (Path.home() / '.cache' / LEGACY_LOCK_DIR_NAME).resolve()


def _atomic_write_json(path, payload):
    tmp = path.with_name(f'.{path.name}.{uuid.uuid4().hex}.tmp')
    try:
        with tmp.open('x', encoding='utf-8') as stream:
            json.dump(payload, stream, ensure_ascii=True, sort_keys=True, separators=(',', ':'))
            stream.flush()
            os.fsync(stream.fileno())
        for _ in range(25):
            try:
                os.replace(tmp, path)
                return
            except PermissionError:
                time.sleep(0.02)
        os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def _read_protocol_file(directory):
    proto_path = directory / 'protocol.json'
    if not proto_path.exists():
        return None
    if not proto_path.is_file():
        raise ValueError('Lock domain protocol marker is not a regular file')
    raw = proto_path.read_text(encoding='utf-8')
    try:
        doc = json.loads(raw)
    except ValueError as exc:
        raise ValueError('Corrupt lock domain protocol marker') from exc
    if not isinstance(doc, dict):
        raise ValueError('Invalid lock domain protocol marker')
    version = doc.get('lockProtocolVersion')
    domain_id = doc.get('domainId')
    if version != LOCK_PROTOCOL_VERSION or not isinstance(domain_id, str) or not domain_id.strip():
        raise ValueError(
            f'Incompatible lock protocol version: expected {LOCK_PROTOCOL_VERSION}, found {version!r}'
        )
    return doc


def _prepare_and_verify_lock_root(directory):
    """Ensure lock directory exists, is writable, and matches LOCK_PROTOCOL_VERSION without fallback."""
    if directory.exists() and not directory.is_dir():
        raise ValueError('Lock root path is not a directory')
    directory.mkdir(parents=True, exist_ok=True)
    if not directory.is_dir():
        raise ValueError('Lock root directory is unreachable')

    # Verify writability explicitly; never fall back to repo-local or TMP directories.
    probe = directory / f'.rwre-lock-probe-{uuid.uuid4().hex}.tmp'
    try:
        with probe.open('x', encoding='utf-8') as stream:
            stream.write('ok')
            stream.flush()
    finally:
        probe.unlink(missing_ok=True)

    proto_path = directory / 'protocol.json'
    existing = _read_protocol_file(directory)
    if existing is not None:
        return existing

    doc = {'lockProtocolVersion': LOCK_PROTOCOL_VERSION, 'domainId': uuid.uuid4().hex}
    tmp = directory / f'.protocol.{uuid.uuid4().hex}.tmp'
    try:
        with tmp.open('x', encoding='utf-8') as stream:
            json.dump(doc, stream, ensure_ascii=True, sort_keys=True, separators=(',', ':'))
            stream.flush()
            os.fsync(stream.fileno())
        try:
            os.link(tmp, proto_path)
            return doc
        except FileExistsError:
            return _read_protocol_file(directory)
    finally:
        tmp.unlink(missing_ok=True)


def _probe_process_state_raw(pid):
    """Return ('alive', ctime) | ('dead', None) | ('unknown', None)."""
    if type(pid) is not int or pid <= 0:
        return 'dead', None
    if os.name == 'nt':
        import ctypes
        from ctypes import wintypes

        class FILETIME(ctypes.Structure):
            _fields_ = [('dwLowDateTime', wintypes.DWORD), ('dwHighDateTime', wintypes.DWORD)]

        kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
        kernel32.WaitForSingleObject.restype = wintypes.DWORD
        kernel32.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
        kernel32.GetExitCodeProcess.restype = wintypes.BOOL
        kernel32.GetProcessTimes.argtypes = [
            wintypes.HANDLE, ctypes.POINTER(FILETIME), ctypes.POINTER(FILETIME),
            ctypes.POINTER(FILETIME), ctypes.POINTER(FILETIME),
        ]
        kernel32.GetProcessTimes.restype = wintypes.BOOL
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL

        handle = kernel32.OpenProcess(0x1000 | 0x00100000, False, pid)
        used_sync = True
        if not handle:
            err = ctypes.get_last_error()
            if err == 87:  # ERROR_INVALID_PARAMETER: PID does not exist
                return 'dead', None
            handle = kernel32.OpenProcess(0x1000, False, pid)
            used_sync = False
            if not handle:
                err2 = ctypes.get_last_error()
                if err2 == 87:
                    return 'dead', None
                return 'unknown', None
        try:
            if used_sync:
                wait_rc = kernel32.WaitForSingleObject(handle, 0)
                if wait_rc == 0:  # WAIT_OBJECT_0: signaled (terminated)
                    return 'dead', None
                if wait_rc != 258:  # Not WAIT_TIMEOUT
                    return 'unknown', None
            else:
                code = wintypes.DWORD()
                if not kernel32.GetExitCodeProcess(handle, ctypes.byref(code)):
                    return 'unknown', None
                if code.value != 259:  # STILL_ACTIVE
                    return 'dead', None
            creation, exit_t, kernel_t, user_t = FILETIME(), FILETIME(), FILETIME(), FILETIME()
            if not kernel32.GetProcessTimes(handle, ctypes.byref(creation), ctypes.byref(exit_t),
                                            ctypes.byref(kernel_t), ctypes.byref(user_t)):
                return 'unknown', None
            return 'alive', (int(creation.dwHighDateTime) << 32) | int(creation.dwLowDateTime)
        finally:
            kernel32.CloseHandle(handle)

    stat_path = Path('/proc') / str(pid) / 'stat'
    if stat_path.exists():
        try:
            raw = stat_path.read_text(encoding='utf-8', errors='replace')
            after_comm = raw.rsplit(')', 1)[1].split()
            if after_comm[0] == 'Z':
                return 'dead', None
            return 'alive', int(after_comm[19])
        except FileNotFoundError:
            return 'dead', None
        except (OSError, IndexError, ValueError):
            return 'unknown', None
    try:
        os.kill(pid, 0)
        return 'alive', 0
    except ProcessLookupError:
        return 'dead', None
    except PermissionError:
        return 'unknown', None
    except OSError:
        return 'unknown', None


def process_create_time(pid):
    """Return integer OS process creation timestamp if pid is currently alive, else None."""
    state, ctime = _probe_process_state_raw(pid)
    return ctime if state == 'alive' else None


def probe_process_state(pid, expected_ctime=None):
    """Return 'alive', 'dead', or 'unknown'. Never equates unverifiable query failure with death."""
    state, actual_ctime = _probe_process_state_raw(pid)
    if state != 'alive':
        return state
    if expected_ctime is not None and actual_ctime != expected_ctime:
        return 'dead'
    return 'alive'


def evaluate_lock_record(record, *, file_mtime=None):
    """Evaluate a lock record, including parent liveness, managed children, and spawn window."""
    if not isinstance(record, dict):
        return False, 'corrupt'
    proto = record.get('lockProtocolVersion')
    if proto is not None and proto not in (1, LOCK_PROTOCOL_VERSION):
        return True, 'protocol_error'

    parent_state = ('dead' if record.get('ownerReleased') is True
                    else probe_process_state(record.get('pid'), record.get('processCreateTime')))
    children = record.get('childProcesses') or []
    any_child_alive = False
    any_child_unknown = False
    if isinstance(children, list):
        for child in children:
            if not isinstance(child, dict):
                any_child_unknown = True
                continue
            c_state = probe_process_state(child.get('pid'), child.get('processCreateTime'))
            if c_state == 'alive':
                any_child_alive = True
            elif c_state == 'unknown':
                any_child_unknown = True
    elif children:
        any_child_unknown = True

    if any_child_alive:
        if parent_state == 'dead':
            return True, 'orphan_children_active'
        if parent_state == 'unknown':
            return True, 'owner_unverifiable'
        return True, 'occupied'
    if any_child_unknown or parent_state == 'unknown':
        return True, 'owner_unverifiable'
    if parent_state == 'alive':
        return True, 'occupied'

    spawning = record.get('spawningChildren', 0)
    if type(spawning) is int and spawning > 0:
        # A dead launcher may have started a child without publishing its PID.
        # An operator must verify quiescence before retiring this unresolved reservation.
        return True, 'spawn_window_active'
    return False, 'dead'


def lock_owner_alive(record):
    occupied, _ = evaluate_lock_record(record)
    return occupied


def _read_lock_record(path):
    try:
        raw = path.read_text(encoding='utf-8')
        mtime = path.stat().st_mtime
    except FileNotFoundError:
        return None, 'missing', None
    except PermissionError:
        return None, 'locked', None
    except OSError:
        return None, 'missing', None
    if not raw.strip():
        age = time.time() - mtime
        return None, ('writing' if age < 1.0 else 'corrupt'), mtime
    try:
        return json.loads(raw), 'ok', mtime
    except ValueError:
        age = time.time() - mtime
        return None, ('writing' if age < 1.0 else 'corrupt'), mtime


def _atomic_create_json(path, payload):
    """Publish a brand-new JSON lock file atomically via hard-link so readers never observe 0-byte files."""
    tmp = path.with_name(f'.{path.name}.{uuid.uuid4().hex}.tmp')
    try:
        with tmp.open('x', encoding='utf-8') as stream:
            json.dump(payload, stream, ensure_ascii=True, sort_keys=True, separators=(',', ':'))
            stream.flush()
            os.fsync(stream.fileno())
        os.link(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def _acquire_cleanup_guard(guard_path, holder_tag):
    """Acquire a short-lived exclusive per-lock cleanup guard, reclaiming dead cleaner guards safely."""
    guard_payload = {
        'lockProtocolVersion': LOCK_PROTOCOL_VERSION,
        'resource': 'cleanup-guard',
        'mode': 'cleanup',
        'pid': os.getpid(),
        'processCreateTime': process_create_time(os.getpid()),
        'childProcesses': [],
        'spawningChildren': 0,
        'holderTag': holder_tag,
        'startedUnix': time.time(),
    }
    for _ in range(2):
        try:
            _atomic_create_json(guard_path, guard_payload)
            return True
        except FileExistsError:
            rec, state, mtime = _read_lock_record(guard_path)
            if state == 'missing':
                continue
            if state in ('writing', 'locked'):
                return False
            if state == 'ok':
                occupied, _ = evaluate_lock_record(rec, file_mtime=mtime)
                if occupied:
                    return False
                # Reclaim dead cleaner guard only if its tag matches on unlink.
                old_tag = rec.get('holderTag') if isinstance(rec, dict) else None
                if old_tag is not None:
                    _unlink_if_owned(guard_path, old_tag)
                else:
                    try:
                        guard_path.unlink(missing_ok=True)
                    except OSError:
                        return False
            else:
                try:
                    guard_path.unlink(missing_ok=True)
                except OSError:
                    return False
        except OSError:
            return False
    return False


def _try_cleanup_orphan_lock(path):
    """Clean up a dead/corrupt lock file under an exclusive per-lock cleanup guard without disturbing live owners."""
    record, state, mtime = _read_lock_record(path)
    if state == 'missing':
        return True
    if state in ('writing', 'locked'):
        return False
    if state == 'ok':
        occupied, reason = evaluate_lock_record(record, file_mtime=mtime)
        if occupied:
            if reason == 'spawn_window_active':
                raise ValueError('Resource occupied: incomplete child registration; verify process exit before manual recovery')
            if reason == 'protocol_error':
                raise ValueError('Incompatible lock record protocol version encountered')
            return False

    observed_tag = record.get('holderTag') if isinstance(record, dict) else None
    observed_pid = record.get('pid') if isinstance(record, dict) else None
    observed_ctime = record.get('processCreateTime') if isinstance(record, dict) else None

    guard_path = path.with_name(f'{path.name}.cleanup')
    guard_tag = uuid.uuid4().hex[:16]
    if not _acquire_cleanup_guard(guard_path, guard_tag):
        return False
    try:
        # Re-read under exclusive cleanup guard: never move or delete a newly arrived live owner.
        rechecked, re_state, re_mtime = _read_lock_record(path)
        if re_state == 'missing':
            return True
        if re_state in ('writing', 'locked'):
            return False
        if re_state == 'ok':
            re_occupied, re_reason = evaluate_lock_record(rechecked, file_mtime=re_mtime)
            if re_occupied:
                if re_reason == 'protocol_error':
                    raise ValueError('Incompatible lock record protocol version encountered')
                return False
            re_tag = rechecked.get('holderTag') if isinstance(rechecked, dict) else None
            re_pid = rechecked.get('pid') if isinstance(rechecked, dict) else None
            re_ctime = rechecked.get('processCreateTime') if isinstance(rechecked, dict) else None
            same_owner = (
                (observed_tag is not None and re_tag == observed_tag)
                or (observed_tag is None and re_tag is None and re_pid == observed_pid and re_ctime == observed_ctime)
            )
            if not same_owner:
                return False
        for _ in range(10):
            try:
                path.unlink(missing_ok=True)
                return True
            except PermissionError:
                time.sleep(0.02)
        return not path.exists()
    finally:
        _unlink_if_owned(guard_path, guard_tag)


def _lock_file_for(directory, normalized_name):
    if normalized_name == HOST_HEAVY_LOCK:
        return directory / 'host-heavy-verification.lock'
    return directory / (hashlib.sha256(normalized_name.encode()).hexdigest() + '.lock')


def _check_legacy_temp_lock_domain(current_dir, normalized_names):
    """Refuse split-domain execution if the legacy TMP lock root still has active managed loads."""
    if os.environ.get(LOCK_DIR_ENV):
        return
    try:
        legacy_dir = (Path(tempfile.gettempdir()) / LEGACY_LOCK_DIR_NAME).resolve()
    except OSError:
        return
    if legacy_dir == current_dir or not legacy_dir.is_dir():
        return
    candidates = [
        legacy_dir / 'formal-performance.lock',
        legacy_dir / 'host-heavy-verification.lock',
        *list(legacy_dir.glob('functional-*.lease')),
        *[_lock_file_for(legacy_dir, n) for n in normalized_names],
    ]
    seen = set()
    for path in candidates:
        if path in seen or not path.exists():
            continue
        seen.add(path)
        record, state, mtime = _read_lock_record(path)
        if state in ('writing', 'locked'):
            raise ValueError('Legacy temporary lock domain has active workload; refusing split-domain execution')
        if state == 'ok':
            occupied, _ = evaluate_lock_record(record, file_mtime=mtime)
            if occupied:
                raise ValueError('Legacy temporary lock domain has active workload; refusing split-domain execution')


class LockLeaseHandle:
    """Active resource lease handle supporting atomic child-process registration and safe release."""

    def __init__(self, directory, domain_id, holder_tag, mode, pid, ctime):
        self.directory = directory
        self.domain_id = domain_id
        self.holder_tag = holder_tag
        self.owner_thread = threading.current_thread()
        self.mode = mode
        self.pid = pid
        self.ctime = ctime
        self._lock = threading.RLock()
        self._owned = []  # list of (Path, safe_resource_label)
        self._children = {}  # pid -> ctime
        self._spawning = 0
        self._released = False
        self._started_unix = time.time()
        self._normalized_names = set()
        self._closed = False

    def _build_record(self, safe_resource):
        children_list = [
            {'pid': int(cpid), 'processCreateTime': ctime}
            for cpid, ctime in sorted(self._children.items())
        ]
        return {
            'lockProtocolVersion': LOCK_PROTOCOL_VERSION,
            'resource': safe_resource,
            'mode': self.mode,
            'pid': self.pid,
            'processCreateTime': self.ctime,
            'childProcesses': children_list,
            'spawningChildren': self._spawning,
            'ownerReleased': self._released,
            'holderTag': self.holder_tag,
            'startedUnix': self._started_unix,
        }

    def _refresh_all(self):
        with self._lock:
            if self._closed:
                return
            for path, safe_resource in list(self._owned):
                if not path.exists():
                    continue
                matched = False
                for _ in range(10):
                    rec, state, _ = _read_lock_record(path)
                    if state == 'missing':
                        break
                    if state in ('writing', 'locked'):
                        time.sleep(0.02)
                        continue
                    if state == 'ok' and isinstance(rec, dict) and rec.get('holderTag') == self.holder_tag:
                        matched = True
                    break
                if not matched:
                    continue
                _atomic_write_json(path, self._build_record(safe_resource))

    def begin_child_spawn(self):
        with self._lock:
            self._spawning += 1
            self._refresh_all()

    def end_child_spawn(self):
        with self._lock:
            if self._spawning > 0:
                self._spawning -= 1
            self._refresh_all()

    def register_child(self, child_pid, child_ctime=None):
        if type(child_pid) is not int or child_pid <= 0:
            return
        if child_ctime is None:
            state, probed_ctime = _probe_process_state_raw(child_pid)
            if state == 'dead':
                return
            ctime = probed_ctime
        else:
            ctime = child_ctime
        with self._lock:
            self._children[child_pid] = ctime
            self._refresh_all()

    def unregister_child(self, child_pid):
        with self._lock:
            if child_pid in self._children:
                del self._children[child_pid]
                self._refresh_all()

    def owns_resource(self, normalized_name):
        with self._lock:
            return normalized_name in self._normalized_names

    def release_all(self):
        with self._lock:
            # Exiting the owner context does not confirm that its children exited.
            # Leave reservations for liveness-checked recovery, even on interruption.
            if self._children or self._spawning:
                self._released = True
                self._refresh_all()
                self._closed = True
                self._normalized_names.clear()
                return
            self._closed = True
            items = list(reversed(self._owned))
            self._owned.clear()
            self._normalized_names.clear()
        for path, _ in items:
            _unlink_if_owned(path, self.holder_tag)


def _unlink_if_owned(path, holder_tag):
    """Unlink a lock file ONLY after confirming its holderTag matches; never remove another owner's or writing lock."""
    for _ in range(25):
        rec, state, _ = _read_lock_record(path)
        if state == 'missing':
            return
        if state in ('writing', 'locked'):
            time.sleep(0.02)
            continue
        if state != 'ok' or not isinstance(rec, dict) or rec.get('holderTag') != holder_tag:
            return
        try:
            path.unlink(missing_ok=True)
            return
        except PermissionError:
            time.sleep(0.02)
    rec, state, _ = _read_lock_record(path)
    if state != 'ok' or not isinstance(rec, dict) or rec.get('holderTag') != holder_tag:
        return
    try:
        path.unlink(missing_ok=True)
    except PermissionError as exc:
        print(f'[workflow-lock] Warning: failed to release {path.name}: {type(exc).__name__}',
              file=sys.stderr, flush=True)


def begin_active_child_spawn():
    with _ACTIVE_LEASES_LOCK:
        leases = list(_ACTIVE_LEASES)
    for lease in leases:
        lease.begin_child_spawn()


def end_active_child_spawn():
    with _ACTIVE_LEASES_LOCK:
        leases = list(_ACTIVE_LEASES)
    for lease in leases:
        lease.end_child_spawn()


def register_active_child(child_pid, child_ctime=None):
    with _ACTIVE_LEASES_LOCK:
        leases = list(_ACTIVE_LEASES)
    for lease in leases:
        lease.register_child(child_pid, child_ctime)


def unregister_active_child(child_pid):
    with _ACTIVE_LEASES_LOCK:
        leases = list(_ACTIVE_LEASES)
    for lease in leases:
        lease.unregister_child(child_pid)


def is_resource_held_by_current_process(name):
    normalized = HOST_HEAVY_LOCK if str(name).lower() == HOST_HEAVY_LOCK else os.path.normcase(str(name))
    with _ACTIVE_LEASES_LOCK:
        return any(lease.owns_resource(normalized) for lease in _ACTIVE_LEASES)


def lock_domain_identity(*, lock_dir=None, allow_env_override=True):
    """Return path-free protocol version and domainId for cross-process domain handshake checks."""
    directory = Path(lock_dir).resolve() if lock_dir is not None else resolve_lock_directory(
        allow_env_override=allow_env_override
    )
    proto = _prepare_and_verify_lock_root(directory)
    return {
        'lockProtocolVersion': proto['lockProtocolVersion'],
        'domainId': proto['domainId'],
    }


def inspect_resource_status(*, names=None, lock_dir=None, allow_env_override=True):
    """100% read-only sanitized resource availability report (zero PIDs, paths, or commands)."""
    directory = Path(lock_dir).resolve() if lock_dir is not None else resolve_lock_directory(
        allow_env_override=allow_env_override
    )
    if not directory.exists():
        return {
            'lockProtocolVersion': LOCK_PROTOCOL_VERSION,
            'domainId': None,
            'initialized': False,
            'formalWindow': {'resource': 'formal-performance', 'state': 'idle', 'reason': 'idle'},
            'functionalLeases': {'resource': 'functional-leases', 'state': 'idle', 'reason': 'idle', 'activeCount': 0},
            'hostHeavy': {'resource': HOST_HEAVY_LOCK, 'state': 'idle', 'reason': 'idle'},
            'resources': [],
        }
    if not directory.is_dir():
        raise ValueError('Lock root path is not a directory')
    proto = _read_protocol_file(directory)
    domain_id = proto['domainId'] if proto is not None else None

    def inspect_file(path, safe_label):
        rec, state, mtime = _read_lock_record(path)
        if state == 'missing':
            return {'resource': safe_label, 'state': 'idle', 'reason': 'idle'}
        if state in ('writing', 'locked'):
            return {'resource': safe_label, 'state': 'occupied', 'reason': 'transitioning'}
        if state == 'corrupt':
            return {'resource': safe_label, 'state': 'idle', 'reason': 'stale_corrupt'}
        occupied, reason = evaluate_lock_record(rec, file_mtime=mtime)
        return {
            'resource': safe_label,
            'state': 'occupied' if occupied else 'idle',
            'reason': reason if occupied else 'idle',
        }

    formal_status = inspect_file(directory / 'formal-performance.lock', 'formal-performance')
    host_status = inspect_file(directory / 'host-heavy-verification.lock', HOST_HEAVY_LOCK)

    active_leases = 0
    lease_reason = 'idle'
    for lease_path in sorted(directory.glob('functional-*.lease')):
        info = inspect_file(lease_path, 'functional-lease')
        if info['state'] == 'occupied':
            active_leases += 1
            if lease_reason == 'idle' or info['reason'] != 'occupied':
                lease_reason = info['reason']
    functional_status = {
        'resource': 'functional-leases',
        'state': 'occupied' if active_leases > 0 else 'idle',
        'reason': lease_reason if active_leases > 0 else 'idle',
        'activeCount': active_leases,
    }

    extra_resources = []
    if names:
        seen = set()
        for raw_name in names:
            norm = HOST_HEAVY_LOCK if str(raw_name).lower() == HOST_HEAVY_LOCK else os.path.normcase(str(raw_name))
            if norm in seen:
                continue
            seen.add(norm)
            extra_resources.append(inspect_file(_lock_file_for(directory, norm), sanitize_resource_display(norm)))

    return {
        'lockProtocolVersion': LOCK_PROTOCOL_VERSION,
        'domainId': domain_id,
        'initialized': proto is not None,
        'formalWindow': formal_status,
        'functionalLeases': functional_status,
        'hostHeavy': host_status,
        'resources': extra_resources,
    }


@contextmanager
def resources(names, formal=False, wait_seconds=0, *, cancel_check=None, lock_dir=None, expected_domain_id=None):
    """Machine-wide managed locks (v2) with fixed user lock root, sanitized records, and live-child safety."""
    import math
    wait_budget = float(wait_seconds)
    if not math.isfinite(wait_budget) or wait_budget < 0:
        raise ValueError('Lock wait timeout must be finite and non-negative')

    directory = Path(lock_dir).resolve() if lock_dir is not None else resolve_lock_directory()
    proto = _prepare_and_verify_lock_root(directory)
    if expected_domain_id is not None and proto['domainId'] != expected_domain_id:
        raise ValueError('Lock domain identity mismatch: peer lock roots are not shared')

    normalized = sorted(
        {HOST_HEAVY_LOCK if str(n).lower() == HOST_HEAVY_LOCK else os.path.normcase(str(n)) for n in names},
        key=lambda item: (0 if item == HOST_HEAVY_LOCK else 1, item),
    )
    if lock_dir is None:
        _check_legacy_temp_lock_domain(directory, normalized)

    my_pid = os.getpid()
    my_ctime = process_create_time(my_pid)
    mode = 'formal' if formal else 'functional'
    holder_tag = uuid.uuid4().hex[:16]
    handle = LockLeaseHandle(directory, proto['domainId'], holder_tag, mode, my_pid, my_ctime)

    def check_cancelled():
        if cancel_check is not None and cancel_check():
            raise LockCancelledError('Resource lock wait cancelled')

    def create_lock_file(path, safe_resource):
        payload = handle._build_record(safe_resource)
        _atomic_create_json(path, payload)
        handle._owned.append((path, safe_resource))

    try:
        check_cancelled()
        # Dual registration prevents a formal/functional start race without a
        # queue: formal claims its gate before checking leases; functional
        # creates its lease before checking the formal gate. At worst both refuse.
        gate = directory / 'formal-performance.lock'
        if gate.exists():
            _try_cleanup_orphan_lock(gate)
        for old_lease in list(directory.glob('functional-*.lease')):
            _try_cleanup_orphan_lock(old_lease)
        lease_path = gate if formal else directory / ('functional-' + uuid.uuid4().hex + '.lease')
        lease_label = 'formal-performance' if formal else 'functional-lease'
        try:
            create_lock_file(lease_path, lease_label)
        except FileExistsError:
            raise ValueError('Resource occupied: formal performance window') from None
        if formal:
            for active_lease in list(directory.glob('functional-*.lease')):
                if not _try_cleanup_orphan_lock(active_lease):
                    raise ValueError('Resource occupied: managed functional task; formal performance never queues')
        if not formal and gate.exists() and not _try_cleanup_orphan_lock(gate):
            raise ValueError('Resource occupied: formal performance window')

        for name in normalized:
            path = _lock_file_for(directory, name)
            safe_label = sanitize_resource_display(name)
            item_budget = wait_budget if (name == HOST_HEAVY_LOCK and not formal) else 0.0
            wait_started = time.monotonic()
            next_log_at = wait_started
            perm_retries = 0
            max_perm_retries = 25 if item_budget > 0 else 10
            while True:
                check_cancelled()
                try:
                    create_lock_file(path, safe_label)
                    handle._normalized_names.add(name)
                    # Close race: if cancel was requested concurrently with lock acquisition, abort before yielding.
                    check_cancelled()
                    break
                except PermissionError:
                    # Permanent directory ACL denial (lock file does not exist) must fail immediately;
                    # transient Windows sharing violations (WinError 32 on an existing lock file) get
                    # bounded retries without bypassing item_budget or spinning forever.
                    if not path.exists():
                        raise
                    perm_retries += 1
                    elapsed = time.monotonic() - wait_started
                    if perm_retries > max_perm_retries or (item_budget > 0 and elapsed >= item_budget):
                        raise
                    time.sleep(0.02)
                except FileExistsError:
                    if _try_cleanup_orphan_lock(path):
                        continue
                    now = time.monotonic()
                    elapsed = now - wait_started
                    if elapsed >= item_budget:
                        raise LockTimeoutError(f'Resource occupied: {safe_label}') from None
                    if now >= next_log_at:
                        holder, state, mtime = _read_lock_record(path)
                        if state == 'ok':
                            _, reason = evaluate_lock_record(holder, file_mtime=mtime)
                        else:
                            reason = state
                        print(
                            f'[workflow-lock] Waiting for {safe_label} (state=occupied, reason={reason}, '
                            f'{elapsed:.1f}s/{item_budget:.0f}s)',
                            file=sys.stderr,
                            flush=True,
                        )
                        next_log_at = now + 15.0
                    time.sleep(min(0.1, max(0.01, item_budget - elapsed)))
        check_cancelled()
        with _ACTIVE_LEASES_LOCK:
            _ACTIVE_LEASES.append(handle)
        yield handle
    finally:
        with _ACTIVE_LEASES_LOCK:
            if handle in _ACTIVE_LEASES:
                _ACTIVE_LEASES.remove(handle)
        handle.release_all()


def run_jobs(jobs, output, workers=4):
    """Bounded host jobs; caller supplies only registered adapter commands.

    A JVM/Gradle adapter must declare its internal workers, not just one process.
    Same-plan resources serialize; cross-plan resources refuse immediately.
    """
    if not 1 <= workers <= 4 or any(not 1 <= j['workers'] <= workers for j in jobs):
        raise ValueError('Functional worker budget must be in 1..4')
    names = [j['name'] for j in jobs]
    if len(set(names)) != len(names) or any(Path(n).name != n or n in ('.','..') for n in names):
        raise ValueError('Job output names conflict or are non-canonical')
    locks = {n: threading.Lock() for job in jobs for n in job['resources']}
    condition = threading.Condition()
    available = workers
    def run(job):
        nonlocal available
        acquired = []
        try:
            for name in sorted(set(job['resources'])):
                locks[name].acquire(); acquired.append(locks[name])
            with condition:
                condition.wait_for(lambda: available >= job['workers'])
                available -= job['workers']
            try:
                with resources(job['resources']):
                    return execute_step(job['argv'], job['cwd'], Path(output)/job['name'],
                                        timeout=job.get('timeout', 600), env=job.get('env'))
            finally:
                with condition:
                    available += job['workers']; condition.notify_all()
        finally:
            for lock in reversed(acquired):
                lock.release()
    with ThreadPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(run, jobs))


def test_evidence(folder, required_tasks=None):
    folder = Path(folder)
    rows = []
    config = folder/'effective-config.json'
    expected = {r['task'] for r in json.loads(config.read_text(encoding='utf-8'))['tests']} if config.is_file() else set()
    expected |= set(required_tasks or [])
    for started in folder.glob('*/started.json'):
        done = started.parent/'completed.json'
        if not done.is_file():
            rows.append({'task': started.parent.name, 'status': 'incomplete', 'tests': 0})
            continue
        row = json.loads(done.read_text(encoding='utf-8'))
        xml = sorted((started.parent/'xml').glob('TEST-*.xml'))
        counts = dict(tests=0, failures=0, errors=0, skipped=0)
        errors = []
        for file in xml:
            suite = ET.parse(file).getroot()
            for key in counts:
                counts[key] += int(suite.get(key, '0'))
            errors += [{'type':e.get('type',''), 'message':e.get('message','')} for e in suite.iter() if e.tag in ('failure','error')]
        valid = bool(xml) and counts['tests'] > 0 and counts['tests'] == row['tests'] and row['skipped'] == 0
        row.update(status='passed' if valid and counts['failures'] == counts['errors'] == 0 else 'failed',
                   xml=[{'path': str(p), 'sha256': sha(p)} for p in xml], xmlCounts=counts, failuresDetail=errors)
        rows.append(row)
    observed = {r['task'] for r in rows}
    rows += [{'task': name, 'status': 'not-executed', 'tests': 0} for name in sorted(expected-observed)]
    return {'status': 'not-executed' if not rows else ('passed' if all(r['status'] == 'passed' for r in rows) else 'failed'),
            'tests': sum(r['tests'] for r in rows), 'tasks': rows}


def source_identity(root):
    names = subprocess.check_output(['git', 'ls-files', '-z'], cwd=root).decode('utf-8').split('\0')
    names += [p.relative_to(root).as_posix() for p in (root/'SimulationTest/tools').glob('workflow*') if p.is_file()]
    names += ['SimulationTest/tools/test_workflow.py']
    names += ['Decompile/tools/workspace_layout.py']
    excluded = {'build','.gradle','.kotlin','bin','__pycache__','.git'}
    for folder in ('Engine','SimulationTest'):
        for directory, dirs, files in os.walk(root/folder):
            dirs[:] = [d for d in dirs if d not in excluded]
            for file in files:
                path = Path(directory)/file
                if 'src' in path.relative_to(root).parts or path.suffix in ('.kts','.gradle','.properties') or ('tools' in path.relative_to(root).parts and path.suffix in ('.py','.ps1')):
                    names.append(path.relative_to(root).as_posix())
    return {name: sha(root/name) for name in sorted(set(names)) if name and (root/name).is_file()}


def tree_identity(root):
    return [{'path':p.relative_to(root).as_posix(),'sha256':sha(p),'size':p.stat().st_size}
            for p in sorted(Path(root).rglob('*')) if p.is_file()]


def evidence_index(root):
    return [r for r in tree_identity(root) if r['path']!='result.json' and not r['path'].endswith('.md')]


def freeze_package(source, target):
    before=tree_identity(source)
    if not before:
        raise ValueError('Empty runtime distribution')
    shutil.copytree(source,target)
    if tree_identity(source)!=before or tree_identity(target)!=before:
        raise ValueError('Runtime copy SHA mismatch or source drift')
    return before


def output_domain(output, root, evidence_root=None):
    output = canonical(output)
    root = canonical(root)
    if output == root:
        raise ValueError('Workspace root cannot be an output batch')
    allowed = [root/'Engine/build', root/'SimulationTest/build', Path(tempfile.gettempdir()).resolve()]
    suffix = Path('.scratch/开发票据/测试系统/P003-工作流整合改进/evidence/TEST-P003-001')
    allowed.append(root/suffix)
    if evidence_root:
        evidence_root = canonical(evidence_root)
        if evidence_root.parts[-len(suffix.parts):] != suffix.parts:
            raise ValueError('External evidence root must be this ticket')
        if not (evidence_root.parents[len(suffix.parts)-1]/'AGENTS.md').is_file():
            raise ValueError('External evidence workspace has no project contract')
        allowed.append(evidence_root)
    if not any(output.is_relative_to(p) and output != p for p in allowed):
        raise ValueError('Output outside registered ticket evidence/build/Temp domain')
    return output


def cli_output_domain(plan,output):
    """External calls claim a new batch; only internal adapters write children."""
    value=output_domain(output,plan['root'],plan.get('evidenceRoot'))
    bases=[Path(plan['root'])/'.scratch/开发票据/测试系统/P003-工作流整合改进/evidence/TEST-P003-001']
    if plan.get('evidenceRoot'):bases.append(Path(plan['evidenceRoot']))
    for base in bases:
        if value.is_relative_to(base) and value.parent!=base:
            raise ValueError('External output must be a new direct batch, never a child of an existing batch')
    return value


def gradle_command(plan, project, tasks, output, clean=False):
    root = Path(plan['root'])
    command = [plan['java'], '-cp', str(root/project/'gradle/wrapper/gradle-wrapper.jar'),
               'org.gradle.wrapper.GradleWrapperMain', *tasks, '--offline', '--no-daemon', '--console=plain',
               '--max-workers=1', '--continue', '-Pkotlin.compiler.execution.strategy=in-process', '-Pkotlin.incremental=false',
               '--init-script', str(root/'SimulationTest/tools/workflow_gradle.init.gradle'),
               '-Dworkflow.root='+str(root), '-Dworkflow.cache='+plan['gradleUserHome'],
               '-Dworkflow.run.dir='+str(output/'tasks')]
    if plan.get('referenceRoot'):
        command.append('-Dworkflow.reference.root='+plan['referenceRoot'])
    if clean:
        command.append('-Dworkflow.clean.id='+output.parent.name)
    return command


SUPPORT = {
    'core-pc-headless': {'adapter': 'gradle+fixed-dist+p002', 'layer': 'Windows/JDK25 real core'},
    'core-pc-ui': {'adapter': 'fixed-owned-window', 'layer': 'Windows real load/Select/Move/Stop/screenshots/normal close'},
    'core-mumu-art': {'adapter': 'fixed-motion-instrumentation', 'layer': 'MuMu ART; 12 cases / 7 planner checks'},
    'core-mumu-ui': {'adapter': 'fixed-visibility-instrumentation', 'layer': 'MuMu real Activity/input; Memory visibility only'},
    'original-mumu': {'adapter': 'existing-om08-diagnostic', 'layer': 'MuMu existing OM08 raw capture+normalization; formal O.v2 not evaluated'},
}


def read_plan(path):
    plan = json.loads(Path(path).read_text(encoding='utf-8-sig'))
    allowed = {'schemaVersion', 'root', 'inputSource', 'inputs', 'java', 'gradleUserHome', 'owner', 'targets', 'timeoutSeconds','referenceRoot','evidenceRoot','device','windows','reuseFrom','performance'}
    if set(plan)-allowed or plan.get('schemaVersion') != 1:
        raise ValueError('Unknown plan fields/schema; arbitrary command configuration is unsupported')
    for name in ('root', 'inputSource', 'java', 'gradleUserHome'):
        canonical(plan[name])
    if not Path(plan['java']).is_file():
        raise ValueError('Missing Java executable')
    if not plan.get('owner'):
        raise ValueError('Missing resource owner')
    if not plan.get('targets') or any(t not in SUPPORT for t in plan['targets']):
        raise ValueError('Unsupported targets')
    if not 1 <= plan.get('timeoutSeconds', 600) <= 1800:
        raise ValueError('Invalid bounded command timeout')
    return plan


def suite_cli_outcome(receipt):
    """Only P001/P002 suite CLI exit contracts; raw process receipt stays intact."""
    code=receipt.get('exitCode')
    status,kind={0:('passed','passed'),2:('failed','behavior-failure'),
        3:('evidence-insufficient','evidence-insufficient'),4:('execution-error','execution-error'),
        64:('blocked','input-refused')}.get(code,('execution-error','unexpected-exit'))
    if receipt.get('timedOut') or receipt.get('preservationErrors'):
        status,kind='execution-error','termination-or-preservation-error'
    return dict(status=status,kind=kind,exitCode=code)


def target_summary(targets):
    statuses=('passed','failed','evidence-insufficient','execution-error','blocked','not-executed','prepared')
    return {status:sum(r['status']==status for r in targets.values()) for status in statuses}


def run_plan(plan, output, profile='quick', clean=False,prepare_only=False):
    root = canonical(plan['root'])
    output = output_domain(output, root, plan.get('evidenceRoot'))
    guard_roots = {root}
    if plan.get('evidenceRoot'):
        guard_roots.add(Path(plan['evidenceRoot']).parents[5])
    for guard_root in guard_roots:
        guard_path=guard_root/'Decompile/tools/workspace_layout.py'
        if not guard_path.is_file():raise ValueError('Missing private layout guard: '+str(guard_path))
        guard = subprocess.run([sys.executable,'-B',str(guard_path)],
                               cwd=guard_root,capture_output=True,timeout=30,shell=False)
        if guard.returncode != 0:
            raise ValueError('Workspace layout refused before output creation: '+guard.stdout.decode('utf8',errors='replace'))
    before=source_identity(root)
    commit=subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()
    tool_identity={'java':{'path':plan['java'],'sha256':sha(plan['java'])},
                   'python':{'path':sys.executable,'sha256':sha(sys.executable)}}
    for guard_root in guard_roots:
        guard_path=guard_root/'Decompile/tools/workspace_layout.py'
        tool_identity['layout:'+str(guard_root)]={'path':str(guard_path),'sha256':sha(guard_path)}
    output.parent.mkdir(parents=True,exist_ok=True)
    output.mkdir()  # claim batch before any subprocess; never overwrite
    result = {'schemaVersion': 1, 'profile': profile, 'clean': clean, 'plan': plan,'prepareOnly':prepare_only,
              'startedUnix': time.time(), 'stages': [], 'firstError': None, 'preservationErrors': [],
              'targets': {name: {**meta, 'status': 'not-executed', 'reason': 'not selected' if name not in plan['targets'] else 'adapter not yet integrated'} for name, meta in SUPPORT.items()}}
    result['sourceBefore'] = before
    result['sourceCommit']=commit
    result['toolIdentity']=tool_identity
    save_json(output/'intent.json',result)
    env = dict(os.environ, GRADLE_USER_HOME=plan['gradleUserHome'])

    def step(name, argv, cwd, timeout=None):
        receipt = execute_step(argv, cwd, output/name, timeout=timeout or plan.get('timeoutSeconds', 600),
                               env=env, below_normal=default_below_normal_priority(formal=(profile == 'performance')))
        result['stages'].append({'name': name, **receipt})
        if 'preparation' in result:
            verify(plan['inputs'], root)
        if source_identity(root) != before:
            raise ValueError('Source drift during execution')
        return receipt

    try:
        names = ['build:'+str(root/'Engine'), 'build:'+str(root/'SimulationTest')]
        with resources(names,formal=profile=='performance'):
            guard = step('layout', [sys.executable, '-B', str(root/'Decompile/tools/workspace_layout.py')], root)
            if not guard['passed']:
                raise ValueError('Workspace layout refused')
            result['preparation'] = prepare(plan['inputs'], plan['inputSource'], root)
            verify(plan['inputs'], root)
            if prepare_only:
                for project,task in [('Engine',':core:test'),('SimulationTest',':test')]:
                    name='configuration-'+project.lower()
                    attempt=output/name
                    receipt=step(name,gradle_command(plan,project,[task,'--dry-run'],attempt),root/project)
                    if not receipt['passed']:raise ValueError('Gradle effective configuration refused: '+project)
                    configured=json.loads((attempt/'tasks/effective-config.json').read_bytes())
                    if not configured['tests']:raise ValueError('Expected test configuration missing: '+project)
                for target in plan['targets']:
                    result['targets'][target].update(status='prepared',reason='input/tool/cache/effective Gradle paths checked; no test or product executed')
                return result
            unsupported = [t for t in plan['targets'] if not SUPPORT[t]['adapter']]
            for target in unsupported:
                result['targets'][target].update(status='blocked', reason='adapter not yet integrated; no target operations executed')
            if profile == 'performance':
                from workflow_device import checked,reference,require
                config=plan['performance']
                require(plan['targets']==['core-pc-headless'],'Performance cannot share a plan with platform/functional targets')
                mode=config['mode'];require(mode in ('qualify','measure'),'Unsupported performance mode')
                require(mode!='measure' or config.get('maintainerApproved') is True,'Formal measurement requires an explicit maintainer-selected idle window')
                expected=json.loads(checked(config['packageManifest']).read_bytes())
                package=Path(config['packageRoot'])
                require(tree_identity(package)==expected,'Fixed performance package identity differs')
                built=json.loads(checked(config['buildReceipt']).read_bytes())
                require(built['passed'] and built['package']==expected and built['packageAfter']==expected,'No successful fixed-package build receipt')
                result['package']=freeze_package(package,output/'package')
                protocol=checked(config['protocol'])
                require(config['protocol']['sha256']=='325039d085d02ddf9f0b89b6b5d885c7423cbe73d058ae2725bb799763863d4f','Unapproved S08 protocol')
                raw=root/'SimulationTest/build'/('workflow-perf-'+uuid.uuid4().hex)
                receipt=step('performance-command',[plan['java'],'-Xmx2g','-cp',str(output/'package/lib/*'),
                    'com.rustedwarfare.reforge.testing.perf.WholeChainPerfMain','--repo-root',str(root),
                    '--protocol',str(protocol),'--protocol-sha',config['protocol']['sha256'],'--output',str(raw),'--mode',mode],root,
                    timeout=3600 if mode=='measure' else 600)
                require(receipt['passed'],'Performance executor failed; preserve partial raw output')
                completion=json.loads((raw/'completion.json').read_bytes())
                require(completion['complete'] and completion['mode']==mode and completion['batches']==(576 if mode=='measure' else 37),'Incomplete performance coverage')
                result['rawSource']=str(raw);result['rawFiles']=freeze_package(raw,output/'perf-raw')
                report=step('performance-recompute',[sys.executable,'-B',str(root/'SimulationTest/tools/perf_report.py'),
                    str(output/'perf-raw'),str(output/'recomputed.json')],root)
                require(report['passed'],'Raw performance recomputation failed')
                require(tree_identity(output/'package')==result['package'],'Performance runtime drift')
                result['packageAfter']=tree_identity(output/'package')
                result['performance']=dict(mode=mode,batches=completion['batches'],finalPerformanceVerdict='not-evaluated',
                    qualificationOnly=mode=='qualify',recomputed=reference(output/'recomputed.json'))
                result['targets']['core-pc-headless'].update(status='passed',reason='explicit performance '+mode+'; numeric acceptance not evaluated')
            if 'core-pc-headless' in plan['targets'] and profile!='performance':
                stages = [('engine', 'Engine', [':core:test', ':client:test', ':pc:test', ':pc:installDist']),
                          ('simulation', 'SimulationTest', [':test', ':installDist'])]
                if profile == 'quick':
                    stages[0] = ('engine', 'Engine', [':core:test', '--tests', '*content.*', '--tests', '*RevisedMovementTest',
                                                     '--tests', '*ProportionalMovementTest', ':pc:installDist'])
                    stages[1] = ('simulation', 'SimulationTest', [':test', '--tests', '*DevelopmentKnowledgeSuiteTest', ':installDist'])
                for name, project, tasks in stages:
                    attempt = output/name
                    attempt.mkdir()
                    # Per-attempt task paths are allocated before Gradle configures.
                    command = gradle_command(plan, project, tasks, attempt, clean)
                    receipt = step(name+'-command', command, root/project)
                    required = [':core:test'] if name == 'engine' and profile == 'quick' else [':core:test',':client:test',':pc:test'] if name == 'engine' else [':test']
                    evidence = test_evidence(attempt/'tasks', required)
                    receipt['testEvidence'] = evidence
                    save_json(attempt/'test-evidence.json', evidence)
                    execution_file = attempt/'tasks/task-executions.json'
                    executions = json.loads(execution_file.read_text(encoding='utf-8')) if execution_file.is_file() else []
                    producer=':pc:installDist' if name=='engine' else ':installDist'
                    completed_producer=any(r['task']==producer and r['executed'] and not r['failure'] and
                        (not r['skipped'] or r['upToDate']) for r in executions)
                    if receipt.get('timedOut') or receipt['preservationErrors'] or not completed_producer:
                        raise ValueError(f'{name} producer/termination receipt incomplete; stop package chain')
                    infrastructure_failure = any(r['failure'] and r['task'] not in required for r in executions)
                    unexpected = [e for r in evidence['tasks'] for e in r.get('failuresDetail',[]) if not any(
                        marker in e['type'] for marker in ('AssertionError','AssertionFailedError','ComparisonFailure'))]
                    if not receipt['passed'] or evidence['status'] != 'passed':
                        actual_assertions=any(r.get('failuresDetail') for r in evidence['tasks'])
                        if executions and actual_assertions and not infrastructure_failure and not unexpected and evidence['tasks'] and all(r.get('endedMillis') for r in evidence['tasks']):
                            result['firstError'] = result['firstError'] or {'kind': 'behavior-failure', 'stage': name}
                        else:
                            raise ValueError(f'{name} build/test failed; downstream package/smoke not executed')
                config = json.loads((output/'simulation/tasks/effective-config.json').read_text(encoding='utf-8'))
                dist = Path(config['buildDirectories'][':'])/'install/simulation-test'
                frozen = output/'package'
                result['package'] = freeze_package(dist,frozen)
                save_json(output/'package-manifest.json', result['package'])
                engine_config=json.loads((output/'engine/tasks/effective-config.json').read_text(encoding='utf-8'))
                result['pcPackage']=freeze_package(Path(engine_config['buildDirectories'][':pc'])/'install/pc',output/'pc-package')
                save_json(output/'pc-package-manifest.json',result['pcPackage'])
                jobs = []
                for name, suite in [('host', 'P002-knowledge-host.development.center.v2.json'),
                                    ('automatic', 'P002-automatic-vision.development.center.v2.json')]:
                    jobs.append(dict(name='smoke-'+name, argv=[plan['java'], '-cp', str(frozen/'lib/*'),
                        'com.rustedwarfare.reforge.testing.p002.P002KnowledgeSuiteMainKt', '--repo-root', str(root),
                        '--suite', 'TestLab/suites/'+suite, '--output', str(output/('behavior-'+name))],
                        cwd=root, workers=1, resources=[], env=env))
                if profile=='full':
                    topic='SimulationTest/build/workflow-p001-'+uuid.uuid4().hex
                    result['p001ArchiveRoot']=str(root/topic)
                    jobs.append(dict(name='smoke-p001',argv=[plan['java'],'-cp',str(frozen/'lib/*'),
                        'com.rustedwarfare.reforge.testing.p001.P001SuiteMainKt','--repo-root',str(root),
                        '--suite','TestLab/suites/P001-self-behavior.natural.v2.json','--output',topic],
                        cwd=root,workers=1,resources=[],env=env))
                for job, receipt in zip(jobs, run_jobs(jobs, output, workers=4)):
                    result['stages'].append({'name': job['name'], **receipt, 'suiteOutcome':suite_cli_outcome(receipt)})
                    if not receipt['passed']:
                        result['firstError'] = result['firstError'] or receipt['firstError']
                verify(plan['inputs'], root)
                if source_identity(root) != before:
                    raise ValueError('Source drift during fixed-package smoke')
                if tree_identity(frozen)!=result['package'] or tree_identity(output/'pc-package')!=result['pcPackage']:
                    raise ValueError('Fixed runtime bytes drifted during smoke')
                result['packageAfter']=tree_identity(frozen)
                result['pcPackageAfter']=tree_identity(output/'pc-package')
                outcomes=[s['suiteOutcome'] for s in result['stages'] if 'suiteOutcome' in s]
                priority=('execution-error','blocked','evidence-insufficient','failed','passed')
                status=next(s for s in priority if any(r['status']==s for r in outcomes))
                if status=='passed' and result['firstError']:status='failed'
                result['targets']['core-pc-headless'].update(
                    status=status, suiteOutcomes=outcomes,reason='fresh tasks and fixed-package behavior executed')
            if 'core-pc-ui' in plan['targets']:
                from workflow_windows import run_windows
                windows_result=run_windows(plan,plan['windows'],output/'core-pc-ui')
                result['targets']['core-pc-ui'].update(status='passed' if windows_result['passed'] else 'failed',
                    reason='actual own-window input and logs; raw receipt: core-pc-ui/result.json')
                result['stages'].append(dict(name='core-pc-ui',receipt=str(output/'core-pc-ui/result.json')))
                if not windows_result['passed']:
                    result['firstError']=result['firstError'] or windows_result['firstError'] or dict(kind='window-postcheck',errors=windows_result['postErrors'])
                verify(plan['inputs'],root)
                if source_identity(root)!=before:raise ValueError('Source drift during window adapter')
            if any(t in plan['targets'] for t in ('core-mumu-art','core-mumu-ui','original-mumu')):
                from workflow_device import run_device,reference
                config=dict(plan['device'])
                for target in ('core-mumu-art','core-mumu-ui','original-mumu'):
                    if target not in plan['targets']:continue
                    device_result=run_device(plan,config,output/target,target)
                    result['targets'][target].update(status='passed' if device_result['passed'] else 'failed',
                        reason='actual current-instance instrumentation; raw receipt: '+target+'/result.json')
                    result['stages'].append(dict(name=target,result=reference(output/target/'result.json')))
                    if not device_result['passed']:
                        result['firstError']=result['firstError'] or device_result['firstError'] or dict(kind='device-postcheck',errors=device_result['postErrors'])
                    if not device_result['dataProtected'] or device_result['postErrors']:
                        raise ValueError('Device data/resource protection unresolved; affected dependent targets stopped')
                    config['baseline']=reference(output/target/'result.json')
                    result['nextDeviceBaseline']=config['baseline']
                    verify(plan['inputs'],root)
                    if source_identity(root)!=before:raise ValueError('Source drift during device adapter')
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        prior = next((s['firstError'] for s in result['stages'] if s.get('firstError')), None)
        result['firstError'] = result['firstError'] or prior or {'kind': 'precondition-or-execution', 'message': str(error)}
        result['failureContext'] = str(error)
        for target in plan['targets']:
            if result['targets'][target]['status'] == 'not-executed':
                result['targets'][target].update(status='blocked', reason=str(error))
    finally:
        try:
            result['sourceAfter']=source_identity(root)
            result['toolIdentityAfter']={name:{'path':row['path'],'sha256':sha(row['path'])} for name,row in tool_identity.items()}
            if result['sourceAfter']!=before or result['toolIdentityAfter']!=tool_identity:
                result['firstError']=result['firstError'] or dict(kind='source-or-tool-drift',message='Final source/tool identity differs')
        except OSError as error:
            result['preservationErrors'].append(str(error))
            result['firstError']=result['firstError'] or dict(kind='final-identity-read',message=str(error))
        result['endedUnix'] = time.time()
        result['passed'] = not result['firstError'] and all(result['targets'][t]['status'] == ('prepared' if prepare_only else 'passed') for t in plan['targets'])
        result['summary']=target_summary(result['targets'])
        try:
            if result.get('nextDeviceBaseline') and result['passed']:
                next_plan=dict(plan,device=dict(plan['device'],baseline=result['nextDeviceBaseline']))
                save_json(output/'next-plan.json',next_plan)
            result['artifactIndex']=evidence_index(output)
            if result.get('p001ArchiveRoot'):
                result['externalArtifactIndices']={result['p001ArchiveRoot']:tree_identity(Path(result['p001ArchiveRoot']))}
            lines = ['# Workflow result', '', f"Profile: {profile}; passed: {result['passed']}", '',
                     '| Target | Status | Reason |', '|---|---|---|']
            lines += [f"| {t} | {r['status']} | {r['reason']} |" for t, r in result['targets'].items()]
            lines += ['', 'Outcome counts: '+json.dumps(result['summary']), '', '| Suite stage | Outcome | Exit |', '|---|---|---|']
            lines += [f"| {s['name']} | {s['suiteOutcome']['kind']} | {s['suiteOutcome']['exitCode']} |" for s in result['stages'] if 'suiteOutcome' in s]
            lines += ['', 'Raw commands/logs: one directory per stage.', 'Source, input and package identities: result.json / package-manifest.json.']
            with (output/'report.md').open('x',encoding='utf-8') as stream:stream.write('\n'.join(lines)+'\n')
        except OSError as error:
            result['preservationErrors'].append(str(error)); result['passed'] = False
            result['firstError'] = result['firstError'] or {'kind': 'receipt-write', 'message': str(error)}
        preserve_result(output/'result.json',result)
    return result


def main():
    if len(sys.argv)>1 and sys.argv[1].startswith('scenario-'):
        from workflow_scenarios import main as scenario_main
        return scenario_main(sys.argv[1:])
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('operation', choices=['prepare', 'run', 'reuse', 'device-inspect', 'collect','launch'])
    parser.add_argument('--plan', required=True)
    parser.add_argument('--output', help='New batch; omitted generates a unique name in the registered evidence root')
    parser.add_argument('--target',action='append',choices=sorted(SUPPORT),help='Select one or more existing target adapters')
    parser.add_argument('--profile', choices=['quick', 'full', 'performance'], default='quick')
    parser.add_argument('--clean', action='store_true', help='Use fresh build trees; preserve all old outputs')
    args = parser.parse_args()
    try:
        plan = read_plan(args.plan)
        if args.target:plan=dict(plan,targets=args.target)
        if not args.output:
            parent=Path(plan.get('evidenceRoot',str(Path(plan['root'])/'SimulationTest/build')))
            args.output=str(parent/('workflow-'+args.operation+'-'+uuid.uuid4().hex+('.json' if args.operation=='reuse' else '')))
        args.output=str(cli_output_domain(plan,args.output))
        if args.operation in ('run','collect','launch','prepare'):
            result = run_plan(plan, args.output, args.profile, args.clean,prepare_only=args.operation=='prepare')
            print(json.dumps({'passed': result['passed'], 'prepareOnly':result['prepareOnly'],'sourceCommit':result['sourceCommit'],'firstError': result['firstError'], 'output': args.output}))
            return 0 if result['passed'] else 4
        if args.operation=='device-inspect':
            for guard_root in {Path(plan['root']),Path(plan['evidenceRoot']).parents[5] if plan.get('evidenceRoot') else Path(plan['root'])}:
                guard=subprocess.run([sys.executable,'-B',str(guard_root/'Decompile/tools/workspace_layout.py')],cwd=guard_root,capture_output=True,timeout=30,shell=False)
                if guard.returncode:raise ValueError('Layout refused before device inspect output')
            from workflow_device import run_device
            value=run_device(plan,plan['device'],args.output,'device-inspect')
            print(json.dumps({'passed':value['passed'],'firstError':value['firstError'],'postErrors':value['postErrors']}))
            return 0 if value['passed'] else 4
        output = output_domain(args.output,plan['root'],plan.get('evidenceRoot'))
        if output.exists():
            raise ValueError('Output conflict')
        for guard_root in {Path(plan['root']),Path(plan['evidenceRoot']).parents[5] if plan.get('evidenceRoot') else Path(plan['root'])}:
            guard=subprocess.run([sys.executable,'-B',str(guard_root/'Decompile/tools/workspace_layout.py')],cwd=guard_root,capture_output=True,timeout=30,shell=False)
            if guard.returncode:raise ValueError('Layout refused before prepare/reuse output')
        if args.operation == 'prepare':
            value = prepare(plan['inputs'], plan['inputSource'], plan['root'])
        else:
            from workflow_reuse import explain_reuse
            value=explain_reuse(plan,plan['reuseFrom'],args.profile)
        save_json(output, value)
        print(json.dumps(value, ensure_ascii=True))
        return 0
    except (OSError, ValueError, KeyError) as error:
        print(f'{type(error).__name__}: {error}', file=sys.stderr)
        return 64


if __name__ == '__main__':
    raise SystemExit(main())
