#!/usr/bin/env python3
"""Restore the pinned debug ASR pack without putting model binaries in Git."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.parse
import urllib.request


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def complete(directory, manifest):
    return all((directory / item["name"]).is_file()
               and (directory / item["name"]).stat().st_size == item["bytes"]
               and digest(directory / item["name"]) == item["sha256"]
               for item in manifest["files"])


class ModelRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, url):
        parsed = urllib.parse.urlparse(url)
        if parsed.scheme != "https" or parsed.hostname not in {
            "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"
        }:
            raise ValueError("Unexpected model archive redirect")
        return super().redirect_request(request, fp, code, message, headers, url)


def download(manifest, cache):
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / (manifest["archiveSha256"] + ".tar.bz2")
    if archive.is_file() and digest(archive) == manifest["archiveSha256"]:
        return archive
    handle, name = tempfile.mkstemp(prefix="asr-", suffix=".part", dir=cache)
    try:
        with os.fdopen(handle, "wb") as output:
            opener = urllib.request.build_opener(ModelRedirects())
            with opener.open(manifest["archiveUrl"], timeout=60) as response:
                size = 0
                for block in iter(lambda: response.read(1024 * 1024), b""):
                    size += len(block)
                    if size > manifest["archiveBytes"]:
                        raise ValueError("Model archive exceeds pinned size")
                    output.write(block)
            output.flush()
            os.fsync(output.fileno())
        part = Path(name)
        if part.stat().st_size != manifest["archiveBytes"] or digest(part) != manifest["archiveSha256"]:
            raise ValueError("Model archive failed pinned integrity check")
        part.replace(archive)
        return archive
    finally:
        Path(name).unlink(missing_ok=True)


def restore(manifest, asset_dir, archive):
    if archive.stat().st_size != manifest["archiveBytes"] or digest(archive) != manifest["archiveSha256"]:
        raise ValueError("Model archive failed pinned integrity check")
    asset_dir.mkdir(parents=True, exist_ok=True)
    destination = asset_dir / manifest["pack"]
    stage = Path(tempfile.mkdtemp(prefix=".asr-stage-", dir=asset_dir))
    backup = None
    try:
        # Extract only the pinned members; never honor archive paths or links.
        expected = {manifest["pack"] + "/" + item["name"]: item for item in manifest["files"]}
        seen = set()
        with tarfile.open(archive, "r|bz2") as source:
            for member in source:
                item = expected.get(member.name)
                if item is None:
                    continue
                if member.name in seen or not member.isfile() or member.size != item["bytes"]:
                    raise ValueError("Invalid model archive member")
                with source.extractfile(member) as incoming, (stage / item["name"]).open("wb") as output:
                    shutil.copyfileobj(incoming, output)
                seen.add(member.name)
            if seen != set(expected):
                raise ValueError("Incomplete model archive")
        if not complete(stage, manifest):
            raise ValueError("Extracted model pack failed pinned integrity check")
        if destination.exists():
            backup = Path(tempfile.mkdtemp(prefix=".asr-previous-", dir=asset_dir))
            backup.rmdir()
            destination.replace(backup)
        try:
            stage.replace(destination)
        except BaseException:
            if backup is not None:
                backup.replace(destination)
            raise
        # Keep previous incomplete/custom files recoverable instead of discarding them.
        if backup is not None:
            print("Previous pack retained at " + str(backup))
    finally:
        if stage.exists():
            shutil.rmtree(stage)


def main():
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--asset-dir", type=Path, default=root / "app/src/main/assets")
    parser.add_argument("--archive", type=Path, help="Use an already downloaded, pinned archive")
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    manifest = json.loads((root / "scripts/voice-model-artifacts.json").read_text())
    assert Path(manifest["pack"]).name == manifest["pack"]
    assert all(Path(item["name"]).name == item["name"] for item in manifest["files"])
    if complete(args.asset_dir / manifest["pack"], manifest):
        print("Pinned ASR pack verified: four files, " + str(sum(i["bytes"] for i in manifest["files"])) + " bytes")
        return
    if args.verify_only:
        raise SystemExit("ASR pack is absent or fails integrity verification")
    if args.offline and args.archive is None:
        raise SystemExit("Offline restoration requires --archive")
    cache = Path(os.environ.get("XDG_CACHE_HOME", str(Path.home() / ".cache"))) / "meowmba/voice-artifacts"
    archive = args.archive or download(manifest, cache)
    restore(manifest, args.asset_dir, archive)
    print("Pinned ASR pack restored and verified")


if __name__ == "__main__":
    main()
