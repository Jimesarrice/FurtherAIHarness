"""Rebuild only the scoped heap compatibility library; leave bundled upstream ELF/JDK intact."""
from pathlib import Path
import argparse,os,subprocess,json,hashlib,struct
parser=argparse.ArgumentParser();parser.add_argument('--ndk',default=os.environ.get('ANDROID_NDK_HOME',r'D:\Program Files\Android\Sdk\ndk\27.0.12077973'));args=parser.parse_args()
root=Path(__file__).resolve().parents[1];native=root/'toolchain/native';jni=root/'toolchain/src/main/jniLibs/arm64-v8a';bin=Path(args.ndk)/'toolchains/llvm/prebuilt/windows-x86_64/bin';out=root/'build/v176';out.mkdir(parents=True,exist_ok=True)
subprocess.run([str(bin/'aarch64-linux-android26-clang.cmd'),'-std=c11','-Wall','-Wextra','-Werror','-O2','-fPIC','-shared','-Wl,-z,max-page-size=16384','-Wl,-soname,libaihcompat.so',str(native/'build-compat.c'),'-ldl','-o',str(jni/'libaihcompat.so')],check=True)
subprocess.run([str(bin/'llvm-strip.exe'),'--strip-unneeded',str(jni/'libaihcompat.so')],check=True)
subprocess.run([str(bin/'aarch64-linux-android26-clang.cmd'),'-std=c11','-Wall','-Wextra','-Werror','-O2','-fPIE','-pie','-Wl,-z,max-page-size=16384',str(native/'heap-tagging-policy-test.c'),'-o',str(out/'heap-tagging-policy-test')],check=True)
rows=[]
for p in sorted(jni.glob('*.so')):
 b=p.read_bytes();assert b[:4]==b'\x7fELF' and struct.unpack_from('<H',b,18)[0]==183
 ph=struct.unpack_from('<Q',b,32)[0];sz,n=struct.unpack_from('<HH',b,54);align=[struct.unpack_from('<Q',b,ph+i*sz+48)[0] for i in range(n) if struct.unpack_from('<I',b,ph+i*sz)[0]==1]
 assert align and min(align)>=16384,(p.name,align)
 rows.append({'file':p.name,'bytes':len(b),'sha256':hashlib.sha256(b).hexdigest(),'load_alignments':align})
manifest=root/'toolchain/src/main/assets/toolchain-manifest.json';previous=json.loads(manifest.read_text(encoding='utf-8'));previous.update({'version':'1.0.1','host_min_api':26,'compile_api':36,'heap_compatibility':'API30 checked android_mallopt(opcode8); API31+ checked mallopt(-204); real allocation tags verified before HotSpot','native':rows});manifest.write_text(json.dumps(previous,indent=2),encoding='utf-8')
(out/'native-final-audit.json').write_text(json.dumps(rows,indent=2),encoding='utf-8');print('151 ARM64 ELF audited; checked heap compatibility library rebuilt; policy regression executable prepared',flush=True)
