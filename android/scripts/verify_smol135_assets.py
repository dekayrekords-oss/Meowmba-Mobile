"""Verify the unchanged publisher Smol artifact before QA-only calibration packaging."""
import hashlib, json, pathlib, sys

folder = pathlib.Path(sys.argv[1]) / 'basic_chat'
expected_sha = 'ccdc5c85735743f081b7d44ca309cab569f76c0f2f0e8e163449a63721969c37'
model = folder / 'SmolLM2_135M_Instruct.litertlm'
assert model.is_file() and not model.is_symlink() and model.stat().st_size == 142819328
h = hashlib.sha256()
with model.open('rb') as source:
    for block in iter(lambda: source.read(4*1024*1024), b''): h.update(block)
assert h.hexdigest() == expected_sha
provenance = json.loads((folder / 'SMOL_PROVENANCE.json').read_text())
assert provenance['sha256'] == expected_sha
assert provenance['revision'] == '8111e0a65fda719f0a6855e8e1a8ec8c3f9ccb22'
assert provenance['license'] == 'Apache-2.0'
assert 'Apache License' in (folder / 'SMOL_LICENSE.txt').read_text()
assert (folder / 'SMOL_NOTICE.txt').stat().st_size > 0
print(json.dumps({'verified': True, 'artifact': str(model), 'bytes': model.stat().st_size,
                  'sha256': expected_sha, 'scope': 'QA calibration assets; not activation or memory validation'}))
