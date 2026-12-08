"""Shared client-intent judgments for session and real Windows input evidence."""
import argparse
from array import array as _uint_array
from collections import OrderedDict
import hashlib
import json
import math
import os
import re
from contextlib import ExitStack
from fnmatch import fnmatch
from pathlib import Path
import shutil
import subprocess
import struct
import sys
import time
import tempfile
import xml.etree.ElementTree as ET
import zlib
import spider_platform
from platform_scenario_contracts import *
from platform_scenario_history_checks import *
from platform_scenario_unit_history import *
from platform_scenario_history_compare import *
from platform_scenario_archive import (
    JsonlRecordSequence,
    _check_diagnostic_newline,
    _streams_equal,
    compare_archive,
    compare_archive_locked,
    iter_jsonl_records,
    read,
    read_document,
    save,
    session_anchors,
    sha,
    tree,
    tree_paths,
    verify_frozen_transport,
    windows_geometry,
)

def run_session(scenario, contract, distribution, output, java='java', timeout=60, *,
                read_only_inputs=False, session_runner=None,
                precomputed_package_files=None, precomputed_comparator_sha256=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        return run_session_locked(
            scenario, contract, distribution, output, java, timeout,
            read_only_inputs=read_only_inputs, session_runner=session_runner,
            precomputed_package_files=precomputed_package_files,
            precomputed_comparator_sha256=precomputed_comparator_sha256,
        )


def run_session_locked(scenario, contract, distribution, output, java, timeout, *,
                       read_only_inputs=False, session_runner=None,
                       precomputed_package_files=None, precomputed_comparator_sha256=None):
    scenario, contract, distribution, output = map(lambda p: Path(p).resolve(), (scenario, contract, distribution, output))
    plan = read(scenario)
    inputs = (scenario.parent / plan['inputs']).resolve()
    expected_inputs = tree(inputs)
    jars = sorted((distribution / 'lib').glob('*.jar'))
    if not jars or not expected_inputs or type(timeout) is not int or not 1 <= timeout <= 600:
        raise PlatformError('input-identity', 'Installed adapter, bounded deadline, and input files are required', 1)
    output.mkdir()
    started = time.time()
    result = dict(exitCode=3, status='incomplete', backend='session', startedUnix=started,
                  execution=dict(status='not-run', exitCode=None),
                  consumption=dict(status='not-run'), sealing=dict(status='pending'))
    try:
        shutil.copyfile(scenario, output/'scenario.json')
        shutil.copyfile(contract, output/'contract.json')
        if read_only_inputs:
            if tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = inputs
            manifest_extra = dict(readOnlyInputRoot=str(inputs))
        else:
            shutil.copytree(inputs, output/'inputSnapshot')
            if tree(output/'inputSnapshot') != expected_inputs or tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = output/'inputSnapshot'
            manifest_extra = {}
        # A single wildcard avoids the expanded JAR list and native-encoding
        # argument files. Windows receives the path through CreateProcessW;
        # Java needs the extended prefix for installs beyond MAX_PATH. Keep
        # the working directory short because CreateProcess rejects deep CWDs.
        classpath=str(distribution/'lib'/'*')
        if os.name=='nt':classpath='\\\\?\\'+classpath
        command_cwd=Path(tempfile.gettempdir()).resolve()
        command = [java, '-Xmx512m', '-cp', classpath,
                   'com.rustedwarfare.reforge.testing.PlatformSessionRunnerKt',
                   str(runner_input_root), str(output/'scenario.json'), str(output/'session'), str(timeout)]
        pkg_files = (precomputed_package_files if precomputed_package_files is not None
                     else [dict(path=p.name, sha256=sha(p)) for p in jars])
        comp_sha = (precomputed_comparator_sha256 if precomputed_comparator_sha256 is not None
                    else sha(__file__))
        save(output/'manifest.json', dict(backend='session', command=command, commandCwd=str(command_cwd), timeoutSeconds=timeout,
            scenarioSha256=sha(output/'scenario.json'), contractSha256=sha(output/'contract.json'),
            inputFiles=expected_inputs, packageFiles=pkg_files,
            comparatorSha256=comp_sha, **manifest_extra))
        result['execution'] = dict(status='running', exitCode=None, startedUnix=time.time())
        stdout_path = output/'stdout.log'
        stderr_path = output/'stderr.log'
        if session_runner is not None:
            try:
                exec_rc = session_runner(
                    runner_input_root, output/'scenario.json', output/'session', timeout,
                    stdout_path, stderr_path,
                )
            finally:
                for log_file in (stdout_path, stderr_path):
                    if not log_file.exists():
                        log_file.write_bytes(b'')
        else:
            with stdout_path.open('xb') as stdout, stderr_path.open('xb') as stderr:
                process = subprocess.run(command, cwd=command_cwd, stdout=stdout, stderr=stderr, timeout=timeout, shell=False)
            exec_rc = process.returncode
        result['execution'].update(status='passed' if exec_rc == 0 else 'failed',
                                   exitCode=exec_rc, endedUnix=time.time())
        save(output/'execution.json', result['execution'])
        if exec_rc != 0:
            raise PlatformError('adapter-process', 'Session adapter failed: '+str(exec_rc))
        post_inputs = None
        if read_only_inputs:
            post_inputs = tree(inputs)
            if post_inputs != expected_inputs:
                raise PlatformError('input-identity', 'Read-only inputs changed during session execution')
        save(output/'intents.json', session_anchors(iter_jsonl_records(output/'session/client-diagnostic.jsonl')))
        save(output/'archive.json', dict(complete=True, backend='session', files=tree(output)))
        result['sealing'] = dict(status='sealed-complete')
        result['consumption'] = dict(status='running')
        result.update(compare_archive_locked(output, verified_input_files=post_inputs))
        result['consumption'] = dict(status='passed', exitCode=result['exitCode'])
    except PlatformError as error:
        if result['consumption']['status'] == 'running':
            result['consumption'] = dict(status='failed', exitCode=error.exit_code, category=error.category)
        result.update(exitCode=error.exit_code, status='failed' if error.exit_code == 2 else 'incomplete',
                      category=error.category, message=str(error))
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        result.update(category='adapter-exception', message=str(error))
        if result['execution']['status'] == 'running':
            result['execution'].update(status='timed-out' if isinstance(error, subprocess.TimeoutExpired)
                                       else 'failed', endedUnix=time.time())
        if result['consumption']['status'] == 'running':
            result['consumption'] = dict(status='incomplete', error=str(error))
    if result['execution']['status'] == 'running':
        result['execution'].update(status='failed', endedUnix=time.time())
    # Failure is evidence too. A partial archive cannot claim collection or
    # consumption success, but keeps its independent process/sealing receipts.
    try:
        if not (output/'execution.json').exists():
            save(output/'execution.json', result['execution'])
        if not (output/'archive.json').exists():
            save(output/'archive.json', dict(complete=False, backend='session', files=tree(output)))
            result['sealing'] = dict(status='preserved-incomplete')
    except OSError as error:
        result['sealing'] = dict(status='failed', error=str(error))
    result['endedUnix'] = time.time()
    save(output/'result.json', result)
    return result


def prepare_session_workspace(scenario, contract, distribution, output, java='java', timeout=60, *,
                              read_only_inputs=True, precomputed_package_files=None,
                              precomputed_comparator_sha256=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        scenario, contract, distribution, output = map(lambda p: Path(p).resolve(), (scenario, contract, distribution, output))
        plan = read(scenario)
        inputs = (scenario.parent / plan['inputs']).resolve()
        expected_inputs = tree(inputs)
        jars = sorted((distribution / 'lib').glob('*.jar'))
        if not jars or not expected_inputs or type(timeout) is not int or not 1 <= timeout <= 600:
            raise PlatformError('input-identity', 'Installed adapter, bounded deadline, and input files are required', 1)
        output.mkdir()
        started = time.time()
        shutil.copyfile(scenario, output/'scenario.json')
        shutil.copyfile(contract, output/'contract.json')
        if read_only_inputs:
            if tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = inputs
            manifest_extra = dict(readOnlyInputRoot=str(inputs))
        else:
            shutil.copytree(inputs, output/'inputSnapshot')
            if tree(output/'inputSnapshot') != expected_inputs or tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = output/'inputSnapshot'
            manifest_extra = {}
        classpath = str(distribution/'lib'/'*')
        if os.name == 'nt':
            classpath = '\\\\?\\' + classpath
        command_cwd = Path(tempfile.gettempdir()).resolve()
        command = [java, '-Xmx512m', '-cp', classpath,
                   'com.rustedwarfare.reforge.testing.PlatformSessionRunnerKt',
                   str(runner_input_root), str(output/'scenario.json'), str(output/'session'), str(timeout)]
        pkg_files = (precomputed_package_files if precomputed_package_files is not None
                     else [dict(path=p.name, sha256=sha(p)) for p in jars])
        comp_sha = (precomputed_comparator_sha256 if precomputed_comparator_sha256 is not None
                    else sha(__file__))
        save(output/'manifest.json', dict(
            backend='session', command=command, commandCwd=str(command_cwd), timeoutSeconds=timeout,
            scenarioSha256=sha(output/'scenario.json'), contractSha256=sha(output/'contract.json'),
            inputFiles=expected_inputs, packageFiles=pkg_files,
            comparatorSha256=comp_sha, **manifest_extra,
        ))
        return dict(
            output=str(output),
            inputs=str(inputs),
            runnerInputRoot=str(runner_input_root),
            scenarioJson=str(output/'scenario.json'),
            sessionDir=str(output/'session'),
            expectedInputs=expected_inputs,
            readOnlyInputs=read_only_inputs,
            startedUnix=started,
            timeoutSeconds=timeout,
        )


def finalize_session_workspace(ctx, exec_started_unix, exec_ended_unix, exec_rc, *, timed_out=False):
    from evidence_compact import archive_lock
    output = Path(ctx['output']).resolve()
    inputs = Path(ctx['inputs']).resolve()
    expected_inputs = ctx['expectedInputs']
    read_only_inputs = bool(ctx['readOnlyInputs'])
    with archive_lock(output):
        result = dict(
            exitCode=3, status='incomplete', backend='session', startedUnix=ctx['startedUnix'],
            execution=dict(
                status='timed-out' if timed_out else ('passed' if exec_rc == 0 else 'failed'),
                exitCode=None if timed_out else exec_rc,
                startedUnix=exec_started_unix,
                endedUnix=exec_ended_unix,
            ),
            consumption=dict(status='not-run'), sealing=dict(status='pending'),
        )
        try:
            for log_file in (output/'stdout.log', output/'stderr.log'):
                if not log_file.exists():
                    log_file.write_bytes(b'')
            save(output/'execution.json', result['execution'])
            if timed_out or exec_rc != 0:
                raise PlatformError('adapter-process', 'Session adapter failed: '+str(exec_rc))
            post_inputs = None
            if read_only_inputs:
                post_inputs = tree(inputs)
                if post_inputs != expected_inputs:
                    raise PlatformError('input-identity', 'Read-only inputs changed during session execution')
            save(output/'intents.json', session_anchors(iter_jsonl_records(output/'session/client-diagnostic.jsonl')))
            save(output/'archive.json', dict(complete=True, backend='session', files=tree(output)))
            result['sealing'] = dict(status='sealed-complete')
            result['consumption'] = dict(status='running')
            result.update(compare_archive_locked(output, verified_input_files=post_inputs))
            result['consumption'] = dict(status='passed', exitCode=result['exitCode'])
        except PlatformError as error:
            if result['consumption']['status'] == 'running':
                result['consumption'] = dict(status='failed', exitCode=error.exit_code, category=error.category)
            result.update(exitCode=error.exit_code, status='failed' if error.exit_code == 2 else 'incomplete',
                          category=error.category, message=str(error))
        except (OSError, ValueError, KeyError, TypeError) as error:
            result.update(category='adapter-exception', message=str(error))
            if result['consumption']['status'] == 'running':
                result['consumption'] = dict(status='incomplete', error=str(error))
        try:
            if not (output/'execution.json').exists():
                save(output/'execution.json', result['execution'])
            if not (output/'archive.json').exists():
                save(output/'archive.json', dict(complete=False, backend='session', files=tree(output)))
                result['sealing'] = dict(status='preserved-incomplete')
        except OSError as error:
            result['sealing'] = dict(status='failed', error=str(error))
        result['endedUnix'] = time.time()
        save(output/'result.json', result)
        return result


def _serve_session_eval_worker():
    for raw_line in sys.stdin:
        stripped = raw_line.strip()
        if not stripped:
            continue
        req = json.loads(stripped)
        req_id = req.get('id', '')
        try:
            res = finalize_session_workspace(
                req['ctx'],
                req['execStartedUnix'],
                req['execEndedUnix'],
                req['execRc'],
                timed_out=bool(req.get('timedOut', False)),
            )
            payload = dict(id=req_id, ok=True, result=res)
        except Exception as error:
            payload = dict(id=req_id, ok=False, error=f'{type(error).__name__}: {error}')
        sys.stdout.write(json.dumps(payload, ensure_ascii=True, allow_nan=False) + '\n')
        sys.stdout.flush()
    return 0


def main(argv=None):
    effective_argv = sys.argv[1:] if argv is None else list(argv)
    if effective_argv == ['--session-eval-worker']:
        return _serve_session_eval_worker()
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    session = commands.add_parser('session')
    for option in ('scenario', 'contract', 'distribution', 'output'):
        session.add_argument('--'+option, required=True, type=Path)
    session.add_argument('--compact-evidence-root', type=Path)
    session.add_argument('--java', default='java')
    session.add_argument('--timeout', type=int, default=60)
    session.add_argument('--read-only-inputs', action='store_true')
    windows = commands.add_parser('windows')
    for option in ('scenario', 'contract', 'distribution', 'output'):
        windows.add_argument('--'+option, required=True, type=Path)
    windows.add_argument('--compact-evidence-root', type=Path)
    windows.add_argument('--java', default='java')
    windows.add_argument('--size', choices=['1200x800', '960x640'], required=True)
    windows.add_argument('--rate-profile', choices=['normal','segmented'], default='normal')
    compare = commands.add_parser('compare')
    compare.add_argument('--run', required=True, type=Path)
    compare.add_argument('--scenario', type=Path)
    compare.add_argument('--contract', type=Path)
    compare.add_argument('--started-after', type=float)
    args = parser.parse_args(argv)
    try:
        compact_root = getattr(args, 'compact_evidence_root', None)
        if compact_root is not None:
            from evidence_compact import compact_batch, designated_batch, ordinary_path, ticket_root
            ticket = ticket_root(compact_root)
            batch = ordinary_path(args.output.absolute()).resolve()
            if designated_batch(ticket, batch.name) != batch:
                raise ValueError('Compaction output must be a batch directly inside the designated ticket')
        if args.command == 'session':
            result = run_session(args.scenario, args.contract, args.distribution, args.output, args.java, args.timeout,
                                 read_only_inputs=args.read_only_inputs)
        elif args.command == 'windows':
            from platform_windows import run_windows
            result = run_windows(args.scenario, args.contract, args.distribution, args.output,
                                 tuple(map(int, args.size.split('x'))), args.java, args.rate_profile)
        else:
            result = compare_archive(args.run, args.scenario, args.contract, args.started_after)
        if compact_root is not None and (batch / 'archive.json').is_file():
            try:
                if read(batch / 'archive.json').get('complete') is True:
                    result['compaction'] = compact_batch(ticket, batch)
            except (OSError, EOFError, ValueError, KeyError, TypeError, zlib.error) as error:
                result['compaction'] = dict(status='failed', message=str(error))
    except PlatformError as error:
        result = dict(exitCode=error.exit_code, category=error.category, message=str(error))
    except (OSError, ValueError, KeyError, TypeError) as error:
        result = dict(exitCode=3, category='evidence-exception', message=str(error))
    print(json.dumps(result, ensure_ascii=True, allow_nan=False))
    return result['exitCode']


if __name__ == '__main__':
    sys.exit(main())
