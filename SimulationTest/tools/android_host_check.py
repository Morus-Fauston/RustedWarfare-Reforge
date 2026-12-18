"""Run existing Android pure-JDK harnesses; no SDK, APK, instrumentation or device claim."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

from platform_scenario import save, sha, tree

FUNCTIONAL = [
    'SandboxExploreOracleTest', 'SandboxFunctionalEntryTest', 'SandboxFunctionalOracleTest',
    'SandboxKnowledgeEncodingTest', 'SandboxNormalCompletionOracleTest', 'SandboxPauseOracleTest',
    'SandboxRecoveryOracleTest', 'SandboxRecreateOracleTest', 'SandboxUiCallTest',
    'SandboxVisibilityOracleTest', 'SandboxVisibilityRouteTest',
]
STORAGE = ['SandboxAssetFilesTest', 'metadata.MetadataProbeHostTest',
           'ownruns.OwnRunsProbeHostTest', 'ownruns.OwnRunsDirectedAbsenceHostTest']


def run(distribution, fixture, output, kind='all', java='java', javac='javac'):
    root = Path(__file__).resolve().parents[2]/'Engine/android/build/test-tmp/androidHostCheck'
    if root.resolve() != root:
        raise ValueError('Redirected host verification directory')
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root) as scratch:
        return _run(distribution, fixture, output, kind, java, javac, Path(scratch))


def _run(distribution, fixture, output, kind, java, javac, scratch):
    operation_started = time.monotonic()
    repo = Path(__file__).resolve().parents[2]
    distribution, fixture, output = (Path(p).resolve() for p in (distribution, fixture, output))
    source_root = repo/'Engine/android/src'
    source_before = tree(source_root)
    jars = sorted((distribution/'lib').glob('*.jar'))
    if not jars or not fixture.is_dir():
        raise ValueError('Installed shared JVM package and fixed P002 input root required')
    package_before = tree(distribution)
    output.mkdir()
    classes = Path(tempfile.mkdtemp(dir=scratch, prefix='reforge-android-host-'))
    shutil.copytree(fixture, output/'inputSnapshot')
    result = dict(status='execution-failed', backend='android-host-jvm', device=False,
                  classes=str(classes), commands=[], startedUnix=time.time(), source=source_before,
                  package=package_before, inputs=tree(output/'inputSnapshot'))
    def command(name, arguments):
        begin = time.monotonic()
        record = dict(name=name, argv=list(map(str, arguments)), phase='build' if name=='compile' else 'harness',
                      timeoutSeconds=180, exitCode=None, outcome='log-io-failed',
                      processAttempted=False, processStarted=False, timedOut=False)
        try:
            with (output/(name+'.stdout.log')).open('xb') as stdout, (output/(name+'.stderr.log')).open('xb') as stderr:
                record.update(outcome='process-call-failed', processAttempted=True, processStarted=None)
                process = subprocess.run(record['argv'], cwd=repo, stdout=stdout, stderr=stderr, timeout=180,
                                         env=dict(os.environ, TEMP=str(scratch), TMP=str(scratch), TMPDIR=str(scratch)))
                record.update(exitCode=process.returncode, processStarted=True,
                              outcome='passed' if process.returncode==0 else 'failed-exit')
        except subprocess.TimeoutExpired as error:
            record.update(outcome='timed-out', processStarted=True, timedOut=True, error=str(error))
            raise
        except OSError as error:
            if record['processStarted'] is True:
                record['outcome'] = 'log-io-failed'
            record['error'] = str(error)
            raise
        finally:
            record['elapsedSeconds'] = time.monotonic()-begin
            result['commands'].append(record)
        if record['exitCode']:
            raise RuntimeError(name+': exit '+str(record['exitCode']))
    try:
        selected = (FUNCTIONAL if kind in ('all', 'functional') else []) + (STORAGE if kind in ('all', 'storage') else [])
        sources = []
        for name in selected:
            category = 'hostTest' if name in FUNCTIONAL else 'test'
            sources.append(source_root/category/'java/com/rustedwarfare/reforge/android'/Path(name.replace('.', '/')+'.java'))
        classpath = os.pathsep.join(map(str, jars))
        sourcepath = os.pathsep.join(str(source_root/p/'java') for p in ['main', 'androidTest', 'hostTest', 'test'])
        command('compile', [javac, '-J-Djava.io.tmpdir='+str(scratch), '--release', '17', '-encoding', 'UTF-8', '-cp', classpath,
                            '-sourcepath', sourcepath, '-d', classes, *sources])
        runtime = os.pathsep.join([str(classes), classpath])
        def harness(name, args=(), properties=(), suffix=''):
            command(name.replace('.', '-')+suffix, [java, '-Djava.io.tmpdir='+str(scratch), '-Xmx512m', *properties,
                '-Dp002.inputs.dir='+str(output/'inputSnapshot'), '-cp', runtime,
                'com.rustedwarfare.reforge.android.'+name, *args])
        if kind in ('all', 'functional'):
            for name in FUNCTIONAL:
                if name in ('SandboxVisibilityOracleTest', 'SandboxVisibilityRouteTest'):
                    continue
                if name == 'SandboxExploreOracleTest':
                    (output/'explore').mkdir()
                    arguments = [str(output/'explore')]
                elif name == 'SandboxFunctionalEntryTest':
                    arguments = ['all']
                elif name == 'SandboxKnowledgeEncodingTest':
                    arguments = ['unit']
                else:
                    arguments = []
                harness(name, arguments)
            (output/'capacity').mkdir()
            harness('SandboxKnowledgeEncodingTest', ['capacity', str(output/'capacity')], suffix='-capacity')
            (output/'visibility').mkdir()
            harness('SandboxVisibilityRouteTest', [str(output/'visibility')])
            harness('SandboxVisibilityOracleTest', [str(output/'visibility'), 'all'])
        if kind in ('all', 'storage'):
            harness('SandboxAssetFilesTest', [tempfile.mkdtemp(dir=scratch, prefix='reforge-assets-host-')])
            harness('metadata.MetadataProbeHostTest', ['all'])
            harness('ownruns.OwnRunsProbeHostTest', ['all'],
                    ['-Downruns.fixtureDir='+tempfile.mkdtemp(dir=scratch, prefix='reforge-ownruns-host-')])
            harness('ownruns.OwnRunsDirectedAbsenceHostTest', ['all'])
        if source_before != tree(source_root) or package_before != tree(distribution):
            raise RuntimeError('Source or fixed shared package changed during host verification')
        result['status'] = 'passed'
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        result['error'] = str(error)
    result['endedUnix'] = time.time()
    elapsed = time.monotonic()-operation_started
    build = sum(row['elapsedSeconds'] for row in result['commands'] if row['phase']=='build')
    harnesses = sum(row['elapsedSeconds'] for row in result['commands'] if row['phase']=='harness')
    result['toolCosts'] = dict(totalOperationSeconds=elapsed, buildCommandSeconds=build,
        harnessCommandSeconds=harnesses, outsideCommandsSeconds=max(0.0,elapsed-build-harnesses),
        processStartupSeconds=None, scenarioOnlySeconds=None, observationOnlySeconds=None,
        boundary='Operation entry through identity checks and cost formation; excludes final result write and stdout. Command time includes log IO and process waiting, including failed attempts.',
        limitation='Harness time includes JVM startup, scenario execution and assertions; existing harnesses provide no separate startup/scenario/observation markers. Timeout values are limits, not observed waits.')
    save(output/'result.json', result)
    print(json.dumps(dict(status=result['status'], device=False, commands=len(result['commands']), error=result.get('error'))))
    return 0 if result['status'] == 'passed' else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ('distribution', 'fixture', 'output'):
        parser.add_argument('--'+option, type=Path, required=True)
    parser.add_argument('--kind', choices=['all', 'functional', 'storage'], default='all')
    args = parser.parse_args()
    return run(args.distribution, args.fixture, args.output, args.kind)


if __name__ == '__main__':
    raise SystemExit(main())
