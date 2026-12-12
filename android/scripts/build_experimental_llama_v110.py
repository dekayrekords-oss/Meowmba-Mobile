#!/usr/bin/env python3
"""Build an isolated experimental llama.cpp v1.1.0 arm64-v8a benchmark harness.

Strictly separate from the production b11960 runtime: outputs go under
work/experimental-llama-v110/ and never touch app/src/main/cpp/local_inference/,
app/build/generated/localInference/, or config/release-pins.json.
"""

from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
WORK = ROOT / "work/experimental-llama-v110"
TAG = "v1.1.0"
COMMIT = "171527522610996f5f0acf12334e185156ca8f44"
TARBALL_URL = f"https://codeload.github.com/ggml-org/llama.cpp/tar.gz/{COMMIT}"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_archive(archive: Path, fetch: bool) -> Path:
    if archive.is_file():
        return archive
    if not fetch:
        raise SystemExit(
            f"Archive not staged at {archive}. Pass --fetch to download {TARBALL_URL} "
            "or supply --archive /path/to/llama.cpp-v1.1.0.tar.gz."
        )
    archive.parent.mkdir(parents=True, exist_ok=True)
    part = archive.with_suffix(".tar.gz.part")
    urllib.request.urlretrieve(TARBALL_URL, part)
    part.replace(archive)
    return archive


def extract_archive(archive: Path, source_dir: Path) -> Path:
    if source_dir.is_dir() and (source_dir / "CMakeLists.txt").is_file():
        return source_dir
    source_dir.parent.mkdir(parents=True, exist_ok=True)
    prefix = f"llama.cpp-{COMMIT}"
    staging = source_dir.parent / f".extract-{COMMIT}"
    if staging.exists():
        shutil.rmtree(staging)
    staging.mkdir(parents=True)
    with tarfile.open(archive, "r:gz") as tar:
        for member in tar.getmembers():
            p = Path(member.name)
            if p.is_absolute() or ".." in p.parts or not p.parts or p.parts[0] != prefix:
                raise RuntimeError(f"Unsafe archive entry: {member.name}")
        tar.extractall(staging, filter="data")
    extracted = staging / prefix
    if not extracted.is_dir():
        raise RuntimeError(f"Expected top directory {prefix} inside archive")
    if source_dir.exists():
        shutil.rmtree(source_dir)
    extracted.rename(source_dir)
    shutil.rmtree(staging, ignore_errors=True)
    return source_dir


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work-dir", type=Path, default=WORK)
    parser.add_argument("--archive", type=Path, default=None)
    parser.add_argument("--sdk", type=Path, default=Path(os.environ.get("ANDROID_HOME", "/opt/development/Library/Android/sdk")))
    parser.add_argument("--jobs", type=int, default=4)
    parser.add_argument("--fetch", action="store_true", help="Download official llama.cpp v1.1.0 tarball if absent")
    parser.add_argument("--prepare-only", action="store_true", help="Verify/extract source without compiling")
    parser.add_argument("--dry-run", action="store_true", help="Print planned CMake configuration and exit")
    args = parser.parse_args()

    work = args.work_dir.resolve()
    archive = (args.archive or (work / f"llama.cpp-{TAG}.tar.gz")).resolve()
    source_dir = work / f"src-{TAG}"
    build_dir = work / "build-arm64"
    out_dir = work / "bin-arm64"

    ndk = args.sdk / "ndk/27.0.12077973"
    cmake = args.sdk / "cmake/3.22.1/bin/cmake"
    ninja = args.sdk / "cmake/3.22.1/bin/ninja"

    cfg_cmd = [
        str(cmake),
        "-S", str(source_dir),
        "-B", str(build_dir),
        "-G", "Ninja",
        f"-DCMAKE_MAKE_PROGRAM={ninja}",
        f"-DCMAKE_TOOLCHAIN_FILE={ndk / 'build/cmake/android.toolchain.cmake'}",
        "-DANDROID_ABI=arm64-v8a",
        "-DANDROID_PLATFORM=android-31",
        "-DANDROID_STL=c++_static",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DBUILD_SHARED_LIBS=OFF",
        "-DGGML_NATIVE=OFF",
        "-DGGML_CPU_ARM_ARCH=armv8-a",
        "-DLLAMA_BUILD_COMMON=ON",
        "-DLLAMA_BUILD_MTMD=ON",
        "-DLLAMA_BUILD_TOOLS=ON",
        "-DLLAMA_BUILD_TESTS=OFF",
        "-DLLAMA_BUILD_EXAMPLES=OFF",
        "-DLLAMA_OPENSSL=OFF",
        f"-DLLAMA_BUILD_COMMIT={COMMIT}",
    ]
    build_cmd = [
        str(cmake),
        "--build", str(build_dir),
        "--target", "llama-cli", "llama-bench",
        "--parallel", str(max(1, min(8, args.jobs))),
    ]

    if args.dry_run:
        print(json.dumps({
            "status": "DRY_RUN",
            "tag": TAG,
            "commit": COMMIT,
            "tarball_url": TARBALL_URL,
            "archive": str(archive),
            "source_dir": str(source_dir),
            "build_dir": str(build_dir),
            "out_dir": str(out_dir),
            "configure": cfg_cmd,
            "build": build_cmd,
            "production_touched": False,
        }, indent=2))
        return

    ensure_archive(archive, args.fetch)
    extract_archive(archive, source_dir)
    if args.prepare_only:
        print(json.dumps({
            "status": "PREPARED",
            "tag": TAG,
            "commit": COMMIT,
            "archive_sha256": sha256_file(archive),
            "source_dir": str(source_dir),
        }, indent=2))
        return

    if not cmake.is_file() or not ninja.is_file() or not ndk.is_dir():
        raise SystemExit(f"Android NDK r27 / CMake 3.22.1 not found under {args.sdk}")

    env = os.environ.copy()
    for var in ("CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS"):
        env.pop(var, None)

    build_dir.mkdir(parents=True, exist_ok=True)
    subprocess.run(cfg_cmd, check=True, env=env)
    subprocess.run(build_cmd, check=True, env=env)

    out_dir.mkdir(parents=True, exist_ok=True)
    receipt = {
        "status": "BUILT_EXPERIMENTAL_V110",
        "tag": TAG,
        "commit": COMMIT,
        "archive_sha256": sha256_file(archive),
        "binaries": [],
    }
    for name in ("llama-cli", "llama-bench"):
        cand = next((p for p in build_dir.rglob(name) if p.is_file() and os.access(p, os.X_OK)), None)
        if cand:
            dest = out_dir / name
            shutil.copy2(cand, dest)
            receipt["binaries"].append({"name": name, "path": str(dest), "sha256": sha256_file(dest)})
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    main()
