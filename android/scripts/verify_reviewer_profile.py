"""Input binding for the nonshipping, original-model reviewer-budget QA bridge.

This does not verify ARM code or establish Android memory fit. The native build
verifier remains required, and production pins/guards are never replaced here.
"""
from pathlib import Path
import hashlib
import json

PIN = '8642541b255bfb5dc39cd351a178be09013a55d6'
MODEL = '3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4'
SOURCE = 'app/src/qaReviewerFit/cpp/local_inference'
OUTPUT = 'app/build/generated/localInference/qaReviewerFit/jniLibs'
BUILD = 'work/production-native/reviewer-fit-20261101/android-arm64'
PROFILES = {
    'baseline': dict(context_tokens=2048, cpu_threads_max=4, batch_tokens=64,
                     ubatch_tokens=64, swa_full=True, kv_type='f16', output_rows=1),
    'fit': dict(context_tokens=1024, cpu_threads_max=2, batch_tokens=32,
                ubatch_tokens=32, swa_full=False, kv_type='f16', output_rows=1),
}


def require(value, message):
    if not value:
        raise RuntimeError(message)


def digest(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()


def regular(root, relative):
    path = root / relative
    require(path.is_file() and not path.is_symlink(), 'Missing/linked QA profile input: ' + relative)
    require(all(not parent.is_symlink() for parent in path.parents if parent != root.parent),
            'Linked QA profile parent')
    require(path.resolve().is_relative_to(root.resolve()), 'QA input escaped staging root')
    return path


def verify_reviewer_profile(root, production_inputs_sha256, accepted_native_sha256):
    root = Path(root).resolve()
    config_path = regular(root, 'config/qa-reviewer-fit-profile.json')
    config = json.loads(config_path.read_text())
    expected_keys = {'purpose', 'package', 'production_inputs_sha256', 'accepted_native_sha256',
                     'native_sha256', 'native_source_fingerprint', 'native_source_dir',
                     'native_output_dir', 'native_build_dir', 'runtime_commit', 'model_sha256',
                     'cold_guard_bytes', 'resident_reserve_bytes', 'profiles'}
    require(set(config) == expected_keys, 'Reviewer QA manifest fields changed')
    require(config['purpose'] == 'NONSHIPPING_REVIEWER_BUDGET_SAME_MODEL' and
            config['package'] == 'com.example.meowmba.test229fix', 'Reviewer QA identity changed')
    require(config['production_inputs_sha256'] == production_inputs_sha256 and
            config['accepted_native_sha256'] == accepted_native_sha256,
            'Accepted production input/native binding changed')
    require(config['runtime_commit'] == PIN and config['model_sha256'] == MODEL,
            'Reviewer QA changed runtime or original model')
    require((config['native_source_dir'], config['native_output_dir'], config['native_build_dir']) ==
            (SOURCE, OUTPUT, BUILD), 'Unexpected reviewer QA source/output/graph')
    require(config['cold_guard_bytes'] == 3072 * 1024**2 and
            config['resident_reserve_bytes'] == 900 * 1024**2, 'Reviewer QA memory guard changed')
    require(config['profiles'] == PROFILES, 'Reviewer QA workloads changed')
    for profile in config['profiles'].values():
        require(type(profile['swa_full']) is bool and all(type(profile[key]) is int for key in
                ('context_tokens', 'cpu_threads_max', 'batch_tokens', 'ubatch_tokens', 'output_rows')),
                'Reviewer QA workload types changed')
    for key in ('native_sha256', 'native_source_fingerprint'):
        value = config[key]
        require(isinstance(value, str) and len(value) == 64 and
                all(char in '0123456789abcdef' for char in value) and any(char != '0' for char in value),
                'Invalid reviewer QA fingerprint')
    source = root / SOURCE
    require(source.is_dir() and not source.is_symlink(), 'Reviewer QA source absent/linked')
    files = {}
    for path in sorted(source.rglob('*')):
        require(not path.is_symlink(), 'Linked reviewer QA source')
        if path.is_file():
            files[path.relative_to(source).as_posix()] = digest(path)
    require(bool(files), 'Empty reviewer QA source')
    fingerprint = hashlib.sha256(json.dumps(files, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    require(fingerprint == config['native_source_fingerprint'], 'Reviewer QA source fingerprint changed')
    native_root = root / OUTPUT
    manifest = json.loads(regular(root, OUTPUT + '/native-manifest.json').read_text())
    require(manifest['runtime_commit'] == PIN and manifest['cpu_profile'] == 'armv8-a' and
            manifest['abi'] == 'arm64-v8a' and manifest['android_api'] == 31 and
            manifest['jni_api_version'] == 2, 'Reviewer QA native platform changed')
    require(manifest['native_source_fingerprint'] == fingerprint and
            manifest['library_sha256'] == config['native_sha256'], 'Reviewer QA native manifest changed')
    library = regular(root, OUTPUT + '/arm64-v8a/libmeow_lfm3_jni.so')
    require(library.stat().st_size == manifest['library_bytes'] and library.stat().st_size <= 64 * 1024**2 and
            digest(library) == config['native_sha256'], 'Reviewer QA native bytes changed')
    return dict(native_root=native_root, native_sha256=config['native_sha256'],
                profile_manifest_sha256=digest(config_path), source_fingerprint=fingerprint,
                memory_fit_proven=False)
