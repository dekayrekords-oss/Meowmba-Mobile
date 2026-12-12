"""Adversarial packaged-release fixtures; no keys, network, phone or models."""
import copy
import hashlib
import io
import json
import stat
import struct
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

from verify_local_inference_bundle import (VerificationError, verify_bundle,
    verify_elf, read_gguf_metadata, verify_jar_signatures, KNOWN_QA_CERT)

JNI = "Java_com_example_meowmba_core_agent_Lfm3Native_nativeOpenTextProfile"
TEMPLATE = "<|im_start|>user\n{{ message }}<|im_end|>\n<|im_start|>assistant\n"
MODEL = "basic_chat_pack/assets/lfm3/qwen25-small/qwen2.5-0.5b-instruct-q4_k_m.gguf"
NATIVE = "base/lib/arm64-v8a/libmeow_lfm3_jni.so"
PREFIX = "base/assets/lfm3/qwen25-small/"


def gguf(architecture="qwen2", template=TEMPLATE):
    def string(text):
        data = text.encode()
        return struct.pack("<Q",len(data))+data
    return b"GGUF"+struct.pack("<IQQ",3,0,2)+b"".join(
        string(k)+struct.pack("<I",8)+string(v) for k,v in
        [("general.architecture",architecture),("tokenizer.chat_template",template)])


def elf(symbol=JNI, alignment=16384):
    strings = b"\0"+symbol.encode()+b"\0"
    symbols = b"\0"*24+struct.pack("<IBBHQQ",1,0x12,0,1,0,0)
    sym_offset = 120+len(strings)
    section_offset = sym_offset+len(symbols)
    size = section_offset+3*64
    ident = b"\x7fELF\x02\x01\x01"+b"\0"*9
    header = struct.pack("<16sHHIQQQIHHHHHH",ident,3,183,1,0,64,section_offset,0,64,56,1,64,3,0)
    program = struct.pack("<IIQQQQQQ",1,5,0,0,0,size,size,alignment)
    sections = b"\0"*64+struct.pack("<IIQQQQIIQQ",0,3,0,0,120,len(strings),0,0,1,0)+struct.pack(
        "<IIQQQQIIQQ",0,11,0,0,sym_offset,len(symbols),1,0,8,24)
    return header+program+strings+symbols+sections


def base_xml(package="com.meow.meowmba",application="",permissions=None):
    permissions = ["android.permission.INTERNET"] if permissions is None else permissions
    return ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="'+package+
        '" android:versionCode="245" android:versionName="2.0.30">'+
        '<uses-sdk android:minSdkVersion="31" android:targetSdkVersion="36"/>'+
        ''.join('<uses-permission android:name="'+p+'"/>' for p in permissions)+
        '<application '+application+'/></manifest>')


def pack_xml(delivery="install-time"):
    return ('<manifest xmlns:dist="http://schemas.android.com/apk/distribution">'+
        '<dist:module dist:type="asset-pack"><dist:delivery><dist:'+delivery+
        '/></dist:delivery></dist:module></manifest>')


class ProductionBundleVerifierTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name)/'candidate.aab'
        self.members = {
            "base/manifest/AndroidManifest.xml":base_xml().encode(),
            "basic_chat_pack/manifest/AndroidManifest.xml":pack_xml().encode(),
            MODEL:gguf(),NATIVE:elf(),
            PREFIX+"LICENSE":b"Apache License 2.0 fixture",
            PREFIX+"NOTICE":b"Publisher and runtime attribution fixture",
            PREFIX+"PROVENANCE.json":b'{"artifact":"pinned fixture"}',
        }
        self.pins = dict(schema="meow-local-inference-release-v1",application_id="com.meow.meowmba",
            version_code=245,version_name="2.0.30",previous_version_code=229,min_sdk=31,target_sdk=36,
            expected_permissions=["android.permission.INTERNET"],upload_certificate_sha256="1"*64,
            model_module_types={"basic_chat_pack":"asset-pack"},
            bundles=[dict(id="small",required_roles=["model","license","notice","provenance"])],entries=[])
        for name,role in [(MODEL,"model"),(NATIVE,"native"),(PREFIX+"LICENSE","license"),
                          (PREFIX+"NOTICE","notice"),(PREFIX+"PROVENANCE.json","provenance")]:
            row=dict(path=name,role=role,bytes=len(self.members[name]),sha256=hashlib.sha256(self.members[name]).hexdigest())
            if role != "native":row["bundle_id"]="small"
            if role == "model":row.update(compression="stored",gguf=dict(architecture="qwen2",chat_template_sha256=hashlib.sha256(TEMPLATE.encode()).hexdigest()))
            if role == "native":row["required_exports"]=[JNI]
            self.pins['entries'].append(row)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self,extra=None,compressed=False):
        with zipfile.ZipFile(self.path,'w') as archive:
            for name,data in self.members.items():
                archive.writestr(name,data,compress_type=zipfile.ZIP_DEFLATED if compressed and name==MODEL else zipfile.ZIP_STORED)
            for name,data in extra or []:
                with warnings.catch_warnings():
                    warnings.simplefilter('ignore',UserWarning)
                    archive.writestr(name,data)

    def verify(self,mode="unsigned",signature=None):
        def decode(module):
            with zipfile.ZipFile(self.path) as archive:
                return archive.read(module+"/manifest/AndroidManifest.xml").decode()
        return verify_bundle(self.path,self.pins,mode,decode,signature)

    def repin(self,name):
        row=next(row for row in self.pins['entries'] if row['path']==name)
        row.update(bytes=len(self.members[name]),sha256=hashlib.sha256(self.members[name]).hexdigest())

    def test_unsigned_success_is_never_upload_ready(self):
        self.write()
        result=self.verify()
        self.assertEqual(result['status'],'VERIFIED_UNSIGNED_NOT_UPLOAD_READY')
        self.assertFalse(result['signature']['upload_ready'])
        self.assertFalse(result['quality_memory_license_rollout_verified'])

    def test_qa_id_test_only_and_debuggable_are_independent_failures(self):
        for xml in [base_xml(package='com.example.meowmba.test229fix'),
                    base_xml(application='android:testOnly="true"'),base_xml(application='android:debuggable="true"')]:
            with self.subTest(xml=xml):
                self.members['base/manifest/AndroidManifest.xml']=xml.encode();self.write()
                with self.assertRaises(VerificationError):self.verify()

    def test_version_reuse_and_wrong_actual_version_fail(self):
        self.write();self.pins['version_code']=229
        with self.assertRaisesRegex(VerificationError,'advance'):self.verify()
        self.pins['version_code']=246
        with self.assertRaisesRegex(VerificationError,'version code'):self.verify()

    def test_permission_expansion_and_forbidden_profile_fail(self):
        self.members['base/manifest/AndroidManifest.xml']=base_xml(permissions=['android.permission.INTERNET','android.permission.CAMERA']).encode();self.write()
        with self.assertRaisesRegex(VerificationError,'Permissions differ'):self.verify()
        self.pins['expected_permissions'].append('android.permission.READ_MEDIA_IMAGES')
        with self.assertRaisesRegex(VerificationError,'forbidden'):self.verify()

    def test_duplicate_and_traversal_archive_entries_fail(self):
        for entries in [[(MODEL,b'other')],[('../outside',b'x')],[('base/../outside',b'x')],[('base\\evil',b'x')]]:
            with self.subTest(entries=entries):
                self.write(extra=entries)
                with self.assertRaises(VerificationError):self.verify()

    def test_permission_scope_attribute_changes_cannot_hide_behind_same_name(self):
        xml=base_xml().replace('android:name="android.permission.INTERNET"',
            'android:name="android.permission.INTERNET" android:maxSdkVersion="30"')
        self.members['base/manifest/AndroidManifest.xml']=xml.encode();self.write()
        with self.assertRaisesRegex(VerificationError,'scope attributes'):self.verify()
        self.pins['expected_permission_attributes']={'android.permission.INTERNET':{'maxSdkVersion':'30'}}
        self.assertEqual(self.verify()['status'],'VERIFIED_UNSIGNED_NOT_UPLOAD_READY')
        self.members['base/manifest/AndroidManifest.xml']=base_xml().encode();self.write()
        with self.assertRaisesRegex(VerificationError,'scope attributes'):self.verify()

    def test_missing_license_and_corrupt_model_fail_before_acceptance(self):
        license_name=PREFIX+'LICENSE';license_data=self.members.pop(license_name);self.write()
        with self.assertRaisesRegex(VerificationError,'Missing pinned'):self.verify()
        self.members[license_name]=license_data
        self.members[MODEL]=self.members[MODEL][:-1]+b'x';self.write()
        with self.assertRaisesRegex(VerificationError,'hash mismatch'):self.verify()

    def test_unpinned_native_and_extra_or_legacy_model_fail(self):
        for name in ['base/lib/arm64-v8a/extra.so','base/assets/other.gguf','basic_chat_pack/assets/basic_chat/qwen3_0_6b_mixed_int4.litertlm']:
            self.write(extra=[(name,b'extra')])
            with self.subTest(name=name),self.assertRaises(VerificationError):self.verify()

    def test_compressed_model_is_not_accepted_when_stored_is_required(self):
        self.write(compressed=True)
        with self.assertRaisesRegex(VerificationError,'compressed'):self.verify()

    def test_model_delivery_cannot_be_fast_follow(self):
        self.members['basic_chat_pack/manifest/AndroidManifest.xml']=pack_xml('fast-follow').encode();self.write()
        with self.assertRaisesRegex(VerificationError,'install-time'):self.verify()

    def test_ai_pack_type_is_verified_separately_from_install_time(self):
        name='basic_chat_pack/manifest/AndroidManifest.xml'
        self.members[name]=pack_xml().replace('asset-pack','ai-pack').encode();self.write()
        with self.assertRaisesRegex(VerificationError,'module type'):self.verify()
        self.pins['model_module_types']['basic_chat_pack']='ai-pack'
        self.assertEqual(self.verify()['status'],'VERIFIED_UNSIGNED_NOT_UPLOAD_READY')

    def test_changed_native_alignment_or_missing_export_fail_even_if_rehashed(self):
        for data in [elf(alignment=4096),elf(symbol='obsolete_jni')]:
            with self.subTest(data=data[:64]):
                self.members[NATIVE]=data;self.repin(NATIVE);self.write()
                with self.assertRaises(VerificationError):self.verify()

    def test_malformed_elf_header_fails_bounded_inspection(self):
        data=bytearray(elf());struct.pack_into('<Q',data,40,2**63)
        with self.assertRaisesRegex(VerificationError,'section headers'):verify_elf(bytes(data),[JNI])

    def test_elf_alignment_number_alone_does_not_establish_load_alignment(self):
        data=bytearray(elf());struct.pack_into('<Q',data,80,1)
        with self.assertRaisesRegex(VerificationError,'alignment is inconsistent'):verify_elf(bytes(data),[JNI])

    def test_archive_symlink_is_rejected_without_extraction(self):
        self.write()
        with zipfile.ZipFile(self.path,'a') as archive:
            link=zipfile.ZipInfo('base/assets/link');link.create_system=3
            link.external_attr=(stat.S_IFLNK|0o777)<<16
            archive.writestr(link,b'../../owner-file')
        with self.assertRaisesRegex(VerificationError,'Symlink'):self.verify()

    def test_wrong_embedded_architecture_and_template_fail_even_if_rehashed(self):
        for data in [gguf(architecture='lfm3'),gguf(template='different template')]:
            self.members[MODEL]=data;self.repin(MODEL);self.write()
            with self.assertRaises(VerificationError):self.verify()

    def test_malformed_gguf_metadata_is_not_an_unbounded_allocation(self):
        data=b'GGUF'+struct.pack('<IQQQ',3,0,1,2**63)
        with self.assertRaisesRegex(VerificationError,'Oversized'):read_gguf_metadata(io.BytesIO(data))
        with self.assertRaisesRegex(VerificationError,'Truncated'):read_gguf_metadata(io.BytesIO(b'GGUF'))

    def test_provenance_must_remain_parseable_json_after_hash_match(self):
        name=PREFIX+'PROVENANCE.json';self.members[name]=b'not json';self.repin(name);self.write()
        with self.assertRaisesRegex(VerificationError,'provenance JSON'):self.verify()

    def test_complete_bundle_and_unique_pin_requirements_cannot_be_weakened(self):
        self.write();self.pins['bundles'][0]['required_roles']=['model']
        with self.assertRaisesRegex(VerificationError,'must require'):self.verify()
        self.pins['bundles'][0]['required_roles']=['model','license','notice','provenance']
        self.pins['entries'].append(copy.deepcopy(self.pins['entries'][0]))
        with self.assertRaisesRegex(VerificationError,'Duplicate pinned'):self.verify()

    def test_duplicate_model_payload_cannot_be_hidden_in_a_second_bundle(self):
        rows=copy.deepcopy([row for row in self.pins['entries'] if row.get('bundle_id')=='small'])
        for row in rows:
            row['path']=row['path'].replace('qwen25-small','duplicate');row['bundle_id']='duplicate'
            self.pins['entries'].append(row)
        self.pins['bundles'].append(dict(id='duplicate',required_roles=['model','license','notice','provenance']))
        self.write()
        with self.assertRaisesRegex(VerificationError,'Redundant copies'):self.verify()

    def test_unsigned_rejects_signature_metadata_and_signed_requires_crypto_verification(self):
        self.write(extra=[('META-INF/UPLOAD.RSA',b'not real')])
        with self.assertRaisesRegex(VerificationError,'genuinely unsigned'):self.verify()
        with self.assertRaisesRegex(VerificationError,'cryptographic'):self.verify('signed')
        with self.assertRaisesRegex(VerificationError,'successful cryptographic'):
            self.verify('signed',lambda *args:dict(certificate_sha256='2'*64,verified_payload_entries=10))

    def test_known_debug_certificate_cannot_be_a_release_pin(self):
        self.write();self.pins['upload_certificate_sha256']=KNOWN_QA_CERT
        with self.assertRaisesRegex(VerificationError,'QA/debug'):self.verify()

    def test_real_jar_verifier_rejects_unsigned_payload_without_creating_a_key(self):
        java=Path('/opt/development/.gradle/jdks/eclipse_adoptium-21-aarch64-os_x.2/jdk-21.0.7+6/Contents/Home/bin/java')
        if not java.is_file():self.skipTest('Existing JDK21 not available')
        self.write()
        with self.assertRaisesRegex(VerificationError,'Cryptographic'):
            verify_jar_signatures(self.path,'1'*64,java)


if __name__=='__main__':
    unittest.main()
