# rename_webview.py IN.apk OUT.apk [NEW_PACKAGE]
# Turns LineageOS's prebuilt WebView (package com.android.webview) into the Salah OS WebView (com.salahos.webview), so
# it can live in /product next to the stock WebView in /system. Android 13 keeps the first copy of a package name it
# finds and /system is read first, so a same-name copy in /product would be skipped. The new name has the same length,
# so the binary manifest and resource table are patched in place:
#   - the manifest's package name and its own content-provider authorities (they must not clash with the stock WebView)
#   - the resource table's package name (WebView finds its own resources by its package name)
# Left as they are, because the framework or the WebView code use them by these exact names:
#   - com.android.webview.WebViewLibrary (the meta-data key Android reads for the native library)
#   - com.android.webview.SHOW_DEV_UI (an intent action that the code hard-codes)
# The code (classes.dex) and the native library are not touched. The output is unsigned (no META-INF); sign it next.
import struct, sys, zipfile

src, out = sys.argv[1], sys.argv[2]
new = sys.argv[3] if len(sys.argv) > 3 else 'com.salahos.webview'
OLD_S = 'com.android.webview'
if len(new) != len(OLD_S): sys.exit('the new package name must have %d characters' % len(OLD_S))
OLD, NEW = OLD_S.encode('utf-16le'), new.encode('utf-16le')
KEEP = {'com.android.webview.WebViewLibrary', 'com.android.webview.SHOW_DEV_UI'}

z = zipfile.ZipFile(src)
m = bytearray(z.read('AndroidManifest.xml'))
pos = 8
_, hs, _ = struct.unpack_from('<HHI', m, pos)
count, _, flags, strings_start, _ = struct.unpack_from('<IIIII', m, pos + 8)
if flags & 0x100: sys.exit('the manifest string pool is UTF-8; this script expects UTF-16')
offsets = struct.unpack_from('<%dI' % count, m, pos + hs)
renamed = []
for o in offsets:
    o += pos + strings_start
    n = struct.unpack_from('<H', m, o)[0]
    s = m[o + 2:o + 2 + 2 * n].decode('utf-16le')
    if s.startswith(OLD_S) and s not in KEEP:
        m[o + 2:o + 2 + len(OLD)] = NEW
        renamed.append(s)
if OLD_S not in renamed: sys.exit('package name not found in the manifest')
print('manifest: renamed', len(renamed), 'strings:', ', '.join(renamed))

a = bytearray(z.read('resources.arsc'))
i = a.find(b'\x00\x02\x20\x01')            # RES_TABLE_PACKAGE_TYPE chunk
if i < 0 or a[i + 12:i + 12 + len(OLD)] != OLD: sys.exit('resource table package name not found')
a[i + 12:i + 12 + len(OLD)] = NEW
print('resources.arsc: package name now', new)

w = zipfile.ZipFile(out, 'w')
for info in z.infolist():
    if info.filename.startswith('META-INF/'): continue      # old signature; the signer adds the new one
    data = bytes(m) if info.filename == 'AndroidManifest.xml' else bytes(a) if info.filename == 'resources.arsc' else z.read(info.filename)
    ni = zipfile.ZipInfo(info.filename, date_time=info.date_time)
    ni.compress_type = info.compress_type
    ni.external_attr = info.external_attr
    w.writestr(ni, data)
w.close()
print('written', out)
