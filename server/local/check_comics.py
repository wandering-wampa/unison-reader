"""Exercises the comics routes against the local server started with a comics folder:
    .\\Start-LocalServer.ps1 -Comics <folder>
then  python server/local/check_comics.py [base [folder]]
folder holds credentials.txt (a line "admin <password>") and data/comic-cache of the server being checked; it defaults to
build/local-server, and for the Compose stack (Test-Compose.ps1 -Comics) it is build/compose-test.
The folder is expected to hold seven comics in four series (one series with a group "Collected Editions", one whose only
file is in a group "Extras"; zip, RAR4 and RAR5 archives, one with WebP pages). Prints PASS or the first thing that was wrong.
It signs in with the fixture's test account; nothing secret is printed."""
import json, os, struct, sys, time, urllib.request, urllib.error

BASE = sys.argv[1] if len(sys.argv) > 1 else 'http://localhost:8099'
ROOT = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.path.dirname(__file__), '..', '..', 'build', 'local-server')
creds = dict(l.split() for l in open(os.path.join(ROOT, 'credentials.txt')).read().splitlines() if l.strip())
checks = [0]


def ok(cond, what):
    checks[0] += 1
    if not cond: sys.exit('FAIL: ' + what)


def raw(method, path, body=None, token=None, headers=None, device='comics-check'):
    req = urllib.request.Request(BASE + path, method=method, data=json.dumps(body).encode() if body is not None else None)
    req.add_header('Content-Type', 'application/json'); req.add_header('X-Device', device)
    if token: req.add_header('Authorization', 'Bearer ' + token)
    for k, v in (headers or {}).items(): req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=120) as r: return r.status, r.read(), r.headers
    except urllib.error.HTTPError as e:
        return e.code, e.read(), e.headers


def call(method, path, body=None, token=None, **kw):
    s, data, h = raw(method, path, body, token, **kw)
    return s, (json.loads(data) if data and 'json' in (h.get('Content-Type') or '') else None)


s, a = call('POST', '/api/login', {'name': 'admin', 'password': creds['admin'], 'device': 'comics-check'})
ok(s == 200, 'sign in')
token = a['token']

# ---- the list
ok(call('GET', '/api/comics')[0] == 401, 'comics need a sign-in')
s, lst = call('GET', '/api/comics', token=token)
ok(s == 200 and lst['enabled'] is True, 'comics are on')
series = lst['series']
ok(len(series) == 4, f'four series, got {len(series)}')
ok(sorted(x['issues'] for x in series) == [1, 2, 2, 2], 'issue counts 1, 2, 2, 2: ' + str(sorted(x['issues'] for x in series)))
ok(all(x['cover'] for x in series), 'every series has a cover issue')
ok(all(x['direction'] in ('ltr', 'rtl') for x in series), 'a direction on each series')
ok(any(x['publisher'] for x in series), 'a publisher is known')

issues = []
for x in series:
    s, d = call('GET', '/api/comics/series/' + x['id'], token=token)
    ok(s == 200 and d['series']['id'] == x['id'] and len(d['issues']) == x['issues'], 'series detail ' + x['id'])
    issues += d['issues']
ok(len(issues) == 7, 'seven issues')
ok(sorted({i['grp'] for i in issues}) == ['', 'Collected Editions', 'Extras'], 'the groups are the main run, Collected Editions and Extras: ' + str(sorted({i['grp'] for i in issues})))
ok(all(i['status'] == 'ready' and i['pages'] > 0 for i in issues), 'every issue ready with pages')
ok(sum(1 for i in issues if i['grp'] == 'Collected Editions') == 1 and sum(1 for i in issues if i['grp'] == 'Extras') == 1, 'one issue in each group')

# the issue route: previous and next in reading order
for x in series:
    d = call('GET', '/api/comics/series/' + x['id'], token=token)[1]
    ids = [i['id'] for i in d['issues']]
    for n, i in enumerate(ids):
        s, one = call('GET', '/api/comics/issues/' + i, token=token)
        ok(s == 200 and one['previous'] == (ids[n - 1] if n else None) and one['next'] == (ids[n + 1] if n + 1 < len(ids) else None), 'previous and next of ' + i)
        ok(one['direction'] in ('ltr', 'rtl'), 'the issue says its series direction')
ok(call('GET', '/api/comics/issues/nope', token=token)[0] == 404, 'an unknown issue is a 404')


# ---- pages and covers
def kind(b):
    if b[:3] == b'\xff\xd8\xff': return 'image/jpeg'
    if b[:4] == b'\x89PNG': return 'image/png'
    if b[:4] == b'GIF8': return 'image/gif'
    if b[:4] == b'RIFF' and b[8:12] == b'WEBP': return 'image/webp'
    return None


def jpeg_width(b):
    i = 2
    while i + 9 < len(b):
        if b[i] != 0xFF: i += 1; continue
        m = b[i + 1]
        if 0xC0 <= m <= 0xCF and m not in (0xC4, 0xC8, 0xCC): return struct.unpack('>H', b[i + 7:i + 9])[0]
        i += 2 + struct.unpack('>H', b[i + 2:i + 4])[0]
    return None


first, second, webp_issue = {}, {}, None
for i in issues:
    for n in (0, i['pages'] - 1):
        t = time.time(); s, data, h = raw('GET', f"/api/comics/issues/{i['id']}/pages/{n}", token=token); dt = time.time() - t
        ok(s == 200, f"page {n} of {i['id']} answers 200, got {s}")
        ok(kind(data) is not None, f"page {n} of {i['id']} is an image")
        ok((h.get('Content-Type') or '').split(';')[0] == kind(data), f"page {n} of {i['id']}: Content-Type {h.get('Content-Type')} for {kind(data)}")
        ok(h.get('ETag', '').startswith('"') and 'max-age=86400' in (h.get('Cache-Control') or '') and 'private' in h.get('Cache-Control'), 'ETag and Cache-Control on a page')
        if n == 0:
            first[i['id']] = dt
            if kind(data) == 'image/webp': webp_issue = i['id']
    ok(raw('GET', f"/api/comics/issues/{i['id']}/pages/{i['pages']}", token=token)[0] == 404, 'a page past the end is a 404')
    ok(raw('GET', f"/api/comics/issues/{i['id']}/pages/-1", token=token)[0] == 404, 'a negative page is a 404')
ok(webp_issue is not None, 'one issue has WebP pages')

# the slow one is the archive that had to be extracted: its pages are in the cache now, and a second request is fast
cache_dir = os.path.join(ROOT, 'data', 'comic-cache')
cached = [d for d in os.listdir(cache_dir) if os.path.isfile(os.path.join(cache_dir, d, '.done'))] if os.path.isdir(cache_dir) else []
ok(len(cached) >= 1, 'an archive was extracted into the page cache')
slowest = max(first, key=first.get)
ok(first[slowest] < 0.5 or slowest in cached, 'the slowest first request (%.1f s) is the one in the cache' % first[slowest])
for i in cached:
    t = time.time(); s, data, h = raw('GET', f'/api/comics/issues/{i}/pages/0', token=token); dt = time.time() - t
    ok(s == 200 and dt < 1.0, 'a cached issue answers its page again quickly (%.2f s)' % dt)
print('  cached issues: %d, slowest first page %.1f s' % (len(cached), first[slowest]))

# a repeat with the ETag is a 304
i0 = issues[0]['id']
s, data, h = raw('GET', f'/api/comics/issues/{i0}/pages/0', token=token)
s2, d2, h2 = raw('GET', f'/api/comics/issues/{i0}/pages/0', token=token, headers={'If-None-Match': h['ETag']})
ok(s2 == 304 and not d2, 'If-None-Match gives a 304')

for i in issues:
    s, data, h = raw('GET', f"/api/comics/issues/{i['id']}/cover", token=token)
    ok(s == 200, 'cover of ' + i['id'])
    if i['id'] == webp_issue:
        ok(kind(data) == 'image/webp', 'the WebP issue sends its page as the cover')
    else:
        ok(kind(data) == 'image/jpeg', 'a cover is a JPEG')
        ok(jpeg_width(data) is not None and jpeg_width(data) <= 480, 'cover at most 480 px wide, got %s' % jpeg_width(data))
    s2, d2, _ = raw('GET', f"/api/comics/issues/{i['id']}/cover", token=token, headers={'If-None-Match': h['ETag']})
    ok(s2 == 304, 'a cover has a working ETag')

# the images load with the web client's cookie, and nothing else does
s, data, h = raw('POST', '/api/login', {'name': 'admin', 'password': creds['admin'], 'device': 'comics-check-web', 'web': True})
cookie = (h.get('Set-Cookie') or '').split(';')[0]
ok(s == 200 and cookie.startswith('unison='), 'the web sign-in sets a cookie')
for path in (f'/api/comics/issues/{i0}/pages/0', f'/api/comics/issues/{i0}/cover'):
    ok(raw('GET', path, headers={'Cookie': cookie})[0] == 200, 'cookie may load ' + path.split('/')[-1])
ok(raw('GET', f'/api/comics/issues/{i0}/position', headers={'Cookie': cookie})[0] == 401, 'the cookie does not open the position route')
ok(raw('GET', f'/api/comics/issues/{i0}/pages/0')[0] == 401, 'no sign-in, no page')

# ---- the download: one stored zip of the pages, entry N is page N
import io, zipfile
for i in issues:
    ok(isinstance(i.get('size'), int) and i['size'] > 0, f"issue {i['id']} lists its size, got {i.get('size')}")
    ok(call('GET', '/api/comics/issues/' + i['id'], token=token)[1]['issue']['size'] == i['size'], 'the issue detail lists the same size')
    s, data, h = raw('GET', f"/api/comics/issues/{i['id']}/download", token=token)
    ok(s == 200, f"download of {i['id']} answers 200, got {s}")
    ok((h.get('Content-Type') or '').split(';')[0] == 'application/zip', 'download is application/zip')
    ok((h.get('Content-Disposition') or '').startswith('attachment') and '.zip' in h.get('Content-Disposition'), 'download is an attachment')
    ok('no-store' in (h.get('Cache-Control') or ''), 'download is not cached')
    ok(zipfile.is_zipfile(io.BytesIO(data)), f"download of {i['id']} is a zip")
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        infos = z.infolist()
        ok(z.testzip() is None, 'the zip is sound')
        ok(len(infos) == i['pages'], f"download of {i['id']} holds {len(infos)} entries, the issue has {i['pages']} pages")
        ok(all(e.compress_type == zipfile.ZIP_STORED for e in infos), 'every entry is stored')
        ok(all(e.filename.split('.')[0] == '%04d' % n for n, e in enumerate(infos)), 'entries are named by page number')
        for n in sorted({0, i['pages'] // 2, i['pages'] - 1}):
            page = raw('GET', f"/api/comics/issues/{i['id']}/pages/{n}", token=token)[1]
            ok(z.read(infos[n]) == page, f"entry {n} of {i['id']} equals the page route's bytes")
            ok(infos[n].filename.endswith({'image/jpeg': '.jpg', 'image/png': '.png', 'image/gif': '.gif', 'image/webp': '.webp'}[kind(page)]), f"entry {n} of {i['id']} has the extension of its type")
ok(raw('GET', f'/api/comics/issues/{i0}/download')[0] == 401, 'no sign-in, no download')
ok(raw('GET', '/api/comics/issues/nope/download', token=token)[0] == 404, 'an unknown issue has no download')

# ---- places
target = next(i for i in issues if i['pages'] >= 3)
tid, last = target['id'], target['pages'] - 1
path = f'/api/comics/issues/{tid}/position'
s, p = call('GET', path, token=token)
ok(s == 200 and p['page'] == 0 and p['done'] is False, 'no place yet')
s, a1 = call('PUT', path, {'page': 1, 'device': 'check-a', 'name': 'Check A'}, token=token)
ok(s == 200 and a1['page'] == 1 and a1['by'] == 'Check A' and a1['updated'] > 0, 'a place is saved')
ok(call('GET', path, token=token)[1]['page'] == 1, 'the place reads back')
time.sleep(0.05)
s, b1 = call('PUT', path, {'page': 2, 'device': 'check-b', 'name': 'Check B'}, token=token)
ok(s == 200 and b1['page'] == 2, 'a second device saves')
s, conflict = call('PUT', path + f"?base={a1['updated']}", {'page': 1, 'device': 'check-a', 'name': 'Check A'}, token=token)
ok(s == 409 and conflict['page'] == 2 and conflict['by'] == 'Check B', 'a stale base is refused with the newer place')
ok(call('GET', path, token=token)[1]['page'] == 2, 'the refused save wrote nothing')
s, again = call('PUT', path + f"?base={b1['updated']}", {'page': 1, 'device': 'check-a', 'name': 'Check A'}, token=token)
ok(s == 200 and again['page'] == 1, 'a current base is accepted')
s, end = call('PUT', path, {'page': last, 'device': 'check-a', 'name': 'Check A'}, token=token)
ok(s == 200 and end['done'] is True, 'the last page marks it read')
listed = {x['id']: x for x in call('GET', '/api/comics', token=token)[1]['series']}
sid = next(x['id'] for x in series if tid in [i['id'] for i in call('GET', '/api/comics/series/' + x['id'], token=token)[1]['issues']])
ok(listed[sid]['read'] == 1, 'the series counts one read')
s, one = call('GET', '/api/comics/issues/' + tid, token=token)
ok(one['position']['done'] is True, 'the issue shows it done')
s, un = call('DELETE', f'/api/comics/issues/{tid}/read', token=token)
ok(s == 200 and un['done'] is False and un['page'] == 0, 'unread')
ok(call('GET', '/api/comics', token=token)[1]['series'][0] is not None and sum(x['read'] for x in call('GET', '/api/comics', token=token)[1]['series']) == 0, 'nothing is read after that')
s, rd = call('PUT', f'/api/comics/issues/{tid}/read', token=token)
ok(s == 200 and rd['done'] is True, 'mark read')
call('DELETE', f'/api/comics/issues/{tid}/read', token=token)
ok(call('PUT', path, {'page': -1}, token=token)[0] == 400, 'a negative page is a 400')

# ---- health stays quiet
s, h = call('GET', '/api/health', token=token)
ok(s == 200 and h['libraryNotes'] == [] and h['libraryEmpty'] == [], 'health has no library notes')

print(f'PASS ({checks[0]} checks)')
