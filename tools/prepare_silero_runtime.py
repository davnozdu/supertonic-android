#!/usr/bin/env python3
"""Pin the Android runtime used by ruvoice 0.18.0; no model conversion.

Its ARM64 ExecuTorch build disables LLM kernels and uses outline atomics,
avoiding the official AAR's ARMv8.1-only atomics on older ARM64 phones.
Java classes come from the official 1.5.0 XNNPACK AAR.
"""
import hashlib
from pathlib import Path
import shutil
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CACHE = ROOT / '.silero-runtime-cache'
CACHE.mkdir(exist_ok=True)

def fetch(name, url, digest):
    path = CACHE / name
    prebuilt = ROOT / 'tools/prebuilt' / name
    if prebuilt.exists() and hashlib.sha256(prebuilt.read_bytes()).hexdigest() == digest:
        # kept in the repository so CI never depends on the release CDN, which answers 502/504 now and then
        shutil.copyfile(prebuilt, path)
        return path
    if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        part = path.with_suffix('.part')
        try:
            with urllib.request.urlopen(url, timeout=120) as src, part.open('wb') as dst:
                shutil.copyfileobj(src, dst)
        except Exception as exc:  # GitHub sometimes answers 502/504 for release assets
            print(f'download failed ({exc}); falling back to the committed copy')
            committed = ROOT / 'app/libs/executorch-1.5.0-arm64.aar'
            if committed.exists() and hashlib.sha256(committed.read_bytes()).hexdigest() == digest:
                part.unlink(missing_ok=True)
                shutil.copyfile(committed, path)
                return path
            raise
        if hashlib.sha256(part.read_bytes()).hexdigest() != digest:
            part.unlink()
            raise RuntimeError('Runtime checksum mismatch: ' + name)
        part.replace(path)
    return path

out = ROOT / 'app/libs/executorch-1.5.0-arm64.aar'
out.parent.mkdir(exist_ok=True)
verified = fetch('executorch-1.5.0-arm64.aar',
    'https://github.com/davnozdu/supertonic-android/releases/download/russian-resources-v2/executorch-1.5.0-arm64.aar',
    '6c870ec2ad275afcd695957241763ce471a59398ffba31242acd24304427dc37')
import shutil
shutil.copyfile(verified,out)
print('Prepared verified mirrored ARM64 ExecuTorch 1.5.0 runtime')
