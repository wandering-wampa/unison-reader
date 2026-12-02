// Preview of the detected comic panels, for the local server only. It uses the web client's stored sign-in.
(function () {
  const token = localStorage.getItem('unison.token') || '';
  const $ = id => document.getElementById(id);
  const msg = t => { $('msg').textContent = t; };
  if (!token) { msg('Sign in on the web client of this server first, then reload this page.'); return; }
  const headers = { Authorization: 'Bearer ' + token, 'X-Device': 'dev-panels' };
  const get = async path => { const r = await fetch(path, { headers }); if (!r.ok) throw new Error(path + ' answered ' + r.status); return r.json(); };

  let answer = null, issue = '', timer = null, built = '';
  const urls = {};

  function option(sel, value, text) { const o = document.createElement('option'); o.value = value; o.textContent = text; sel.appendChild(o); }

  async function loadSeries() {
    const list = await get('/api/comics');
    if (!list.enabled) { msg('Comics are off on this server.'); return; }
    list.series.forEach(s => option($('series'), s.id, s.name + (s.year ? ' (' + s.year + ')' : '')));
    await loadIssues();
  }
  async function loadIssues() {
    const d = await get('/api/comics/series/' + $('series').value);
    $('issue').textContent = '';
    d.issues.filter(i => i.status === 'ready').forEach(i => option($('issue'), i.id, (i.grp ? i.grp + ' / ' : '') + (i.numberLabel ? '#' + i.numberLabel + ' ' : '') + (i.title || '') + ' (' + i.pages + ' p)'));
    await openIssue();
  }

  async function openIssue() {
    clearTimeout(timer);
    issue = $('issue').value;
    built = '';
    $('grid').textContent = '';
    if (issue) await refresh();
  }

  async function refresh() {
    const mine = issue;
    try { answer = await get('/api/comics/issues/' + mine + '/panels?from=0'); } catch (e) { msg(String(e.message)); return; }
    if (mine !== issue) return;
    draw();
    const done = answer.pages.filter(p => p.state !== 'pending').length;
    msg(answer.enabled ? (answer.complete ? 'All ' + answer.pages.length + ' pages done (version ' + answer.version + ').' : done + ' of ' + answer.pages.length + ' pages done, waiting.') : 'Panels are off on this server (UNISON_COMIC_PANELS=off).');
    if (!answer.complete && answer.enabled) timer = setTimeout(refresh, 1500);
  }

  async function image(img, n) {
    try {
      const r = await fetch('/api/comics/issues/' + issue + '/pages/' + n, { headers });
      if (!r.ok) return;
      img.src = URL.createObjectURL(await r.blob());
    } catch (e) { /* the card shows no picture */ }
  }

  function draw() {
    const grid = $('grid');
    if (built !== issue) {
      built = issue;
      grid.textContent = '';
      answer.pages.forEach(p => {
        const card = document.createElement('div'); card.className = 'card'; card.id = 'p' + p.page;
        const stage = document.createElement('div'); stage.className = 'stage';
        const img = document.createElement('img'); img.alt = 'page ' + (p.page + 1); stage.appendChild(img);
        stage.addEventListener('click', () => { card.classList.toggle('big'); stage.style.cursor = card.classList.contains('big') ? 'zoom-out' : 'zoom-in'; });
        const meta = document.createElement('div'); meta.className = 'meta';
        card.appendChild(stage); card.appendChild(meta); grid.appendChild(card);
        const watch = new IntersectionObserver(es => { if (es.some(e => e.isIntersecting)) { watch.disconnect(); image(img, p.page); } }, { rootMargin: '600px' });
        watch.observe(card);
      });
    }
    const rtl = $('dir').value === 'rtl';
    answer.pages.forEach(p => {
      const card = $('p' + p.page); if (!card) return;
      const stage = card.querySelector('.stage');
      stage.querySelectorAll('.box').forEach(b => b.remove());
      // Numbers follow the chosen order: rtl lists the indices of the panels in right-to-left order.
      const rank = new Array(p.panels.length);
      (rtl ? p.rtl : p.panels.map((_, i) => i)).forEach((idx, k) => { rank[idx] = k + 1; });
      p.panels.forEach((r, i) => {
        const b = document.createElement('div'); b.className = 'box';
        b.style.left = (r[0] * 100) + '%'; b.style.top = (r[1] * 100) + '%'; b.style.width = (r[2] * 100) + '%'; b.style.height = (r[3] * 100) + '%';
        const n = document.createElement('b'); n.textContent = String(rank[i]); b.appendChild(n); stage.appendChild(b);
      });
      card.querySelector('.meta').innerHTML = '';
      const line = document.createElement('span'); line.className = 'state-' + p.state;
      line.textContent = 'Page ' + (p.page + 1) + ': ' + p.state + ', ' + p.panels.length + ' panels, confidence ' + p.confidence.toFixed(2) + (p.width ? ', ' + p.width + 'x' + p.height : '');
      card.querySelector('.meta').appendChild(line);
      if (p.note) { const note = document.createElement('div'); note.textContent = p.note; card.querySelector('.meta').appendChild(note); }
    });
  }

  $('series').addEventListener('change', loadIssues);
  $('issue').addEventListener('change', openIssue);
  $('dir').addEventListener('change', () => { if (answer) draw(); });
  loadSeries().catch(e => msg(String(e.message)));
})();
