"""Fixed distribution admission at the filesystem/process boundary; no simulated test results."""
from pathlib import Path
from contextlib import contextmanager
import json
import os
import tempfile
import unittest
from unittest.mock import patch

from public_distribution import seal, verify, toolchain_identity
from public_check import build_shared_distribution, identities, source_files


class PublicDistributionTest(unittest.TestCase):
    def test_pr_package_pins_prepared_classes_and_exact_suite_without_granting_long_or_other_inputs(self):
        from public_distribution import artifact_identities
        with self.fixture() as (root, distribution, _, source, toolchain, _):
            compiled = root/'compiled'; compiled.mkdir()
            (compiled/'Example.class').write_bytes(b'owned compiled fixture')
            plan = dict(suiteId='owned-pr', kind='pr', inputScope='public',
                        fixture='inputs/one', tests={'core':['Example']}, pythonTests=[], scenarios=[])
            preparation = dict(repo=str(root.resolve()), selection=[plan],
                tasks=[':core:testClasses', ':installDist'],
                executions=[dict(task=':core:compileTestKotlin', failure=None)],
                artifacts=artifact_identities([compiled]))
            receipt = root/'pr-distribution.json'
            pinned = seal(distribution, receipt, source, toolchain, kind='pr', preparation=preparation)
            self.assertEqual(distribution.resolve(), verify(receipt, pinned, source, toolchain,
                kind='pr', plan=plan, repo=root))
            for changed in [dict(plan, fixture='inputs/two'), dict(plan, tests={'core':['Other']})]:
                with self.assertRaisesRegex(ValueError, 'prepared selection'):
                    verify(receipt, pinned, source, toolchain, kind='pr', plan=changed, repo=root)
            with self.assertRaisesRegex(ValueError, 'kind'):
                verify(receipt, pinned, source, toolchain, kind='long')
            (compiled/'Example.class').write_bytes(b'changed compiled fixture')
            with self.assertRaisesRegex(ValueError, 'prepared artifacts'):
                verify(receipt, pinned, source, toolchain, kind='pr', plan=plan, repo=root)
            short_receipt = root/'short-distribution.json'
            short_plan = dict(suiteId='owned-short', kind='short', inputScope='public',
                              fixture=None, tests={}, pythonTests=[], scenarios=[])
            short_pin = seal(distribution, short_receipt, source, toolchain, kind='short')
            self.assertEqual(distribution.resolve(), verify(short_receipt, short_pin, source, toolchain,
                kind='short', plan=short_plan, repo=root))
            with self.assertRaisesRegex(ValueError, 'kind'):
                verify(short_receipt, short_pin, source, toolchain, kind='long')
            with self.assertRaisesRegex(ValueError, 'short package cannot replace'):
                verify(short_receipt, short_pin, source, toolchain, kind='short',
                       plan=dict(short_plan, tests={'core': ['Example']}), repo=root)

    def owned_environment(self, root):
        jdk = root/'owned JDK identity fixture'
        (jdk/'bin').mkdir(parents=True)
        for name in [('java.exe' if os.name=='nt' else 'java'), ('javac.exe' if os.name=='nt' else 'javac')]:
            (jdk/'bin'/name).write_bytes(b'Owned non-executable identity fixture; never launched')
        (jdk/'release').write_text('Owned identity fixture', encoding='utf8')
        cache = root/'gradle cache'; cache.mkdir()
        return dict(JAVA_HOME=str(jdk), GRADLE_USER_HOME=str(cache))

    def test_user_root_init_script_add_modify_remove_changes_real_file_identity(self):
        with tempfile.TemporaryDirectory(prefix='reforge-user-init-') as temporary:
            root = Path(temporary)
            environment = self.owned_environment(root)
            with patch.dict(os.environ, environment):
                baseline = toolchain_identity()
                package = root/'package'; package.mkdir()
                (package/'app.jar').write_bytes(b'Owned package identity fixture')
                absent_receipt = root/'absent-init.json'
                absent_pin = seal(package, absent_receipt, [])
                for name in ['init.gradle', 'init.gradle.kts']:
                    with self.subTest(name=name):
                        script = Path(environment['GRADLE_USER_HOME'])/name
                        script.write_text('// owned configuration A', encoding='utf8')
                        added = toolchain_identity()
                        self.assertNotEqual(baseline, added)
                        with self.assertRaisesRegex(ValueError, 'JDK or Gradle environment changed'):
                            verify(absent_receipt, absent_pin, [])
                        present_receipt = root/(name+'-present.json')
                        present_pin = seal(package, present_receipt, [])
                        script.write_text('// owned configuration B', encoding='utf8')
                        self.assertNotEqual(added, toolchain_identity())
                        with self.assertRaisesRegex(ValueError, 'JDK or Gradle environment changed'):
                            verify(present_receipt, present_pin, [])
                        modified_receipt = root/(name+'-modified.json')
                        modified_pin = seal(package, modified_receipt, [])
                        retained = root/('retained-'+name)
                        self.assertTrue(script.resolve().is_relative_to(root.resolve()))
                        self.assertTrue(retained.resolve().is_relative_to(root.resolve()))
                        script.rename(retained)
                        self.assertEqual(baseline, toolchain_identity())
                        with self.assertRaisesRegex(ValueError, 'JDK or Gradle environment changed'):
                            verify(modified_receipt, modified_pin, [])

    def test_java_home_with_spaces_matches_host_wrapper_quote_rules(self):
        with tempfile.TemporaryDirectory(prefix='reforge-quoted-java-home-') as temporary:
            environment = self.owned_environment(Path(temporary))
            with patch.dict(os.environ, environment):
                plain = toolchain_identity()
                expected = Path(environment['JAVA_HOME'])/'bin'/('java.exe' if os.name=='nt' else 'java')
                self.assertEqual(str(expected.resolve()), plain['java']['path'])
                quoted = '"'+environment['JAVA_HOME']+'"'
                with patch.dict(os.environ, {'JAVA_HOME':quoted}):
                    if os.name=='nt':
                        accepted = toolchain_identity()
                        for name in ['java', 'javac', 'release']:
                            self.assertEqual(plain[name], accepted[name])
                        self.assertEqual(quoted, accepted['JAVA_HOME'])
                    else:
                        with self.assertRaises(FileNotFoundError):
                            toolchain_identity()

    def test_external_producer_config_change_is_rejected_before_package_publication(self):
        with tempfile.TemporaryDirectory(prefix='reforge-build-config-race-') as temporary:
            root = Path(temporary); repo = root/'repo'; repo.mkdir()
            environment = self.owned_environment(root)
            # Only the external producer process is controlled; real source/JDK/config identities
            # and the public build boundary execute, without invoking an installed Gradle or JVM.
            for path in source_files(repo):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('// owned source fixture', encoding='utf8')
            config = Path(environment['GRADLE_USER_HOME'])/'gradle.properties'
            config.write_text('# owned configuration A\n', encoding='utf8')
            (repo/'SimulationTest/gradlew.bat').write_bytes(
                b'@echo off\r\n> "%GRADLE_USER_HOME%\\gradle.properties" echo # owned configuration B\r\nexit /b 0\r\n')
            (repo/'SimulationTest/gradlew').write_bytes(
                b'#!/bin/sh\nprintf "%s\\n" "# owned configuration B" > "$GRADLE_USER_HOME/gradle.properties"\nexit 0\n')
            package = repo/'SimulationTest/build/install/simulation-test'; package.mkdir(parents=True)
            (package/'app.jar').write_bytes(b'Owned package fixture, never executed')
            with patch.dict(os.environ, environment):
                result = build_shared_distribution(repo, root/'result', identities(repo))
            self.assertEqual('execution-failed', result['status'])
            self.assertEqual(0, result['exitCode'])
            self.assertIn('changed during shared distribution build', result['error'])
            self.assertNotEqual(result['toolchainBefore'], result['toolchainAfter'])
            self.assertFalse((root/'result/distribution.json').exists())

    @contextmanager
    def fixture(self):
        with tempfile.TemporaryDirectory(prefix='reforge-distribution-admission-') as temporary:
            root = Path(temporary)
            distribution = root/'package'
            (distribution/'lib').mkdir(parents=True)
            (distribution/'bin').mkdir()
            (distribution/'lib/app.jar').write_bytes(b'owned application bytes')
            (distribution/'lib/dependency.jar').write_bytes(b'owned dependency bytes')
            (distribution/'bin/start').write_text('owned launcher', encoding='utf8')
            source = [dict(path='src/main.kt', sha256='a'*64)]
            toolchain = dict(java='owned-java', sha256='b'*64)
            receipt = root/'distribution.json'
            pinned = seal(distribution, receipt, source, toolchain)
            yield root, distribution, receipt, source, toolchain, pinned

    def test_unchanged_batch_source_toolchain_and_exact_package_are_admitted(self):
        with self.fixture() as (_, distribution, receipt, source, toolchain, pinned):
            accepted = verify(receipt, pinned, source, toolchain)
            self.assertEqual(distribution.resolve(), accepted)

    def test_source_or_build_script_change_refuses_the_previously_built_package(self):
        for path in ['src/main.kt', 'build.gradle.kts']:
            with self.subTest(path=path), self.fixture() as (_, _, receipt, source, toolchain, pinned):
                changed = source + [dict(path=path, sha256='c'*64)]
                with self.assertRaisesRegex(ValueError, 'source or build inputs changed'):
                    verify(receipt, pinned, changed, toolchain)

    def test_jdk_or_gradle_environment_change_refuses_the_package(self):
        for field in ['sha256', 'GRADLE_USER_HOME', 'gradleUserConfig']:
            with self.subTest(field=field), self.fixture() as (_, _, receipt, source, toolchain, pinned):
                changed = dict(toolchain, **{field:'different'})
                with self.assertRaisesRegex(ValueError, 'JDK or Gradle environment changed'):
                    verify(receipt, pinned, source, changed)

    def test_wrong_application_dependency_missing_or_extra_member_are_rejected(self):
        for kind in ['application', 'dependency', 'missing', 'extra']:
            with self.subTest(kind=kind), self.fixture() as (_, distribution, receipt, source, toolchain, pinned):
                if kind in ['application', 'dependency']:
                    file = distribution/('lib/app.jar' if kind=='application' else 'lib/dependency.jar')
                    metadata = file.stat()
                    original = file.read_bytes()
                    file.write_bytes(bytes([original[0]^1])+original[1:])
                    os.utime(file, ns=(metadata.st_atime_ns, metadata.st_mtime_ns))
                elif kind=='missing':
                    (distribution/'lib/app.jar').rename(distribution/'app-renamed.jar')
                else:
                    (distribution/'lib/extra.jar').write_bytes(b'not part of the fixed distribution')
                with self.assertRaisesRegex(ValueError, 'members or dependency bytes changed'):
                    verify(receipt, pinned, source, toolchain)

    def test_rewriting_local_receipt_after_corrupting_package_does_not_change_the_parent_pin(self):
        with self.fixture() as (_, distribution, receipt, source, toolchain, pinned):
            (distribution/'lib/app.jar').write_bytes(b'forged bytes')
            record = json.loads(receipt.read_text(encoding='utf8'))
            record['files'] = []
            receipt.write_text(json.dumps(record), encoding='utf8')
            with self.assertRaisesRegex(ValueError, 'receipt changed'):
                verify(receipt, pinned, source, toolchain)

    def test_fast_metadata_check_detects_structural_and_mtime_drift_while_closeout_verify_catches_same_mtime_tamper(self):
        from public_distribution import (
            artifact_identities, artifact_metadata_snapshot,
            package_metadata_snapshot, verify_fast,
        )
        with self.fixture() as (root, distribution, _, source, toolchain, _):
            compiled = root/'compiled'; compiled.mkdir()
            cls_file = compiled/'Example.class'
            cls_file.write_bytes(b'owned compiled fixture')
            plan = dict(suiteId='owned-pr', kind='pr', inputScope='public',
                        fixture='inputs/one', tests={'core': ['Example']}, pythonTests=[], scenarios=[])
            preparation = dict(repo=str(root.resolve()), selection=[plan],
                tasks=[':core:testClasses', ':installDist'],
                executions=[dict(task=':core:compileTestKotlin', failure=None)],
                artifacts=artifact_identities([compiled]))
            receipt = root/'pr-distribution.json'
            pinned = seal(distribution, receipt, source, toolchain, kind='pr', preparation=preparation)
            art_meta = artifact_metadata_snapshot([compiled])
            pkg_meta = package_metadata_snapshot(distribution)
            self.assertEqual(
                distribution.resolve(),
                verify_fast(receipt, pinned, source, toolchain, kind='pr', plan=plan, repo=root,
                            expected_artifact_meta=art_meta, expected_package_meta=pkg_meta),
            )
            extra = distribution/'lib/injected.jar'
            extra.write_bytes(b'x')
            with self.assertRaisesRegex(ValueError, 'members or dependency bytes changed'):
                verify_fast(receipt, pinned, source, toolchain, kind='pr', plan=plan, repo=root,
                            expected_artifact_meta=art_meta, expected_package_meta=pkg_meta)
            extra.unlink()
            st = cls_file.stat()
            orig_bytes = cls_file.read_bytes()
            cls_file.write_bytes(bytes([orig_bytes[0] ^ 1]) + orig_bytes[1:])
            os.utime(cls_file, ns=(st.st_atime_ns, st.st_mtime_ns))
            with self.assertRaisesRegex(ValueError, 'prepared artifacts changed'):
                verify(receipt, pinned, source, toolchain, kind='pr', plan=plan, repo=root)

    def test_sealed_cache_reuses_same_sha_and_rejects_any_single_byte_source_toolchain_or_artifact_drift(self):
        from public_distribution import artifact_identities, publish_sealed_cache, try_reuse_sealed_cache

        with self.fixture() as (root, distribution, _, source, toolchain, _):
            cache_dir = root / 'sealed-cache'
            compiled = root / 'compiled'
            compiled.mkdir()
            cls_file = compiled / 'Example.class'
            cls_file.write_bytes(b'owned compiled fixture')
            suite_plan = dict(suiteId='owned-pr', kind='pr', inputScope='public',
                              fixture='inputs/one', tests={'core': ['Example']}, pythonTests=[], scenarios=[])
            layer_plan = dict(schemaVersion=1, kind='pr', suites=[dict(name='owned-pr', plan=suite_plan)])
            preparation = dict(
                repo=str(root.resolve()),
                selection=[suite_plan],
                tasks=[':core:testClasses', ':installDist'],
                executions=[dict(task=':core:testClasses', failure=None), dict(task=':installDist', failure=None)],
                artifacts=artifact_identities([compiled]),
            )
            publish_sealed_cache(cache_dir, distribution, source, toolchain, kind='pr', preparation=preparation)

            # 1. Exact same source + toolchain + bytes allows back-to-back long/short/pr reuse.
            long_out = root / 'reuse-long'
            reused_long, reason_long = try_reuse_sealed_cache(
                cache_dir, long_out, source, toolchain, kind='long',
            )
            self.assertEqual('reused', reason_long)
            self.assertIsNotNone(reused_long)
            self.assertTrue(reused_long['reused'])
            self.assertEqual('long', reused_long['kind'])
            self.assertIsNone(reused_long['preparation'])
            self.assertEqual(
                (long_out / 'package').resolve(),
                verify(reused_long['receipt'], reused_long['sha256'], source, toolchain, kind='long'),
            )

            short_out = root / 'reuse-short'
            reused_short, reason_short = try_reuse_sealed_cache(
                cache_dir, short_out, source, toolchain, kind='short',
            )
            self.assertEqual('reused', reason_short)
            self.assertEqual('short', reused_short['kind'])

            pr_out = root / 'reuse-pr'
            reused_pr, reason_pr = try_reuse_sealed_cache(
                cache_dir, pr_out, source, toolchain, kind='pr', preparation_plan=layer_plan, repo=root,
            )
            self.assertEqual('reused', reason_pr)
            self.assertEqual('pr', reused_pr['kind'])
            self.assertEqual(
                (pr_out / 'package').resolve(),
                verify(reused_pr['receipt'], reused_pr['sha256'], source, toolchain,
                       kind='pr', plan=suite_plan, repo=root),
            )

            # 1b. PR layer containing :research requires and reuses ':research:writeWorkerClasspath' cleanly.
            research_cache_dir = root / 'sealed-cache-research'
            research_suite_plan = dict(
                suiteId='owned-pr-research', kind='pr', inputScope='public',
                fixture=None, tests={'core': ['Example'], 'research': ['ResearchExample']},
                pythonTests=[], scenarios=[],
            )
            research_layer_plan = dict(
                schemaVersion=1, kind='pr',
                suites=[dict(name='owned-pr-research', plan=research_suite_plan)],
            )
            research_prep = dict(
                repo=str(root.resolve()),
                selection=[research_suite_plan],
                tasks=[':core:testClasses', ':research:testClasses', ':research:writeWorkerClasspath', ':installDist'],
                executions=[
                    dict(task=':core:testClasses', failure=None),
                    dict(task=':research:testClasses', failure=None),
                    dict(task=':research:writeWorkerClasspath', failure=None),
                    dict(task=':installDist', failure=None),
                ],
                artifacts=artifact_identities([compiled]),
            )
            publish_sealed_cache(
                research_cache_dir, distribution, source, toolchain, kind='pr', preparation=research_prep,
            )
            reused_res_pr, reason_res_pr = try_reuse_sealed_cache(
                research_cache_dir, root / 'reuse-pr-research', source, toolchain,
                kind='pr', preparation_plan=research_layer_plan, repo=root,
            )
            self.assertEqual('reused', reason_res_pr)
            self.assertIsNotNone(reused_res_pr)

            # 2. Any 1-byte source change rejects reuse.
            changed_source = [dict(path='src/main.kt', sha256='0' + 'a' * 63)]
            denied_src, why_src = try_reuse_sealed_cache(cache_dir, root / 'deny-src', changed_source, toolchain, kind='long')
            self.assertIsNone(denied_src)
            self.assertEqual('source-changed', why_src)

            # 3. Any toolchain change rejects reuse.
            denied_tc, why_tc = try_reuse_sealed_cache(
                cache_dir, root / 'deny-tc', source, dict(toolchain, sha256='f' * 64), kind='long',
            )
            self.assertIsNone(denied_tc)
            self.assertEqual('toolchain-changed', why_tc)

            # 4. Any 1-byte change to a compiled PR artifact (even same size + same mtime) rejects PR reuse.
            st = cls_file.stat()
            orig_cls = cls_file.read_bytes()
            cls_file.write_bytes(bytes([orig_cls[0] ^ 1]) + orig_cls[1:])
            os.utime(cls_file, ns=(st.st_atime_ns, st.st_mtime_ns))
            denied_art, why_art = try_reuse_sealed_cache(
                cache_dir, root / 'deny-art', source, toolchain, kind='pr', preparation_plan=layer_plan, repo=root,
            )
            self.assertIsNone(denied_art)
            self.assertEqual('pr-artifacts-changed', why_art)
            cls_file.write_bytes(orig_cls)
            os.utime(cls_file, ns=(st.st_atime_ns, st.st_mtime_ns))

            # 5. Any 1-byte change inside cached package JAR (even same size + same mtime) rejects reuse.
            cached_jar = cache_dir / 'current/package/lib/app.jar'
            jst = cached_jar.stat()
            orig_jar = cached_jar.read_bytes()
            cached_jar.write_bytes(bytes([orig_jar[0] ^ 1]) + orig_jar[1:])
            os.utime(cached_jar, ns=(jst.st_atime_ns, jst.st_mtime_ns))
            denied_pkg, why_pkg = try_reuse_sealed_cache(cache_dir, root / 'deny-pkg', source, toolchain, kind='long')
            self.assertIsNone(denied_pkg)
            self.assertEqual('package-bytes-changed', why_pkg)


if __name__ == '__main__':
    unittest.main()
