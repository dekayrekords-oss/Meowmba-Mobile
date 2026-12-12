#!/usr/bin/env python3
"""Verify a pinned production local-inference AAB without extracting models.

Unsigned success is deliberately NOT_UPLOAD_READY. This supplements bundletool
validation and check_release_bundle.py; it does not establish device quality,
license eligibility, memory admission or an approved rollout.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path, PurePosixPath
from typing import Callable

ANDROID = "{http://schemas.android.com/apk/res/android}"
DIST = "{http://schemas.android.com/apk/distribution}"
SCHEMA = "meow-local-inference-release-v1"
PACKAGE = "com.meow.meowmba"
KNOWN_QA_CERT = "7360cbd701d0243073c3666d3422009e405472d8208a31f881beffc8eebfd7b4"
FORBIDDEN_PERMISSIONS = {
    "android.permission." + name for name in (
        "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
        "READ_MEDIA_VISUAL_USER_SELECTED", "ACCESS_BACKGROUND_LOCATION",
    )
}
FORBIDDEN_SERVICES = {"com.example.meowmba.core.access.MeowAccessibilityService"}
ROLES = {"model", "projector", "license", "notice", "provenance", "template", "native", "other"}


class VerificationError(ValueError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise VerificationError(message)


def sha256_stream(stream) -> str:
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(chunk)
    return digest.hexdigest()


def valid_path(name: str) -> bool:
    p = PurePosixPath(name)
    return bool(name) and not p.is_absolute() and "\\" not in name and "\x00" not in name and (
        all(part not in ("", ".", "..") for part in name.rstrip("/").split("/")))


def validate_pins(pins: dict) -> dict[str, dict]:
    require(isinstance(pins,dict), "Release pins must be a JSON object")
    require(pins.get("schema") == SCHEMA, "Unknown release-pin schema")
    require(pins.get("application_id") == PACKAGE, "Pins must target the existing production package")
    code, previous = pins.get("version_code"), pins.get("previous_version_code")
    require(type(code) is int and type(previous) is int and code > previous >= 229,
            "Production version must advance the verified existing release")
    require(isinstance(pins.get("version_name"), str) and bool(pins["version_name"]), "Missing exact version name")
    require(type(pins.get("min_sdk")) is int and type(pins.get("target_sdk")) is int,
            "Exact SDK pins are required")
    permissions = pins.get("expected_permissions")
    require(isinstance(permissions, list) and len(permissions) == len(set(permissions)) and
            all(isinstance(x, str) for x in permissions), "Expected permissions must be an explicit unique list")
    require(not (set(permissions) & FORBIDDEN_PERMISSIONS), "Pins cannot authorize forbidden public permissions")
    attributes = pins.get("expected_permission_attributes", {})
    require(isinstance(attributes,dict) and set(attributes) <= set(permissions) and
            all(isinstance(row,dict) and all(isinstance(k,str) and isinstance(v,str) and k != "name"
                                           for k,v in row.items()) for row in attributes.values()),
            "Invalid permission attribute pins")
    cert = pins.get("upload_certificate_sha256", "")
    require(isinstance(cert, str) and bool(re.fullmatch("[0-9a-f]{64}", cert)), "Missing exact upload certificate pin")
    require(cert != KNOWN_QA_CERT, "The QA/debug certificate cannot be a production upload pin")
    rows = pins.get("entries")
    require(isinstance(rows, list) and bool(rows), "No packaged payload pins supplied")
    entries: dict[str, dict] = {}
    for row in rows:
        require(isinstance(row, dict), "Invalid entry pin")
        name = row.get("path", "")
        require(isinstance(name, str) and valid_path(name) and not name.endswith("/") and "/" in name,
                "Invalid pinned archive path")
        require(name not in entries, "Duplicate pinned path: " + name)
        require(type(row.get("bytes")) is int and 0 < row["bytes"] <= 12 * 1024 ** 3,
                "Invalid size pin: " + name)
        require(isinstance(row.get("sha256"), str) and bool(re.fullmatch("[0-9a-f]{64}", row["sha256"])),
                "Invalid digest pin: " + name)
        require(row.get("role") in ROLES, "Unknown payload role: " + name)
        require(row.get("compression", "any") in ("any", "stored"), "Unknown compression policy")
        if row["role"] == "model":
            expected = row.get("gguf", {})
            require(isinstance(expected, dict) and bool(expected.get("architecture")) and
                    bool(re.fullmatch("[0-9a-f]{64}", expected.get("chat_template_sha256", ""))),
                    "A model requires architecture and embedded template pins: " + name)
        if row["role"] == "projector":
            require(isinstance(row.get("gguf"),dict) and bool(row["gguf"].get("architecture")),
                    "A projector requires its GGUF architecture pin: " + name)
        if row["role"] == "native":
            require(bool(re.fullmatch(r"base/lib/arm64-v8a/[A-Za-z0-9._-]+\.so",name)),
                    "Unexpected native module/ABI path: " + name)
            exports = row.get("required_exports")
            require(isinstance(exports, list) and bool(exports) and all(isinstance(x, str) for x in exports),
                    "Native JNI export pins are required: " + name)
        entries[name] = row
    bundles = pins.get("bundles")
    require(isinstance(bundles, list) and bool(bundles), "Complete bundled model sets must be declared")
    ids = set()
    for bundle in bundles:
        require(isinstance(bundle,dict), "Invalid bundled-profile declaration")
        identifier = bundle.get("id")
        require(isinstance(identifier, str) and bool(identifier) and identifier not in ids, "Duplicate/invalid bundle ID")
        ids.add(identifier)
        members = [row for row in rows if row.get("bundle_id") == identifier]
        required_roles = set(bundle.get("required_roles", []))
        require({"model", "license", "notice", "provenance"} <= required_roles <= ROLES,
                "Bundle must require model, license, notice and provenance: " + identifier)
        require(required_roles <= {row["role"] for row in members}, "Incomplete pinned bundle: " + identifier)
        require(sum(row["role"] == "model" for row in members) == 1, "Each bundled profile requires exactly one model")
    require(all(row.get("bundle_id") in ids for row in rows if row["role"] in ("model", "projector")),
            "Model/projector is outside a complete bundled set")
    model_hashes = [row["sha256"] for row in rows if row["role"] == "model"]
    require(len(model_hashes) == len(set(model_hashes)), "Redundant copies of the same model are pinned")
    model_modules = {name.split("/")[0] for name,row in entries.items() if row["role"] in ("model","projector")} - {"base"}
    module_types = pins.get("model_module_types",{})
    require(isinstance(module_types,dict) and set(module_types) == model_modules and
            all(value in ("asset-pack","ai-pack") for value in module_types.values()),
            "Each model module requires its exact asset-pack/ai-pack type pin")
    return entries


def verify_manifest(xml: str, pins: dict) -> dict:
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as error:
        raise VerificationError("Decoded base manifest is not XML") from error
    require(root.tag == "manifest", "Unexpected manifest root")
    require(root.get("package") == PACKAGE, "Candidate uses a QA or unexpected application ID")
    require(root.get(ANDROID + "versionCode") == str(pins["version_code"]), "Unexpected version code")
    require(root.get(ANDROID + "versionCodeMajor", "0") == "0", "Unexpected major version code")
    require(root.get(ANDROID + "versionName") == pins["version_name"], "Unexpected version name")
    app = root.find("application")
    require(app is not None, "Missing application declaration")
    require(app.get(ANDROID + "testOnly", "false").lower() in ("false", "0"), "testOnly application is forbidden")
    require(app.get(ANDROID + "debuggable", "false").lower() in ("false", "0"), "debuggable production application is forbidden")
    sdk = root.find("uses-sdk")
    require(sdk is not None and sdk.get(ANDROID + "minSdkVersion") == str(pins["min_sdk"]) and
            sdk.get(ANDROID + "targetSdkVersion") == str(pins["target_sdk"]), "Unexpected SDK declarations")
    permission_elements = [x for x in root if x.tag.startswith("uses-permission")]
    permission_rows = [x.get(ANDROID + "name", "") for x in permission_elements]
    require(all(permission_rows) and len(permission_rows) == len(set(permission_rows)), "Invalid duplicate permission declarations")
    permissions = set(permission_rows)
    require(not (permissions & FORBIDDEN_PERMISSIONS), "Forbidden public permission present")
    require(permissions == set(pins["expected_permissions"]), "Permissions differ from the reviewed public profile")
    expected_attributes = {name: {"_tag":"uses-permission", **pins.get("expected_permission_attributes",{}).get(name,{})}
                           for name in permissions}
    actual_attributes = {x.get(ANDROID+"name"): {"_tag":x.tag, **{
        key[len(ANDROID):] if key.startswith(ANDROID) else key: value
        for key,value in x.attrib.items() if key != ANDROID+"name"}} for x in permission_elements}
    require(actual_attributes == expected_attributes, "Permission scope attributes differ from the reviewed public profile")
    services = set()
    for service in app.findall("service"):
        name = service.get(ANDROID + "name", "")
        if name.startswith("."):
            name = "com.example.meowmba" + name  # Kotlin namespace is retained under production ID.
        services.add(name)
    require(not (services & FORBIDDEN_SERVICES), "Autonomous accessibility service is forbidden")
    return dict(package=PACKAGE, version_code=pins["version_code"], version_name=pins["version_name"],
                min_sdk=pins["min_sdk"], target_sdk=pins["target_sdk"], permissions=sorted(permissions),
                permission_attributes=actual_attributes, test_only=False, debuggable=False)


def verify_install_time_manifest(xml: str, module: str, expected_type: str) -> None:
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as error:
        raise VerificationError("Invalid decoded asset-pack manifest: " + module) from error
    declaration = root.find(DIST + "module")
    require(expected_type in ("asset-pack","ai-pack") and declaration is not None and
            declaration.get(DIST + "type") == expected_type,
            "Model module type differs from reviewed pack: " + module)
    delivery = declaration.find(DIST + "delivery")
    require(delivery is not None and delivery.find(DIST + "install-time") is not None and len(delivery) == 1,
            "First-launch bundled model is not install-time: " + module)


def read_gguf_metadata(stream) -> dict:
    """Read only bounded metadata, never tensor bytes or a model-sized allocation."""
    consumed = 0
    def read(size: int) -> bytes:
        nonlocal consumed
        require(0 <= size <= 32 * 1024 ** 2 and consumed + size <= 32 * 1024 ** 2, "GGUF metadata exceeds bound")
        data = stream.read(size)
        require(len(data) == size, "Truncated GGUF metadata")
        consumed += size
        return data
    def integer(fmt: str):
        return struct.unpack(fmt, read(struct.calcsize(fmt)))[0]
    def string(keep: bool = True):
        size = integer("<Q")
        require(size <= 1024 * 1024, "Oversized GGUF string")
        data = read(size)
        return data.decode("utf-8") if keep else None
    primitive = {0:"<B",1:"<b",2:"<H",3:"<h",4:"<I",5:"<i",6:"<f",7:"<?",10:"<Q",11:"<q",12:"<d"}
    def value(kind: int, keep: bool, depth: int = 0):
        require(depth < 4, "Nested GGUF array exceeds bound")
        if kind in primitive:
            parsed = integer(primitive[kind])
            return parsed if keep else None
        if kind == 8:
            return string(keep)
        if kind == 9:
            child, count = integer("<I"), integer("<Q")
            require(count <= 1_000_000, "Oversized GGUF metadata array")
            for _ in range(count):
                value(child, False, depth + 1)
            require(not keep, "Expected scalar GGUF metadata")
            return None
        raise VerificationError("Unknown GGUF metadata type")
    require(read(4) == b"GGUF", "Model/projector does not contain GGUF bytes")
    require(integer("<I") in (2,3), "Unsupported GGUF version")
    require(integer("<Q") <= 1_000_000, "Invalid GGUF tensor count")
    count = integer("<Q")
    require(count <= 4096, "Invalid GGUF metadata count")
    selected, keys = {}, set()
    for _ in range(count):
        key = string()
        require(key not in keys, "Duplicate GGUF metadata key")
        keys.add(key)
        keep = key in ("general.architecture", "tokenizer.chat_template")
        parsed = value(integer("<I"), keep)
        if keep:
            selected[key] = parsed
    return selected


def verify_elf(data: bytes, required_exports: list[str]) -> dict:
    require(len(data) >= 64 and data[:6] == b"\x7fELF\x02\x01", "Native library is not little-endian ELF64")
    require(struct.unpack_from("<HH", data, 16) == (3,183), "Native library is not Android arm64 ET_DYN")
    phoff, shoff = struct.unpack_from("<QQ", data, 32)
    phsize, phnum, shsize, shnum = struct.unpack_from("<HHHH", data, 54)
    require(phsize >= 56 and 0 < phnum <= 65535 and phoff + phsize * phnum <= len(data), "Invalid ELF program headers")
    require(shsize >= 64 and 0 < shnum <= 65535 and shoff + shsize * shnum <= len(data), "Invalid ELF section headers")
    alignments = []
    for index in range(phnum):
        row = struct.unpack_from("<IIQQQQQQ", data, phoff + index * phsize)
        if row[0] == 1:
            require(row[2] + row[5] <= len(data), "ELF load segment exceeds file")
            require(row[7] >= 16384 and row[7] & (row[7]-1) == 0, "Native library is not 16KB aligned")
            require(row[3] % row[7] == row[2] % row[7], "ELF load address/offset alignment is inconsistent")
            alignments.append(row[7])
    require(bool(alignments), "Native library has no load segment")
    sections = [struct.unpack_from("<IIQQQQIIQQ", data, shoff + i * shsize) for i in range(shnum)]
    exports = set()
    for section in sections:
        if section[1] != 11:
            continue
        require(section[9] >= 24 and section[5] % section[9] == 0 and section[4]+section[5] <= len(data), "Invalid ELF dynamic symbols")
        require(section[6] < len(sections), "Invalid ELF dynamic string-table link")
        strings = sections[section[6]]
        require(strings[4]+strings[5] <= len(data), "Invalid ELF dynamic string table")
        table = data[strings[4]:strings[4]+strings[5]]
        for offset in range(section[4], section[4]+section[5], section[9]):
            name, info, visibility, index, _, _ = struct.unpack_from("<IBBHQQ", data, offset)
            if index and info >> 4 in (1,2) and visibility & 3 in (0,3):
                require(name < len(table), "Invalid ELF export name")
                end = table.find(b"\0", name)
                require(end >= 0, "Unterminated ELF export name")
                exports.add(table[name:end].decode("utf-8"))
    require(set(required_exports) <= exports, "Missing required native JNI exports: " + ",".join(sorted(set(required_exports)-exports)))
    return dict(load_alignments=alignments, required_exports_verified=sorted(required_exports))


JAVA_SIGNATURE_VERIFIER = r'''
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import java.util.jar.*;
import javax.naming.ldap.*;
class VerifyPinnedJar {
 public static void main(String[] args) throws Exception {
  String expected=args[1]; int count=0;
  try(JarFile jar=new JarFile(args[0],true)) {
   var entries=jar.entries(); byte[] bytes=new byte[1024*1024];
   while(entries.hasMoreElements()) {
    var entry=entries.nextElement(); if(entry.isDirectory() || entry.getName().startsWith("META-INF/")) continue;
    try(var in=jar.getInputStream(entry)) { while(in.read(bytes)!=-1) {} }
    var signers=entry.getCodeSigners();
    if(signers==null || signers.length!=1) throw new SecurityException("Unsigned or multiple-signer payload entry");
    var certificate=(X509Certificate)signers[0].getSignerCertPath().getCertificates().get(0);
    for(var rdn:new LdapName(certificate.getSubjectX500Principal().getName()).getRdns())
     if(rdn.getType().equalsIgnoreCase("CN") && rdn.getValue().toString().equalsIgnoreCase("Android Debug"))
      throw new SecurityException("Debug certificate forbidden");
    String actual=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    if(!actual.equals(expected)) throw new SecurityException("Unexpected upload certificate");
    count++;
   }
  }
  if(count==0) throw new SecurityException("No verified payload entries");
  System.out.println("{\"verified_payload_entries\":"+count+",\"certificate_sha256\":\""+expected+"\"}");
 }
}
'''

JAVA_AAPT_MANIFEST_DECODER = r'''
import java.util.*;
import java.util.zip.*;
import javax.xml.stream.*;
import com.android.aapt.Resources;
class DecodePinnedManifest {
 static Map<String,String> namespaces=new LinkedHashMap<>();
 static int nodes=0;
 static void add(String uri) {
  if(uri.isEmpty() || namespaces.containsKey(uri))return;
  String prefix=uri.equals("http://schemas.android.com/apk/res/android")?"android":
   uri.equals("http://schemas.android.com/apk/distribution")?"dist":"ns"+namespaces.size();
  namespaces.put(uri,prefix);
 }
 static void collect(Resources.XmlNode n,int depth) {
  if(++nodes>100000 || depth>64)throw new IllegalArgumentException("Manifest tree exceeds bound");
  if(!n.hasElement())return; var e=n.getElement();add(e.getNamespaceUri());
  for(var a:e.getAttributeList())add(a.getNamespaceUri());
  for(var c:e.getChildList())collect(c,depth+1);
 }
 static String value(Resources.XmlAttribute a) {
  if(!a.getValue().isEmpty())return a.getValue();
  if(!a.hasCompiledItem())return ""; var item=a.getCompiledItem();
  if(item.hasStr())return item.getStr().getValue();
  if(item.hasRawStr())return item.getRawStr().getValue();
  if(item.hasRef())return "@0x"+Integer.toHexString(item.getRef().getId());
  if(item.hasPrim()) {var p=item.getPrim();
   if(p.hasIntDecimalValue())return Integer.toString(p.getIntDecimalValue());
   if(p.hasIntHexadecimalValue())return "0x"+Integer.toHexString(p.getIntHexadecimalValue());
   if(p.hasBooleanValue())return Boolean.toString(p.getBooleanValue());
   if(p.hasFloatValue())return Float.toString(p.getFloatValue());
  }
  throw new IllegalArgumentException("Unsupported compiled manifest value: "+a.getName());
 }
 static void emit(Resources.XmlNode n,XMLStreamWriter out,boolean root)throws Exception {
  if(!n.hasElement()){out.writeCharacters(n.getText());return;}
  var e=n.getElement();String uri=e.getNamespaceUri();
  if(uri.isEmpty())out.writeStartElement(e.getName());else out.writeStartElement(namespaces.get(uri),e.getName(),uri);
  if(root)for(var entry:namespaces.entrySet())out.writeNamespace(entry.getValue(),entry.getKey());
  for(var a:e.getAttributeList()) {
   if(a.getNamespaceUri().isEmpty())out.writeAttribute(a.getName(),value(a));
   else out.writeAttribute(namespaces.get(a.getNamespaceUri()),a.getNamespaceUri(),a.getName(),value(a));
  }
  for(var c:e.getChildList())emit(c,out,false);out.writeEndElement();
 }
 public static void main(String[] args)throws Exception {
  if(!args[1].matches("[A-Za-z0-9_]+"))throw new IllegalArgumentException("Invalid module");
  try(var archive=new ZipFile(args[0])) {
   var entry=archive.getEntry(args[1]+"/manifest/AndroidManifest.xml");
   if(entry==null || entry.getSize()>8*1024*1024)throw new IllegalArgumentException("Missing/oversized manifest");
   Resources.XmlNode node;try(var in=archive.getInputStream(entry)){node=Resources.XmlNode.parseFrom(in);}
   collect(node,0);var out=XMLOutputFactory.newFactory().createXMLStreamWriter(System.out,"UTF-8");
   out.writeStartDocument("UTF-8","1.0");emit(node,out,true);out.writeEndDocument();out.flush();
  }
 }
}
'''


def decode_aapt_manifest(bundle: Path, module: str, java: Path, aapt2_proto: Path, protobuf: Path) -> str:
    """Decode the candidate's actual protobuf with existing official AGP jars."""
    with tempfile.TemporaryDirectory(prefix="meow-aab-manifest-") as folder:
        source = Path(folder)/"DecodePinnedManifest.java"
        source.write_text(JAVA_AAPT_MANIFEST_DECODER)
        result = subprocess.run([str(java),"--class-path",os.pathsep.join((str(aapt2_proto),str(protobuf))),
            "--source","21",str(source),str(bundle),module],capture_output=True,text=True,timeout=120)
    require(result.returncode == 0,"Official aapt2-proto could not decode actual manifest: "+module+": "+result.stderr[-500:])
    require(len(result.stdout.encode()) <= 32*1024**2,"Decoded manifest exceeds inspection bound")
    return result.stdout


def verify_jar_signatures(bundle: Path, certificate: str, java: Path) -> dict:
    with tempfile.TemporaryDirectory(prefix="meow-aab-signature-") as folder:
        source = Path(folder)/"VerifyPinnedJar.java"
        source.write_text(JAVA_SIGNATURE_VERIFIER)
        result = subprocess.run([str(java), "--source", "21", str(source), str(bundle), certificate],
                                capture_output=True, text=True, timeout=900)
    require(result.returncode == 0, "Cryptographic per-entry AAB signature verification failed: " + result.stderr[-800:])
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as error:
        raise VerificationError("Invalid signature-verifier result") from error


def verify_bundle(bundle: Path, pins: dict, mode: str, decode_manifest: Callable[[str],str],
                  signature_verifier: Callable[[Path,str],dict] | None = None) -> dict:
    entries = validate_pins(pins)
    require(mode in ("unsigned", "signed"), "Unknown verification mode")
    with zipfile.ZipFile(bundle) as archive:
        infos = archive.infolist()
        require(0 < len(infos) <= 100_000, "Invalid archive entry count")
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)), "Duplicate ZIP entry")
        require(all(valid_path(name) for name in names), "Archive contains a path traversal or invalid name")
        require(not any(stat.S_ISLNK(i.external_attr >> 16) or i.flag_bits & 1 for i in infos), "Symlink/encrypted ZIP entry forbidden")
        require("base/manifest/AndroidManifest.xml" in names, "Missing base manifest")
        require(archive.getinfo("base/manifest/AndroidManifest.xml").file_size <= 8*1024**2, "Base manifest exceeds inspection bound")
        metadata = verify_manifest(decode_manifest("base"), pins)
        require(not any(name.lower().endswith(".litertlm") for name in names), "Redundant legacy LiteRT text weights found")
        model_names = {name for name in names if name.lower().endswith(".gguf")}
        native_names = {name for name in names if name.endswith(".so")}
        require(model_names == {name for name,row in entries.items() if row["role"] in ("model","projector")}, "Unpinned or missing GGUF payload")
        require(native_names == {name for name,row in entries.items() if row["role"] == "native"}, "Unpinned or missing native library")
        for module in sorted({name.split("/")[0] for name in model_names} - {"base"}):
            require(module+"/manifest/AndroidManifest.xml" in names, "Missing model asset-pack manifest")
            require(archive.getinfo(module+"/manifest/AndroidManifest.xml").file_size <= 1024**2, "Asset-pack manifest exceeds inspection bound")
            verify_install_time_manifest(decode_manifest(module), module, pins["model_module_types"][module])
        payload = []
        for name,row in entries.items():
            require(name in names, "Missing pinned payload: " + name)
            info = archive.getinfo(name)
            require(info.file_size == row["bytes"], "Payload size mismatch: " + name)
            require(row.get("compression") != "stored" or info.compress_type == zipfile.ZIP_STORED,
                    "Required uncompressed model payload is compressed: " + name)
            with archive.open(info) as stream:
                require(sha256_stream(stream) == row["sha256"], "Payload hash mismatch: " + name)
            detail = dict(path=name, bytes=info.file_size, sha256=row["sha256"], role=row["role"])
            if row["role"] in ("model", "projector"):
                with archive.open(info) as stream:
                    parsed = read_gguf_metadata(stream)
                expected = row.get("gguf", {})
                require(parsed.get("general.architecture") == expected.get("architecture"), "GGUF architecture mismatch: " + name)
                if row["role"] == "model":
                    template = parsed.get("tokenizer.chat_template")
                    require(isinstance(template,str) and hashlib.sha256(template.encode()).hexdigest() == expected["chat_template_sha256"],
                            "Embedded model template mismatch: " + name)
                detail["gguf"] = expected
            if row["role"] == "native":
                require(info.file_size <= 256 * 1024 ** 2, "Native library exceeds inspection bound")
                detail["elf"] = verify_elf(archive.read(info), row["required_exports"])
            if row["role"] == "provenance":
                require(info.file_size <= 1024 ** 2, "Provenance exceeds inspection bound")
                try:
                    require(isinstance(json.loads(archive.read(info)),dict), "Provenance must be an object")
                except (json.JSONDecodeError, UnicodeDecodeError) as error:
                    raise VerificationError("Invalid provenance JSON: " + name) from error
            payload.append(detail)
        signatures = [name for name in names if name.upper().startswith("META-INF/") and
                      name.upper().endswith((".RSA",".DSA",".EC",".SF"))]
        if mode == "unsigned":
            require(not signatures, "Unsigned validation requires a genuinely unsigned artifact")
            signature = dict(cryptographically_verified=False, upload_ready=False)
        else:
            require(bool(signatures) and signature_verifier is not None, "Signed release requires cryptographic per-entry verification")
            signature = signature_verifier(bundle,pins["upload_certificate_sha256"])
            require(signature.get("certificate_sha256") == pins["upload_certificate_sha256"] and signature.get("verified_payload_entries",0) > 0,
                    "Missing successful cryptographic signer result")
    with bundle.open("rb") as stream:
        digest = sha256_stream(stream)
    return dict(status="VERIFIED_SIGNED_CANDIDATE_OTHER_RELEASE_GATES_REMAIN" if mode == "signed" else "VERIFIED_UNSIGNED_NOT_UPLOAD_READY",
                bundle=str(bundle), bytes=bundle.stat().st_size, sha256=digest, mode=mode,
                manifest=metadata, payload=payload, signature=signature,
                quality_memory_license_rollout_verified=False)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle",type=Path)
    parser.add_argument("pins",type=Path)
    parser.add_argument("--mode",choices=("unsigned","signed"),required=True)
    decoder = parser.add_mutually_exclusive_group(required=True)
    decoder.add_argument("--bundletool",type=Path)
    decoder.add_argument("--aapt2-proto",type=Path)
    parser.add_argument("--protobuf-runtime",type=Path)
    parser.add_argument("--java",type=Path,required=True)
    parser.add_argument("--report",type=Path)
    args = parser.parse_args()
    try:
        require(args.bundle.is_file() and args.pins.is_file() and args.java.is_file(), "Missing explicit local input/tool")
        if args.bundletool:
            require(args.bundletool.is_file() and args.protobuf_runtime is None,"Invalid bundletool decoder inputs")
        else:
            require(args.aapt2_proto.is_file() and args.protobuf_runtime is not None and args.protobuf_runtime.is_file(),
                    "Official aapt2-proto and protobuf runtime jars are both required")
        pins = json.loads(args.pins.read_text())
        def decode(module: str) -> str:
            if args.aapt2_proto:
                return decode_aapt_manifest(args.bundle,module,args.java,args.aapt2_proto,args.protobuf_runtime)
            command = [str(args.java),"-jar",str(args.bundletool),"dump","manifest","--bundle="+str(args.bundle),"--module="+module]
            result = subprocess.run(command,text=True,capture_output=True,timeout=120)
            require(result.returncode == 0,"bundletool could not decode actual candidate manifest: "+module)
            return result.stdout
        result = verify_bundle(args.bundle,pins,args.mode,decode,
            lambda path,certificate: verify_jar_signatures(path,certificate,args.java))
        decoder_tools = [args.bundletool] if args.bundletool else [args.aapt2_proto,args.protobuf_runtime]
        result["decoder"] = dict(kind="bundletool" if args.bundletool else "official-aapt2-proto",
            tools=[dict(name=path.name,sha256=sha256_stream(path.open("rb"))) for path in decoder_tools])
        code = 0
    except (VerificationError,ValueError,KeyError,TypeError,zipfile.BadZipFile,OSError,struct.error,subprocess.SubprocessError) as error:
        result = dict(status="FAILED",error=str(error),mode=args.mode)
        code = 1
    text = json.dumps(result,indent=2)+"\n"
    if args.report:
        args.report.write_text(text)
    print(text,end="")
    return code


if __name__ == "__main__":
    raise SystemExit(main())
