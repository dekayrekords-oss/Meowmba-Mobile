#!/usr/bin/env python3
"""Offline verification of the deliberately staged production payload.

Unchanged legacy runtimes are pinned to the signed published 229 artifact and
unchanged bridge sources. The changed portable local runtime is separately
built and verified from the complete pinned upstream source manifest.
"""
from pathlib import Path
import hashlib
import json
import argparse
from verify_reviewer_profile import verify_reviewer_profile

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--qa-calibration', action='store_true')
    parser.add_argument('--qa-compact', action='store_true')
    parser.add_argument('--qa-small-probe', action='store_true')
    parser.add_argument('--qa-reviewer-profile', action='store_true')
    args = parser.parse_args()
    if args.qa_reviewer_profile and (args.qa_calibration or args.qa_compact or args.qa_small_probe):
        parser.error('Reviewer QA and historical calibration/probe profiles cannot be combined')
    if args.qa_compact and not args.qa_calibration:
        parser.error('--qa-compact requires the QA-only native calibration profile')
    if args.qa_small_probe and not args.qa_calibration:
        parser.error('--qa-small-probe requires the QA-only native calibration profile')
    pins = json.loads((ROOT/'config/production-inputs.json').read_text())
    expected_native = pins['portable_native_sha256']
    reviewer = None
    if args.qa_reviewer_profile:
        reviewer = verify_reviewer_profile(ROOT, digest(ROOT/'config/production-inputs.json'), expected_native)
        expected_native = reviewer['native_sha256']
    if args.qa_calibration:
        calibration = json.loads((ROOT/'config/qa-lowram-calibration.json').read_text())
        assert calibration['production_inputs_sha256'] == digest(ROOT/'config/production-inputs.json')
        assert calibration['accepted_native_sha256'] == expected_native
        assert calibration['package'] == 'com.example.meowmba.test229fix'
        assert calibration['purpose'] == 'NONSHIPPING_MEMORY_CALIBRATION'
        expected_native = calibration['native_sha256']
        assert len(expected_native) == 64 and all(c in '0123456789abcdef' for c in expected_native)
    if args.qa_compact:
        # Additional nonshipping assets never replace canonical production pins.
        compact = json.loads((ROOT/'config/qa-qad-integrated-calibration.json').read_text())
        def require(condition, message):
            if not condition:
                raise RuntimeError(message)
        require(compact['purpose'] == 'NONSHIPPING_INTEGRATED_QAD_CALIBRATION' and
                compact['package'] == 'com.example.meowmba.test229fix', 'Invalid compact QA identity')
        require(compact['production_inputs_sha256'] == digest(ROOT/'config/production-inputs.json'),
                'Accepted production pins changed')
        require(compact['asset_root'] == 'work/production-release/lowram-20261030/qad-assets',
                'Unexpected compact asset root')
        require(compact['native_profile_id'] == 'lfm3-text-1_7b-qad-compact' and
                compact['revision'] == '4b423c332fd97961416f2e8b69467758fd27370d', 'Unexpected compact checkpoint')
        require((compact['context_tokens'], compact['cpu_threads_max'], compact['batch_tokens'],
                 compact['output_tokens_max'], compact['input_utf8_bytes_max'], compact['history_utf8_bytes_max']) ==
                (1024, 2, 32, 128, 512, 512), 'Compact workload bounds changed')
        require(compact['cold_guard_bytes'] == 3072 * 1024 * 1024 and
                compact['resident_reserve_bytes'] == 900 * 1024 * 1024, 'Memory guard changed')
        asset_root = ROOT/compact['asset_root']
        require(asset_root.is_dir() and not asset_root.is_symlink(), 'Compact assets absent or linked')
        expected_paths = {'lfm3/text/LFM3-1.7B-QAD-Q4_0.gguf', 'lfm3/text/LICENSE',
                          'lfm3/text/NOTICE', 'lfm3/text/PROVENANCE.json'}
        require({row['path'] for row in compact['entries']} == expected_paths and len(compact['entries']) == 4,
                'Incomplete or duplicate compact QA file set')
        actual_paths = set()
        for path in asset_root.rglob('*'):
            require(not path.is_symlink(), 'Linked compact asset directory or file')
            if path.is_file():
                actual_paths.add(path.relative_to(asset_root).as_posix())
        require(actual_paths == expected_paths, 'Compact QA contains missing or extra model assets')
        for row in compact['entries']:
            path = asset_root/row['path']
            require(path.stat().st_size == row['bytes'] and digest(path) == row['sha256'],
                    'Compact asset integrity failure: ' + row['path'])
        model = next(row for row in compact['entries'] if row['path'].endswith('.gguf'))
        require(model['bytes'] == 1049615680 and
                model['sha256'] == '43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452',
                'Compact QA model is not the registered QAD artifact')
    for row in pins['entries']:
        path = ROOT / row['path']
        assert path.is_file() and not path.is_symlink(), row['path']
        assert path.stat().st_size == row['bytes'] and digest(path) == row['sha256'], row['path']
    if args.qa_small_probe:
        asset_root = ROOT/'work/production-release/small-provider-20261030/assets'
        assert asset_root.is_dir() and not asset_root.is_symlink()
        source_root = ROOT/'basic_chat_pack/src/main/assets'
        candidates = [row for row in pins['non_shipping_engineering_candidates']
                      if row['profile_id'] == 'qwen2_5-0_5b-text']
        assert len(candidates) == 1
        candidate = candidates[0]
        assert not candidate['quality_accepted'] and not candidate['android_validated']
        expected = candidate['files_retained_locally']
        assert len(expected) == 4, 'Incomplete small probe file set'
        assert all(row['path'].startswith('basic_chat_pack/src/main/assets/lfm3/small-text/') for row in expected)
        wanted = {str((ROOT/row['path']).relative_to(source_root)) for row in expected}
        assert {str(p.relative_to(asset_root)) for p in asset_root.rglob('*') if p.is_file()} == wanted
        assert not any(p.is_symlink() for p in asset_root.rglob('*'))
        for row in expected:
            original = ROOT/row['path']
            assert original.is_file() and not original.is_symlink()
            assert original.stat().st_size == row['bytes'] and digest(original) == row['sha256']
            path = asset_root/(ROOT/row['path']).relative_to(source_root)
            assert path.stat().st_size == row['bytes'] and digest(path) == row['sha256'], str(path)
    legacy = json.loads((ROOT/'config/legacy-runtime-229.json').read_text())
    for name, expected in legacy['unchanged_bridge_sources'].items():
        assert digest(ROOT/name) == expected, name
    for row in legacy['entries']:
        path = ROOT/row['target']
        assert path.stat().st_size == row['bytes'] and digest(path) == row['sha256'], row['target']
    native_root = reviewer['native_root'] if reviewer else ROOT/('app/build/generated/localInference/qaCalibration/jniLibs'
                       if args.qa_calibration else 'app/build/generated/localInference/jniLibs')
    native = json.loads((native_root/'native-manifest.json').read_text())
    assert native['cpu_profile'] == 'armv8-a' and native['jni_api_version'] == 2
    assert native['library_sha256'] == expected_native
    print(json.dumps({'status':'QA_REVIEWER_PROFILE_INPUTS_VERIFIED' if reviewer else 'QA_SMALL_PROVIDER_PROBE_INPUTS_VERIFIED' if args.qa_small_probe else 'QA_INTEGRATED_QAD_INPUTS_VERIFIED' if args.qa_compact else 'QA_CALIBRATION_INPUTS_VERIFIED' if args.qa_calibration else 'PRODUCTION_INPUTS_VERIFIED', 'entries':len(pins['entries']),
        'unchanged_published_runtime_entries':len(legacy['entries']),
        'portable_native_sha256':native['library_sha256'],
        'small_chat_quality_and_Android_validated':False, 'upload_ready':False}))


if __name__ == '__main__':
    main()
