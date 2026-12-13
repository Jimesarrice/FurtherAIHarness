from pathlib import Path
import subprocess,zipfile
root=Path.cwd();out=root/'build/toolchain-d/support-classes';out.mkdir(parents=True,exist_ok=True)
jdk=Path(r'C:\Program Files\Java\jdk-21\bin')
subprocess.run([str(jdk/'javac.exe'),'--release','17','-d',str(out)]+[str(p) for p in (root/'toolchain/support').rglob('*.java')],check=True)
with zipfile.ZipFile(root/'toolchain/src/main/assets/tools/aih-build-support.jar','w',zipfile.ZIP_DEFLATED) as z:
 for p in out.rglob('*.class'):z.write(p,p.relative_to(out).as_posix())
