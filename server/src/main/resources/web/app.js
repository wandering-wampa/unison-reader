/* Unison web client — "Reading Room": sign in, browse the library as shelves of covers, listen with
   position sync, open the reader. One file, no build step. The reader lives in reader.js and is
   loaded when a book is opened. */
(() => {
const $ = (s, r = document) => r.querySelector(s);
const el = (tag, attrs = {}, ...children) => {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'class') n.className = v; else if (k === 'html') n.innerHTML = v; else if (k.startsWith('on')) n.addEventListener(k.slice(2), v); else if (v !== null && v !== undefined && v !== false) n.setAttribute(k, v);
  }
  for (const c of children.flat()) if (c !== null && c !== undefined && c !== false) n.append(c.nodeType ? c : document.createTextNode(String(c)));
  return n;
};
const fmtClock = ms => { const s = Math.max(0, Math.round(ms / 1000)); const h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60; return (h ? h + ':' : '') + String(m).padStart(h ? 2 : 1, '0') + ':' + String(x).padStart(2, '0'); };
const fmtHours = ms => { const h = ms / 3600000; return h >= 10 ? Math.round(h) + ' h' : h >= 1 ? h.toFixed(1) + ' h' : Math.round(ms / 60000) + ' min'; };
// One rule for a percent (rounded down, 0 without a total, within 0 to 100 so that 100 only means finished) and one for a length of time; the phone and the server (core Figures) use the same.
const pctOf = (done, total) => total > 0 && done > 0 ? Math.min(100, Math.floor(done * 100 / total)) : 0;
const fmtLong = ms => { const m = Math.max(0, Math.round(ms / 60000)); return m >= 60 ? `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')} min` : `${m} min`; };
const fmtDate = t => new Date(t).toLocaleDateString(undefined, { month: 'short', day: 'numeric', year: 'numeric' });
// A notice that leads somewhere: stays longer, and a click goes there.
const notice = (text, href, label) => { toast(`${text}  ·  ${label} ›`, 15000); const t = $('#toast'); t.style.cursor = 'pointer'; t.onclick = () => { t.hidden = true; location.hash = href; }; };
const fmtWhen = t => { const d = Date.now() - t; return d < 60000 ? 'just now' : d < 3600000 ? `${Math.round(d / 60000)} min ago` : d < 86400000 ? `${Math.round(d / 3600000)} h ago` : fmtDate(t); };
const fmtSpeed = v => (Number.isInteger(v) ? v + '.0' : String(v)) + '×';
const toast = (text, ms = 3000) => { const t = $('#toast'); t.onclick = null; t.style.cursor = ''; t.textContent = text; t.hidden = false; clearTimeout(toast.timer); toast.timer = setTimeout(() => { t.hidden = true; }, ms); };

// ---------------------------------------------------------------- Theme & Style: cross-device per user
const THEMES = ['system', 'light', 'dark'];
const UI_STYLES = [
  { id: 'default', name: 'Default', sub: 'Warm Reading Room & Night Room', dots: ['#FBF6EA', '#064D73'] },
  { id: 'stage', name: 'Stage', sub: 'Full-bleed cinema hero & landscape rails', dots: ['#070709', '#E8B954'] },
  { id: 'index', name: 'Index', sub: 'Editorial broadsheet, left sidebar & hairlines', dots: ['#F7F5EF', '#CF3721'] },
  { id: 'deck', name: 'Deck', sub: 'Soft modular tiles & poster shelves', dots: ['#ECEAE4', '#2A6B53'] },
  { id: 'kinetic', name: 'Kinetic', sub: 'Broadcast hardware decks & monospace specs', dots: ['#101012', '#FF5B29'] },
  { id: 'atmos', name: 'Atmos', sub: 'Ambient frosted glass island & carousel', dots: ['#090D18', '#38BDF8'] },
  { id: 'lounge', name: 'Lounge', sub: 'Screening room split hero & marquee sheet', dots: ['#0E0A0C', '#E04E5F'] },
];
const VALID_STYLE_IDS = new Set(UI_STYLES.map(s => s.id));
let appearanceSynced = false;
function pushAppearance(patch) {
  if (!store.token) return;
  api('/api/me/appearance', { method: 'PUT', body: patch }).catch(() => {});
}
const themeIcon = { system: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 3a9 9 0 0 1 0 18z" fill="currentColor"/></svg>', light: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v3M12 19v3M2 12h3M19 12h3M4.9 4.9l2.1 2.1M17 17l2.1 2.1M4.9 19.1 7 17M17 7l2.1-2.1"/></svg>', dark: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M20 14.5A8.5 8.5 0 0 1 9.5 4a8.5 8.5 0 1 0 10.5 10.5z"/></svg>' };
const theme = {
  get() { return localStorage.getItem('unison.theme') || 'system'; },
  set(v, sync = true) {
    if (!THEMES.includes(v)) v = 'system';
    v === 'system' ? localStorage.removeItem('unison.theme') : localStorage.setItem('unison.theme', v);
    v === 'system' ? delete document.documentElement.dataset.theme : document.documentElement.dataset.theme = v;
    this.draw();
    if (sync) pushAppearance({ colorMode: v });
  },
  draw() { const b = $('#theme'); if (b) { b.innerHTML = themeIcon[this.get()]; b.title = { system: 'Following the system (click for light)', light: 'Light (click for dark)', dark: 'Dark (click to follow the system)' }[this.get()]; } }
};
const uiStyle = {
  get() { const s = localStorage.getItem('unison.style') || 'default'; return VALID_STYLE_IDS.has(s) ? s : 'default'; },
  set(v, sync = true) {
    if (!VALID_STYLE_IDS.has(v)) v = 'default';
    v === 'default' ? localStorage.removeItem('unison.style') : localStorage.setItem('unison.style', v);
    v === 'default' ? delete document.documentElement.dataset.style : document.documentElement.dataset.style = v;
    if (sync) pushAppearance({ uiTheme: v });
  },
};
function applyServerAppearance(app) {
  if (!app) return false;
  let changed = false;
  if (app.uiTheme && VALID_STYLE_IDS.has(app.uiTheme) && app.uiTheme !== uiStyle.get()) { uiStyle.set(app.uiTheme, false); changed = true; }
  if (app.colorMode && THEMES.includes(app.colorMode) && app.colorMode !== theme.get()) { theme.set(app.colorMode, false); changed = true; }
  return changed;
}
$('#theme').onclick = () => theme.set(THEMES[(THEMES.indexOf(theme.get()) + 1) % THEMES.length], true);
theme.draw();
// The sign-in logo follows the chosen theme, and the system's setting when none is chosen.
const logoSrc = () => { const t = document.documentElement.dataset.theme; return (t ? t === 'dark' : matchMedia('(prefers-color-scheme: dark)').matches) ? '/brand/logo-dark.webp' : '/brand/logo-light.webp'; };

// ---------------------------------------------------------------- API
let authEpoch = 0;
let suppressFlush = false;
const store = { get token() { return localStorage.getItem('unison.token') || ''; }, set token(v) { v ? localStorage.setItem('unison.token', v) : localStorage.removeItem('unison.token'); },
  get user() { try { return JSON.parse(localStorage.getItem('unison.user') || 'null'); } catch { return null; } }, set user(v) { v ? localStorage.setItem('unison.user', JSON.stringify(v)) : localStorage.removeItem('unison.user'); } };
function sessionOwner() {
  const uid = store.user?.id ?? store.user?.name ?? '';
  if (uid === '') return '';
  const vid = activeHousehold?.activeId || store.user?.id || 0;
  return `${uid}:${vid}`;
}
function clearUserCaches() {
  if (typeof libraryNavigation !== 'undefined') { libraryNavigation.reset(); navStack.length = 0; }
  cache.libraryChoices = null;
  cache.comics = null; cache.podcasts = null; cache.works = null; cache.shelf = null; cache.lists = null; cache.stats = null; cache.video = null;
  podcastsLoad = null; comicsLoad = null; videoLoad = null;
  cache.details.clear(); cache.chapters.clear(); cache.anchors.clear();
  places.known.clear();
  player.podcastKnown.clear();
  player.podcastConflict = false;
  activeHousehold = undefined;
  viewerId = undefined;
  appearanceSynced = false;
  mediaAuth = null;
}
function resetAuthState() {
  authEpoch++;
  sessions.open = null;
  store.token = '';
  store.user = null;
  localStorage.removeItem('unison.cookie');
  clearUserCaches();
}
function apiHeaders(extra) {
  const headers = Object.assign({ Accept: 'application/json' }, extra || {});
  if (store.token) headers.Authorization = 'Bearer ' + store.token;
  headers['X-Device'] = deviceId();
  // Days and hours in the statistics are counted where the reader is, not where the server is.
  try { headers['X-Timezone'] = Intl.DateTimeFormat().resolvedOptions().timeZone; } catch {}
  return headers;
}
// A request the browser finishes even as the page goes away (a comic's place on hiding the tab); the same headers as `api`.
const sendKeepalive = (path, opts, expectedToken) => {
  if (suppressFlush) return;
  if (expectedToken !== undefined && store.token !== expectedToken) return;
  try { return fetch(path, Object.assign({}, opts, { headers: apiHeaders({ 'Content-Type': 'application/json' }), keepalive: true })).catch(() => {}); } catch {}
};
async function api(path, opts = {}) {
  const reqEpoch = authEpoch;
  const reqToken = store.token;
  const headers = apiHeaders(opts.headers);
  if (opts.body && typeof opts.body !== 'string') { opts.body = JSON.stringify(opts.body); headers['Content-Type'] = 'application/json'; }
  const r = await fetch(path, Object.assign({}, opts, { headers }));
  if (r.status === 401 && path !== '/api/login') {
    const stale = reqEpoch !== authEpoch || (reqToken && store.token !== reqToken);
    if (!stale) {
      const hadToken = !!store.token;
      resetAuthState();
      if (hadToken) route();
    }
    throw new Error(stale ? 'Session changed' : 'Sign in first');
  }
  if (!r.ok) {
    let m = r.statusText, body = null;
    try { body = await r.json(); m = body.message || m; } catch {}
    if (r.status === 403 && /choose a user first/i.test(m) && reqEpoch === authEpoch && !location.hash.startsWith('#/watch/switch')) {
      location.replace('#/watch/switch');
    }
    throw Object.assign(new Error(m), { status: r.status, body });
  }
  const ct = r.headers.get('content-type') || '';
  return ct.includes('json') ? r.json() : r;
}
// One id per browser, so positions and sessions are kept per device like the app's.
const deviceId = () => { let d = localStorage.getItem('unison.device'); if (!d) { d = 'web-' + Math.random().toString(36).slice(2, 10); localStorage.setItem('unison.device', d); } return d; };
// Covers, audio and the beacons carry no token: the sign-in cookie (HttpOnly, same site) signs for them.
const coverUrl = id => `/api/works/${id}/cover`;
// A comic series ("comic:<id>") or podcast show ("podcast:<id>") in the statistics opens its own page.
const statHref = w => w.startsWith('comic:') ? `#/comics/series/${w.slice(6)}` : w.startsWith('podcast:') ? `#/audiobooks/podcasts/${w.slice(8)}` : `#/book/${w}`;
const audioUrl = (id, n) => `/api/works/${id}/audio/${n}`;
// A request that must survive the tab closing; the cookie signs for it.
// A save sent as the page goes away. `base` (the server time of the place this browser last knew) lets the server refuse it when another device has saved since: a stale tab closing must not move the book.
const beacon = (path, body, base) => {
  if (suppressFlush) return false;
  return navigator.sendBeacon?.(`${path}?device=${encodeURIComponent(deviceId())}${Number.isFinite(base) ? '&base=' + base : ''}`, new Blob([JSON.stringify(body)], { type: 'application/json' }));
};

// The server's work record says which files it has by path; the client wants plain flags.
const norm = w => Object.assign(w, { hasEbook: !!w.ebookPath, hasAudio: !!w.audioDir || w.duration > 0, audioOnly: !!w.audioOnly });
const rows = list => list.map(r => Object.assign(norm(r.work), { sync: r.shelf }));
const cache = { comics: null, podcasts: null, works: null, shelf: null, lists: null, details: new Map(), stats: null, chapters: new Map(), anchors: new Map() };
// The sentence being narrated at an audio time, from the book's alignment (anchors sorted by start); null without one.
function sentenceAt(id, ms) {
  const a = cache.anchors.get(id); if (!a?.length) return null;
  let lo = 0, hi = a.length - 1; while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (a[mid].start <= ms) lo = mid; else hi = mid - 1; }
  return a[lo].start <= ms ? a[lo].passage : a[0].passage;
}
async function works() { if (cache.works) return cache.works; const reqEpoch = authEpoch; const w = rows(await api('/api/works')); if (reqEpoch === authEpoch) cache.works = w; return w; }
async function shelf(force) { if (!force && cache.shelf) return cache.shelf; const reqEpoch = authEpoch; const s = await api('/api/me/shelf'); if (reqEpoch === authEpoch) cache.shelf = s; return s; }
async function detail(id, force) { if (!force && cache.details.has(id)) return cache.details.get(id); const reqEpoch = authEpoch; const d = await api(`/api/works/${id}`); norm(d.work).sync = d.shelf; if (reqEpoch === authEpoch) cache.details.set(id, d); return d; }

// Chapters as the book names them: the ebook's table of contents placed in the audio through the alignment.
// Falls back to the audio file's own chapter marks (often just numbers, and off by the front matter) and then to tracks.
async function loadBookChapters(d) {
  const id = d.work.id;
  if (cache.chapters.has(id)) return cache.chapters.get(id);
  let result = null;
  if (d.shelf === 'ready' && d.work.hasEbook && d.tracks.length) {
    try {
      const [stored, anchors] = await Promise.all([api(`/api/works/${id}/passages`), api(`/api/works/${id}/alignment`)]);
      cache.anchors.set(id, [...anchors].sort((a, b) => a.start - b.start));
      anchors.sort((a, b) => a.passage - b.passage);
      const list = [];
      for (const t of stored.toc || []) {
        // The first measured sentence at or after the heading, within a page or so.
        let lo = 0, hi = anchors.length - 1; while (lo < hi) { const mid = (lo + hi) >> 1; if (anchors[mid].passage < t.passage) lo = mid + 1; else hi = mid; }
        const a = anchors[lo]; if (!a || a.passage - t.passage > 40) continue;
        const start = Math.max(0, a.start - 4000);
        if (list.length && start <= list[list.length - 1].start + 15000) continue;
        list.push({ title: t.title, start });
      }
      if (list.length > 1) { if (list[0].start > 60000) list.unshift({ title: 'Front matter', start: 0 }); else list[0].start = 0; result = list; }
    } catch (x) { console.warn(`The chapters of ${id} could not be placed from the book's contents; the audio's own are used`, x); }
  }
  cache.chapters.set(id, result);
  return result;
}
const chaptersOf = d => {
  const book = cache.chapters.get(d.work.id);
  const list = book ? book.map(c => ({ title: c.title, start: c.start })) : d.chapters?.length > 1 ? d.chapters.map(c => ({ title: c.title, start: c.start })) : d.tracks.map((t, i) => ({ title: t.name || `Part ${i + 1}`, start: d.tracks.slice(0, i).reduce((a, x) => a + x.duration, 0) }));
  const total = d.tracks.reduce((a, t) => a + t.duration, 0);
  return list.map((c, i) => Object.assign(c, { end: list[i + 1]?.start ?? total, index: i }));
};
const chapterAt = (d, ms) => { const cs = chaptersOf(d); let i = 0; while (i < cs.length - 1 && ms >= cs[i + 1].start) i++; return cs[i] || null; };
// Chapter files are often just numbered; say "Chapter 12" rather than "012".
const chapterName = c => c ? (/^\d+$/.test(c.title.trim()) ? `Chapter ${+c.title}` : c.title) : '';

// ---------------------------------------------------------------- Sessions: what the Stats page counts
const sessions = {
  queue: (() => {
    try {
      const raw = JSON.parse(localStorage.getItem('unison.sessions') || '[]');
      return Array.isArray(raw) ? raw.filter(e => e && typeof e.owner === 'string' && e.owner) : [];
    } catch { return []; }
  })(),
  open: null,
  save() { localStorage.setItem('unison.sessions', JSON.stringify(this.queue)); },
  start(work, kind) {
    this.end();
    const owner = sessionOwner();
    if (!owner) { this.open = null; return; }
    this.open = { owner, work, kind, started: Date.now(), sentences: 0, pages: 0 };
  },
  end() {
    const s = this.open;
    if (!s) return;
    this.open = null;
    if (!s.owner) return;
    const done = Object.assign({}, s, { ended: Date.now() });
    if (done.ended - done.started >= 3000) { this.queue.push(done); this.save(); }
  },
  count(what, n = 1) { if (this.open) this.open[what] += n; },
  async flush(withBeacon) {
    if (this.open && withBeacon) {
      if (this.open.owner) {
        const s = Object.assign({}, this.open, { ended: Date.now() });
        if (s.ended - s.started >= 3000) this.queue.push(s);
      }
      this.open.started = Date.now(); this.open.sentences = 0; this.open.pages = 0;
    }
    const owner = sessionOwner();
    if (!owner || !store.token) return;
    const owned = [];
    const rest = [];
    for (const item of this.queue) {
      if (!item || typeof item.owner !== 'string' || !item.owner) continue; // Never attribute legacy unowned entries.
      if (item.owner === owner) owned.push(item);
      else rest.push(item);
    }
    if (!owned.length) {
      if (rest.length !== this.queue.length) { this.queue = rest; this.save(); }
      return;
    }
    this.queue = rest;
    this.save();
    const wire = owned.map(({ owner: _owner, ...item }) => item);
    if (withBeacon) { beacon('/api/me/sessions', wire); return; }
    const reqEpoch = authEpoch;
    try {
      await api('/api/me/sessions', { method: 'POST', body: wire });
      if (reqEpoch === authEpoch) cache.stats = null;
    } catch {
      this.queue = owned.concat(this.queue);
      this.save();
    }
  },
};
setInterval(() => sessions.flush(false), 60000);

// ---------------------------------------------------------------- Player
const audio = $('#audio');
const SPEEDS = [0.75, 0.8, 1, 1.1, 1.2, 1.25, 1.5, 1.75, 2];
const SLEEPS = [['off', 'Sleep'], [15, 'Sleep · 15 min'], [30, 'Sleep · 30 min'], [60, 'Sleep · 1 h'], ['chapter', 'Sleep · end of chapter']];
const player = {
  work: null, detail: null, podcast: null, tracks: [], track: 0, speed: Number(localStorage.getItem('unison.speed') || 1), pushed: '', timer: null, listeners: new Set(), sleep: { mode: 'off', at: 0 }, podcastQueue: Promise.resolve(), podcastKnown: new Map(), podcastConflict: false, openSeq: 0,
  offset(n) { let t = 0; for (let i = 0; i < n; i++) t += this.tracks[i].duration; return t; },
  total() {
    if (this.podcast) return this.podcast.episode.duration || (Number.isFinite(audio.duration) ? Math.round(audio.duration * 1000) : 0);
    return this.offset(this.tracks.length);
  },
  globalMs() {
    if (this.podcast) return Math.round(audio.currentTime * 1000);
    return this.work ? this.offset(this.track) + Math.round(audio.currentTime * 1000) : 0;
  },
  isPlaying() { return !!(this.work || this.podcast) && !audio.paused; },
  onTime(fn) { this.listeners.add(fn); return () => this.listeners.delete(fn); },
  chapters() { return this.detail ? chaptersOf(this.detail) : []; },
  chapterAt(ms) { return this.detail ? chapterAt(this.detail, ms) : null; },
  async open(id, { play = false, at = null } = {}) {
    const reqEpoch = authEpoch, seq = ++this.openSeq;
    const d = await detail(id, true);
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    if (!d.tracks.length) { toast('This book has no audio'); return; }
    await loadBookChapters(d);
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    const changed = !this.work || this.work.id !== id;
    if (changed) {
      if (this.work || this.podcast) { await this.push(); sessions.end(); }
      if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
      this.podcast = null;
      this.work = d.work; this.detail = d; this.tracks = d.tracks; this.track = -1;
      // The book's own speed from the server; a book never set starts at the last speed chosen here.
      this.speed = d.speed?.updated > 0 ? d.speed.speed : Number(localStorage.getItem('unison.speed') || 1);
      $('#now').href = `#/listen/${id}`; $('#now b').textContent = d.work.title; $('#now').hidden = false;
      if ('mediaSession' in navigator) navigator.mediaSession.metadata = new MediaMetadata({ title: d.work.title, artist: [d.work.author, d.work.narrators?.length ? 'read by ' + d.work.narrators.join(', ') : null].filter(Boolean).join(' · '), album: 'Unison', artwork: d.work.cover ? [{ src: location.origin + coverUrl(id), sizes: '512x512', type: 'image/jpeg' }] : [] });
    } else this.detail = d;
    const start = at !== null ? at : (changed ? (d.position?.audio || 0) : this.globalMs());
    if (changed || at !== null) await this.seekTo(start, false);
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    if (changed) { this.pushed = `${id}:${this.globalMs()}`; places.known.set(id, d.position?.updated || 0); }
    else if (at === null && !(await this.catchUp())) { this.line(); return; }
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    audio.playbackRate = this.speed;
    if (play) audio.play().catch(() => toast('Tap play to start'));
    this.line();
  },
  async openPodcast(epId, { play = false, at = null } = {}) {
    const reqEpoch = authEpoch, seq = ++this.openSeq;
    const d = await api(`/api/podcasts/episodes/${epId}`);
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    const ep = d.episode;
    const changed = !this.podcast || this.podcast.episode.id !== epId;
    if (changed) {
      if (this.work || this.podcast) { await this.push(); sessions.end(); }
      if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
      this.work = null; this.detail = null; this.tracks = []; this.track = 0;
      this.podcast = d;
      this.speed = Number(localStorage.getItem('unison.speed') || 1);
      $('#now').href = `#/podcast-listen/${epId}`; $('#now b').textContent = ep.title; $('#now').hidden = false;
      if ('mediaSession' in navigator) navigator.mediaSession.metadata = new MediaMetadata({
        title: ep.title,
        artist: [d.showTitle, ep.season].filter(Boolean).join(' · '),
        album: d.showTitle,
        artwork: d.hasCover ? [{ src: location.origin + `/api/podcasts/shows/${ep.showId}/cover`, sizes: '512x512', type: 'image/jpeg' }] : [],
      });
      audio.src = `/api/podcasts/episodes/${epId}/audio`;
      await new Promise(res => { const done = () => { audio.removeEventListener('loadedmetadata', done); res(); }; audio.addEventListener('loadedmetadata', done); audio.load(); setTimeout(res, 4000); });
      if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    } else this.podcast = d;
    const start = at !== null ? at : (changed ? (d.place?.finished ? 0 : (d.place?.position || 0)) : this.globalMs());
    if (changed || at !== null) {
      const cap = this.total() > 1000 ? this.total() - 500 : start;
      audio.currentTime = Math.max(0, Math.min(start, cap)) / 1000;
    }
    if (changed) {
      this.podcastKnown.set(epId, d.place?.updated || 0);
      this.podcastConflict = false;
      this.pushed = `podcast:${epId}:${this.globalMs()}:null`;
    } else if (at === null && d.place?.updated && d.place.updated > (this.podcastKnown.get(epId) || 0)) {
      const g = this.globalMs();
      const moved = `podcast:${epId}:${g}:null` !== this.pushed;
      if (!moved) {
        this.podcastKnown.set(epId, d.place.updated);
        this.podcastConflict = false;
        await this.seekTo(d.place.position || 0, false);
        if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
        this.pushed = `podcast:${epId}:${this.globalMs()}:${d.place.finished ? true : null}`;
      } else if (Math.abs((d.place.position || 0) - g) <= 120000) {
        this.podcastKnown.set(epId, d.place.updated);
        this.podcastConflict = false;
        await this.push(true);
      } else if (!this.asking) {
        this.podcastConflict = true;
        audio.pause();
        this.asking = true;
        let choice = null;
        try {
          const where = d.place.by ? ` on ${d.place.by}` : '';
          choice = await askBox(
            `Two places in ${ep.title}`,
            `Another device${where} is at ${fmtClock(d.place.position || 0)}. This browser is at ${fmtClock(g)}.`,
            'Go there', undefined, false, 'Stay here', 60, false,
          );
        } finally { this.asking = false; }
        if (reqEpoch !== authEpoch || seq !== this.openSeq || this.podcast?.episode?.id !== epId) return;
        if (choice === true) {
          this.podcastKnown.set(epId, d.place.updated);
          this.podcastConflict = false;
          await this.seekTo(d.place.position || 0, false);
          this.pushed = `podcast:${epId}:${this.globalMs()}:${d.place.finished ? true : null}`;
        } else if (choice === false) {
          this.podcastKnown.set(epId, d.place.updated);
          this.podcastConflict = false;
          await this.push(true);
        } else {
          this.line();
          return;
        }
      }
    }
    if (reqEpoch !== authEpoch || seq !== this.openSeq) return;
    audio.playbackRate = this.speed;
    if (play) audio.play().catch(() => toast('Tap play to start'));
    this.line();
    for (const fn of this.listeners) fn(this.globalMs());
  },
  trackFor(ms) { let n = 0; while (n < this.tracks.length - 1 && ms >= this.offset(n + 1)) n++; return n; },
  async seekTo(ms, keepPlaying = true) {
    if (this.podcast) {
      const cap = Math.max(0, this.total() - 500);
      audio.currentTime = Math.max(0, Math.min(ms, cap)) / 1000;
      if (keepPlaying && !audio.paused) audio.play().catch(() => {});
      this.line(); for (const fn of this.listeners) fn(this.globalMs());
      return;
    }
    ms = Math.max(0, Math.min(ms, this.total() - 500));
    const n = this.trackFor(ms); const wasPlaying = !audio.paused;
    if (n !== this.track) {
      this.track = n; audio.src = audioUrl(this.work.id, n);
      await new Promise(res => { const done = () => { audio.removeEventListener('loadedmetadata', done); res(); }; audio.addEventListener('loadedmetadata', done); audio.load(); setTimeout(res, 4000); });
    }
    audio.currentTime = (ms - this.offset(n)) / 1000;
    if (keepPlaying && wasPlaying) audio.play().catch(() => {});
    this.line(); for (const fn of this.listeners) fn(this.globalMs());
  },
  toggle() {
    if (this.podcast) { if (!audio.paused) audio.pause(); else audio.play().catch(() => {}); return; }
    if (!this.work) return; if (!audio.paused) { audio.pause(); return; } this.catchUp().then(go => { if (go) audio.play().catch(() => {}); });
  },
  /**
   * Before resuming a book this tab already had loaded: the server's newest place. Taken quietly when nothing moved
   * here since the last save; kept when both moved but stayed close; otherwise asked. False when the person dismissed
   * the question (nothing plays).
   */
  async catchUp() {
    if (!this.work) return true;
    const id = this.work.id;
    const remote = await api(`/api/works/${id}/position`).catch(() => null);
    if (!remote || remote.updated <= (places.known.get(id) || 0)) return true;
    return (await this.reconcile(remote, `${id}:${this.globalMs()}` !== this.pushed)) !== 'later';
  },
  /**
   * The rules for a newer place from another device. `moved`: this tab moved since its last save. Resolves 'there',
   * 'here', 'kept' (close enough, kept here) or 'later' (dismissed: nothing changed).
   */
  async reconcile(remote, moved) {
    const id = this.work.id, reqEpoch = authEpoch;
    const g = this.globalMs();
    const here = { passage: sentenceAt(id, g) ?? this.detail?.position?.passage ?? 0, audio: g };
    const take = async () => { places.known.set(id, remote.updated); await this.seekTo(remote.audio, true); this.pushed = `${id}:${this.globalMs()}`; };
    if (!moved) { await take(); return 'there'; }
    if (!places.apart(here, remote)) { places.known.set(id, remote.updated); this.push(true); return 'kept'; }
    const choice = await places.ask(this.detail, remote, here);
    if (reqEpoch !== authEpoch || this.work?.id !== id) return 'later';
    if (choice === 'there') await take();
    else if (choice === 'here') { places.known.set(id, remote.updated); this.push(true); }
    return choice;
  },
  setSpeed(v) {
    this.speed = v; localStorage.setItem('unison.speed', v); audio.playbackRate = v;
    if (this.work) { const id = this.work.id; api(`/api/works/${id}/speed`, { method: 'PUT', body: { speed: v } }).then(s => { const d = cache.details.get(id); if (d) d.speed = s; }).catch(() => {}); }
  },
  cycleSpeed() { this.setSpeed(SPEEDS[(SPEEDS.indexOf(this.speed) + 1) % SPEEDS.length]); },
  cycleSleep() { const i = SLEEPS.findIndex(([m]) => m === this.sleep.mode); const [mode] = SLEEPS[(i + 1) % SLEEPS.length]; this.sleep = { mode, at: typeof mode === 'number' ? Date.now() + mode * 60000 : 0 }; toast(mode === 'off' ? 'Sleep timer off' : this.sleepLabel()); },
  sleepLabel() { return SLEEPS.find(([m]) => m === this.sleep.mode)[1]; },
  // The only trace of the player outside its page and the reader: a small "now playing" chip in the header.
  line() {
    if (this.podcast) {
      const g = this.globalMs();
      $('#now span').textContent = `${fmtClock(g)} · ${this.podcast.showTitle}`;
      $('#now').classList.toggle('playing', !audio.paused);
      return;
    }
    if (!this.work) return;
    const g = this.globalMs();
    $('#now span').textContent = `${fmtClock(g)} · ${chapterName(this.chapterAt(g))}`;
    $('#now').classList.toggle('playing', !audio.paused);
  },
  async push(force, finished = null) {
    if (!store.token) return;
    if (this.podcast) {
      const ep = this.podcast.episode;
      if (!force && this.podcastConflict) return;
      const g = this.globalMs();
      const key = `podcast:${ep.id}:${g}:${finished}`;
      if (!force && key === this.pushed) return;
      const prev = this.pushed; this.pushed = key;
      const body = { position: g };
      if (finished !== null) body.finished = finished;
      const reqEpoch = authEpoch;
      return (this.podcastQueue = this.podcastQueue.catch(() => {}).then(async () => {
        if (reqEpoch !== authEpoch || !store.token) return;
        const base = this.podcastKnown.get(ep.id);
        const q = !force && Number.isFinite(base) && base >= 0 ? `?base=${base}` : '';
        try {
          const saved = await api(`/api/podcasts/episodes/${ep.id}/position${q}`, { method: 'PUT', body });
          if (reqEpoch !== authEpoch) return;
          if (typeof saved?.updated === 'number') this.podcastKnown.set(ep.id, saved.updated);
          this.podcastConflict = false;
          if (this.podcast?.episode?.id === ep.id) {
            this.podcast.place = saved;
            this.podcast.episode.position = saved.position;
            this.podcast.episode.finished = saved.finished;
          }
          cache.podcasts = null;
        } catch (err) {
          if (this.pushed === key) this.pushed = prev;
          if (reqEpoch !== authEpoch) return;
          if (err?.status === 409 && err?.body && typeof err.body.updated === 'number') {
            this.podcastConflict = true;
            if (this.podcast?.episode?.id !== ep.id || this.asking) return;
            audio.pause();
            this.asking = true;
            try {
              const where = err.body.by ? ` on ${err.body.by}` : '';
              const choice = await askBox(
                `Two places in ${ep.title}`,
                `Another device${where} is at ${fmtClock(err.body.position || 0)}. This browser is at ${fmtClock(g)}.`,
                'Go there', undefined, false, 'Stay here', 60, false,
              );
              if (reqEpoch !== authEpoch || !store.token || this.podcast?.episode?.id !== ep.id) return;
              if (choice === true) {
                this.podcastKnown.set(ep.id, err.body.updated);
                this.podcastConflict = false;
                await this.seekTo(err.body.position || 0, false);
                this.pushed = `podcast:${ep.id}:${this.globalMs()}:${err.body.finished ? true : null}`;
              } else if (choice === false) {
                this.podcastKnown.set(ep.id, err.body.updated);
                this.podcastConflict = false;
                try {
                  const forced = await api(`/api/podcasts/episodes/${ep.id}/position`, { method: 'PUT', body });
                  if (reqEpoch !== authEpoch) return;
                  if (typeof forced?.updated === 'number') this.podcastKnown.set(ep.id, forced.updated);
                  this.pushed = `podcast:${ep.id}:${g}:${finished}`;
                  if (this.podcast?.episode?.id === ep.id) {
                    this.podcast.place = forced;
                    this.podcast.episode.position = forced.position;
                    this.podcast.episode.finished = forced.finished;
                  }
                  cache.podcasts = null;
                } catch {
                  if (this.pushed === key) this.pushed = prev;
                }
              }
            } finally { this.asking = false; }
          }
        }
      }));
    }
    if (!this.work) return;
    const g = this.globalMs(); const key = `${this.work.id}:${g}`;
    if (!force && key === this.pushed) return;
    const prev = this.pushed; this.pushed = key;
    const passage = reader.passageForAudio ? reader.passageForAudio(g) : sentenceAt(this.work.id, g) ?? (await detail(this.work.id)).position?.passage ?? 0;
    const id = this.work.id;
    const r = await savePlace(id, { passage, audio: g }).catch(() => null);
    // A failed save is not a saved place: put the old value back (unless a later push has set its own) so the timer, the next push and the page-hide beacon try again.
    if (!r) { if (this.pushed === key) this.pushed = prev; return; }
    if (!r.conflict) { places.known.set(id, r.saved.updated); return; }
    // Another device saved since this tab last knew: the save is dropped and the person is asked, once at a time.
    // A question that was dismissed is not asked again for the same newer place.
    if (this.asking || this.work?.id !== id || this.dismissed === `${id}:${r.conflict.updated}`) return;
    this.asking = true;
    try { if (await this.reconcile(r.conflict, true) === 'later') this.dismissed = `${id}:${r.conflict.updated}`; } finally { this.asking = false; }
  },
  async close(flush = true) {
    this.openSeq++;
    clearInterval(this.timer);
    if (this.work) places.cancelAsk(this.work.id);
    closeAskDialogs();
    if (flush && store.token && !suppressFlush) {
      await this.push().catch(() => {});
      sessions.end();
      await sessions.flush(false).catch(() => {});
    } else {
      sessions.open = null;
    }
    audio.pause(); audio.removeAttribute('src');
    this.work = null; this.detail = null; this.podcast = null; this.podcastConflict = false;
    $('#now').hidden = true;
    for (const fn of this.listeners) fn(null);
  },
};
audio.addEventListener('timeupdate', () => {
  player.line(); const g = player.globalMs(); for (const fn of player.listeners) fn(g);
  const s = player.sleep;
  if (s.mode !== 'off' && !audio.paused) {
    const ch = player.chapterAt(g);
    const due = typeof s.mode === 'number' ? Date.now() >= s.at : (player.podcast ? (player.total() > 0 && g >= player.total() - 400) : (ch && g >= ch.end - 400));
    if (due) { audio.pause(); player.sleep = { mode: 'off', at: 0 }; toast('Sleep timer: paused'); }
  }
});
audio.addEventListener('play', () => {
  player.line(); clearInterval(player.timer); player.timer = setInterval(() => player.push(), 20000);
  if (player.work) sessions.start(player.work.id, 'listen');
  else if (player.podcast) sessions.start('podcast:' + player.podcast.episode.id, 'listen');
  for (const fn of player.listeners) fn(player.globalMs());
});
audio.addEventListener('pause', () => { player.line(); clearInterval(player.timer); player.push(); sessions.end(); sessions.flush(false); for (const fn of player.listeners) fn(player.globalMs()); });
audio.addEventListener('ended', async () => {
  if (player.podcast) {
    const nextId = player.podcast.next;
    await player.push(true, true);
    sessions.end(); sessions.flush(false);
    if (nextId) {
      await player.openPodcast(nextId, { play: true, at: 0 });
      if (location.hash.startsWith('#/podcast-listen/')) { location.replace(`#/podcast-listen/${nextId}`); }
    }
    return;
  }
  if (player.track < player.tracks.length - 1) player.seekTo(player.offset(player.track + 1)).then(() => audio.play()); else { player.push(); sessions.end(); }
});
// The connection came back: a save that failed while offline is tried again without the person doing anything.
window.addEventListener('online', () => { if (player.work || player.podcast) player.push(); });
window.addEventListener('pagehide', () => {
  if (suppressFlush) return;
  if (player.podcast && !player.podcastConflict && `podcast:${player.podcast.episode.id}:${player.globalMs()}:null` !== player.pushed) {
    beacon(`/api/podcasts/episodes/${player.podcast.episode.id}/position`, { position: player.globalMs() }, player.podcastKnown.get(player.podcast.episode.id));
  } else if (player.work && `${player.work.id}:${player.globalMs()}` !== player.pushed) {
    const passage = reader.passageForAudio?.(player.globalMs()) ?? sentenceAt(player.work.id, player.globalMs()) ?? player.detail?.position?.passage ?? 0;
    beacon(`/api/works/${player.work.id}/position`, { passage, audio: player.globalMs() }, audio.paused ? places.known.get(player.work.id) : undefined);
  }
  reader.module?.beacon?.();
  sessions.flush(true);
});
if ('mediaSession' in navigator) {
  navigator.mediaSession.setActionHandler('play', () => { if (audio.paused) player.toggle(); });
  navigator.mediaSession.setActionHandler('pause', () => audio.pause());
  navigator.mediaSession.setActionHandler('seekbackward', () => player.seekTo(player.globalMs() - 30000));
  navigator.mediaSession.setActionHandler('seekforward', () => player.seekTo(player.globalMs() + 30000));
}

// An ordinary position save. It names the server time of the place this browser last knew (`base`), so the server
// refuses it when another device has saved since. Resolves { saved } or { conflict: the newer place }; other failures throw.
async function savePlace(id, body) {
  if (!store.token) return { saved: { updated: 0 } };
  const base = places.known.get(id);
  try { return { saved: await api(`/api/works/${id}/position${Number.isFinite(base) ? '?base=' + base : ''}`, { method: 'PUT', body }) }; }
  catch (e) { if (e.status === 409 && e.body && typeof e.body.updated === 'number') return { conflict: e.body }; throw e; }
}

// The reader module registers itself here when loaded.
const reader = { module: null, passageForAudio: null };

// ---------------------------------------------------------------- One place across devices
// The server time of the place this browser last had for each book: from opening it, a save, or a choice. A newer
// place on the server came from another device. The rules are the app's: taken when nothing moved here; when both
// moved, kept here if close (two minutes of audio, thirty sentences), otherwise the person is asked.
const places = {
  known: new Map(),
  apart(a, b) {
    const audioFar = a.audio > 0 && b.audio > 0 && Math.abs(a.audio - b.audio) > 120000;
    const textComparable = (a.passage > 0 && b.passage > 0) || !(a.audio > 0) || !(b.audio > 0);
    return audioFar || (textComparable && Math.abs((a.passage || 0) - (b.passage || 0)) > 30);
  },
  text(d, p) {
    if (!(p.passage > 0) && !(p.audio > 0)) return 'the beginning';
    if (p.audio > 0 && d.tracks?.length) return [chapterName(chapterAt(d, p.audio)), fmtClock(p.audio)].filter(Boolean).join(', ');
    return d.work.passages ? `${pctOf(p.passage, d.work.passages)}% through` : `sentence ${p.passage}`;
  },
  ago(t) {
    const m = Math.round((Date.now() - t) / 60000), h = Math.round(m / 60), days = Math.round(m / 1440);
    return m < 1 ? 'just now' : m < 60 ? `${m} minute${m === 1 ? '' : 's'} ago` : m < 1440 ? `${h} hour${h === 1 ? '' : 's'} ago` : `${days} day${days === 1 ? '' : 's'} ago`;
  },
  // Resolves 'there', 'here', or 'later' (dismissed: nothing changes, and the question comes again next time).
  ask(d, remote, here) {
    // One question per book at a time: a second asker (a timer save, the reader and the player) gets the same answer.
    const open = this.pending.get(d.work.id); if (open) return open;
    const p = this.askNow(d, remote, here).finally(() => this.pending.delete(d.work.id));
    this.pending.set(d.work.id, p);
    return p;
  },
  pending: new Map(),
  dialogs: new Map(),
  cancelAsk(id) {
    const close = this.dialogs.get(id);
    if (close) close();
  },
  askNow(d, remote, here) {
    return new Promise(resolve => {
      const dlg = el('dialog', { class: 'ask' });
      let settled = false;
      const done = v => { if (settled) return; settled = true; this.dialogs.delete(d.work.id); dlg.close(); dlg.remove(); resolve(v); };
      this.dialogs.set(d.work.id, () => done('later'));
      dlg.append(el('h2', {}, `Two places in ${d.work.title}`),
        el('p', {}, `${remote.by || 'Another device'} left it at ${places.text(d, remote)}, ${places.ago(remote.updated)}.`),
        el('p', {}, `This browser is at ${places.text(d, here)}.`),
        el('div', { class: 'acts' }, el('button', { class: 'ghost', onclick: () => done('here') }, 'Stay here'), el('button', { class: 'primary', onclick: () => done('there') }, 'Go there')));
      dlg.addEventListener('cancel', e => { e.preventDefault(); done('later'); });
      document.body.append(dlg); dlg.showModal();
    });
  },
};

// ---------------------------------------------------------------- Views
const view = $('#view');
let pageTeardown = null;
let routeEpoch = 0;
let pendingListen = null;
const activeBlobUrls = new Set();
const trackBlobUrl = blob => { const u = URL.createObjectURL(blob); activeBlobUrls.add(u); return u; };
const revokeBlobUrls = () => { for (const u of activeBlobUrls) URL.revokeObjectURL(u); activeBlobUrls.clear(); };
const btnKey = fn => e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fn(e); } };
const navStack = [];
function goBack(fallback) { if (navStack.length > 1) history.back(); else location.hash = fallback; }
let settingsOrigin = (() => { try { return sessionStorage.getItem('unison.settingsOrigin') || 'library'; } catch { return 'library'; } })();
function makeAudioRail(getRange, seekMs) {
  const fill = el('i'), knob = el('b');
  let dragging = false;
  const atClientX = clientX => {
    const r = rail.getBoundingClientRect();
    const range = getRange();
    if (!range || !r.width || range.end <= range.start) return;
    const f = Math.min(1, Math.max(0, (clientX - r.left) / r.width));
    seekMs(range.start + f * (range.end - range.start));
  };
  const rail = el('div', {
    class: 'rail', role: 'slider', tabindex: '0',
    'aria-label': 'Playback position', 'aria-valuemin': '0', 'aria-valuemax': '100', 'aria-valuenow': '0',
    onpointerdown: e => { if (e.button && e.button !== 0) return; dragging = true; rail.setPointerCapture?.(e.pointerId); atClientX(e.clientX); },
    onpointermove: e => { if (dragging) atClientX(e.clientX); },
    onpointerup: () => { dragging = false; },
    onpointercancel: () => { dragging = false; },
    onkeydown: e => {
      const range = getRange();
      if (!range || range.end <= range.start) return;
      const step = e.shiftKey ? 30000 : 15000;
      if (e.key === 'ArrowLeft' || e.key === 'ArrowDown') { e.preventDefault(); seekMs(Math.max(range.start, player.globalMs() - step)); }
      else if (e.key === 'ArrowRight' || e.key === 'ArrowUp') { e.preventDefault(); seekMs(Math.min(range.end, player.globalMs() + step)); }
      else if (e.key === 'Home') { e.preventDefault(); seekMs(range.start); }
      else if (e.key === 'End') { e.preventDefault(); seekMs(range.end); }
    },
  }, fill, knob);
  const setFraction = (f, text) => {
    const clamped = Math.min(1, Math.max(0, f));
    fill.style.width = `${clamped * 100}%`;
    knob.style.left = `${clamped * 100}%`;
    rail.setAttribute('aria-valuenow', String(Math.round(clamped * 100)));
    if (text) rail.setAttribute('aria-valuetext', text);
  };
  return { rail, setFraction };
}
function show(...nodes) {
  revokeBlobUrls();
  view.replaceChildren(...nodes.flat(Infinity).filter(n => n !== null && n !== undefined && n !== false));
  window.scrollTo(0, 0);
  libraryNavigation.shown(view);
}
function setTab(tab) { tab = { lists: 'journal', highlights: 'journal', stats: 'journal' }[tab] || tab; for (const a of document.querySelectorAll('#nav a')) a.classList.toggle('on', a.dataset.tab === tab); }
const coverOf = (w, cls = 'cover') => {
  const empty = () => el('div', { class: cls + ' empty' }, w.title);
  const sources = [];
  if (w.cover) sources.push(coverUrl(w.id) + (w.coverVersion ? '?v=' + w.coverVersion : ''));
  if (w.audioCover) sources.push(coverUrl(w.id) + '?kind=audio');
  return sources.length ? el('img', { class: cls, alt: '', loading: 'lazy', decoding: 'async',
    onerror: e => {
      if (sources.length) e.currentTarget.src = sources.shift();
      else e.currentTarget.replaceWith(empty());
    }, src: sources.shift() }) : empty();
};

function card(w, line) {
  return el('a', { class: 'card', href: `#/book/${w.id}` }, coverOf(w),
    el('div', { class: 't' }, w.title),
    el('div', { class: 's' }, [w.author, w.series?.[0] ? `${w.series[0].name}${w.series[0].sequence ? ' #' + +w.series[0].sequence : ''}` : null].filter(Boolean).join('  ·  ')),
    typeof line === 'number' ? el('div', { class: 'bar' + (line >= 100 ? ' done' : '') }, el('i', { style: `width:${line}%` })) : null,
    typeof line === 'string' ? el('div', { class: 's' }, line) : null);
}
// A sync that ended badly says so in its status; the percent it holds is the share of the audio measured, not progress.
const syncFailed = w => /^(Failed|Ebook could not be read)/.test(w.status || '');
const syncLine = w => w.sync === 'ready' ? 'Synced' : w.sync === 'preparing' ? (syncFailed(w) ? w.status : w.syncedPercent > 0 ? `Syncing · ${w.syncedPercent}%` : w.status || 'Waiting to sync') : w.hasAudio ? 'Audiobook only' : 'Ebook only';
const progressOf = (w, pos) => pos ? (w.passages > 0 && pos.passage > 0 ? pctOf(pos.passage, w.passages) : w.duration > 0 ? pctOf(pos.audio, w.duration) : 0) : 0;
const listRow = (href, cover, title, sub) => el('a', { class: 'row', href }, cover ? el('img', { class: 'cover', src: cover, alt: '', loading: 'lazy' }) : el('div', { class: 'cover' }), el('div', { class: 'grow' }, el('div', { class: 't' }, title), el('div', { class: 's' }, sub)), el('span', { class: 'muted' }, '›'));
const icon = name => ({
  book: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M4 5h7a3 3 0 0 1 3 3v12a2 2 0 0 0-2-2H4z"/><path d="M20 5h-7a3 3 0 0 0-3 3v12a2 2 0 0 1 2-2h8z"/></svg>',
  phones: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M4 13a8 8 0 0 1 16 0"/><rect x="3" y="13" width="4" height="7" rx="1.5"/><rect x="17" y="13" width="4" height="7" rx="1.5"/></svg>',
  prev: '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M6 5h2v14H6zM19 5v14l-10-7z"/></svg>',
  next: '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M16 5h2v14h-2zM5 5v14l10-7z"/></svg>',
})[name];
const svg = name => el('span', { html: icon(name), style: 'display:inline-flex' });

// The name this browser signs in under, as the device list shows it.
const webDevice = () => 'Web · ' + (navigator.userAgentData?.brands?.at(-1)?.brand || navigator.platform || 'browser');
const signedIn = a => {
  authEpoch++;
  sessions.open = null;
  clearUserCaches();
  store.token = a.token; store.user = a.user;
  if (!/^#\/watch(?:\/|$)/.test(location.hash)) location.hash = '#/shelf';
  route();
};
// A server nobody has set up yet answers `needed`; once it says no, it never says yes again while this page is open (a reset happens only at start-up), so the answer is kept.
let setupDone = false;
async function setupStatus() {
  if (setupDone) return null;
  try { const s = await api('/api/setup'); if (!s.needed) setupDone = true; return s.needed ? s : null; } catch { return null; }
}

// The first run: the built-in admin has no password, so nobody can sign in. Say what the scan found and ask for one.
async function setupView(s) {
  $('#top').hidden = true;
  const count = (n, one, many) => `${n} ${n === 1 ? one : many}`;
  const found = el('div', { class: 'found' });
  const drawFound = l => {
    const warn = [];
    if (l.ebookFolderEmpty) warn.push('The ebook folder is empty. Check that it is the folder you meant to mount.');
    else if (l.scanned && !l.ebooks) warn.push(l.calibre ? 'The Calibre library has no EPUBs in it yet.' : 'No EPUBs were found in the ebook folder.');
    if (l.audiobookFolderEmpty) warn.push('The audiobook folder is empty. Check that it is the folder you meant to mount.');
    else if (l.scanned && !l.audiobooks) warn.push('No audiobooks were found. They are looked for in Author/Title/ folders with the audio files inside.');
    found.replaceChildren(el('span', { class: 'caption' }, l.scanned ? 'Found in your libraries' : 'Reading your libraries'),
      el('p', {}, `${count(l.ebooks, 'ebook', 'ebooks')} and ${count(l.audiobooks, 'audiobook', 'audiobooks')}${l.paired ? `, ${l.paired} of them as a pair` : ''}${l.scanned ? '.' : ' so far.'}`),
      ...(!l.calibre && !l.ebookFolderEmpty ? [el('p', { class: 'muted' }, 'The ebook folder has no metadata.db, so the EPUBs in it are read directly.')] : []),
      ...warn.map(w => el('p', { class: 'warn' }, w)),
      ...(l.scanned && warn.length ? [el('p', { class: 'muted' }, 'You can go on and fix the folders afterwards: the libraries are read again every two minutes.')] : []));
  };
  if (!s.reset) drawFound(s.library);
  // The first scan of a large library takes a while; the counts are kept up to date until it ends or the page is left.
  const poll = setInterval(async () => {
    if (!form.isConnected) return clearInterval(poll);
    try { const now = await api('/api/setup'); if (now.needed) { drawFound(now.library); if (now.library.scanned) clearInterval(poll); } else clearInterval(poll); } catch {}
  }, 3000);
  if (s.reset || s.library.scanned) clearInterval(poll);
  const key = s.key ? el('input', { id: 'setupKey', autocomplete: 'off', spellcheck: 'false' }) : null;
  const pass = el('input', { id: 'pass', type: 'password', autocomplete: 'new-password' });
  const again = el('input', { id: 'pass2', type: 'password', autocomplete: 'new-password' });
  const err = el('div', { class: 'err', role: 'alert' });
  const form = el('form', { class: 'signin setup', onsubmit: async e => {
    e.preventDefault(); err.textContent = '';
    if (key && !key.value.trim()) { err.textContent = s.reset ? 'The setup key is needed to choose a new admin password.' : 'The setup key is needed from this address.'; return key.focus(); }
    if (pass.value.length < s.minPassword) { err.textContent = `A password is at least ${s.minPassword} characters.`; return pass.focus(); }
    if (pass.value !== again.value) { err.textContent = 'The two passwords are not the same.'; return again.focus(); }
    try {
      const a = await api('/api/setup', { method: 'POST', body: { password: pass.value, key: key ? key.value.trim() : '', web: true, device: webDevice() } });
      clearInterval(poll); setupDone = true; signedIn(a);
    } catch (x) {
      // Someone else finished the setup meanwhile (another tab, say): this is then a sign-in like any other.
      if (!await setupStatus()) { clearInterval(poll); return signIn('This server is already set up. Sign in as admin with the password that was chosen.'); }
      err.textContent = x.message;
    }
  } },
    el('img', { src: logoSrc(), alt: 'Unison' }),
    el('h1', {}, s.reset ? 'Choose a new admin password' : 'Set up this server'),
    el('p', { class: 'muted' }, s.reset ? 'The admin password was reset on the server. Choose a new one for admin. The other accounts are as they were.' : 'Nobody can sign in yet. Choose a password for the first account, admin. You add the other people afterwards, on the Admin page.'),
    s.reset ? null : found,
    key ? el('label', { class: 'field' }, 'Setup key', key, el('span', { class: 'hint' }, s.reset ? 'The contents of the file named token in the server’s data folder.' : 'You are not on the server’s own network, so it also asks for its setup key: the contents of the file named token in its data folder.')) : null,
    el('label', { class: 'field' }, 'Password for admin', pass, el('span', { class: 'hint' }, `${s.minPassword} characters or more.`)),
    el('label', { class: 'field' }, 'The same password again', again), err,
    el('button', { class: 'primary', type: 'submit' }, 'Set the password and sign in'),
    s.reset ? el('button', { type: 'button', class: 'link', onclick: () => { clearInterval(poll); signIn('', true); } }, 'Sign in with another account') : null);
  show(form);
  // Focused here rather than by autofocus, which scrolls a tall card past its own heading.
  (key || pass).focus({ preventScroll: true });
}

async function signIn(error, skipSetup) {
  const setup = skipSetup ? null : await setupStatus();
  if (setup) return setupView(setup);
  $('#top').hidden = true;
  const name = el('input', { id: 'name', autocomplete: 'username', autofocus: '' });
  const pass = el('input', { id: 'pass', type: 'password', autocomplete: 'current-password' });
  const err = el('div', { class: 'err' }, error || '');
  const form = el('form', { class: 'signin', onsubmit: async e => {
    e.preventDefault(); err.textContent = '';
    try {
      // web: true asks for the sign-in cookie that lets <img>, <audio> and the beacons authenticate without a header.
      const a = await api('/api/login', { method: 'POST', body: { name: name.value.trim(), password: pass.value, web: true, device: webDevice() } });
      signedIn(a);
    } catch (x) { err.textContent = x.message; }
  } },
    el('img', { src: logoSrc(), alt: 'Unison' }),
    el('p', { class: 'muted', style: 'text-align:center;margin:0' }, location.hash.startsWith('#/watch') ? 'Sign in to Unison Theater' : 'Your ebooks and audiobooks, in unison.'),
    el('label', { class: 'field' }, 'Name', name), el('label', { class: 'field' }, 'Password', pass), err,
    el('button', { class: 'primary', type: 'submit' }, 'Sign in'));
  show(form);
}

// This week, from the sessions the app and this client record.
async function weekPanel() {
  const reqEpoch = authEpoch;
  try {
    const r = cache.stats || await api('/api/me/stats').then(s => { if (reqEpoch === authEpoch) cache.stats = s; return s; });
    if (reqEpoch !== authEpoch) return null;
    const days = r.days.slice(-7); const max = Math.max(1, ...days.map(d => d.listenMs + d.readMs));
    return el('aside', { class: 'panel shelf-week' },
      el('span', { class: 'caption' }, 'This week'),
      el('div', { class: 'nums' }, el('div', {}, el('b', {}, fmtLong(r.week.listenMs)), el('span', {}, 'listening')), el('div', {}, el('b', {}, fmtLong(r.week.readMs)), el('span', {}, 'reading')), el('div', {}, el('b', {}, `${r.streak} ${r.streak === 1 ? 'day' : 'days'}`), el('span', {}, 'streak'))),
      el('div', { class: 'days' }, days.map(d => el('i', { class: d.listenMs + d.readMs ? '' : 'empty', style: `height:${Math.max(6, (d.listenMs + d.readMs) / max * 100)}%`, title: `${d.date}: ${fmtLong(d.listenMs)} listening · ${fmtLong(d.readMs)} reading` }))),
      el('div', { class: 'foot' }, el('span', {}, `${r.finished} finished · ${r.daysActive} ${r.daysActive === 1 ? 'day' : 'days'} with books`), el('a', { href: '#/stats' }, 'Stats')));
  } catch { return null; }
}

function libraryArt(src) {
  const art = el('div', { class: 'library-art', 'aria-hidden': 'true' });
  if (src) art.append(el('img', { src, alt: '', onerror: e => e.target.remove() }));
  return art;
}

async function continueCard(it, byId) {
  const label = { reading: 'Continue reading', listening: 'Continue listening', both: 'Reading and listening', comic: 'Continue issue', podcast: 'Continue listening' }[it.kind];
  let href, title, sub, left, right, pct, buttons;
  const btn = (cls, to, icon, text) => el('a', { class: 't-button ' + (cls === 'primary' ? 't-button-primary' : 't-button-glass'), href: to }, svg(icon), text);
  if (it.kind === 'comic') {
    const c = it.comic;
    const no = c.numberLabel ? (/^\d[\d.]*$/.test(c.numberLabel) ? '#' : '') + c.numberLabel : '', ser = `${c.seriesName} ${no}`.trim();
    pct = c.pages > 0 && c.page > 0 ? pctOf(c.page + 1, c.pages) : 0;
    href = `#/comic/${c.issue}/${c.page + 1}`; title = c.title || ser;
    sub = [c.title ? ser : '', c.writers].filter(Boolean).join(' · ');
    left = `Page ${c.page + 1} of ${c.pages}`; right = `${pct}%`;
    buttons = [btn('primary', href, 'book', 'Continue issue')];
  } else if (it.kind === 'podcast') {
    const p = it.podcast;
    pct = p.percent || 0;
    href = `#/audiobooks/podcasts/${p.showId}`;
    title = p.episodeTitle;
    sub = [p.showTitle, p.season].filter(Boolean).join(' · ');
    const rem = p.duration > 0 ? fmtLong(Math.max(0, p.duration - p.position)) : '';
    left = p.upNext ? 'Up next' : `${pct}%`;
    right = rem ? (p.upNext ? rem : `${rem} left`) : '';
    buttons = [btn('primary', `#/podcast-listen/${p.episodeId}/play`, 'phones', p.upNext ? 'Play next' : 'Continue listening')];
  } else {
    const b = it.book; pct = b.percent;
    href = `#/book/${b.work}`; title = b.title;
    sub = [b.author, b.series].filter(Boolean).join(' · ');
    const timeLeft = b.duration > 0 && b.audio > 0 ? ` · ${fmtLong(Math.max(0, b.duration - b.audio))} left` : '';
    let chapter = '';
    if (it.kind !== 'reading') {
      try { const d = await detail(b.work); await loadBookChapters(d); chapter = b.audio ? chapterName(chapterAt(d, b.audio)) : ''; } catch { chapter = ''; }
    }
    const read = `#/read/${b.work}`, listen = `#/listen/${b.work}/play`;
    if (it.kind === 'reading') { left = `${pct}%`; right = ''; buttons = [btn('primary', read, 'book', 'Continue reading')]; }
    else if (it.kind === 'listening') { left = chapter; right = `${pct}%${timeLeft}`; buttons = [btn('primary', listen, 'phones', 'Continue listening')]; }
    else {
      left = [chapter, b.sync === 'ready' ? 'In sync' : null].filter(Boolean).join(' · '); right = `${pct}%${timeLeft}`;
      const listenFirst = b.listenAt > b.readAt;
      buttons = [btn(listenFirst ? 'outline' : 'primary', read, 'book', 'Read'), btn(listenFirst ? 'primary' : 'outline', listen, 'phones', 'Listen')];
    }
  }
  const work = it.book && byId.get(it.book.work);
  const picture = it.kind === 'comic' || it.podcast?.hasCover || work?.cover || it.cover?.includes('kind=audio');
  const summary = work?.description?.replace(/<[^>]+>/g, '').trim();
  const info = [sub, work?.publishedYear, work?.genres?.[0], { reading: 'eBook', listening: 'Audiobook', podcast: 'Podcast' }[it.kind]].filter(Boolean);
  if (it.kind !== 'comic') buttons.push(el('a', { class: 't-button t-button-glass', href }, it.podcast ? 'Show details' : 'Details'));
  return el('article', { class: 't-hero', 'aria-label': title },
    libraryArt(picture && it.cover),
    el('div', { class: 't-hero-copy' },
      el('div', { class: 't-feature-label' }, svg(it.kind === 'listening' || it.podcast ? 'phones' : 'book'), label),
      el('h1', {}, el('a', { href }, title)),
      el('div', { class: 't-meta' }, info.map(s => el('span', {}, s))),
      summary ? el('p', { class: 't-hero-summary' }, summary) : null,
      el('div', { class: 't-hero-progress' }, el('div', { class: 't-progress' }, el('span', { style: `width:${pct}%` })),
        el('span', {}, [left, right].filter(Boolean).join(' · '))),
      el('div', { class: 't-hero-actions' }, buttons)));
}

function shelfArrow(label, direction, action) {
  return el('button', { type: 'button', class: 't-icon-button', 'aria-label': label, onclick: action },
    el('span', { 'aria-hidden': 'true' }, direction < 0 ? '‹' : '›'));
}

function continueShelf(cards, items) {
  const section = el('section', { class: 'theater-page library-feature', 'aria-label': 'Continue' });
  if (cards.length === 1) { section.append(cards[0]); return section; }
  section.className += ' continue-grid';
  const track = el('div', { class: 'continue-track' }, cards);
  const names = { reading: 'eBook', listening: 'Audiobook', comic: 'Comic', podcast: 'Podcast', both: 'Read & listen' };
  const offset = i => cards[i].offsetLeft - cards[0].offsetLeft;
  const go = i => track.scrollTo({ left: offset(i), behavior: 'auto' });
  const buttons = items.map((item, i) => el('button', {
    type: 'button', 'aria-pressed': String(i === 0), onclick: () => go(i)
  }, names[item.kind]));
  let active = 0;
  const position = () => `0${active + 1} / 0${cards.length}`;
  const count = el('span', { class: 't-slide-count', 'aria-hidden': 'true' }, position());
  track.addEventListener('scroll', () => {
    const step = offset(1);
    if (!step) return;
    const index = Math.max(0, Math.min(cards.length - 1, Math.round(track.scrollLeft / step)));
    if (active === index) return;
    buttons[active].setAttribute('aria-pressed', 'false');
    buttons[index].setAttribute('aria-pressed', 'true');
    active = index;
    count.textContent = position();
  });

  // Assist short swipes that would otherwise snap back. Leave taps, vertical
  // scrolling, pinch zoom and longer native flicks to the browser.
  let start;
  track.addEventListener('touchstart', e => {
    const p = e.touches[0];
    start = e.touches.length === 1 ? { x: p.clientX, y: p.clientY, index: active } : null;
  }, { passive: true });
  track.addEventListener('touchend', e => {
    if (!start) return;
    const p = e.changedTouches[0], dx = start.x - p.clientX, dy = start.y - p.clientY;
    const target = start.index + Math.sign(dx);
    start = null;
    if (target < 0 || target >= cards.length || Math.abs(dx) <= Math.abs(dy)) return;
    if (Math.abs(dx) >= Math.min(52, track.clientWidth * .12) && Math.abs(dx) < track.clientWidth / 2)
      requestAnimationFrame(() => go(target));
  }, { passive: true });

  section.append(track, el('div', { class: 't-hero-controls' },
    el('div', { class: 'continue-tabs', role: 'group', 'aria-label': 'Show format' }, buttons), count,
    shelfArrow('Previous feature', -1, () => go((active + cards.length - 1) % cards.length)),
    shelfArrow('Next feature', 1, () => go((active + 1) % cards.length))));
  return section;
}

function shelfRail(entries, total) {
  return libraryRow('reading', 'On my shelf', total + ' in progress',
    entries.map(({ w, e, c }) => {
      if (c) return comicShelfOptions(c);
      const pct = progressOf(w, e.position);
      const tile = card(w, pct);
      const audio = w.hasAudio && (!w.hasEbook || e.position?.audio > 0 && !e.position?.passage);
      tile.append(el('span', { class: 'shelf-format', 'aria-label': audio ? 'Audiobook' : 'eBook' }, svg(audio ? 'phones' : 'book')));
      $('.s', tile).prepend(el('strong', {}, pct + '%'), '  ·  ');
      return bookShelfOptions(w, tile);
    }));
}

function libraryRow(key, heading, subtitle, entries, href) {
  if (!entries.length) return [];
  const rail = el('div', { class: 'shelf-rail', 'data-shelf': key, 'aria-label': heading }, entries);
  const move = direction => rail.scrollBy({ left: direction * rail.clientWidth * .9, behavior: 'auto' });
  const prevBtn = entries.length > 1 ? shelfArrow('Previous books', -1, () => move(-1)) : null;
  const nextBtn = entries.length > 1 ? shelfArrow('Next books', 1, () => move(1)) : null;
  if (prevBtn && nextBtn) {
    const syncArrows = () => {
      prevBtn.disabled = rail.scrollLeft <= 2;
      nextBtn.disabled = rail.scrollLeft + rail.clientWidth >= rail.scrollWidth - 2;
    };
    rail.addEventListener('scroll', syncArrows, { passive: true });
    if (typeof ResizeObserver !== 'undefined') {
      const observer = new ResizeObserver(syncArrows);
      observer.observe(rail);
      const teardown = pageTeardown;
      pageTeardown = () => { observer.disconnect(); teardown?.(); };
    }
    requestAnimationFrame(syncArrows);
  }
  return [el('div', { class: 'section shelf-heading' }, el('h2', {}, heading),
    href ? el('a', { class: 'shelf-all', href }, subtitle, ' ›') : el('span', { class: 'muted' }, subtitle),
    prevBtn && nextBtn ? el('div', { class: 't-rail-controls' }, prevBtn, nextBtn) : null), rail];
}

async function shelfView() {
  const epoch = routeEpoch;
  setTab('shelf');
  await sessions.flush(false);
  // Up to three cards to carry on with, newest first (a failure counts as none).
  const continueNow = api('/api/me/continue').then(r => r?.items || []).catch(() => []);
  const [all, mine, progress, lists, items, cshelf] = await Promise.all([works(), shelf(true), api('/api/me/series').catch(() => []), collections(true).catch(() => []), continueNow, comicShelf()]);
  if (epoch !== routeEpoch) return;
  const byId = new Map(all.map(w => [w.id, w]));
  const want = (lists.find(c => c.kind === 'want')?.works || []).map(id => byId.get(id)).filter(Boolean);
  // The next book of each series with a finished book in it (never one already started), shelved or not; one per book.
  const nextUp = progress.filter(p => p.finished > 0 && p.next && byId.has(p.next)).filter((p, i, arr) => arr.findIndex(q => q.next === p.next) === i);
  const nextIds = new Set(nextUp.map(p => p.next));
  // Comics on My shelf sit among the books: queued and reading ones by the day added, finished ones by the day finished.
  const comicsOn = cshelf.entries.map(c => ({ c, at: c.added, done: c.finishedAt || c.added }));
  const reading = mine.filter(e => e.state !== 'finished' && !nextIds.has(e.work)).map(e => ({ e, w: byId.get(e.work), at: e.position?.updated || e.added })).filter(x => x.w)
    .concat(comicsOn.filter(x => x.c.state !== 'finished')).sort((a, b) => b.at - a.at);
  const finished = mine.filter(e => e.state === 'finished').map(e => ({ e, w: byId.get(e.work), done: e.finishedAt || 0 })).filter(x => x.w)
    .concat(comicsOn.filter(x => x.c.state === 'finished')).sort((a, b) => b.done - a.done);
  const onShelf = new Set(mine.map(e => e.work));
  const ready = all.filter(w => w.sync === 'ready' && !onShelf.has(w.id));
  const preparing = all.filter(w => w.sync === 'preparing').sort((a, b) => syncFailed(a) - syncFailed(b) || b.syncedPercent - a.syncedPercent);
  const missing = all.filter(w => w.hasEbook !== w.hasAudio);
  const nodes = [];
  const cards = await Promise.all(items.map(it => continueCard(it, byId)));
  if (epoch !== routeEpoch) return;
  if (cards.length) nodes.push(continueShelf(cards, items));
  else nodes.push(el('h1', {}, 'Your library'));
  if (reading.length) {
    const first = items.length === 1 ? items[0].book?.work : null;
    const rest = reading.filter(x => !first || x.w?.id !== first);
    nodes.push(...shelfRail(rest.length ? rest : reading, reading.length));
  } else if (!cards.length) nodes.push(el('p', { class: 'muted' }, 'Browse eBooks or Audiobooks and add what you want to read next.'));
  nodes.push(...libraryRow('next', 'Next in your series', String(nextUp.length),
    nextUp.map(p => card(byId.get(p.next), (onShelf.has(p.next) ? 'On my shelf · ' : '') + `${p.finished} of ${p.total} finished`))));
  nodes.push(...libraryRow('want', 'Want to read', plural(want.length, 'book'),
    want.slice(0, 24).map(w => card(w, syncLine(w))), '#/lists/want'));
  nodes.push(...libraryRow('ready', 'Ready to read & listen', 'All eBooks',
    ready.slice(0, 24).map(w => card(w)), '#/ebooks'));
  const panel = await weekPanel(); if (epoch !== routeEpoch) return; if (panel) nodes.push(panel);
  const pair = el('div', { class: 'pair', style: 'margin-top:44px' });
  pair.append(el('div', {}, el('div', { class: 'section', style: 'margin-top:0' }, el('h2', {}, 'Getting ready'), el('span', { class: 'muted' }, preparing.length)),
    preparing.length ? el('div', { class: 'list' }, preparing.slice(0, 5).map(w => el('a', { class: 'row', href: `#/book/${w.id}` }, coverOf(w), el('div', { class: 'grow' }, el('div', { class: 't' }, w.title), el('div', { class: 's' }, el('span', { class: 'dot warn' }), syncLine(w)), w.syncedPercent > 0 && !syncFailed(w) ? el('div', { class: 'bar warn', style: 'margin-top:6px;max-width:220px' }, el('i', { style: `width:${w.syncedPercent}%` })) : null))),
      preparing.length > 5 ? el('a', { class: 'row', href: '#/ebooks', style: 'justify-content:center;color:var(--accent);font-weight:500' }, `All ${preparing.length} in eBooks ›`) : null) : el('p', { class: 'muted' }, 'Nothing syncing right now.')));
  const audioOnlyMissing = missing.filter(w => w.hasAudio && !w.hasEbook).length;
  const missingSec = audioOnlyMissing > missing.length - audioOnlyMissing ? 'audiobooks' : 'ebooks';
  pair.append(el('div', {}, el('div', { class: 'section', style: 'margin-top:0' }, el('h2', {}, 'Missing a piece'), el('span', { class: 'muted' }, missing.length)),
    el('div', { class: 'list' }, missing.filter(w => onShelf.has(w.id)).concat(missing.filter(w => !onShelf.has(w.id))).slice(0, 5).map(w => el('a', { class: 'row', href: `#/book/${w.id}` }, coverOf(w), el('div', { class: 'grow' }, el('div', { class: 't' }, w.title), el('div', { class: 's' }, w.hasAudio ? 'Audiobook only · pair it with an ebook' : 'Ebook only · an audiobook would pair')), el('span', { class: 'muted' }, '›'))),
      missing.length > 5 ? el('a', { class: 'row', href: `#/${missingSec}`, style: 'justify-content:center;color:var(--accent);font-weight:500' }, `All ${missing.length} in ${SECTIONS[missingSec].label} ›`) : null)));
  nodes.push(pair);
  if (finished.length) {
    // Closed each time the page is drawn (nothing is stored); the button opens and closes it in place.
    const grid = el('div', { class: 'grid', id: 'finished-grid', hidden: true }, finished.map(({ w, e, c }) => c ? comicShelfOptions(c) : card(w, 'Finished ' + fmtDate(e.finishedAt || e.added))));
    const fold = el('button', { type: 'button', class: 'fold', 'aria-expanded': 'false', 'aria-controls': 'finished-grid', onclick: () => { const open = fold.getAttribute('aria-expanded') !== 'true'; fold.setAttribute('aria-expanded', String(open)); grid.hidden = !open; } }, `Finished (${finished.length})`, el('span', { class: 'chev', 'aria-hidden': 'true' }, '›'));
    nodes.push(el('div', { class: 'section' }, el('h2', {}, fold)));
    nodes.push(grid);
  }
  show(nodes);
}

// ---------------------------------------------------------------- Sections: eBooks and Audiobooks
const SECTIONS = { ebooks: { label: 'eBooks', fmt: 'ebook', other: 'audiobooks', has: w => w.hasEbook }, audiobooks: { label: 'Audiobooks', fmt: 'audio', other: 'ebooks', has: w => w.hasAudio } };
const SUBS = {
  comics: [['', 'Series'], ['publishers', 'Publishers'], ['unread', 'Unread']],
  ebooks: [['', 'All'], ['authors', 'Authors'], ['series', 'Series'], ['genres', 'Genres']],
  audiobooks: [['', 'All'], ['authors', 'Authors'], ['narrators', 'Narrators'], ['series', 'Series'], ['genres', 'Genres']],
  journal: [['lists', 'Lists'], ['highlights', 'Highlights'], ['stats', 'Stats']],
};
const enc = encodeURIComponent;
// The section last used, so a link from a book page or an old address lands where the person was.
let lastSection = (() => { try { const s = localStorage.getItem('unison.section'); return SECTIONS[s] ? s : 'ebooks'; } catch { return 'ebooks'; } })();
const rememberSection = sec => { lastSection = sec; try { localStorage.setItem('unison.section', sec); } catch {} };
const sectionFor = w => SECTIONS[lastSection].has(w) ? lastSection : w.hasEbook ? 'ebooks' : 'audiobooks';
const secHref = (sec, kind, name) => `#/${sec}/${kind}/${enc(name)}`;
// The row of a section page: text tabs, the current one underlined.
function subnav(section, current) {
  const href = k => section === 'journal' ? `#/${k}` : `#/${section}${k ? '/' + k : ''}`;
  return el('nav', { class: 'subnav', 'aria-label': (SECTIONS[section]?.label || (section === 'comics' ? 'Comics' : 'Journal')) + ' sections' }, SUBS[section].map(([k, label]) => el('a', { href: href(k), 'aria-current': k === current ? 'page' : null }, label)));
}
// Sub-switch inside Audiobooks when podcasts are enabled.
function audioSubSwitch(active) {
  return el('nav', { class: 'mode-switch', 'aria-label': 'Audio library' },
    el('a', { href: '#/audiobooks', class: active === 'audiobooks' ? 'on' : '', 'aria-current': active === 'audiobooks' ? 'page' : null }, 'Audiobooks'),
    el('a', { href: '#/audiobooks/podcasts', class: active === 'podcasts' ? 'on' : '', 'aria-current': active === 'podcasts' ? 'page' : null }, 'Podcasts'));
}
// The heading of a section page: its name, for the libraries how many books it holds, and the row to pick from.
async function sectionHead(section, current) {
  if (section === 'journal') return [el('h1', {}, 'Journal'), subnav('journal', current)];
  const n = (await works()).filter(SECTIONS[section].has).length;
  if (section === 'audiobooks') {
    const pods = await podcastsList().catch(() => null);
    if (pods?.enabled) {
      return [el('div', { class: 'sec-head-row' }, el('h1', {}, SECTIONS[section].label), audioSubSwitch('audiobooks')), el('div', { class: 'muted' }, plural(n, 'book')), subnav(section, current)];
    }
  }
  return [el('h1', {}, SECTIONS[section].label), el('div', { class: 'muted' }, plural(n, 'book')), subnav(section, current)];
}
// Keep the order of the actual cards, including numeric and non-Latin titles.
function letterPicker(grid, titles) {
  if (titles.length <= 24) return null;
  const starts = new Map();
  titles.forEach((title, index) => {
    const initial = title.trimStart().match(/^\p{L}/u)?.[0].toUpperCase() || '#';
    if (!starts.has(initial)) starts.set(initial, index);
  });
  if (starts.size < 2) return null;
  return el('select', { class: 'letter-picker', 'aria-label': 'Jump to letter', onchange: event => {
    const select = event.currentTarget;
    if (select.value === '') return;
    const card = grid.children[Number(select.value)];
    select.value = '';
    if (!card) return;
    card.scrollIntoView({ block: 'center' });
    (card.querySelector('a,button') || card).focus({ preventScroll: true });
  } }, el('option', { value: '' }, 'Jump to letter'),
  [...starts].map(([letter, index]) => el('option', { value: index }, letter)));
}

function bookGrid(list, order = 'title') {
  const field = order === 'author' ? w => w.author || w.title : w => w.title;
  const sorted = [...list].sort((a, b) => field(a).localeCompare(field(b)) || a.title.localeCompare(b.title));
  if (order === 'reverse') sorted.reverse();
  const grid = el('div', { class: 'grid browse-grid' }, sorted.map(w => card(w, syncLine(w))));
  return el('div', {}, letterPicker(grid, sorted.map(field)), grid);
}
// A line under a detail page's count: the same author, series or genre in the other format.
async function alsoLine(sec, kind, name, path) {
  const o = SECTIONS[sec].other;
  try {
    const r = await api(`${path}?format=${SECTIONS[o].fmt}`);
    return r.length ? el('div', { style: 'margin-top:4px' }, el('a', { class: 'also', href: secHref(o, kind, name) }, `Also ${r.length} as ${o === 'audiobooks' ? 'audiobooks' : 'ebooks'} ›`)) : null;
  } catch { return null; }
}
const FILTERS = {
  ebooks: [['all', 'All'], ['other', 'With audiobook'], ['preparing', 'Syncing'], ['only', 'Ebook only']],
  audiobooks: [['all', 'All'], ['other', 'With ebook'], ['preparing', 'Syncing'], ['only', 'Audiobook only']],
};
// Keep the controls mounted while replacing only the filtered collection.
function libraryCatalog(key, list, filters, match) {
  const choices = cache.libraryChoices ??= new Map();
  const state = choices.get(key) || { filter: 'all', order: 'title' };
  if (choices.size >= 24) choices.delete(choices.keys().next().value);
  choices.set(key, state);
  const results = el('div', { class: 'library-results' });
  const count = el('span', { class: 'library-count', role: 'status' });
  const buttons = filters.map(([value, label]) => el('button', { type: 'button', class: 'chip',
    onclick: () => { state.filter = value; draw(); } }, label));
  const sort = el('select', { 'aria-label': 'Sort books', onchange: () => { state.order = sort.value; draw(); } },
    el('option', { value: 'title' }, 'Title A–Z'), el('option', { value: 'reverse' }, 'Title Z–A'),
    el('option', { value: 'author' }, 'Author A–Z'));
  sort.value = state.order;
  function draw() {
    const shown = list.filter(w => match(state.filter, w));
    buttons.forEach((button, i) => {
      const on = state.filter === filters[i][0];
      button.classList.toggle('on', on);
      button.setAttribute('aria-pressed', String(on));
    });
    count.textContent = plural(shown.length, 'book');
    if (shown.length) results.replaceChildren(bookGrid(shown, state.order));
    else if (list.length) results.replaceChildren(el('div', { class: 'library-empty' },
      'No books match this filter. ', el('button', { class: 'outline', onclick: () => {
        state.filter = 'all'; draw(); buttons[0].focus();
      } }, 'Show all books')));
    else results.replaceChildren();
  }
  draw();
  return [el('div', { class: 'library-tools' }, el('div', { class: 'chips' }, buttons), count, sort), results];
}
const matchFilter = (sec, k, w) => k === 'all' || (k === 'other' ? (sec === 'ebooks' ? w.hasAudio : w.hasEbook) : k === 'only' ? (sec === 'ebooks' ? !w.hasAudio : !w.hasEbook) : w.sync === k);
async function booksView(sec) {
  const epoch = routeEpoch;
  setTab(sec);
  const [head, all] = await Promise.all([sectionHead(sec, ''), works()]);
  if (epoch !== routeEpoch) return;
  const list = all.filter(SECTIONS[sec].has);
  show(head, libraryCatalog(sec, list, FILTERS[sec], (key, w) => matchFilter(sec, key, w)));
}
async function searchView(query) {
  const epoch = routeEpoch;
  setTab(null);
  const list = rows(await api(`/api/works?q=${enc(query)}`));
  if (epoch !== routeEpoch) return;
  const filters = [['all', 'All'], ['ready', 'Synced'], ['preparing', 'Syncing'], ['ebook', 'Ebook only'], ['audio', 'Audiobook only']];
  $('#search').value = query;
  const match = (key, w) => key === 'all' || (key === 'ebook' ? w.hasEbook && !w.hasAudio : key === 'audio' ? w.hasAudio && !w.hasEbook : w.sync === key);
  show(el('h1', {}, `Results for “${query}”`),
    libraryCatalog('search/' + query, list, filters, match),
    !list.length ? el('p', {}, 'Nothing in the library matches.  ', el('a', { href: `#/wanted/ask/${enc(query)}`, style: 'color:var(--accent);font-weight:500' }, 'Ask for it ›')) : null);
}

// Series, authors and narrators as the section sees them: lists and counts within its format.
const facets = new Map();
// Kept until the works are read again: whatever invalidates the works (a pairing, a rescan, an edit) starts these over too.
const facet = (path, fmt) => { if (!cache.works) facets.clear(); const key = `${path}|${fmt}`; return facets.has(key) ? Promise.resolve(facets.get(key)) : api(`${path}?format=${fmt}`).then(r => (facets.set(key, r), r)); };
async function seriesView(sec) {
  const epoch = routeEpoch;
  setTab(sec);
  const [head, list] = await Promise.all([sectionHead(sec, 'series'), facet('/api/series', SECTIONS[sec].fmt)]);
  if (epoch !== routeEpoch) return;
  const grid = el('div', { class: 'list' }, list.map(s => listRow(secHref(sec, 'series', s.name), s.cover ? coverUrl(s.cover) : null, s.name,
      [s.authors.join(', ') || 'Various authors', plural(s.works, 'book'), s.ready ? `${s.ready} synced` : null, s.duration ? fmtHours(s.duration) + ' of audio' : null].filter(Boolean).join('  ·  '))));
  show(head, el('div', { class: 'muted', style: 'margin-top:14px' }, `${list.length} series`),
    letterPicker(grid, list.map(s => s.name)), grid);
}
async function seriesPage(sec, name) {
  const epoch = routeEpoch;
  setTab(sec);
  const fmt = SECTIONS[sec].fmt;
  const [list, mine, progress, also] = await Promise.all([api(`/api/series/${enc(name)}?format=${fmt}`).then(rows), shelf(), api('/api/me/series').catch(() => []), alsoLine(sec, 'series', name, `/api/series/${enc(name)}`)]);
  if (epoch !== routeEpoch) return;
  const p = progress.find(x => x.name.toLowerCase() === name.toLowerCase());
  const finished = new Set(mine.filter(e => e.state === 'finished').map(e => e.work));
  const entry = id => mine.find(e => e.work === id);
  const numbered = w => { const seq = w.series?.find(s => s.name.toLowerCase() === name.toLowerCase())?.sequence; return Object.assign({}, w, { title: (seq ? `#${+seq}  ` : '') + w.title }); };
  const lineOf = w => finished.has(w.id) ? 'Finished' : entry(w.id) ? `On my shelf · ${progressOf(w, entry(w.id).position)}%` : syncLine(w);
  // After the last finished book: the one being read (Reading now) or, once that is finished, the next (Next up).
  const pinId = p?.next || p?.current; const pinned = pinId ? list.find(w => w.id === pinId) : null;
  show(el('a', { class: 'muted', href: `#/${sec}/series` }, '‹ Series'), el('h1', { style: 'margin-top:10px' }, name),
    el('div', { class: 'muted' }, [list.map(w => w.author).filter((a, i, arr) => a && arr.indexOf(a) === i).join(', '), p ? `${list.filter(w => finished.has(w.id)).length} of ${list.length} finished` : null].filter(Boolean).join('  ·  ')),
    also,
    pinned ? [el('div', { class: 'section' }, el('h2', {}, p.next ? 'Next up' : 'Reading now')), el('div', { class: 'grid' }, card(numbered(pinned), lineOf(pinned)))] : null,
    pinned ? el('div', { class: 'section' }, el('h2', {}, 'All books'), el('span', { class: 'muted' }, list.length)) : null,
    el('div', { class: 'grid' }, list.map(w => card(numbered(w), lineOf(w)))));
}
// Authors and narrators share one shape: a list of people with counts, and a person's books grouped by series.
async function peopleView(sec, kind) {
  const epoch = routeEpoch;
  setTab(sec);
  const [head, list] = await Promise.all([sectionHead(sec, kind), facet(`/api/${kind}`, SECTIONS[sec].fmt)]);
  if (epoch !== routeEpoch) return;
  const last = n => n.trim().split(/\s+/).pop().toLowerCase();
  const sorted = [...list].sort((a, b) => last(a.name).localeCompare(last(b.name)));
  const one = kind === 'authors' ? 'author' : 'narrator';
  const grid = el('div', { class: 'list' }, sorted.map(p => listRow(secHref(sec, one, p.name), null, p.name, `${plural(p.works, 'book')}${p.ready ? '  ·  ' + p.ready + ' synced' : ''}`)));
  show(head, el('div', { class: 'muted', style: 'margin-top:14px' }, `${sorted.length} ${kind}`),
    letterPicker(grid, sorted.map(p => last(p.name))), grid);
}
async function personPage(sec, kind, name) {
  const epoch = routeEpoch;
  setTab(sec);
  const [list, also] = await Promise.all([api(`/api/${kind}/${enc(name)}?format=${SECTIONS[sec].fmt}`).then(rows), kind === 'authors' ? alsoLine(sec, 'author', name, `/api/authors/${enc(name)}`) : null]);
  if (epoch !== routeEpoch) return;
  const groups = new Map();
  for (const w of list) { const k = w.series?.[0]?.name || ''; if (!groups.has(k)) groups.set(k, []); groups.get(k).push(w); }
  const nodes = [el('a', { class: 'muted', href: `#/${sec}/${kind}` }, kind === 'authors' ? '‹ Authors' : '‹ Narrators'), el('h1', { style: 'margin-top:10px' }, name), el('div', { class: 'muted' }, `${plural(list.length, 'book')}${kind === 'narrators' ? ' narrated' : ''}`), also];
  for (const [k, ws] of [...groups.entries()].sort((a, b) => (a[0] === '') - (b[0] === '') || a[0].localeCompare(b[0]))) {
    nodes.push(el('div', { class: 'section' }, el('h2', {}, k ? el('a', { href: secHref(sec, 'series', k) }, k) : 'Standalone'), el('span', { class: 'muted' }, ws.length)));
    nodes.push(el('div', { class: 'grid' }, ws.sort((a, b) => (a.series?.[0]?.sequence || 0) - (b.series?.[0]?.sequence || 0)).map(w => card(w, syncLine(w)))));
  }
  show(nodes);
}
// Genres
async function genresView(sec) {
  const epoch = routeEpoch;
  setTab(sec);
  const [head, list] = await Promise.all([sectionHead(sec, 'genres'), api(`/api/genres?format=${SECTIONS[sec].fmt}`)]);
  if (epoch !== routeEpoch) return;
  list.sort((a, b) => a.name.localeCompare(b.name));
  const rowsOf = gs => el('div', { class: 'glist' }, gs.map(g => el('a', { href: secHref(sec, 'genre', g.name) }, el('span', {}, g.name), el('span', { class: 'muted' }, g.works))));
  const grid = rowsOf(list);
  show(head, list.length ? [el('div', { class: 'muted', style: 'margin-top:14px' }, plural(list.length, 'genre')),
    letterPicker(grid, list.map(g => g.name)), grid]
    : el('p', { class: 'muted', style: 'margin-top:14px' }, 'No genres are recorded for these books yet.'));
}
async function genrePage(sec, name) {
  const epoch = routeEpoch;
  setTab(sec);
  const [list, also] = await Promise.all([api(`/api/genres/${enc(name)}?format=${SECTIONS[sec].fmt}`).then(rows), alsoLine(sec, 'genre', name, `/api/genres/${enc(name)}`)]);
  if (epoch !== routeEpoch) return;
  show(el('a', { class: 'muted', href: `#/${sec}/genres` }, '‹ Genres'), el('h1', { style: 'margin-top:10px' }, name), el('div', { class: 'muted' }, plural(list.length, 'book')), also,
    bookGrid(list));
}
// Addresses from before the sections: the section last used, or the other one when it has nothing under that name.
async function legacyDetail(kind, name) {
  const first = lastSection, second = SECTIONS[first].other;
  let target = first;
  try { if (!(await api(`/api/${kind === 'series' ? 'series' : 'authors'}/${enc(name)}?format=${SECTIONS[first].fmt}`)).length) target = second; } catch { target = second; }
  location.replace(secHref(target, kind, name));
}
async function sectionRoute(sec, [a, b]) {
  rememberSection(sec);
  if (a === 'podcasts') return sec === 'audiobooks' ? (b ? podcastShowPage(b) : podcastsView()) : location.replace(b ? `#/audiobooks/podcasts/${enc(b)}` : '#/audiobooks/podcasts');
  if ((a === 'narrators' || a === 'narrator') && sec !== 'audiobooks') return location.replace(a === 'narrators' ? '#/audiobooks/narrators' : secHref('audiobooks', 'narrator', b || ''));
  switch (a) {
    case 'authors': return peopleView(sec, 'authors');
    case 'narrators': return peopleView(sec, 'narrators');
    case 'series': return b ? seriesPage(sec, b) : seriesView(sec);
    case 'genres': return genresView(sec);
    case 'author': return b ? personPage(sec, 'authors', b) : peopleView(sec, 'authors');
    case 'narrator': return b ? personPage(sec, 'narrators', b) : peopleView(sec, 'narrators');
    case 'genre': return b ? genrePage(sec, b) : genresView(sec);
    default: return booksView(sec);
  }
}

// ---------------------------------------------------------------- Podcasts
let podcastsLoad = null;
function podcastsList(force) {
  if (!force && cache.podcasts) return Promise.resolve(cache.podcasts);
  if (!podcastsLoad) {
    const reqEpoch = authEpoch;
    const p = api('/api/podcasts').then(r => { if (reqEpoch === authEpoch) cache.podcasts = r; return r; }).catch(() => ({ enabled: false, shows: [] })).finally(() => { if (podcastsLoad === p) podcastsLoad = null; });
    podcastsLoad = p;
  }
  return podcastsLoad;
}
function podcastCover(showId, hasCover, title, cls = 'cover sq') {
  const empty = () => el('div', { class: cls + ' empty' }, title);
  if (!hasCover) return empty();
  const img = el('img', { class: cls, src: `/api/podcasts/shows/${showId}/cover`, alt: '', loading: 'lazy' });
  img.addEventListener('error', () => img.replaceWith(empty()));
  return img;
}
async function podcastsView() {
  const epoch = routeEpoch;
  setTab('audiobooks');
  const r = await podcastsList(true);
  if (epoch !== routeEpoch) return;
  if (!r?.enabled) return location.replace('#/audiobooks');
  const totalEps = r.shows.reduce((a, s) => a + s.episodeCount, 0);
  const head = [
    el('div', { class: 'sec-head-row' }, el('h1', {}, 'Podcasts'), audioSubSwitch('podcasts')),
    el('div', { class: 'muted' }, `${plural(r.shows.length, 'show')} · ${plural(totalEps, 'episode')}`),
  ];
  if (!r.shows.length) return show(...head, el('p', { class: 'muted', style: 'margin-top:20px' }, 'No podcasts found in the podcasts folder.'));
  const grid = el('div', { class: 'grid', style: 'margin-top:22px' }, r.shows.map(s => {
    const left = s.episodeCount - s.playedCount;
    const status = s.playedCount > 0 || s.inProgressCount > 0 ? (left > 0 ? `${left} unplayed` : 'All played') : null;
    return el('a', { class: 'card', href: `#/audiobooks/podcasts/${s.id}` },
      podcastCover(s.id, s.hasCover, s.title),
      el('div', { class: 't' }, s.title),
      el('div', { class: 's' }, [s.author, plural(s.episodeCount, 'episode')].filter(Boolean).join(' · ')),
      status ? el('div', { class: 's live' }, status) : null);
  }));
  show(...head, grid);
}
async function podcastShowPage(id) {
  const epoch = routeEpoch;
  setTab('audiobooks');
  const d = await api(`/api/podcasts/shows/${id}`);
  if (epoch !== routeEpoch) return;
  const s = d.show;
  const seasons = d.seasons || [];
  let sortOrder = s.sortOrder || 'asc';
  const defaultSeason = seasons.length > 1 ? (s.nextEpisode?.season || seasons[0]) : '';
  const priorSeason = libraryNavigation.season();
  let activeSeason = priorSeason === '' || seasons.includes(priorSeason) ? priorSeason : defaultSeason;
  const epBox = el('div', { class: 'list', style: 'margin-top:16px' });
  const sortBtn = el('button', { class: 'ghost', onclick: async () => {
    sortOrder = sortOrder === 'asc' ? 'desc' : 'asc';
    sortBtn.textContent = sortOrder === 'asc' ? 'Oldest first' : 'Newest first';
    renderEpisodes();
    try { await api(`/api/podcasts/shows/${id}/sort`, { method: 'PUT', body: { sortOrder } }); } catch {}
  } }, sortOrder === 'asc' ? 'Oldest first' : 'Newest first');
  const seasonWrap = seasons.length > 1 ? el('div', { class: 'chips', style: 'margin-top:18px' }) : null;
  function renderSeasons() {
    if (!seasonWrap) return;
    const opts = [['', `All (${d.episodes.length})`], ...seasons.map(se => [se, se])];
    seasonWrap.replaceChildren(...opts.map(([val, label]) => el('button', {
      type: 'button', class: 'chip' + (activeSeason === val ? ' on' : ''),
      'data-podcast-season': val, 'aria-pressed': String(activeSeason === val),
      onclick: () => {
        activeSeason = val;
        for (const button of seasonWrap.children) {
          const selected = button.dataset.podcastSeason === val;
          button.setAttribute('aria-pressed', String(selected));
          button.classList.toggle('on', selected);
        }
        renderEpisodes();
      },
    }, label)));
  }
  function renderEpisodes() {
    let list = activeSeason ? d.episodes.filter(e => e.season === activeSeason) : d.episodes.slice();
    if (sortOrder === 'desc') list = list.slice().reverse();
    epBox.replaceChildren(...list.map(ep => {
      const pct = ep.finished ? 100 : (ep.duration > 0 && ep.position > 0 ? pctOf(ep.position, ep.duration) : 0);
      const numLabel = ep.episodeNumber != null ? (Number.isInteger(ep.episodeNumber) ? `#${ep.episodeNumber}` : `#${ep.episodeNumber}`) : '';
      const metaParts = [
        !activeSeason && ep.season ? ep.season : null,
        numLabel,
        ep.duration > 0 ? fmtLong(ep.duration) : null,
        ep.finished ? 'Played' : (ep.position > 0 && ep.duration > 0 ? `${pct}% · ${fmtLong(Math.max(0, ep.duration - ep.position))} left` : null),
      ].filter(Boolean);
      const togglePlayed = el('button', {
        type: 'button', class: 'ghost pod-check' + (ep.finished ? ' on' : ''), title: ep.finished ? 'Mark unplayed' : 'Mark played',
        'aria-label': ep.finished ? `Mark ${ep.title} unplayed` : `Mark ${ep.title} played`,
        onclick: async ev => {
          ev.preventDefault(); ev.stopPropagation();
          try {
            const p = await api(`/api/podcasts/episodes/${ep.id}/played`, { method: ep.finished ? 'DELETE' : 'PUT' });
            ep.finished = p.finished; ep.position = p.position; cache.podcasts = null;
            renderEpisodes();
          } catch (x) { toast(x.message); }
        },
      }, ep.finished ? '✓ Played' : 'Mark played');
      return el('div', { class: 'row pod-ep' + (ep.finished ? ' done' : '') },
        el('a', { class: 'grow pod-link', href: `#/podcast-listen/${ep.id}/play` },
          el('div', { class: 't' }, ep.title),
          el('div', { class: 's' }, metaParts.join(' · ')),
          !ep.finished && pct > 0 ? el('div', { class: 'bar', style: 'margin-top:6px;max-width:220px' }, el('i', { style: `width:${pct}%` })) : null),
        togglePlayed);
    }));
  }
  renderSeasons();
  renderEpisodes();
  const next = s.nextEpisode;
  const playLabel = next ? (next.position > 0 && !next.finished ? `Continue: ${next.title}` : `Play: ${next.title}`) : 'Play';
  const head = el('div', { class: 'pod-head' },
    podcastCover(s.id, s.hasCover, s.title, 'cover sq pod-art'),
    el('div', { class: 'pod-meta' },
      el('h1', {}, s.title),
      s.author ? el('div', { class: 'meta', style: 'margin-top:4px' }, s.author) : null,
      el('div', { class: 'muted', style: 'margin-top:6px;font-size:14px' }, [plural(s.episodeCount, 'episode'), s.playedCount > 0 ? `${s.playedCount} played` : null, s.totalDuration > 0 ? fmtLong(s.totalDuration) : null].filter(Boolean).join(' · ')),
      s.genres?.length ? el('div', { class: 'chips', style: 'margin-top:10px' }, s.genres.map(g => el('span', { class: 'pill' }, g))) : null,
      s.description ? el('p', { class: 'muted', style: 'margin-top:12px;max-width:640px;line-height:1.55' }, s.description) : null,
      el('div', { class: 'actions', style: 'margin-top:16px' },
        next ? el('a', { class: 'primary', href: `#/podcast-listen/${next.id}/play` }, svg('phones'), playLabel) : null,
        sortBtn)));
  show(el('a', { class: 'muted', href: '#/audiobooks/podcasts' }, '‹ Podcasts'), head, seasonWrap, epBox);
}
async function podcastListenView(epId, play) {
  const epoch = routeEpoch;
  setTab(null);
  const d = await api(`/api/podcasts/episodes/${epId}`);
  if (epoch !== routeEpoch) return;
  const ep = d.episode;
  if (play) {
    history.replaceState(null, '', `#/podcast-listen/${epId}`);
    navStack[navStack.length - 1] = location.hash;
    await player.openPodcast(epId, { play: true });
  }
  else if (player.podcast?.episode?.id !== epId) await player.openPodcast(epId, { play: false });
  if (epoch !== routeEpoch) return;
  const h1 = el('h1', {}, ep.title);
  const sub = el('p', { class: 'sub' }, [d.showTitle, ep.season, d.showAuthor].filter(Boolean).join(' · '));
  const tA = el('span'), tB = el('span');
  const { rail, setFraction } = makeAudioRail(() => ({ start: 0, end: player.total() }), ms => player.seekTo(ms));
  const playBtn = el('button', { class: 'round play big', 'aria-label': 'Play or pause', onclick: () => player.toggle() });
  const speedBtn = el('button', { class: 'ghost', onclick: () => { player.cycleSpeed(); speedBtn.textContent = fmtSpeed(player.speed); } }, fmtSpeed(player.speed));
  const sleepBtn = el('button', { class: 'ghost', onclick: () => { player.cycleSleep(); sleepBtn.textContent = player.sleepLabel(); } }, player.sleepLabel());
  let isFinished = !!ep.finished;
  const playedBtn = el('button', { class: 'ghost', onclick: async () => {
    try {
      const p = await api(`/api/podcasts/episodes/${ep.id}/played`, { method: isFinished ? 'DELETE' : 'PUT' });
      isFinished = p.finished; playedBtn.textContent = isFinished ? '✓ Played' : 'Mark played'; cache.podcasts = null;
    } catch (x) { toast(x.message); }
  } }, isFinished ? '✓ Played' : 'Mark played');
  const update = ms => {
    if (ms === null) return;
    const tot = player.total();
    const f = tot > 0 ? Math.min(1, Math.max(0, ms / tot)) : 0;
    playBtn.classList.toggle('playing', player.isPlaying());
    tA.textContent = fmtClock(ms);
    tB.textContent = tot > 0 ? `−${fmtClock(Math.max(0, tot - ms))} · ${fmtClock(tot)}` : '';
    setFraction(f, tot > 0 ? `${fmtClock(ms)} of ${fmtClock(tot)}` : fmtClock(ms));
  };
  pageTeardown = player.onTime(update);
  update(player.globalMs());
  const prevBtn = el('button', { class: 'round plain', 'aria-label': 'Previous episode', disabled: !d.previous, onclick: () => { if (d.previous) location.replace(`#/podcast-listen/${d.previous}/play`); } }, svg('prev'));
  const nextBtn = el('button', { class: 'round plain', 'aria-label': 'Next episode', disabled: !d.next, onclick: () => { if (d.next) location.replace(`#/podcast-listen/${d.next}/play`); } }, svg('next'));
  show(
    libraryBack(`#/audiobooks/podcasts/${ep.showId}`, d.showTitle),
    el('div', { class: 'stage', style: 'max-width:560px;margin:18px auto 0' },
      podcastCover(ep.showId, d.hasCover, d.showTitle, 'cover sq'),
      el('div', {}, h1, sub),
      el('div', { class: 'seek' }, rail, el('div', { class: 'times' }, tA, tB)),
      el('div', { class: 'controls' },
        prevBtn,
        el('button', { class: 'round soft big', 'aria-label': 'Back 15 seconds', onclick: () => player.seekTo(player.globalMs() - 15000) }, '−15'),
        playBtn,
        el('button', { class: 'round soft big', 'aria-label': 'Forward 30 seconds', onclick: () => player.seekTo(player.globalMs() + 30000) }, '+30'),
        nextBtn),
      el('div', { class: 'chips' }, speedBtn, sleepBtn, playedBtn),
      el('span', { class: 'pill' }, el('span', { class: 'dot' }), 'Podcast')));
}

// ---------------------------------------------------------------- Comics
// The server says whether it has a comics folder; the Comics tab shows only when it does. Kept once, refreshed when the section opens, dropped on sign-out.
let comicsLoad = null;
const drawComicsTab = () => { const a = $('#nav [data-tab="comics"]'), on = !!cache.comics?.enabled; if (a) a.hidden = !on; $('#top').classList.toggle('five', on); /* five tabs: the header's steps come earlier */ };
function comicsList(force) {
  if (!force && cache.comics) return Promise.resolve(cache.comics);
  if (!comicsLoad) {
    const reqEpoch = authEpoch;
    const p = api('/api/comics').then(r => { if (reqEpoch === authEpoch) { cache.comics = r; drawComicsTab(); } return r; }).finally(() => { if (comicsLoad === p) comicsLoad = null; });
    comicsLoad = p;
  }
  return comicsLoad;
}
const comicCover = (issueId, name, cls = 'cover') => issueId ? el('img', { class: cls, src: `/api/comics/issues/${issueId}/cover`, alt: '', loading: 'lazy' }) : el('div', { class: cls + ' empty' }, name);
// "#14" for a numbered issue; a file-derived label as it is.
const issueNo = i => i.numberLabel ? (i.number !== null && i.number !== undefined ? '#' : '') + String(i.numberLabel).replace(/^#/, '') : '';
const issueText = i => { const no = issueNo(i); return [no, i.title && i.title.toLowerCase() !== no.toLowerCase() ? i.title : ''].filter(Boolean).join(' ') || 'Issue'; };
const comicBegun = s => s.read > 0 || s.reading > 0;
// My shelf, comics part: the entries the server keeps for this person, or none when the server has no comics folder (nothing is drawn then).
const noComicShelf = { enabled: false, entries: [] };
const comicShelf = () => api('/api/me/comics/shelf').then(r => r?.enabled ? r : noComicShelf).catch(() => noComicShelf);
const comicShelfTitle = e => e.kind === 'series' || e.kind === 'issues' ? e.seriesName : [e.seriesName, e.issueLabel].filter(Boolean).join(' ') || e.title || 'Issue';
function comicShelfLine(e) {
  if (e.kind === 'issues') {
    const label = e.members.find(m => m.id === e.next)?.issueLabel;
    return e.state === 'finished' ? `${e.issues} issues · ${fmtDate(e.finishedAt || e.added)}` : e.state === 'reading' ? `${label ? label + ' next' : 'Next'} · ${e.issues} issues` : `${e.issues} issues`;
  }
  if (e.state === 'finished') return 'Finished ' + fmtDate(e.finishedAt || e.added);
  if (e.kind === 'series') return e.state === 'reading' && e.nextIndex > 0 ? `Issue ${e.nextIndex} of ${e.issues}` : 'Not started';
  return e.state === 'reading' ? `Page ${e.page + 1} of ${e.pages}` : 'Not started';
}
// The web's answer to the phone's long-press: a round "⋯" over a shelf card's corner that opens the existing small menu (`.rmenu`) beside it.
// The button is a sibling of the card's link (a button inside a link would follow it); one menu is open at a time.
let cardMenu = null;
function closeCardMenu(focusButton) {
  if (!cardMenu) return;
  const { menu, btn, cleanup } = cardMenu; cardMenu = null; cleanup?.(); menu.remove(); btn.setAttribute('aria-expanded', 'false'); if (focusButton) btn.focus();
}
document.addEventListener('keydown', e => { if (e.key === 'Escape' && cardMenu) closeCardMenu(true); });
document.addEventListener('click', e => { if (cardMenu && !cardMenu.wrap.contains(e.target) && !cardMenu.menu.contains(e.target)) closeCardMenu(); });
function withOptions(card, name, items) {
  const btn = el('button', { type: 'button', class: 'opt', 'aria-haspopup': 'menu', 'aria-expanded': 'false', 'aria-label': `Options for ${name}`, title: 'Options', html: '<span aria-hidden="true">⋯</span>' });
  const wrap = el('div', { class: 'cardwrap' }, card, btn);
  btn.onclick = () => {
    if (cardMenu?.btn === btn) return closeCardMenu(true);
    closeCardMenu();
    const inRail = wrap.closest('.shelf-rail');
    const menu = el('div', { class: inRail ? 'rmenu cmenu floating' : 'rmenu cmenu', role: 'menu' }, items.map(it => el('button', { type: 'button', role: 'menuitem', class: 'ghost', onclick: async () => { closeCardMenu(); try { await it.run(); } catch (x) { toast(x.message); } } }, it.label)));
    menu.addEventListener('keydown', k => {
      const bs = [...menu.querySelectorAll('button')], i = bs.indexOf(document.activeElement);
      if (k.key === 'ArrowDown') { k.preventDefault(); bs[(i + 1) % bs.length].focus(); } else if (k.key === 'ArrowUp') { k.preventDefault(); bs[(i + bs.length - 1) % bs.length].focus(); } else if (k.key === 'Tab') closeCardMenu();
    });
    let cleanup = null;
    if (inRail) {
      document.body.append(menu);
      const br = btn.getBoundingClientRect(), mr = menu.getBoundingClientRect();
      const left = Math.max(8, Math.min(window.innerWidth - mr.width - 8, br.right - mr.width));
      const below = br.bottom + 6;
      const top = below + mr.height > window.innerHeight - 8 ? Math.max(8, br.top - mr.height - 6) : below;
      menu.style.left = `${Math.round(left)}px`;
      menu.style.top = `${Math.round(top)}px`;
      const onScroll = () => closeCardMenu();
      inRail.addEventListener('scroll', onScroll, { passive: true });
      window.addEventListener('resize', onScroll, { passive: true });
      cleanup = () => { inRail.removeEventListener('scroll', onScroll); window.removeEventListener('resize', onScroll); };
    } else {
      wrap.append(menu);
      // The menu hangs from the button's side of the card; in the first column that would run off the page, so it hangs from the card's left edge there.
      if (menu.getBoundingClientRect().left < 8) menu.classList.add('fromleft');
    }
    btn.setAttribute('aria-expanded', 'true'); cardMenu = { menu, btn, wrap, cleanup };
    menu.querySelector('button').focus();
  };
  return wrap;
}
// Takes one comic entry off My shelf (a folder: its members only, one by one) and draws the page again.
const removeComicEntry = async e => {
  if (e.kind === 'issues') for (const m of e.members) await api(`/api/me/comics/shelf/issues/${m.id}`, { method: 'DELETE' });
  else await api(`/api/me/comics/shelf/${e.kind === 'series' ? 'series' : 'issues'}/${e.id}`, { method: 'DELETE' });
  toast('Off your shelf'); route();
};
const comicShelfOptions = e => withOptions(comicShelfCard(e), comicShelfTitle(e), [{ label: e.kind === 'issues' ? `Remove all ${e.members.length} from my shelf` : 'Remove from my shelf', run: () => removeComicEntry(e) }]);
// A book not yet finished: the same call its own page makes to take it off.
const bookShelfOptions = (w, node) => withOptions(node, w.title, [{ label: 'Remove from my shelf', run: async () => { await api(`/api/me/shelf/${w.id}`, { method: 'DELETE' }); cache.shelf = null; toast('Off your shelf'); route(); } }]);
function comicShelfCard(e) {
  const title = comicShelfTitle(e);
  return el('a', { class: 'card', href: e.kind === 'series' ? `#/comics/series/${e.id}` : e.kind === 'issues' ? `#/comics/series/${e.id}/${e.state === 'finished' ? 'finished' : 'shelf'}` : `#/comic/${e.id}/${(e.page || 0) + 1}` }, comicCover(e.cover, title),
    el('div', { class: 't' }, title), el('div', { class: 's' }, comicShelfLine(e)));
}
function comicCard(s) {
  const left = s.issues - s.read;
  return el('a', { class: 'card', href: `#/comics/series/${s.id}` }, comicCover(s.cover, s.name), el('div', { class: 't' }, s.name), el('div', { class: 's' }, plural(s.issues, 'issue')),
    comicBegun(s) ? el('div', { class: 's live' }, left > 0 ? `${left} unread` : 'Read') : null);
}
// Series, Publishers and Unread are three views of the one list.
async function comicsView(kind) {
  const epoch = routeEpoch;
  setTab('comics');
  const r = await comicsList(true);
  if (epoch !== routeEpoch) return;
  if (!r.enabled) return location.replace('#/shelf');
  const byName = (a, b) => a.name.localeCompare(b.name);
  const all = [...r.series].sort(byName);
  const head = [el('h1', {}, 'Comics'), el('div', { class: 'muted' }, `${all.length} series · ${plural(all.reduce((a, s) => a + s.issues, 0), 'issue')}`), subnav('comics', kind)];
  let body;
  if (kind === 'publishers') {
    const g = new Map(); for (const s of all) { const k = s.publisher || ''; if (!g.has(k)) g.set(k, []); g.get(k).push(s); }
    body = [...g.keys()].sort((a, b) => (a === '') - (b === '') || a.localeCompare(b)).map(k => [el('div', { class: 'section' }, el('h2', {}, k || 'Other'), el('span', { class: 'muted' }, `${g.get(k).length} series`)), el('div', { class: 'grid' }, g.get(k).map(comicCard))]);
  } else {
    const list = kind === 'unread' ? all.filter(s => s.issues > s.read).sort((a, b) => comicBegun(b) - comicBegun(a) || byName(a, b)) : all;
    body = list.length ? el('div', { class: 'grid' }, list.map(comicCard)) : el('p', { class: 'muted' }, kind === 'unread' ? 'Nothing unread.' : 'No comics yet.');
  }
  show(head, body);
}
// One series: its cover, the button that carries on, and every issue in reading order (the main run, then each group).
async function comicSeriesPage(id, folder = "") {
  const epoch = routeEpoch;
  setTab('comics');
  const [data, cs] = await Promise.all([api(`/api/comics/series/${id}`), comicShelf()]);
  if (epoch !== routeEpoch) return;
  let cshelf = cs;
  const box = el('div');
  // Add or remove one series or issue; the server answers with the whole shelf (an added series absorbs its shelved issues).
  const shelve = async (kind, tid, on, focus) => {
    try { cshelf = await api(`/api/me/comics/shelf/${kind}/${tid}`, { method: on ? 'PUT' : 'DELETE' }); }
    catch (x) { return toast(x.message); }
    toast(on ? 'On your shelf' : 'Off your shelf');
    draw(); box.querySelector(`[data-shelf="${focus}"]`)?.focus();
  };
  const seriesOn = () => cshelf.entries.some(e => e.kind === 'series' && e.id === id);
  const shelvedIssue = tid => cshelf.entries.some(e => (e.kind === 'issue' && e.id === tid) || (e.kind === 'issues' && e.members.some(m => m.id === tid)));
  // A folder's page ("shelf": its issues not read; "finished": its read ones) lists just that folder's issues; the whole series again once none of them is shelved.
  const folderIds = new Set(folder ? cshelf.entries.filter(e => e.kind === 'issues' && e.id === id && (e.state === 'finished') === (folder === 'finished')).flatMap(e => e.members.map(m => m.id)) : []);
  const toggle = async i => {
    try { const p = await api(`/api/comics/issues/${i.id}/read`, { method: i.done ? 'DELETE' : 'PUT' }); Object.assign(i, { done: p.done, page: p.page, updated: p.updated }); }
    catch (x) { return toast(x.message); }
    const row = cache.comics?.series.find(s => s.id === id);
    if (row) { row.read = data.issues.filter(x => x.done).length; row.reading = data.issues.filter(x => !x.done && x.page > 0).length; }
    draw(); box.querySelector(`[data-mark="${i.id}"]`)?.focus();
  };
  const issueCard = i => {
    const ok = i.status === 'ready', name = issueText(i);
    const link = el(ok ? 'a' : 'div', ok ? { class: 'ilink', href: `#/comic/${i.id}` } : { class: 'ilink', 'aria-disabled': 'true' }, comicCover(ok ? i.id : null, ''), el('div', { class: 't' }, name),
      !ok ? el('div', { class: 's' }, 'Cannot be read') : i.done ? el('div', { class: 's' }, 'Read')
        : i.page > 0 ? [el('div', { class: 's live' }, `Page ${i.page + 1} of ${i.pages}`), el('div', { class: 'bar' }, el('i', { style: `width:${pctOf(i.page + 1, i.pages)}%` }))] : null);
    // A single issue goes on the shelf only when its series is not there and the series has more than one issue.
    const alone = ok && cshelf.enabled && !seriesOn() && data.issues.filter(x => x.status === 'ready').length > 1, on = alone && shelvedIssue(i.id);
    return el('div', { class: 'card icard' + (ok ? '' : ' dim') }, link,
      alone ? el('button', { type: 'button', class: 'ghost small', 'data-shelf': i.id, 'aria-label': `${on ? 'Remove' : 'Add'} ${name} ${on ? 'from' : 'to'} my shelf`, style: 'margin-top:8px', onclick: () => shelve('issues', i.id, !on, i.id) }, on ? 'Remove from my shelf' : 'Add to my shelf') : null,
      ok ? el('button', { type: 'button', class: 'mark' + (i.done ? ' on' : ''), 'data-mark': i.id, 'aria-label': `Mark ${name} as read`, 'aria-pressed': String(i.done), title: i.done ? 'Read. Mark unread' : 'Mark as read', onclick: () => toggle(i),
        html: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>' }) : null);
  };
  function draw() {
    const s = data.series, filtered = folderIds.size > 0 && !seriesOn() && data.issues.some(i => folderIds.has(i.id) && shelvedIssue(i.id));
    const list = filtered ? data.issues.filter(i => folderIds.has(i.id) && shelvedIssue(i.id)) : data.issues, ready = list.filter(i => i.status === 'ready');
    const unread = ready.filter(i => !i.done).length;
    const years = list.map(i => i.year).filter(y => y > 0), y0 = Math.min(...years), y1 = Math.max(...years);
    const latest = list.filter(i => i.updated > 0).reduce((a, i) => !a || i.updated > a.updated ? i : a, null);
    const first = ready[0] || null;
    // Where to carry on: the issue begun last when it is unfinished, else the next unread one after it.
    const target = !latest ? null : latest.status === 'ready' && !latest.done ? latest : list.slice(list.indexOf(latest) + 1).find(i => i.status === 'ready' && !i.done) || ready.find(i => !i.done) || null;
    const nameOf = i => issueNo(i) || issueText(i);
    const primary = target ? el('a', { class: 'primary', href: `#/comic/${target.id}` }, `Continue ${nameOf(target)}${target === latest && target.page > 0 ? `, page ${target.page + 1} of ${target.pages}` : ''}`)
      : first ? el('a', { class: 'primary', href: `#/comic/${first.id}/1` }, `Start ${nameOf(first)}`) : null;
    const groups = new Map(); for (const i of list) { if (!groups.has(i.grp)) groups.set(i.grp, []); groups.get(i.grp).push(i); }
    box.replaceChildren(el('a', { class: 'muted', href: '#/comics' }, '‹ Comics'),
      el('div', { class: 'hero', style: 'margin-top:14px' }, el('div', {}, comicCover(s.cover || first?.id, s.name)),
        el('div', {}, el('span', { class: 'caption' }, 'Series'), el('h1', { style: 'margin-top:8px' }, s.name),
          el('p', { class: 'meta', style: 'font-size:16px;margin-top:4px' }, [s.publisher, years.length ? (y0 === y1 ? String(y0) : `${y0} to ${y1}`) : '', (filtered ? 'On my shelf: ' : '') + plural(list.length, 'issue'), unread ? `${unread} unread` : ''].filter(Boolean).join(' · ')),
          el('div', { class: 'actions' }, primary, target && first && !filtered ? el('a', { class: 'outline', href: `#/comic/${first.id}/1` }, `Start from ${nameOf(first)}`) : null,
            filtered ? el('a', { class: 'outline', href: `#/comics/series/${id}` }, 'All issues') : null,
            filtered ? el('button', { type: 'button', class: 'outline', 'data-shelf': 'series', 'aria-label': `Add whole series, ${s.name}, to my shelf`, onclick: () => shelve('series', id, true, 'series') }, 'Add whole series') : null,
            filtered ? el('button', { type: 'button', class: 'ghost', 'aria-label': `Remove all ${list.length} issues of ${s.name} from my shelf`, onclick: async () => {
              try { for (const i of list) await api(`/api/me/comics/shelf/issues/${i.id}`, { method: 'DELETE' }); } catch (x) { return toast(x.message); }
              toast('Off your shelf'); location.hash = '#/shelf';
            } }, 'Remove all from my shelf') : null,
            filtered ? null
            : cshelf.enabled ? el('button', { type: 'button', class: 'outline', 'data-shelf': 'series', 'aria-label': `${seriesOn() ? 'Remove' : 'Add'} ${s.name} ${seriesOn() ? 'from' : 'to'} my shelf`, onclick: () => shelve('series', id, !seriesOn(), 'series') }, seriesOn() ? 'Remove from my shelf' : 'Add to my shelf') : null))),
      el('div', { class: 'section' }, el('h2', {}, 'Issues'), el('span', { class: 'muted' }, `${plural(list.length, 'issue')} · ${list.filter(i => i.done).length} read`)),
      ...[...groups].flatMap(([g, items]) => [g ? el('h3', { class: 'grp' }, g.split('/').join(' / ')) : null, el('div', { class: 'grid' }, items.map(issueCard))]).filter(Boolean)); // spread: replaceChildren turns a nested array into text
  }
  show(box); draw();
}
let comicModule = null;
async function openComic(id, at) {
  const epoch = routeEpoch, reqEpoch = authEpoch;
  if (!comicModule) comicModule = await import('/comic.js?v=9');
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const user = (store.user || (await api('/api/me').catch(() => ({}))).user)?.name || '';
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  await comicModule.open({ el, api, id, at, user, sessions, goBack, ago: places.ago, send: sendKeepalive, issueNo, issueText, token: () => store.token, isSuppressed: () => suppressFlush, isCurrent: () => epoch === routeEpoch && reqEpoch === authEpoch });
}

function bookMoreMenu(name, items) {
  if (!items.length) return null;
  const btn = el('button', { type: 'button', class: 'ghost icon more', 'aria-haspopup': 'menu', 'aria-expanded': 'false', 'aria-label': `More options for ${name}`, title: 'More options', html: '<span aria-hidden="true">⋯</span>' });
  const wrap = el('div', { class: 'bmenu-wrap' }, btn);
  btn.onclick = () => {
    if (cardMenu?.btn === btn) return closeCardMenu(true);
    closeCardMenu();
    const nodes = items.map(it => it.href
      ? el('a', { role: 'menuitem', class: 'ghost' + (it.on ? ' on' : ''), href: it.href, onclick: () => closeCardMenu() }, it.label)
      : el('button', { type: 'button', role: 'menuitem', class: 'ghost' + (it.on ? ' on' : ''), onclick: async () => { closeCardMenu(); try { await it.run(); } catch (x) { toast(x.message); } } }, it.label));
    const menu = el('div', { class: 'rmenu bmenu', role: 'menu' }, nodes);
    menu.addEventListener('keydown', k => {
      const bs = [...menu.querySelectorAll('[role="menuitem"]')], i = bs.indexOf(document.activeElement);
      if (k.key === 'ArrowDown') { k.preventDefault(); bs[(i + 1) % bs.length].focus(); } else if (k.key === 'ArrowUp') { k.preventDefault(); bs[(i + bs.length - 1) % bs.length].focus(); } else if (k.key === 'Tab') closeCardMenu();
    });
    wrap.append(menu); btn.setAttribute('aria-expanded', 'true'); cardMenu = { menu, btn, wrap };
    if (menu.getBoundingClientRect().right > window.innerWidth - 8) menu.classList.add('fromright');
    nodes[0]?.focus();
  };
  return wrap;
}

function libraryBack(fallback, title) {
  const previous = navStack.at(-2);
  const names = { shelf: 'My Shelf', search: 'Search results', ebooks: 'eBooks', audiobooks: 'Audiobooks',
    comics: 'Comics', lists: 'Lists', stats: 'Stats', highlights: 'Highlights', book: 'Book details' };
  const label = previous?.startsWith('#/audiobooks/podcasts/') ? title : names[previous?.split('/')[1]];
  return el('a', { class: 'library-back', href: label ? previous : fallback,
    onclick: e => {
      if (label && !e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey) {
        e.preventDefault();
        goBack(fallback);
      }
    } }, '‹ ' + (label || title));
}

function bookSections(items) {
  const entries = items.filter(([, content]) => content);
  if (!entries.length) return null;
  const saved = libraryNavigation.section();
  const selected = entries.findIndex(([name]) => name === saved);
  const panel = el('section', { class: 'book-panel', id: 'book-section', tabindex: -1 });
  const options = entries.map(([name], i) => el('button', {
    type: 'button', 'data-section': name, 'aria-controls': 'book-section', onclick: () => choose(i)
  }, name));
  function choose(index) {
    options.forEach((b, i) => b.setAttribute('aria-pressed', String(index === i)));
    panel.setAttribute('aria-label', entries[index][0]);
    panel.replaceChildren(entries[index][1]);
  }
  choose(Math.max(0, selected));
  return [el('div', { class: 'book-sections', role: 'group', 'aria-label': 'Book information' }, options), panel];
}

async function bookPage(id) {
  const epoch = routeEpoch;
  const [d, mine, lists] = await Promise.all([detail(id, true), shelf(), collections()]);
  if (epoch !== routeEpoch) return;
  const w = d.work; const entry = mine.find(e => e.work === id);
  const wanted = !!lists.find(c => c.kind === 'want')?.works.includes(id); const inLists = lists.filter(c => c.kind === 'list' && c.works.includes(id));
  const want = async on => { try { await api(`/api/me/collections/want/works/${id}`, { method: on ? 'PUT' : 'DELETE' }); cache.lists = null; toast(on ? 'On Want to read' : 'Off Want to read'); bookPage(id); } catch (x) { toast(x.message); } };
  const missingKind = w.hasEbook && !w.hasAudio ? 'audiobook' : (w.hasAudio && !w.hasEbook && !w.audioOnly ? 'ebook' : null);
  const pendingReq = missingKind ? (d.pendingRequest || null) : null;
  const requestCompanion = async btn => {
    if (!missingKind || pendingReq) return;
    btn.disabled = true;
    try {
      const made = await api('/api/requests', { method: 'POST', body: { title: w.title, author: w.authors?.[0] || w.author || '', kind: missingKind, note: '' } });
      cache.details.delete(id);
      toast(made.status === 'arrived' ? 'The library already has it' : `${missingKind === 'audiobook' ? 'Audiobook' : 'Ebook'} requested`);
      bookPage(id);
    } catch (x) { btn.disabled = false; toast(x.message); }
  };
  await loadBookChapters(d);
  const marks = await api(`/api/me/marks/${id}`).catch(() => []);
  if (epoch !== routeEpoch) return;
  const pos = d.position; const pct = progressOf(w, pos);
  const shelve = async (state, finishedAt) => { await api(`/api/me/shelf/${id}`, { method: 'PUT', body: { state, finishedAt } }); cache.shelf = null; cache.lists = null; toast(state === 'finished' ? 'Marked as finished' : 'On your shelf'); bookPage(id); };
  const unshelve = async () => { await api(`/api/me/shelf/${id}`, { method: 'DELETE' }); cache.shelf = null; toast('Off your shelf'); bookPage(id); };
  const meta = [];
  if (w.narrators?.length) meta.push(el('div', { class: 'meta' }, 'Read by ', ...w.narrators.flatMap((n, i) => [i ? ', ' : '', el('a', { href: secHref('audiobooks', 'narrator', n) }, n)])));
  if (w.series?.length) meta.push(el('div', { class: 'meta' }, 'Series: ', ...w.series.flatMap((s, i) => [i ? ', ' : '', el('a', { href: secHref(sectionFor(w), 'series', s.name) }, s.name + (s.sequence ? ` #${+s.sequence}` : ''))])));
  meta.push(el('div', { class: 'meta' }, [w.hasAudio ? fmtClock(w.duration) + ' of audio' : null, w.passages ? w.passages.toLocaleString() + ' sentences' : null, w.publishedYear || null, w.rating ? '★ ' + w.rating.toFixed(1) : null].filter(Boolean).join('  ·  ')));
  const failed = syncFailed(w), syncing = d.shelf === 'preparing' && !failed;
  meta.push(el('div', { class: 'meta' }, w.audioOnly ? el('span', { class: 'good' }, el('span', { class: 'dot' }), 'Audio only · ready to listen') : d.shelf === 'ready' ? el('span', { class: 'good' }, el('span', { class: 'dot' }), `Synced · ${d.sentencesAligned.toLocaleString()} sentences matched`) : d.shelf === 'preparing' ? el('span', {}, el('span', { class: 'dot warn' }), syncLine(w), !failed && w.syncedPercent > 0 ? ` · ${d.units.filter(u => u.done).length} of ${d.units.length} chapters measured` : '') : el('span', {}, el('span', { class: 'dot off' }), w.hasAudio && w.hasEbook ? 'Not synced yet' : w.hasAudio ? (pendingReq ? 'Audiobook only · ebook requested' : store.user?.role === 'admin' ? 'Audiobook only · pair it with an ebook below' : 'Audiobook only · an ebook would pair') : (pendingReq ? 'Ebook only · audiobook requested' : 'Ebook only · an audiobook would pair'))));
  if (w.genres?.length) meta.push(el('div', { class: 'meta' }, ...w.genres.flatMap((g, i) => [i ? ' · ' : '', el('a', { href: secHref(sectionFor(w), 'genre', g) }, g)])));
  if (wanted || inLists.length) meta.push(el('div', { class: 'meta' }, 'In ', ...[...(wanted ? [lists.find(c => c.kind === 'want')] : []), ...inLists].flatMap((c, i) => [i ? ', ' : '', el('a', { href: listHref(c) }, c.name)])));
  if (store.user?.role === 'admin' && w.edited?.length) meta.push(el('div', { class: 'meta' }, `Details edited in Unison: ${w.edited.map(f => ({ publishedYear: 'year', description: 'about' })[f] || f).join(', ')}`));
  const bm = marks.filter(m => m.kind === 'bookmark').length, hl = marks.filter(m => m.kind === 'highlight').length;
  if (bm || hl) meta.push(el('div', { class: 'meta' }, [bm ? `${bm} ${bm === 1 ? 'bookmark' : 'bookmarks'}` : null, hl ? `${hl} ${hl === 1 ? 'highlight' : 'highlights'}` : null].filter(Boolean).join(' · '), ' · in the reader'));
  const chapters = d.tracks.length ? chaptersOf(d) : [];
  const here = pos?.audio ? chapterAt(d, pos.audio) : null;
  // Sync and pairing: starting a sync is open to the household; Sync again and Pause syncing are for admins.
  const syncBox = (w.hasAudio && w.hasEbook) ? el('div', { class: 'box' }, el('span', { class: 'caption' }, 'Sync on the server'),
    el('div', { class: 'muted', style: 'font-size:14px' }, d.shelf === 'ready' ? 'Every chapter is measured. Sync again only if the ebook or audiobook file changed.' : failed ? (w.status.startsWith('Failed: only') ? "The server found too little of this book's text in the audiobook, so the text cannot follow the narration. The audiobook may be a different book or edition, or the book is not in English. You can still read it and listen to it." : 'The server could not finish measuring this book.') : syncing ? `${d.units.filter(u => u.done).length} of ${d.units.length} chapters measured so far. The server works through the queue on its own.` : 'Both files are here; the server has not measured this book yet.'),
    el('div', { class: 'actions', style: 'margin-top:12px' },
      d.shelf === 'ready' || w.status.startsWith('Failed: only') ? (store.user?.role === 'admin' ? el('button', { class: 'ghost', onclick: async e => { if (!await askBox('Sync again?', 'Measure the whole book again? Reading positions are kept.', 'Sync again')) return; e.target.disabled = true; await api(`/api/works/${id}/sync?restart=true`, { method: 'POST' }).catch(x => toast(x.message)); cache.works = null; toast('Syncing again'); bookPage(id); } }, 'Sync again') : null) : el('button', { class: 'primary', style: 'padding:9px 16px', onclick: async e => { e.target.disabled = true; await api(`/api/works/${id}/sync`, { method: 'POST' }).catch(x => toast(x.message)); cache.works = null; toast('Syncing'); bookPage(id); } }, 'Sync now'),
      syncing && store.user?.role === 'admin' ? el('button', { class: 'ghost', onclick: async e => { e.target.disabled = true; await api(`/api/works/${id}/sync`, { method: 'DELETE' }).catch(x => toast(x.message)); toast('Pausing after the current chapter'); setTimeout(() => bookPage(id), 1500); } }, 'Pause syncing') : null)) : null;
  let pairBox = null;
  if (w.hasAudio && !w.hasEbook && w.audioOnly) {
    pairBox = el('div', { class: 'box' }, el('span', { class: 'caption' }, 'Audio only'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Marked audio-only: there is no ebook to pair with, and it is ready to listen to as it is.'),
      store.user?.role === 'admin' ? el('button', { class: 'ghost', style: 'margin-top:10px', onclick: async () => { await api(`/api/works/${id}/audio-only`, { method: 'DELETE' }).catch(x => toast(x.message)); cache.details.delete(id); cache.works = null; bookPage(id); } }, 'Wait for an ebook instead') : null);
  } else if (w.hasAudio && !w.hasEbook && store.user?.role === 'admin') {
    const q = el('input', { type: 'search', placeholder: 'Search ebooks by title or author', 'aria-label': 'Search ebooks' });
    const results = el('div', { class: 'pairList' });
    const search = async () => {
      const all = await works(); const t = q.value.trim().toLowerCase();
      const hits = all.filter(x => x.hasEbook && !x.hasAudio && (!t || `${x.title} ${x.author}`.toLowerCase().includes(t))).slice(0, 12);
      results.replaceChildren(...(hits.length ? hits.map(x => {
        const pairHit = async () => { if (!await askBox('Pair with ebook?', `Pair this audiobook with “${x.title}”? The server will rescan and start syncing.`, 'Pair')) return; try { await api(`/api/works/${id}/pair`, { method: 'PUT', body: { ebookWork: x.id } }); cache.works = null; toast('Paired · the server is rescanning'); setTimeout(() => { location.hash = '#/audiobooks'; }, 1200); } catch (e) { toast(e.message); } };
        return el('div', { class: 'row', role: 'button', tabindex: '0', onclick: pairHit, onkeydown: btnKey(pairHit) }, coverOf(x), el('div', { class: 'grow' }, el('div', { class: 't' }, x.title), el('div', { class: 's' }, x.author)), el('span', { class: 'muted' }, 'Pair'));
      }) : [el('p', { class: 'muted', style: 'margin:10px 0 0' }, t ? 'No ebook-only book matches.' : 'Type to search the ebooks that have no audiobook yet.')]));
    };
    q.addEventListener('input', search);
    pairBox = el('div', { class: 'box' }, el('span', { class: 'caption' }, 'Pair with an ebook'), el('p', { class: 'muted', style: 'margin:0 0 10px;font-size:14px' }, 'The scanner could not find this audiobook’s ebook by title and author. Pick it here and the server will pair them and sync.'), el('div', { class: 'inline' }, q), results);
    search();
  }
  const menuItems = [];
  if (!entry) {
    menuItems.push({ label: wanted ? '✓ Want to read' : 'Want to read', on: wanted, run: () => want(!wanted) });
    menuItems.push({ label: inLists.length ? `Collections · ${inLists.length}` : 'Collections', run: () => collectionsBox(w, lists, () => bookPage(id)) });
  } else {
    if (entry.state !== 'finished') menuItems.push({ label: 'Mark as finished', run: () => shelve('finished', Date.now()) });
    else menuItems.push({ label: 'Mark as unfinished', run: () => shelve('reading') });
    menuItems.push({ label: 'Remove from my shelf', run: unshelve });
    menuItems.push({ label: inLists.length ? `Collections · ${inLists.length}` : 'Collections', run: () => collectionsBox(w, lists, () => bookPage(id)) });
  }
  if (store.user?.role === 'admin') menuItems.push({ label: 'Edit details', href: `#/book/${id}/edit` });
  const reqBtn = missingKind
    ? (pendingReq
      ? el('a', { class: 'ghost on req-done', href: '#/wanted', title: 'View on the wanted list' }, missingKind === 'audiobook' ? '✓ Audiobook requested' : '✓ Ebook requested')
      : el('button', { type: 'button', class: 'outline', onclick: e => requestCompanion(e.currentTarget) }, svg(missingKind === 'audiobook' ? 'phones' : 'book'), missingKind === 'audiobook' ? 'Request audiobook' : 'Request ebook'))
    : null;
  const backSec = sectionFor(w);
  setTab(backSec);
  show(
    el('div', { class: 'hero library-detail' }, libraryArt(w.cover && coverUrl(w.id)), coverOf(w),
      el('div', {},
        libraryBack(`#/${backSec}`, SECTIONS[backSec].label),
        el('div', { class: 'caption' }, entry ? (entry.state === 'finished' ? 'Finished' : '✓ On my shelf') : 'In the library'),
        el('h1', {}, w.title), w.subtitle ? el('div', { class: 'meta' }, w.subtitle) : null,
        el('div', { class: 'meta', style: 'font-size:16px' }, ...(w.authors?.length ? w.authors : [w.author]).flatMap((a, i) => [i ? ', ' : '', el('a', { href: secHref(sectionFor(w), 'author', a) }, a)])),
        ...meta,
        pos && (pos.passage > 0 || pos.audio > 0) ? el('div', { class: 'progress' }, el('div', { class: 'l' }, el('span', {}, [here ? chapterName(here) : null, pos.audio ? fmtClock(pos.audio) : null].filter(Boolean).join(' · ') || 'Where you are'), el('span', {}, `${pct}% through your story`)), el('div', { class: 'bar' }, el('i', { style: `width:${pct}%` }))) : null,
        el('div', { class: 'actions' },
          w.hasEbook ? el('a', { class: 'primary', href: `#/read/${id}` }, svg('book'), pos?.passage > 0 ? 'Continue reading' : 'Read') : null,
          w.hasAudio ? el('a', { class: w.hasEbook ? 'outline' : 'primary', href: `#/listen/${id}/play` }, svg('phones'), pos?.audio > 0 ? 'Continue listening' : 'Listen') : null,
          !entry ? el('button', { type: 'button', class: 'outline', onclick: () => shelve('reading') }, 'Add to my shelf') : null,
          reqBtn,
          bookMoreMenu(w.title, menuItems)))),
    bookSections([
    ['About', w.description ? el('div', { class: 'desc' }, el('p', { style: 'margin-top:8px' }, w.description.replace(/<[^>]+>/g, ''))) : null],
    ['Chapters', chapters.length > 1 ? el('div', { class: 'desc', style: 'max-width:640px;font-family:var(--sans);font-size:15px' }, el('div', { class: 'caption' }, `${chapters.length} chapters`),
      el('div', { class: 'list' }, chapters.map((c, i) => {
        const openChapter = () => { pendingListen = { id, play: true, at: c.start }; location.hash = `#/listen/${id}`; };
        return el('div', { class: 'row' + (here && here.index === i ? ' on' : ''), role: 'button', tabindex: '0', onclick: openChapter, onkeydown: btnKey(openChapter) }, el('span', { class: 'n' }, i + 1), el('div', { class: 'grow' }, chapterName(c)), el('span', { class: 's' }, fmtClock(c.start)));
      }))) : null],
    ['Sync', syncBox], ['Pairing', pairBox]]));
}

// Listening: the cover, one big button, and the chapters beside it.
async function listenView(id, play) {
  const epoch = routeEpoch;
  setTab(null);
  const d = await detail(id, true); const w = d.work;
  if (epoch !== routeEpoch) return;
  if (!d.tracks.length) return show(el('p', { class: 'err' }, 'This book has no audio.'));
  // Listen from the shelf or a book page lands here and starts playing; the address then drops the /play so a reload stays quiet.
  const pending = pendingListen?.id === id ? pendingListen : null;
  pendingListen = null;
  if (pending) await player.open(id, { play: pending.play, at: pending.at });
  else if (play) {
    history.replaceState(null, '', `#/listen/${id}`);
    navStack[navStack.length - 1] = location.hash;
    await player.open(id, { play: true });
  }
  else if (player.work?.id !== id) await player.open(id, { play: false });
  if (epoch !== routeEpoch) return;
  const chapters = player.chapters();
  const h1 = el('h1', {}, w.title); const sub = el('p', { class: 'sub' }, '');
  const tA = el('span'), tB = el('span');
  const { rail, setFraction } = makeAudioRail(() => { const ch = player.chapterAt(player.globalMs()); return ch ? { start: ch.start, end: ch.end } : null; }, ms => player.seekTo(ms));
  const playBtn = el('button', { class: 'round play big', 'aria-label': 'Play or pause', onclick: () => player.toggle() });
  const sleepBtn = el('button', { class: 'ghost', onclick: () => { player.cycleSleep(); sleepBtn.textContent = player.sleepLabel(); } }, player.sleepLabel());
  const speedBtn = el('button', { class: 'ghost', onclick: () => { player.cycleSpeed(); speedBtn.textContent = fmtSpeed(player.speed); } }, fmtSpeed(player.speed));
  const pill = el('span', { class: 'pill' }, el('span', { class: 'dot' }), d.shelf === 'ready' ? 'In sync with your page' : 'Audiobook');
  let shown = Math.min(chapters.length, 12);
  const list = el('div', { class: 'chapters' });
  const renderChapters = () => {
    const hadFocus = list.contains(document.activeElement);
    const focusedChapter = document.activeElement?.dataset?.chapter;
    const ch = player.chapterAt(player.globalMs());
    const from = ch && ch.index >= shown ? Math.max(0, ch.index - 4) : 0;
    list.replaceChildren(el('div', { class: 'head' }, el('h2', {}, 'Chapters'), el('span', { class: 'muted', style: 'font-size:13px' }, `${chapters.length} · ${fmtLong(player.total())}`)),
      ...chapters.slice(from, from + shown).map(c => {
        const go = () => player.seekTo(c.start);
        return el('div', { class: 'ch' + (ch && ch.index === c.index ? ' on' : ''), 'data-chapter': c.index, role: 'button', tabindex: '0', onclick: go, onkeydown: btnKey(go) }, el('span', { class: 'n' }, c.index + 1), el('span', { class: 'grow' }, chapterName(c)), el('span', { class: 's' }, fmtClock(c.end - c.start)));
      }),
      shown < chapters.length ? el('button', { class: 'ghost more', onclick: () => { shown = chapters.length; renderChapters(); } }, `All ${chapters.length} chapters`) : document.createDocumentFragment());
    if (hadFocus) {
      const chapter = [...list.querySelectorAll('.ch')].find(n => n.dataset.chapter === focusedChapter);
      (chapter || list.querySelector('.ch.on') || list.querySelector('.ch'))?.focus();
    }
  };
  let lastIdx = -2;
  const update = ms => {
    if (ms === null) return;
    const ch = player.chapterAt(ms); const playing = player.isPlaying();
    playBtn.classList.toggle('playing', playing);
    if (ch) {
      const f = Math.min(1, Math.max(0, (ms - ch.start) / Math.max(1, ch.end - ch.start)));
      sub.textContent = `${chapterName(ch)} · ${w.author}${w.narrators?.length ? ' · read by ' + w.narrators.join(', ') : ''}`;
      tA.textContent = fmtClock(ms - ch.start); tB.textContent = `−${fmtClock(ch.end - ms)} in chapter · ${fmtClock(ms)} of ${fmtClock(player.total())} · ${fmtLong(Math.max(0, player.total() - ms) / (player.speed || 1))} left${player.speed && player.speed !== 1 ? ' at ' + fmtSpeed(player.speed) : ''}`;
      setFraction(f, `${fmtClock(ms - ch.start)} of ${fmtClock(ch.end - ch.start)}`);
      if (ch.index !== lastIdx) { lastIdx = ch.index; renderChapters(); }
    }
  };
  pageTeardown = player.onTime(update); update(player.globalMs());
  show(libraryBack(`#/book/${id}`, w.title),
    el('div', { class: 'listening' },
      el('div', { class: 'stage' }, coverOf(w),
        el('div', {}, h1, sub),
        el('div', { class: 'seek' }, rail, el('div', { class: 'times' }, tA, tB)),
        el('div', { class: 'controls' },
          el('button', { class: 'round plain', 'aria-label': 'Previous chapter', onclick: () => { const ch = player.chapterAt(player.globalMs()); if (!ch) return; player.seekTo(player.globalMs() - ch.start > 3000 ? ch.start : (chapters[ch.index - 1]?.start ?? 0)); } }, svg('prev')),
          el('button', { class: 'round soft big', 'aria-label': 'Back 30 seconds', onclick: () => player.seekTo(player.globalMs() - 30000) }, '−30'),
          playBtn,
          el('button', { class: 'round soft big', 'aria-label': 'Forward 30 seconds', onclick: () => player.seekTo(player.globalMs() + 30000) }, '+30'),
          el('button', { class: 'round plain', 'aria-label': 'Next chapter', onclick: () => { const ch = player.chapterAt(player.globalMs()); const n = chapters[(ch?.index ?? -1) + 1]; if (n) player.seekTo(n.start); } }, svg('next'))),
        el('div', { class: 'chips' }, speedBtn, sleepBtn, w.hasEbook ? el('a', { class: 'outline', style: 'padding:8px 16px', href: `#/read/${id}` }, svg('book'), 'Read from here') : null),
        pill),
      list));
}

// ---------------------------------------------------------------- Highlights
// One book's marks as Markdown: highlights as quotes with their notes, then bookmarks. `chapterOf` names a sentence's chapter when known.
function marksMarkdown(title, author, total, marks, chapterOf) {
  const where = m => [chapterOf?.(m.passage), total ? pctOf(m.passage, total) + '%' : null].filter(Boolean).join(' · ');
  const sorted = [...marks].sort((a, b) => a.passage - b.passage);
  const hl = sorted.filter(m => m.kind === 'highlight'), bm = sorted.filter(m => m.kind === 'bookmark');
  const out = [`# ${title}`, author ? `*${author}*` : null, ''];
  if (hl.length) { out.push('## Highlights', ''); for (const m of hl) { out.push('> ' + (m.text || '').replace(/\s+/g, ' ').trim(), '>', `> — ${where(m)}`, ''); if (m.note) out.push('Note: ' + m.note.replace(/\s*\n\s*/g, ' '), ''); } }
  if (bm.length) { out.push('## Bookmarks', ''); for (const m of bm) out.push(`- ${where(m)}: “${(m.text || '').replace(/\s+/g, ' ').trim().slice(0, 140)}”${m.note ? ' (' + m.note.replace(/\s*\n\s*/g, ' ') + ')' : ''}`); out.push(''); }
  return out.filter(l => l !== null).join('\n');
}
function download(name, text) {
  const a = el('a', { href: URL.createObjectURL(new Blob([text], { type: 'text/markdown;charset=utf-8' })), download: name.replace(/[\\/:*?"<>|]+/g, ' ').trim() });
  document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 5000);
}
async function highlightsView() {
  const epoch = routeEpoch;
  setTab('journal');
  const books = await api('/api/me/marks');
  if (epoch !== routeEpoch) return;
  const count = k => books.reduce((n, b) => n + b.marks.filter(m => m.kind === k).length, 0);
  const md = b => marksMarkdown(b.title, b.author, b.passages, b.marks);
  const nodes = await sectionHead('journal', 'highlights');
  if (!books.length) { show(nodes, el('p', { class: 'muted', style: 'margin-top:14px' }, 'Nothing marked yet. In a book, select text to highlight it, or bookmark a page with the ribbon.')); return; }
  nodes.push(el('div', { class: 'muted', style: 'margin-top:14px;display:flex;gap:14px;align-items:center;flex-wrap:wrap' }, `${count('highlight')} ${count('highlight') === 1 ? 'highlight' : 'highlights'} · ${count('bookmark')} ${count('bookmark') === 1 ? 'bookmark' : 'bookmarks'} · ${books.length} ${books.length === 1 ? 'book' : 'books'}`,
    el('button', { class: 'ghost', onclick: () => download('Unison highlights.md', books.map(md).join('\n---\n\n')) }, 'Download all as Markdown')));
  for (const b of books) {
    nodes.push(el('div', { class: 'section' }, el('h2', {}, el('a', { href: `#/book/${b.work}` }, b.title)), el('span', { class: 'muted' }, b.author), el('span', { style: 'flex:1' }),
      el('button', { class: 'ghost', onclick: () => download(`${b.title} - highlights.md`, md(b)) }, 'Markdown')));
    nodes.push(el('div', { class: 'list marks' }, b.marks.map(m => el('a', { class: 'row', href: `#/read/${b.work}/${m.passage}` },
      el('div', { class: 'grow' },
        el('div', { class: 'quote' + (m.kind === 'highlight' ? ' hl' : '') }, m.kind === 'bookmark' ? 'Bookmark · ' : '', m.text || '…'),
        m.note ? el('div', { class: 'note' }, m.note) : null,
        el('div', { class: 's' }, [b.passages ? pctOf(m.passage, b.passages) + '%' : null, m.created ? new Date(m.created).toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' }) : null].filter(Boolean).join(' · ')))))));
  }
  show(nodes);
}

// ---------------------------------------------------------------- Year in review
const HEAT = ['rgba(127,127,127,.16)', 'rgba(0,183,188,.30)', 'rgba(0,183,188,.52)', 'rgba(0,183,188,.76)', 'rgb(0,183,188)'];
const heatLevel = ms => ms <= 0 ? 0 : ms < 15 * 60000 ? 1 : ms < 45 * 60000 ? 2 : ms < 90 * 60000 ? 3 : 4;
// Where each day of a year sits in a grid of weeks (columns) that start on Monday (rows).
function yearCells(year, byDate) {
  const cells = []; const first = new Date(year, 0, 1); const offset = (first.getDay() + 6) % 7;
  for (let d = new Date(year, 0, 1), i = 0; d.getFullYear() === year; d.setDate(d.getDate() + 1), i++) {
    const key = `${year}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
    const ms = byDate.get(key) || 0; cells.push({ key, ms, col: Math.floor((i + offset) / 7), row: (i + offset) % 7 });
  }
  return cells;
}
const heatmap = (year, byDate) => el('div', { class: 'heat', role: 'img', 'aria-label': `Days with books in ${year}` }, yearCells(year, byDate).map(c => el('i', { style: `grid-column:${c.col + 1};grid-row:${c.row + 1};background:${HEAT[heatLevel(c.ms)]}`, title: c.ms ? `${c.key}: ${fmtHours(c.ms)}` : c.key })));
const hourName = h => h < 0 ? '' : `${(h + 11) % 12 + 1} ${h < 12 ? 'am' : 'pm'}`;
// The poster: one image of the year, drawn on a canvas so it can be saved or copied and shared.
async function drawPoster(canvas, r, name) {
  const W = 1080, H = 1350, x = canvas.getContext('2d'); canvas.width = W; canvas.height = H;
  const serif = 'Literata, Georgia, serif', sans = 'system-ui, -apple-system, "Segoe UI", sans-serif';
  try { await Promise.all([document.fonts.load(`500 120px Literata`), document.fonts.load(`400 30px Literata`)]); } catch {}
  const ink = '#06293D', blue = '#064D73', teal = '#00B7BC', muted = '#5E6B70';
  x.fillStyle = '#F8F5ED'; x.fillRect(0, 0, W, H);
  x.fillStyle = blue; x.fillRect(0, 0, W, 14);
  x.textBaseline = 'alphabetic';
  x.fillStyle = muted; x.font = `600 26px ${sans}`; x.letterSpacing = '6px'; x.fillText('UNISON  ·  YEAR IN REVIEW', 80, 110); x.letterSpacing = '0px';
  x.fillStyle = ink; x.font = `500 190px ${serif}`; x.fillText(String(r.year), 72, 300);
  x.fillStyle = muted; x.font = `400 34px ${serif}`; x.fillText(`${name}’s year with books`, 80, 356);
  const total = r.listenMs + r.readMs;
  const stat = (px, py, value, label) => { x.fillStyle = blue; x.font = `500 84px ${serif}`; x.fillText(value, px, py); x.fillStyle = muted; x.font = `400 28px ${sans}`; x.fillText(label, px, py + 44); };
  stat(80, 500, fmtHours(total), 'with books'); stat(420, 500, String(r.finished.length), r.finished.length === 1 ? 'book finished' : 'books finished'); stat(760, 500, String(r.daysActive), r.daysActive === 1 ? 'day with a book' : 'days with books');
  x.fillStyle = ink; x.font = `400 30px ${sans}`;
  x.fillText([`${fmtHours(r.listenMs)} listening`, `${fmtHours(r.readMs)} reading`, r.longestStreak ? `longest streak ${r.longestStreak} ${r.longestStreak === 1 ? 'day' : 'days'}` : null].filter(Boolean).join('   ·   '), 80, 620);
  // The books the year was spent with: up to three covers.
  x.fillStyle = muted; x.font = `600 24px ${sans}`; x.letterSpacing = '5px'; x.fillText('MOST TIME WITH', 80, 706); x.letterSpacing = '0px';
  const top = r.books.slice(0, 3); const cw = 190, ch = 285, gap = (W - 160 - 3 * cw) / 2;
  const clip = (text, width) => { let t = text; while (t.length > 3 && x.measureText(t).width > width) t = t.slice(0, -2).trimEnd() + '…'; return t; };
  await Promise.all(top.map(async (b, i) => {
    const px = 80 + i * (cw + gap), py = 736;
    x.fillStyle = '#E4DFD2'; x.fillRect(px, py, cw, ch);
    try { const img = new Image(); img.src = coverUrl(b.work); await img.decode(); const s = Math.max(cw / img.width, ch / img.height); const sw = cw / s, sh = ch / s; x.drawImage(img, (img.width - sw) / 2, (img.height - sh) / 2, sw, sh, px, py, cw, ch); } catch {}
    x.fillStyle = ink; x.font = `500 28px ${serif}`; x.fillText(clip(b.title, Math.min(cw + gap - 30, W - 60 - px)), px, py + ch + 42);
    x.fillStyle = muted; x.font = `400 24px ${sans}`; x.fillText(clip(fmtHours(b.listenMs + b.readMs), cw + gap - 30), px, py + ch + 76);
  }));
  if (!top.length) { x.fillStyle = muted; x.font = `400 30px ${serif}`; x.fillText('Nothing listened to or read yet this year.', 80, 800); }
  // Every day of the year.
  const cells = yearCells(r.year, new Map(r.days.map(d => [d.date, d.listenMs + d.readMs]))); const size = 15, step = 17.3, gx = 80, gy = 1165;
  for (const c of cells) { x.fillStyle = HEAT[heatLevel(c.ms)]; x.beginPath(); x.roundRect(gx + c.col * step, gy + c.row * step, size, size, 3); x.fill(); }
  x.fillStyle = muted; x.font = `400 24px ${sans}`;
  const foot = [r.topAuthor ? `Most read author: ${r.topAuthor}` : null, r.topHour >= 0 ? `Favourite hour: ${hourName(r.topHour)}` : null].filter(Boolean).join('   ·   ');
  x.fillText(clip(foot, W - 160), 80, 1318);
  x.fillStyle = teal; x.fillRect(0, H - 8, W, 8);
}
async function yearView(year) {
  const epoch = routeEpoch, reqEpoch = authEpoch;
  setTab('journal');
  await sessions.flush(false);
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const r = await api('/api/me/year' + (/^\d{4}$/.test(year || '') ? '/' + year : ''));
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const name = store.user?.name || (await api('/api/me')).user.name;
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const stat = (label, value, cls) => el('div', { class: 'stat' }, el('b', cls ? { class: cls } : {}, value), el('span', { class: 'muted' }, label));
  const canvas = el('canvas', { class: 'poster', 'aria-label': `Your ${r.year} in review, as an image` });
  const file = `Unison ${r.year} - ${name}.png`;
  const blob = () => new Promise(done => canvas.toBlob(done, 'image/png'));
  const save = el('button', { class: 'primary', onclick: async () => { const a = el('a', { href: URL.createObjectURL(await blob()), download: file }); document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 5000); } }, 'Download image');
  const copy = el('button', { class: 'ghost', onclick: async () => { try { await navigator.clipboard.write([new ClipboardItem({ 'image/png': await blob() })]); toast('Image copied'); } catch { toast('This browser cannot copy images; use Download'); } } }, 'Copy image');
  const byDate = new Map(r.history.map(d => [d.date, d.listenMs + d.readMs]));
  const maxMonth = Math.max(1, ...r.months.map(m => m.listenMs + m.readMs));
  const monthName = m => new Date(2000, m - 1, 1).toLocaleDateString(undefined, { month: 'short' });
  show(el('a', { class: 'muted', href: '#/stats' }, '‹ Stats'),
    el('h1', { style: 'margin-top:10px' }, `Your ${r.year}`),
    el('div', { class: 'chips', style: 'margin-top:10px' }, r.years.map(y => el('a', { class: y === r.year ? 'primary' : 'ghost', href: `#/stats/year/${y}`, style: 'padding:6px 14px' }, String(y)))),
    el('div', { class: 'yearbox' },
      el('div', { class: 'col' }, canvas, el('div', { class: 'chips' }, save, copy)),
      el('div', { class: 'col grow' },
        el('div', { class: 'stats', style: 'margin-top:0' }, stat('With books', fmtHours(r.listenMs + r.readMs)), stat('Listening', fmtHours(r.listenMs)), stat('Reading', fmtHours(r.readMs)), stat('Finished', r.finished.length), stat('Days with books', r.daysActive), stat('Longest streak', `${r.longestStreak} ${r.longestStreak === 1 ? 'day' : 'days'}`),
          r.busiestDay ? stat('Biggest day', [el('span', {}, new Date(r.busiestDay.date + 'T12:00').toLocaleDateString(undefined, { month: 'short', day: 'numeric' })), el('span', {}, fmtHours(r.busiestDay.listenMs + r.busiestDay.readMs))], 'pair') : null,
          r.topHour >= 0 ? stat('Favourite hour', hourName(r.topHour)) : null),
        el('div', { class: 'section', style: 'margin-top:26px' }, el('h2', {}, 'Month by month')),
        el('div', { class: 'days tall months' }, r.months.map(m => el('i', { class: m.listenMs + m.readMs ? '' : 'empty', style: `height:${Math.max(2, (m.listenMs + m.readMs) / maxMonth * 100)}%`, title: `${monthName(m.month)}: ${fmtHours(m.listenMs)} listening · ${fmtHours(m.readMs)} reading` }))),
        el('div', { class: 'monthnames' }, r.months.map(m => el('span', {}, monthName(m.month)))))),
    r.finished.length ? [el('div', { class: 'section' }, el('h2', {}, `Finished in ${r.year}`), el('span', { class: 'muted' }, r.finished.length)),
      el('div', { class: 'list' }, r.finished.map(b => listRow(`#/book/${b.work}`, coverUrl(b.work), b.title, `${b.author}  ·  ${new Date(b.finishedAt).toLocaleDateString(undefined, { month: 'long', day: 'numeric' })}`)))] : [],
    r.books.length ? [el('div', { class: 'section' }, el('h2', {}, 'Most time with')),
      el('div', { class: 'list' }, r.books.map(b => listRow(statHref(b.work), b.work.startsWith('comic:') || b.work.startsWith('podcast:') ? null : coverUrl(b.work), b.title, [b.author, `${fmtHours(b.listenMs)} listening · ${fmtHours(b.readMs)} reading`].filter(Boolean).join('  ·  '))))] : [],
    el('div', { class: 'section' }, el('h2', {}, 'Every day, every year'), el('span', { class: 'muted' }, 'a square per day; darker is longer')),
    r.years.slice().sort((a, b) => b - a).map(y => el('div', { class: 'heatyear' }, el('a', { class: 'muted', href: `#/stats/year/${y}` }, String(y)), heatmap(y, byDate))));
  await drawPoster(canvas, r, name);
}

async function statsView() {
  const epoch = routeEpoch, reqEpoch = authEpoch;
  setTab('journal');
  await sessions.flush(false);
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const r = await api('/api/me/stats');
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  cache.stats = r;
  const stat = (label, value) => el('div', { class: 'stat' }, el('b', {}, value), el('span', { class: 'muted' }, label));
  const tot = t => `${fmtHours(t.listenMs)} listening · ${fmtHours(t.readMs)} reading`;
  const days = r.days.slice(-28); const max = Math.max(1, ...days.map(d => d.listenMs + d.readMs));
  show(await sectionHead('journal', 'stats'), el('div', { style: 'margin-top:14px' }, el('a', { class: 'outline', href: '#/stats/year', style: 'padding:7px 16px' }, `Your ${new Date().getFullYear()} in review ›`)),
    el('div', { class: 'stats' }, stat('Today', tot(r.today)), stat('This week', tot(r.week)), stat('This month', tot(r.month)), stat('This year', tot(r.year)), stat('Streak', `${r.streak} days`), stat('Longest streak', `${r.longestStreak} days`), stat('Days with books', r.daysActive), stat('Finished', r.finished)),
    el('div', { class: 'section' }, el('h2', {}, 'Last four weeks'), el('span', { class: 'muted' }, 'a bar per day')),
    el('div', { class: 'days tall' }, days.map(d => el('i', { class: d.listenMs + d.readMs ? '' : 'empty', style: `height:${Math.max(2, (d.listenMs + d.readMs) / max * 100)}%`, title: `${d.date}: ${tot(d)}` }))),
    el('div', { class: 'section' }, el('h2', {}, 'Most time with')),
    el('div', { class: 'list' }, r.books.slice(0, 10).map(b => listRow(statHref(b.work), null, b.title, [b.author, tot(b)].filter(Boolean).join('  ·  ')))));
}

// Account: who I am, my password, my signed-in devices, the site's look; the household for admins.
async function signOutHere() {
  try {
    if (player.work || player.podcast) await player.close(true);
    else { sessions.end(); await sessions.flush(false); }
    const tok = store.token;
    if (tok) await api('/api/me/tokens/' + tok.slice(0, 8), { method: 'DELETE' });
  } catch (error) {
    toast(error.message);
  } finally {
    if (player.work || player.podcast) await player.close(false).catch(() => {});
    resetAuthState();
    clearWatch(true);
    route();
  }
}

async function accountView(target, section) {
  const epoch = routeEpoch, reqEpoch = authEpoch;
  setTab(null);
  const me = await api('/api/me');
  if (reqEpoch !== authEpoch || epoch !== routeEpoch) return;
  store.user = me.user;
  if (me.appearance) applyServerAppearance(me.appearance);
  appearanceSynced = true;
  drawWho();
  const p0 = el('input', { type: 'password', autocomplete: 'current-password' }), p1 = el('input', { type: 'password', autocomplete: 'new-password' }), p2 = el('input', { type: 'password', autocomplete: 'new-password' });
  const pwMsg = el('div', { class: 'muted', style: 'margin-top:10px;font-size:13px' });
  const pwForm = el('form', { onsubmit: async e => { e.preventDefault(); if (!p0.value) return pwMsg.textContent = 'Your current password is needed too.'; if (p1.value.length < 8) return pwMsg.textContent = 'Eight characters at least.'; if (p1.value !== p2.value) return pwMsg.textContent = 'The two new entries do not match.'; try { await api('/api/me/password', { method: 'POST', body: { current: p0.value, password: p1.value } }); p0.value = p1.value = p2.value = ''; pwMsg.textContent = 'Password changed. Your other devices were signed out.'; } catch (x) { pwMsg.textContent = x.message; } } },
    el('label', { class: 'field' }, 'Current password', p0), el('label', { class: 'field' }, 'New password', p1), el('label', { class: 'field' }, 'Again', p2), pwMsg, el('button', { class: 'primary', type: 'submit', style: 'margin-top:14px' }, 'Change password'));
  const mine = store.token.slice(0, 8);
  const devices = el('div', { class: 'list devices' }, me.devices.sort((a, b) => b.lastSeen - a.lastSeen).map(t => el('div', { class: 'row' }, el('div', { class: 'grow' }, el('div', { class: 't' }, t.device || 'A device', t.token.startsWith(mine) ? el('span', { class: 'good', style: 'font-size:12px;margin-left:8px' }, 'this browser') : null), el('div', { class: 's' }, `Last seen ${fmtWhen(t.lastSeen)} · signed in ${fmtDate(t.created)}`)),
    el('button', { class: 'ghost danger', onclick: async e => { const action = e.currentTarget;
      if (action.dataset.confirm !== 'yes') { action.dataset.confirm = 'yes'; action.textContent = 'Confirm sign-out'; return; }
      if (t.token.startsWith(mine)) return signOutHere();
      try {
        await api('/api/me/tokens/' + t.token.slice(0, 8), { method: 'DELETE' });
        toast('Signed out');
        await accountView(target, section);
      } catch (error) { toast(error.message); } } }, t.token.startsWith(mine) ? 'Sign out here' : 'Sign out'))));
  const seg = el('div', { class: 'seg' }, THEMES.map(t => el('button', { class: theme.get() === t ? 'on' : '', onclick: e => { theme.set(t, true); for (const b of seg.children) b.classList.toggle('on', b === e.currentTarget); } }, { system: 'System', light: 'Light', dark: 'Dark' }[t])));
  const styleGrid = el('div', { class: 'style-grid' }, UI_STYLES.map(s => el('button', {
    type: 'button',
    class: 'style-card' + (uiStyle.get() === s.id ? ' on' : ''),
    'aria-pressed': String(uiStyle.get() === s.id),
    onclick: e => {
      uiStyle.set(s.id, true);
      for (const b of styleGrid.children) {
        const on = b === e.currentTarget;
        b.classList.toggle('on', on);
        b.setAttribute('aria-pressed', String(on));
      }
      toast(`App style: ${s.name}`);
    },
  },
    el('span', { class: 'style-prev', style: `background:${s.dots[0]}` },
      el('i', { class: 'bar', style: `background:${s.dots[1]}` }),
      el('span', { class: 'blocks' }, el('i'), el('i')),
    ),
    el('span', { class: 'style-meta' },
      el('b', {}, s.name),
      el('span', { class: 'muted' }, s.sub),
    ),
  )));
  const cols = [
    el('div', { class: 'panel wide' },
      el('h2', {}, 'Appearance'),
      el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Saved to your account and synced across all your devices. The ebook reader keeps its own reading papers; video playback always uses a pure black stage.'),
      el('div', { class: 'appearance-group', 'data-setting-id': 'appearance-color' },
        el('div', { class: 'caption', style: 'margin-top:4px' }, 'COLOR MODE'),
        seg,
      ),
      el('div', { class: 'appearance-group', 'data-setting-id': 'appearance-style' },
        el('div', { class: 'caption', style: 'margin-top:8px' }, 'THEME & LAYOUT'),
        styleGrid,
      ),
    ),
    activeHousehold?.ownAccount === false ? null : el('div', { class: 'panel', 'data-setting-id': 'account-password' }, el('h2', {}, 'Password'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, `Signed in as ${me.user.name} (${me.user.role}).`), pwForm),
    el('div', { class: 'panel', 'data-setting-id': 'account-devices' }, el('h2', {}, 'Signed-in devices'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Each device keeps its own key. Signing one out only affects that device.'), devices),
  ];
  if (target) {
    const cards = section === 'appearance' ? cols.slice(0,1) : cols.slice(1);
    if (section === 'account' && activeHousehold?.activeId) {
      const h = activeHousehold;
      const current = h.profiles.find(u => u.id === h.activeId);
      cards.unshift(el('section', { class: 'panel hh-identity', 'data-setting-id': h.profiles.length > 1 ? 'account-switch' : 'account-identity' },
        el('div', { class: 'wp-avatar ' + current.avatar, 'aria-hidden': 'true' }, Array.from(current.name)[0].toUpperCase()),
        el('div', {}, el('h2', {}, current.name), el('p', { class: 'muted' },
          h.activeId === h.accountId ? me.user.name + ' · ' + me.user.role : 'Shared device · Only this session is shown')),
        h.profiles.length > 1 ? el('a', { class: 'ghost', href: '#/watch/switch' }, 'Switch user') : null));
    }
    target.replaceChildren(el('div', { class: 'cols' }, cards));
    return;
  }
  show(activeHousehold?.activeId ? el('a', { class: 'wp-back', href: '#/watch' }, '← Theater') : null, el('h1', {}, 'Account & devices'), el('div', { class: 'cols' }, cols));
}

/* Admin: the household's accounts with what each person has been doing, and the server. */
async function adminView(target) {
  const epoch = routeEpoch;
  setTab(null);
  const me = store.user || (await api('/api/me')).user;
  if (epoch !== routeEpoch) return;
  if (me.role !== 'admin') { location.hash = '#/shelf'; return; }
  const [people, health, audit] = await Promise.all([
    target ? [] : api('/api/users/overview'), api('/api/health'), target ? [] : api('/api/users/audit').catch(() => []),
  ]);
  if (epoch !== routeEpoch) return;
  const hours = ms => ms >= 3600000 ? (ms / 3600000).toFixed(ms >= 36000000 ? 0 : 1) + ' h' : ms > 0 ? Math.round(ms / 60000) + ' min' : '—';
  const act = (label, fn, cls = 'ghost') => el('button', { class: cls, onclick: fn }, label);
  const refresh = () => adminView(target);
  const rowsEl = people.map(o => {
    const u = o.user; const self = u.id === me.id;
    const role = el('select', { disabled: self || u.id === 1 ? '' : null, onchange: async e => { try { await api(`/api/users/${u.id}/role`, { method: 'PUT', body: { role: e.target.value } }); toast(`${u.name} is now ${e.target.value}`); } catch (x) { toast(x.message); e.target.value = u.role; } } },
      el('option', { value: 'member', selected: u.role === 'member' ? '' : null }, 'Member'), el('option', { value: 'admin', selected: u.role === 'admin' ? '' : null }, 'Admin'));
    return el('tr', {},
      el('td', {}, el('div', { class: 'name' }, u.name, self ? el('span', { class: 'good', style: 'font-size:12px;margin-left:8px' }, 'you') : null), el('div', { class: 'muted', style: 'font-size:12px' }, `since ${fmtDate(u.created)}`)),
      el('td', {}, role),
      el('td', {}, `${o.reading} reading`, el('div', { class: 'muted', style: 'font-size:12px' }, `${o.queued} queued · ${o.finished} finished`)),
      el('td', {}, hours(o.listenMs), el('div', { class: 'muted', style: 'font-size:12px' }, `listening · ${hours(o.readMs)} reading`)),
      el('td', {}, o.devices ? `${o.devices} ${o.devices === 1 ? 'device' : 'devices'}` : 'none', el('div', { class: 'muted', style: 'font-size:12px' }, o.lastActive ? `active ${fmtWhen(o.lastActive)}` : 'never signed in')),
      el('td', {}, el('div', { class: 'acts' },
        act('Set password', async () => { const p = await askBox(`New password for ${u.name}`, 'Eight characters or more.', 'Set password', '', true); if (!p) return; if (p.length < 8) return toast('Eight characters at least'); try { await api(`/api/users/${u.id}/password`, { method: 'POST', body: { password: p } }); toast(`Password set for ${u.name}`); } catch (x) { toast(x.message); } }),
        o.devices ? act(self ? 'Sign out other devices' : 'Sign out everywhere', async () => { if (!await askBox(self ? 'Sign out other devices?' : `Sign ${u.name} out everywhere?`, `Sign ${u.name} out of ${o.devices} ${o.devices === 1 ? 'device' : 'devices'}? They sign in again with their password.`, 'Sign out')) return; try { const r = await api(`/api/users/${u.id}/tokens`, { method: 'DELETE' }); toast(r.message); if (self) { resetAuthState(); route(); return; } refresh(); } catch (x) { toast(x.message); } }) : null,
        act('Reset progress', async () => { if (!await askBox(`Reset ${u.name}?`, 'Their shelf, finished list, positions, bookmarks and statistics are wiped on the server; the account and its devices stay. This cannot be undone.', 'Reset progress')) return; try { const r = await api(`/api/users/${u.id}/data`, { method: 'DELETE' }); toast(r.message); refresh(); } catch (x) { toast(x.message); } }, 'ghost danger'),
        !self && u.id !== 1 ? act('Remove', async () => { if (!await askBox(`Remove ${u.name}?`, 'Their shelf, positions, marks and statistics go with them. This cannot be undone.', 'Remove')) return; try { await api(`/api/users/${u.id}`, { method: 'DELETE' }); toast(`${u.name} removed`); refresh(); } catch (x) { toast(x.message); } }, 'ghost danger') : null)));
  });
  const nName = el('input', { placeholder: 'Name', autocomplete: 'off', required: '' }), nPass = el('input', { type: 'password', placeholder: 'Password (eight characters or more)', autocomplete: 'new-password', minlength: 8, required: '' }), nRole = el('select', {}, el('option', { value: 'member' }, 'Member'), el('option', { value: 'admin' }, 'Admin'));
  const addForm = el('form', { class: 'inline', onsubmit: async e => { e.preventDefault(); try { await api('/api/users', { method: 'POST', body: { name: nName.value.trim(), password: nPass.value, role: nRole.value } }); toast(`${nName.value.trim()} added`); refresh(); } catch (x) { toast(x.message); } } }, nName, nPass, nRole, el('button', { class: 'primary', type: 'submit', style: 'padding:10px 16px' }, 'Add person'));
  const syncing = health.syncing || [];
  const backups = await api('/api/users/backups').catch(() => []);
  const backupLine = el('div', { class: 'muted', style: 'font-size:13px' }, backups.length ? `Last database backup ${fmtWhen(backups[0].written)} (${backups[0].name}, ${Math.round(backups[0].size / 1048576)} MB); ${backups.length} kept in the server's data folder. Include that folder in the host's own backups.` : 'No database backup yet.');
  const serverPanel = el('div', { class: 'panel wide' }, el('h2', {}, 'Server'),
    el('div', { class: 'serverline' },
      el('div', {}, el('b', {}, health.works), 'books'), el('div', {}, el('b', {}, health.ready), 'read & listen'), el('div', {}, el('b', {}, health.preparing), 'syncing'), el('div', {}, el('b', {}, health.missing), 'one half only'), el('div', {}, el('b', {}, health.version), 'UnisonServer')),
    ...(health.libraryNotes || []).map(n => {
      const waiting = health.libraryEmpty || [];
      // Each note says which library it is about; the button must accept that one (books' and comics' held-back passes can wait together).
      const partial = waiting.includes('partial') && n.includes('books the server knows were not found at the last check');
      const comicsPartial = waiting.includes('comics-partial') && n.includes('comics the server knows were not found at the last check');
      const podcastsPartial = waiting.includes('podcasts-partial') && n.includes('podcast episodes the server knows were not found at the last check');
      const lib = partial ? 'partial' : comicsPartial ? 'comics-partial' : podcastsPartial ? 'podcasts-partial' : waiting.find(l => n.startsWith(`The ${l} folder is empty`));
      return el('div', { class: 'inline', style: 'font-size:14px;color:var(--warn);align-items:center;gap:10px;flex-wrap:wrap' }, el('span', {}, n),
        lib ? el('button', { class: 'ghost', onclick: async ev => {
          const b = ev.currentTarget;
          if (!b.dataset.sure) { b.dataset.sure = '1'; b.textContent = partial ? 'Yes, hide the books that were not found' : comicsPartial ? 'Yes, hide the comics that were not found' : podcastsPartial ? 'Yes, hide the podcast episodes that were not found' : `Yes, the ${lib} folder is empty on purpose`; return; }
          try { await api('/api/scan/accept-empty?library=' + lib, { method: 'POST' }); toast('Scanning the library'); setTimeout(refresh, 2500); } catch (x) { toast(x.message); }
        } }, partial ? 'They were removed on purpose' : comicsPartial ? 'The comics were removed on purpose' : podcastsPartial ? 'The podcasts were removed on purpose' : lib === 'comics' ? 'The comics folder is empty on purpose' : lib === 'podcasts' ? 'The podcasts folder is empty on purpose' : 'It is empty on purpose') : null);
    }),
    syncing.length ? el('div', { class: 'muted', style: 'font-size:13px' }, 'Syncing now: ' + syncing.map(sx => `${sx.title} (${sx.unitsDone}/${sx.units})`).join(', ')) : el('div', { class: 'muted', style: 'font-size:13px' }, 'Nothing syncing right now.'),
    el('div', { style: 'display:flex;gap:10px;flex-wrap:wrap' },
      el('button', { class: 'primary', 'data-setting-id': 'server-rescan', onclick: async () => { try { await api('/api/scan', { method: 'POST' }); toast('Scanning the library; new books appear as the scan finds them'); } catch (x) { toast(x.message); } } }, 'Rescan the library'),
      el('a', { class: 'ghost', 'data-setting-id': 'server-pairing', href: '#/admin/pairing' }, `Pairing (${health.missing} to look at)`),
      el('button', { class: 'ghost', 'data-setting-id': 'server-backup', onclick: async () => { try { const b = await api('/api/users/backup', { method: 'POST' }); toast(`Backup written: ${b.name}`); refresh(); } catch (x) { toast(x.message); } } }, 'Back up the database now'),
      el('span', { class: 'muted', style: 'font-size:13px;align-self:center' }, 'A rescan reads the Calibre and audiobook folders again; nothing there is changed.')),
    backupLine);
  if (target) {
    target.replaceChildren(serverPanel);
    return;
  }
  show(el('h1', {}, 'Admin'),
    el('div', { class: 'cols' },
      el('div', { class: 'panel wide' }, el('h2', {}, 'People'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Everyone has their own shelf, positions, marks and statistics. Admins can manage people and the server.'),
        el('div', { style: 'overflow-x:auto' }, el('table', { class: 'table' }, el('thead', {}, el('tr', {}, el('th', {}, 'Name'), el('th', {}, 'Role'), el('th', {}, 'Shelf'), el('th', {}, 'Time with books'), el('th', {}, 'Devices'), el('th', {}))), el('tbody', {}, rowsEl))),
        el('div', { class: 'caption', style: 'margin-top:6px' }, 'Add a person'), addForm),
      serverPanel,
      el('div', { class: 'panel wide' }, el('h2', {}, 'Recent activity'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Sign-ins, failures and lockouts, device sign-outs, account changes and rescans, with the address they came from.'),
        audit.length ? el('div', { class: 'list audit' }, audit.slice(0, 40).map(a => el('div', { class: 'row', style: 'padding:9px 0' }, el('div', { class: 'grow' }, el('div', { class: 't', style: 'font-weight:500' }, el('span', { class: 'dot ' + (a.action.includes('failed') || a.action.includes('throttled') ? 'warn' : a.action.includes('signed in') ? '' : 'off') }), `${a.user} · ${a.action}`), el('div', { class: 's' }, [fmtWhen(a.time), a.address, a.detail].filter(Boolean).join(' · ')))))) : el('p', { class: 'muted' }, 'Nothing recorded yet.'))));
}

/* Admin → Pairing: every audiobook still waiting for an ebook, with the ebooks by the same author
   offered first; ebooks waiting for audio; and the audiobooks marked audio-only. */
async function pairingView() {
  const epoch = routeEpoch;
  setTab(null);
  const me = store.user || (await api('/api/me')).user;
  if (epoch !== routeEpoch) return;
  if (me.role !== 'admin') { location.hash = '#/shelf'; return; }
  const o = await api('/api/pairing');
  if (epoch !== routeEpoch) return;
  [...o.audioOnly, ...o.unpairedAudio, ...o.ebookOnly].forEach(norm);
  const ebookById = new Map(o.ebookOnly.map(w => [w.id, w]));
  const refresh = () => pairingView();
  const pair = async (audio, ebook) => { if (!await askBox('Pair books?', `Pair “${audio.title}” with the ebook “${ebook.title}”? The server rescans and starts syncing.`, 'Pair')) return; try { await api(`/api/works/${audio.id}/pair`, { method: 'PUT', body: { ebookWork: ebook.id } }); toast('Paired; the sync starts shortly'); cache.works = null; setTimeout(refresh, 1500); } catch (x) { toast(x.message); } };
  const audioOnly = async w => { try { await api(`/api/works/${w.id}/audio-only`, { method: 'PUT' }); toast(`${w.title} is audio-only`); cache.works = null; refresh(); } catch (x) { toast(x.message); } };
  const unAudioOnly = async w => { try { await api(`/api/works/${w.id}/audio-only`, { method: 'DELETE' }); toast(`${w.title} waits for an ebook again`); cache.works = null; refresh(); } catch (x) { toast(x.message); } };
  const rowFor = w => {
    const sug = (o.suggestions[w.id] || []).map(id => ebookById.get(id)).filter(Boolean);
    const q = el('input', { type: 'search', placeholder: 'Find an ebook by title or author', style: 'width:100%;max-width:360px' });
    const hits = el('div', { class: 'pairList' });
    const render = list => hits.replaceChildren(...list.slice(0, 8).map(e => el('button', { class: 'ghost', style: 'margin:4px 6px 0 0', onclick: () => pair(w, e) }, `${e.title}${e.series?.[0] ? ` (${e.series[0].name}${e.series[0].sequence ? ' #' + +e.series[0].sequence : ''})` : ''} · ${e.author}`)));
    render(sug);
    q.addEventListener('input', () => { const t = q.value.trim().toLowerCase(); render(t ? o.ebookOnly.filter(e => `${e.title} ${e.author}`.toLowerCase().includes(t)) : sug); });
    return el('div', { class: 'row', style: 'align-items:flex-start' },
      coverOf(w, 'cover', 48),
      el('div', { class: 'grow' }, el('div', { class: 't' }, el('a', { href: `#/book/${w.id}` }, w.title)), el('div', { class: 's' }, [w.author, w.narrators?.join(', '), w.duration ? fmtClock(w.duration) : null].filter(Boolean).join(' · ')),
        el('div', { style: 'margin-top:8px' }, sug.length ? el('div', { class: 'muted', style: 'font-size:12px' }, `${sug.length} ${sug.length === 1 ? 'ebook' : 'ebooks'} by this author without audio:`) : el('div', { class: 'muted', style: 'font-size:12px' }, 'No ebook by this author is waiting; search the ebooks:'), hits, el('div', { style: 'margin-top:8px' }, q))),
      el('div', { class: 'acts' }, el('button', { class: 'ghost', onclick: () => audioOnly(w) }, 'Audio only')));
  };
  const backHref = cache.video?.backend === 'preview' ? '#/watch/settings/server' : '#/admin';
  const backLabel = cache.video?.backend === 'preview' ? '‹ Server settings' : '‹ Admin';
  show(el('a', { class: 'muted', href: backHref }, backLabel), el('h1', { style: 'margin-top:10px' }, 'Pairing'),
    el('p', { class: 'muted', style: 'margin:6px 0 0;font-size:14px' }, 'An audiobook and an ebook become one book when they are paired; the server then measures every sentence so the two stay in step. The scanner pairs by title and author, and by series and sequence; what it could not pair is here.'),
    el('div', { class: 'cols' },
      el('div', { class: 'panel wide' }, el('h2', {}, `Audiobooks waiting for an ebook`), el('span', { class: 'muted' }, `${o.unpairedAudio.length}`),
        o.unpairedAudio.length ? el('div', { class: 'list' }, o.unpairedAudio.map(rowFor)) : el('p', { class: 'muted' }, 'Every audiobook has its ebook, or is marked audio-only.')),
      el('div', { class: 'panel wide' }, el('h2', {}, 'Audio-only'), el('p', { class: 'muted', style: 'margin:0;font-size:14px' }, 'Listenable as they are; they no longer count as half a book. Clear the mark if an ebook turns up.'),
        o.audioOnly.length ? el('div', { class: 'list' }, o.audioOnly.map(w => el('div', { class: 'row' }, el('div', { class: 'grow' }, el('div', { class: 't' }, el('a', { href: `#/book/${w.id}` }, w.title)), el('div', { class: 's' }, w.author)), el('button', { class: 'ghost', onclick: () => unAudioOnly(w) }, 'Wait for an ebook')))) : el('p', { class: 'muted' }, 'None.')),
      el('div', { class: 'panel wide' }, el('h2', {}, 'Ebooks without audio'), el('span', { class: 'muted' }, `${o.ebookOnly.length} · readable as they are; an audiobook added to the server pairs by title`),
        el('div', { class: 'grid' }, o.ebookOnly.slice(0, 60).map(w => card(w, w.series?.[0]?.name || ''))), o.ebookOnly.length > 60 ? el('p', { class: 'muted' }, `and ${o.ebookOnly.length - 60} more; the eBooks section lists them under Ebook only.`) : null)));
}

async function openReader(id, at) {
  const epoch = routeEpoch, reqEpoch = authEpoch;
  if (!reader.module) reader.module = await import('/reader.js?v=22');
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  const d = await detail(id, true);
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  await loadBookChapters(d);
  if (epoch !== routeEpoch || reqEpoch !== authEpoch) return;
  // A link to a sentence (#/read/<book>/<sentence>, from the highlights page) opens there, then becomes the plain address so a reload does not jump back.
  const openAt = /^\d+$/.test(at || '') ? Number(at) : null;
  if (openAt !== null) history.replaceState(null, '', `#/read/${id}`);
  await reader.module.open({ el, api, detail: d, token: store.token, getToken: () => store.token, isSuppressed: () => suppressFlush, openAt, marksMarkdown, download, player, chapterName, fmtClock, sessions, beacon, places, savePlace, askBox, onPassageForAudio: fn => { reader.passageForAudio = fn; }, close: () => { reader.passageForAudio = null; goBack(`#/book/${id}`); } });
}

// ---------------------------------------------------------------- Lists: Want to read, collections, the wanted list
const plural = (n, one, many = one + 's') => `${n} ${n === 1 ? one : many}`;
async function collections(force) { if (!force && cache.lists) return cache.lists; const reqEpoch = authEpoch; const l = await api('/api/me/collections'); if (reqEpoch === authEpoch) cache.lists = l; return l; }
const openAskClosers = new Set();
function closeAskDialogs() { for (const close of [...openAskClosers]) close(); }
// A question in the page's own dialog. `input`: a text field with that value; resolves its text, true, `cancelValue` on secondary button, or null when dismissed via Escape.
// `secret`: the field is a password field (hidden as typed, never offered to a password manager as a sign-in).
function askBox(title, text, okLabel, input, secret, cancelLabel = 'Cancel', maxLength = 60, cancelValue = null) {
  return new Promise(resolve => {
    const dlg = el('dialog', { class: 'ask' });
    const field = input !== undefined ? (secret ? el('input', { type: 'password', autocomplete: 'new-password', 'aria-label': title }) : el('input', { type: 'text', value: input, maxlength: String(maxLength), 'aria-label': title })) : null;
    let settled = false;
    const cancel = () => done(null);
    const done = v => { if (settled) return; settled = true; openAskClosers.delete(cancel); dlg.close(); dlg.remove(); resolve(v); };
    openAskClosers.add(cancel);
    dlg.append(el('form', { onsubmit: e => { e.preventDefault(); done(field ? field.value : true); } }, el('h2', {}, title), text ? el('p', {}, text) : null, field ? el('label', { class: 'field', style: 'margin-top:0' }, field) : null,
      el('div', { class: 'acts' }, el('button', { class: 'ghost', type: 'button', onclick: () => done(cancelValue) }, cancelLabel), el('button', { class: 'primary', type: 'submit', style: 'padding:9px 18px' }, okLabel))));
    dlg.addEventListener('cancel', e => { e.preventDefault(); done(null); });
    document.body.append(dlg); dlg.showModal(); if (field) field.select();
  });
}
const listHref = c => `#/lists/${c.kind === 'want' ? 'want' : c.id}`;
async function listsView() {
  const epoch = routeEpoch;
  setTab('journal');
  const [all, lists] = await Promise.all([works(), collections(true)]);
  if (epoch !== routeEpoch) return;
  const byId = new Map(all.map(w => [w.id, w]));
  const name = el('input', { type: 'text', maxlength: '60', placeholder: 'A new collection', 'aria-label': 'Name of a new collection' });
  const form = el('form', { class: 'inline', style: 'margin-top:18px;max-width:520px', onsubmit: async e => { e.preventDefault(); if (!name.value.trim()) return name.focus(); try { const c = await api('/api/me/collections', { method: 'POST', body: { name: name.value } }); cache.lists = null; location.hash = `#/lists/${c.id}`; } catch (x) { toast(x.message); } } },
    name, el('button', { class: 'primary', type: 'submit', style: 'padding:9px 18px' }, 'Make collection'));
  show(await sectionHead('journal', 'lists'), el('div', { style: 'margin-top:14px' }, el('a', { class: 'outline', href: '#/wanted', style: 'padding:7px 16px' }, 'The wanted list ›')),
    form,
    el('div', { class: 'list', style: 'margin-top:22px' }, lists.map(c => {
      const first = c.works.map(id => byId.get(id)).find(w => w?.cover);
      return listRow(listHref(c), first ? coverUrl(first.id) : null, c.name, c.works.length ? plural(c.works.length, 'book') : c.kind === 'want' ? 'Nothing yet' : 'Empty');
    })));
}
async function listPage(key) {
  const epoch = routeEpoch;
  setTab('journal');
  const [all, lists, mine] = await Promise.all([works(), collections(true), shelf()]);
  if (epoch !== routeEpoch) return;
  const c = lists.find(x => key === 'want' ? x.kind === 'want' : String(x.id) === key);
  const back = el('a', { class: 'muted', href: '#/lists' }, '‹ Your lists');
  if (!c) { show(back, el('p', { class: 'err' }, 'That collection is gone.')); return; }
  const byId = new Map(all.map(w => [w.id, w])); const books = c.works.map(id => byId.get(id)).filter(Boolean);
  const k = c.kind === 'want' ? 'want' : c.id;
  const remove = async w => { try { await api(`/api/me/collections/${k}/works/${w.id}`, { method: 'DELETE' }); cache.lists = null; toast(`Off ${c.name}`); listPage(key); } catch (x) { toast(x.message); } };
  const rename = async () => { const n = await askBox('Rename this collection', '', 'Rename', c.name); if (n === null || !n.trim() || n.trim() === c.name) return; try { await api(`/api/me/collections/${k}`, { method: 'PUT', body: { name: n } }); cache.lists = null; listPage(key); } catch (x) { toast(x.message); } };
  const drop = async () => { if (!await askBox(`Remove “${c.name}”?`, 'The collection goes; its books stay in the library.', 'Remove')) return; try { await api(`/api/me/collections/${k}`, { method: 'DELETE' }); cache.lists = null; location.hash = '#/lists'; } catch (x) { toast(x.message); } };
  const line = w => { const e = mine.find(x => x.work === w.id); return e ? (e.state === 'finished' ? 'Finished' : `On my shelf · ${progressOf(w, e.position)}%`) : syncLine(w); };
  show(back, el('h1', { style: 'margin-top:10px' }, c.name),
    el('div', { class: 'muted', style: 'display:flex;gap:14px;align-items:center;flex-wrap:wrap' }, plural(books.length, 'book'),
      c.kind === 'list' ? [el('button', { class: 'ghost', onclick: rename }, 'Rename'), el('button', { class: 'ghost danger', onclick: drop }, 'Remove collection')] : null),
    books.length ? el('div', { class: 'grid' }, books.map(w => el('div', { class: 'cardx' }, card(w, line(w)), el('button', { class: 'ghost small', title: `Take ${w.title} off ${c.name}`, onclick: () => remove(w) }, 'Remove'))))
      : el('p', { class: 'muted', style: 'margin-top:22px' }, c.kind === 'want' ? 'Nothing yet. On a book’s page, choose Want to read.' : 'Nothing yet. On a book’s page, choose Collections.'));
}
// Which collections a book is in: tick boxes that save as they are ticked, and a field for a new one.
function collectionsBox(w, lists, onClose) {
  const dlg = el('dialog', { class: 'ask' });
  const rowsEl = el('div', { class: 'ticks' });
  const draw = () => rowsEl.replaceChildren(...lists.filter(c => c.kind === 'list').map(c => el('label', {}, el('input', { type: 'checkbox', checked: c.works.includes(w.id) ? '' : null, onchange: async e => {
    const on = e.target.checked;
    try { await api(`/api/me/collections/${c.id}/works/${w.id}`, { method: on ? 'PUT' : 'DELETE' }); c.works = on ? [w.id, ...c.works] : c.works.filter(x => x !== w.id); cache.lists = null; } catch (x) { e.target.checked = !on; toast(x.message); }
  } }), c.name)), ...(lists.some(c => c.kind === 'list') ? [] : [el('p', { class: 'muted' }, 'No collections yet. Name one below.')]));
  const name = el('input', { type: 'text', maxlength: '60', placeholder: 'A new collection', 'aria-label': 'Name of a new collection' });
  const add = async e => { e.preventDefault(); if (!name.value.trim()) return name.focus(); try { const c = await api('/api/me/collections', { method: 'POST', body: { name: name.value } }); await api(`/api/me/collections/${c.id}/works/${w.id}`, { method: 'PUT' }); c.works = [w.id]; lists.push(c); cache.lists = null; name.value = ''; draw(); } catch (x) { toast(x.message); } };
  const done = () => { dlg.close(); dlg.remove(); onClose(); };
  draw();
  dlg.append(el('h2', {}, 'Collections'), el('p', { class: 'muted' }, w.title), rowsEl, el('form', { class: 'inline', style: 'margin-top:14px', onsubmit: add }, name, el('button', { class: 'ghost', type: 'submit' }, 'Add')),
    el('div', { class: 'acts' }, el('button', { class: 'primary', type: 'button', style: 'padding:9px 18px', onclick: done }, 'Done')));
  dlg.addEventListener('cancel', e => { e.preventDefault(); done(); });
  document.body.append(dlg); dlg.showModal();
}

const KINDS = { both: 'Ebook and audiobook', ebook: 'Ebook', audiobook: 'Audiobook' };
// Looking a book up before asking for it: what Audible and Open Library say (by way of the server), and for each
// answer what the server already has of it. The last lookup is kept so a book's page and Back need no second search.
const lookup = { words: '', found: [], errors: [] };
// A cover the lookup offered comes through the server, which wants the sign-in in a header: fetched, then shown.
const lookupCover = url => {
  const epoch = routeEpoch;
  const img = el('img', { class: 'cover', alt: '' });
  if (url) fetch(`/api/lookup/image?url=${encodeURIComponent(url)}`, { headers: { Authorization: 'Bearer ' + store.token, 'X-Device': deviceId() } })
    .then(r => r.ok ? r.blob() : null).then(b => { if (b && epoch === routeEpoch) img.src = trackBlobUrl(b); }).catch(() => {});
  return img;
};
const haveLine = f => f.work ? `On your server · ${f.hasEbook && f.hasAudio ? 'ebook and audiobook' : f.hasEbook ? 'ebook only' : 'audiobook only'}` : f.wanted ? 'Not on your server · already on the wanted list' : 'Not on your server';
async function lookupFor(words) {
  if (words !== lookup.words || !lookup.found.length) { const r = await api(`/api/lookup?q=${encodeURIComponent(words)}`); lookup.words = words; lookup.found = r.found; lookup.errors = r.errors; }
  return lookup;
}
// One book the lookup found: everything the catalogue says about it, what the server has, and the way to ask for it.
async function foundPage(index) {
  setTab('journal');
  const f = lookup.found[index]; if (!f) { location.hash = '#/wanted'; return; }
  const b = f.book; const whole = f.work && f.hasEbook && f.hasAudio;
  const kind = el('select', { 'aria-label': 'Which form to ask for' }, Object.entries(KINDS).map(([k, v]) => el('option', { value: k }, v)));
  // What to ask for: both by default; when the server has one form already, the other.
  kind.value = f.work && f.hasEbook && !f.hasAudio ? 'audiobook' : f.work && f.hasAudio && !f.hasEbook ? 'ebook' : 'both';
  const ask = el('button', { class: 'primary', disabled: f.wanted ? '' : null, onclick: async () => {
    ask.disabled = true;
    try { const made = await api('/api/requests', { method: 'POST', body: { title: b.title, author: b.authors[0] || '', kind: kind.value, note: '' } }); toast(made.status === 'arrived' ? 'The library already has it' : `${made.title} is on the wanted list`); lookup.words = ''; lookup.found = []; location.hash = '#/wanted'; }
    catch (x) { ask.disabled = false; toast(x.message); }
  } }, f.wanted ? 'Already wanted' : 'Request');
  show(el('a', { class: 'muted', href: `#/wanted/ask/${encodeURIComponent(lookup.words)}` }, '‹ Results'),
    el('div', { class: 'hero', style: 'margin-top:14px' }, lookupCover(b.cover),
      el('div', {},
        el('h1', {}, b.title), b.subtitle ? el('div', { class: 'meta' }, b.subtitle) : null,
        b.authors.length ? el('div', { class: 'meta', style: 'font-size:16px' }, b.authors.join(', ')) : null,
        b.narrators.length ? el('div', { class: 'meta' }, 'Read by ' + b.narrators.join(', ')) : null,
        b.series.length ? el('div', { class: 'meta' }, 'Series: ' + b.series.map(s => s.name + (s.sequence ? ` #${+s.sequence}` : '')).join(', ')) : null,
        el('div', { class: 'meta' }, [b.publishedYear, b.publisher, 'from ' + b.source].filter(Boolean).join('  ·  ')),
        el('div', { class: 'meta' }, el('span', { class: f.work ? 'good' : 'muted' }, f.work ? el('span', { class: 'dot' }) : null, haveLine(f))),
        b.genres.length ? el('div', { class: 'meta' }, b.genres.join(' · ')) : null,
        el('div', { class: 'actions' },
          f.work ? el('a', { class: whole ? 'primary' : 'outline', href: `#/book/${f.work}` }, 'Open it in your library') : null,
          whole ? null : [kind, ask]))),
    b.description ? el('div', { class: 'desc' }, el('div', { class: 'caption' }, 'About'), b.description.split(/\n\n+/).map(p => el('p', { style: 'margin-top:8px' }, p))) : null);
}

// Told once, the next time a page is opened: a book this person asked for is in the library now. The first look only
// notes what had arrived before, so an old list is not announced all over again.
async function announceArrivals() {
  if (announceArrivals.at && Date.now() - announceArrivals.at < 60000) return;
  announceArrivals.at = Date.now();
  try {
    const me = store.user || (await api('/api/me')).user; const key = `unison.arrivals.${me.name}`;
    const mine = (await api('/api/requests')).requests.filter(q => q.mine && q.status === 'arrived');
    const seen = JSON.parse(localStorage.getItem(key) || 'null');
    localStorage.setItem(key, JSON.stringify(mine.map(q => q.id)));
    const fresh = seen ? mine.filter(q => !seen.includes(q.id)) : [];
    if (fresh.length === 1) notice(`${fresh[0].title} is in the library now`, fresh[0].work ? `#/book/${fresh[0].work}` : '#/wanted', 'Open');
    else if (fresh.length) notice(`${fresh.length} books you asked for are in the library now`, '#/wanted', 'See');
  } catch (x) { console.warn('The wanted list could not be checked for arrivals', x); }
}

// The wanted list: books the library does not have yet. Anyone asks; an admin settles; the scanner notices arrivals.
async function wantedView(prefill) {
  const epoch = routeEpoch;
  setTab('journal');
  const me = store.user || (await api('/api/me')).user; const isAdmin = me.role === 'admin';
  const [r, all] = await Promise.all([api('/api/requests'), works()]);
  if (epoch !== routeEpoch) return;
  const byId = new Map(all.map(w => [w.id, w]));
  const title = el('input', { type: 'text', maxlength: '200', value: prefill || '', placeholder: 'Title', 'aria-label': 'Title' }), author = el('input', { type: 'text', maxlength: '120', placeholder: 'Author', 'aria-label': 'Author' });
  const kind = el('select', { 'aria-label': 'Which form' }, Object.entries(KINDS).map(([k, v]) => el('option', { value: k }, v)));
  const note = el('input', { type: 'text', maxlength: '500', placeholder: 'A note (optional)', 'aria-label': 'A note' });
  const submit = async e => {
    e.preventDefault(); if (!title.value.trim()) return title.focus();
    try { const made = await api('/api/requests', { method: 'POST', body: { title: title.value, author: author.value, kind: kind.value, note: note.value } }); toast(made.status === 'arrived' ? 'The library already has it' : r.requests.some(x => x.id === made.id) ? 'Already on the list' : 'Asked for'); if (prefill) history.replaceState(null, '', '#/wanted'); wantedView(); } catch (x) { toast(x.message); }
  };
  const act = (label, fn, cls = 'ghost') => el('button', { class: cls, onclick: async () => { try { await fn(); wantedView(); } catch (x) { toast(x.message); } } }, label);
  const settle = (q, status) => api(`/api/requests/${q.id}`, { method: 'PUT', body: { status } });
  const row = q => {
    const w = q.work ? byId.get(q.work) : null;
    return el('div', { class: 'row' }, w ? el('a', { href: `#/book/${w.id}` }, coverOf(w)) : el('div', { class: 'cover' }),
      el('div', { class: 'grow' }, el('div', { class: 't' }, w ? el('a', { href: `#/book/${w.id}` }, q.title) : q.title, q.author ? el('span', { class: 'muted', style: 'font-weight:400' }, '  ·  ' + q.author) : null),
        el('div', { class: 's' }, [KINDS[q.kind], q.requester ? `asked by ${q.requester}` : null, q.source === 'discord' ? 'on Discord' : null, fmtWhen(q.created)].filter(Boolean).join(' · ')),
        q.note ? el('div', { class: 's' }, q.note) : null),
      el('div', { class: 'acts' },
        isAdmin && q.status === 'wanted' ? [act('Arrived', () => settle(q, 'arrived')), act('Decline', () => settle(q, 'declined'))] : null,
        isAdmin && q.status !== 'wanted' ? act('Want again', () => settle(q, 'wanted')) : null,
        q.mine || isAdmin ? act('Remove', () => api(`/api/requests/${q.id}`, { method: 'DELETE' }), 'ghost danger') : null));
  };
  const group = (label, status) => { const list = r.requests.filter(q => q.status === status); return list.length || status === 'wanted' ? [el('div', { class: 'section' }, el('h2', {}, label), el('span', { class: 'muted' }, list.length)), list.length ? el('div', { class: 'list wanted' }, list.map(row)) : el('p', { class: 'muted' }, 'Nothing is waiting.')] : null; };
  const words = el('input', { type: 'search', maxlength: '200', value: prefill || '', placeholder: 'Title, or title and author', 'aria-label': 'Look up a book', style: 'min-width:320px' });
  const results = el('div');
  const byTitle = el('details', { style: 'margin-top:14px' }, el('summary', { class: 'muted', style: 'cursor:pointer' }, 'Not there? Ask by title'),
    el('form', { class: 'inline ask', style: 'margin-top:12px', onsubmit: submit }, title, author, kind, note, el('button', { class: 'primary', type: 'submit', style: 'padding:9px 18px' }, 'Ask for it')));
  // Words in the address are looked up; each answer says what the server has and opens the book's page.
  if (prefill) {
    results.replaceChildren(el('p', { class: 'muted' }, 'Looking it up…'));
    lookupFor(prefill).then(l => {
      if (!results.isConnected) return;
      results.replaceChildren(
        l.found.length ? el('div', { class: 'section' }, el('h2', {}, 'Found'), el('span', { class: 'muted' }, l.found.length)) : el('p', { class: 'muted' }, l.errors.length ? `The lookup could not be reached (${l.errors.join('; ')}). You can still ask by title below.` : `Nothing found for “${prefill}”. Try fewer words, or ask by title below.`),
        l.found.length ? el('div', { class: 'list' }, l.found.map((f, i) => el('a', { class: 'row', href: `#/wanted/found/${i}` }, lookupCover(f.book.cover),
          el('div', { class: 'grow' }, el('div', { class: 't' }, f.book.title),
            el('div', { class: 's' }, [f.book.authors.join(', ') || 'Unknown author', f.book.series[0] ? f.book.series[0].name + (f.book.series[0].sequence ? ` #${+f.book.series[0].sequence}` : '') : null].filter(Boolean).join('  ·  ')),
            el('div', { class: 's' }, el('span', { class: f.work ? 'good' : '' }, haveLine(f)), `  ·  ${[f.book.publishedYear, 'from ' + f.book.source].filter(Boolean).join(' · ')}`))))) : document.createDocumentFragment());
      if (!l.found.length) byTitle.open = true;
    }).catch(x => { if (results.isConnected) { results.replaceChildren(el('p', { class: 'err' }, x.message)); byTitle.open = true; } });
  }
  show(el('a', { class: 'muted', href: '#/lists' }, '‹ Your lists'), el('h1', { style: 'margin-top:10px' }, 'The wanted list'),
    el('p', { class: 'muted', style: 'margin:6px 0 0' }, 'Books the library does not have yet. Look a book up, then ask for the one you mean.'),
    el('form', { class: 'inline ask', style: 'margin-top:18px', onsubmit: e => { e.preventDefault(); const t = words.value.trim(); if (t.length < 2) return words.focus(); if (location.hash === `#/wanted/ask/${encodeURIComponent(t)}`) wantedView(t); else location.hash = `#/wanted/ask/${encodeURIComponent(t)}`; } }, words, el('button', { class: 'primary', type: 'submit', style: 'padding:9px 18px' }, 'Look it up')),
    results, byTitle,
    group('Still wanted', 'wanted'), group('Arrived', 'arrived'), group('Declined', 'declined'));
}

// The metadata overlay (admins): corrections kept in Unison's catalogue, over what Calibre and the audiobook folders say.
async function metaView(id) {
  const epoch = routeEpoch;
  setTab(null);
  const me = store.user || (await api('/api/me')).user;
  if (epoch !== routeEpoch) return;
  if (me.role !== 'admin') { location.hash = `#/book/${id}`; return; }
  const v = await api(`/api/works/${id}/meta`); const w = norm(v.current), src = v.source;
  if (epoch !== routeEpoch) return;
  const seriesText = l => l.map(s => s.name + (s.sequence !== null && s.sequence !== undefined ? ` #${+s.sequence}` : '')).join('\n');
  const parseSeries = t => lines(t).map(x => { const m = x.match(/^(.*?)\s*#\s*(\d+(?:\.\d+)?)$/); return m ? { name: m[1].trim(), sequence: +m[2] } : { name: x, sequence: null }; });
  const lines = t => t.split('\n').map(x => x.trim()).filter(Boolean);
  const text = (value, more = {}) => el('input', Object.assign({ type: 'text', value: value || '' }, more));
  const area = (value, rows) => { const t = el('textarea', { rows }); t.value = value || ''; return t; };
  const F = { title: text(w.title), subtitle: text(w.subtitle), authors: area(w.authors.join('\n'), 2), narrators: area(w.narrators.join('\n'), 2), series: area(seriesText(w.series), 2),
    publishedYear: text(w.publishedYear, { maxlength: '4', inputmode: 'numeric' }), publisher: text(w.publisher), language: text(w.language), genres: text(w.genres.join(', ')), description: area(w.description, 8) };
  const said = { title: src.title, subtitle: src.subtitle, authors: src.authors.join(', '), narrators: src.narrators.join(', '), series: seriesText(src.series).replace(/\n/g, ', '), publishedYear: src.publishedYear, publisher: src.publisher, language: src.language, genres: src.genres.join(', '), description: src.description.length > 140 ? src.description.slice(0, 140) + '…' : src.description };
  const forget = () => { cache.works = null; facets.clear(); cache.details.delete(id); };
  const reset = async key => { try { await api(`/api/works/${id}/meta`, { method: 'PUT', body: { reset: [key] } }); forget(); toast('Back to what the library says'); metaView(id); } catch (x) { toast(x.message); } };
  const field = (label, key, hint) => el('label', { class: 'field' }, label, hint ? el('span', { class: 'hint' }, ' · ' + hint) : null, F[key],
    w.edited.includes(key) ? el('span', { class: 'was' }, `The library says: ${said[key] || 'nothing'}  `, el('button', { type: 'button', class: 'link', onclick: () => reset(key) }, 'Put that back')) : null);
  let cover = null;
  const coverBox = el('div', { class: 'coverBox' }, coverOf(w));
  const image = async url => trackBlobUrl(await (await api(`/api/works/${id}/meta/image?url=${encodeURIComponent(url)}`)).blob());
  const save = async e => {
    e.preventDefault();
    const body = { title: F.title.value, subtitle: F.subtitle.value, authors: lines(F.authors.value), narrators: lines(F.narrators.value), series: parseSeries(F.series.value), publishedYear: F.publishedYear.value, publisher: F.publisher.value, language: F.language.value,
      genres: F.genres.value.split(',').map(x => x.trim()).filter(Boolean), description: F.description.value };
    if (cover) body.cover = cover;
    try { await api(`/api/works/${id}/meta`, { method: 'PUT', body }); forget(); toast('Saved'); location.hash = `#/book/${id}`; } catch (x) { toast(x.message); }
  };
  // Looking the book up outside the house: Audible and Open Library, by the title and author typed here.
  const lt = text(w.title, { 'aria-label': 'Title to look up', placeholder: 'Title' }), la = text(w.author, { 'aria-label': 'Author to look up', placeholder: 'Author' });
  const results = el('div', { class: 'list' });
  const fill = c => {
    const put = (key, value) => { if (value) F[key].value = value; };
    put('title', c.title); put('subtitle', c.subtitle); put('authors', c.authors.join('\n')); put('narrators', c.narrators.join('\n')); put('series', seriesText(c.series)); put('publishedYear', c.publishedYear); put('publisher', c.publisher); put('language', c.language); put('genres', c.genres.join(', ')); put('description', c.description);
    toast('Filled in. Check it, then save.'); window.scrollTo(0, 0);
  };
  const useCover = async c => { try { const url = await image(c.cover); cover = c.cover; coverBox.replaceChildren(el('img', { class: 'cover', src: url, alt: '' }), el('span', { class: 'was' }, 'New cover, kept when you save')); toast('Cover chosen. Save to keep it.'); window.scrollTo(0, 0); } catch (x) { toast(x.message); } };
  const candidate = c => {
    const thumb = el('div', { class: 'cover' });
    if (c.cover) image(c.cover).then(url => thumb.replaceWith(el('img', { class: 'cover', src: url, alt: '' }))).catch(() => {});
    return el('div', { class: 'row' }, thumb,
      el('div', { class: 'grow' }, el('div', { class: 't' }, c.title, c.subtitle ? el('span', { class: 'muted', style: 'font-weight:400' }, '  ·  ' + c.subtitle) : null),
        el('div', { class: 's' }, [c.source, c.authors.join(', '), c.narrators.length ? 'read by ' + c.narrators.join(', ') : null, seriesText(c.series).replace(/\n/g, ', ') || null, c.publishedYear || null].filter(Boolean).join(' · '))),
      el('div', { class: 'acts' }, el('button', { class: 'ghost', type: 'button', onclick: () => fill(c) }, 'Use details'), c.cover ? el('button', { class: 'ghost', type: 'button', onclick: () => useCover(c) }, 'Use cover') : null));
  };
  const look = async e => {
    e.preventDefault(); results.replaceChildren(el('p', { class: 'muted' }, 'Looking…'));
    try { const r = await api(`/api/works/${id}/meta/lookup?title=${encodeURIComponent(lt.value)}&author=${encodeURIComponent(la.value)}`); results.replaceChildren(...(r.candidates.length ? r.candidates.map(candidate) : [el('p', { class: 'muted' }, 'Nothing found.')]), ...r.errors.map(x => el('p', { class: 'err' }, x))); }
    catch (x) { results.replaceChildren(el('p', { class: 'err' }, x.message)); }
  };
  show(el('a', { class: 'muted', href: `#/book/${id}` }, `‹ ${w.title}`), el('h1', { style: 'margin-top:10px' }, 'Edit details'),
    el('p', { class: 'muted', style: 'margin:6px 0 0;max-width:640px' }, 'Corrections are kept in Unison. Calibre and the audiobook folders are not changed.'),
    el('div', { class: 'metaEdit' },
      el('form', { onsubmit: save },
        field('Title', 'title'), field('Subtitle', 'subtitle'), field('Authors', 'authors', 'one per line'), field('Narrators', 'narrators', 'one per line'), field('Series', 'series', 'one per line, like Harbour #2'),
        el('div', { class: 'three' }, field('Year', 'publishedYear'), field('Language', 'language'), field('Publisher', 'publisher')), field('Genres', 'genres', 'separated by commas'), field('About', 'description'),
        el('div', { class: 'actions' }, el('button', { class: 'primary', type: 'submit' }, 'Save'), el('a', { class: 'ghost', href: `#/book/${id}` }, 'Cancel'))),
      el('div', {}, coverBox, w.edited.includes('cover') ? el('span', { class: 'was' }, 'A cover chosen here.  ', el('button', { type: 'button', class: 'link', onclick: () => reset('cover') }, 'Put the library’s back')) : null,
        el('div', { class: 'box' }, el('span', { class: 'caption' }, 'Look it up'), el('p', { class: 'muted', style: 'margin:0 0 10px;font-size:14px' }, 'Audible and Open Library are asked by title and author. Nothing is saved until you choose.'),
          el('form', { class: 'inline', onsubmit: look }, lt, la, el('button', { class: 'ghost', type: 'submit' }, 'Look up')), results))));
}

// One identity control across Theater and the wider account area.
let activeHousehold;
function drawWho() {
  const h = activeHousehold;
  const profile = h?.profiles.find(p => p.id === h.activeId);
  const name = profile?.name || store.user?.name || '…';
  const button = $('#whoBtn'), menu = $('#whoMenu');
  button.hidden = false;
  $('span', button).textContent = name;
  $('i', button).textContent = Array.from(name)[0].toUpperCase();
  button.dataset.avatar = profile?.avatar || 'teal';
  button.setAttribute('aria-label', name + ' · User and settings');
  const links = [];
  function item(href, label, group = '') {
    links.push(el('a', { role: 'menuitem', href, class: group }, label));
  }
  if (profile) {
    if (h.profiles.length > 1) item('#/watch/switch', 'Switch user');
    else if (profile.locked) item('#/watch/switch', 'Lock device');
    item('#/watch/settings', 'Settings');
  } else if (h) {
    item('#/watch/switch', 'Choose user');
  } else {
    item('#/account', 'Account & devices');
    if (store.user?.role === 'admin') item('#/admin', 'Users & server');
  }
  const focus = menu.contains(document.activeElement) ? document.activeElement.getAttribute('href') : null;
  menu.replaceChildren(...links);
  if (focus) (links.find(a => a.getAttribute('href') === focus) || links[0]).focus();
}
function closeWhoMenu(focusButton) { const m = $('#whoMenu'); if (m.hidden) return; m.hidden = true; $('#whoBtn').setAttribute('aria-expanded', 'false'); if (focusButton) $('#whoBtn').focus(); }
function openWhoMenu() { $('#whoMenu').hidden = false; $('#whoBtn').setAttribute('aria-expanded', 'true'); $('#whoMenu a').focus(); }
$('#whoBtn').onclick = () => $('#whoMenu').hidden ? openWhoMenu() : closeWhoMenu(true);
$('#whoMenu').addEventListener('click', () => closeWhoMenu());
$('#whoMenu').addEventListener('keydown', e => {
  const items = [...document.querySelectorAll('#whoMenu a')]; const i = items.indexOf(document.activeElement);
  if (e.key === 'ArrowDown') { e.preventDefault(); items[(i + 1) % items.length].focus(); }
  else if (e.key === 'ArrowUp') { e.preventDefault(); items[(i + items.length - 1) % items.length].focus(); }
  else if (e.key === 'Tab') closeWhoMenu();
});
document.addEventListener('keydown', e => { if (e.key === 'Escape' && !$('#whoMenu').hidden) closeWhoMenu(true); });
document.addEventListener('click', e => { if (!$('#whoBox').contains(e.target)) closeWhoMenu(); });

// ---------------------------------------------------------------- Video (Stage 1C)
let videoLoad = null, videoModule = null;
const drawVideoSwitch = (inWatch = location.hash.startsWith('#/watch')) => {
  const on = !!(cache.video?.enabled || cache.video?.acquisition);
  const sw = $('#modeSwitch'), lNav = $('#nav'), wNav = $('#watchNav');
  const hashParts = location.hash.replace(/^#\/?/, '').split('/').map(safeDecode);
  const wTab = inWatch ? (hashParts[1] || '') : '';
  const isSettings = inWatch && ['settings', 'profile', 'manage', 'household', 'admin', 'switch'].includes(wTab);
  const isPreview = cache.video?.backend === 'preview';
  if (sw) {
    sw.hidden = !on;
    sw.querySelectorAll('[data-mode]').forEach(a => {
      const active = !isSettings && a.dataset.mode === (inWatch ? 'watch' : 'library');
      a.classList.toggle('on', active);
      if (active) a.setAttribute('aria-current', 'true'); else a.removeAttribute('aria-current');
    });
  }
  if (lNav) lNav.hidden = on && inWatch;
  if (wNav) wNav.hidden = !(on && inWatch && !isSettings && !isPreview);
  $('#watchNav [data-wtab="discover"]').hidden = !cache.video?.acquisition;
  const playback = cache.video?.enabled && (!cache.video.acquisition || cache.video.libraries?.length);
  wNav.querySelectorAll('[data-wtab]:not([data-wtab="discover"])').forEach(a => { a.hidden = !playback; });
  const preview = playback && isPreview;
  wNav.querySelector('[data-wtab="collections"]').hidden = !playback || preview;
  wNav.querySelectorAll('[data-wtab="list"]').forEach(a => { a.hidden = !preview; });
  $('#searchForm').hidden = inWatch && on && (isSettings || isPreview || !playback || /^#\/watch\/(discover|requests)/.test(location.hash));
  const nowChip = $('#now');
  if (nowChip) {
    if (on && inWatch) nowChip.hidden = true;
    else { nowChip.hidden = !(player.work || player.podcast); if (player.work || player.podcast) player.line(); }
  }
  const searchEl = $('#search');
  if (searchEl) searchEl.placeholder = on && inWatch ? 'Search movies and TV shows' : 'Search titles, authors, series, narrators';
};
function videoStatus(force) {
  if (!force && cache.video) return Promise.resolve(cache.video);
  if (!videoLoad) {
    const reqEpoch = authEpoch;
    const p = api('/api/video').then(r => { if (reqEpoch === authEpoch) { cache.video = r; drawVideoSwitch(); } return r; }).catch(() => ({ enabled: false })).finally(() => { if (videoLoad === p) videoLoad = null; });
    videoLoad = p;
  }
  return videoLoad;
}
// Finish the current document before a different profile can make a request.
let watchEpoch = 0, viewerId, switching = false;
function clearWatch(skipSave = false) {
  watchEpoch++;
  closeAskDialogs();
  videoModule?.closeIfOpen(skipSave);
  pageTeardown?.();
  pageTeardown = null;
  if (cache.video) delete cache.video.discoverFilters;
  document.body.classList.remove('theater-browse', 'theater-detail', 'settings-browse', 'library-browse', 'reading');
  $('#search').value = '';
  show();
}
function viewerChanged(selected = false) {
  // The marker is consumed by this tab on its first route after a successful selection.
  // The server still resolves the active profile and every permission from the session.
  if (selected) sessionStorage.setItem('unison.justSelected', String(Date.now()));
  suppressFlush = true;
  sessions.end();
  sessions.open = null;
  authEpoch++;
  switching = true;
  cache.libraryChoices = null;
  navStack.length = 0;
  libraryNavigation.reset();
  clearWatch(true);
  store.user = null;
  localStorage.setItem('unison.viewerChanged', String(Date.now()));
  history.replaceState(null, '', '#/watch');
  location.reload();
}
window.addEventListener('storage', event => {
  if (event.key === 'unison.viewerChanged' || event.key === 'unison.token') {
    suppressFlush = true;
    authEpoch++;
    sessions.open = null;
    clearWatch(true);
    comicModule?.closeIfOpen(true);
    reader.module?.closeIfOpen(true);
    player.close(false);
    location.reload();
  }
});
window.addEventListener('pageshow', event => {
  if (event.persisted && viewerId !== undefined) { clearWatch(true); location.reload(); }
});

async function openWatch(parts) {
  const epoch = ++watchEpoch;
  const st = await videoStatus();
  if (epoch !== watchEpoch || switching) return;
  let household;
  if (st.backend === 'preview') {
    household = await api('/api/household').catch(error => {
      if (error.status !== 404) throw error;
    });
    if (epoch !== watchEpoch) return;
    if (household) {
      if (viewerId !== undefined && viewerId !== household.activeId) return viewerChanged();
      const fresh = viewerId === undefined;
      const selectedAt = Number(sessionStorage.getItem('unison.justSelected'));
      sessionStorage.removeItem('unison.justSelected');
      viewerId = household.activeId;
      activeHousehold = household;
      drawWho();
      if (household.activeId && (parts[1] === 'switch' || (fresh && Date.now() - selectedAt > 10000 && !household.remember &&
          household.profiles.length > 1))) {
        if (player.work || player.podcast) await player.close(true);
        else { sessions.end(); await sessions.flush(false).catch(() => {}); }
        if (epoch !== watchEpoch || switching) return;
        clearWatch(false);
        const locked = await api('/api/household/select', { method: 'POST', body: { id: 0 } });
        if (locked.activeId !== 0) throw new Error('Could not lock this device.');
        return viewerChanged();
      }
      if (!household.activeId) {
        if (parts[1] !== 'switch') { location.replace('#/watch/switch'); return; }
        $('#top').hidden = true;
      }
    }
  }
  if (!st.enabled && !st.acquisition) { location.replace('#/shelf'); return; }
  if (st.acquisition && !st.libraries?.length && !['discover', 'requests', 'switch', 'profile', 'settings', 'household', 'manage', 'admin'].includes(parts[1])) { location.replace('#/watch/discover'); return; }
  const wTab = parts[1] || '';
  document.body.classList.toggle('theater-detail', st.backend === 'preview' && wTab === 'item');
  document.body.classList.toggle('settings-browse', ['settings', 'profile', 'manage', 'household', 'admin'].includes(wTab));
  drawVideoSwitch(true);
  if (!videoModule) videoModule = await import('/video.js?v=38');
  if (epoch !== watchEpoch) return;
  const setWatchTab = key => {
    $('#watchNav')?.querySelectorAll('[data-wtab]').forEach(a => a.classList.toggle('on', a.dataset.wtab === key));
  };
  const cleanups = new Set();
  let left = false;
  pageTeardown = () => {
    left = true;
    for (const fn of cleanups) fn();
    cleanups.clear();
  };
  await videoModule.renderWatch(parts, {
    api, household, changed: viewerChanged, accountView, adminView, signOut: signOutHere, goBack, settingsOrigin,
    watchParent: navStack.at(-2)?.startsWith('#/watch') ? navStack.at(-2) : null,
    advanceEpisode(raw) {
      if (left || epoch !== watchEpoch || !location.hash.startsWith('#/watch/play/')) return false;
      const hash = '#/watch/play/' + raw;
      history.replaceState(history.state, '', hash);
      navStack[navStack.length - 1] = hash;
      return true;
    },
    updateHousehold: state => { if (!left && epoch === watchEpoch) { activeHousehold = state; drawWho(); } },
    show: (...content) => { if (!left && epoch === watchEpoch) show(...content); },
    setWatchTab, letterPicker, sendKeepalive, token: () => store.token, isSuppressed: () => suppressFlush, closeConflict: closeAskDialogs, acquisition: !!st.acquisition, preview: st.backend === 'preview',
    discoverFilters: st.discoverFilters ??= {},
    onLeave: cleanup => {
      if (left) cleanup();
      else cleanups.add(cleanup);
      return () => cleanups.delete(cleanup);
    },
    askConflict: async (title, remoteAt, localAt, by) => {
      const where = by ? ` on ${by}` : '';
      return await askBox(`Two places in ${title}`, `Another device${where} is at ${remoteAt}. This browser is at ${localAt}.`, 'Go there', undefined, false, 'Stay here', 60, false);
    },
  });
}

// ---------------------------------------------------------------- Routing
const safeDecode = s => { try { return decodeURIComponent(s); } catch { return s; } };
let mediaAuth = null;
async function route() {
  const epoch = ++routeEpoch;
  watchEpoch++;
  if (switching) return;
  if (!store.token) {
    if (pageTeardown) { pageTeardown(); pageTeardown = null; }
    reader.module?.closeIfOpen();
    comicModule?.closeIfOpen();
    videoModule?.closeIfOpen();
    player.close(false);
    revokeBlobUrls();
    document.body.classList.remove('reading', 'theater-browse', 'theater-detail', 'settings-browse', 'library-browse');
    clearUserCaches();
    drawComicsTab(); drawVideoSwitch(false); return signIn();
  }
  // The browser can expire its HttpOnly cookie independently of localStorage.
  // Refresh once per page load and session, before any media elements render.
  const token = store.token;
  if (mediaAuth?.token !== token) {
    mediaAuth = { token, ready: api('/api/me/cookie', { method: 'POST', cache: 'no-store' }) };
  }
  const pending = mediaAuth;
  try { await pending.ready; }
  catch { if (mediaAuth === pending) mediaAuth = null; }
  if (!store.token || store.token !== token || epoch !== routeEpoch) return;
  $('#top').hidden = false;
  drawWho();
  if (!store.user || !appearanceSynced) {
    const reqEpoch = authEpoch;
    appearanceSynced = true;
    api('/api/me').then(m => {
      if (reqEpoch !== authEpoch) return;
      store.user = m.user;
      drawWho();
      if (m.appearance) applyServerAppearance(m.appearance);
    }).catch(() => { if (reqEpoch === authEpoch) appearanceSynced = false; });
  }
  closeWhoMenu(); closeCardMenu();
  comicsList().catch(x => console.warn('The comics list could not be loaded; the Comics tab stays as it was', x));
  podcastsList().catch(() => {});
  const rawHash = location.hash || '#/shelf';
  libraryNavigation.begin(rawHash, authEpoch, navStack);
  if (navStack.length >= 2 && navStack[navStack.length - 2] === rawHash) navStack.pop();
  else if (navStack[navStack.length - 1] !== rawHash) {
    if (['#/watch/play/', '#/podcast-listen/', '#/comic/'].some(prefix =>
        navStack.at(-1)?.startsWith(prefix) && rawHash.startsWith(prefix))) {
      navStack[navStack.length - 1] = rawHash;
    } else navStack.push(rawHash);
  }
  const parts = location.hash.replace(/^#\/?/, '').split('/').map(safeDecode);
  const inWatch = parts[0] === 'watch';
  const isSettingsRoute = inWatch && ['settings', 'profile', 'manage', 'household', 'admin', 'switch'].includes(parts[1] || '');
  if (!isSettingsRoute) {
    settingsOrigin = inWatch ? 'watch' : 'library';
    try { sessionStorage.setItem('unison.settingsOrigin', settingsOrigin); } catch {}
  }
  if (!inWatch && parts[0] !== 'account') {
    const wEpoch = watchEpoch;
    const reqEpoch = authEpoch;
    videoStatus().then(async st => {
      if (st.backend !== 'preview' || activeHousehold || wEpoch !== watchEpoch || reqEpoch !== authEpoch) return;
      const h = await api('/api/household');
      if (wEpoch !== watchEpoch || reqEpoch !== authEpoch) return;
      activeHousehold = h;
      drawWho();
    }).catch(() => {});
  }
  drawVideoSwitch(inWatch);
  document.body.classList.toggle('library-browse', !inWatch && !['read', 'comic'].includes(parts[0]));
  document.body.classList.toggle('reading', parts[0] === 'read' || parts[0] === 'comic' || (inWatch && parts[1] === 'play'));
  if (parts[0] !== 'read' && parts[0] !== 'comic' && !inWatch) announceArrivals();
  if (parts[0] !== 'comic' && comicModule) comicModule.closeIfOpen();
  if (!inWatch && videoModule) videoModule.closeIfOpen();
  if (parts[0] !== 'read' && reader.module) reader.module.closeIfOpen();
  if (pageTeardown) { pageTeardown(); pageTeardown = null; }
  // Keep the same header and palette during async imports between browse tabs.
  const tab = parts[1] || '';
  document.body.classList.toggle('theater-browse', inWatch && cache.video?.backend === 'preview' &&
    (['', 'list', 'movies', 'tv', 'search'].includes(tab) || (cache.video.acquisition && ['discover', 'requests'].includes(tab))));
  document.body.classList.toggle('theater-detail', inWatch && cache.video?.backend === 'preview' && tab === 'item');
  document.body.classList.toggle('settings-browse', isSettingsRoute && tab !== 'switch');
  try {
    switch (parts[0]) {
      case 'watch': return await openWatch(parts);
      case 'ebooks': case 'audiobooks': return await sectionRoute(parts[0], parts.slice(1));
      case 'comics': return parts[1] === 'series' && parts[2] ? await comicSeriesPage(parts[2], parts[3] === 'shelf' || parts[3] === 'finished' ? parts[3] : '') : await comicsView(parts[1] === 'publishers' || parts[1] === 'unread' ? parts[1] : '');
      case 'comic': return await openComic(parts[1], parts[2]);
      case 'search': return await searchView(parts[1] || '');
      case 'journal': return location.replace('#/lists');
      // Addresses from before the sections.
      case 'books': return location.replace('#/ebooks');
      case 'authors': return location.replace('#/ebooks/authors');
      case 'narrators': return location.replace('#/audiobooks/narrators');
      case 'narrator': return location.replace(secHref('audiobooks', 'narrator', parts[1] || ''));
      case 'series': return parts[1] ? await legacyDetail('series', parts[1]) : location.replace('#/ebooks/series');
      case 'author': return parts[1] ? await legacyDetail('author', parts[1]) : location.replace('#/ebooks/authors');
      case 'book': return parts[2] === 'edit' ? await metaView(parts[1]) : await bookPage(parts[1]);
      case 'lists': return parts[1] ? await listPage(parts[1]) : await listsView();
      case 'wanted': return parts[1] === 'found' ? await foundPage(+parts[2]) : await wantedView(parts[1] === 'ask' ? parts[2] : '');
      case 'listen': return await listenView(parts[1], parts[2] === 'play');
      case 'podcast-listen': return await podcastListenView(parts[1], parts[2] === 'play');
      case 'read': return await openReader(parts[1], parts[2]);
      case 'highlights': return await highlightsView();
      case 'stats': return parts[1] === 'year' ? await yearView(parts[2]) : await statsView();
      case 'account':
        if ((await videoStatus()).backend === 'preview') {
          const h = await api('/api/household').catch(() => null);
          if (h?.activeId) return location.replace('#/watch/settings/account');
          activeHousehold = h;
        }
        return await accountView();
      case 'admin':
        if (parts[1] === 'pairing') return await pairingView();
        if ((await videoStatus()).backend === 'preview') return location.replace('#/watch/settings/users');
        return await adminView();
      default: return await shelfView();
    }
  } catch (x) {
    if (epoch !== routeEpoch) return;
    if (x?.status === 403 && /choose a user first/i.test(x.message || '')) {
      location.replace('#/watch/switch');
      return;
    }
    show(el('p', { class: 'err' }, x.message));
  }
}
window.addEventListener('hashchange', route);
$('#searchForm').onsubmit = e => { e.preventDefault(); const q = $('#search').value.trim(); const inWatch = location.hash.startsWith('#/watch'); location.hash = inWatch ? (q ? `#/watch/search/${encodeURIComponent(q)}` : '#/watch') : (q ? `#/search/${encodeURIComponent(q)}` : `#/${lastSection}`); };
route();
})();
