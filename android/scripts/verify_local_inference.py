#!/usr/bin/env python3
"""Static checks for the exact portable production JNI build, not device QA."""
from pathlib import Path
import hashlib
import json
import re
import shlex
import struct
import subprocess

FORBIDDEN_MACROS = (
    "__ARM_FEATURE_DOTPROD", "__ARM_FEATURE_MATMUL_INT8",
    "__ARM_FEATURE_FP16_VECTOR_ARITHMETIC", "__ARM_FEATURE_FP16_SCALAR_ARITHMETIC",
    "__ARM_FEATURE_SVE", "__ARM_FEATURE_SVE2", "__ARM_FEATURE_SME",
)

def source_fingerprint(native):
    files = {path.relative_to(native).as_posix(): hashlib.file_digest(path.open("rb"), "sha256").hexdigest()
             for path in sorted(native.rglob("*")) if path.is_file()}
    canonical = json.dumps(files, sort_keys=True, separators=(",", ":")).encode()
    return files, hashlib.sha256(canonical).hexdigest()

def initializer_targets(library, symbols):
    raw = library.read_bytes()
    if raw[:6] != b"\x7fELF\x02\x01":
        raise RuntimeError("Expected little-endian ELF64")
    offset = struct.unpack_from("<Q", raw, 40)[0]
    size, count, names_index = struct.unpack_from("<HHH", raw, 58)
    sections = [struct.unpack_from("<IIQQQQIIQQ", raw, offset + index * size) for index in range(count)]
    strings = sections[names_index]
    names = raw[strings[4]:strings[4] + strings[5]]
    name = lambda section: names[section[0]:].split(b"\0", 1)[0].decode()
    arrays = [section for section in sections if name(section) == ".init_array"]
    if len(arrays) != 1:
        raise RuntimeError("Expected one bounded initializer array")
    array = arrays[0]
    targets = {struct.unpack_from("<Q", raw, position)[0]
               for position in range(array[4], array[4] + array[5], 8)} - {0, 2**64 - 1}
    for section in sections:
        if section[1] == 4:  # SHT_RELA
            for position in range(section[4], section[4] + section[5], section[9]):
                address, info, addend = struct.unpack_from("<QQq", raw, position)
                if array[3] <= address < array[3] + array[5]:
                    if info & 0xffffffff != 1027:  # R_AARCH64_RELATIVE
                        raise RuntimeError("Unreviewed initializer relocation")
                    targets.add(addend)
    return [dict(address=hex(target), symbol=symbols.get(target, "unlabelled")) for target in sorted(targets)]

def verify(library, build_dir, ndk, native):
    tools = ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin"
    execute = lambda args, **kwargs: subprocess.check_output(args, text=True, **kwargs)
    commands = json.loads((build_dir / "compile_commands.json").read_text())
    for item in commands:
        args = shlex.split(item["command"]) if "command" in item else item["arguments"]
        for arg in args:
            if arg.startswith("-march=") and arg != "-march=armv8-a":
                raise RuntimeError("Non-baseline architecture flag: " + arg)
            if arg.startswith("-mcpu=") and arg != "-mcpu=generic":
                raise RuntimeError("Non-baseline CPU flag: " + arg)
            if any(feature in arg for feature in ("+dotprod", "+fp16", "+i8mm", "+sve", "+sme")):
                raise RuntimeError("Optional CPU feature in compile command")
            if arg.startswith("-D__ARM_FEATURE"):
                raise RuntimeError("Manual ARM feature macro is forbidden")
    macros = execute([str(tools / "aarch64-linux-android31-clang"), "-march=armv8-a", "-dM", "-E", "-x", "c", "-"], input="")
    if any(re.search(r"^#define " + re.escape(macro) + r"\b", macros, re.M) for macro in FORBIDDEN_MACROS):
        raise RuntimeError("Baseline target unexpectedly defines optional arithmetic ISA macros")
    (build_dir / "portable-target-macros.txt").write_text(macros)
    dynamic = execute([str(tools / "llvm-nm"), "-D", "--defined-only", str(library)])
    exports = [line.split()[-1] for line in dynamic.splitlines() if line.split()]
    if len(exports) != 12 or any(not name.startswith("Java_com_example_meowmba_core_agent_Lfm3Native_") for name in exports):
        raise RuntimeError("JNI export boundary changed")
    if "Java_com_example_meowmba_core_agent_Lfm3Native_nativeOpenTextProfile" not in exports:
        raise RuntimeError("Registered text-profile JNI entry point is missing")
    segments = execute([str(tools / "llvm-readelf"), "-lW", str(library)])
    alignments = [int(line.split()[-1], 0) for line in segments.splitlines() if line.strip().startswith("LOAD ")]
    if not alignments or any(value < 16384 for value in alignments):
        raise RuntimeError("16KB LOAD alignment check failed")
    needed = execute([str(tools / "llvm-readelf"), "-d", str(library)])
    if "libc++_shared.so" in needed:
        raise RuntimeError("Unexpected shared C++ runtime dependency")
    dump = execute([str(tools / "llvm-objdump"), "-d", "--no-show-raw-insn",
                    "--mattr=+fullfp16,+dotprod,+i8mm,+sve,+sve2,+sme", str(library)])
    # Baseline FCVT half-format conversions are allowed. FP16 arithmetic,
    # DOTPROD/I8MM/BF16/SVE/SME are not compiled in this profile. NDK outline
    # LSE atomics retain their own runtime dispatch; they are not blanket-banned.
    bad = []
    for line in dump.splitlines():
        match = re.match(r"\s*([0-9a-f]+):\s+([a-z][a-z0-9.]*)\s*(.*)", line)
        if not match:
            continue
        mnemonic, operands = match[2], match[3]
        forbidden = mnemonic in {"sdot", "udot", "smmla", "ummla", "usmmla", "bfdot", "bfmmla", "bfcvt", "bfcvtn", "bfcvtn2", "fmlal", "fmlal2", "fmlsl", "fmlsl2", "smstart", "smstop", "fmopa", "smopa", "umopa"}
        forbidden |= bool(re.search(r"\b(?:z[0-9]+|p[0-9]+)\b", operands))
        forbidden |= bool(re.fullmatch(r"f(?:add|sub|mul|mla|mls|div|max|min|maxnm|minnm|sqrt|recpe|rsqrte|recps|rsqrts|neg|abs|cmp|ccmp|csel|rint[a-z]*)", mnemonic) and re.search(r"(?:\.[48]h\b|\bh[0-9]+\b)", operands))
        if forbidden:
            bad.append(line.strip())
    (build_dir / "portable-disassembly.txt").write_text(dump)
    if bad:
        raise RuntimeError("Optional ISA instruction in portable output: " + str(bad[:5]))
    unstripped = build_dir / "libmeow_lfm3_jni.so"
    def build_id(path):
        notes = execute([str(tools / "llvm-readelf"), "-n", str(path)])
        matches = re.findall(r"Build ID: ([0-9a-f]+)", notes)
        if len(matches) != 1:
            raise RuntimeError("Missing or ambiguous native build ID")
        return matches[0]
    identity = build_id(library)
    if build_id(unstripped) != identity:
        raise RuntimeError("Unstripped symbol evidence belongs to a different native build")
    nm = execute([str(tools / "llvm-nm"), "-n", "--defined-only", str(unstripped)])
    symbols = {int(parts[0], 16): " ".join(parts[2:]) for line in nm.splitlines() if len(parts := line.split()) >= 3 and re.fullmatch(r"[0-9a-fA-F]+", parts[0])}
    initializers = initializer_targets(library, symbols)
    files, fingerprint = source_fingerprint(native)
    return dict(status="PASS_STATIC_PORTABLE_BUILD", cpu_profile="armv8-a", compile_translation_units=len(commands),
                optional_arithmetic_macros_absent=True, forbidden_instruction_count=0, exports=exports,
                load_alignments=alignments, no_shared_cpp_runtime=True, initializer_targets=initializers,
                native_source_files=files, native_source_fingerprint=fingerprint,
                build_id=identity, unstripped_sha256=hashlib.file_digest(unstripped.open("rb"), "sha256").hexdigest(),
                physical_old_cpu_validation=False, inference_or_memory_validation=False)
