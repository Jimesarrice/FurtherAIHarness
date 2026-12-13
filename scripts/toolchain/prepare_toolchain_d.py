from pathlib import Path
import json,struct,shutil,subprocess,urllib.request,hashlib,zipfile
ROOT=Path.cwd();work=ROOT/'build/toolchain-d';module=ROOT/'toolchain';jni=module/'src/main/jniLibs/arm64-v8a';assets=module/'src/main/assets';jni.mkdir(parents=True,exist_ok=True);assets.mkdir(parents=True,exist_ok=True)
ndk=Path(r'D:\Program Files\Android\Sdk\ndk\27.0.12077973\toolchains\llvm\prebuilt\windows-x86_64\bin')
jdk=work/'unpacked/openjdk-17/data/data/com.termux/files/usr/lib/jvm/java-17-openjdk'
# Use the complete module image for javac, jartool, crypto and XML; strip jmods, desktop libs and debug data.
native_map={};rewrites={b'libjpeg.so.8':b'libjpeg.so',b'libz.so.1':b'libz.so',b'libexpat.so.1':b'libexpat.so',b'libbusybox.so.1.38.0':b'libbusyboxcore.so'}
for pkgdir in (work/'unpacked').iterdir():
 for p in pkgdir.rglob('*'):
  if not p.is_file():continue
  data=p.read_bytes()
  if data[:4]!=b'\x7fELF':continue
  rel=p.relative_to(pkgdir).as_posix();name=p.name
  if pkgdir.name=='openjdk-17' and '/bin/' in rel:continue
  if pkgdir.name=='openjdk-17' and name in ['libawt_xawt.so','libsplashscreen.so','libfontmanager.so','libjawt.so','libjsound.so','liblcms.so','libawt.so','libawt_headless.so']:continue
  name={'aapt2':'libaihaapt2.so','busybox':'libaihbbexec.so','jexec':'libaihjexec.so','jspawnhelper':'libaihjspawnhelper.so','libbusybox.so.1.38.0':'libbusyboxcore.so','libz.so.1.3.2':'libz.so','libz.so.1':'libz.so','libexpat.so.1.11.1':'libexpat.so','libexpat.so.1':'libexpat.so'}.get(name,name)
  if not name.endswith('.so'):
   # Shared library physical filenames have versions, while DT_SONAME names appear in consumers.
   import re
   name=re.sub(r'\.so\.[0-9.]+$','.so',name)
  for a,b in rewrites.items():
   data=data.replace(a+b'\0',b+b'\0'*(len(a)-len(b)+1))
  dest=jni/name
  dest.write_bytes(data)
  if pkgdir.name=='openjdk-17':native_map[p.relative_to(jdk).as_posix()]=name
# Data runtime only.
for rel in ['lib/modules','lib/tzdb.dat','conf','legal','release']:
 src=jdk/rel;dst=assets/'runtime'/rel
 if src.is_dir():shutil.copytree(src,dst,dirs_exist_ok=True)
 else:dst.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(src,dst)
(assets/'runtime-native-map.json').write_text(json.dumps(native_map,indent=2),encoding='utf-8')
tools=assets/'tools';tools.mkdir(exist_ok=True)
for src,name in [(Path(r'D:\Program Files\Android\Sdk\build-tools\36.0.0\lib\d8.jar'),'d8.jar'),(Path(r'D:\Program Files\Android\Sdk\build-tools\36.0.0\lib\apksigner.jar'),'apksigner.jar'),(Path(r'D:\Program Files\Android\Sdk\platforms\android-36\android.jar'),'android.jar')]:shutil.copy2(src,tools/name)
# libandroid-spawn upstream package is 4KiB aligned; rebuild its Bionic-compatible shim at 16KiB.
source=module/'native/spawn';source.mkdir(exist_ok=True)
for name in ['posix_spawn.cpp','posix_spawn.h','LICENSE']:
 dest=source/name
 if not dest.exists():
  with urllib.request.urlopen('https://raw.githubusercontent.com/termux/termux-packages/master/packages/libandroid-spawn/'+name,timeout=60) as response:dest.write_bytes(response.read())
subprocess.run([str(ndk/'aarch64-linux-android26-clang++.cmd'),'-shared','-fPIC','-O2','-Wl,-z,max-page-size=16384','-Wl,-soname,libandroid-spawn.so','-static-libstdc++','-I'+str(source),str(source/'posix_spawn.cpp'),'-o',str(jni/'libandroid-spawn.so')],check=True)
subprocess.run([str(ndk/'aarch64-linux-android26-clang.cmd'),'-O2','-fPIE','-pie','-Wl,-z,max-page-size=16384','-Wl,--export-dynamic','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(module/'native/java-launcher.c'),'-ldl','-o',str(jni/'libaihjava.so')],check=True)
subprocess.run([str(ndk/'aarch64-linux-android26-clang.cmd'),'-O2','-fPIE','-pie','-Wl,-z,max-page-size=16384',str(module/'native/busybox-launcher.c'),'-o',str(jni/'libaihbusybox.so')],check=True)
subprocess.run([str(ndk/'aarch64-linux-android26-clang.cmd'),'-O2','-fPIC','-shared','-Wl,-z,max-page-size=16384','-Wl,-soname,libaihcompat.so',str(module/'native/build-compat.c'),'-ldl','-o',str(jni/'libaihcompat.so')],check=True)
subprocess.run([str(ndk/'aarch64-linux-android26-clang.cmd'),'-O2','-fPIE','-pie','-Wl,-z,max-page-size=16384',str(module/'native/process-runner.c'),'-o',str(jni/'libaihrunner.so')],check=True)
for p in jni.glob('*.so'):
 subprocess.run([str(ndk/'llvm-strip.exe'),'--strip-unneeded',str(p)],check=True)
report=[]
for p in jni.glob('*.so'):
 b=p.read_bytes();ph=struct.unpack_from('<Q',b,32)[0];sz,n=struct.unpack_from('<HH',b,54);align=[struct.unpack_from('<Q',b,ph+i*sz+48)[0] for i in range(n) if struct.unpack_from('<I',b,ph+i*sz)[0]==1]
 assert align and min(align)>=16384,(p.name,align)
 report.append({'file':p.name,'bytes':len(b),'sha256':hashlib.sha256(b).hexdigest(),'load_alignments':align})
(work/'native-final-audit.json').write_text(json.dumps(report,indent=2),encoding='utf-8')
(assets/'toolchain-manifest.json').write_text(json.dumps({'schema':1,'version':'1.0.0','abi':'arm64-v8a','java':'OpenJDK17','android_api':36,'native':report},indent=2),encoding='utf-8')
print('Native count',len(report),'bytes',sum(x['bytes'] for x in report),'All ELF LOAD >=16384')
