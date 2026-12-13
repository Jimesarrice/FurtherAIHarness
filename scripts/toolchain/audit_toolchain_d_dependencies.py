from pathlib import Path
import struct,json
root=Path('toolchain/src/main/jniLibs/arm64-v8a');names={p.name for p in root.glob('*.so')};system={'libc.so','libm.so','libdl.so','liblog.so','libandroid.so','libz.so','libstdc++.so'};rows=[]
for p in root.glob('*.so'):
 b=p.read_bytes();ph=struct.unpack_from('<Q',b,32)[0];sz,num=struct.unpack_from('<HH',b,54);headers=[struct.unpack_from('<IIQQQQQQ',b,ph+i*sz) for i in range(num)];dynamic=next((x for x in headers if x[0]==2),None)
 if not dynamic:continue
 entries=[]
 for off in range(dynamic[2],dynamic[2]+dynamic[5],16):
  tag,value=struct.unpack_from('<QQ',b,off)
  if not tag:break
  entries.append((tag,value))
 address=next((v for t,v in entries if t==5),None)
 if address is None:continue
 segment=next(h for h in headers if h[0]==1 and h[3]<=address<h[3]+h[5]);start=segment[2]+address-segment[3]
 def string(n):end=b.index(b'\0',start+n);return b[start+n:end].decode()
 deps=[string(v) for t,v in entries if t==1];missing=[d for d in deps if d not in names|system]
 rows.append({'file':p.name,'needed':deps,'missing':missing})
 if missing:print('MISSING',p.name,missing)
Path('build/toolchain-d/dependency-audit.json').write_text(json.dumps(rows,indent=2),encoding='utf-8')
print('Dependency rows',len(rows),'missing',sum(bool(r['missing']) for r in rows))
