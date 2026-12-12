#!/usr/bin/env python3
"""Verify the isolated 229 QA inputs or a built QA APK; never install anything.

For an APK, pass the installed Android SDK's apkanalyzer executable. The manifest
is read from that exact APK in this operation, never from an XML sidecar.
Certificate verification remains a separate apksigner check against the existing
authorized debug certificate.
"""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET
import zipfile


QA_ID = "com.example.meowmba.test229fix"
QA_LABEL = "Meow QA Memory Fit 1"
ANDROID = "{http://schemas.android.com/apk/res/android}"
SOURCE_AAB_SHA256 = "3d1957f4b256c16c8f4fe976cc67ad24eed53844812dff52d48a350f7439f891"
NATIVE = {
    "libmeow_cpu_features.so": (4040, "e73d94747df67358d51e540700b9a9c037e7e1bd84a4caf0d558a1cdf4c9a563"),
    "libneedle_jni_bridge.so": (2029400, "e1085b86d5007a77c7589e44a6a63a82ff83fc3ad8db57ad06de3d87c2f1f97e"),
    "libsd_jni_bridge.so": (56475824, "581785417b22e2c6f6a9bf80904baf6c282a2709e9280583018a3398e296c96a"),
}
BASIC = (497516544, "7900eb4e7362d88c58782c6f9999bb7a129e03544aa98b8f338ea0cc5d8c22c1")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        result.update(block)
    return result.hexdigest()


def verify_native(directory):
    require(directory.is_dir() and not directory.is_symlink(), "Native root must be a real directory")
    abi = directory / "arm64-v8a"
    require(abi.is_dir() and not abi.is_symlink(), "Expected arm64-v8a native directory")
    files = list(directory.rglob("*.so"))
    require({p.relative_to(directory).as_posix() for p in files} == {
        "arm64-v8a/" + name for name in NATIVE
    }, "QA native directory must contain exactly the three pinned arm64 bridges")
    verified = []
    for name, (size, sha) in NATIVE.items():
        path = abi / name
        require(path.is_file() and not path.is_symlink(), "Native entry must be a real file: " + name)
        require(path.stat().st_size == size, "Native size mismatch: " + name)
        with path.open("rb") as source:
            require(digest(source) == sha, "Native SHA-256 mismatch: " + name)
        verified.append(name)
    return verified


def verify_manifest(xml):
    root = ET.fromstring(xml)
    require(root.get("package") == QA_ID, "APK must use the unused, dedicated QA package")
    require(root.get(ANDROID + "versionCode") == "229", "Unexpected QA versionCode")
    require(root.get(ANDROID + "versionName") == "2.0.14-qa229-r3", "Unexpected QA versionName")
    app = root.find("application")
    require(app is not None and app.get(ANDROID + "testOnly") == "true", "QA APK must be test-only")
    require(app.get(ANDROID + "debuggable") != "true", "Use the release-profile QA APK")
    require(app.get(ANDROID + "label") == QA_LABEL, "QA label must be conspicuous and literal")
    main = [a for a in app.findall("activity") if a.get(ANDROID + "name") in {
        ".MainActivity", "com.example.meowmba.MainActivity"
    }]
    require(len(main) == 1 and main[0].get(ANDROID + "label") == QA_LABEL, "Launcher label must identify QA")
    permissions = {p.get(ANDROID + "name") for p in root.findall("uses-permission")}
    forbidden = {"android.permission." + name for name in [
        "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
        "READ_MEDIA_VISUAL_USER_SELECTED", "ACCESS_BACKGROUND_LOCATION",
    ]}
    require(not permissions & forbidden, "QA must retain the public permission boundary")
    require(not any((s.get(ANDROID + "name") or "").endswith(".MeowAccessibilityService")
                   for s in app.findall("service")), "Autonomous Accessibility must remain absent")
    for provider in app.findall("provider"):
        authorities = provider.get(ANDROID + "authorities", "")
        if "meowmba" in authorities:
            require(authorities.startswith(QA_ID + "."), "Provider authorities must be isolated")
    return QA_ID


def verify_apk(path):
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        require(len(names) == len(archive.namelist()), "Duplicate APK archive entries are forbidden")
        for name, (size, sha) in NATIVE.items():
            entry = "lib/arm64-v8a/" + name
            require(archive.getinfo(entry).file_size == size, "Packaged native size mismatch: " + name)
            with archive.open(entry) as source:
                require(digest(source) == sha, "Packaged native hash mismatch: " + name)
        entry = "assets/basic_chat/qwen3_0_6b_mixed_int4.litertlm"
        require(archive.getinfo(entry).file_size == BASIC[0], "QA APK must contain the pinned Basic model")
        with archive.open(entry) as source:
            require(digest(source) == BASIC[1], "Packaged Basic model hash mismatch")
        for legal in ["LICENSE.txt", "NOTICE.txt", "provenance.json"]:
            require(archive.getinfo("assets/basic_chat/" + legal).file_size > 0, "Missing Basic legal/provenance asset")
        require("assets/whistle/whistle.cact" in names, "Bundled offline speech is missing")
    return path.stat().st_size


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-dir", type=Path)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--apkanalyzer", type=Path)
    parser.add_argument("--save-manifest", type=Path)
    args = parser.parse_args()
    if not args.native_dir and not args.apk:
        parser.error("Choose --native-dir or --apk with --apkanalyzer")
    if bool(args.apk) != bool(args.apkanalyzer):
        parser.error("APK verification requires the installed --apkanalyzer executable")
    if args.save_manifest and not args.apk:
        parser.error("--save-manifest requires --apk")
    result = {"qa_package": QA_ID, "source_aab_sha256": SOURCE_AAB_SHA256}
    if args.native_dir:
        result["verified_native_inputs"] = verify_native(args.native_dir)
    if args.apk:
        require(args.apkanalyzer.is_file(), "apkanalyzer must be an existing installed SDK tool")
        with args.apk.open("rb") as source:
            apk_sha = digest(source)
        manifest = subprocess.check_output(
            [str(args.apkanalyzer), "manifest", "print", str(args.apk)], text=True)
        result["verified_manifest_package"] = verify_manifest(manifest)
        result["verified_apk_bytes"] = verify_apk(args.apk)
        with args.apk.open("rb") as source:
            require(digest(source) == apk_sha, "APK changed during verification")
        result["apk_sha256"] = apk_sha
        result["manifest_sha256"] = hashlib.sha256(manifest.encode("utf-8")).hexdigest()
        if args.save_manifest:
            args.save_manifest.write_text(manifest, encoding="utf-8")
        result["certificate_check"] = "Required separately with apksigner; not performed here"
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
