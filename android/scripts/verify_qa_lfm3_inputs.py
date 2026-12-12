#!/usr/bin/env python3
"""Verify only the pinned QA LFM3 files or its exact APK. No install/network."""
from pathlib import Path
import argparse
import hashlib
import json
import subprocess
import zipfile
from verify_qa229_inputs import verify_manifest, NATIVE

ROOT = Path(__file__).resolve().parents[1]
WEIGHTS = ('LFM3-1.7B-Q4_K_M.gguf', 1099627808, '3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4')
LICENSE = ('LICENSE', 10574, '4d28ca14dedc0b3d0fcc2b3339f0e79931faa33874f3d24f522183a8fc70068c')


def digest(stream):
    h = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b''):
        h.update(chunk)
    return h.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--apkanalyzer', type=Path)
    args = parser.parse_args()
    native = json.loads((ROOT / 'work/lfm3-20261028/native-verification.json').read_text())
    assert native['runtime_commit'] == '8642541b255bfb5dc39cd351a178be09013a55d6'
    for source, expected in native['source_sha256'].items():
        if source.endswith(('.cpp', '.h', '.map', 'CMakeLists.txt')):
            assert hashlib.sha256((ROOT / source).read_bytes()).hexdigest() == expected, source
    if args.apk is None:
        for name, size, sha in (WEIGHTS, LICENSE):
            path = ROOT / 'work/lfm3-20261028/assets/lfm3/text' / name
            assert path.is_file() and not path.is_symlink() and path.stat().st_size == size
            with path.open('rb') as f:
                assert digest(f) == sha, name
        with Path(native['library']).open('rb') as f:
            assert digest(f) == native['sha256']
        print(json.dumps(dict(inputs_verified=True, model=WEIGHTS[0], runtime=native['runtime_commit'], device_actions=False)))
        return
    assert args.apkanalyzer and args.apkanalyzer.is_file()
    manifest = subprocess.check_output([str(args.apkanalyzer), 'manifest', 'print', str(args.apk)], text=True)
    verify_manifest(manifest)
    with zipfile.ZipFile(args.apk) as apk:
        assert len(apk.namelist()) == len(set(apk.namelist()))
        for name, size, sha in (WEIGHTS, LICENSE):
            entry = apk.getinfo('assets/lfm3/text/' + name)
            assert entry.file_size == size
            if name.endswith('.gguf'):
                assert entry.compress_type == zipfile.ZIP_STORED
            with apk.open(entry) as f:
                assert digest(f) == sha
        for name, (size, sha) in NATIVE.items():
            entry = apk.getinfo('lib/arm64-v8a/' + name)
            assert entry.file_size == size
            with apk.open(entry) as f:
                assert digest(f) == sha
        with apk.open('lib/arm64-v8a/libmeow_lfm3_jni.so') as f:
            assert digest(f) == native['sha256']
        assert 'assets/basic_chat/qwen3_0_6b_mixed_int4.litertlm' not in apk.namelist()
        assert not any('SmolLM2' in name and name.endswith('.litertlm') for name in apk.namelist())
        assert 'assets/whistle/whistle.cact' in apk.namelist()
        assert 'assets/lfm3/runtime-notices/LICENSE' in apk.namelist()
        assert 'assets/lfm3/text/PROVENANCE.json' in apk.namelist()
    with args.apk.open('rb') as f:
        sha = digest(f)
    print(json.dumps(dict(apk_sha256=sha, bytes=args.apk.stat().st_size, qa_package='com.example.meowmba.test229fix',
                          runtime_commit=native['runtime_commit'], text_bundle_verified=True, old_native_bridges_unchanged=True,
                          public_manifest_boundary_verified=True, redundant_text_weights_absent=True, device_actions=False)))


if __name__ == '__main__':
    main()
