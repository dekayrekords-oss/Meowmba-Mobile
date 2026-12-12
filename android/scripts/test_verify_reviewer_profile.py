"""Offline QA input-boundary tests; no tools, Android, network or model access."""
from pathlib import Path
import copy
import hashlib
import json
import tempfile
import unittest

from verify_reviewer_profile import (BUILD, MODEL, OUTPUT, PIN, PROFILES, SOURCE,
                                     digest, verify_reviewer_profile)


class ReviewerProfileTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='reviewer-profile-check-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        source = self.root / SOURCE
        source.mkdir(parents=True)
        (source / 'bridge.cpp').write_text('nonexecuting source fixture\n')
        files = {'bridge.cpp': digest(source / 'bridge.cpp')}
        fingerprint = hashlib.sha256(json.dumps(files, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
        library = self.root / OUTPUT / 'arm64-v8a/libmeow_lfm3_jni.so'
        library.parent.mkdir(parents=True)
        library.write_bytes(b'nonexecuting native-byte fixture')
        manifest = dict(runtime_commit=PIN, cpu_profile='armv8-a', abi='arm64-v8a',
                        android_api=31, jni_api_version=2, native_source_fingerprint=fingerprint,
                        library_sha256=digest(library), library_bytes=library.stat().st_size)
        self.native_manifest = self.root / OUTPUT / 'native-manifest.json'
        self.native_manifest.write_text(json.dumps(manifest))
        self.config = dict(purpose='NONSHIPPING_REVIEWER_BUDGET_SAME_MODEL',
            package='com.example.meowmba.test229fix', production_inputs_sha256='d' * 64,
            accepted_native_sha256='a' * 64, native_sha256=digest(library),
            native_source_fingerprint=fingerprint, native_source_dir=SOURCE,
            native_output_dir=OUTPUT, native_build_dir=BUILD, runtime_commit=PIN,
            model_sha256=MODEL, cold_guard_bytes=3072 * 1024**2,
            resident_reserve_bytes=900 * 1024**2, profiles=copy.deepcopy(PROFILES))
        (self.root / 'config').mkdir()
        self.config_path = self.root / 'config/qa-reviewer-fit-profile.json'
        self.write_config()

    def write_config(self):
        self.config_path.write_text(json.dumps(self.config))

    def verify(self):
        return verify_reviewer_profile(self.root, 'd' * 64, 'a' * 64)

    def test_valid_binding_does_not_claim_android_fit_or_mutate_production(self):
        original = self.config_path.read_bytes()
        result = self.verify()
        self.assertFalse(result['memory_fit_proven'])
        self.assertEqual(self.config['native_sha256'], result['native_sha256'])
        self.assertEqual(original, self.config_path.read_bytes())

    def test_manifest_identity_guard_paths_and_workloads_cannot_drift(self):
        original = copy.deepcopy(self.config)
        changes = [('package', 'com.meow.meowmba'), ('purpose', 'PRODUCTION'),
                   ('production_inputs_sha256', 'e' * 64), ('accepted_native_sha256', 'b' * 64),
                   ('runtime_commit', '0' * 40), ('model_sha256', '0' * 64),
                   ('native_source_dir', '../outside'), ('native_output_dir', '../outside'),
                   ('native_build_dir', '../outside'), ('cold_guard_bytes', 2281 * 1024**2),
                   ('resident_reserve_bytes', 1), ('native_sha256', '0' * 64)]
        for key, value in changes:
            with self.subTest(key=key):
                self.config = copy.deepcopy(original)
                self.config[key] = value
                self.write_config()
                with self.assertRaises(RuntimeError):
                    self.verify()
        for key, value in [('context_tokens', 2048), ('swa_full', True), ('output_rows', True)]:
            with self.subTest(fit_key=key):
                self.config = copy.deepcopy(original)
                self.config['profiles']['fit'][key] = value
                self.write_config()
                with self.assertRaises(RuntimeError):
                    self.verify()

    def test_source_and_native_bytes_are_bound_independently(self):
        source = self.root / SOURCE / 'bridge.cpp'
        original = source.read_bytes()
        source.write_bytes(original + b'changed')
        with self.assertRaisesRegex(RuntimeError, 'source fingerprint'):
            self.verify()
        source.write_bytes(original)
        library = self.root / OUTPUT / 'arm64-v8a/libmeow_lfm3_jni.so'
        library.write_bytes(b'changed native bytes')
        with self.assertRaisesRegex(RuntimeError, 'native bytes'):
            self.verify()

    def test_links_and_unknown_schema_are_refused(self):
        self.config['unexpected'] = True
        self.write_config()
        with self.assertRaisesRegex(RuntimeError, 'fields changed'):
            self.verify()
        del self.config['unexpected']
        self.write_config()
        source = self.root / SOURCE / 'bridge.cpp'
        retained = source.with_suffix('.retained')
        source.rename(retained)
        source.symlink_to(retained.name)
        with self.assertRaisesRegex(RuntimeError, 'Linked'):
            self.verify()


if __name__ == '__main__':
    unittest.main(verbosity=2)
