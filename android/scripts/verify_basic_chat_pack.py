from pathlib import Path
import hashlib,json,sys
PIN='7900eb4e7362d88c58782c6f9999bb7a129e03544aa98b8f338ea0cc5d8c22c1'
SIZE=497516544
REV='a3c5d805ae362dff7f580bc25f2dfb9a5a7eaa76'
def verify(root):
 p=root/'qwen3_0_6b_mixed_int4.litertlm'
 assert p.is_file() and not p.is_symlink() and p.stat().st_size==SIZE,'model absent or size differs'
 digest=hashlib.sha256()
 with p.open('rb') as f:
  while chunk:=f.read(1024*1024):digest.update(chunk)
 assert digest.hexdigest()==PIN,'model SHA256 differs'
 assert 'Apache License' in (root/'LICENSE.txt').read_text(),'Apache license missing'
 assert PIN in (root/'NOTICE.txt').read_text() and REV in (root/'NOTICE.txt').read_text(),'NOTICE provenance missing'
 meta=json.loads((root/'provenance.json').read_text())
 assert meta['sha256']==PIN and meta['bytes']==SIZE and meta['revision']==REV,'metadata mismatch'
 return True
if __name__=='__main__':
 root=Path(sys.argv[1]) if len(sys.argv)>1 else Path(__file__).resolve().parents[1]/'basic_chat_pack/src/main/assets/basic_chat'
 verify(root);print('PASS pinned model, size, Apache license, NOTICE, revision metadata')
