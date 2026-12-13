"""Restore the APK toolchain inputs from the checksum-pinned 1.0.1 Release APK.
Download the toolchain APK from the repository release before running this script.
No GitHub token or signing credential is required or stored by this script.
"""
from pathlib import Path, PurePosixPath
import argparse,hashlib,json,zipfile
ROOT=Path(__file__).resolve().parents[1]
APK_SHA256='245fa9ebc07bed6daf070209a5b7b24121ee6301c3f9f46adcdb26dcca35c075'
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('apk',type=Path,help='Harness-APK-Toolchain-1.0.1-arm64-v8a.apk from private v1.7.6 Release')
parser.add_argument('--check',action='store_true',help='Verify existing inputs without writing')
parser.add_argument('--replace',action='store_true',help='Explicitly replace conflicting existing prepared files')
args=parser.parse_args()
with args.apk.open('rb') as f:
 digest=hashlib.file_digest(f,'sha256').hexdigest()
if digest!=APK_SHA256:raise SystemExit('Rejected: APK does not match the pinned toolchain 1.0.1 SHA-256')
base=ROOT/'toolchain/src/main';prepared=[]
with zipfile.ZipFile(args.apk) as z:
 manifest=json.loads(z.read('assets/toolchain-manifest.json'));local=json.loads((base/'assets/toolchain-manifest.json').read_text(encoding='utf-8'))
 if manifest!=local:raise SystemExit('Rejected: APK inventory differs from this source checkout')
 for info in z.infolist():
  if info.is_dir():continue
  name=info.filename
  if name.startswith(('assets/runtime/','assets/tools/')):relative=PurePosixPath(name)
  elif name.startswith('lib/arm64-v8a/'):relative=PurePosixPath('jniLibs')/PurePosixPath(name).relative_to('lib')
  else:continue
  if relative.is_absolute() or '..' in relative.parts:raise SystemExit('Rejected: invalid archive path')
  target=base.joinpath(*relative.parts);data=z.read(info)
  same=target.is_file() and hashlib.sha256(target.read_bytes()).digest()==hashlib.sha256(data).digest()
  if not same and args.check:raise SystemExit('Prepared input missing or different: '+relative.as_posix())
  if not same and target.exists() and not args.replace:raise SystemExit('Refusing overwrite; inspect '+relative.as_posix()+' then explicitly pass --replace if intended')
  prepared.append((target,data,same))
 for row in manifest['native']:
  target=base/'jniLibs/arm64-v8a'/row['file']
  data=next((data for p,data,_ in prepared if p==target),None)
  if data is None or hashlib.sha256(data).hexdigest()!=row['sha256']:raise SystemExit('Rejected: native inventory mismatch')
 for target,data,same in prepared:
  if not same:
   target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
print(('Verified' if args.check else 'Restored')+' '+str(len(prepared))+' prepared inputs; toolchain 1.0.1 SHA-256 and native inventory match')
