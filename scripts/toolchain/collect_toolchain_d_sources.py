from pathlib import Path
import urllib.request,json,tarfile,io,hashlib,concurrent.futures,re
root=Path('build/toolchain-d');dest=root/'source-distribution';dest.mkdir(exist_ok=True)
headers={'User-Agent':'AndroidAIHarness-source-packager'}
def get(url):return urllib.request.urlopen(urllib.request.Request(url,headers=headers),timeout=120).read()
commit=(root/'termux-head.txt').read_text(encoding='utf-8-sig').split()[0];assert re.fullmatch('[a-f0-9]{40}',commit);print('Termux source commit',commit,flush=True)
archive=dest/f'termux-packages-{commit}.tar.gz'
if not archive.exists():archive.write_bytes(get(f'https://codeload.github.com/termux/termux-packages/tar.gz/{commit}'))
packages=json.loads((root/'selected-packages.json').read_text());scripts={}
with tarfile.open(archive,'r:gz') as tf:
 for p in packages:
  n=p['Package'];matches=[m for m in tf.getmembers() if m.name.endswith('/packages/'+n+'/build.sh')]
  if matches:
   text=tf.extractfile(matches[0]).read().decode();scripts[n]=text;(dest/f'{n}-build.sh').write_text(text,encoding='utf-8')
# Corresponding GPL/LGPL source inputs and the exact complete Termux packaging patches above.
selected=['openjdk-17','busybox','libiconv']
inputs=[]
for name in selected:
 text=scripts.get(name,'');version=re.search(r'TERMUX_PKG_VERSION=(.+)',text)
 if not version:raise RuntimeError('No version '+name)
 version=version.group(1).strip().strip('"\'');url=re.search(r'TERMUX_PKG_SRCURL=(.+)',text).group(1).strip().strip('"\'')
 url=url.replace('${TERMUX_PKG_VERSION}',version).replace('$TERMUX_PKG_VERSION',version)
 assert '$' not in url,(name,url)
 sha=re.search(r'TERMUX_PKG_SHA256=(.+)',text).group(1).strip().strip('"\'')
 inputs.append((name,url,sha))
def fetch_source(row):
 name,url,sha=row;path=dest/(name+'-'+url.split('/')[-1]);print('Fetching corresponding source',name,url,flush=True)
 if not path.exists():path.write_bytes(get(url))
 digest=hashlib.sha256(path.read_bytes()).hexdigest();assert digest==sha,(name,digest,sha)
 print('Source verified',name,path.stat().st_size,flush=True)
 return {'package':name,'url':url,'sha256':digest,'file':path.name}
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:verified=list(pool.map(fetch_source,inputs))
(dest/'source-index.json').write_text(json.dumps({'termux_commit':commit,'packages':packages,'corresponding_sources':verified},indent=2),encoding='utf-8')
print('SOURCE_DISTRIBUTION_READY',flush=True)
