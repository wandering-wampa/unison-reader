import fs from 'node:fs';
import assert from 'node:assert/strict';
import test from 'node:test';

const appJs = fs.readFileSync(new URL('../../main/resources/web/app.js', import.meta.url), 'utf8');
const videoJs = fs.readFileSync(new URL('../../main/resources/web/video.js', import.meta.url), 'utf8');
const comicJs = fs.readFileSync(new URL('../../main/resources/web/comic.js', import.meta.url), 'utf8');
const readerJs = fs.readFileSync(new URL('../../main/resources/web/reader.js', import.meta.url), 'utf8');

function makeStorage() {
  const map = new Map();
  return {
    getItem: k => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => { map.set(k, String(v)); },
    removeItem: k => { map.delete(k); },
    _map: map,
  };
}

class FakeNode {
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    this.tag = tag.toLowerCase();
    this.children = [];
    this.attrs = {};
    this.dataset = {};
    this.style = { setProperty() {} };
    this.className = '';
    this.value = '';
    this.hidden = false;
    this.paused = true;
    this.ended = false;
    this.seeking = false;
    this.currentTime = 0;
    this.duration = 3600;
    this.playbackRate = 1;
    this.volume = 1;
    this.muted = false;
    this.textTracks = [];
    this.playCalls = 0;
    this.listeners = new Map();
    this.classList = {
      add: (...ns) => { this.className = [...new Set([...this.className.split(' ').filter(Boolean), ...ns])].join(' '); },
      remove: (...ns) => { this.className = this.className.split(' ').filter(v => !ns.includes(v)).join(' '); },
      toggle: (n, on) => { if (on) this.classList.add(n); else this.classList.remove(n); },
      contains: n => this.className.split(' ').includes(n),
    };
  }
  get textContent() { return this._text ?? this.children.map(c => c.textContent).join(''); }
  set textContent(v) { this._text = String(v); this.children = []; }
  setAttribute(k, v) { this.attrs[k] = String(v); if (k === 'class') this.className = String(v); if (k === 'hidden') this.hidden = true; }
  getAttribute(k) { return this.attrs[k] ?? null; }
  removeAttribute(k) { delete this.attrs[k]; if (k === 'src') this.src = ''; }
  addEventListener(type, fn, opts) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push({ fn, once: !!(opts && opts.once) });
  }
  removeEventListener(type, fn) {
    const arr = this.listeners.get(type);
    if (!arr) return;
    this.listeners.set(type, arr.filter(x => x.fn !== fn));
  }
  dispatch(type, ev = {}) {
    const arr = [...(this.listeners.get(type) || [])];
    for (const item of arr) {
      if (item.once) this.removeEventListener(type, item.fn);
      item.fn(ev);
    }
  }
  append(...kids) {
    for (const k of kids.flat()) {
      if (k == null || k === false) continue;
      if (k instanceof FakeNode) { k.parent = this; this.children.push(k); }
      else { const t = new FakeNode('#text'); t._text = String(k); t.parent = this; this.children.push(t); }
    }
  }
  appendChild(k) { this.append(k); return k; }
  replaceChildren(...kids) {
    assert.ok(kids.every(k => k != null && k !== false), 'replaceChildren must not receive nullish/false values');
    for (const c of this.children) c.parent = null;
    this.children = [];
    this._text = undefined;
    this.append(...kids);
  }
  querySelectorAll(sel) {
    const parts = sel.split(',').map(s => s.trim());
    const match = n => parts.some(p => {
      if (p.startsWith('.')) return n.classList.contains(p.slice(1));
      if (p.startsWith('#')) return n.attrs.id === p.slice(1);
      const attr = /^([a-z0-9-]+)?\[([a-z0-9-]+)(?:="([^"]*)")?\]$/i.exec(p);
      if (attr) {
        const tagOk = !attr[1] || n.tag === attr[1].toLowerCase();
        const has = attr[2] === 'open' ? (!!n.open || 'open' in n.attrs) : attr[2] in n.attrs;
        return tagOk && (attr[3] === undefined ? has : n.attrs[attr[2]] === attr[3]);
      }
      return n.tag === p.toLowerCase();
    });
    return this.children.flatMap(c => [...(match(c) ? [c] : []), ...c.querySelectorAll(sel)]);
  }
  querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
  closest() { return null; }
  contains(node) {
    for (let n = node; n; n = n.parent) if (n === this) return true;
    return false;
  }
  focus() { document.activeElement = this; }
  blur() { if (document.activeElement === this) document.activeElement = null; }
  remove() { if (this.parent) this.parent.children = this.parent.children.filter(c => c !== this); }
  canPlayType(t) { return t.includes('mp4') ? 'probably' : ''; }
  load() {}
  play() { this.paused = false; this.playCalls++; return Promise.resolve(); }
  pause() { this.paused = true; }
  getBoundingClientRect() { return { left: 0, right: 800, top: 0, bottom: 600, width: 800, height: 600 }; }
}

function installFakeDom() {
  const prev = {
    document: globalThis.document,
    window: globalThis.window,
    location: globalThis.location,
    navigator: globalThis.navigator,
    sessionStorage: globalThis.sessionStorage,
    localStorage: globalThis.localStorage,
    Node: globalThis.Node,
    addEventListener: globalThis.addEventListener,
    removeEventListener: globalThis.removeEventListener,
    matchMedia: globalThis.matchMedia,
    innerWidth: globalThis.innerWidth,
    innerHeight: globalThis.innerHeight,
  };
  const win = new FakeNode('window');
  const doc = new FakeNode('document');
  doc.body = new FakeNode('body');
  doc.head = new FakeNode('head');
  doc.visibilityState = 'visible';
  doc.createElement = tag => new FakeNode(tag);
  doc.createElementNS = (_, tag) => new FakeNode(tag);
  doc.createTextNode = txt => { const n = new FakeNode('#text'); n._text = String(txt); return n; };
  const view = new FakeNode('main');
  view.setAttribute('id', 'view');
  doc.body.append(view);
  doc.querySelector = sel => sel === '#view' ? view : doc.body.querySelector(sel);
  doc.getElementById = id => doc.querySelector('#' + id);
  globalThis.Node = FakeNode;
  globalThis.document = doc;
  globalThis.window = win;
  globalThis.location = new URL('http://127.0.0.1:8095/#/watch');
  globalThis.sessionStorage = makeStorage();
  globalThis.localStorage = makeStorage();
  globalThis.addEventListener = (t, fn, o) => win.addEventListener(t, fn, o);
  globalThis.removeEventListener = (t, fn) => win.removeEventListener(t, fn);
  globalThis.matchMedia = () => ({ matches: false });
  globalThis.innerWidth = 1200;
  globalThis.innerHeight = 900;
  return {
    win, doc, view,
    restore() {
      for (const [k, v] of Object.entries(prev)) {
        if (k === 'navigator') continue;
        if (v === undefined) delete globalThis[k];
        else globalThis[k] = v;
      }
    },
  };
}

async function importModuleFromSource(source, tag) {
  return import('data:text/javascript;base64,' + Buffer.from(source + `\n//# sourceURL=${tag}`).toString('base64'));
}

test('book browsing includes all 1000 cards and retries the audio cover', () => {
  const dom = installFakeDom();
  try {
    const create = dom.doc.createElement;
    dom.doc.createElement = tag => Object.assign(create(tag), { nodeType: 1 });
    const slice = (start, end) => appJs.slice(appJs.indexOf(start), appJs.indexOf(end, appJs.indexOf(start)));
    const bookGrid = new Function([
      slice('const el = ', 'const fmtClock = '),
      slice('const coverUrl = ', '\n'),
      slice('const coverOf = ', 'const progressOf = '),
      slice('function letterPicker(', '// A line under a detail'),
      'return bookGrid;',
    ].join('\n'))();
    const books = Array.from({ length: 1000 }, (_, i) => ({
      id: i, title: i < 999 ? 'Alpha ' + i : 'Zulu', cover: true, audioCover: true, coverVersion: 42,
    }));
    const page = bookGrid(books);
    const grid = page.querySelector('.grid');
    assert.equal(grid.children.length, 1000);
    assert.equal(page.querySelectorAll('option').at(-1).attrs.value, '999');
    const img = grid.children.at(-1).querySelector('img');
    assert.equal(img.attrs.loading, 'lazy');
    assert.equal(img.attrs.src, '/api/works/999/cover?v=42');
    img.dispatch('error', { currentTarget: img });
    assert.equal(img.src, '/api/works/999/cover?kind=audio');
  } finally { dom.restore(); }
});

test('video browsing crosses empty pages, retains results on retry and stops on leave', async () => {
  const dom = installFakeDom();
  try {
    const { renderWatch } = await importModuleFromSource(videoJs, 'browse-test');
    const offsets = [];
    let leave, box;
    const ctx = {
      setWatchTab() {}, onLeave(fn) { leave = fn; },
      show(node) { box = node; box.isConnected = true; },
      letterPicker() { return null; },
      async api(path) {
        const offset = Number(new URL(path, location.href).searchParams.get('offset'));
        offsets.push(offset);
        if (offsets.length === 3) throw new Error('temporary failure');
        const items = offset === 180 ? [] : [{ id: String(offset), title: 'A', poster: '/p', backdrop: '/b' }];
        return { offset, limit: 180, total: 361, items };
      },
    };
    await renderWatch(['watch', 'movies'], ctx);
    assert.deepEqual(offsets, [0, 180, 360]);
    assert.equal(box.querySelectorAll('.v-poster').length, 1);
    const retry = box.querySelector('button');
    assert.equal(retry.hidden, false);
    await retry.onclick();
    assert.deepEqual(offsets, [0, 180, 360, 360]);
    assert.equal(box.querySelectorAll('.v-poster').length, 2);
    assert.equal(retry.hidden, true);
    const img = box.querySelector('img');
    img.dispatch('error', { currentTarget: img });
    assert.equal(img.src, '/b?w=360');
    leave();
    await renderWatch(['watch', 'tv'], { ...ctx, api: async path => { leave(); return ctx.api(path); } });
    assert.deepEqual(offsets, [0, 180, 360, 360, 0]);
    assert.equal(box.querySelectorAll('.v-poster').length, 0);
  } finally { dom.restore(); }
});

test('finding 4: web sessions are partitioned by owner and never leak across sign-out/sign-in', async () => {
  const storage = makeStorage();
  storage.setItem('unison.sessions', JSON.stringify([{ work: 'legacy-book', kind: 'listen', started: 1000, ended: 15000 }]));
  const posted = [];
  let failNextPost = false;

  const sliceStart = appJs.indexOf('let authEpoch = 0;');
  const sliceEnd = appJs.indexOf('setInterval(() => sessions.flush(false), 60000);');
  const sessionsSnippet = appJs.slice(sliceStart, sliceEnd);
  const signOutSnippet = appJs.slice(appJs.indexOf('async function signOutHere()'), appJs.indexOf('async function accountView('));
  const signedInSnippet = appJs.slice(appJs.indexOf('const signedIn = a =>'), appJs.indexOf('// A server nobody has set up yet'));

  const harness = new Function(
    'localStorage', 'fetch', 'navigator', 'route', 'clearWatch', 'toast', 'location',
    `
    let activeHousehold = undefined, viewerId = undefined, appearanceSynced = false, mediaAuth = null;
    let podcastsLoad = null, comicsLoad = null, videoLoad = null;
    const places = { known: new Map() };
    const player = { work: null, podcast: null, podcastKnown: new Map(), podcastConflict: false, async close(flush = true) { if (flush && store.token) { sessions.end(); await sessions.flush(false); } else { sessions.open = null; } this.work = null; } };
    ${sessionsSnippet}
    ${signOutSnippet}
    ${signedInSnippet}
    return { store, sessions, player, signOutHere, signedIn, resetAuthState, api, getAuthEpoch: () => authEpoch };
    `,
  );

  const env = harness(
    storage,
    async (path, opts = {}) => {
      const auth = opts.headers?.Authorization || '';
      if (path === '/api/me/sessions' && opts.method === 'POST') {
        if (failNextPost) {
          failNextPost = false;
          return { ok: false, status: 503, statusText: 'Offline', headers: { get: () => 'application/json' }, json: async () => ({ message: 'Offline' }) };
        }
        posted.push({ auth, body: JSON.parse(opts.body) });
        return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ ok: true }) };
      }
      if (path.startsWith('/api/me/tokens/') && opts.method === 'DELETE') {
        return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ ok: true }) };
      }
      return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({}) };
    },
    {},
    () => {},
    () => {},
    () => {},
    { hash: '#/shelf', replace() {} },
  );

  env.signedIn({ token: 'tok-A-12345678', user: { id: 1, name: 'Alice' } });
  env.player.work = { id: 'book-A' };
  env.sessions.start('book-A', 'listen');
  env.sessions.open.started = Date.now() - 10_000;
  failNextPost = true;
  await env.signOutHere();
  assert.equal(posted.length, 0);
  assert.equal(env.store.token, '');

  env.signedIn({ token: 'tok-B-87654321', user: { id: 2, name: 'Bob' } });
  await env.sessions.flush(false);
  assert.equal(posted.length, 0);

  env.sessions.start('book-B', 'listen');
  env.sessions.open.started = Date.now() - 10_000;
  env.sessions.end();
  await env.sessions.flush(false);
  assert.equal(posted.length, 1);
  assert.equal(posted[0].auth, 'Bearer tok-B-87654321');
  assert.deepEqual(posted[0].body.map(s => s.work), ['book-B']);

  env.signedIn({ token: 'tok-A-newtoken', user: { id: 1, name: 'Alice' } });
  await env.sessions.flush(false);
  assert.equal(posted.length, 2);
  assert.equal(posted[1].auth, 'Bearer tok-A-newtoken');
  assert.deepEqual(posted[1].body.map(s => s.work), ['book-A']);
});

test('finding 9: delayed 401 from previous session never clears newer login token', async () => {
  const storage = makeStorage();
  let routed = 0;
  let resolveSlowFetch;

  const sliceStart = appJs.indexOf('let authEpoch = 0;');
  const sliceEnd = appJs.indexOf('// One id per browser');
  const apiSnippet = appJs.slice(sliceStart, sliceEnd);
  const signedInSnippet = appJs.slice(appJs.indexOf('const signedIn = a =>'), appJs.indexOf('// A server nobody has set up yet'));

  const harness = new Function(
    'localStorage', 'fetch', 'route', 'location',
    `
    let activeHousehold = undefined, viewerId = undefined, appearanceSynced = false, mediaAuth = null;
    let podcastsLoad = null, comicsLoad = null, videoLoad = null;
    const cache = { comics: null, podcasts: null, works: null, shelf: null, lists: null, details: new Map(), stats: null, chapters: new Map(), anchors: new Map(), video: null };
    const places = { known: new Map() };
    const sessions = { open: null };
    const player = { podcastKnown: new Map(), podcastConflict: false };
    const deviceId = () => 'web-test';
    ${apiSnippet}
    ${signedInSnippet}
    return { store, api, signedIn };
    `,
  );

  const env = harness(
    storage,
    () => new Promise(res => { resolveSlowFetch = res; }),
    () => { routed++; },
    { hash: '#/shelf', replace() {} },
  );

  env.signedIn({ token: 'tok-A', user: { id: 1, name: 'Alice' } });
  const slowReq = env.api('/api/works');
  env.signedIn({ token: 'tok-B', user: { id: 2, name: 'Bob' } });
  const routesBefore = routed;

  resolveSlowFetch({ ok: false, status: 401, statusText: 'Unauthorized', headers: { get: () => '' } });
  await assert.rejects(slowReq, /Session changed/);
  assert.equal(env.store.token, 'tok-B');
  assert.equal(env.store.user.id, 2);
  assert.equal(routed, routesBefore);
});

test('qa1 & qa16 (podcasts): 409 Stay here does not deadlock podcastQueue, unstarted sends ?base=0, and openPodcast reopen reconciles', async () => {
  const storage = makeStorage();
  storage.setItem('unison.token', 'tok-pod');
  const puts = [];
  let askReturn = false;
  let askCalls = 0;
  let epPlace = { position: 0, finished: false, updated: 0 };

  const playerStart = appJs.indexOf('const player = {');
  const playerEnd = appJs.indexOf("audio.addEventListener('timeupdate'");
  const playerSnippet = appJs.slice(playerStart, playerEnd);

  const audio = new FakeNode('audio');
  const nowChip = new FakeNode('a');
  nowChip.append(new FakeNode('b'), new FakeNode('span'));
  const harness = new Function(
    'localStorage', 'audio', '$', 'api', 'askBox', 'toast', 'sessions', 'places', 'cache', 'reader', 'fmtClock', 'chaptersOf', 'chapterAt', 'chapterName', 'detail', 'loadBookChapters', 'sentenceAt', 'savePlace', 'closeAskDialogs', 'navigator', 'location',
    `
    let authEpoch = 0;
    let suppressFlush = false;
    const store = { get token() { return localStorage.getItem('unison.token') || ''; } };
    const SPEEDS = [1, 1.5, 2], SLEEPS = [['off', 'Sleep']];
    ${playerSnippet}
    return { player, bumpEpoch: () => ++authEpoch };
    `,
  );

  let putCount = 0;
  const { player } = harness(
    storage,
    audio,
    sel => sel === '#now' ? nowChip : sel === '#now b' ? nowChip.children[0] : nowChip.children[1],
    async (path, opts = {}) => {
      if (path === '/api/podcasts/episodes/ep-1' && !opts.method) {
        return { episode: { id: 'ep-1', showId: 'sh-1', title: 'Ep 1', duration: 3600000, season: '' }, showTitle: 'Show', hasCover: false, place: { ...epPlace } };
      }
      if (opts.method === 'PUT' && path.startsWith('/api/podcasts/episodes/ep-1/position')) {
        puts.push({ path, body: opts.body });
        putCount++;
        if (putCount === 1) {
          throw Object.assign(new Error('Conflict'), { status: 409, body: { position: 2400000, finished: false, updated: 2000, by: 'Phone' } });
        }
        return { position: opts.body.position, finished: !!opts.body.finished, updated: 3000 };
      }
      return {};
    },
    async () => { askCalls++; return askReturn; },
    () => {},
    { open: null, end() {}, async flush() {} },
    { known: new Map(), cancelAsk() {} },
    { podcasts: {} },
    {},
    ms => `${Math.floor(ms / 1000)}s`,
    () => [],
    () => null,
    () => '',
    async () => ({}),
    async () => null,
    () => null,
    async () => ({ saved: { updated: 1 } }),
    () => {},
    {},
    { origin: 'http://127.0.0.1' },
  );

  // Open unstarted episode (updated === 0), play to 300s, push -> must send ?base=0, handle 409 Stay here with direct forced PUT (no deadlock!).
  const openP = player.openPodcast('ep-1', { play: false });
  await Promise.resolve();
  await Promise.resolve();
  audio.dispatch('loadedmetadata');
  await openP;
  audio.currentTime = 300;
  askReturn = false; // Stay here

  const withTimeout = p => Promise.race([p, new Promise((_, rej) => setTimeout(() => rej(new Error('DEADLOCK_TIMEOUT')), 1500))]);
  await withTimeout(player.push(false));
  assert.equal(puts.length, 2, '409 Stay here must send initial ?base=0 PUT and direct forced PUT');
  assert.ok(puts[0].path.endsWith('?base=0'), `Unstarted podcast save must include ?base=0, got ${puts[0].path}`);
  assert.ok(!puts[1].path.includes('?base='), `Forced Stay here PUT must omit ?base=, got ${puts[1].path}`);
  assert.equal(player.asking, false);

  // Reopen same episode while remote moved far ahead (updated=5000, position=2400s) and local moved to 350s:
  // must reconcile (ask user) rather than blindly bumping podcastKnown to 5000!
  audio.currentTime = 350;
  epPlace = { position: 2400000, finished: false, updated: 5000, by: 'Phone' };
  askReturn = null; // Dismiss
  const asksBefore = askCalls;
  await withTimeout(player.openPodcast('ep-1', { play: false }));
  assert.equal(askCalls, asksBefore + 1, 'openPodcast reopen with remote advance must prompt to reconcile');
  assert.equal(player.podcastKnown.get('ep-1'), 3000, 'Dismissed reopen conflict must not bump podcastKnown to remote 5000');
  assert.equal(player.podcastConflict, true);

  // player.close(true) must settle cleanly without hanging.
  await withTimeout(player.close(true));
  assert.equal(player.podcast, null);
});

test('qa2, qa3, qa16 & qa18 (video.js): early pause does not wipe to 0, loadedmetadata orders resume first, ?base=0 on unstarted, token switch suppresses keepalive, closed player ignores late 409 Go there', async () => {
  const dom = installFakeDom();
  try {
    const videoMod = await importModuleFromSource(videoJs, 'video-test.mjs');
    const setupPlayer = async ({ place, tokenRef, suppressRef, askConflict }) => {
      const puts = [];
      const keepalives = [];
      let renderedStage = null;
      const ctx = {
        preview: false,
        acquisition: false,
        discoverFilters: {},
        token: () => tokenRef.value,
        isSuppressed: () => suppressRef.value,
        closeConflict: () => {},
        setWatchTab() {},
        onLeave() { return () => {}; },
        show(node) { renderedStage = node; },
        sendKeepalive(path, opts, expectedToken) {
          if (suppressRef.value) return;
          if (expectedToken !== undefined && tokenRef.value !== expectedToken) return;
          keepalives.push({ path, body: JSON.parse(opts.body), auth: tokenRef.value });
        },
        askConflict: askConflict || (async () => null),
        async api(path, opts = {}) {
          if (path === '/api/video/items/movie%3A1') {
            return { id: 'movie:1', kind: 'movie', title: 'Movie 1', durationMs: 3600000, place };
          }
          if (path === '/api/video/prefs') return { autoNextEpisode: false };
          if (path === '/api/video/items/movie%3A1/play') {
            return { sessionId: 'sess-1', mode: 'direct', streamUrl: '/api/video/stream/1', startMs: place.positionMs || 0, durationMs: 3600000 };
          }
          if (opts.method === 'PUT' && path.includes('/position')) {
            puts.push({ path, body: opts.body, auth: tokenRef.value });
            if (opts.body.positionMs === 1860000 && place.triggerConflict) {
              throw Object.assign(new Error('Conflict'), { status: 409, body: { place: { positionMs: 3600000, updated: 9999, deviceName: 'TV' } } });
            }
            return { updated: 5000 };
          }
          return {};
        },
      };
      await videoMod.renderWatch(['watch', 'play', 'movie:1'], ctx);
      const videoEl = renderedStage.querySelector('video');
      return { videoEl, puts, keepalives };
    };

    // Case A (#2): Early pause before loadedmetadata must NOT wipe 30m resumed progress to 0;
    // loadedmetadata applies resume BEFORE updateTimeline so immediate closeIfOpen sends zero keepalives.
    const tokA = { value: 'tok-A' }, supA = { value: false };
    const a = await setupPlayer({ place: { positionMs: 1800000, updated: 1000 }, tokenRef: tokA, suppressRef: supA });
    a.videoEl.dispatch('pause');
    await Promise.resolve();
    assert.equal(a.puts.length, 0, 'Early pause before loadedmetadata must not wipe progress to 0');
    a.videoEl.dispatch('loadedmetadata');
    assert.equal(a.videoEl.currentTime, 1800, 'loadedmetadata must apply resume to 1800s');
    videoMod.closeIfOpen();
    assert.equal(a.keepalives.length, 0, 'Immediate close after loadedmetadata with no playback movement must send zero keepalives');

    // Case B (#3): Cross-tab token switch from tok-A to tok-B suppresses keepalive even after playback advances.
    const tokB = { value: 'tok-A' }, supB = { value: false };
    const b = await setupPlayer({ place: { positionMs: 1800000, updated: 1000 }, tokenRef: tokB, suppressRef: supB });
    b.videoEl.dispatch('loadedmetadata');
    b.videoEl.currentTime = 1860;
    b.videoEl.dispatch('timeupdate');
    tokB.value = 'tok-B'; // Tab 2 switched account
    videoMod.closeIfOpen();
    assert.equal(b.keepalives.length, 0, 'Cross-tab token switch must suppress outgoing video keepalive');

    // Case C (#16): Unstarted video (updated === 0) must send ?base=0 on save & keepalive.
    const tokC = { value: 'tok-A' }, supC = { value: false };
    const c = await setupPlayer({ place: { positionMs: 0, updated: 0 }, tokenRef: tokC, suppressRef: supC });
    c.videoEl.currentTime = 45;
    c.videoEl.dispatch('timeupdate');
    videoMod.closeIfOpen();
    assert.equal(c.keepalives.length, 1);
    assert.ok(c.keepalives[0].path.endsWith('?base=0'), `Unstarted video keepalive must carry ?base=0, got ${c.keepalives[0].path}`);

    // Case D (#18): Closing video.js while 409 dialog is open then resolving "Go there" must NOT seek or call video.play().
    let resolveAsk;
    const tokD = { value: 'tok-A' }, supD = { value: false };
    const d = await setupPlayer({
      place: { positionMs: 1800000, updated: 1000, triggerConflict: true },
      tokenRef: tokD,
      suppressRef: supD,
      askConflict: () => new Promise(res => { resolveAsk = res; }),
    });
    d.videoEl.dispatch('loadedmetadata');
    d.videoEl.currentTime = 1860;
    d.videoEl.dispatch('pause');
    for (let i = 0; i < 6; i++) await Promise.resolve();
    assert.ok(resolveAsk, '409 conflict should open conflict dialog');
    const playsBeforeClose = d.videoEl.playCalls;
    videoMod.closeIfOpen(true);
    d.videoEl.currentTime = 0;
    resolveAsk(true); // User clicks "Go there" after player already closed
    for (let i = 0; i < 6; i++) await Promise.resolve();
    assert.equal(d.videoEl.currentTime, 0, 'Closed player must not seek after post-close conflict resolution');
    assert.equal(d.videoEl.playCalls, playsBeforeClose, 'Closed player must not call play() after post-close conflict resolution');
  } finally {
    dom.restore();
  }
});

async function withTheaterPlayer(kind, check, { delayNext, autoplay = false } = {}) {
  const dom = installFakeDom();
  const mod = await importModuleFromSource(videoJs, 'theater-player-test.mjs');
  const positions = [], transitions = [], cleanups = new Set();
  const nextEpisode = kind === 'movie' ? null : { id: 'ep:2', title: 'Second', seasonNum: 2, episodeNum: 1 };
  const id = kind === 'movie' ? 'movie:1' : 'ep:1';
  let host;
  const ctx = {
    preview: true, discoverFilters: {}, setWatchTab() {}, sendKeepalive() {},
    show(n) { host = n; },
    onLeave(fn) { cleanups.add(fn); return () => cleanups.delete(fn); },
    advanceEpisode(raw) { transitions.push(raw); return true; },
    async api(path, opts) {
      if (path.endsWith('/prefs')) return { autoNextEpisode: autoplay, countdownSeconds: 3 };
      if (path.endsWith('/play')) return {
        sessionId: 'fixture', mode: 'direct', playbackInfo: { backend: 'preview', mode: 'direct' },
        streamUrl: '/api/video/stream/1', startMs: 0, durationMs: 3600000, nextEpisode,
        markers: [{ type: 'credits', final: true, startMs: 3590000, endMs: 3600000 }],
        chapters: [{ title: 'Intro', startMs: 0, endMs: 120000 }], audioTracks: [], subtitleTracks: [],
      };
      if (path.includes('/position')) { positions.push(opts.body); return { updated: 50 }; }
      if (path.includes('/items/')) {
        const second = path.endsWith('ep%3A2');
        if (second) await delayNext;
        return { id: second ? nextEpisode.id : id, kind, title: second ? 'Second' : 'First',
          showId: nextEpisode ? 'show:1' : null, durationMs: 3600000, place: { positionMs: 0, updated: 0 } };
      }
      return {};
    },
  };
  try {
    await mod.renderWatch(['watch', 'play', id], ctx);
    const video = host.querySelector('video');
    video.buffered = { length: 0 };
    video.dispatch('loadedmetadata');
    video.currentTime = 90;
    const finish = async () => {
      video.currentTime = video.duration;
      video.paused = video.ended = true;
      video.dispatch('pause');
      video.dispatch('ended');
      await new Promise(resolve => setImmediate(resolve));
    };
    const key = key => document.dispatch('keydown', { target: document.activeElement, key, preventDefault() {} });
    await check({ host, video, positions, transitions, finish, key, cleanups, ctx });
  } finally {
    mod.closeIfOpen();
    dom.restore();
  }
}

test('player panels keep directional navigation inside and restore their own opener', async () => {
  await withTheaterPlayer('episode', async ({ host, video, key }) => {
    const panel = host.querySelector('.vp-panel');
    assert.doesNotMatch(host.querySelector('.vp-top').textContent, /Direct Play|Transcode|Quality/);
    const actions = host.querySelector('.vp-controls-right').querySelectorAll('button');
    const more = actions.find(b => b.getAttribute('aria-label') === 'More options');
    for (const opener of [actions.find(b => b.getAttribute('aria-label').startsWith('Audio & Subtitles')), more]) {
      opener.focus();
      opener.dispatch('click');
      await Promise.resolve();
      assert.ok(!panel.hidden && panel.contains(document.activeElement), opener.textContent);
      key('ArrowRight');
      assert.ok(panel.contains(document.activeElement));
      assert.equal(video.currentTime, 90);
      key('Escape');
      assert.ok(panel.hidden && document.activeElement === opener);
    }
    more.dispatch('click');
    for (const label of ['Chapters', 'Quality & speed', 'Playback info']) {
      const option = panel.querySelectorAll('button').find(b => b.textContent.startsWith(label));
      option.dispatch('click');
      await Promise.resolve();
      assert.ok(!panel.hidden && panel.contains(document.activeElement));
      key('Escape');
      await Promise.resolve();
      assert.ok(!panel.hidden && document.activeElement === option);
    }
    key('Escape');
    assert.ok(panel.hidden && document.activeElement === more);
  });
});

test('horizontal navigation changes buttons while the timeline alone seeks', async () => {
  await withTheaterPlayer('episode', async ({ host, video, key }) => {
    const buttons = host.querySelector('.vp-controls-left').querySelectorAll('button');
    buttons[0].focus();
    key('ArrowRight');
    assert.ok(document.activeElement === buttons[1]);
    assert.equal(video.currentTime, 90);
    key('ArrowUp');
    assert.ok(document.activeElement === host.querySelector('.vp-scrub'));
    key('ArrowRight');
    assert.equal(video.currentTime, 100);
  });
});

test('changing quality while paused keeps the video paused', async () => {
  await withTheaterPlayer('episode', async ({ host, video }) => {
    video.pause();
    const more = host.querySelector('.vp-controls-right').querySelectorAll('button').find(b => b.getAttribute('aria-label') === 'More options');
    more.dispatch('click');
    const quality = host.querySelector('.vp-panel').querySelectorAll('button').find(b => b.textContent.startsWith('Quality & speed'));
    quality.focus();
    quality.dispatch('click');
    await Promise.resolve();
    const option = host.querySelector('.vp-panel').querySelectorAll('button').find(b => b.textContent.startsWith('720p'));
    option.dispatch('click');
    await new Promise(resolve => setImmediate(resolve));
    assert.ok(video.paused);
    assert.ok(document.activeElement === more);
  });
});

test('Watch credits suspends autoplay and dismissing it survives the end of the episode', async t => {
  let now = 0, tick;
  t.mock.method(performance, 'now', () => now);
  const interval = globalThis.setInterval;
  t.mock.method(globalThis, 'setInterval', (fn, ms) => {
    if (ms !== 200) return interval(fn, ms);
    tick = fn;
    return null;
  });
  await withTheaterPlayer('episode', async ({ host, video, transitions, key, finish }) => {
    const box = host.querySelector('.vp-upnext');
    host.querySelector('.vp-stage').classList.add('vp-idle');
    video.currentTime = 3592;
    video.dispatch('timeupdate');
    assert.ok(!box.hidden && box.contains(document.activeElement));
    key('ArrowRight');
    assert.equal(document.activeElement.textContent, 'Watch credits');
    now += 5000;
    tick();
    assert.match(box.textContent, /Autoplay paused/);
    document.activeElement.dispatch('click');
    assert.ok(box.hidden && host.querySelector('.vp-bottom').contains(document.activeElement));
    await finish();
    assert.deepEqual(transitions, []);
    assert.match(host.querySelector('.vp-end').textContent, /Ready when you are/);
  }, { autoplay: true });
});

test('natural endings offer a deliberate choice and save completion once', async () => {
  for (const kind of ['movie', 'episode']) {
    await withTheaterPlayer(kind, async ({ host, video, positions, transitions, finish, key }) => {
      await finish();
      const card = host.querySelector('.vp-end');
      assert.ok(!card.hidden && host.querySelector('.vp-upnext').hidden);
      assert.ok(!card.textContent.includes('null'), 'endCard must not render literal null text');
      assert.equal(document.activeElement.textContent, kind === 'movie' ? 'Go back' : 'Play next');
      assert.equal(positions.filter(p => p.finished).length, 1);
      key('End');
      assert.equal(document.activeElement.textContent, 'Replay');
      document.activeElement.dispatch('click');
      assert.ok(card.hidden && !video.paused);
      assert.equal(video.currentTime, 0);
      assert.deepEqual(transitions, []);
    });
  }
});

test('advancing across a season keeps the player host and updates the episode return target', async () => {
  await withTheaterPlayer('episode', async ({ host, video, transitions, finish, cleanups, ctx }) => {
    ctx.discoverFilters.episodeOrigin = { show: 'show:1', id: 'ep:1', season: 1 };
    await finish();
    document.activeElement.dispatch('click');
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(transitions, ['ep%3A2?start=0']);
    assert.ok(host.querySelector('video') !== video && host.textContent.includes('Second'));
    assert.deepEqual(ctx.discoverFilters.episodeOrigin, { show: 'show:1', id: 'ep:2', season: 2 });
    assert.equal(cleanups.size, 1);
  });
});

test('moving the pointer during Up Next restores controls and open modal dialogs block player shortcuts', async () => {
  await withTheaterPlayer('episode', async ({ host, video, key, cleanups }) => {
    const stage = host.querySelector('.vp-stage');
    const box = host.querySelector('.vp-upnext');
    stage.classList.add('vp-idle');
    video.currentTime = 3592;
    video.dispatch('timeupdate');
    assert.ok(!box.hidden && box.contains(document.activeElement));
    stage.dispatch('focusin', { type: 'focusin' });
    assert.ok(stage.classList.contains('vp-idle'), 'focusin inside Up Next while idle keeps controls hidden');
    stage.dispatch('mousemove', { type: 'mousemove' });
    assert.ok(!stage.classList.contains('vp-idle'), 'mousemove during Up Next restores cursor and controls');

    const dialog = document.createElement('dialog');
    dialog.open = true;
    document.body.append(dialog);
    try {
      const beforeTime = video.currentTime;
      const beforeCleanups = cleanups.size;
      key('ArrowRight');
      key('Escape');
      assert.equal(video.currentTime, beforeTime, 'ArrowRight must not seek while a modal dialog is open');
      assert.equal(cleanups.size, beforeCleanups, 'Escape must not leave the player while a modal dialog is open');
    } finally {
      dialog.remove();
    }
  }, { autoplay: true });
});

test('leaving while the next episode loads cancels the pending transition', async () => {
  let release;
  const delayNext = new Promise(resolve => { release = resolve; });
  await withTheaterPlayer('episode', async ({ finish, cleanups, transitions }) => {
    await finish();
    document.activeElement.dispatch('click');
    for (const close of cleanups) close();
    release();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(transitions, []);
    assert.equal(cleanups.size, 0);
  }, { delayNext });
});

test('qa3 & qa18 (comic.js & reader.js): comic.js aborts stale open and suppresses cross-tab flush; reader.js suppresses cross-tab beacon', async () => {
  const dom = installFakeDom();
  try {
    const comicSource = comicJs.replace(/import\s+\{[^}]+\}\s+from\s+['"][^'"]+['"];?/, 'const stops=()=>[],step=()=>0,arrive=()=>0,nearest=()=>0,fit=()=>({tx:0,ty:0,scale:1}),findStop=()=>-1,TURN=-1;');
    const comicMod = await importModuleFromSource(comicSource, 'comic-test.mjs');

    let resolveIssue;
    let current = true;
    const openPromise = comicMod.open({
      el: (tag, attrs = {}, ...kids) => { const n = new FakeNode(tag); Object.entries(attrs || {}).forEach(([k, v]) => v != null && v !== false && n.setAttribute(k, v)); n.append(...kids); return n; },
      api: () => new Promise(res => { resolveIssue = res; }),
      id: 'issue-stale',
      at: '',
      user: 'alice',
      sessions: { open: null, start() {}, end() {} },
      ago: () => 'now',
      send: () => { throw new Error('must not send'); },
      issueNo: () => '#1',
      issueText: () => 'Issue 1',
      token: () => 'tok-A',
      isSuppressed: () => false,
      isCurrent: () => current,
    });
    current = false; // User navigated away before issue fetch returned
    resolveIssue({ series: 's1', seriesName: 'S1', direction: 'ltr', issue: { id: 'issue-stale', pages: 10, status: 'ready' }, position: { page: 0, updated: 10 } });
    await openPromise;
    assert.equal(dom.view.children.length, 0, 'Stale comic.js:open must abort without mounting DOM');

    // Reader cross-tab beacon suppression (#3)
    const readerSource = readerJs.replace(/import\s+['"]\/foliate\/view\.js['"];?/, '');
    const readerMod = await importModuleFromSource(readerSource, 'reader-test.mjs');
    let liveToken = 'tok-A';
    let suppressed = false;
    const beacons = [];
    await readerMod.open({
      el: (tag, attrs = {}, ...kids) => { const n = new FakeNode(tag); Object.entries(attrs || {}).forEach(([k, v]) => v != null && v !== false && n.setAttribute(k, v)); n.append(...kids); return n; },
      api: async () => ({ passages: [], toc: [] }),
      detail: { work: { id: 'w1', title: 'Book', hasAudio: false, passages: 10 }, position: { passage: 5, audio: 0, updated: 100 } },
      token: 'tok-A',
      getToken: () => liveToken,
      isSuppressed: () => suppressed,
      openAt: null,
      marksMarkdown: () => '',
      download: () => {},
      player: { work: null, speed: 1, onTime: () => () => {} },
      chapterName: () => '',
      fmtClock: () => '0:00',
      sessions: { open: null, start() {}, end() {} },
      beacon: (path, body) => beacons.push({ path, body }),
      places: { known: new Map(), cancelAsk() {} },
      savePlace: async () => ({ saved: { updated: 101 } }),
      askBox: async () => null,
      onPassageForAudio: () => {},
      close: () => {},
    }).catch(() => {}); // foliate-view open stubbed
    liveToken = 'tok-B';
    readerMod.beacon();
    assert.equal(beacons.length, 0, 'reader.js beacon must be suppressed after cross-tab token switch');
    readerMod.closeIfOpen(true);
  } finally {
    dom.restore();
  }
});

test('qa17 & qa18 (app.js): offline signOutHere resets auth, delayed accountView does not poison Bob, singleton loaders reset on authEpoch, 403 redirects to switch, pagehide preserves passage', async () => {
  const storage = makeStorage();
  const beacons = [];
  const hashes = [];
  const loc = { hash: '#/shelf', replace(h) { hashes.push(h); this.hash = h; } };

  const sliceStart = appJs.indexOf('let authEpoch = 0;');
  const sliceEnd = appJs.indexOf('// One id per browser');
  const apiSnippet = appJs.slice(sliceStart, sliceEnd);
  const signOutSnippet = appJs.slice(appJs.indexOf('async function signOutHere()'), appJs.indexOf('async function accountView('));
  const accountSnippet = appJs.slice(appJs.indexOf('async function accountView(target, section)'), appJs.indexOf('/* Admin:'));
  const podcastsSnippet = appJs.slice(appJs.indexOf('let podcastsLoad = null;'), appJs.indexOf('function podcastCover('));

  let resolveAliceMe;
  let tokenDeleteFails = false;
  let routed = 0;

  const harness = new Function(
    'localStorage', 'fetch', 'navigator', 'route', 'clearWatch', 'toast', 'location', 'el', 'show', 'setTab', 'drawWho', 'applyServerAppearance', 'THEMES', 'theme', 'UI_STYLES', 'uiStyle', 'fmtWhen', 'fmtDate',
    `
    let routeEpoch = 0, activeHousehold = undefined, viewerId = undefined, appearanceSynced = false, mediaAuth = null;
    let comicsLoad = null, videoLoad = null;
    const cache = { comics: null, podcasts: null, works: null, shelf: null, lists: null, details: new Map(), stats: null, chapters: new Map(), anchors: new Map(), video: null };
    const places = { known: new Map() };
    const sessions = { open: null, end() {}, async flush() {} };
    const player = { work: null, detail: null, podcast: null, podcastKnown: new Map(), podcastConflict: false, async close() { this.work = null; this.podcast = null; } };
    const deviceId = () => 'web-test';
    ${apiSnippet}
    ${podcastsSnippet}
    ${signOutSnippet}
    ${accountSnippet}
    return { store, api, signOutHere, accountView, podcastsList, resetAuthState, clearUserCaches, cache, setAuth: (t, u) => { authEpoch++; clearUserCaches(); store.token = t; store.user = u; }, getPodcastsLoad: () => podcastsLoad, setSuppress: v => { suppressFlush = v; } };
    `,
  );

  let podCalls = 0;
  let resolvePodA;
  const env = harness(
    storage,
    async (path, opts = {}) => {
      if (path.startsWith('/api/me/tokens/') && opts.method === 'DELETE' && tokenDeleteFails) {
        throw new Error('Network offline');
      }
      if (path === '/api/me') {
        if (!resolveAliceMe) {
          return new Promise(res => { resolveAliceMe = () => res({ ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ user: { id: 1, name: 'Alice', role: 'member' }, devices: [] }) }); });
        }
        return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ user: { id: 2, name: 'Bob', role: 'member' }, devices: [] }) };
      }
      if (path === '/api/podcasts') {
        podCalls++;
        if (podCalls === 1) return new Promise(res => { resolvePodA = () => res({ ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ enabled: true, shows: [{ id: 'alice-show' }] }) }); });
        return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({ enabled: true, shows: [{ id: 'bob-show' }] }) };
      }
      if (path === '/api/locked-route') {
        return { ok: false, status: 403, statusText: 'Forbidden', headers: { get: () => 'application/json' }, json: async () => ({ message: 'Choose a user first' }) };
      }
      return { ok: true, status: 200, headers: { get: () => 'application/json' }, json: async () => ({}) };
    },
    { sendBeacon: (url, blob) => { beacons.push({ url, blob }); return true; } },
    () => { routed++; },
    () => {},
    () => {},
    loc,
    (tag, attrs = {}, ...kids) => { const n = new FakeNode(tag); n.append(...kids); return n; },
    () => {},
    () => {},
    () => {},
    () => {},
    ['system', 'light', 'dark'],
    { get: () => 'system', set() {} },
    [],
    { get: () => 'default', set() {} },
    () => '',
    () => '',
  );

  // 1. Offline signOutHere MUST still clear token/user via finally.
  env.setAuth('tok-offline-1234', { id: 1, name: 'Alice' });
  tokenDeleteFails = true;
  await env.signOutHere();
  assert.equal(env.store.token, '', 'Offline signOutHere must still clear store.token');
  assert.equal(env.store.user, null, 'Offline signOutHere must still clear store.user');
  assert.ok(routed >= 1);

  // 2. Delayed accountView /api/me from Alice must NOT overwrite Bob's store.user,
  // and singleton podcastsLoad must clear on clearUserCaches() and never populate Bob's cache with Alice's shows.
  env.setAuth('tok-alice', { id: 1, name: 'Alice' });
  const aliceAccount = env.accountView();
  const alicePods = env.podcastsList();
  assert.ok(env.getPodcastsLoad() !== null);

  env.setAuth('tok-bob', { id: 2, name: 'Bob' });
  assert.equal(env.getPodcastsLoad(), null, 'clearUserCaches must clear singleton podcastsLoad');

  resolveAliceMe();
  resolvePodA();
  await aliceAccount;
  await alicePods;
  assert.equal(env.store.user.name, 'Bob', 'Delayed Alice /api/me must not overwrite Bob store.user');
  assert.equal(env.cache.podcasts, null, 'Delayed Alice podcastsLoad must not populate Bob cache.podcasts');

  const bobPods = await env.podcastsList();
  assert.equal(bobPods.shows[0].id, 'bob-show');

  // 3. 403 "Choose a user first" redirects to #/watch/switch.
  await assert.rejects(env.api('/api/locked-route'), /Choose a user first/);
  assert.equal(hashes.at(-1), '#/watch/switch');

  // 4. Verify audiobook pagehide fallback preserves player.detail?.position?.passage ?? 0 (not literal 0).
  const pagehideStart = appJs.indexOf("window.addEventListener('pagehide'");
  const pagehideBlock = appJs.slice(pagehideStart, appJs.indexOf("if ('mediaSession' in navigator)", pagehideStart));
  const runPagehide = (suppressFlush, player, reader, sentenceAt, beacon, audio, places, sessions) => {
    let handler = null;
    const fakeWin = { addEventListener(type, fn) { if (type === 'pagehide') handler = fn; } };
    new Function('window', 'suppressFlush', 'player', 'reader', 'sentenceAt', 'beacon', 'audio', 'places', 'sessions', pagehideBlock)(
      fakeWin, suppressFlush, player, reader, sentenceAt, beacon, audio, places, sessions,
    );
    assert.ok(handler, 'pagehide listener must be registered');
    handler();
  };
  const sent = [];
  runPagehide(
    false,
    { podcast: null, work: { id: 'w1' }, detail: { position: { passage: 42 } }, globalMs: () => 5000, pushed: 'w1:0' },
    { passageForAudio: null, module: null },
    () => null,
    (path, body) => sent.push({ path, body }),
    { paused: true },
    { known: new Map([['w1', 100]]) },
    { flush() {} },
  );
  assert.equal(sent.length, 1);
  assert.equal(sent[0].body.passage, 42, 'Unsynced dual-format audiobook pagehide must preserve detail.position.passage');
  // And when suppressFlush is true (cross-tab storage switch), zero beacons fire.
  runPagehide(
    true,
    { podcast: null, work: { id: 'w1' }, detail: { position: { passage: 42 } }, globalMs: () => 5000, pushed: 'w1:0' },
    { passageForAudio: null, module: null },
    () => null,
    (path, body) => sent.push({ path, body }),
    { paused: true },
    { known: new Map([['w1', 100]]) },
    { flush() { throw new Error('must not flush'); } },
  );
  assert.equal(sent.length, 1, 'suppressFlush must block pagehide beacons and session flush');
});
