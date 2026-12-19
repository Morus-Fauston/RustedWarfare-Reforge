"""Fixed consumer qualifications and scenario archives for the shared workflow."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import os
import shutil
import subprocess
import tempfile

from platform_scenario import compare_run, session_anchors, tree, PlatformError
from workflow import execute_step, resources

ROOT=Path(__file__).resolve().parents[2]


def source_store_root(run):
    """Share across batches of one evidence ticket; portable runs use their parent."""
    run=Path(run)
    for parent in run.parents:
        if parent.parent.name=='evidence' and re.fullmatch(r'(ENG|TEST)-P[0-9]{3}-[0-9]{3}',parent.name):
            return parent/'source-snapshots'
    return run.parent/'source-snapshots'


def save(path,value):
    with Path(path).open('x',encoding='utf8') as stream:
        json.dump(value,stream,ensure_ascii=True,indent=2);stream.write('\n')


def scenario_output(path):
    path=Path(path).resolve()
    if path.exists():raise ValueError('Scenario output must be a new batch')
    if path.is_relative_to(ROOT):
        if any(path.is_relative_to(ROOT/p) and path!=ROOT/p for p in ('Engine/build','SimulationTest/build')):
            return path
        base=ROOT/'.scratch/开发票据'
        if path.is_relative_to(base):
            parts=path.relative_to(base).parts
            if ('evidence' in parts and len(parts)>parts.index('evidence')+2 and
                    re.fullmatch(r'(ENG|TEST)-P[0-9]{3}-[0-9]{3}',parts[parts.index('evidence')+1])):
                return path
        raise ValueError('Scenario output cannot enter source or unrelated workspace directories')
    if not path.is_relative_to(Path(tempfile.gettempdir()).resolve()):
        raise ValueError('External scenario output must be in system Temp')
    return path


def verify_payload(run):
    run=Path(run).resolve(strict=True)
    payload=json.loads((run/'payload.json').read_text(encoding='utf8'))
    seal=json.loads((run/'seal.json').read_text(encoding='utf8'))
    if type(payload.get('schemaVersion')) is not int or type(payload.get('complete')) is not bool:
        raise ValueError('Invalid scenario archive version or completion type')
    if (payload.get('schemaVersion') not in (1,2) or payload.get('kind')!='scenario-archive-manifest' or
            digest(run/'payload.json')!=seal.get('payloadSha256')):
        raise ValueError('Missing or changed scenario payload identity')
    files=payload.get('files')
    if (not isinstance(files,list) or not files or any(not isinstance(f,dict) for f in files) or
            len({f['path'] for f in files})!=len(files)):
        raise ValueError('Invalid or duplicate scenario payload file set')
    for item in files:
        if digest(member(run,item['path']))!=item['sha256']:
            raise ValueError('Scenario payload bytes changed: '+item['path'])
    metadata=set()
    if (run/'restore.json').is_file():
        restored=json.loads((run/'restore.json').read_text(encoding='utf8'))
        if restored.get('payloadSha256')!=seal['payloadSha256']:
            raise ValueError('Restore mapping differs from original payload')
        for item in restored.get('metadata',[]):
            if item['path'] not in ('origin-result.json','origin-terminal.json') or digest(member(run,item['path']))!=item['sha256']:
                raise ValueError('Restored original metadata changed')
            metadata.add(item['path'])
    actual={f['path'] for f in tree(run)}-{'payload.json','seal.json','result.json','terminal.json','restore.json'}
    if actual!={f['path'] for f in files}|metadata:raise ValueError('Scenario payload closure changed')
    reference=run/'candidate/source-reference.json'
    if payload['schemaVersion']==2 and payload.get('complete') is True and not reference.is_file():
        raise ValueError('Complete source-reference archive requires its source reference')
    if reference.is_file():
        sys.path.insert(0,str(ROOT/'SimulationTest/ci'))
        from source_snapshots import SnapshotStore
        SnapshotStore(source_store_root(run)).verify(reference)
    return run,payload,seal


def restore_scenarios(run,output):
    with resources(['build:'+str(ROOT/'Engine'),'build:'+str(ROOT/'SimulationTest')]):
        return _restore_scenarios(run,output)


def _restore_scenarios(run,output):
    run,payload,seal=verify_payload(run)
    output=scenario_output(output)
    if output.is_relative_to(run):raise ValueError('Restore output must stay outside the captured run')
    reference=run/'candidate/source-reference.json'
    if reference.is_file():
        sys.path.insert(0,str(ROOT/'SimulationTest/ci'))
        from source_snapshots import SnapshotStore
        SnapshotStore(source_store_root(run)).copy_to(reference,source_store_root(output))
    output.mkdir(parents=True,exist_ok=False)
    for name in [f['path'] for f in payload['files']]+['payload.json','seal.json']:
        source=member(run,name);target=member(output,name)
        target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
    metadata=[]
    for name in ('result.json','terminal.json'):
        source=run/('origin-'+name) if (run/('origin-'+name)).is_file() else run/name
        if source.is_file():
            target=output/('origin-'+name);shutil.copy2(source,target)
            metadata.append(dict(path=target.name,sha256=digest(target)))
    save(output/'restore.json',dict(schemaVersion=1,origin=str(run),payloadSha256=seal['payloadSha256'],
        locatorPolicy='Captured payload paths remain relative; original documents and hashes are unchanged',metadata=metadata))
    verify_payload(output);verify_payload(run)
    restoration=dict(status='verified',payloadSha256=seal['payloadSha256'])
    if reference.is_file():
        restored_source=Path(tempfile.mkdtemp(prefix='rwre-restored-candidate-'))/'source'
        SnapshotStore(source_store_root(output)).restore(output/'candidate/source-reference.json',restored_source)
        restoration.update(sourceRoot=str(restored_source),sourceStore=str(source_store_root(output)),
            sourceReference='candidate/source-reference.json')
    return dict(schemaVersion=1,passed=payload['complete'],firstError=None if payload['complete'] else
        dict(stage='restore',message='Bytes restored, but original capture was incomplete'),postErrors=[],
        execution=dict(status='not-run'),restoration=restoration,
        scope='Restored candidate source/package/input/raw bytes only; no simulation or build')


def compare_scenarios(run,output):
    with resources(['build:'+str(ROOT/'Engine'),'build:'+str(ROOT/'SimulationTest')]):
        return _compare_scenarios(run,output)


def _compare_scenarios(run,output):
    run,payload,seal=verify_payload(run)
    output=scenario_output(output)
    if output.is_relative_to(run):raise ValueError('Replay output must stay outside the captured run')
    output.mkdir(parents=True,exist_ok=False)
    intent=json.loads((run/'intent.json').read_text(encoding='utf8'))
    snapshot=run/'candidate/source';package=run/'candidate/package'
    selection=intent.get('selection')
    execution=json.loads((run/'execution.json').read_text(encoding='utf8'))
    result=dict(schemaVersion=1,passed=False,firstError=None,postErrors=[],execution=dict(status='not-run',
        reason='Independent replay only; no simulation or build'),consumption=[],originalPayloadSha256=seal['payloadSha256'],
        originalRun=str(run),scope='Captured candidate consumers and inputs only; not current private workspace acceptance')
    try:
        reference=run/'candidate/source-reference.json'
        if reference.is_file():
            sys.path.insert(0,str(ROOT/'SimulationTest/ci'))
            from source_snapshots import SnapshotStore
            snapshot=Path(tempfile.mkdtemp(prefix='rwre-scenario-replay-'))/'source'
            SnapshotStore(source_store_root(run)).restore(reference,snapshot)
        if selection is None:
            plan=intent['plan']
            if plan['kind'] not in ('short','long') or not re.fullmatch('[a-z0-9-]+',plan['suite']):
                raise ValueError('Invalid sealed suite selection')
            suite=member(snapshot,'SimulationTest/public/suites/'+plan['suite']+'.json')
            cases=json.loads(suite.read_text(encoding='utf8'))[plan['kind']]
            selection=[c for c in cases if c['id'] in plan['cases']]
        if not selection or len({c['id'] for c in selection})!=len(selection) or (
                'plan' in intent and set(intent['plan']['cases'])!={c['id'] for c in selection}):
            raise ValueError('Incomplete archived scenario selection')
        for case in selection:
            capture=next((e for e in execution if e['case']==case['id']),None)
            if not capture or not capture['collected'] or not capture.get('archive'):
                raise ValueError('Selected scenario lacks a complete capture: '+case['id'])
            # Early schema-1 Windows captures stored native relative separators.
            # Resolve that locator explicitly; never rewrite the sealed original.
            locator=capture['archive'].replace('\\','/')
            actual=member(run,locator);leaf=output/case['id'];leaf.mkdir()
            if case.get('backend','core')=='core':
                launcher=package/'bin'/('simulation-test.bat' if os.name=='nt' else 'simulation-test')
                argv=[str(launcher)] if os.name=='nt' else ['sh',str(launcher)]
                public=snapshot/'SimulationTest/public'
                argv+=['compare','--scenario',str(public/case['scenario']),'--contract',str(public/case['contract']),
                    '--actual',str(actual),'--output',str(leaf/'comparison-output'),'--mode','self']
            else:
                argv=[sys.executable,'-B',str(snapshot/'SimulationTest/tools/platform_scenario.py'),'compare','--run',str(actual)]
            command=execute_step(argv,snapshot,leaf/'command')
            result['consumption'].append(dict(case=case['id'],command=command))
            if not command['passed']:raise ValueError('Independent consumption rejected '+case['id'])
        verify_payload(run)
        result['passed']=True
    except Exception as error:
        result['firstError']=dict(stage='consumption',message=type(error).__name__+': '+str(error))
    save(output/'consumption.json',result['consumption'])
    return result


def finish_result(result,output):
    terminal=dict(status='passed')
    try:
        print(json.dumps(dict(passed=result['passed'],output=str(output)),ensure_ascii=True),flush=True)
    except (OSError,UnicodeError) as error:
        terminal=dict(status='failed',error=type(error).__name__+': '+str(error));result['passed']=False
        if result['firstError'] is None:result['firstError']=dict(stage='printing',message=terminal['error'])
        else:result['postErrors'].append(dict(stage='printing',message=terminal['error']))
    result['printing']=terminal
    save(output/'terminal.json',terminal);save(output/'result.json',result)
    return 0 if result['passed'] else 4


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def member(root, name):
    if (not isinstance(name, str) or not name or Path(name).is_absolute() or
            any(p in ('.','..') for p in Path(name).parts) or Path(name).as_posix() != name):
        raise ValueError('Expected canonical relative qualification member')
    path = root/name
    if path.resolve() != path or not path.resolve().is_relative_to(root):
        raise ValueError('Qualification member escapes its fixed root')
    return path


def qualify(index_path, output, distribution=None):
    output=scenario_output(output)
    index_path = Path(index_path).resolve(strict=True)
    root = index_path.parent
    captured = index_path.read_bytes()
    index = json.loads(captured)
    if not isinstance(index,dict) or index.get('schemaVersion') != 1:
        raise ValueError('Expected a fixed qualification index')
    backend=index.get('backend','core')
    if (backend,index.get('fixtureKind','core-archive')) not in (('session','legacy-raw'),('core','core-archive')):
        raise ValueError('Unsupported fixed qualification format')
    if backend=='core':
        if distribution is None:
            raise ValueError('Core qualification requires an explicitly fixed comparison distribution')
        distribution=Path(distribution).resolve(strict=True)
        launcher=distribution/'bin'/('simulation-test.bat' if os.name=='nt' else 'simulation-test')
        if not launcher.is_file():
            raise ValueError('Missing installed Core comparison entry')
    cases = index.get('cases')
    if (not isinstance(cases, list) or not cases or any(not isinstance(c,dict) for c in cases) or
            not any(c.get('expectedExitCode') == 0 for c in cases) or
            not any(c.get('expectedExitCode') in (2,3) for c in cases)):
        raise ValueError('Qualification needs known good and semantic bad cases')
    names = [c.get('case') for c in cases]
    if (any(not isinstance(n,str) or not re.fullmatch(r'[A-Za-z0-9_-]+',n) for n in names) or
            len(set(names)) != len(names)):
        raise ValueError('Qualification case names must be unique fixed identifiers')
    scenario = member(root,index['scenario']); contract_path = member(root,index['contract'])
    files = [scenario,contract_path]
    for case in cases:
        code = case.get('expectedExitCode')
        category=case.get('expectedCategory',case.get('category'))
        if (type(code) is not int or code not in (0,2,3) or
                code != 0 and not isinstance(category,str)):
            raise ValueError('Bad cases need an explicit evidence/semantic category; execution errors cannot qualify')
        path = member(root,case['path'])
        if backend=='session':
            if digest(path) != case.get('sha256'):
                raise ValueError('Qualification raw bytes changed: '+case['case'])
            files.append(path)
        else:
            files += [member(root,case['path']+'/'+name) for name in
                ('manifest.json','inputs/scenario.json','inputs/contract.json','reforge/raw.jsonl','reforge/normalized.jsonl')]
    before = {p.relative_to(root).as_posix():digest(p) for p in files}
    plan = json.loads(scenario.read_text(encoding='utf8'))
    contract = json.loads(contract_path.read_text(encoding='utf8'))
    output.mkdir(parents=True,exist_ok=False)
    package_files=tree(distribution) if backend=='core' else None
    result = dict(schemaVersion=1,passed=False,backend=backend,indexSha256=hashlib.sha256(captured).hexdigest(),
                  consumerSha256=digest(Path(__file__).with_name('platform_scenario.py')),
                  qualifierSha256=digest(__file__),comparisonPackageFiles=package_files,
                  inputFiles=before,cases=[],scope='Consumer replay only; no producer, build or original package claim')
    for case in cases:
        try:
            path=member(root,case['path'])
            if backend=='session':
                with path.open(encoding='utf8') as stream:
                    rows=[json.loads(line) for line in stream]
                measured=compare_run(rows,plan,contract,session_anchors(rows))
            else:
                leaf=output/case['case'];leaf.mkdir()
                argv=[str(launcher)] if os.name=='nt' else ['sh',str(launcher)]
                command=execute_step(argv+['compare','--scenario',str(scenario),'--contract',str(contract_path),
                    '--actual',str(path),'--output',str(leaf/'comparison-output'),'--mode','self'],
                    distribution,leaf/'command',expected=case['expectedExitCode'])
                archives=list((leaf/'comparison-output').glob('run-*'))
                if len(archives)!=1:
                    raise ValueError('Core consumer did not preserve one comparison result')
                measured=json.loads((archives[0]/'comparison/result.json').read_text(encoding='utf8'))
                if measured['exitCode']!=command['exitCode']:
                    raise ValueError('Core process and comparison result disagree')
                measured=dict(measured,category=measured.get('comparison',{}).get('category'),command=command)
        except PlatformError as error:
            measured=dict(exitCode=error.exit_code,category=error.category,message=str(error))
        except (OSError,ValueError,KeyError,TypeError) as error:
            measured=dict(exitCode=4,category='qualification-exception',message=str(error))
        passed=measured['exitCode']==case['expectedExitCode'] and (
            case['expectedExitCode']==0 or measured.get('category')==case.get('expectedCategory',case.get('category')))
        result['cases'].append(dict(case=case['case'],expectedExitCode=case['expectedExitCode'],
            actualExitCode=measured['exitCode'],passed=passed,judgment=measured))
    result['sourceUnchanged'] = (before=={p.relative_to(root).as_posix():digest(p) for p in files}
                                 and index_path.read_bytes()==captured and
                                 (backend!='core' or tree(distribution)==package_files))
    result['passed'] = result['sourceUnchanged'] and all(c['passed'] for c in result['cases'])
    (output/'result.json').write_text(json.dumps(result,ensure_ascii=True,indent=2)+'\n',encoding='utf8')
    return result


def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('operation',choices=['scenario-qualify','scenario-compare','scenario-restore'])
    parser.add_argument('--index',type=Path)
    parser.add_argument('--run',type=Path)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--distribution',type=Path,help='Fixed installed Core comparison package')
    args=parser.parse_args(argv)
    try:
        if args.operation=='scenario-compare':
            if args.run is None:raise ValueError('Independent replay requires --run')
            return finish_result(compare_scenarios(args.run,args.output),args.output)
        if args.operation=='scenario-restore':
            if args.run is None:raise ValueError('Candidate restore requires --run')
            return finish_result(restore_scenarios(args.run,args.output),args.output)
        if args.index is None:raise ValueError('Qualification requires --index')
        with resources(['build:'+str(ROOT/'Engine'),'build:'+str(ROOT/'SimulationTest')]):
            result=qualify(args.index,args.output,args.distribution)
        print(json.dumps(dict(passed=result['passed'],output=str(args.output)),ensure_ascii=True),flush=True)
        return 0 if result['passed'] else 4
    except (OSError,ValueError,KeyError,TypeError) as error:
        print(str(error),file=sys.stderr)
        return 64


if __name__=='__main__':
    raise SystemExit(main())
