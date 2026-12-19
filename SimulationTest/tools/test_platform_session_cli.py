"""Exercise independent session archive validation without an installed JVM adapter."""
import os
import tempfile
import unittest
from pathlib import Path
import json
import shutil
import hashlib


def archive_fixture(root):
    from platform_scenario import save, sha
    (root/'session').mkdir()
    (root/'inputSnapshot').mkdir()
    for name in ('extractorT2.ini', 'extractor_back.ini'):
        (root/'inputSnapshot'/name).write_text(name, encoding='utf8')
    sample = dict(worldId='w',stepIndex=0,simulationTime=0,
                  units=[dict(unitId='f',ownerPlayerId='p1',typeId='landFactory')])
    save(root/'scenario.json',dict(scenarioId='s',intents=[dict(intentId='choose',kind='select',unitId='f')]))
    save(root/'contract.json',dict(scenarioId='s',rules=[dict(intentId='choose',actionType='SelectAction',
        unitId='f',accepted=True,assertions=[dict(path='units.f.typeId',operator='equals',value='landFactory')])]))
    save(root/'intents.json',[dict(intentId='choose',afterSequence=1,endSequence=4)])
    rows=[dict(sequence=0,kind='observation',phase='initial',sample=sample),
          dict(sequence=1,kind='intent-start',intentId='choose'),
          dict(sequence=2,kind='observation',phase='before-action',sample=sample),
          dict(sequence=3,kind='action',type='SelectAction',unitId='f',actorPlayerId='p1',result=dict(actionId='a',accepted=True)),
          dict(sequence=4,kind='observation',phase='after-action',sample=sample),
          dict(sequence=5,kind='observation',phase='before-close',sample=sample),dict(sequence=6,kind='closed')]
    (root/'session/client-diagnostic.jsonl').write_text(''.join(json.dumps(row)+'\n' for row in rows),encoding='utf8')
    for name in ('stdout.log','stderr.log'):
        (root/name).write_bytes(b'')
    manifest=dict(backend='session',packageFiles=[dict(path='adapter.jar',sha256='identity')],
                  scenarioSha256=sha(root/'scenario.json'),contractSha256=sha(root/'contract.json'))
    return manifest


class PlatformSessionCliTest(unittest.TestCase):
    def test_partial_or_rebound_session_archive_is_rejected(self):
        from platform_scenario import compare_archive, PlatformError, save, tree
        with tempfile.TemporaryDirectory(prefix='platform-archive-negative-') as folder:
            base=Path(folder)/'positive'
            base.mkdir()
            manifest = archive_fixture(base)
            manifest['inputFiles'] = tree(base/'inputSnapshot')
            save(base/'manifest.json',manifest)
            save(base/'archive.json',dict(complete=True,backend='session',files=tree(base)))
            self.assertEqual(0,compare_archive(base)['exitCode'])
            for fault in ('empty','duplicate','omit-diagnostic','missing-manifest','missing-input','extra-file',
                          'same-length-input',
                          'rebound-scenario','rebound-contract','rebound-input','backend'):
                with self.subTest(fault=fault):
                    altered=Path(folder)/fault
                    shutil.copytree(base,altered)
                    archive=json.loads((altered/'archive.json').read_bytes())
                    if fault=='empty': archive['files']=[]
                    elif fault=='duplicate': archive['files'].append(archive['files'][0])
                    elif fault=='omit-diagnostic': archive['files']=[r for r in archive['files'] if r['path']!='session/client-diagnostic.jsonl']
                    elif fault=='missing-manifest':(altered/'manifest.json').unlink()
                    elif fault=='missing-input':(altered/'inputSnapshot/extractorT2.ini').unlink()
                    elif fault=='extra-file':(altered/'extra.txt').write_bytes(b'extra')
                    elif fault=='same-length-input':
                        path = altered/'inputSnapshot/extractorT2.ini'
                        times = path.stat()
                        data = path.read_bytes()
                        path.write_bytes(bytes([data[0] ^ 1]) + data[1:])
                        os.utime(path, ns=(times.st_atime_ns, times.st_mtime_ns))
                    elif fault=='backend':archive['backend']='invented'
                    else:
                        manifest=json.loads((altered/'manifest.json').read_bytes())
                        if fault=='rebound-input':manifest['inputFiles'][0]['sha256']='0'*64
                        else:manifest[('scenario' if fault=='rebound-scenario' else 'contract')+'Sha256']='0'*64
                        (altered/'manifest.json').write_text(json.dumps(manifest), encoding='utf8')
                        next(r for r in archive['files'] if r['path']=='manifest.json')['sha256']=hashlib.sha256((altered/'manifest.json').read_bytes()).hexdigest()
                    (altered/'archive.json').write_text(json.dumps(archive), encoding='utf8')
                    with self.assertRaises(PlatformError):compare_archive(altered)

    def test_compare_cli_detects_tamper(self):
        from contextlib import redirect_stdout
        from io import StringIO
        from platform_scenario import main, save, tree
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            manifest=archive_fixture(root)
            manifest['inputFiles']=tree(root/'inputSnapshot')
            save(root/'manifest.json',manifest)
            save(root/'archive.json',dict(complete=True,backend='session',files=tree(root)))
            args=['compare','--run',folder]
            with redirect_stdout(StringIO()) as result:
                self.assertEqual(0,main(args))
            self.assertEqual('passed',json.loads(result.getvalue())['status'])
            (root/'session/client-diagnostic.jsonl').write_bytes(b'')
            with redirect_stdout(StringIO()) as result:
                self.assertNotEqual(0,main(args))
            self.assertEqual('archive-identity',json.loads(result.getvalue())['category'])


if __name__ == '__main__':
    unittest.main()
