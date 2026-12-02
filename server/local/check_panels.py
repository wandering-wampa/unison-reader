"""Exercises the comic panels routes against the local server started with a comics folder:
    .\\Start-LocalServer.ps1 -Comics <folder>
then  python server/local/check_panels.py [base [folder]]
folder holds credentials.txt (a line "admin <password>"); it defaults to build/local-server, as for check_comics.py.
Checks the answers' shape, polling until an issue is complete, the status counts, the download with the panels and the preview page.
It works with whatever detector the server has. Prints PASS or the first thing that was wrong. It signs in with the fixture's test account;
nothing secret is printed."""
import io, json, os, sys, time, urllib.request, urllib.error, zipfile

BASE = sys.argv[1] if len(sys.argv) > 1 else 'http://localhost:8099'
ROOT = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.path.dirname(__file__), '..', '..', 'build', 'local-server')
creds = dict(l.split() for l in open(os.path.join(ROOT, 'credentials.txt')).read().splitlines() if l.strip())
LIMIT = 240
checks = [0]


def ok(cond, what):
    checks[0] += 1
    if not cond: sys.exit('FAIL: ' + what)


def raw(method, path, body=None, token=None, headers=None, device='panels-check'):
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


s, a = call('POST', '/api/login', {'name': 'admin', 'password': creds['admin'], 'device': 'panels-check'})
ok(s == 200, 'sign in')
token = a['token']

s, lst = call('GET', '/api/comics', token=token)
ok(s == 200 and lst['enabled'] is True and lst['series'], 'comics are on and there are series')
issues = []
for x in lst['series']:
    s, d = call('GET', '/api/comics/series/' + x['id'], token=token)
    issues += [i for i in d['issues'] if i['status'] == 'ready']
ok(len(issues) >= 2, 'at least two ready issues')
first, second = issues[0], issues[-1]

# ---- signed out
ok(raw('GET', '/api/comics/panels')[0] == 401, 'the status needs a sign-in')
ok(raw('GET', f"/api/comics/issues/{first['id']}/panels")[0] == 401, 'the panels need a sign-in')
ok(raw('GET', '/api/comics/issues/nope/panels', token=token)[0] == 404, 'an unknown issue has no panels')


def check_answer(ans, issue):
    ok(ans['issue'] == issue['id'], 'the answer names the issue')
    ok(isinstance(ans['version'], int) and isinstance(ans['stamp'], int), 'version and stamp are numbers')
    ok(len(ans['pages']) == issue['pages'], f"one entry per page: {len(ans['pages'])} of {issue['pages']}")
    for n, p in enumerate(ans['pages']):
        ok(p['page'] == n, 'pages are in order')
        ok(p['state'] in ('ready', 'none', 'pending'), 'a known state: ' + str(p['state']))
        if p['state'] == 'pending':
            ok(p['width'] == 0 and p['height'] == 0 and p['panels'] == [] and p['rtl'] == [], 'a pending page is empty')
            continue
        ok((p['state'] == 'ready') == (len(p['panels']) > 0), 'ready means at least one rectangle')
        for r in p['panels']:
            ok(len(r) == 4 and all(0 <= v <= 1 for v in r), f'a rectangle inside 0..1: {r}')
            ok(r[0] + r[2] <= 1.0005 and r[1] + r[3] <= 1.0005, f'a rectangle inside the page: {r}')
        ok(sorted(p['rtl']) == list(range(len(p['panels']))), 'rtl is a permutation of the indices')
        ok(0 <= p['confidence'] <= 1, 'confidence in 0..1')


def poll(issue, start=0):
    end = time.time() + LIMIT
    while True:
        s, ans = call('GET', f"/api/comics/issues/{issue['id']}/panels?from={start}", token=token)
        ok(s == 200, 'the panels answer 200, got ' + str(s))
        check_answer(ans, issue)
        if ans['complete'] or not ans['enabled']: return ans
        ok(time.time() < end, f"the panels of {issue['id']} complete within {LIMIT} s")
        time.sleep(1)


# ---- an issue, asked from its middle
first_start = first['pages'] // 2
s, h0, hh = raw('GET', f"/api/comics/issues/{first['id']}/panels?from={first_start}", token=token)
ok(s == 200, 'the first ask answers at once')
ans = poll(first, first_start)
ok(ans['enabled'], 'panels are on (the server is not in mode off)')
ok(ans['complete'], 'complete after polling')
s, body, h = raw('GET', f"/api/comics/issues/{first['id']}/panels", token=token)
ok(s == 200 and h.get('ETag') == f"\"{ans['stamp']}-panels-{ans['version']}\"", 'a complete answer has the stamp and version as its ETag: ' + str(h.get('ETag')))
ok('no-cache' in (h.get('Cache-Control') or ''), 'a complete answer is revalidated')
s, _, h2 = raw('GET', f"/api/comics/issues/{first['id']}/panels", token=token, headers={'If-None-Match': h.get('ETag')})
ok(s == 304, 'a matching ETag answers 304, got ' + str(s))

# ---- the status
s, st = call('GET', '/api/comics/panels', token=token)
ok(s == 200 and st['enabled'] is True and st['mode'] in ('all', 'open'), 'the status says the mode')
ok(st['version'] == ans['version'], 'the status has the version')
ok(st['pages'] >= sum(i['pages'] for i in issues) and st['done'] >= first['pages'], f"the status counts the pages: {st}")
ok(st['done'] <= st['pages'], 'done is at most all pages')
ok(isinstance(st['running'], bool), 'running is a boolean')

# ---- the download with the panels
s, data, h = raw('GET', f"/api/comics/issues/{second['id']}/download?panels=1", token=token)
ok(s == 200, 'the download with panels answers 200, got ' + str(s))
ok(h.get('ETag') == f"\"{ans['stamp'] if second['id'] == first['id'] else json.loads(raw('GET', '/api/comics/issues/' + second['id'] + '/panels', token=token)[1])['stamp']}-download-panels-{ans['version']}\"", 'the download with panels has its own ETag: ' + str(h.get('ETag')))
z = zipfile.ZipFile(io.BytesIO(data))
names = z.namelist()
ok(names[-1] == 'panels.json', 'panels.json comes last')
ok(len(names) == second['pages'] + 1, 'the pages and panels.json')
inline = json.loads(z.read('panels.json'))
ok(inline['complete'] is True and all(p['state'] != 'pending' for p in inline['pages']), 'every page is computed in the download')
check_answer(inline, second)
s, now = call('GET', f"/api/comics/issues/{second['id']}/panels", token=token)
ok(s == 200 and now['complete'], 'after the download the issue is complete')
ok(now == inline, 'panels.json equals the route answer')
s, plain, h = raw('GET', f"/api/comics/issues/{second['id']}/download", token=token)
ok(s == 200 and 'panels.json' not in zipfile.ZipFile(io.BytesIO(plain)).namelist(), 'the plain download has no panels.json')
ok(len(zipfile.ZipFile(io.BytesIO(plain)).namelist()) == second['pages'], 'the plain download holds the pages only')
ok(raw('GET', f"/api/comics/issues/{second['id']}/download?panels=1")[0] == 401, 'the download with panels needs a sign-in')

# ---- the preview page, which only the local server has
s, html, h = raw('GET', '/dev/panels')
ok(s == 200 and b'panels.js' in html, '/dev/panels answers 200 on the local server, got ' + str(s))
s, js, h = raw('GET', '/dev/panels.js')
ok(s == 200 and b'unison.token' in js, '/dev/panels.js answers 200')

print(f'PASS ({checks[0]} checks)')
