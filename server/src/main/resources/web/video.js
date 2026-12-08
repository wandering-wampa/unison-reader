// Unison Web Watch Mode & Cinema Player (lazy-loaded ES module).
// Strictly separated from Library mode; uses Unison's Reading Room / Night Room CSS tokens.

let activePlayer = null;
let hlsLoadPromise = null;

function ensureHls() {
  if (window.Hls) return Promise.resolve(window.Hls);
  if (!hlsLoadPromise) {
    hlsLoadPromise = new Promise((resolve, reject) => {
      const s = document.createElement('script');
      s.src = '/hls.min.js?v=1';
      s.onload = () => resolve(window.Hls);
      s.onerror = () => reject(new Error('Could not load HLS player'));
      document.head.appendChild(s);
    });
  }
  return hlsLoadPromise;
}

function fmtDur(ms) {
  const m = Math.round(Math.max(0, ms || 0) / 60000);
  if (m < 60) return `${m} min`;
  return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')} min`;
}

function fmtClock(ms) {
  const s = Math.max(0, Math.floor((ms || 0) / 1000));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${String(sec).padStart(2, '0')}` : `${String(m).padStart(2, '0')}:${String(sec).padStart(2, '0')}`;
}

function el(tag, attrs = {}, ...kids) {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') n.className = v;
    else if (k.startsWith('on') && typeof v === 'function') n.addEventListener(k.slice(2), v);
    else if (v === true) n.setAttribute(k, '');
    else n.setAttribute(k, String(v));
  }
  for (const k of kids.flat()) {
    if (k === null || k === undefined || k === false) continue;
    n.appendChild(typeof k === 'string' || typeof k === 'number' ? document.createTextNode(String(k)) : k);
  }
  return n;
}

function artImg(url, w, cls, altText = '') {
  if (!url) return el('div', { class: `${cls} v-empty` }, altText);
  const sep = url.includes('?') ? '&' : '?';
  return el('img', { class: cls, src: `${url}${sep}w=${w}`, alt: '', loading: 'lazy' });
}

function posterTitle(item) {
  return item.kind === 'episode' && item.showTitle ? item.showTitle : item.title;
}

function posterCaption(item) {
  if (item.kind === 'episode') return item.subtitle || item.title;
  return item.year > 0 ? String(item.year) : item.subtitle || '';
}

function posterCard(item, wide = false) {
  const wrap = el('a', { class: 'v-poster', href: `#/watch/item/${encodeURIComponent(item.id)}` });
  const frame = el('div', { class: 'v-poster-frame' }, artImg((wide ? item.still || item.backdrop : item.poster) || item.poster || item.backdrop || item.still, 360, 'v-poster-img', posterTitle(item)));
  if (item.badge) frame.appendChild(el('span', { class: 'v-badge' }, item.badge));
  if (item.watched) frame.appendChild(el('span', { class: 'v-check', title: 'Watched' }, '✓'));
  else if (item.percent > 0 && item.percent < 100) {
    frame.appendChild(el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${item.percent}%` })));
  }
  wrap.append(
    frame,
    el('div', { class: 'v-poster-title' }, posterTitle(item)),
    el('div', { class: 'v-poster-sub muted' }, posterCaption(item)),
  );
  return wrap;
}

function continueCard(card) {
  const isTv = card.kind === 'tv';
  const secHref = isTv && card.showId ? `#/watch/item/${encodeURIComponent(card.showId)}` : `#/watch/item/${encodeURIComponent(card.id)}`;
  const playHref = `#/watch/play/${encodeURIComponent(card.id)}?start=${card.positionMs || 0}`;
  return el('article', { class: 'v-ccard' },
    el('div', { class: 'v-ccard-top' },
      el('div', { class: 'v-ccard-thumb' }, artImg(card.artwork, 420, 'v-thumb-img', card.title)),
      el('div', { class: 'v-ccard-info' },
        el('div', { class: 'caption' }, isTv ? 'CONTINUE · TV' : 'CONTINUE · MOVIE'),
        el('h3', { class: 'v-ccard-title' }, card.title),
        card.subtitle ? el('div', { class: 'muted v-ccard-sub' }, card.subtitle) : null,
        el('div', { class: 'v-track' }, el('div', { class: 'v-track-fill', style: `width:${card.percent}%` })),
        el('div', { class: 'v-ccard-meta muted' },
          el('span', {}, `${fmtDur(card.remainingMs)} left`),
          el('span', {}, `${card.percent}%`),
        ),
      ),
    ),
    el('div', { class: 'v-ccard-actions' },
      el('a', { class: 'btn primary', href: playHref }, 'Resume'),
      el('a', { class: 'btn outline', href: secHref }, isTv ? 'Episodes' : 'Details'),
    ),
  );
}

export function closeIfOpen() {
  if (activePlayer) {
    activePlayer.close();
    activePlayer = null;
  }
}

export async function renderWatch(parts, ctx) {
  closeIfOpen();
  const sub = parts[1] || '';
  if (sub === 'play' && parts[2]) return await openPlayer(parts[2], ctx);
  if (sub === 'recent') return await recentView(ctx);
  if (sub === 'movies') return await catalogView('movie', 'Movies', ctx);
  if (sub === 'tv') return await catalogView('show', 'TV Shows', ctx);
  if (sub === 'collections') return await collectionsView(ctx);
  if (sub === 'collection' && parts[2]) return await collectionDetailView(parts[2], ctx);
  if (sub === 'item' && parts[2]) return await detailView(parts[2], ctx);
  if (sub === 'stats') return await statsView(ctx);
  if (sub === 'search') return await searchView(parts[2] || '', ctx);
  return await homeView(ctx);
}

async function homeView(ctx) {
  ctx.setWatchTab('watch');
  ctx.show(el('p', { class: 'muted' }, 'Loading Theater…'));
  const home = await ctx.api('/api/video/home');
  const box = el('div', { class: 'v-page v-home' });
  const cards = [home.continueMovie, home.continueTv].filter(Boolean).sort((a, b) => b.updated - a.updated);
  const recent = home.recentlyAdded || [];
  const style = document.documentElement.dataset.style || 'default';

  function section(title, href, label) {
    const group = el('section', { class: 'v-section' },
      el('div', { class: 'v-sec-head' }, el('h2', {}, title), href ? el('a', { class: 'good', href }, label) : null));
    box.appendChild(group);
    return group;
  }
  function shelf(group, items) {
    if (items.length) group.appendChild(el('div', { class: 'v-rail' }, items.map(item => posterCard(item, style === 'kinetic'))));
  }
  if (cards.length) {
    const group = section('Continue watching');
    const [first, second] = cards;
    const lead = feature(first.artwork, first.title, first.kind === 'tv' ? 'TV series' : 'Movie',
      [first.subtitle, fmtDur(first.remainingMs) + ' left'].filter(Boolean).join(' · '),
      '#/watch/play/' + encodeURIComponent(first.id) + '?start=' + first.positionMs, 'Resume', first.percent);
    lead.querySelector('.v-feature-actions').appendChild(el('a', {
      class: 'btn outline', href: '#/watch/item/' + encodeURIComponent(first.showId || first.id),
    }, first.kind === 'tv' ? 'Episodes' : 'Details'));
    group.appendChild(lead);
    if (second) group.appendChild(continueCard(second));
  }
  if (recent.length) {
    const group = section('Recently added', '#/watch/recent', 'See all ›');
    if (cards.length) shelf(group, recent);
    else {
      const [first, ...rest] = recent;
      group.appendChild(feature(first.still || first.backdrop || first.poster, posterTitle(first),
        first.kind === 'movie' ? 'Movie' : 'TV series', posterCaption(first),
        '#/watch/item/' + encodeURIComponent(first.id), 'Details'));
      shelf(group, rest);
    }
  } else if (!cards.length) {
    box.appendChild(el('section', { class: 'v-empty-home' }, el('h2', {}, 'Nothing in progress yet'),
      el('div', { class: 'v-ccard-actions' }, el('a', { class: 'btn primary', href: '#/watch/movies' }, 'Browse movies'),
        el('a', { class: 'btn outline', href: '#/watch/tv' }, 'TV shows'))));
  }
  for (const rail of home.rails || []) {
    if (rail.items?.length) shelf(section(rail.title, '#/watch/collection/' + encodeURIComponent(rail.id), 'Open ›'), rail.items);
  }
  box.appendChild(el('div', { class: 'v-home-foot' },
    el('a', { href: '#/watch/collections' }, el('b', {}, 'Collections'), el('span', {}, home.collectionCount + ' collections ›')),
    el('a', { href: '#/watch/stats' }, el('b', {}, 'This week'), el('span', {}, fmtDur(home.weekly?.watchMs) + ' watched ›'))));
  ctx.show(box);
}

function feature(art, title, kind, sub, href, label, percent) {
  return el('article', { class: 'v-feature' },
    artImg(art, 1200, 'v-feature-art', title),
    el('div', { class: 'v-feature-body' },
      el('span', { class: 'caption' }, kind), el('h3', {}, title), sub ? el('p', {}, sub) : null,
      percent == null ? null : el('div', { class: 'v-track' }, el('div', { class: 'v-track-fill', style: 'width:' + percent + '%' })),
      el('div', { class: 'v-feature-actions' }, el('a', { class: 'btn primary', href }, label))));
}

async function recentView(ctx) {
  ctx.setWatchTab('watch');
  ctx.show(el('p', { class: 'muted' }, 'Loading recently added titles…'));
  const home = await ctx.api('/api/video/home');
  ctx.show(el('section', { class: 'v-page' },
    el('a', { class: 'muted', href: '#/watch' }, '‹ Theater'), el('h1', {}, 'Recently added'),
    home.recentlyAdded?.length ? el('div', { class: 'v-grid' }, home.recentlyAdded.map(item => posterCard(item))) : el('p', {}, 'Nothing here yet.')));
}

const catalogState = { movie: { filter: 'all', query: '' }, show: { filter: 'all', query: '' } };

async function catalogView(kind, title, ctx) {
  ctx.setWatchTab(kind === 'movie' ? 'movies' : 'tv');
  const state = catalogState[kind];
  const count = el('span', { class: 'muted', 'aria-live': 'polite' });
  const grid = el('div', { class: 'v-grid' });
  const status = el('p', { class: 'muted', role: 'status' });
  const more = el('button', { class: 'btn outline', hidden: true }, 'Show more');
  const search = el('input', { type: 'search', value: state.query, placeholder: 'Search ' + title.toLowerCase(), 'aria-label': 'Search ' + title.toLowerCase() });
  const filters = el('select', { class: 'v-select', 'aria-label': 'Filters' },
    [['all', 'Filters: All'], ['unwatched', 'Unwatched'], ['recent', 'Recent']].map(([value, name]) => el('option', { value, selected: value === state.filter }, name)));
  const box = el('section', { class: 'v-page v-catalog' },
    el('div', { class: 'v-sec-head' }, el('h1', {}, title), count),
    el('div', { class: 'v-catalog-tools' }, search, filters), grid, status, more);
  ctx.show(box);
  let request = 0;
  let timer;
  async function load(offset = 0) {
    const ticket = ++request;
    more.hidden = true;
    status.hidden = false;
    status.textContent = 'Loading…';
    const params = new URLSearchParams({ q: state.query, sort: state.filter === 'recent' ? 'added' : 'title',
      limit: '180', offset: String(offset), unwatched: state.filter === 'unwatched' ? '1' : '0' });
    try {
      const page = await ctx.api('/api/video/' + (kind === 'movie' ? 'movies?' : 'shows?') + params);
      if (!box.isConnected || ticket !== request) return;
      if (!offset) grid.replaceChildren();
      grid.append(...page.items.map(item => posterCard(item)));
      count.textContent = page.total + (kind === 'movie' ? ' movies' : ' shows');
      const next = page.offset + page.limit;
      more.hidden = next >= page.total;
      more.textContent = 'Show more';
      more.onclick = () => load(next);
      status.textContent = grid.childElementCount ? '' : 'No matching titles.';
      status.hidden = !!grid.childElementCount;
    } catch {
      if (!box.isConnected || ticket !== request) return;
      status.textContent = 'Could not load titles.';
      more.hidden = false;
      more.textContent = 'Retry';
      more.onclick = () => load(offset);
    }
  }
  search.addEventListener('input', () => {
    state.query = search.value;
    request++;
    more.hidden = true;
    clearTimeout(timer);
    timer = setTimeout(() => { if (box.isConnected) load(); }, 250);
  });
  filters.addEventListener('change', () => { clearTimeout(timer); state.filter = filters.value; load(); });
  await load();
}

async function searchView(q, ctx) {
  ctx.setWatchTab('');
  const clean = q.trim();
  if (!clean) return await homeView(ctx);
  ctx.show(el('p', { class: 'muted' }, `Searching video for “${clean}”…`));
  const items = await ctx.api(`/api/video/search?q=${encodeURIComponent(clean)}`);
  ctx.show(el('div', { class: 'v-page' },
    el('div', { class: 'v-head' },
      el('h1', {}, `Search: ${clean}`),
      el('div', { class: 'muted' }, `${items.length} results`),
    ),
    items.length ? el('div', { class: 'v-grid' }, items.map(item => posterCard(item))) : el('p', { class: 'muted' }, 'No matching movies or shows.'),
  ));
}

async function collectionsView(ctx) {
  ctx.setWatchTab('collections');
  ctx.show(el('p', { class: 'muted' }, 'Loading collections…'));
  const cols = await ctx.api('/api/video/collections');
  ctx.show(el('div', { class: 'v-page' },
    el('div', { class: 'v-head' },
      el('h1', {}, 'Collections'),
      el('div', { class: 'muted' }, `${cols.length} collections`),
    ),
    cols.length
      ? el('div', { class: 'v-col-grid' }, cols.map(c =>
          el('a', { class: 'v-col-card', href: `#/watch/collection/${encodeURIComponent(c.id)}` },
            el('div', { class: 'v-col-art' }, artImg(c.backdrop || c.poster, 520, 'v-thumb-img', c.title)),
            el('div', { class: 'v-col-body' },
              el('h3', {}, c.title),
              el('div', { class: 'muted' }, `${c.count} titles`),
            ),
          ),
        ))
      : el('p', { class: 'muted' }, 'No collections found.'),
  ));
}

async function collectionDetailView(id, ctx) {
  ctx.setWatchTab('collections');
  ctx.show(el('p', { class: 'muted' }, 'Loading collection…'));
  const [d, prefs] = await Promise.all([
    ctx.api(`/api/video/collections/${encodeURIComponent(id)}`),
    ctx.api('/api/video/prefs').catch(() => ({ spoilerBlur: true, autoSkipIntro: false, autoNextEpisode: true, homeRows: [] })),
  ]);
  const rows = prefs.homeRows || [];
  let pinned = rows.includes(id);
  const pinBtn = el('button', {
    class: `v-chip ${pinned ? 'on' : ''}`,
    onclick: async () => {
      pinned = !pinned;
      prefs.homeRows = pinned ? [...new Set([...rows, id])].slice(0, 6) : rows.filter(x => x !== id);
      await ctx.api('/api/video/prefs', { method: 'PUT', body: prefs }).catch(() => {});
      pinBtn.classList.toggle('on', pinned);
      pinBtn.textContent = pinned ? 'Pinned to Theater' : 'Pin to Theater';
    },
  }, pinned ? 'Pinned to Theater' : 'Pin to Theater');

  ctx.show(el('div', { class: 'v-page' },
    el('a', { class: 'muted', href: '#/watch/collections' }, '‹ Collections'),
    el('div', { class: 'v-head' },
      el('h1', {}, d.collection.title),
      el('div', { class: 'muted' }, `${d.items.length} titles`),
    ),
    el('div', { class: 'v-chips' }, pinBtn),
    el('div', { class: 'v-grid' }, d.items.map(item => posterCard(item))),
  ));
}

async function statsView(ctx) {
  ctx.setWatchTab('watch');
  ctx.show(el('p', { class: 'muted' }, 'Loading Theater stats…'));
  const r = await ctx.api('/api/video/stats');
  ctx.show(el('div', { class: 'v-page' },
    el('a', { class: 'muted', href: '#/watch' }, '‹ Theater'),
    el('div', { class: 'v-head' },
      el('h1', {}, 'Theater Stats'),
      el('div', { class: 'muted' }, `${fmtDur(r.weekWatchMs)} this week`),
    ),
    el('section', { class: 'v-ccard' },
      el('div', { class: 'caption' }, 'ALL TIME'),
      el('h2', {}, fmtDur(r.totalWatchMs)),
      el('div', { class: 'muted' }, `${r.moviesFinished} movies · ${r.episodesFinished} episodes · ${r.activeDays} active days`),
    ),
    r.topTitles?.length ? el('section', { class: 'v-section' },
      el('span', { class: 'caption' }, 'MOST WATCHED'),
      el('div', { class: 'v-ep-list' }, r.topTitles.map(t =>
        el('a', { class: 'v-door', href: `#/watch/item/${encodeURIComponent(t.id)}` },
          el('div', {},
            el('div', { class: 'v-ep-title' }, t.title),
            el('div', { class: 'muted' }, t.kind === 'show' && t.episodes ? `${t.episodes} episodes` : 'Movie'),
          ),
          el('span', { class: 'good' }, fmtDur(t.watchMs)),
        ),
      )),
    ) : null,
  ));
}

const revealedEps = new Set();

async function detailView(id, ctx) {
  ctx.setWatchTab('');
  ctx.show(el('p', { class: 'muted' }, 'Loading…'));
  const [d, prefs] = await Promise.all([
    ctx.api(`/api/video/items/${encodeURIComponent(id)}`),
    ctx.api('/api/video/prefs').catch(() => ({ spoilerBlur: true, autoSkipIntro: false, autoNextEpisode: true })),
  ]);
  ctx.setWatchTab(d.kind === 'show' || d.kind === 'episode' ? 'tv' : 'movies');

  let selectedVersion = d.versions?.[0]?.id || '';
  const metaParts = [
    d.year > 0 ? String(d.year) : '',
    d.contentRating,
    d.durationMs > 0 ? fmtDur(d.durationMs) : '',
    d.edition,
  ].filter(Boolean);

  const hero = el('div', { class: 'v-hero' },
    artImg(d.backdrop || d.still || d.poster, 1280, 'v-hero-bg', d.title),
    el('div', { class: 'v-hero-fade' }),
    el('div', { class: 'v-hero-inner' },
      d.clearLogo ? el('h1', {}, el('img', { class: 'v-clearlogo', src: d.clearLogo, alt: d.title })) : el('h1', {}, d.title),
      el('div', { class: 'muted v-hero-meta' }, metaParts.join(' · ')),
    ),
  );

  const actions = el('div', { class: 'v-detail-actions' });
  const extras = el('div', { class: 'v-detail-options' });
  if (d.kind === 'movie' || d.kind === 'episode') {
    const started = !d.place?.watched && (d.place?.positionMs || 0) > 10000;
    const rem = Math.max(0, (d.durationMs || 0) - (d.place?.positionMs || 0));
    const playBtn = el('button', {
      class: 'btn primary',
      onclick: () => {
        const q = new URLSearchParams();
        if (started) q.set('start', String(d.place.positionMs));
        if (selectedVersion) q.set('version', selectedVersion);
        location.hash = `#/watch/play/${encodeURIComponent(d.id)}?${q.toString()}`;
      },
    }, started ? `Resume · ${fmtDur(rem)} left` : 'Play');
    actions.appendChild(playBtn);

    if (d.versions?.length) {
      const options = el('details', { class: 'v-version-info' }, el('summary', {}, 'Playback details'));
      if (d.versions.length > 1) {
        options.appendChild(el('select', { class: 'v-select', 'aria-label': 'Playback version', onchange: e => { selectedVersion = e.target.value; } },
          d.versions.map(v => el('option', { value: v.id }, [v.label, v.container?.toUpperCase(), v.audioCodec?.toUpperCase()].filter(Boolean).join(' · ')))));
      } else {
        const v = d.versions[0];
        options.appendChild(el('p', { class: 'muted' }, [v.label, v.container?.toUpperCase(), v.audioCodec?.toUpperCase()].filter(Boolean).join(' · ')));
      }
      extras.appendChild(options);
    }
    if (started) {
      extras.appendChild(el('button', {
        class: 'btn outline',
        onclick: () => { location.hash = `#/watch/play/${encodeURIComponent(d.id)}?start=0&version=${encodeURIComponent(selectedVersion)}`; },
      }, 'Start over'));
    }

    extras.appendChild(el('button', {
      class: 'btn outline',
      onclick: async () => {
        await ctx.api(`/api/video/items/${encodeURIComponent(d.id)}/watched`, { method: 'PUT', body: { watched: !d.place?.watched } });
        detailView(id, ctx);
      },
    }, d.place?.watched ? 'Mark unwatched' : 'Mark watched'));
  }

  const box = el('div', { class: 'v-page v-detail' },
    el('a', { class: 'muted', href: d.kind !== 'movie' ? '#/watch/tv' : '#/watch/movies' }, d.kind !== 'movie' ? '‹ TV Shows' : '‹ Movies'),
    hero,
    actions,
    d.summary ? el('p', { class: 'v-summary' }, d.summary) : null,
    d.genres?.length ? el('div', { class: 'muted v-genres' }, d.genres.join(' · ')) : null,
    extras.childElementCount ? extras : null,
  );

  if (d.kind === 'show' && d.seasons?.length) {
    let activeSeason = (d.seasons.find(s => s.seasonNum > 0) || d.seasons[0]).seasonNum;
    const epHost = el('div', { class: 'v-ep-list' });
    const seasonBar = el('div', { class: 'v-chips' });

    const blurToggle = el('button', {
      class: `v-chip ${prefs.spoilerBlur ? 'on' : ''}`,
      onclick: async () => {
        prefs.spoilerBlur = !prefs.spoilerBlur;
        await ctx.api('/api/video/prefs', { method: 'PUT', body: prefs }).catch(() => {});
        blurToggle.classList.toggle('on', prefs.spoilerBlur);
        blurToggle.textContent = `Spoiler blur: ${prefs.spoilerBlur ? 'On' : 'Off'}`;
        await loadSeason(activeSeason);
      },
    }, `Spoiler blur: ${prefs.spoilerBlur ? 'On' : 'Off'}`);

    async function loadSeason(sNum) {
      activeSeason = sNum;
      seasonBar.replaceChildren(
        ...d.seasons.map(s => el('button', {
          class: `v-chip ${s.seasonNum === activeSeason ? 'on' : ''}`,
          onclick: () => loadSeason(s.seasonNum),
        }, s.title)),
        blurToggle,
      );
      epHost.replaceChildren(el('p', { class: 'muted' }, 'Loading episodes…'));
      const eps = await ctx.api(`/api/video/shows/${encodeURIComponent(d.id)}/seasons/${sNum}`);
      epHost.replaceChildren(...eps.map(ep => {
        const hide = prefs.spoilerBlur && !ep.watched && (ep.positionMs || 0) <= 0 && !revealedEps.has(ep.id);
        const startAt = !ep.watched && (ep.positionMs || 0) > 10000 ? ep.positionMs : 0;
        const thumb = el('div', { class: `v-ep-thumb ${hide ? 'v-blurred' : ''}` }, artImg(ep.still || d.backdrop, 360, 'v-thumb-img', `E${ep.episodeNum}`));
        if (ep.watched) thumb.appendChild(el('span', { class: 'v-check' }, '✓'));
        else if (ep.percent > 0 && ep.percent < 100) thumb.appendChild(el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${ep.percent}%` })));
        return el('article', { class: 'v-ep-card' },
          el('a', { class: 'v-ep-link', href: `#/watch/play/${encodeURIComponent(ep.id)}?start=${startAt}` }, thumb),
          el('div', { class: 'v-ep-body' },
            el('div', { class: 'v-ep-top' },
              el('a', { class: 'v-ep-title', href: `#/watch/play/${encodeURIComponent(ep.id)}?start=${startAt}` }, `${ep.episodeNum}. ${ep.title}`),
              ep.durationMs ? el('span', { class: 'muted' }, fmtDur(ep.durationMs)) : null,
            ),
            hide
              ? el('button', { class: 'v-reveal muted', onclick: () => { revealedEps.add(ep.id); loadSeason(activeSeason); } }, 'Synopsis hidden · Click to reveal')
              : (ep.summary ? el('p', { class: 'muted v-ep-desc' }, ep.summary) : null),
          ),
        );
      }));
    }

    box.append(el('div', { class: 'rule' }), seasonBar, epHost);
    await loadSeason(activeSeason);
  }
  ctx.show(box);
}


// ---------------------------------------------------------------- Web Cinema Player

async function openPlayer(rawId, ctx) {
  // Pause audiobook if currently playing.
  const audioEl = document.getElementById('audio');
  if (audioEl && !audioEl.paused) audioEl.pause();

  const [idPart, qStr] = rawId.split('?');
  const qp = new URLSearchParams(qStr || '');
  const itemId = (() => { try { return decodeURIComponent(idPart); } catch { return idPart; } })();
  let startMs = Number(qp.get('start') || 0);
  let versionId = qp.get('version') || null;
  let quality = 'original';
  let audioStreamId = null;
  let subtitleStreamId = null;
  let speed = 1.0;

  let hls = null;
  let pb = null;
  let lastSavedPos = 0;
  let lastServerUpdated = 0;
  let hideTimer = null;
  let hbTimer = null;
  let upNextDismissed = false;
  let closed = false;

  const detail = await ctx.api(`/api/video/items/${encodeURIComponent(itemId)}`);
  lastServerUpdated = detail.place?.updated || 0;
  const displayTitle = detail.kind === 'episode' && detail.showTitle
    ? `${detail.showTitle} · S${detail.seasonNum} E${detail.episodeNum}`
    : detail.title;
  const displaySub = detail.kind === 'episode' ? detail.title : (detail.year > 0 ? String(detail.year) : '');

  const stage = el('div', { class: 'vp-stage' });
  const video = el('video', { class: 'vp-video', playsinline: true, crossorigin: 'use-credentials' });
  const topBar = el('div', { class: 'vp-top' });
  const backBtn = el('button', { class: 'vp-pill', onclick: () => { close(); history.back(); } }, '‹ Back');
  const titleEl = el('div', { class: 'vp-titles' },
    el('div', { class: 'vp-title' }, displayTitle),
    el('div', { class: 'vp-sub' }, displaySub),
  );
  const infoBtn = el('button', { class: 'vp-pill', onclick: () => togglePanel('info') }, 'Info');
  const fullBtn = el('button', { class: 'vp-pill', onclick: () => toggleFullscreen() }, 'Fullscreen');
  topBar.append(backBtn, titleEl, infoBtn, fullBtn);

  const skipBtn = el('button', { class: 'vp-skip', hidden: true }, 'Skip Intro ›');
  const statusPill = el('div', { class: 'vp-status' }, 'Starting playback…');
  const upNextBox = el('div', { class: 'vp-upnext', hidden: true });
  const sidePanel = el('div', { class: 'vp-panel', hidden: true });

  const bottomBar = el('div', { class: 'vp-bottom' });
  const elapsedEl = el('span', { class: 'vp-time' }, '00:00');
  const remEl = el('span', { class: 'vp-time' }, '-00:00');
  const scrub = el('input', { type: 'range', min: 0, max: 1000, value: 0, class: 'vp-scrub' });
  const playBtn = el('button', { class: 'vp-pill primary', onclick: () => togglePlay() }, 'Pause');
  const tracksBtn = el('button', { class: 'vp-pill', onclick: () => togglePanel('tracks') }, 'Audio & Subs');
  const qualBtn = el('button', { class: 'vp-pill', onclick: () => togglePanel('quality') }, 'Quality');
  bottomBar.append(
    el('div', { class: 'vp-scrub-row' }, elapsedEl, scrub, remEl),
    el('div', { class: 'vp-controls' },
      el('div', { class: 'vp-controls-left' },
        playBtn,
        el('button', { class: 'vp-pill', onclick: () => seekBy(-10) }, '-10s'),
        el('button', { class: 'vp-pill', onclick: () => seekBy(10) }, '+10s'),
      ),
      el('div', { class: 'vp-controls-right' }, tracksBtn, qualBtn),
    ),
  );

  stage.append(video, statusPill, topBar, skipBtn, upNextBox, sidePanel, bottomBar);
  ctx.show(stage);

  function showChrome() {
    stage.classList.remove('vp-idle');
    clearTimeout(hideTimer);
    if (!video.paused && sidePanel.hidden) {
      hideTimer = setTimeout(() => stage.classList.add('vp-idle'), 3000);
    }
  }
  stage.addEventListener('mousemove', showChrome);
  stage.addEventListener('click', e => {
    if (e.target === video) { togglePlay(); showChrome(); }
  });

  function togglePlay() {
    if (video.paused) video.play().catch(() => {});
    else video.pause();
  }
  function seekBy(sec) {
    video.currentTime = Math.max(0, Math.min(video.duration || 1e9, (video.currentTime || 0) + sec));
    showChrome();
  }
  function toggleFullscreen() {
    if (!document.fullscreenElement) stage.requestFullscreen?.().catch(() => {});
    else document.exitFullscreen?.().catch(() => {});
  }

  function browserCaps() {
    const containers = ['mp4', 'webm'];
    const videoCodecs = ['h264'];
    if (video.canPlayType('video/webm; codecs="vp9"')) videoCodecs.push('vp9');
    if (video.canPlayType('video/mp4; codecs="av01.0.04M.08"')) videoCodecs.push('av1');
    if (video.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"')) videoCodecs.push('hevc');
    return { platform: 'web', containers, videoCodecs, audioCodecs: ['aac', 'opus', 'mp3', 'flac'], nativeSubtitles: ['vtt', 'webvtt'] };
  }

  async function startStream(resumeAtMs) {
    statusPill.textContent = 'Starting playback…';
    statusPill.hidden = false;
    if (hls) { hls.destroy(); hls = null; }
    if (pb?.sessionId) {
      ctx.api(`/api/video/sessions/${encodeURIComponent(pb.sessionId)}`, { method: 'DELETE' }).catch(() => {});
    }
    pb = await ctx.api(`/api/video/items/${encodeURIComponent(itemId)}/play`, {
      method: 'POST',
      body: { versionId, audioStreamId, subtitleStreamId, quality, startMs: resumeAtMs, caps: browserCaps() },
    });
    titleEl.querySelector('.vp-sub').textContent = [displaySub, pb.mode === 'direct' ? 'Direct Play' : 'Transcode'].filter(Boolean).join(' · ');

    // Clear old tracks & attach external WebVTT subtitles, visibly enabling Plex's selected/default track.
    video.querySelectorAll('track').forEach(t => t.remove());
    let defaultTrackIdx = -1;
    let addedIdx = 0;
    for (const s of (pb.subtitleTracks || [])) {
      if (!s.externalUrl || s.codec === 'ass' || s.codec === 'ssa') continue;
      const isChosen = s.id === pb.selectedSubtitleId;
      if (isChosen) defaultTrackIdx = addedIdx;
      const tr = el('track', {
        kind: 'subtitles',
        src: s.externalUrl,
        srclang: s.language || 'en',
        label: s.title || s.language || 'Subtitles',
        default: isChosen,
      });
      video.appendChild(tr);
      addedIdx++;
    }
    const applySubMode = () => {
      for (let i = 0; i < video.textTracks.length; i++) {
        video.textTracks[i].mode = i === defaultTrackIdx ? 'showing' : 'disabled';
      }
    };
    applySubMode();
    video.addEventListener('loadedmetadata', applySubMode, { once: true });

    if (pb.mode === 'transcode') {
      if (video.canPlayType('application/vnd.apple.mpegurl')) {
        video.src = pb.streamUrl;
      } else {
        const Hls = await ensureHls();
        if (Hls.isSupported()) {
          const authTok = ctx.token ? ctx.token() : '';
          hls = new Hls({
            enableWorker: true,
            startPosition: resumeAtMs > 0 ? resumeAtMs / 1000 : -1,
            xhrSetup: xhr => {
              xhr.withCredentials = true;
              if (authTok) xhr.setRequestHeader('Authorization', 'Bearer ' + authTok);
            },
          });
          hls.on(Hls.Events.ERROR, (_, data) => {
            if (!data.fatal) return;
            if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
              statusPill.textContent = 'Buffering stream…';
              statusPill.hidden = false;
              hls.startLoad();
            } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
              hls.recoverMediaError();
            } else {
              statusPill.textContent = `Playback error: ${data.details || data.type}`;
              statusPill.hidden = false;
            }
          });
          hls.loadSource(pb.streamUrl);
          hls.attachMedia(video);
        } else {
          video.src = pb.streamUrl;
        }
      }
    } else {
      video.src = pb.streamUrl;
      if (resumeAtMs > 0) {
        video.addEventListener('loadedmetadata', () => { video.currentTime = resumeAtMs / 1000; }, { once: true });
      }
    }
    video.playbackRate = speed;
    video.play().catch(() => {});
  }

  video.addEventListener('playing', () => { statusPill.hidden = true; playBtn.textContent = 'Pause'; showChrome(); });
  video.addEventListener('waiting', () => { statusPill.textContent = 'Buffering…'; statusPill.hidden = false; });
  video.addEventListener('play', () => { playBtn.textContent = 'Pause'; showChrome(); });
  video.addEventListener('pause', () => { playBtn.textContent = 'Play'; savePosition(false); showChrome(); });
  video.addEventListener('error', () => {
    if (pb?.mode === 'direct' && quality === 'original') {
      quality = '1080p';
      startStream(Math.floor((video.currentTime || 0) * 1000)).catch(() => {});
    }
  });
  video.addEventListener('timeupdate', () => {
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || detail.durationMs || 0)));
    if (durMs > 0) {
      scrub.value = String(Math.min(1000, Math.round((posMs * 1000) / durMs)));
      elapsedEl.textContent = fmtClock(posMs);
      remEl.textContent = `-${fmtClock(Math.max(0, durMs - posMs))}`;
    }
    const marker = (pb?.markers || []).find(m => posMs >= m.startMs && posMs <= m.endMs && (m.type === 'intro' || m.type === 'credits'));
    if (marker && marker.type === 'credits' && pb?.nextEpisode && !upNextDismissed) {
      showUpNext(pb.nextEpisode);
      skipBtn.hidden = true;
    } else if (marker) {
      skipBtn.textContent = marker.type === 'intro' ? 'Skip Intro ›' : 'Skip Credits ›';
      skipBtn.hidden = false;
      skipBtn.onclick = () => { video.currentTime = marker.endMs / 1000; skipBtn.hidden = true; };
    } else {
      skipBtn.hidden = true;
      if (pb?.nextEpisode && durMs > 20000 && durMs - posMs > 0 && durMs - posMs <= 15000 && !upNextDismissed) {
        showUpNext(pb.nextEpisode);
      }
    }
  });
  scrub.addEventListener('input', () => {
    const dur = (video.duration && isFinite(video.duration)) ? video.duration : ((pb?.durationMs || 0) / 1000);
    if (dur > 0) video.currentTime = (Number(scrub.value) / 1000) * dur;
  });

  function showUpNext(next) {
    if (!upNextBox.hidden) return;
    upNextBox.replaceChildren(
      el('div', { class: 'caption' }, `UP NEXT · S${next.seasonNum} E${next.episodeNum}`),
      el('h3', {}, `${next.episodeNum}. ${next.title}`),
      el('div', { class: 'v-ccard-actions' },
        el('button', { class: 'btn primary', onclick: () => { savePosition(true); location.hash = `#/watch/play/${encodeURIComponent(next.id)}?start=0`; } }, 'Play Next'),
        el('button', { class: 'btn outline', onclick: () => { upNextDismissed = true; upNextBox.hidden = true; } }, 'Watch Credits'),
      ),
    );
    upNextBox.hidden = false;
  }

  let openPanelName = null;
  function togglePanel(name) {
    if (openPanelName === name && !sidePanel.hidden) { sidePanel.hidden = true; openPanelName = null; return; }
    openPanelName = name;
    sidePanel.hidden = false;
    if (name === 'info' && pb?.playbackInfo) {
      const i = pb.playbackInfo;
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Playback Info'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('dl', { class: 'vp-info' },
          el('dt', {}, 'Mode'), el('dd', {}, i.mode === 'direct' ? 'Direct Play' : `Transcode (${i.backend})`),
          el('dt', {}, 'Reason'), el('dd', {}, i.reason),
          el('dt', {}, 'Video'), el('dd', {}, `${(i.videoCodec || '').toUpperCase()} · ${i.resolution} ${i.hdr || ''}`),
          el('dt', {}, 'Audio'), el('dd', {}, `${(i.audioCodec || '').toUpperCase()} (${i.audioChannels} ch)`),
          el('dt', {}, 'Subtitles'), el('dd', {}, i.subtitleMode),
          el('dt', {}, 'Bitrate'), el('dd', {}, i.bitrateKbps ? `${(i.bitrateKbps / 1000).toFixed(2)} Mbps` : '—'),
        ),
      );
    } else if (name === 'tracks' && pb) {
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Audio & Subtitles'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('div', { class: 'caption' }, 'AUDIO'),
        ...(pb.audioTracks || []).map(a => el('button', {
          class: `vp-choice ${(audioStreamId || pb.selectedAudioId) === a.id ? 'on' : ''}`,
          onclick: () => { audioStreamId = a.id; startStream(Math.floor((video.currentTime || 0) * 1000)); togglePanel(name); },
        }, a.title || a.language || a.codec)),
        el('div', { class: 'caption', style: 'margin-top:12px' }, 'SUBTITLES'),
        el('button', {
          class: `vp-choice ${subtitleStreamId === 'off' ? 'on' : ''}`,
          onclick: () => {
            subtitleStreamId = 'off';
            for (const t of video.textTracks) t.mode = 'disabled';
            if (pb?.playbackInfo?.subtitleMode === 'burn') startStream(Math.floor((video.currentTime || 0) * 1000));
            togglePanel(name);
          },
        }, 'Off'),
        ...(pb.subtitleTracks || []).map(s => el('button', {
          class: `vp-choice ${(subtitleStreamId || pb.selectedSubtitleId) === s.id ? 'on' : ''}`,
          onclick: () => { subtitleStreamId = s.id; startStream(Math.floor((video.currentTime || 0) * 1000)); togglePanel(name); },
        }, s.title || s.language || s.codec)),
      );
    } else if (name === 'quality') {
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Quality & Speed'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('div', { class: 'caption' }, 'QUALITY'),
        ...[['original', 'Original (Direct Play)'], ['1080p', '1080p · 8 Mbps'], ['720p', '720p · 4 Mbps'], ['480p', '480p · 1.5 Mbps']].map(([k, l]) =>
          el('button', {
            class: `vp-choice ${quality === k ? 'on' : ''}`,
            onclick: () => { quality = k; startStream(Math.floor((video.currentTime || 0) * 1000)); togglePanel(name); },
          }, l),
        ),
        el('div', { class: 'caption', style: 'margin-top:12px' }, 'SPEED'),
        el('div', { class: 'v-chips' }, [0.75, 1, 1.25, 1.5, 2].map(sp =>
          el('button', {
            class: `v-chip ${speed === sp ? 'on' : ''}`,
            onclick: () => { speed = sp; video.playbackRate = sp; togglePanel(name); },
          }, `${sp}×`),
        )),
      );
    }
  }

  async function savePosition(force) {
    if (closed) return;
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || detail.durationMs || 0)));
    if (!force && Math.abs(posMs - lastSavedPos) < 3000) return;
    lastSavedPos = posMs;
    const q = !force && lastServerUpdated > 0 ? `?base=${lastServerUpdated}` : '';
    try {
      const saved = await ctx.api(`/api/video/items/${encodeURIComponent(itemId)}/position${q}`, {
        method: 'PUT',
        body: { positionMs: posMs, durationMs: durMs },
      });
      if (saved?.updated) lastServerUpdated = saved.updated;
    } catch (err) {
      if (err?.status === 409 && err?.body?.place) {
        const remote = err.body.place;
        if (Math.abs(remote.positionMs - posMs) > 120000) {
          video.pause();
          const goThere = await ctx.askConflict(displayTitle, fmtClock(remote.positionMs), fmtClock(posMs), remote.deviceName || '');
          lastServerUpdated = remote.updated || lastServerUpdated;
          if (goThere) { video.currentTime = remote.positionMs / 1000; video.play().catch(() => {}); }
          else { await savePosition(true); video.play().catch(() => {}); }
        }
      }
    }
  }

  hbTimer = setInterval(() => {
    if (!closed && !video.paused && pb?.sessionId) {
      const posMs = Math.floor((video.currentTime || 0) * 1000);
      const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || 0)));
      ctx.api(`/api/video/sessions/${encodeURIComponent(pb.sessionId)}/heartbeat`, {
        method: 'POST',
        body: { positionMs: posMs, durationMs: durMs, state: 'playing' },
      }).catch(() => {});
      savePosition(false);
    }
  }, 20000);

  function onKey(e) {
    if (e.target && /input|textarea|select/i.test(e.target.tagName)) return;
    if (e.code === 'Space' || e.key === 'k' || e.key === 'K') { e.preventDefault(); togglePlay(); }
    else if (e.key === 'ArrowLeft' || e.key === 'j' || e.key === 'J') { e.preventDefault(); seekBy(-10); }
    else if (e.key === 'ArrowRight' || e.key === 'l' || e.key === 'L') { e.preventDefault(); seekBy(10); }
    else if (e.key === 'f' || e.key === 'F') { e.preventDefault(); toggleFullscreen(); }
    else if (e.key === 'm' || e.key === 'M') { e.preventDefault(); video.muted = !video.muted; }
    else if (e.key === 'c' || e.key === 'C') {
      e.preventDefault();
      const tracks = Array.from(video.textTracks || []);
      const anyOn = tracks.some(t => t.mode === 'showing');
      tracks.forEach((t, idx) => { t.mode = !anyOn && idx === 0 ? 'showing' : 'disabled'; });
    }
    else if (e.key === 'i' || e.key === 'I') { e.preventDefault(); togglePanel('info'); }
    else if (e.key === 'Escape') {
      if (!sidePanel.hidden) togglePanel(openPanelName);
      else { close(); history.back(); }
    }
  }
  document.addEventListener('keydown', onKey);
  const onPageHide = () => close();
  window.addEventListener('pagehide', onPageHide);

  function close() {
    if (closed) return;
    closed = true;
    clearTimeout(hideTimer);
    clearInterval(hbTimer);
    document.removeEventListener('keydown', onKey);
    window.removeEventListener('pagehide', onPageHide);
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || 0)));
    if (posMs > 0) ctx.sendKeepalive(`/api/video/items/${encodeURIComponent(itemId)}/position`, { method: 'POST', body: JSON.stringify({ positionMs: posMs, durationMs: durMs }) });
    if (pb?.sessionId) ctx.api(`/api/video/sessions/${encodeURIComponent(pb.sessionId)}`, { method: 'DELETE' }).catch(() => {});
    if (hls) { hls.destroy(); hls = null; }
    video.pause();
    video.removeAttribute('src');
    video.load();
  }

  activePlayer = { close };
  await startStream(startMs);
}
