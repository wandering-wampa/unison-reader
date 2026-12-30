/* Unison web client: the comic reader. Loaded when an issue is opened. One page or a two-page spread on a dark stage,
   turned by the edges, the keys or the scrubber. The page changes only by the reader's own action: a newer place from
   another device is asked about, never taken. The place is saved after a turn; the issue is read at its last page. */
import { stops as sceneStops, step, arrive, nearest, fit, findStop, TURN } from '/comic-panels.js?v=1';
let current = null;
let openSeq = 0;
export function closeIfOpen(skipSave = false) { openSeq++; if (current) { current.teardown(skipSave); current = null; } }
const panelCache = new Map(); // issue id -> the last complete answer about its panels, kept in memory for the next opening
const PAN_MS = 220, PAN_WAIT = 300, PAN_EASE = 'cubic-bezier(.2, .8, .2, 1)', PAN_RETRY = [1000, 1000, 1000, 2000, 3000, 5000];

const lsGet = k => { try { return localStorage.getItem(k); } catch { return null; } };
const lsSet = (k, v) => { try { localStorage.setItem(k, v); } catch {} };
const ICONS = {
  back: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15 5l-7 7 7 7"/></svg>',
  more: '<svg width="20" height="20" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="12" cy="5" r="1.6"/><circle cx="12" cy="12" r="1.6"/><circle cx="12" cy="19" r="1.6"/></svg>',
};

export async function open(ctx) {
  const { el, api, id, sessions } = ctx;
  const seq = ++openSeq;
  const openedToken = ctx.token ? ctx.token() : '';
  const d = await api(`/api/comics/issues/${id}`);
  if (seq !== openSeq || (ctx.isCurrent && !ctx.isCurrent())) return;
  closeIfOpen(); // after the fetch: going to the next issue keeps the old reader up until the new one's data is here, so the site header does not flash
  openSeq = seq;
  const n = d.issue.pages;
  const lab = ctx.issueNo(d.issue), issueName = ctx.issueText(d.issue);
  const longName = `${d.seriesName}${lab ? ' ' + lab : ''}`;
  const leave = () => {
    const series = `#/comics/series/${d.series}`;
    if (ctx.goBack) ctx.goBack(series);
    else location.hash = series;
  };
  const root = el('div', { class: 'cr' });
  document.querySelector('#view').replaceChildren(root);
  document.body.classList.add('reading');
  if (d.issue.status !== 'ready' || !(n > 0)) {
    root.append(el('div', { class: 'cr-end' }, el('h2', {}, issueName), el('p', {}, 'Cannot be read'), el('a', { class: 'cr-btn', href: `#/comics/series/${d.series}` }, `Back to ${d.seriesName}`)));
    current = { teardown() { document.body.classList.remove('reading'); } };
    return;
  }

  const who = ctx.user || '';
  const modeKey = `unison.comic.panels.${who}`, stopKey = `unison.comic.stop.${who}.${id}`;
  const S = {
    mode: lsGet(modeKey) !== '0', pv: null, scene: { pages: [0], stops: [] }, els: [], pan: null, panTry: 0, panDue: false, panBusy: false, placePage: d.position?.page ?? null, clickT: 0, animT: 0, first: null,
    dir: d.direction === 'rtl' ? 'rtl' : 'ltr', fit: lsGet('unison.comic.fit') === 'width' ? 'width' : 'height', spreadPref: lsGet('unison.comic.spread'),
    anchor: 0, pages: [0], painted: -1, token: 0, loads: new Map(), base: d.position?.updated || 0, want: null, saving: false, again: false, asking: false, dismissed: null,
    high: -1, end: false, menu: false, dead: false, nextLabel: '', dlg: null, lastTwo: null,
  };
  const spreadOffered = () => innerWidth >= 700;
  const twoOn = () => spreadOffered() && (S.spreadPref ? S.spreadPref === 'two' : innerWidth >= 1000 && innerWidth > innerHeight);
  const pageUrl = p => `/api/comics/issues/${id}/pages/${p}`;

  // ---- Chrome
  const group = (label, opts, get, set) => {
    const g = el('div', { class: 'cr-seg', role: 'group', 'aria-label': label });
    const btns = opts.map(([v, t]) => el('button', { type: 'button', 'aria-pressed': 'false', onclick: () => set(v) }, t));
    g.append(...btns); g.sync = () => btns.forEach((b, i) => b.setAttribute('aria-pressed', String(opts[i][0] === get())));
    return g;
  };
  const fitG = group('Fit', [['height', 'Fit height'], ['width', 'Fit width']], () => S.fit, v => { S.fit = v; lsSet('unison.comic.fit', v); syncOpts(); stage.scrollTop = 0; });
  const spreadG = group('Pages shown', [['one', 'One page'], ['two', 'Two pages']], () => (twoOn() ? 'two' : 'one'), v => { S.spreadPref = v; lsSet('unison.comic.spread', v); syncOpts(); repaint(); });
  const dirG = group('Reading direction', [['ltr', 'Left to right'], ['rtl', 'Right to left']], () => S.dir, v => setDir(v));
  const panBtn = el('button', { type: 'button', 'aria-pressed': 'false', onclick: () => setMode(!S.mode) }, 'Panel by panel');
  const panG = el('div', { class: 'cr-seg', role: 'group', 'aria-label': 'Panels', hidden: '' }, panBtn);
  const opts = el('div', { class: 'cr-opts', id: 'crOpts' }, fitG, spreadG, dirG, panG);
  const more = el('button', { type: 'button', class: 'cr-ic cr-more', 'aria-label': 'Reading options', 'aria-haspopup': 'true', 'aria-expanded': 'false', 'aria-controls': 'crOpts', html: ICONS.more, onclick: () => toggleMenu() });
  const backBtn = el('button', { type: 'button', class: 'cr-ic', 'aria-label': `Back to ${d.seriesName}`, title: `Back to ${d.seriesName}`, html: ICONS.back, onclick: leave });
  const top = el('div', { class: 'cr-bar cr-top' }, backBtn, el('div', { class: 'cr-t' }, el('b', {}, d.seriesName), el('span', {}, issueName)), opts, more);
  const range = el('input', { type: 'range', min: '1', max: String(n), step: '1', value: '1', 'aria-label': 'Page' });
  if (n < 2) range.disabled = true;
  const pos = el('span', { class: 'cr-pos' }, `1 / ${n}`);
  const bottom = el('div', { class: 'cr-bar cr-bottom' }, range, pos);
  const pagesBox = el('div', { class: 'cr-pages' });
  const hole = el('i'), dim = el('div', { class: 'cr-dim', 'aria-hidden': 'true' }, hole); // the stage colour at 85 percent over everything but the stop; it lives in the pages box, so it moves with it
  const loader = el('div', { class: 'cr-load', hidden: '', role: 'status' }, 'Loading');
  const endPanel = el('div', { class: 'cr-end', hidden: '', role: 'region', 'aria-label': 'End of the issue' });
  const stage = el('div', { class: 'cr-stage', tabindex: '-1' }, pagesBox, loader, endPanel);
  const sr = el('div', { class: 'cr-sr', 'aria-live': 'polite' });
  const note = el('div', { class: 'cr-note', hidden: '', role: 'status' });
  root.append(stage, top, bottom, sr, note);
  const say = text => { note.textContent = text; note.hidden = false; clearTimeout(say.t); say.t = setTimeout(() => { note.hidden = true; }, 3500); };

  function syncOpts() {
    fitG.sync(); spreadG.sync(); dirG.sync();
    spreadG.hidden = !spreadOffered();
    root.classList.toggle('fitw', S.fit === 'width' && !S.pv); root.classList.toggle('rtl', S.dir === 'rtl'); root.classList.toggle('pv', !!S.pv);
    fitG.querySelectorAll('button')[1].disabled = !!S.pv; // the stage must not scroll in panel view
    panG.hidden = !(S.pan && S.pan.enabled); panBtn.setAttribute('aria-pressed', String(S.mode));
    range.dir = S.dir;
  }
  function toggleMenu(on = !S.menu) {
    S.menu = on;
    root.classList.toggle('menu', on);
    more.setAttribute('aria-expanded', String(on));
    if (on) {
      poke();
      (opts.querySelector('button[aria-pressed="true"]:not(:disabled)') || opts.querySelector('button'))?.focus();
    }
  }
  async function setDir(v) {
    if (v === S.dir) return;
    const old = S.dir; S.dir = v; syncOpts(); restop();
    try { await api(`/api/comics/series/${d.series}/direction`, { method: 'PUT', body: { direction: v } }); }
    catch { S.dir = old; syncOpts(); restop(); say('Could not save the direction'); }
  }

  // The controls rest after three seconds without the mouse moving, and never while focus is inside them.
  const bars = [top, bottom];
  function poke() {
    root.classList.remove('quiet'); clearTimeout(S.hideT);
    S.hideT = setTimeout(() => { if (!bars.some(b => b.contains(document.activeElement))) { root.classList.add('quiet'); toggleMenu(false); } }, 3000);
  }
  function toggleCtl() {
    if (root.classList.contains('quiet')) return poke();
    clearTimeout(S.hideT); if (bars.some(b => b.contains(document.activeElement))) stage.focus({ preventScroll: true });
    toggleMenu(false); root.classList.add('quiet');
  }

  // ---- Pages
  // Each page is loaded once into an image; its size decides whether it can sit beside another.
  const loadPage = p => {
    let r = S.loads.get(p);
    if (!r) {
      r = new Promise(res => {
        const img = new Image(); img.alt = `Page ${p + 1}`; img.draggable = false; img.decoding = 'async';
        img.onload = () => res({ ok: true, img, wide: img.naturalWidth > img.naturalHeight });
        img.onerror = () => res({ ok: false, wide: false });
        img.src = pageUrl(p);
      });
      S.loads.set(p, r);
    }
    return r;
  };
  // The pages shown from an anchor: itself, or itself and the next. Page 0 and wide pages always stand alone.
  async function spreadAt(a) {
    if (!twoOn() || a === 0 || a + 1 >= n) return [a];
    if ((await loadPage(a)).wide) return [a];
    return (await loadPage(a + 1)).wide ? [a] : [a, a + 1];
  }
  // Going back from an anchor: two pages when they form a pair, else one.
  async function backAnchor(a) {
    if (twoOn() && a >= 2 && (await spreadAt(a - 2)).length === 2) return a - 2;
    return a - 1;
  }
  const failBox = p => el('div', { class: 'cr-fail', role: 'img', 'aria-label': `Page ${p + 1}` }, 'This page could not be read');
  const posText = sp => (sp.length > 1 ? `${sp[0] + 1}–${sp[1] + 1}` : String(sp[0] + 1)) + ` / ${n}`;

  async function paint(a, o = {}) {
    S.anchor = a; const tok = ++S.token; S.end = false; endPanel.hidden = true;
    clearTimeout(S.loadT); S.loadT = setTimeout(() => { if (tok === S.token) loader.hidden = false; }, 250);
    const sp = await spreadAt(a);
    const recs = await Promise.all(sp.map(loadPage));
    // Opening in panel view on a remembered stop waits (at most 1.2 s, while the pictures load anyway) for the first answer about the panels: a reload would otherwise land on the whole page.
    if (o.initial && S.mode && S.first) await Promise.race([S.first, new Promise(r => setTimeout(r, 1200))]);
    if (tok !== S.token || S.dead) return;
    clearTimeout(S.loadT); loader.hidden = true;
    recs.forEach((r, i) => { if (!r.ok) S.loads.delete(sp[i]); }); // a failed page is asked for again when it is shown again
    S.pages = sp; S.painted = a; S.lastTwo = twoOn();
    pagesBox.className = 'cr-pages' + (sp.length > 1 ? ' two' : '');
    S.els = sp.map((p, i) => recs[i].ok ? recs[i].img : failBox(p));
    pagesBox.replaceChildren(...S.els, dim);
    // The stops are fixed now, from what is known now: later answers about the panels are used by the next scene, never by this one.
    const was = o.keep && S.pv ? S.scene.stops[S.pv.at] : null; // a resize or a change between one and two pages keeps the stop, or the whole page
    S.scene = { pages: sp, stops: sceneStops(sp, S.dir === 'rtl', p => S.pan?.by.get(p)) };
    const mem = was || (o.initial ? loadStop() : null);
    const at = arrive(S.scene.stops, o.keep ? !!was : S.mode, o.dir ?? 1, mem);
    S.pv = at >= 0 ? { at } : null;
    syncOpts(); stage.scrollTop = 0; drawView(false); if (S.pv) rememberStop();
    range.value = String(o.shown ?? a + 1); pos.textContent = posText(sp); announce();
    history.replaceState(null, '', `#/comic/${id}/${a + 1}`);
    // The next two pages are fetched ahead; pages far from here are let go.
    const last = sp[sp.length - 1];
    for (const p of [last + 1, last + 2]) if (p < n) loadPage(p);
    for (const p of [...S.loads.keys()]) if (p < a - 4 || p > last + 4) S.loads.delete(p);
    if (o.user) {
      touchSession();
      const fresh = sp.filter(p => p > S.high).length; if (o.forward && fresh && mine()) sessions.count('pages', fresh);
      queueSave(target());
    }
    if (!o.user || o.forward) S.high = Math.max(S.high, last);
  }
  // A resize or a change between one and two pages: the scene is built again around the same stop (its page becomes the anchor when the new scene would not show it).
  function repaint() {
    const st = S.pv ? S.scene.stops[S.pv.at] : null;
    const a = st && st.page !== S.anchor && !(twoOn() && st.page === S.anchor + 1) ? st.page : S.anchor;
    return paint(a, { keep: true });
  }
  // The page that is saved: the anchor, or the last page when the spread includes it (that marks the issue read).
  const target = () => (S.pages.includes(n - 1) ? n - 1 : S.anchor);

  async function turn(dir) {
    if (S.end) { if (dir < 0) { endPanel.hidden = true; S.end = false; stage.focus({ preventScroll: true }); } return; }
    if (dir > 0) {
      const last = (S.painted === S.anchor ? S.pages : [S.anchor]).at(-1);
      if (last >= n - 1) return showEnd();
      return paint(last + 1, { user: true, forward: true });
    }
    if (S.anchor <= 0) return;
    return paint(await backAnchor(S.anchor), { user: true, dir: -1 });
  }
  // A step by the reader: inside a scene in panel view it moves to the next or previous stop, else the page turns.
  function go(dir) {
    if (S.pv && !S.end) { const k = step(S.scene.stops.length, S.pv.at, dir); if (k !== TURN) return moveTo(k); }
    return turn(dir);
  }
  // A jump lands on the default pairing: with two pages on, an even page that pairs with the one before it is shown as the second of that pair. The anchor is what is saved and reopened, and an odd anchor is never moved, so the same spread comes back.
  async function snap(a) { a = Math.max(0, Math.min(n - 1, a)); return twoOn() && a >= 2 && a % 2 === 0 && (await spreadAt(a - 1)).length === 2 ? a - 1 : a; }
  const jump = async a => { const t = await snap(a); return paint(t, { user: true, forward: t > S.anchor, shown: Math.max(1, Math.min(n, a + 1)) }); }; // the scrubber stays where it was put, so stepping it by key still advances

  function showEnd() {
    S.end = true; touchSession(); queueSave(n - 1);
    const next = d.next;
    const nextBtn = next ? el('a', { class: 'cr-btn primary', href: `#/comic/${next}`, onclick: e => {
      if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey) { e.preventDefault(); location.replace(`#/comic/${next}`); }
    } }, `Next: ${S.nextLabel || 'next issue'}`) : null;
    endPanel.replaceChildren(el('h2', {}, issueName), ...(nextBtn ? [nextBtn] : []), el('a', { class: 'cr-btn', href: `#/comics/series/${d.series}` }, `Back to ${d.seriesName}`));
    endPanel.hidden = false; sr.textContent = 'End of the issue';
    (nextBtn || endPanel.querySelector('a')).focus();
  }
  if (d.next) api(`/api/comics/issues/${d.next}`).then(x => { S.nextLabel = ctx.issueText(x.issue); const b = endPanel.querySelector('.primary'); if (b) b.textContent = `Next: ${S.nextLabel || 'next issue'}`; }).catch(() => {});

  // ---- Panel by panel: one stop of the scene fitted to the stage, the rest dimmed. Entered and left only by the reader's own actions;
  // answers about the panels that arrive later change nothing on screen.
  const reduced = matchMedia('(prefers-reduced-motion: reduce)');
  // The picture inside a page's element, in the pixels of the whole-page layout (the pages box is at the stage's corner).
  function pictureBox(x) {
    const bx = x.offsetLeft, by = x.offsetTop, bw = x.offsetWidth, bh = x.offsetHeight;
    if (x.tagName !== 'IMG' || !x.naturalWidth) return { x: bx, y: by, w: bw, h: bh };
    const k = Math.min(bw / x.naturalWidth, bh / x.naturalHeight), w = x.naturalWidth * k, h = x.naturalHeight * k;
    return { x: bx + (bw - w) / 2, y: by + (bh - h) / 2, w, h };
  }
  function stopRect(st) {
    const i = S.pages.indexOf(st.page), b = i >= 0 && S.els[i] ? pictureBox(S.els[i]) : { x: 0, y: 0, w: stage.clientWidth, h: stage.clientHeight };
    const [x, y, w, h] = st.rect;
    return { x: b.x + x * b.w, y: b.y + y * b.h, w: Math.max(w * b.w, 1), h: Math.max(h * b.h, 1) };
  }
  const setTrans = on => {
    const t = p => `${p} ${PAN_MS}ms ${PAN_EASE}`;
    pagesBox.style.transition = on ? t('transform') : 'none'; dim.style.transition = on ? t('opacity') : 'none';
    hole.style.transition = on ? ['left', 'top', 'width', 'height'].map(t).join(', ') : 'none';
  };
  // A step made during a move finishes it at once.
  function finishAnim() { if (!S.animT) return; clearTimeout(S.animT); S.animT = 0; setTrans(false); void pagesBox.offsetWidth; }
  function drawView(animate) {
    finishAnim();
    const anim = animate && !reduced.matches;
    if (!S.pv) {
      setTrans(anim); pagesBox.style.transform = ''; dim.classList.remove('on');
    } else {
      const r = stopRect(S.scene.stops[S.pv.at]), f = fit(r, { w: stage.clientWidth, h: stage.clientHeight });
      const place = () => { hole.style.left = r.x + 'px'; hole.style.top = r.y + 'px'; hole.style.width = r.w + 'px'; hole.style.height = r.h + 'px'; };
      const entering = !dim.classList.contains('on');
      setTrans(false);
      if (entering) { place(); void dim.offsetWidth; }
      setTrans(anim);
      if (!entering) place();
      dim.classList.add('on');
      pagesBox.style.transform = `translate(${f.tx}px, ${f.ty}px) scale(${f.scale})`;
    }
    if (anim) S.animT = setTimeout(() => { S.animT = 0; }, PAN_MS + 30);
  }
  const rememberStop = () => { const s = S.scene.stops[S.pv.at]; lsSet(stopKey, `${s.page}:${s.index}`); };
  function loadStop() { const m = /^(\d+):(-?\d+)$/.exec(lsGet(stopKey) || ''); return m ? { page: Number(m[1]), index: Number(m[2]) } : null; }
  function announce() {
    const sp = S.pages, p = sp.length > 1 ? `Pages ${sp[0] + 1}–${sp[1] + 1}` : `Page ${sp[0] + 1}`;
    sr.textContent = S.pv ? `${p} of ${n}, panel ${S.pv.at + 1} of ${S.scene.stops.length}` : `${p} of ${n}`;
  }
  const refreshStops = () => { S.scene.stops = sceneStops(S.pages, S.dir === 'rtl', p => S.pan?.by.get(p)); };
  function moveTo(k) {
    S.pv.at = k; drawView(true); rememberStop(); announce(); touchSession();
    if (S.placePage !== target()) queueSave(target()); // the place is saved only when this device's place is not already this page
  }
  function enterAt(k) {
    const wide = S.fit === 'width';
    S.pv = { at: k }; syncOpts(); if (wide) stage.scrollTop = 0;
    drawView(!wide); rememberStop(); announce(); touchSession();
  }
  function leavePanel() { S.pv = null; syncOpts(); drawView(S.fit !== 'width'); announce(); }
  function setMode(on) {
    S.mode = on; lsSet(modeKey, on ? '1' : '0');
    if (on && !S.pv && !S.end) { refreshStops(); if (S.scene.stops.length) enterAt(arrive(S.scene.stops, true, 1, null)); }
    else if (!on && S.pv) leavePanel();
    syncOpts();
  }
  // The reading direction changed: the same rectangle stays on screen, in the new order.
  function restop() {
    if (!S.pv) return;
    const cur = S.scene.stops[S.pv.at]; refreshStops();
    const i = arrive(S.scene.stops, true, 1, cur);
    if (i < 0) return leavePanel();
    S.pv.at = i; drawView(true); announce();
  }
  // The stop under a double click: the page the point is on (else the nearest), then the rectangle that holds it (else the nearest).
  function stopAt(e) {
    const r = stage.getBoundingClientRect(), px = e.clientX - r.left, py = e.clientY - r.top + stage.scrollTop;
    let best = 0, bd = Infinity, bb = null;
    S.els.forEach((x, i) => {
      const b = pictureBox(x), dd = Math.hypot(Math.max(b.x - px, 0, px - b.x - b.w), Math.max(b.y - py, 0, py - b.y - b.h));
      if (dd < bd) { bd = dd; best = i; bb = b; }
    });
    const c = v => Math.max(0, Math.min(1, v));
    return nearest(S.scene.stops, S.pages[best], c((px - bb.x) / bb.w), c((py - bb.y) / bb.h));
  }

  // What the server knows about the panels: asked once as the issue opens (the first picture does not wait for it), again
  // after 1, 1, 1, 2, 3, 5 seconds and then every 10 while it is not complete, with `from` the page on screen; paused while the tab is hidden.
  function takePanels(r) {
    if (S.dead || !r) return;
    S.pan = r.enabled === false ? { enabled: false } : { enabled: true, by: new Map((r.pages || []).map(x => [x.page, x])) };
    if (r.enabled !== false && r.complete) panelCache.set(id, r);
    syncOpts();
  }
  async function askPanels(from) {
    if (S.dead || S.panBusy) return;
    S.panBusy = true; let more = true;
    try { const r = await api(`/api/comics/issues/${id}/panels?from=${from}`); if (S.dead) return; takePanels(r); more = r.enabled !== false && !r.complete; }
    catch (e) { if (S.dead) return; if (e.status === 404 || e.status === 401) more = false; }
    finally { S.panBusy = false; }
    if (more) S.panT = setTimeout(() => { S.panT = 0; if (document.visibilityState === 'visible') askPanels(S.anchor); else S.panDue = true; }, PAN_RETRY[S.panTry++] ?? 10000);
  }
  { const c = panelCache.get(id); if (c) takePanels(c); } // a complete answer from an earlier opening is used at once; the request below checks it

  // ---- The place
  function queueSave(page) { S.want = page; clearTimeout(S.saveT); S.saveT = setTimeout(() => flush(), 1000); }
  async function flush(keepalive) {
    if (S.want === null) return;
    if (ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return;
    const page = S.want, path = `/api/comics/issues/${id}/position?base=${S.base}`;
    // As the page goes away: a request the browser finishes by itself. Kept wanted, so a failed one is tried again.
    if (keepalive) { ctx.send(path, { method: 'PUT', body: JSON.stringify({ page }) }, openedToken); return; }
    if (S.saving) { S.again = true; return; }
    S.saving = true;
    try { const r = await api(path, { method: 'PUT', body: { page } }); S.base = r.updated; S.placePage = page; if (S.want === page) S.want = null; }
    catch (e) { if (e.status === 409 && e.body && typeof e.body.updated === 'number') await resolveRemote(e.body); /* other failures: still wanted, tried at the next turn or when the tab returns */ }
    finally { S.saving = false; }
    if (S.again && !S.dead) { S.again = false; flush(); }
  }
  // A newer place from another device. The page shown never moves by itself: the same page is taken quietly, any other is asked about.
  async function resolveRemote(r) {
    if (S.dead || !r || r.updated <= S.base) return;
    if (S.pages.includes(r.page)) { S.base = r.updated; S.placePage = r.page; if (S.want === r.page) S.want = null; if (S.want !== null) queueSave(S.want); return; }
    if (S.dismissed === r.updated || S.asking) return;
    S.asking = true;
    try {
      const c = await askPlaces(r);
      if (S.dead) return;
      if (c === 'there') { S.base = r.updated; S.placePage = r.page; S.want = null; clearTimeout(S.saveT); await paint(await snap(r.page)); }
      else if (c === 'here') { S.base = r.updated; S.placePage = r.page; S.want = target(); flush(); }
      else { S.dismissed = r.updated; say('Your place here is not being saved'); } // like the books: not asked again for this newer place until the issue is reopened
    } finally { S.asking = false; }
  }
  function askPlaces(r) {
    return new Promise(resolve => {
      const dlg = el('dialog', { class: 'ask' });
      const done = v => { S.dlg = null; dlg.close(); dlg.remove(); resolve(v); };
      dlg.append(el('h2', {}, `Two places in ${longName}`),
        el('p', {}, `${r.by || 'Another device'} left it at page ${r.page + 1}, ${ctx.ago(r.updated)}.`),
        el('p', {}, `This browser is at page ${S.anchor + 1}.`),
        el('div', { class: 'acts' }, el('button', { class: 'ghost', onclick: () => done('here') }, 'Stay here'), el('button', { class: 'primary', onclick: () => done('there') }, 'Go there')));
      dlg.addEventListener('cancel', e => { e.preventDefault(); done('later'); });
      S.dlg = { done };
      document.body.append(dlg); dlg.showModal();
    });
  }
  async function checkRemote() {
    if (S.dead || S.asking || document.visibilityState !== 'visible') return;
    const r = await api(`/api/comics/issues/${id}/position`).catch(() => null);
    if (r) await resolveRemote(r);
  }

  // ---- Reading time: counted while pages are turned, not while a tab sits open.
  const work = 'comic:' + id;
  // The one open session is shared with the audio player: a comic never ends a listening session, and starts its own again at the next turn after the audio pauses.
  const mine = () => sessions.open?.work === work;
  function touchSession() {
    const o = sessions.open;
    if (!o || (o.work !== work && o.kind !== 'listen')) sessions.start(work, 'read');
    clearTimeout(S.idleT); S.idleT = setTimeout(endSession, 300000);
  }
  function endSession() { clearTimeout(S.idleT); if (mine()) sessions.end(); }

  // ---- Input
  stage.addEventListener('click', e => {
    if (e.target.closest('.cr-end')) return;
    // A double click is read here, not from the browser's dblclick (its window is about 500 ms, too long for paging by clicks): a second
    // click within 300 ms and 24 px of a first one that has not acted yet (a controls toggle, or an edge click still waiting).
    // A click that turned a page or stepped is never the first of two.
    const r = stage.getBoundingClientRect(), x = (e.clientX - r.left) / r.width, mid = x >= 1 / 3 && x <= 2 / 3;
    const dir = (x > .5 ? 1 : -1) * (S.dir === 'rtl' ? -1 : 1);
    const lc = S.lastClick; S.lastClick = null;
    const twin = lc && e.timeStamp - lc.t <= PAN_WAIT && Math.hypot(e.clientX - lc.x, e.clientY - lc.y) <= 24;
    clearTimeout(S.clickT); S.clickT = 0;
    if (twin) {
      if (mid) toggleCtl(); // the first click toggled the controls: the second puts them back
      if (S.pv) { if (mid) setMode(false); else go(dir); return; }
      const k = !S.end && S.painted >= 0 && S.pan?.enabled ? (refreshStops(), stopAt(e)) : -1; // the reader's own double click reads the newest data
      if (k < 0) { if (!mid) go(lc.dir); return; }
      S.mode = true; lsSet(modeKey, '1'); enterAt(k); syncOpts();
      return;
    }
    if (mid) { S.lastClick = { t: e.timeStamp, x: e.clientX, y: e.clientY, dir }; toggleCtl(); return; }
    // Whole view on a scene that has stops: an edge click waits for a possible second click, which would enter panel view. Everywhere else it acts at once.
    if (!S.pv && !S.end && S.scene.stops.length) {
      S.lastClick = { t: e.timeStamp, x: e.clientX, y: e.clientY, dir };
      S.clickT = setTimeout(() => { S.clickT = 0; S.lastClick = null; go(dir); }, PAN_WAIT);
    } else go(dir);
  });
  root.addEventListener('pointermove', e => { if (e.pointerType === 'mouse') poke(); });
  range.addEventListener('input', () => { pos.textContent = `${range.value} / ${n}`; });
  range.addEventListener('change', () => jump(Number(range.value) - 1));
  const NATIVE_RANGE = new Set(['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'PageUp', 'PageDown']);
  const onKey = e => {
    if (e.ctrlKey || e.metaKey || e.altKey || document.querySelector('dialog[open]')) return;
    const tag = e.target.tagName, interactive = tag === 'BUTTON' || tag === 'A' || tag === 'SELECT';
    // Tab from the stage shows the controls first, then goes to the back button (Shift+Tab: the scrubber); inside the controls or the end panel the browser's own order applies.
    if (e.key === 'Tab') { poke(); if (!bars.some(b => b.contains(document.activeElement)) && !endPanel.contains(document.activeElement)) { e.preventDefault(); (e.shiftKey ? range : backBtn).focus(); } return; }
    if (e.key === 'Escape') { e.preventDefault(); if (S.menu) { toggleMenu(false); more.focus(); } else if (S.pv) setMode(false); else leave(); return; }
    const scope = S.menu ? opts : S.end && endPanel.contains(e.target) ? endPanel : null;
    if (scope && ['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(e.key)) {
      e.preventDefault();
      const choices = [...scope.querySelectorAll('button, a')].filter(n => !n.disabled && n.getClientRects().length);
      const dir = e.key === 'ArrowLeft' || e.key === 'ArrowUp' ? -1 : 1;
      const index = e.key === 'Home' ? 0 : e.key === 'End' ? choices.length - 1 :
        (choices.indexOf(e.target) + dir + choices.length) % choices.length;
      choices[index]?.focus();
      return;
    }
    if (e.target === range && NATIVE_RANGE.has(e.key)) return;
    const fwd = S.dir === 'rtl' ? 'ArrowLeft' : 'ArrowRight', back = S.dir === 'rtl' ? 'ArrowRight' : 'ArrowLeft';
    let act = null;
    if (e.key === fwd || e.key === 'PageDown') act = () => go(1);
    else if (e.key === back || e.key === 'PageUp') act = () => go(-1);
    else if (e.key === ' ' && !interactive) act = () => go(e.shiftKey ? -1 : 1);
    else if (e.key === 'Home') act = () => { if (S.end) { endPanel.hidden = true; S.end = false; } return paint(0, { user: true }); };
    else if (e.key === 'End') act = async () => paint(await backAnchor(n), { user: true, forward: true });
    if (act) { e.preventDefault(); act(); }
  };
  const onVis = () => {
    if (document.visibilityState === 'hidden') { flush(true); endSession(); }
    else { checkRemote().then(() => flush()); if (S.panDue) { S.panDue = false; askPanels(S.anchor); } }
  };
  const onHide = () => {
    if (ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return;
    flush(true);
  };
  const onOnline = () => flush();
  let rz = 0;
  const onResize = () => { clearTimeout(rz); rz = setTimeout(() => { syncOpts(); if (twoOn() !== S.lastTwo && S.painted >= 0) repaint(); else if (S.pv) drawView(false); }, 150); };
  document.addEventListener('keydown', onKey);
  document.addEventListener('visibilitychange', onVis);
  addEventListener('pagehide', onHide); addEventListener('online', onOnline); addEventListener('resize', onResize);

  current = {
    teardown(skipSave = false) {
      S.dead = true;
      for (const t of ['hideT', 'saveT', 'loadT', 'idleT', 'panT', 'clickT', 'animT']) clearTimeout(S[t]);
      clearTimeout(rz); clearTimeout(say.t);
      document.removeEventListener('keydown', onKey); document.removeEventListener('visibilitychange', onVis);
      removeEventListener('pagehide', onHide); removeEventListener('online', onOnline); removeEventListener('resize', onResize);
      if (!skipSave && S.want !== null && !ctx.isSuppressed?.() && (!ctx.token || ctx.token() === openedToken)) flush(true);
      S.dlg?.done('later');
      endSession(); S.loads.clear();
      document.body.classList.remove('reading'); root.remove();
    },
  };

  // ---- Start: the address's page, else the server's place (the first page for a finished issue). Nothing is saved by opening.
  const asked = /^\d+$/.test(ctx.at || '') ? Number(ctx.at) - 1 : null;
  const p = d.position || {};
  const start = await snap(asked ?? (p.done ? 0 : p.page || 0));
  if (S.dead || seq !== openSeq || (ctx.isCurrent && !ctx.isCurrent())) return;
  syncOpts(); poke(); touchSession();
  stage.focus({ preventScroll: true });
  S.first = askPanels(start);
  await paint(start, { initial: true });
}
