#!/bin/bash
# Puts the signed app where devices look for it: apk (every device) or apk-test (one device, by hand).
# publish.sh <code folder>; needs N (build number), REF, LIVE
set -euo pipefail
CODE=$1; BR=apk-test; [ "$LIVE" = true ] && [ "$REF" = main ] && BR=apk
APK=$CODE/app/build/outputs/apk/debug/app-debug.apk
OUT=$(mktemp -d); cp "$APK" "$OUT/salah-os.apk"
git fetch -q origin apk
git show FETCH_HEAD:salah-os.apk > "$OUT/live.apk"
git show FETCH_HEAD:version.json > "$OUT/live.json"
git show FETCH_HEAD:notes-seen.json > "$OUT/seen.json" 2>/dev/null || echo '{}' > "$OUT/seen.json"
git show FETCH_HEAD:webview/version.json > "$OUT/wv.json" 2>/dev/null || rm -f "$OUT/wv.json"
# devices refuse an update signed with another key
SIGN=${APKSIGNER:-$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)}
cert() { "$SIGN" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | sort -u; }
NEW=$(cert "$OUT/salah-os.apk"); OLD=$(cert "$OUT/live.apk")
[ -n "$NEW" ] && [ "$NEW" = "$OLD" ] || { echo "Signed with a different key from the live app: not published"; exit 1; }
SHA=$(git -C "$CODE" rev-parse --short=7 HEAD)
OUT=$OUT CODE=$CODE BR=$BR python3 - <<'PY'
import json, hashlib, os
o, n = os.environ['OUT'], int(os.environ['N'])
def rd(p):
    try: return json.load(open(p)) or {}
    except Exception: return {}
cur, seen, live = rd(os.environ['CODE'] + '/release-notes.json'), rd(o + '/seen.json'), json.load(open(o + '/live.json'))
code = 100 + n
if code <= live['versionCode']: raise SystemExit('Build number is not above the live one: not published')
b = open(o + '/salah-os.apk', 'rb').read()
d = {'versionCode': code, 'versionName': '1.0.%d' % n, 'sha256': hashlib.sha256(b).hexdigest(), 'size': len(b)}
if os.environ['BR'] == 'apk':
    # only the lines no earlier release has shown
    d['notes'] = {k: [x for x in v if x not in (seen.get(k) or [])] for k, v in cur.items()}
    json.dump({k: list(dict.fromkeys((seen.get(k) or []) + v)) for k, v in cur.items()}, open(o + '/notes-seen.json', 'w'), ensure_ascii=False)
else:
    d['branch'], d['notes'] = os.environ['REF'], cur
json.dump(d, open(o + '/version.json', 'w'), ensure_ascii=False)
PY
git config user.name salah-os-build; git config user.email build@users.noreply.github.com
git checkout -q --orphan out; git rm -rfq .
cp "$OUT/salah-os.apk" "$OUT/version.json" .
if [ $BR = apk ]; then cp "$OUT/notes-seen.json" .; [ ! -f "$OUT/wv.json" ] || { mkdir -p webview; cp "$OUT/wv.json" webview/version.json; }; fi
git add -A; git commit -qm "1.0.$N ($SHA)"
git push -qf origin "HEAD:refs/heads/$BR"
echo "Published 1.0.$N to $BR"
