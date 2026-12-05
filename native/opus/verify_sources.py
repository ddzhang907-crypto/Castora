"""Verify the pinned, unmodified libopus source before CMake configures a native build."""
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parent / 'third_party'
manifest = json.loads((root / 'sources.json').read_text(encoding='utf-8'))
for relative, expected in manifest['files'].items():
    path = root / relative
    if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise SystemExit('libopus source hash mismatch: ' + relative)
print('Verified libopus', manifest['version'], len(manifest['files']), 'source files')
