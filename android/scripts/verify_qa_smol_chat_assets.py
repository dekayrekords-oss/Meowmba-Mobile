#!/usr/bin/env python3
"""Verify/stage only the pinned metadata-derived Smol QA asset overlay. Never download or install."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import zipfile

MODEL = 'SmolLM2_135M_Instruct-chatml.litertlm'
ORIGINAL = 'SmolLM2_135M_Instruct.litertlm'
PINS = {
    MODEL: (142819328, 'fc669ecfaa7cfc743c67caf2ffe49ad5203efffccc697786cec66e68958529bd'),
    'SMOL_DERIVED_LICENSE.txt': (11358, 'cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30'),
    'SMOL_DERIVED_NOTICE.txt': (812, '55a806cdf06ebb8a06d7809d200ea6861102b423c63f64139fdda466d4a38218'),
    'SMOL_DERIVED_PROVENANCE.json': (2910, '25c6dffa207252c0e6d7469dc29d76c48509b19437440ffa854586bfc868f3c6'),
}
SOURCE_NAMES = {name: ('SMOL_LICENSE.txt' if name == 'SMOL_DERIVED_LICENSE.txt' else name) for name in PINS}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b''):
        result.update(block)
    return result.hexdigest()


def verify_files(folder, source_names=False):
    require(folder.is_dir() and not folder.is_symlink(), 'Asset folder must be a real directory')
    expected_names = SOURCE_NAMES if source_names else {name: name for name in PINS}
    names = {p.name for p in folder.iterdir()}
    require(set(expected_names.values()).issubset(names) if source_names else names == set(expected_names.values()),
            'Unexpected/missing derived asset entries')
    for packaged, actual in expected_names.items():
        path = folder / actual
        require(path.is_file() and not path.is_symlink(), 'Asset must be a real file: ' + actual)
        size, sha = PINS[packaged]
        require(path.stat().st_size == size, 'Asset byte count mismatch: ' + actual)
        with path.open('rb') as stream:
            require(digest(stream) == sha, 'Asset SHA-256 mismatch: ' + actual)
    return list(PINS)


def stage(source, destination):
    verify_files(source, source_names=True)
    require(not destination.exists() and not destination.is_symlink(), 'Stage destination already exists; never overwrite')
    destination.mkdir(parents=True, exist_ok=False)
    folder = destination / 'basic_chat'
    folder.mkdir()
    # No extra 137 MiB copy: link the verified, task-owned model read-only in
    # practice. A missing cross-filesystem link fails; there is no copy fallback.
    os.link(source / MODEL, folder / MODEL)
    for packaged, actual in SOURCE_NAMES.items():
        if packaged != MODEL:
            shutil.copyfile(source / actual, folder / packaged)
    verify_files(folder)


def verify_apk(path):
    with path.open('rb') as stream:
        apk_sha = digest(stream)
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), 'Duplicate APK entries are forbidden')
        require('assets/basic_chat/' + ORIGINAL not in names, 'Publisher probe artifact must not be packaged in active Smol QA')
        for name, (size, sha) in PINS.items():
            entry = 'assets/basic_chat/' + name
            require(archive.getinfo(entry).file_size == size, 'Packaged derived asset size mismatch: ' + name)
            with archive.open(entry) as stream:
                require(digest(stream) == sha, 'Packaged derived asset SHA-256 mismatch: ' + name)
    with path.open('rb') as stream:
        require(digest(stream) == apk_sha, 'APK changed during derived-asset verification')
    return apk_sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--derived-dir', type=Path)
    parser.add_argument('--stage-assets-dir', type=Path)
    parser.add_argument('--assets-dir', type=Path)
    parser.add_argument('--apk', type=Path)
    args = parser.parse_args()
    if not any([args.derived_dir, args.assets_dir, args.apk]):
        parser.error('Choose --derived-dir, --assets-dir or --apk')
    if args.stage_assets_dir and not args.derived_dir:
        parser.error('--stage-assets-dir requires --derived-dir')
    result = {'verified': True, 'model_sha256': PINS[MODEL][1], 'model_bytes': PINS[MODEL][0],
              'scope': 'Pinned derived QA assets only; no memory, model quality, signer or manifest validation'}
    if args.derived_dir:
        result['verified_derived_files'] = verify_files(args.derived_dir, source_names=True)
    if args.stage_assets_dir:
        stage(args.derived_dir, args.stage_assets_dir)
        result['staged_overlay'] = str(args.stage_assets_dir)
    if args.assets_dir:
        require(args.assets_dir.is_dir() and not args.assets_dir.is_symlink(), 'Asset root must be a real directory')
        require({p.name for p in args.assets_dir.iterdir()} == {'basic_chat'}, 'Overlay must only contain basic_chat')
        result['verified_overlay_files'] = verify_files(args.assets_dir / 'basic_chat')
    if args.apk:
        result['apk_sha256'] = verify_apk(args.apk)
        result['required_separate_checks'] = 'Baseline QA identity/Qwen/native verifier, apksigner, ELF/ZIP alignment, device memory/quality'
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
