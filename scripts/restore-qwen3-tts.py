#!/usr/bin/env python3
"""Restore checksum-pinned Qwen3-TTS + GGML. No model weights are downloaded."""
from pathlib import Path
import hashlib,tarfile,urllib.request,json
ROOT=Path(__file__).resolve().parents[1]
DEST=ROOT/'third_party'/'qwen3-tts'
SOURCES=[('predict-woo/qwen3-tts.cpp','8fa5b30604b67b82fd9df7c30c91e78b42b54571','d4d910b4a811a684bf87af3347ac3955b66e1068fa629d23d3db26517b94d96d',''),('ggml-org/ggml','3af5f5760e19a96427f5f7a93b79cbdf3d4b265b','8fa6c36abf1456e412906c72ef82267d749e6741e39554932ffac5a6f901ad4f','ggml')]
marker=DEST/'AIH_SOURCE.json'
if marker.exists():
    assert json.loads(marker.read_text())['sources']==[list(x) for x in SOURCES], 'Unexpected source revision; inspect snapshot before restoring'
    print('Qwen3-TTS pinned sources already restored');raise SystemExit(0)
assert not DEST.exists(), f'{DEST} exists without a source marker; inspect before continuing'
for repo,commit,sha,subdir in SOURCES:
    archive=ROOT/'build'/f"{repo.split('/')[-1]}-{commit}.tar.gz"
    archive.parent.mkdir(parents=True,exist_ok=True)
    if not archive.exists():
        with urllib.request.urlopen(f'https://codeload.github.com/{repo}/tar.gz/{commit}',timeout=60) as response,archive.open('wb') as output:
            while chunk:=response.read(1024*1024):output.write(chunk)
    with archive.open('rb') as stream:assert hashlib.file_digest(stream,'sha256').hexdigest()==sha,'Source checksum mismatch'
    dest=DEST/subdir;dest.mkdir(parents=True,exist_ok=True)
    with tarfile.open(archive) as tar:
        for member in tar.getmembers():
            parts=Path(member.name).parts[1:]
            if not parts:continue
            assert not member.issym() and not member.islnk(), 'Unexpected linked source'
            target=dest.joinpath(*parts).resolve();assert target.is_relative_to(dest.resolve())
            if member.isdir():target.mkdir(parents=True,exist_ok=True)
            elif member.isfile():
                target.parent.mkdir(parents=True,exist_ok=True)
                with tar.extractfile(member) as source,target.open('wb') as output:output.write(source.read())
# Poll the app cancellation flag at every generated audio frame (both generation paths).
source=DEST/'src'/'tts_transformer.cpp'
text=source.read_text(encoding='utf-8')
loop='    for (int frame = 0; frame < max_len; ++frame) {'
assert text.count(loop)==2
text='extern "C" bool aih_tts_cancelled();\n'+text.replace(loop,loop+'\n        if (aih_tts_cancelled()) { error_msg_ = "Synthesis cancelled"; return false; }')
source.write_text(text,encoding='utf-8',newline='\n')
marker.write_text(json.dumps({'sources':SOURCES,'patch':'AIH cooperative cancellation at both autoregressive frame loops v1'},indent=2),encoding='utf-8')
print('Qwen3-TTS sources restored with Android cancellation hook; model weights remain on demand')
