#!/usr/bin/env python3
"""Build the production CPU backend from pinned, completely verified sources.

This script performs no network access or tool installation. Supply the official
cached archive using --archive, or stage it at third_party/source-archives/.
Gradle may consume --output-dir as generated JNI output after this task succeeds.
"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import tarfile
import tempfile
import time
from verify_local_inference import verify, source_fingerprint

ROOT = Path(__file__).resolve().parents[1]
NATIVE = ROOT / "app/src/main/cpp/local_inference"
PIN = "8642541b255bfb5dc39cd351a178be09013a55d6"
ARCHIVE_SHA = "1688a167a8edd9499cdd0c19b8bd044f0fa184b466981977bbf2222d884953a4"
ARCHIVE_BYTES = 38685236

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def verify_source(source):
    manifest = json.loads((NATIVE / "upstream-files.json").read_text())
    actual = {}
    for path in source.rglob("*"):
        if path.is_symlink():
            raise RuntimeError("Linked upstream source is forbidden")
        if path.is_file():
            actual[path.relative_to(source).as_posix()] = digest(path)
    if actual != manifest:
        raise RuntimeError("Upstream source does not match the complete official manifest")
    return len(manifest)

def prepare_source(archive, source):
    if source.exists():
        return verify_source(source)
    if archive.stat().st_size != ARCHIVE_BYTES or digest(archive) != ARCHIVE_SHA:
        raise RuntimeError("Pinned official source archive failed size/SHA-256 verification")
    source.parent.mkdir(parents=True, exist_ok=True)
    prefix = "llama.cpp-" + PIN
    with tempfile.TemporaryDirectory(prefix="llama-verified-", dir=source.parent) as temporary:
        folder = Path(temporary)
        with tarfile.open(archive, "r:gz") as tar:
            entries = tar.getmembers()
            if len(entries) > 10000 or sum(item.size for item in entries) > 512 * 1024 * 1024:
                raise RuntimeError("Pinned source archive exceeds extraction bounds")
            for item in entries:
                path = Path(item.name)
                if path.is_absolute() or ".." in path.parts or not path.parts or path.parts[0] != prefix or not (item.isfile() or item.isdir()):
                    raise RuntimeError("Unsafe upstream archive entry")
            tar.extractall(folder, filter="data")
        count = verify_source(folder / prefix)
        (folder / prefix).rename(source)
    return count

def main():
    global NATIVE
    parser = argparse.ArgumentParser()
    parser.add_argument("--native-dir", type=Path, default=NATIVE)
    parser.add_argument("--archive", type=Path, default=ROOT / "third_party/source-archives" / ("llama.cpp-" + PIN + ".tar.gz"))
    parser.add_argument("--source-dir", type=Path, default=ROOT / "app/build/localInference/source" / PIN)
    parser.add_argument("--build-dir", type=Path, default=ROOT / "app/build/localInference/cmake-arm64")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "app/build/generated/localInference/jniLibs")
    parser.add_argument("--sdk", type=Path, default=Path(os.environ.get("ANDROID_HOME", "/opt/development/Library/Android/sdk")))
    parser.add_argument("--jobs", type=int, default=2)
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--manifest", type=Path)
    args = parser.parse_args()
    if not args.native_dir.is_dir() or args.native_dir.is_symlink():
        raise RuntimeError("Native source directory is absent or linked")
    NATIVE = args.native_dir.resolve()
    historical = args.build_dir / "HISTORICAL_VERIFY_ONLY.json"
    if historical.exists() and not args.verify_only:
        raise RuntimeError("Historical QA graph is verification-only; never reconfigure or build it")
    if args.jobs not in range(1, 5):
        raise RuntimeError("Use between one and four native build workers")
    manifest_path = args.manifest or args.output_dir / "native-manifest.json"
    library = args.build_dir / "libmeow_lfm3_jni.so"
    output = args.output_dir / "arm64-v8a/libmeow_lfm3_jni.so"
    ndk = args.sdk / "ndk/27.0.12077973"
    if args.verify_only:
        old = json.loads(manifest_path.read_text())
        count = verify_source(args.source_dir.resolve())
        files, fingerprint = source_fingerprint(NATIVE)
        if (old["runtime_commit"] != PIN or old["cpu_profile"] != "armv8-a" or
                old["native_source_fingerprint"] != fingerprint or
                digest(output) != old["library_sha256"]):
            raise RuntimeError("Native output/source manifest changed; rebuild and reconfigure before packaging")
        evidence = json.loads((args.build_dir / "portable-verification.json").read_text())
        if (evidence["native_source_fingerprint"] != fingerprint or
                evidence["native_source_files"] != files):
            raise RuntimeError("Build evidence does not match the selected native source snapshot")
        if historical.exists():
            binding = json.loads(historical.read_text())
            expected = {"purpose": "HISTORICAL_QA_GRAPH_VERIFY_ONLY_DO_NOT_BUILD",
                        "native_source_fingerprint": fingerprint, "native_source_files": files,
                        "library_sha256": digest(output), "unstripped_sha256": digest(library),
                        "compile_commands_sha256": digest(args.build_dir / "compile_commands.json"),
                        "CMakeCache_sha256": digest(args.build_dir / "CMakeCache.txt"),
                        "portable_verification_sha256": digest(args.build_dir / "portable-verification.json"),
                        "production_native_build_sha256": digest(args.build_dir / "production-native-build.json")}
            if any(binding.get(key) != value for key, value in expected.items()):
                raise RuntimeError("Historical QA graph/source/output binding changed")
        # Recheck the exact original build evidence without modifying output.
        static = verify(output, args.build_dir, ndk, NATIVE)
        if historical.exists() and binding["build_id"] != static["build_id"]:
            raise RuntimeError("Historical QA build identity changed")
        print(json.dumps(dict(status="PASS_VERIFY_ONLY", source_files_verified=count,
                             native_source_fingerprint=fingerprint, library_sha256=digest(output),
                             exports=len(static["exports"]), manifest=str(manifest_path.resolve())), indent=2))
        return
    count = prepare_source(args.archive.resolve(), args.source_dir.resolve())
    args.build_dir.mkdir(parents=True, exist_ok=True)
    receipt = dict(status="SOURCE_VERIFIED", started=time.time(), runtime_commit=PIN,
                   source_files_verified=count, source_archive_sha256=ARCHIVE_SHA,
                   source_dir=str(args.source_dir.resolve()), cpu_profile="armv8-a", phone_actions=0)
    journal = args.build_dir / "production-native-build.json"
    journal.write_text(json.dumps(receipt, indent=2) + "\n")
    if args.prepare_only:
        print(json.dumps(receipt, indent=2)); return
    cmake = args.sdk / "cmake/3.22.1/bin/cmake"
    ninja = args.sdk / "cmake/3.22.1/bin/ninja"
    environment = os.environ.copy()
    for name in ("CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS"):
        environment.pop(name, None)
    commands = [
        [str(cmake), "-S", str(NATIVE), "-B", str(args.build_dir.resolve()), "-G", "Ninja",
         "-DCMAKE_MAKE_PROGRAM=" + str(ninja), "-DCMAKE_TOOLCHAIN_FILE=" + str(ndk / "build/cmake/android.toolchain.cmake"),
         "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-31", "-DANDROID_STL=c++_static",
         "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_EXPORT_COMPILE_COMMANDS=ON",
         "-DMEOW_LLAMA_SOURCE_DIR=" + str(args.source_dir.resolve())],
        [str(cmake), "--build", str(args.build_dir.resolve()), "--target", "meow_lfm3_jni", "--parallel", str(args.jobs)],
    ]
    for index, command in enumerate(commands):
        receipt.update(status="CONFIGURING" if index == 0 else "BUILDING", command=command)
        journal.write_text(json.dumps(receipt, indent=2) + "\n")
        with (args.build_dir / ("configure.log" if index == 0 else "build.log")).open("w") as log:
            process = subprocess.Popen(command, cwd=ROOT, env=environment, stdout=log, stderr=subprocess.STDOUT)
            receipt["pid"] = process.pid
            journal.write_text(json.dumps(receipt, indent=2) + "\n")
            code = process.wait(timeout=1800)
        if code:
            receipt.update(status="FAIL", exit_code=code, finished=time.time())
            journal.write_text(json.dumps(receipt, indent=2) + "\n")
            raise SystemExit(code)
    verify_source(args.source_dir.resolve())
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(".so.part")
    shutil.copy2(library, temporary)
    strip = ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-strip"
    subprocess.run([str(strip), "--strip-unneeded", str(temporary)], check=True)
    static = verify(temporary, args.build_dir, ndk, NATIVE)
    temporary.replace(output)
    (args.build_dir / "portable-verification.json").write_text(json.dumps(static, indent=2) + "\n")
    manifest = dict(schema_version=1, jni_api_version=2, runtime_commit=PIN,
                    upstream_manifest_sha256=digest(NATIVE / "upstream-files.json"),
                    source_archive_sha256=ARCHIVE_SHA, cpu_profile="armv8-a", abi="arm64-v8a",
                    android_api=31, library="arm64-v8a/libmeow_lfm3_jni.so",
                    library_sha256=digest(output), library_bytes=output.stat().st_size,
                    native_source_fingerprint=static["native_source_fingerprint"],
                    jni_exports=static["exports"], load_alignments=static["load_alignments"])
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    receipt.update(status="PASS_BUILT_FROM_PINNED_PRODUCTION_SOURCE", artifact=str(output.resolve()),
                   sha256=digest(output), bytes=output.stat().st_size, finished=time.time(),
                   native_source_fingerprint=static["native_source_fingerprint"],
                   manifest=str(manifest_path.resolve()), static_verification_passed=True)
    journal.write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt, indent=2))

if __name__ == "__main__":
    main()
