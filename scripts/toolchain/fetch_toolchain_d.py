from pathlib import Path
import json,urllib.request,hashlib,concurrent.futures,tarfile,io,struct
root=Path('build/toolchain-d');dl=root/'downloads';dl.mkdir(parents=True,exist_ok=True)
records={r['Package']:r for r in json.loads((root/'research/termux-packages.json').read_text())}
names={'openjdk-17','libandroid-shmem','libandroid-spawn','libiconv','libjpeg-turbo','zlib','aapt2','busybox'}
queue=['aapt2','busybox']
while queue:
 name=queue.pop()
 for spec in records[name].get('Depends','').split(','):
  dep=spec.strip().split(' ')[0].split('|')[0]
  if dep in records and dep not in names:names.add(dep);queue.append(dep)
selected=[records[n] for n in sorted(names)]
(root/'selected-packages.json').write_text(json.dumps(selected,indent=2),encoding='utf-8')
def fetch(r):
 p=dl/Path(r['Filename']).name
 if not p.exists():
  print('Downloading',r['Package'],r['Size'],flush=True)
  with urllib.request.urlopen('https://packages.termux.dev/apt/termux-main/'+r['Filename'],timeout=120) as response,p.open('wb') as out:
   import shutil;shutil.copyfileobj(response,out)
 assert hashlib.sha256(p.read_bytes()).hexdigest()==r['SHA256'],p
 print('Verified',r['Package'],flush=True)
with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:list(pool.map(fetch,selected))
report=[]
for r in selected:
 p=dl/Path(r['Filename']).name;raw=p.read_bytes();assert raw[:8]==b'!<arch>\n';off=8;data=None
 while off+60<=len(raw):
  header=raw[off:off+60];n=header[:16].decode().strip().rstrip('/');size=int(header[48:58]);body=raw[off+60:off+60+size];off+=60+size+(size%2)
  if n.startswith('data.tar'):data=body;break
 assert data is not None
 with tarfile.open(fileobj=io.BytesIO(data),mode='r:*') as tf:
  base=root/'unpacked'/r['Package'];base.mkdir(parents=True,exist_ok=True)
  for member in tf:
   if not member.isfile():continue
   path=Path(member.name);assert not path.is_absolute() and '..' not in path.parts
   dest=base/path;dest.parent.mkdir(parents=True,exist_ok=True);body=tf.extractfile(member).read();dest.write_bytes(body)
   if body[:4]==b'\x7fELF':
    assert body[4]==2 and struct.unpack_from('<H',body,18)[0]==183
    phoff=struct.unpack_from('<Q',body,32)[0];phentsize,phnum=struct.unpack_from('<HH',body,54)
    loads=[struct.unpack_from('<IIQQQQQQ',body,phoff+i*phentsize) for i in range(phnum) if struct.unpack_from('<I',body,phoff+i*phentsize)[0]==1]
    aligns=[row[7] for row in loads];report.append({'package':r['Package'],'path':str(path),'bytes':len(body),'alignments':aligns,'16k':all(a>=16384 for a in aligns)})
(root/'elf-audit.json').write_text(json.dumps(report,indent=2),encoding='utf-8')
print('ELFs',len(report),'non16k',sum(not x['16k'] for x in report),flush=True)
for row in report:
 if not row['16k']:print('NOT16K',row['path'],row['alignments'])
