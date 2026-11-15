#!/usr/bin/env python3
"""Package application classes only, with a deterministic manifest and dates."""
from pathlib import Path
import struct
import zipfile

root=Path(__file__).resolve().parents[1]
build=root/'build'
test_names={p.stem for p in (root/'tests/java').glob('*.java')}
with zipfile.ZipFile(root/'project2.jar','w',zipfile.ZIP_DEFLATED) as jar:
    def add(name,data):
        info=zipfile.ZipInfo(name,(2026,1,1,0,0,0));info.compress_type=zipfile.ZIP_DEFLATED
        jar.writestr(info,data)
    add('META-INF/MANIFEST.MF',b'Manifest-Version: 1.0\r\nMain-Class: db.Main\r\n\r\n')
    for p in sorted(build.rglob('*.class')):
        if p.name.split('$')[0].split('.')[0] in test_names:continue
        data=p.read_bytes()
        if struct.unpack('>H',data[6:8])[0]>61:raise RuntimeError(f'{p.name} is not Java 17 bytecode; run make clean all')
        add(p.relative_to(build).as_posix(),data)
