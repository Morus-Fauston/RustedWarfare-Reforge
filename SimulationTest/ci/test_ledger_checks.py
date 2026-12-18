import unittest
from ledger_checks import inventory, partition, reconcile, coverage

DIGEST = 'a'*64
NODE = '[engine:junit-jupiter]/[class:example.Tests]/[method:works()]'
KEY = 'example.Tests#works()'

def plan(template=False, tag=''):
    mode = 'template' if template else 'test'
    text = f'compiled\t{KEY}\ndiscovered\t{KEY}\texample.Tests\t{NODE}\t{mode}\t{tag}\t\n'
    return inventory('core',text)

def result(uid=NODE,parent='',case='',status='SUCCESSFUL',run='run'):
    return f'{run}\t{DIGEST}\t{uid}\t{parent}\t{case}\t{status}\t25'

class LedgerTest(unittest.TestCase):
    def test_missing_class(self):
        with self.assertRaisesRegex(ValueError,'compiled only'):
            inventory('core','compiled\t'+KEY)
        with self.assertRaisesRegex(ValueError,'missing'):
            reconcile(plan(),[], 'run',DIGEST)
    def test_zero_template_expansion_or_partial(self):
        with self.assertRaisesRegex(ValueError,'zero expansion'):
            reconcile(plan(True),[], 'run',DIGEST)
        with self.assertRaisesRegex(ValueError,'undeclared case'):
            reconcile(plan(True),[result('child',NODE,'north')],'run',DIGEST)
        item = dict(plan(True)[0], cases=['north','south'])
        with self.assertRaisesRegex(ValueError,'missing'):
            reconcile([item],[result('child',NODE,'north')],'run',DIGEST)
    def test_duplicate(self):
        with self.assertRaisesRegex(ValueError,'duplicate execution'):
            reconcile(plan(),[result(),result()],'run',DIGEST)
        with self.assertRaisesRegex(ValueError,'duplicate case'):
            reconcile(plan(True),[result('1',NODE,'north'),result('2',NODE,'north')],'run',DIGEST)
    def test_disabled_aborted_and_failed(self):
        for state in ('SKIPPED','ABORTED','FAILED'):
            with self.assertRaisesRegex(ValueError,state):
                reconcile(plan(),[result(status=state)],'run',DIGEST)
    def test_unknown_tags(self):
        with self.assertRaisesRegex(ValueError,'unknown tags'):
            plan(tag='typo')
    def test_stale(self):
        with self.assertRaisesRegex(ValueError,'stale'):
            reconcile(plan(),[result(run='old')],'run',DIGEST)
    def test_merge_binds_the_shard_to_its_own_plan_and_invocation(self):
        from public_batch import checked_shard, fingerprint, group_invocation
        rows = [dict(plan()[0],fixture='public',environment='host')]
        selection = dict(plan=rows, shards=[rows], batch=['head','id','1',''])
        worker = group_invocation('a'*32,selection,0,('public','host','regular'))
        record = dict(index=0, id='a'*32, fingerprint=fingerprint(selection),
                      actual=reconcile(rows,[result(run=worker)],worker,DIGEST))
        self.assertEqual(0, checked_shard(selection, record, 'a'*32))
        with self.assertRaisesRegex(ValueError,'stale shard'):
            checked_shard(selection, record, 'b'*32)
        with self.assertRaisesRegex(ValueError,'stale shard'):
            checked_shard(dict(selection,batch=['head','id','2','']), record, 'a'*32)
        for stale in [None,'0'*32,group_invocation('a'*32,selection,1,('public','host','regular'))]:
            with self.assertRaisesRegex(ValueError,'stale execution'):
                checked_shard(selection,dict(record,actual=[dict(record['actual'][0],invocation=stale)]),'a'*32)
        with self.assertRaisesRegex(ValueError,'FAILED'):
            checked_shard(selection, dict(record, actual=[dict(record['actual'][0],status='FAILED')]), 'a'*32)

    def test_lpt_and_success(self):
        rows = [dict(plan()[0], owner=k, uid=NODE+k, fixture='public',environment='host') for k in 'abcd']
        shards, loads = partition(rows,2,{'core/a/':300,'core/b/':200})
        self.assertEqual([400,300],loads)
        observed = [r for group in shards for r in reconcile(group,[result(n['uid']) for n in group],'run',DIGEST)]
        coverage(rows, observed)
        with self.assertRaisesRegex(ValueError,'duplicate case'):
            coverage(rows, observed+observed)
        with self.assertRaisesRegex(ValueError,'missing'):
            coverage(rows, observed[:-1])

if __name__ == '__main__':
    unittest.main()
