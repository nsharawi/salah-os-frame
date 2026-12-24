# bump_version.py IN.apk OUT.apk N : the same APK with its manifest versionCode raised by N (WebView-update tests only:
# a "newer" WebView to offer a test copy of the app). Output is unsigned; sign it next.
import struct, sys, zipfile
src, out, n = sys.argv[1], sys.argv[2], int(sys.argv[3])
z = zipfile.ZipFile(src); m = bytearray(z.read('AndroidManifest.xml'))
VC = 0x0101021b; pos = 8; rmap = []; done = False
while pos < len(m):
    t, hs, size = struct.unpack_from('<HHI', m, pos)
    if t == 0x0180: rmap = list(struct.unpack_from('<%dI' % ((size - hs) // 4), m, pos + hs))
    if t == 0x0102 and not done:
        ac = struct.unpack_from('<H', m, pos + 28)[0]; a0 = pos + 36
        for k in range(ac):
            o = a0 + 20 * k; name = struct.unpack_from('<I', m, o + 4)[0]; dt = m[o + 15]
            if name < len(rmap) and rmap[name] == VC and dt in (0x10, 0x11):
                v = struct.unpack_from('<I', m, o + 16)[0]; struct.pack_into('<I', m, o + 16, v + n)
                print('versionCode', v, '->', v + n); done = True
    pos += size
if not done: sys.exit('versionCode not found')
w = zipfile.ZipFile(out, 'w')
for info in z.infolist():
    if info.filename.startswith('META-INF/'): continue
    ni = zipfile.ZipInfo(info.filename, date_time=info.date_time); ni.compress_type = info.compress_type; ni.external_attr = info.external_attr
    w.writestr(ni, bytes(m) if info.filename == 'AndroidManifest.xml' else z.read(info.filename))
w.close()
