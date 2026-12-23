# Check every STORED zip entry: .so data must start on a 4096-byte boundary, everything else on 4 (zipalign -p 4 rules).
import struct, sys, zipfile
p = sys.argv[1]; f = open(p, 'rb'); bad = 0; n = 0
for zi in zipfile.ZipFile(p).infolist():
    f.seek(zi.header_offset); h = f.read(30)
    assert h[:4] == b'PK\x03\x04', zi.filename
    fn, ex = struct.unpack_from('<HH', h, 26); data = zi.header_offset + 30 + fn + ex
    if zi.compress_type != 0: continue
    n += 1; need = 4096 if zi.filename.endswith('.so') else 4
    ok = data % need == 0
    if zi.filename.endswith('.so') or not ok: print(('OK  ' if ok else 'BAD ') + f'{zi.filename} offset={data} align={need} stored')
    bad += not ok
print(f'{p}: {n} stored entries, {bad} misaligned'); sys.exit(1 if bad else 0)
