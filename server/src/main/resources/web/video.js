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
      s.onload = () => window.Hls ? resolve(window.Hls) : reject(new Error('Could not load HLS player'));
      s.onerror = () => { s.remove(); hlsLoadPromise = null; reject(new Error('Could not load HLS player')); };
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

const playerPaths = {
  back: 'M20 12H4M11 5l-7 7 7 7',
  play: '!M6 3.5L21 12 6 20.5Z',
  pause: '!M5 4h5v16H5ZM14 4h5v16h-5Z',
  next: '!M4 4L16 12 4 20ZM17 4h3v16h-3Z',
  captions: 'M3 4H21Q22 4 22 5V17Q22 18 21 18H12L7 21V18H3Q2 18 2 17V5Q2 4 3 4ZM6 9H8M12 9H18M6 13H12M16 13H18',
  more: '!M3 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0M10 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0M17 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0',
  rewind: 'M4 9a9 9 0 1 1 -0.5 7M4 4v5h5|M7 12l2-1v5M12 12.5a1.75 1.75 0 0 1 3.5 0v2a1.75 1.75 0 0 1-3.5 0Z',
  forward: 'M20 9a9 9 0 1 0 0.5 7M20 4v5h-5|M7 12l2-1v5M12 12.5a1.75 1.75 0 0 1 3.5 0v2a1.75 1.75 0 0 1-3.5 0Z',
  fullscreen: 'M3 9V4H9M15 4H21V9M21 15V20H15M9 20H3V15',
  sound: 'M3 9H7L12 5V19L7 15H3ZM16 9Q19 12 16 15M19 6Q25 12 19 18',
  muted: 'M3 9H7L12 5V19L7 15H3ZM16 10L21 15M21 10L16 15',
};

function setPlayerIcon(button, icon, label) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const data = playerPaths[icon];
  const solid = data.startsWith('!');
  svg.setAttribute('fill', solid ? 'currentColor' : 'none');
  svg.setAttribute('stroke', solid ? 'none' : 'currentColor');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  data.replace(/^!/, '').split('|').forEach((d, i) => {
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('stroke-width', i ? '1.4' : '1.9');
    path.setAttribute('d', d);
    svg.appendChild(path);
  });
  button.setAttribute('aria-label', label);
  button.title = label;
  button.replaceChildren(svg);
}

function playerButton(icon, label, onclick, attrs = {}) {
  const button = el('button', { class: 'vp-icon', onclick, ...attrs });
  setPlayerIcon(button, icon, label);
  return button;
}

function artImg(url, w, cls, altText = '', alternatives = []) {
  const sources = [...new Set([url, ...alternatives].filter(Boolean))];
  const empty = () => el('div', { class: cls + ' v-empty' }, altText);
  const next = () => {
    const path = sources.shift();
    return path + (path.includes('?') ? '&' : '?') + 'w=' + w;
  };
  if (!sources.length) return empty();
  return el('img', { class: cls, alt: '', loading: 'lazy', decoding: 'async',
    onerror: e => {
      if (sources.length) e.currentTarget.src = next();
      else e.currentTarget.replaceWith(empty());
    }, src: next() });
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
  const frame = el('div', { class: 'v-poster-frame' }, artImg((wide ? item.still || item.backdrop : item.poster) || item.poster || item.backdrop || item.still, 360, 'v-poster-img', posterTitle(item), [item.poster, item.backdrop, item.still]));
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

export function closeIfOpen(skipSave = false) {
  if (activePlayer) {
    activePlayer.close(skipSave);
    activePlayer = null;
  }
}

export async function renderWatch(parts, ctx) {
  closeIfOpen();
  const sub = parts[1] || '';
  const discovery = ctx.acquisition && ['discover', 'requests'].includes(sub);
  if (ctx.household && sub === 'switch')
    return (await import('/household.js?v=6')).renderHousehold(ctx, sub);
  if (ctx.household && ['settings', 'profile', 'manage', 'household', 'admin'].includes(sub)) {
    const legacy = { profile: 'playback', manage: 'users', household: 'users', admin: 'library' };
    return (await import('/settings.js?v=6')).renderSettings(ctx, legacy[sub] || parts[2]);
  }
  if (ctx.preview && sub === 'admin') return (await import('/library-admin.js?v=4')).renderLibraryAdmin(ctx);
  if (ctx.preview && (discovery || ['', 'list', 'movies', 'tv', 'search'].includes(sub))) {
    const theater = await import('/theater.js?v=17');
    if (sub === 'search') {
      const q = (() => { try { return decodeURIComponent(parts[2] || ''); } catch { return parts[2] || ''; } })();
      ctx.discoverFilters.searchQuery = q;
    }
    return theater.renderTheater(ctx, sub === 'search' ? 'home' : (sub || 'home'), discovery ? { acquisitionPath, requestLabel, inProgress } : null);
  }
  if (ctx.preview && sub === 'profile') return (await import('/watch-profile.js?v=8')).renderProfile(ctx);
  if (ctx.acquisition && (sub === 'discover' || sub === 'requests')) return await acquisitionView(ctx, sub);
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
  if (ctx.acquisition && !cards.length && !recent.length && !home.rails?.some(rail => rail.items?.length)) {
    return acquisitionView(ctx, 'discover');
  }
  if (ctx.acquisition) box.appendChild(el('a', { class: 'v-door', href: '#/watch/discover' },
    el('b', {}, 'Discover'), el('span', { class: 'good' }, 'Browse and request titles ›')));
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
  } else if (!cards.length && !ctx.acquisition) {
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

const acquisitionPath = '/api/video/acquisition';
const requestLabels = {
  available: 'In library', missing: 'Request', pending: 'Awaiting approval', approved: 'Approved', external_pending: 'Awaiting Seerr approval', monitoring: 'Waiting for a release', series_active: 'Series download active', review: 'Needs review',
  downloading: 'Downloading', processing: 'Preparing', ready: 'Ready', declined: 'Declined', failed: 'Request failed',
};

function inProgress(card) {
  return ['pending', 'approved', 'downloading', 'processing', 'external_pending', 'series_active', 'monitoring', 'review'].includes(card.status);
}

function requestLabel(card) {
  const label = requestLabels[card.status] || 'Status unknown';
  return card.status === 'downloading' && card.progress >= 0 ? label + ' · ' + card.progress + '%' : label;
}

function acquisitionView(ctx, page) {
  ctx.setWatchTab('discover');
  const requests = page === 'requests';
  const heading = requests ? 'My requests' : 'Discover';
  const grid = el('div', { class: 'v-grid' });
  const status = el('div', { class: 'muted', role: 'status' });
  const count = el('span', { class: 'muted' });
  const pageBody = el('section', { class: 'v-page v-catalog' },
    el('div', { class: 'v-sec-head' }, el('h1', {}, heading),
      requests ? el('a', { class: 'good', href: '#/watch/discover' }, 'Discover ›')
        : el('a', { class: 'good', href: '#/watch/requests' }, 'My requests ›')));
  const box = el('div', {}, pageBody);
  let kind = 'movie', row = 'trending', query = '';
  let generation = 0, pollTimer;
  const tiles = new Map();
  const key = card => card.kind + '/' + card.tmdb;
  const search = el('input', { type: 'search', placeholder: 'Search movies', 'aria-label': 'Search movies' });

  if (!requests) {
    const rows = el('select', { 'aria-label': 'Browse by', onchange: () => {
      row = rows.value;
      search.value = '';
      load();
    } }, ['trending', 'popular'].map(value =>
      el('option', { value }, value[0].toUpperCase() + value.slice(1))));
    const kinds = el('div', { class: 'v-chips', role: 'group', 'aria-label': 'Title type' },
      [['movie', 'Movies'], ['show', 'TV shows']].map(([value, label]) =>
        el('button', { class: 'v-chip', 'aria-pressed': String(value === kind), onclick: event => {
          kind = value;
          for (const button of kinds.children) button.setAttribute('aria-pressed', String(button === event.currentTarget));
          load();
        } }, label)));
    const form = el('form', { class: 'v-catalog-tools', role: 'search', onsubmit: event => {
      event.preventDefault();
      load();
    } }, rows, search, el('button', { class: 'btn primary' }, 'Search'));
    search.addEventListener('input', () => { if (!search.value && query) load(); });
    pageBody.append(kinds, form);
  }
  pageBody.append(count, status, grid);
  ctx.show(box);
  ctx.onLeave(() => { generation++; clearTimeout(pollTimer); });

  function addTile(card) {
    const image = card.poster || card.backdrop;
    const state = el('span', { class: 'v-poster-sub' });
    const tile = el('button', { class: 'v-poster v-discovery-card', onclick: () => showDetails(entry) },
      el('span', { class: 'v-poster-frame' }, image
        ? el('img', { class: 'v-poster-img', src: image, alt: '', loading: 'lazy',
          onerror: event => event.target.replaceWith(el('span', { class: 'v-poster-img v-empty' }, card.title)) })
        : el('span', { class: 'v-poster-img v-empty' }, card.title)),
      el('span', { class: 'v-poster-title' }, card.title),
      el('span', { class: 'v-poster-sub muted' }, [card.kind === 'movie' ? 'Movie' : 'TV series',
        card.year > 0 ? card.year : null].filter(Boolean).join(' · ')), state);
    const playLink = el('a', { class: 'btn primary v-discovery-play', hidden: true });
    const entry = { tile, card, state, playLink };
    tiles.set(key(card), entry);
    update(entry, card);
    grid.appendChild(el('article', { class: 'v-discovery-tile' }, tile, playLink));
  }

  function update(entry, card) {
    entry.card = card;
    const text = requestLabel(card);
    if (entry.state.textContent === text && entry.lastPlayId === card.playId) return;
    entry.lastPlayId = card.playId;
    entry.state.textContent = text;
    entry.state.classList.toggle('good', !!card.playId || ['available', 'ready'].includes(card.status));
    entry.playLink.hidden = !card.playId;
    if (card.playId) {
      entry.playLink.href = '#/watch/' + (card.kind === 'movie' ? 'play/' : 'item/') + encodeURIComponent(card.playId);
      entry.playLink.textContent = card.kind === 'movie' ? 'Play' : 'Episodes';
      entry.playLink.setAttribute('aria-label', (card.kind === 'movie' ? 'Play ' : 'Episodes of ') + card.title);
    }
    entry.renderDetails?.();
  }

  function showDetails(entry) {
    const { title, kind, year, overview, backdrop, poster, tmdb } = entry.card;
    const scroll = window.scrollY;
    const back = el('button', { class: 'ghost', onclick: () => {
      entry.renderDetails = null;
      detail.remove();
      pageBody.hidden = false;
      entry.tile.focus({ preventScroll: true });
      window.scrollTo(0, scroll);
    } }, '‹ ' + heading);
    const state = el('div', { role: 'status', class: 'good' });
    const actions = el('div', { class: 'v-detail-actions' });
    const detail = el('article', { class: 'v-page v-request-detail' }, back,
      backdrop || poster ? el('img', { class: 'v-request-art', src: backdrop || poster, alt: '',
        onerror: event => event.target.remove() }) : null,
      el('div', { class: 'v-head' },
        el('span', { class: 'caption' }, (kind === 'movie' ? 'Movie' : 'TV series') + (year > 0 ? ' · ' + year : '')),
        el('h1', {}, title)),
      state, actions, overview ? el('p', { class: 'v-summary' }, overview) : null);
    entry.renderDetails = () => {
      const card = entry.card;
      state.textContent = requestLabel(card);
      actions.replaceChildren();
      if (card.playId) {
        actions.appendChild(el('a', { class: 'btn primary', href: '#/watch/' + (kind === 'movie' ? 'play/' : 'item/') + encodeURIComponent(card.playId) },
          kind === 'movie' ? 'Play' : 'Episodes'));
        if (kind === 'movie') actions.appendChild(el('a', { class: 'btn outline', href: '#/watch/item/' + encodeURIComponent(card.playId) }, 'Movie details'));
      } else if (card.status === 'missing') {
        state.textContent = 'Available to request';
        const submit = el('button', { class: 'btn primary', onclick: async () => {
          submit.disabled = true;
          state.textContent = 'Sending request…';
          try {
            const result = await ctx.api(acquisitionPath + '/requests', { method: 'POST', body: { kind, tmdb } });
            update(entry, result);
            scheduleRefresh();
          } catch {
            state.textContent = 'Could not send the request. Please try again.';
            submit.disabled = false;
          }
        } }, kind === 'movie' ? 'Request movie' : 'Request TV show');
        actions.appendChild(submit);
      } else if (card.status === 'available' || card.status === 'ready') {
        state.textContent = (kind === 'show' ? 'Episodes on disk.' : 'In the library.') + ' Playback is unavailable in Theater.';
      }
      if (!requests) actions.appendChild(el('a', { class: 'btn outline', href: '#/watch/requests' }, 'My requests'));
    };
    entry.renderDetails();
    pageBody.hidden = true;
    box.appendChild(detail);
    window.scrollTo(0, 0);
    back.focus({ preventScroll: true });
  }

  function scheduleRefresh() {
    clearTimeout(pollTimer);
    if (box.isConnected && [...tiles.values()].some(entry => inProgress(entry.card))) {
      pollTimer = setTimeout(() => { if (box.isConnected) load(true); }, 15000);
    }
  }

  async function load(refresh = false) {
    clearTimeout(pollTimer);
    const ticket = ++generation;
    let path = acquisitionPath + '/requests';
    if (!requests && !refresh) {
      const type = kind === 'movie' ? 'movies' : 'TV shows';
      search.placeholder = 'Search ' + type;
      search.setAttribute('aria-label', search.placeholder);
      query = search.value.trim();
      const params = new URLSearchParams({ kind, row });
      if (query) params.set('q', query);
      path = acquisitionPath + '/browse?' + params;
    }
    if (!refresh) {
      tiles.clear();
      grid.replaceChildren();
      count.textContent = '';
      status.textContent = 'Loading…';
    }
    try {
      const { items } = await ctx.api(path);
      if (!box.isConnected || generation !== ticket) return;
      for (const card of items) {
        const entry = tiles.get(key(card));
        if (entry) update(entry, card);
        else if (requests || !refresh) addTile(card);
      }
      status.replaceChildren();
      if (refresh && !requests) return scheduleRefresh();
      count.textContent = items.length ? items.length + (items.length === 1 ? ' title' : ' titles') : '';
      if (!items.length) {
        if (requests) status.append('No requests yet. ', el('a', { class: 'good', href: '#/watch/discover' }, 'Discover titles ›'));
        else status.textContent = query ? 'No matching titles.' : 'No titles here yet.';
      }
    } catch {
      if (!box.isConnected || generation !== ticket) return;
      status.replaceChildren(requests ? 'Could not refresh your requests. ' : 'Could not load titles. ',
        el('button', { class: 'ghost', onclick: () => load(refresh) }, 'Try again'));
    }
    scheduleRefresh();
  }
  return load();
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
  const retry = el('button', { class: 'btn outline', hidden: true }, 'Retry');
  const jump = el('span');
  const titles = [];
  const search = el('input', { type: 'search', value: state.query, placeholder: 'Search ' + title.toLowerCase(), 'aria-label': 'Search ' + title.toLowerCase() });
  const filters = el('select', { class: 'v-select', 'aria-label': 'Filters' },
    [['all', 'Filters: All'], ['unwatched', 'Unwatched'], ['recent', 'Recent']].map(([value, name]) => el('option', { value, selected: value === state.filter }, name)));
  const box = el('section', { class: 'v-page v-catalog' },
    el('div', { class: 'v-sec-head' }, el('h1', {}, title), count),
    el('div', { class: 'v-catalog-tools' }, search, filters, jump), grid, status, retry);
  ctx.show(box);
  let request = 0;
  let timer;
  ctx.onLeave(() => { request++; clearTimeout(timer); });
  async function load(offset = 0) {
    if (!offset) {
      titles.length = 0;
      grid.replaceChildren();
      jump.replaceChildren();
      count.textContent = '';
    }
    const ticket = ++request;
    retry.hidden = true;
    status.hidden = false;
    status.textContent = 'Loading…';
    const params = new URLSearchParams({ q: state.query, sort: state.filter === 'recent' ? 'added' : 'title',
      limit: '180', offset: String(offset), unwatched: state.filter === 'unwatched' ? '1' : '0' });
    try {
      const page = await ctx.api('/api/video/' + (kind === 'movie' ? 'movies?' : 'shows?') + params);
      if (!box.isConnected || ticket !== request) return;
      const next = page.offset + page.limit;
      if (page.offset !== offset || !Number.isSafeInteger(next) || next <= offset) throw new Error('Invalid catalog offset');
      grid.append(...page.items.map(item => posterCard(item)));
      titles.push(...page.items.map(posterTitle));
      count.textContent = (state.filter === 'unwatched' ? titles.length : page.total) + (kind === 'movie' ? ' movies' : ' shows');
      if (next < page.total) return load(next);
      if (state.filter !== 'recent') {
        const picker = ctx.letterPicker(grid, titles);
        if (picker) jump.append(picker);
      }
      status.textContent = titles.length ? '' : 'No matching titles.';
      status.hidden = !!titles.length;
    } catch {
      if (!box.isConnected || ticket !== request) return;
      status.textContent = 'Could not load titles.';
      retry.hidden = false;
      retry.onclick = () => load(offset);
    }
  }
  search.addEventListener('input', () => {
    state.query = search.value;
    request++;
    retry.hidden = true;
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
  const pinStatus = el('span', { class: 'muted', role: 'status' });
  const pinBtn = el('button', {
    type: 'button',
    class: `v-chip ${pinned ? 'on' : ''}`,
    'aria-pressed': String(pinned),
    onclick: async () => {
      const nextPinned = !pinned;
      const cur = prefs.homeRows || [];
      const nextRows = nextPinned ? [...new Set([...cur, id])].slice(0, 6) : cur.filter(x => x !== id);
      pinBtn.disabled = true;
      pinStatus.textContent = '';
      try {
        await ctx.api('/api/video/prefs', { method: 'PUT', body: { ...prefs, homeRows: nextRows } });
        prefs.homeRows = nextRows;
        pinned = nextPinned;
        pinBtn.classList.toggle('on', pinned);
        pinBtn.setAttribute('aria-pressed', String(pinned));
        pinBtn.textContent = pinned ? 'Pinned to Theater' : 'Pin to Theater';
      } catch (e) {
        pinStatus.textContent = e?.message || 'Could not update pin preference.';
      } finally {
        pinBtn.disabled = false;
      }
    },
  }, pinned ? 'Pinned to Theater' : 'Pin to Theater');

  ctx.show(el('div', { class: 'v-page' },
    el('a', { class: 'muted', href: '#/watch/collections' }, '‹ Collections'),
    el('div', { class: 'v-head' },
      el('h1', {}, d.collection.title),
      el('div', { class: 'muted' }, `${d.items.length} titles`),
    ),
    el('div', { class: 'v-chips' }, pinBtn, pinStatus),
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
  const origin = ctx.discoverFilters?.returnBrowse?.tab;
  const back = { home: 'Home', movies: 'Movies', tv: 'TV shows', list: 'My List', discover: 'Discover', requests: 'Requests' }[origin];
  ctx.setWatchTab('');
  ctx.show(el('p', { class: 'muted' }, 'Loading…'));
  const [d, prefs, cinema] = await Promise.all([
    ctx.api(`/api/video/items/${encodeURIComponent(id)}`),
    ctx.api('/api/video/prefs').catch(() => ({ spoilerBlur: true, autoSkipIntro: false, autoNextEpisode: true })),
    ctx.preview ? ctx.api('/api/video/cinema/' + encodeURIComponent(id)).catch(() => null) : null,
  ]);
  // Preserve local/sidecar descriptions and genres ahead of remote enrichment.
  if (cinema) {
    if (!d.summary) d.summary = cinema.summary || '';
    if (!d.genres?.length) d.genres = cinema.genres || [];
  }
  ctx.setWatchTab(d.kind === 'show' || d.kind === 'episode' ? 'tv' : 'movies');

  let selectedVersion = ctx.preview ? '' : d.versions?.[0]?.id || '';
  const metaParts = [
    d.year > 0 ? String(d.year) : '',
    d.contentRating,
    ctx.preview ? cinema?.rating : '',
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
  if (ctx.preview && ctx.acquisition && d.kind === 'show' && d.id.startsWith('show:tmdb:')) {
    const { followButton, openTitle } = await import('/theater-extras.js?v=5');
    const source = { kind: 'show', tmdb: d.id.split(':').pop(), title: d.title, year: d.year,
      poster: d.poster, backdrop: d.backdrop, overview: d.summary, status: 'available', playId: d.id };
    let follow = followButton(ctx, source);
    extras.append(follow, el('button', { class: 'btn outline', type: 'button',
      onclick: () => openTitle(ctx, source, current => {
        Object.assign(source, current);
        const next = followButton(ctx, source);
        follow.replaceWith(next);
        follow = next;
      }) }, 'Season availability'));
  }
  if (d.kind === 'show' && cinema?.next) {
    const next = cinema.next;
    const resume = !next.watched && next.positionMs > 0;
    const episode = next.seasonNum != null ? `S${next.seasonNum} E${next.episodeNum}` : next.title;
    actions.appendChild(el('a', { class: 'btn primary', href: '#/watch/play/' + encodeURIComponent(next.id) + '?start=' + (resume ? next.positionMs : 0) }, resume ? 'Resume · ' + episode : 'Play · ' + episode));
    if (resume) actions.appendChild(el('a', { class: 'btn outline', href: '#/watch/play/' + encodeURIComponent(next.id) + '?start=0' }, 'Start over'));
  }
  if (cinema?.trailer) {
    try {
      const url = new URL(cinema.trailer);
      if (url.protocol === 'https:' && ['youtube.com', 'www.youtube.com', 'youtu.be', 'm.youtube.com'].includes(url.hostname))
        actions.appendChild(el('a', { class: 'btn outline', href: url.href, target: '_blank', rel: 'noopener noreferrer' }, 'Watch trailer ↗'));
    } catch { /* Invalid links are omitted. */ }
  }
  if (cinema) {
    const dismiss = el('button', { class: 'btn outline', type: 'button', 'aria-pressed': String(!!cinema.dismissed) }, cinema.dismissed ? 'Restore to suggestions' : 'Hide from suggestions');
    const status = el('span', { class: 'muted', role: 'status' });
    dismiss.onclick = async () => {
      dismiss.disabled = true;
      try {
        await ctx.api('/api/video/dismissed/' + encodeURIComponent(d.showId || d.id), { method: 'PUT', body: { dismissed: !cinema.dismissed } });
        cinema.dismissed = !cinema.dismissed;
        dismiss.textContent = cinema.dismissed ? 'Restore to suggestions' : 'Hide from suggestions';
        dismiss.setAttribute('aria-pressed', String(cinema.dismissed));
        status.textContent = cinema.dismissed ? 'Hidden from suggestions.' : 'Restored to suggestions.';
      } catch { status.textContent = 'Could not update this preference. Try again.'; }
      finally { dismiss.disabled = false; }
    };
    extras.append(dismiss, status);
  }
  if (d.kind === 'movie' || d.kind === 'episode') {
    const started = !d.place?.watched && !d.place?.finished && (d.place?.positionMs || 0) > 0;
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
          [...(ctx.preview ? [el('option', {value: ''}, 'Automatic · device and quality')] : []),
            ...d.versions.map(v => el('option', { value: v.id }, [v.label, v.container?.toUpperCase(), !ctx.preview && v.audioCodec?.toUpperCase()].filter(Boolean).join(' · ')))]));
      } else {
        const v = d.versions[0];
        options.appendChild(el('p', { class: 'muted' }, [v.label, v.container?.toUpperCase(), v.audioCodec?.toUpperCase()].filter(Boolean).join(' · ')));
      }
      extras.appendChild(options);
    }
    if (started) {
      actions.appendChild(el('button', {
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

  if (ctx.preview && (d.kind !== 'episode' || d.showId)) {
    const path = '/api/video/my-list/' + encodeURIComponent(d.kind === 'episode' ? d.showId : d.id);
    const button = el('button', { class: 'btn outline', type: 'button' }, 'My List');
    const status = el('span', { role: 'status', class: 'muted' });
    let saved;
    const refresh = async () => {
      button.disabled = true;
      status.textContent = '';
      try {
        const state = await ctx.api(path, saved === undefined ? {} : { method: 'PUT', body: { saved: !saved } });
        saved = state.saved;
        button.textContent = saved ? '✓ In My List' : '+ My List';
        button.setAttribute('aria-pressed', String(saved));
      } catch {
        status.textContent = 'My List unavailable. Try again.';
      } finally { button.disabled = false; }
    };
    button.onclick = refresh;
    actions.append(button, status);
    void refresh();
  }
  const backLink = el('a', { class: 'v-detail-back', href: back ? (origin === 'home' ? '#/watch' : '#/watch/' + origin) :
    d.kind !== 'movie' ? '#/watch/tv' : '#/watch/movies', onclick: event => {
      if (ctx.watchParent && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) {
        event.preventDefault();
        ctx.goBack(ctx.watchParent);
      }
    } }, '‹ ' + (ctx.watchParent?.startsWith('#/watch/item/') ? 'Previous title' : back || (d.kind !== 'movie' ? 'TV shows' : 'Movies')));
  const box = el('div', { class: ctx.preview ? 'v-page v-detail t-preview-detail' : 'v-page v-detail' }, backLink, hero);
  const summary = d.summary ? el('p', { class: 'v-summary' }, d.summary) : null;
  if (ctx.preview) {
    const copy = hero.querySelector('.v-hero-inner');
    if (summary) copy.append(summary);
    copy.append(actions);
  } else {
    box.append(actions);
    if (summary) box.append(summary);
  }
  const info = el('section', { class: 'v-title-info' });
  if (d.genres?.length) info.append(el('div', { class: 'muted v-genres' }, d.genres.join(' · ')));
  if (extras.children.length) info.append(extras);
  const related = el('section', { class: 'v-title-related' });
  const panels = [];
  const state = ctx.discoverFilters;
  const fromAction = state?.detailAction?.id === d.id ? state.detailAction : null;
  if (state) delete state.detailAction;
  actions.addEventListener('click', event => {
    const link = event.target.closest('a, button');
    if (state && link && (link.getAttribute('href')?.startsWith('#/watch/play/') || link.tagName === 'BUTTON' && !link.hasAttribute('aria-pressed'))) {
      state.detailAction = { id: d.id, index: [...actions.querySelectorAll('a, button')].indexOf(link) };
    }
  }, true);
  if (fromAction) requestAnimationFrame(() => {
    if (box.isConnected && !box.contains(document.activeElement)) actions.querySelectorAll('a, button')[fromAction.index]?.focus();
  });
  actions.addEventListener('keydown', event => {
    if (!['ArrowLeft', 'ArrowRight'].includes(event.key)) return;
    event.preventDefault();
    const items = [...actions.querySelectorAll('a, button')].filter(n => !n.disabled);
    items[items.indexOf(event.target) + (event.key === 'ArrowRight' ? 1 : -1)]?.focus();
  });

  if (d.kind === 'show' && d.seasons?.length) {
    const returning = state?.episodeOrigin?.show === d.id ? state.episodeOrigin : null;
    if (state) delete state.episodeOrigin;
    let activeSeason = (d.seasons.find(s => s.seasonNum === (returning?.season ?? cinema?.next?.seasonNum))
      || d.seasons.find(s => s.seasonNum > 0) || d.seasons[0]).seasonNum;
    let seasonTicket = 0;
    const episodeFocus = new Map();
    if (cinema?.next) episodeFocus.set(cinema.next.seasonNum, cinema.next.id);
    if (returning) episodeFocus.set(returning.season, returning.id);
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

    const selectedSeason = () => seasonBar.querySelector('[aria-pressed="true"]');
    const episodeRows = () => [...epHost.querySelectorAll('.v-ep-card')];
    seasonBar.addEventListener('keydown', event => {
      const buttons = [...seasonBar.querySelectorAll('button')];
      const i = buttons.indexOf(event.target);
      const key = event.key;
      if (!['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(key)) return;
      event.preventDefault();
      if (key === 'ArrowDown') {
        const rows = episodeRows();
        const row = rows.find(n => n.dataset.episode === episodeFocus.get(activeSeason)) || rows[0];
        row?.querySelector('.v-ep-title')?.focus();
      } else if (key === 'ArrowUp') actions.querySelector('a, button')?.focus();
      else (key === 'Home' ? buttons[0] : key === 'End' ? buttons.at(-1) :
        buttons[i + (key === 'ArrowRight' ? 1 : -1)])?.focus();
    });
    epHost.addEventListener('focusin', event => {
      const row = event.target.closest('.v-ep-card');
      if (row) episodeFocus.set(activeSeason, row.dataset.episode);
    });
    epHost.addEventListener('keydown', event => {
      const row = event.target.closest('.v-ep-card');
      if (!row || !['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Escape'].includes(event.key)) return;
      event.preventDefault();
      if (event.key === 'Escape') { selectedSeason()?.focus(); return; }
      if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
        const controls = [...row.querySelectorAll('a, button')];
        controls[controls.indexOf(event.target) + (event.key === 'ArrowRight' ? 1 : -1)]?.focus();
        return;
      }
      const rows = episodeRows(), i = rows.indexOf(row);
      if (i === 0 && event.key === 'ArrowUp') selectedSeason()?.focus();
      else rows[i + (event.key === 'ArrowDown' ? 1 : -1)]?.querySelector('.v-ep-title')?.focus();
    });


    async function loadSeason(sNum) {
      const ticket = ++seasonTicket;
      const hadFocus = seasonBar.contains(document.activeElement);
      const changingBlur = document.activeElement === blurToggle;
      activeSeason = sNum;
      seasonBar.replaceChildren(
        ...d.seasons.map(s => el('button', {
          class: `v-chip ${s.seasonNum === activeSeason ? 'on' : ''}`,
          'aria-pressed': String(s.seasonNum === activeSeason),
          onclick: () => loadSeason(s.seasonNum),
        }, s.title)),
        blurToggle,
      );
      if (hadFocus) (changingBlur ? blurToggle : selectedSeason())?.focus();
      epHost.replaceChildren(el('p', { class: 'muted' }, 'Loading episodes…'));
      const eps = await ctx.api(`/api/video/shows/${encodeURIComponent(d.id)}/seasons/${sNum}`);
      if (ticket !== seasonTicket) return;
      epHost.replaceChildren(...eps.map(ep => {
        const hide = prefs.spoilerBlur && !ep.watched && (ep.positionMs || 0) <= 0 && !revealedEps.has(ep.id);
        const startAt = !ep.watched && ep.positionMs > 0 ? ep.positionMs : 0;
        const thumb = el('div', { class: `v-ep-thumb ${hide ? 'v-blurred' : ''}` }, artImg(ep.still || d.backdrop, 360, 'v-thumb-img', `E${ep.episodeNum}`));
        if (ep.watched) thumb.appendChild(el('span', { class: 'v-check' }, '✓'));
        else if (ep.percent > 0 && ep.percent < 100) thumb.appendChild(el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${ep.percent}%` })));
        const remember = event => {
          const link = event.target.closest('a');
          if (state && link) state.episodeOrigin = { show: d.id, id: ep.id, season: sNum,
            action: [...event.currentTarget.querySelectorAll('a')].indexOf(link) };
        };
        return el('article', { class: 'v-ep-card', 'data-episode': ep.id, 'data-resume': cinema?.next?.id === ep.id, onclick: remember },
          el('a', { class: 'v-ep-link', href: `#/watch/play/${encodeURIComponent(ep.id)}?start=${startAt}` }, thumb),
          el('div', { class: 'v-ep-body' },
            el('div', { class: 'v-ep-top' },
              el('a', { class: 'v-ep-title', href: `#/watch/play/${encodeURIComponent(ep.id)}?start=${startAt}` }, `${ep.episodeNum}. ${ep.title}`),
              ep.durationMs ? el('span', { class: 'muted' }, fmtDur(ep.durationMs)) : null,
            ),
            ep.watched ? el('span', { class: 'v-progress-label' }, 'Watched') :
              ep.positionMs > 0 && ep.durationMs > ep.positionMs ? el('span', { class: 'v-progress-label' }, fmtDur(ep.durationMs - ep.positionMs) + ' left') :
              cinema?.next?.id === ep.id ? el('span', { class: 'v-progress-label' }, 'Up next') : null,
            startAt ? el('a', { class: 'v-ep-restart', href: '#/watch/play/' + encodeURIComponent(ep.id) + '?start=0' }, 'Start over') : null,
            hide
              ? el('button', { class: 'v-reveal muted', onclick: event => {
                revealedEps.add(ep.id);
                const body = event.currentTarget.closest('.v-ep-body');
                event.currentTarget.remove();
                if (ep.summary) body.appendChild(el('p', { class: 'muted v-ep-desc' }, ep.summary));
                const row = body.closest('.v-ep-card');
                row.querySelector('.v-ep-thumb')?.classList.remove('v-blurred');
                row.querySelector('.v-ep-title')?.focus();
              } }, 'Synopsis hidden · Click to reveal')
              : (ep.summary ? el('p', { class: 'muted v-ep-desc' }, ep.summary) : null),
          ),
        );
      }));
    }

    panels.push(['Episodes', el('section', { class: 'v-title-episodes' }, seasonBar, epHost)]);
    await loadSeason(activeSeason);
    if (returning) requestAnimationFrame(() => {
      if (!box.isConnected || box.contains(document.activeElement)) return;
      const row = [...epHost.querySelectorAll('.v-ep-card')].find(n => n.dataset.episode === returning.id);
      const target = row?.querySelectorAll('a')[returning.action] || row?.querySelector('.v-ep-title') || selectedSeason();
      target?.focus({ preventScroll: true });
      target?.scrollIntoView({ block: 'center', inline: 'nearest' });
    });
  }
  if (ctx.preview) {
    const directors = cinema?.directors?.length ? cinema.directors : d.directors || [];
    if (directors.length) info.appendChild(el('p', { class: 'v-cinema-directors muted' }, 'Directed by ' + directors.join(', ')));
    const cast = cinema?.cast?.length ? cinema.cast : (d.cast || []).map(name => ({ name }));
    if (cast.length) info.appendChild(el('section', { class: 'v-cinema-section' }, el('h2', {}, 'Cast'),
      el('div', { class: 'v-cast-rail' }, cast.map(person => el('article', { class: 'v-cast-person' },
        person.photo ? el('img', { class: 'v-cast-photo', src: person.photo, alt: '', loading: 'lazy', onerror: e => e.target.hidden = true }) : el('div', { class: 'v-cast-photo v-cast-placeholder', 'aria-hidden': 'true' }, person.name?.slice(0, 1) || ''),
        el('strong', {}, person.name || ''), person.role ? el('span', { class: 'muted' }, person.role) : null)))));
    for (const [title, items] of [[cinema?.collection || 'In this franchise', cinema?.franchise], ['More Like This', cinema?.related]]) {
      const others = items?.filter(item => item.id !== d.id) || [];
      if (others.length) related.appendChild(el('section', { class: 'v-cinema-section' }, el('h2', {}, title), el('div', { class: 'v-rail' }, others.map(item => posterCard(item)))));
    }
  }
  if (related.children.length) panels.push(['More like this', related]);
  if (info.children.length) panels.push(['Details', info]);
  if (panels.length) {
    const tabs = el('div', { class: 'v-title-tabs', role: 'group', 'aria-label': 'Title sections' });
    const buttons = panels.map(([name, panel], i) => {
      panel.setAttribute('id', 'title-panel-' + i);
      return el('button', { type: 'button', 'aria-controls': 'title-panel-' + i, onclick: () => select(i) }, name);
    });
    function select(index) {
      panels.forEach(([, panel], i) => {
        panel.hidden = index !== i;
        buttons[i].setAttribute('aria-pressed', String(index === i));
      });
    }
    tabs.append(...buttons);
    box.append(tabs, ...panels.map(([, panel]) => panel));
    select(0);
    tabs.addEventListener('keydown', event => {
      const i = buttons.indexOf(event.target);
      const panel = panels.find(([, p]) => !p.hidden)?.[1];
      if (event.key === 'ArrowUp') actions.querySelector('a, button')?.focus();
      else if (event.key === 'ArrowDown') (panel?.querySelector('[aria-pressed="true"]') || panel?.querySelector('a, button, summary'))?.focus();
      else if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') buttons[i + (event.key === 'ArrowRight' ? 1 : -1)]?.focus();
      else return;
      event.preventDefault();
    });
    box.addEventListener('keydown', event => {
      if (event.defaultPrevented || event.target.closest('select, input, details[open]')) return;
      const section = panels.find(([, panel]) => panel.contains(event.target));
      const selected = tabs.querySelector('[aria-pressed="true"]');
      if (event.key === 'Escape') {
        event.preventDefault();
        if (section) selected?.focus();
        else if (tabs.contains(event.target)) actions.querySelector('a, button')?.focus();
        else backLink.click();
      } else if (event.key === 'ArrowDown' && actions.contains(event.target)) {
        event.preventDefault(); selected?.focus();
      }
    });
  }
  ctx.show(box);
}


// ---------------------------------------------------------------- Web Cinema Player

async function openPlayer(rawId, ctx, transition = null) {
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
  const skippedIntros = new Set();
  let speed = 1.0;

  let hls = null;
  let pb = null;
  const openedToken = ctx.token ? ctx.token() : '';
  let lastSavedPos = 0;
  let lastServerUpdated = 0;
  let unresolvedConflict = false;
  let askingConflict = false;
  let positionDirty = false;
  let resumeApplied = false;
  let pendingApplyResume = null;
  let hideTimer = null;
  let hbTimer = null;
  let upNextDismissed = false;
  let closed = false;
  let streamGeneration = 0;
  let starting = false;
  let fallbackUsed = false;
  let subtitleGeneration = 0;
  let activeText = null, pendingText = null;
  let subtitleRetryAt = 0;
  let subtitleMessage = '';
  let subtitleTimer = null;
  let diagnosticsTimer = null;
  let diagnosticsGeneration = 0;
  let infoUI = null;
  let serverDiagnostics = null;
  let throughputBps = 0;
  let scrubbing = false, seekPreviewTimer = null, seekPreviewGeneration = 0;
  let trickplayManifest = null, trickplayPromise = null, trickplayPath = null;
  let markerTimer = null, markerGeneration = 0;
  let actualEnd = false, completionSent = false, navigatingNext = false;
  let positionQueue = Promise.resolve();
  let countdownTimer = null, countdownRemaining = null, countdownLast = 0;
  let stillPrompted = false, episodeRun = 0;
  try { if (qp.get('autonext') === '1') episodeRun = Math.max(0, Math.min(100, Number(sessionStorage.getItem('unison-episode-run')) || 0)); } catch { /* Storage may be unavailable. */ }


  const [detail, basePreferences, profile] = transition?.metadata || await Promise.all([
    ctx.api(`/api/video/items/${encodeURIComponent(itemId)}`),
    ctx.api('/api/video/prefs').catch(() => ({ autoNextEpisode: false })),
    ctx.preview ? ctx.api('/api/video/profile').catch(() => ({})) : Promise.resolve({}),
  ]);
  const preferences = { ...basePreferences, ...profile };
  if (ctx.preview && ['original', 'adaptive', '1080p', '720p', '480p'].includes(preferences.quality)) quality = preferences.quality;

  if (!qp.has('start')) startMs = detail.place?.finished || detail.place?.watched ? 0 : (detail.place?.positionMs || 0);
  startMs = Number.isFinite(startMs) ? Math.max(0, startMs) : 0;
  lastSavedPos = startMs;
  lastServerUpdated = detail.place?.updated || 0;
  const displayTitle = detail.kind === 'episode' && detail.showTitle
    ? `${detail.showTitle} · S${detail.seasonNum} E${detail.episodeNum}`
    : detail.title;
  const displaySub = detail.kind === 'episode' ? detail.title : (detail.year > 0 ? String(detail.year) : '');

  const host = transition?.host || el('div', { class: 'vp-host' });
  const stage = el('div', { class: 'vp-stage', role: 'region', 'aria-label': 'Video player' });
  const video = el('video', { class: 'vp-video', playsinline: true, crossorigin: 'use-credentials', 'aria-label': displayTitle });
  if (ctx.preview) {
    stage.dataset.subtitleFont = ['sans', 'serif', 'mono'].includes(preferences.subtitleFont) ? preferences.subtitleFont : 'sans';
    stage.dataset.subtitleColor = ['yellow', 'cyan'].includes(preferences.subtitleColor) ? preferences.subtitleColor : 'white';
    stage.dataset.subtitleBackground = ['none', 'black'].includes(preferences.subtitleBackground) ? preferences.subtitleBackground : 'shadow';
    stage.style.setProperty('--vp-subtitle-size', Math.max(75, Math.min(175, Number(preferences.subtitleSize) || 100)) + '%');
  }
  const leavePlayer = () => {
    close();
    const fallback = detail.showId
      ? `#/watch/item/${encodeURIComponent(detail.showId)}`
      : `#/watch/item/${encodeURIComponent(itemId)}`;
    if (ctx.goBack) ctx.goBack(fallback);
    else location.hash = fallback;
  };
  const topBar = el('div', { class: 'vp-top' });
  const backBtn = playerButton('back', 'Back', leavePlayer);
  const titleEl = el('div', { class: 'vp-titles' },
    el('div', { class: 'vp-title' }, displayTitle),
    displaySub && displaySub !== displayTitle ? el('div', { class: 'vp-sub' }, displaySub) : null,
  );
  const nextBtn = playerButton('next', 'Next episode', () => {
    if (pb?.nextEpisode) playNext(pb.nextEpisode);
  }, { hidden: true });
  const fullBtn = playerButton('fullscreen', 'Toggle fullscreen', toggleFullscreen);
  topBar.append(backBtn, titleEl);

  const skipBtn = el('button', { class: 'vp-skip', hidden: true }, 'Skip Intro ›');
  const statusPill = el('div', { class: 'vp-status', role: 'status' }, 'Starting playback…');
  const upNextBox = el('section', { class: 'vp-upnext', 'aria-label': 'Next episode', hidden: true });
  const endCard = el('section', { class: 'vp-end', hidden: true, 'aria-label': 'Playback complete' });
  const sidePanel = el('aside', { class: 'vp-panel', id: 'vp-panel', 'aria-label': 'Player settings', hidden: true });

  const bottomBar = el('div', { class: 'vp-bottom' });
  const elapsedEl = el('span', { class: 'vp-time' }, '00:00');
  const remEl = el('span', { class: 'vp-time' }, '-00:00');
  const scrub = el('input', { type: 'range', min: 0, max: 1000, value: 0, class: 'vp-scrub', 'aria-label': 'Playback position', title: 'Seek with arrow keys; hold Shift for 30 seconds' });
  const chapterTicks = el('div', { class: 'vp-chapter-ticks', 'aria-hidden': 'true' });
  let seekImage = el('img', { class: 'vp-seek-image', alt: '', hidden: true });
  const seekTime = el('strong', { class: 'vp-seek-time' });
  const seekChapter = el('span', { class: 'vp-seek-chapter' });
  const seekPreview = el('div', { class: 'vp-seek-preview', hidden: true, 'aria-hidden': 'true' }, seekImage, seekTime, seekChapter);
  const rail = el('div', { class: 'vp-rail' }, chapterTicks, scrub, seekPreview);
  const chaptersBtn = el('button', { class: 'vp-choice', hidden: true, onclick: () => togglePanel('chapters') }, 'Chapters');
  const playBtn = playerButton('pause', 'Pause', togglePlay);
  const muteBtn = playerButton('sound', 'Mute audio', () => { video.muted = !video.muted; }, { 'aria-pressed': 'false' });
  const volume = el('input', { class: 'vp-volume', type: 'range', min: 0, max: 1, step: 0.05, value: 1, 'aria-label': 'Volume', oninput: () => { video.volume = Number(volume.value); video.muted = video.volume === 0; } });
  video.addEventListener('volumechange', () => {
    const muted = video.muted || video.volume === 0;
    setPlayerIcon(muteBtn, muted ? 'muted' : 'sound', muted ? 'Unmute audio' : 'Mute audio');
    muteBtn.setAttribute('aria-pressed', String(muted));
    volume.value = String(video.muted ? 0 : video.volume);
  });
  const panelAttrs = { 'aria-controls': 'vp-panel', 'aria-expanded': 'false' };
  const ccBtn = playerButton('captions', 'Audio & Subtitles', () => togglePanel('tracks'), panelAttrs);
  const moreBtn = playerButton('more', 'More options', () => togglePanel('more'), panelAttrs);
  const infoBtn = el('button', { class: 'vp-choice', onclick: () => togglePanel('info') }, 'Playback info');
  const subtitleStatus = el('div', { class: 'vp-subtitle-status', role: 'status', 'aria-live': 'polite', hidden: true });
  const qualBtn = el('button', { class: 'vp-choice', onclick: () => togglePanel('quality') }, qualityLabel());
  bottomBar.append(
    el('div', { class: 'vp-scrub-row' }, elapsedEl, rail, remEl),
    el('div', { class: 'vp-controls' },
      el('div', { class: 'vp-controls-left' },
        playBtn,
        playerButton('rewind', 'Rewind 10 seconds', () => seekBy(-10)),
        playerButton('forward', 'Forward 10 seconds', () => seekBy(10)),
        muteBtn, volume,
      ),
      el('div', { class: 'vp-controls-right' }, nextBtn, ccBtn, moreBtn, fullBtn),
    ),
  );

  stage.append(video, statusPill, subtitleStatus, topBar, skipBtn, upNextBox, sidePanel, bottomBar, endCard);
  host.replaceChildren(stage);
  if (!transition) ctx.show(host);
  let unregister;
  let endRendered = false;
  function replay() {
    if (navigatingNext) return;
    episodeRun = 0;
    actualEnd = completionSent = endRendered = upNextDismissed = stillPrompted = false;
    endCard.hidden = upNextBox.hidden = true;
    stage.classList.remove('vp-finished');
    stopCountdown();
    video.currentTime = 0;
    playBtn.focus();
    video.play().catch(showChrome);
  }
  function finishScreen() {
    if (endRendered || closed || !sidePanel.hidden || askingConflict) return;
    endRendered = true;
    stopCountdown(false);
    upNextBox.hidden = skipBtn.hidden = true;
    const next = pb?.nextEpisode;
    const parent = ctx.watchParent;
    const destination = parent?.startsWith('#/watch/item/') ? 'details' :
      ({ home: 'Home', movies: 'Movies', tv: 'TV shows', list: 'My List', discover: 'Discover', requests: 'Requests' })[ctx.discoverFilters?.returnBrowse?.tab];
    const back = ctx.discoverFilters?.episodeOrigin ? 'Back to episodes' : destination ? 'Back to ' + destination : 'Go back';
    const go = el('button', { class: 'vp-pill' + (next ? '' : ' primary'), onclick: leavePlayer }, back);
    endCard.replaceChildren(...[
      detail.backdrop && isPreview() ? artImg(detail.backdrop, 1280, 'vp-end-art') : null,
      el('div', { class: 'vp-next-eyebrow' }, next ? 'UP NEXT' : 'FINISHED', el('span', { class: 'vp-next-countdown' })),
      el('h2', {}, next ? next.title : displayTitle),
      next ? el('p', { class: 'vp-next-meta' }, `${detail.showTitle || ''} · S${next.seasonNum} E${next.episodeNum}`) : null,
      el('div', { class: 'vp-end-actions' },
        next ? el('button', { class: 'vp-pill primary', onclick: () => playNext(next) }, 'Play next') : null,
        go, el('button', { class: 'vp-pill', onclick: replay }, 'Replay')),
    ].filter(Boolean));
    endCard.hidden = false;
    stage.classList.add('vp-finished');
    endCard.querySelector('button')?.focus();
    if (next) syncCountdown();
  }

  function showChrome(event) {
    if (event?.type === 'focusin' && !endRendered && !video.paused && !upNextBox.hidden && upNextBox.contains(document.activeElement)) {
      if (stage.classList.contains('vp-idle')) return;
    }
    stage.classList.remove('vp-idle');
    clearTimeout(hideTimer);
    if (endRendered) return;
    if (!video.paused && sidePanel.hidden && !scrubbing) {
      hideTimer = setTimeout(() => {
        const focused = stage.querySelector(':focus-visible');
        if ((!focused || upNextBox.contains(focused)) && !scrubbing && sidePanel.hidden && !video.paused) stage.classList.add('vp-idle');
      }, 3200);
    }
  }
  stage.addEventListener('mousemove', showChrome);
  stage.addEventListener('pointerdown', showChrome);
  stage.addEventListener('focusin', showChrome);
  stage.addEventListener('focusout', showChrome);
  stage.addEventListener('click', e => {
    if (e.target === video) { togglePlay(); showChrome(); return; }
    const btn = e.target.closest?.('.vp-top button, .vp-bottom button');
    if (btn && e.detail > 0 && sidePanel.hidden && document.activeElement === btn) {
      btn.blur();
      showChrome();
    }
  });

  function togglePlay() {
    if (video.paused) video.play().catch(() => {});
    else video.pause();
  }
  function seekBy(sec) {
    if (starting) return;
    seekTo(Math.max(0, Math.min(video.duration || 1e9, (video.currentTime || 0) + sec)));
    showChrome();
  }
  function durationMs() {
    return Math.floor(Number.isFinite(video.duration) && video.duration > 0 ? video.duration * 1000 : (pb?.durationMs || detail.durationMs || 0));
  }
  function chapters() {
    return isPreview() ? (pb?.chapters || []).filter(c => Number.isFinite(c.startMs) && c.startMs >= 0).slice().sort((a, b) => a.startMs - b.startMs) : [];
  }
  function chapterAt(ms) {
    return chapters().find((c, index, all) => ms >= c.startMs && ms < (c.endMs > c.startMs ? c.endMs : (all[index + 1]?.startMs ?? Infinity)));
  }
  function nextWindow(ms, dur) {
    if (actualEnd && video.ended) return true;
    const credits = (pb?.markers || []).find(m => m.type === 'credits' && ms >= m.startMs && ms < m.endMs);
    if (credits) return credits.final === true;
    return dur > 20000 && dur - ms >= 0 && dur - ms <= 15000;
  }
  function seekTo(seconds) {
    if (starting || closed) return;
    if (!nextWindow(seconds * 1000, durationMs())) {
      if (upNextBox.contains(document.activeElement)) playBtn.focus();
      upNextBox.hidden = true;
      upNextDismissed = stillPrompted = false;
      stopCountdown();
    }
    video.currentTime = Math.max(0, seconds);
  }
  function updateChapters() {
    const all = chapters(), dur = durationMs();
    chaptersBtn.hidden = !all.length;
    chapterTicks.replaceChildren(...all.filter(c => c.startMs > 0 && c.startMs < dur).map(c =>
      el('span', { style: `left:${c.startMs * 100 / dur}%` })));
  }
  function hideSeekPreview() {
    clearTimeout(seekPreviewTimer);
    seekPreviewGeneration++;
    seekPreview.hidden = true;
    seekImage.onload = seekImage.onerror = null;
  }
  function previewSeek(ms, fraction = Number(scrub.value) / 1000) {
    if (!isPreview() || closed) return;
    const ticket = ++seekPreviewGeneration, generation = streamGeneration;
    clearTimeout(seekPreviewTimer);
    seekPreview.hidden = false;
    seekPreview.style.setProperty('--vp-preview-position', `${Math.max(0, Math.min(1, fraction)) * 100}%`);
    seekTime.textContent = fmtClock(ms);
    seekChapter.textContent = chapterAt(ms)?.title || '';
    seekImage.hidden = true;
    if (!trickplayPath) return;
    const path = trickplayPath;
    seekPreviewTimer = setTimeout(async () => {
      const current = () => !closed && ticket === seekPreviewGeneration && generation === streamGeneration && path === trickplayPath;
      try {
        if (!trickplayManifest) {
          if (!trickplayPromise) trickplayPromise = ctx.api(path);
          const manifest = await trickplayPromise;
          if (!current()) return;
          trickplayManifest = manifest;
        }
        if (!current()) return;
        const cue = (trickplayManifest.cues || []).find(c => ms >= c.startMs && ms < c.endMs);
        if (!cue || !Number.isInteger(cue.index) || cue.index < 0) return;
        const candidate = new Image();
        candidate.onload = () => {
          if (!current()) return;
          candidate.onload = null;
          candidate.className = 'vp-seek-image';
          candidate.alt = '';
          seekImage.replaceWith(candidate);
          seekImage = candidate;
        };
        candidate.src = mediaUrl(path.replace(/\/$/, '') + '/' + cue.index);
      } catch {
        if (current()) trickplayPromise = null;
      }
    }, 250);
  }
  function stopMarkerPolling() {
    markerGeneration++;
    clearTimeout(markerTimer);
  }
  function startMarkerPolling() {
    stopMarkerPolling();
    if (!isPreview() || (detail.kind !== 'episode' && !itemId.startsWith('ep:')) || !pb?.sessionId) return;
    const ticket = markerGeneration, sessionId = pb.sessionId;
    let polls = 0;
    const current = () => !closed && isPreview() && ticket === markerGeneration && pb?.sessionId === sessionId;
    const poll = async () => {
      if (!current()) return;
      polls++;
      let pending = true;
      try {
        const result = await ctx.api('/api/video/sessions/' + encodeURIComponent(sessionId) + '/markers');
        if (!current()) return;
        if (Array.isArray(result.markers)) pb.markers = result.markers;
        pending = result.pending === true;
        updateTimeline();
      } catch { /* Marker detection is optional; playback continues. */ }
      if (current() && pending && polls < 20) markerTimer = setTimeout(poll, 7000);
    };
    markerTimer = setTimeout(poll, 5000);
  }
  function toggleFullscreen() {
    if (!document.fullscreenElement) host.requestFullscreen?.().catch(() => {});
    else document.exitFullscreen?.().catch(() => {});
  }

  function browserCaps() {
    const supports = type => !!video.canPlayType(type);
    // Never advertise Matroska: support for an MKV file is not reliable.
    const containers = [];
    if (supports('video/mp4')) containers.push('mp4');
    if (supports('video/webm')) containers.push('webm');
    const videoCodecs = ['h264'];
    if (supports('video/webm; codecs="vp9"')) videoCodecs.push('vp9');
    if (supports('video/mp4; codecs="av01.0.04M.08"')) videoCodecs.push('av1');
    if (supports('video/mp4; codecs="av01.0.08M.10"')) videoCodecs.push('av1-10');
    if (supports('video/mp4; codecs="hvc1.1.6.L93.B0"')) videoCodecs.push('hevc');
    if (supports('video/mp4; codecs="hvc1.2.4.L153.B0"')) videoCodecs.push('hevc10');
    const audioCodecs = ['aac'];
    if (supports('audio/webm; codecs="opus"')) audioCodecs.push('opus');
    if (supports('audio/mpeg')) audioCodecs.push('mp3');
    if (supports('audio/flac')) audioCodecs.push('flac');
    // Codec support alone does not prove that the output device supports surround.
    const caps = { platform: 'web', containers, videoCodecs, audioCodecs, maxAudioChannels: 2, nativeSubtitles: ['vtt', 'webvtt'] };
    if (ctx.preview && !versionId && navigator.connection?.saveData) caps.maxBitrateKbps = 2500;
    if (ctx.preview && !versionId && quality === 'adaptive' && navigator.connection?.downlink > 0)
      caps.maxBitrateKbps = Math.min(caps.maxBitrateKbps || 100000, Math.round(navigator.connection.downlink * 800));
    if (ctx.preview && preferences.hdrMode !== 'sdr' && window.matchMedia?.('(video-dynamic-range: high)').matches &&
        (videoCodecs.includes('hevc10') || videoCodecs.includes('av1-10'))) caps.hdr = 'hdr10';
    return caps;
  }

  // Keep every media URL on the authenticated local API.
  function mediaUrl(path) {
    const url = new URL(path, location.origin);
    if (!path?.startsWith('/api/video/') || url.origin !== location.origin) throw new Error('Invalid playback URL');
    return url.href;
  }
  function isPreview() { return pb?.playbackInfo?.backend === 'preview'; }
  function playbackModeLabel() {
    if (isPreview()) {
      return { direct: 'Direct Play', remux: 'Remux · original video and audio', audio: 'Audio conversion · original video', transcode: 'Video transcode · H.264 / AAC' }[pb.playbackInfo.mode] || 'Playback';
    }
    return pb?.mode === 'direct' ? 'Direct Play' : 'Transcode';
  }
  function fallbackPlayback(generation = streamGeneration) {
    if (closed || generation !== streamGeneration || !pb || fallbackUsed) return false;
    const mode = isPreview() ? pb.playbackInfo.mode : pb.mode;
    if (!['direct', 'remux', 'audio'].includes(mode)) return false;
    fallbackUsed = true;
    const positionMs = Math.max(0, Math.floor((video.currentTime || (pb.startMs || 0) / 1000) * 1000));
    quality = isPreview() && quality === 'original' ? 'adaptive' : '720p';
    // Invalidate old callbacks before tearing down their media/session.
    void startStream(positionMs, false);
    return true;
  }
  function selectedSubtitle() {
    const selected = subtitleStreamId ?? pb?.selectedSubtitleId;
    return (pb?.subtitleTracks || []).find(s => s.id === selected);
  }
  function isWebText(track) { return track?.codec === 'webvtt' && !!track.externalUrl; }
  function isWindowed(track) { return /\/window\.vtt$/.test(new URL(track.externalUrl, location.origin).pathname); }
  function subtitleFeedback(message = '') {
    subtitleMessage = message;
    subtitleStatus.textContent = message;
    subtitleStatus.hidden = !message;
    updateSubtitleLabel();
  }
  function qualityLabel() {
    const mode = quality === 'original' ? (ctx.preview ? 'Auto' : 'Original') : quality === 'adaptive' ? 'Adaptive' : quality;
    return 'Quality & speed · ' + mode;
  }
  function updateSubtitleLabel() {
    qualBtn.textContent = qualityLabel();
    const selected = selectedSubtitle();
    const label = selected ? selected.title || selected.language || 'On' : 'Off';
    ccBtn.setAttribute('aria-label', `Audio & Subtitles: ${label}${subtitleMessage ? '. ' + subtitleMessage : ''}`);
    ccBtn.title = 'Audio & ' + `Subtitles: ${label}`;
    ccBtn.classList.toggle('on', !!selected);
    ccBtn.setAttribute('aria-pressed', String(!!selected));
  }
  function removeText(slot) {
    if (!slot) return;
    clearTimeout(slot.timer);
    slot.element.onload = slot.element.onerror = null;
    slot.element.track.mode = 'disabled';
    slot.element.removeAttribute('src');
    slot.element.remove();
  }
  function clearPreviewText() {
    subtitleGeneration++;
    clearInterval(subtitleTimer);
    subtitleTimer = null;
    removeText(activeText);
    removeText(pendingText);
    activeText = pendingText = null;
    subtitleRetryAt = 0;
  }
  function applySubtitlePosition(track) {
    const line = { top: 12, middle: 50, bottom: 88 }[preferences.subtitlePosition] ?? 88;
    for (const cue of Array.from(track.cues || [])) {
      cue.snapToLines = false;
      cue.line = line;
      cue.lineAlign = 'center';
    }
  }
  function promoteText() {
    if (!pendingText?.ready) return;
    const old = activeText;
    activeText = pendingText;
    pendingText = null;
    applySubtitlePosition(activeText.element.track);
    activeText.element.track.mode = 'showing';
    removeText(old);
    subtitleFeedback();
  }
  function updatePreviewText(at) {
    if (starting && at === undefined) return;
    at = at ?? (video.currentTime || 0);
    if (closed || !isPreview() || pb.playbackInfo.subtitleMode === 'burn') return;
    const selected = selectedSubtitle();
    if (!isWebText(selected)) return;
    const windowed = isWindowed(selected);
    const minute = Math.floor(Math.max(0, at) / 60) * 60;
    const wanted = windowed ? minute : -1;
    if (pendingText?.minute === wanted && pendingText.ready) promoteText();
    const currentReady = activeText?.minute === wanted;
    const hasNext = (minute + 60) * 1000 < pb.durationMs;
    const target = currentReady && windowed && hasNext && at - minute >= 45 ? minute + 60 : wanted;
    if (activeText?.minute === target || pendingText?.minute === target || Date.now() < subtitleRetryAt) return;
    removeText(pendingText);
    pendingText = null;
    const generation = subtitleGeneration;
    let source;
    try {
      source = mediaUrl(selected.externalUrl);
      if (windowed) source += (source.includes('?') ? '&' : '?') + 'at=' + target;
    } catch {
      subtitleRetryAt = Date.now() + 10000;
      subtitleFeedback('This subtitle track is unavailable. Choose another track or Off.');
      return;
    }
    const element = el('track', { kind: 'subtitles', srclang: selected.language || 'und', label: selected.title || selected.language || 'Subtitles' });
    const slot = { element, minute: target, ready: false, timer: null };
    pendingText = slot;
    if (!currentReady) subtitleFeedback('Loading subtitles…');
    const failed = () => {
      if (closed || generation !== subtitleGeneration || pendingText !== slot) return;
      removeText(slot);
      pendingText = null;
      subtitleRetryAt = Date.now() + 10000;
      subtitleFeedback('Retrying subtitles… You can also choose another track or Off.');
    };
    element.onload = () => {
      if (closed || generation !== subtitleGeneration || pendingText !== slot) return;
      clearTimeout(slot.timer);
      slot.ready = true;
      applySubtitlePosition(element.track);
      const now = Math.floor(Math.max(0, video.currentTime || 0) / 60) * 60;
      if (!windowed || now === target) promoteText();
    };
    element.onerror = failed;
    slot.timer = setTimeout(failed, 20000);
    element.src = source;
    video.appendChild(element);
    // Hidden tracks load cues without displaying them; only the selected language is requested.
    element.track.mode = 'hidden';
  }
  function setupPreviewText(at) {
    clearPreviewText();
    subtitleFeedback();
    updateSubtitleLabel();
    if (isWebText(selectedSubtitle()) && pb.playbackInfo.subtitleMode !== 'burn') {
      updatePreviewText(at);
      subtitleTimer = setInterval(() => updatePreviewText(), 1000);
    }
  }
  function chooseSubtitle(id) {
    if (starting || closed) return;
    const wasBurn = pb?.playbackInfo?.subtitleMode === 'burn';
    subtitleStreamId = id;
    if (isPreview()) {
      const selected = selectedSubtitle();
      clearPreviewText();
      for (const track of video.textTracks) track.mode = 'disabled';
      subtitleFeedback();
      if (wasBurn || (selected && !isWebText(selected))) {
        subtitleFeedback('Switching subtitles…');
        startStream(Math.floor((video.currentTime || 0) * 1000));
      } else setupPreviewText(video.currentTime || 0);
    } else if (id === 'off') {
      for (const track of video.textTracks) track.mode = 'disabled';
      if (wasBurn) startStream(Math.floor((video.currentTime || 0) * 1000));
    } else startStream(Math.floor((video.currentTime || 0) * 1000));
    if (!sidePanel.hidden && openPanelName === 'tracks') togglePanel('tracks');
  }

  async function startStream(resumeAtMs, stayPaused = !!pb && video.paused && !video.ended) {
    const generation = ++streamGeneration;
    if (closed) return;
    stopDiagnostics();
    stopMarkerPolling();
    hideSeekPreview();
    scrubbing = false;
    trickplayManifest = trickplayPromise = trickplayPath = null;
    skipBtn.hidden = upNextBox.hidden = true;
    stopCountdown();
    serverDiagnostics = null;
    throughputBps = 0;
    starting = true;
    resumeApplied = false;
    pendingApplyResume = null;
    try {
      statusPill.textContent = 'Starting playback…';
      statusPill.hidden = false;
      clearPreviewText();
      subtitleFeedback();
      if (hls) { hls.destroy(); hls = null; }
      if (pb?.sessionId) {
        ctx.api(`/api/video/sessions/${encodeURIComponent(pb.sessionId)}`, { method: 'DELETE' }).catch(() => {});
      }
      pb = null;
      video.pause();
      video.removeAttribute('src');
      video.load();
      const answer = await ctx.api(`/api/video/items/${encodeURIComponent(itemId)}/play`, {
        method: 'POST',
        body: { versionId, audioStreamId, subtitleStreamId, quality, startMs: resumeAtMs, caps: browserCaps() },
      });
      if (closed || generation !== streamGeneration) {
        if (answer.sessionId) ctx.api(`/api/video/sessions/${encodeURIComponent(answer.sessionId)}`, { method: 'DELETE' }).catch(() => {});
        return;
      }
      pb = answer;
      nextBtn.hidden = !pb.nextEpisode;
      stage.classList.toggle('vp-preview', isPreview());
      if (isPreview() && pb.trickplayUrl) {
        try { mediaUrl(pb.trickplayUrl); trickplayPath = pb.trickplayUrl; } catch { /* Optional thumbnails. */ }
      }
      updateChapters();
      startMarkerPolling();
      // Media and subtitles stay on our authenticated local API, including native HLS.
      const streamUrl = mediaUrl(pb.streamUrl);
      const resumeSeconds = Math.max(0, pb.startMs || 0) / 1000;
      if (resumeSeconds <= 0) {
        resumeApplied = true;
      } else {
        pendingApplyResume = () => {
          if (closed || generation !== streamGeneration) return;
          pendingApplyResume = null;
          video.currentTime = resumeSeconds;
          resumeApplied = true;
        };
      }
      if (!sidePanel.hidden && ['info', 'quality'].includes(openPanelName)) togglePanel(openPanelName, true);

      // Preview requests only the selected language; retain Plex's default-track behavior.
      video.querySelectorAll('track').forEach(t => t.remove());
      if (isPreview()) {
        setupPreviewText(resumeSeconds);
      } else {
        let defaultTrackIdx = -1;
        let addedIdx = 0;
        for (const s of (pb.subtitleTracks || [])) {
          if (!s.externalUrl || s.codec === 'ass' || s.codec === 'ssa') continue;
          const isChosen = s.id === pb.selectedSubtitleId;
          if (isChosen) defaultTrackIdx = addedIdx;
          const tr = el('track', {
            kind: 'subtitles',
            src: mediaUrl(s.externalUrl),
            srclang: s.language || 'en',
            label: s.title || s.language || 'Subtitles',
            default: isChosen,
          });
          video.appendChild(tr);
          addedIdx++;
        }
        const applySubMode = () => {
          if (closed || generation !== streamGeneration) return;
          for (let i = 0; i < video.textTracks.length; i++) {
            video.textTracks[i].mode = i === defaultTrackIdx ? 'showing' : 'disabled';
          }
        };
        applySubMode();
        video.addEventListener('loadedmetadata', applySubMode, { once: true });

      }
      updateSubtitleLabel();
      if (!sidePanel.hidden && openPanelName) togglePanel(openPanelName, true);

      if (pb.mode === 'transcode' || /\/master\.m3u8$/.test(new URL(streamUrl).pathname)) {
        if (video.canPlayType('application/vnd.apple.mpegurl')) {
          video.src = streamUrl;
        } else {
          const Hls = await ensureHls();
          if (closed || generation !== streamGeneration) return;
          if (Hls.isSupported()) {
            const authTok = ctx.token ? ctx.token() : '';
            let networkRetries = 0, mediaRetries = 0;
            hls = new Hls({
              enableWorker: true,
              ...(isPreview() && streamUrl.endsWith('/master.m3u8') ? { startLevel: -1 } : {}),
              startPosition: resumeSeconds,
              xhrSetup: (xhr, url) => {
                mediaUrl(new URL(url, location.origin).pathname);
                if (new URL(url, location.origin).origin !== location.origin) throw new Error('Invalid HLS URL');
                xhr.withCredentials = true;
                if (authTok) xhr.setRequestHeader('Authorization', 'Bearer ' + authTok);
              },
            });
            const playerHls = hls;
            // A master playlist lets Hls.js select and switch renditions automatically.
            playerHls.on(Hls.Events.FRAG_LOADED, (_, data) => {
              if (closed || generation !== streamGeneration || hls !== playerHls) return;
              const stats = data.stats || data.frag?.stats;
              const elapsed = stats?.loading?.end - stats?.loading?.start;
              if (stats?.loaded > 0 && elapsed > 0) throughputBps = stats.loaded * 8000 / elapsed;
            });
            hls.on(Hls.Events.ERROR, (_, data) => {
              if (closed || generation !== streamGeneration || hls !== playerHls || !data.fatal) return;
              if (fallbackPlayback(generation)) return;
              if (data.type === Hls.ErrorTypes.NETWORK_ERROR && networkRetries++ < 3) {
                statusPill.textContent = 'Buffering stream…';
                statusPill.hidden = false;
                hls.startLoad();
              } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR && mediaRetries++ < 1) {
                hls.recoverMediaError();
              } else {
                statusPill.textContent = `Playback error: ${data.details || data.type}`;
                statusPill.hidden = false;
              }
            });
            playerHls.loadSource(streamUrl);
            if (closed || generation !== streamGeneration) return;
            playerHls.attachMedia(video);
          } else {
            throw new Error('This browser does not support HLS playback');
          }
        }
      } else {
        video.src = streamUrl;
      }
      if (closed || generation !== streamGeneration) return;
      video.playbackRate = speed;
      if (stayPaused) {
        statusPill.hidden = true;
        setPlayerIcon(playBtn, 'play', 'Play');
        showChrome();
        return;
      }
      video.play().catch(error => {
        if (!closed && generation === streamGeneration) {
          if (error.name === 'NotSupportedError' && fallbackPlayback(generation)) return;
          statusPill.textContent = 'Press Play to start';
          statusPill.hidden = false;
          setPlayerIcon(playBtn, 'play', 'Play');
          showChrome();
        }
      });
    } catch (error) {
      if (!closed && generation === streamGeneration) {
        if (fallbackPlayback(generation)) return;
        statusPill.textContent = error.message || 'Could not start playback';
        statusPill.hidden = false;
      }
    } finally {
      if (generation === streamGeneration) starting = false;
    }
  }

  video.addEventListener('playing', () => { statusPill.hidden = true; setPlayerIcon(playBtn, 'pause', 'Pause'); showChrome(); });
  video.addEventListener('waiting', () => { statusPill.textContent = 'Buffering…'; statusPill.hidden = false; });
  video.addEventListener('play', () => { setPlayerIcon(playBtn, 'pause', 'Pause'); showChrome(); });
  video.addEventListener('pause', () => { setPlayerIcon(playBtn, 'play', 'Play'); savePosition(false); showChrome(); });
  video.addEventListener('error', () => {
    if (closed || !pb || !video.error) return;
    if (fallbackPlayback()) return;
    statusPill.textContent = 'Playback failed. Try another quality or open this title again.';
    statusPill.hidden = false;
  });
  video.addEventListener('seeking', () => updatePreviewText());
  video.addEventListener('loadedmetadata', () => { pendingApplyResume?.(); updatePreviewText(); updateChapters(); updateTimeline(); });
  video.addEventListener('durationchange', updateChapters);
  video.addEventListener('timeupdate', updateTimeline);
  function updateTimeline() {
    if (closed) return;
    updatePreviewText();
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    if (!starting && resumeApplied && pb && Math.abs(posMs - lastSavedPos) >= 1000) positionDirty = true;
    const durMs = durationMs();
    if (durMs > 0) {
      if (!scrubbing) scrub.value = String(Math.min(1000, Math.round((posMs * 1000) / durMs)));
      rail.style.setProperty('--vp-progress', `${Number(scrub.value) / 10}%`);
      elapsedEl.textContent = fmtClock(posMs);
      remEl.textContent = `-${fmtClock(Math.max(0, durMs - posMs))}`;
      scrub.setAttribute('aria-valuetext', `${fmtClock(posMs)} of ${fmtClock(durMs)}${chapterAt(posMs)?.title ? ', ' + chapterAt(posMs).title : ''}`);
    }
    if (actualEnd && video.ended) { finishScreen(); return; }
    const marker = (pb?.markers || []).find(m => posMs >= m.startMs && posMs < m.endMs && (m.type === 'intro' || m.type === 'credits' || (isPreview() && m.type === 'recap')));
    if (isPreview()) {
      if (preferences.autoSkipIntro && marker?.type === 'intro' && !video.paused && !video.seeking &&
          !skippedIntros.has(marker.startMs) && pb.chapters?.some(ch =>
            ch.startMs === marker.startMs && /^(opening|intro|opening theme|op|opening credits|title sequence|opening titles|main titles)$/i.test(ch.title.replace(/[^a-z0-9]+/gi, ' ').trim()))) {
        skippedIntros.add(marker.startMs);
        seekTo(marker.endMs / 1000);
        return;
      }
      if (preferences.autoSkipRecap && marker?.type === 'recap' && !video.paused && !video.seeking && !skippedIntros.has('recap:' + marker.startMs)) {
        skippedIntros.add('recap:' + marker.startMs);
        seekTo(marker.endMs / 1000);
        return;
      }
      if (pb?.nextEpisode && !upNextDismissed && nextWindow(posMs, durMs)) showUpNext(pb.nextEpisode);
      else upNextBox.hidden = true;
      syncCountdown();
      skipBtn.hidden = !marker || (marker.type === 'credits' && !upNextBox.hidden);
      if (marker) {
        skipBtn.textContent = marker.type === 'intro' ? 'Skip intro ›' : marker.type === 'recap' ? 'Skip recap ›' : 'Skip credits ›';
        skipBtn.onclick = () => { seekTo(marker.endMs / 1000); skipBtn.hidden = true; };
      }
      return;
    }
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
  }
  scrub.addEventListener('input', () => {
    if (starting) return;
    if (!isPreview()) {
      const dur = durationMs() / 1000;
      if (dur > 0) video.currentTime = (Number(scrub.value) / 1000) * dur;
      return;
    }
    scrubbing = true;
    showChrome();
    const ms = Number(scrub.value) * durationMs() / 1000;
    rail.style.setProperty('--vp-progress', `${Number(scrub.value) / 10}%`);
    scrub.setAttribute('aria-valuetext', `${fmtClock(ms)} of ${fmtClock(durationMs())}`);
    previewSeek(ms);
  });
  scrub.addEventListener('pointerdown', () => { if (isPreview()) showChrome(); });
  scrub.addEventListener('pointerup', () => {
    requestAnimationFrame(() => {
      if (closed || !scrubbing) return;
      scrubbing = false;
      hideSeekPreview();
      updateTimeline();
      showChrome();
    });
  });
  scrub.addEventListener('change', () => {
    if (!isPreview()) return;
    seekTo(Number(scrub.value) * durationMs() / 1000000);
    scrubbing = false;
    hideSeekPreview();
    showChrome();
  });
  scrub.addEventListener('pointercancel', () => { scrubbing = false; hideSeekPreview(); updateTimeline(); });
  scrub.addEventListener('blur', () => { scrubbing = false; hideSeekPreview(); updateTimeline(); });
  rail.addEventListener('pointermove', event => {
    if (!isPreview() || scrubbing || event.pointerType === 'touch') return;
    const bounds = scrub.getBoundingClientRect();
    const fraction = Math.max(0, Math.min(1, (event.clientX - bounds.left) / bounds.width));
    previewSeek(fraction * durationMs(), fraction);
  });
  rail.addEventListener('pointerleave', () => { if (!scrubbing) hideSeekPreview(); });
  video.addEventListener('ended', () => {
    if (starting || closed || actualEnd || !pb || !resumeApplied || durationMs() <= 0 || (durationMs() - video.currentTime * 1000) > 1500) return;
    actualEnd = true;
    void savePosition(true);
    finishScreen();
  });

  function stopCountdown(reset = true) {
    clearInterval(countdownTimer);
    countdownTimer = null;
    countdownLast = 0;
    if (reset) countdownRemaining = null;
  }
  function syncCountdown() {
    const card = endRendered ? endCard : upNextBox;
    const label = card.querySelector('.vp-next-countdown');
    if (closed || card.hidden || upNextDismissed || !preferences.autoNextEpisode || !pb?.nextEpisode) {
      stopCountdown();
      if (label) label.textContent = 'Ready when you are';
      return;
    }
    if (navigatingNext) return;
    const limit = Number(preferences.stillWatchingAfter) || 0;
    // A short remaining duration alone does not mean the story has ended.
    const ms = video.currentTime * 1000;
    const finalCredits = pb.markers?.some(m => m.type === 'credits' && m.final && ms >= m.startMs && ms < m.endMs);
    if (!actualEnd && !finalCredits) {
      stopCountdown();
      if (label) label.textContent = 'Plays after this episode';
      return;
    }
    const paused = () => document.hidden || !sidePanel.hidden || scrubbing || askingConflict || navigatingNext ||
      (video.paused && !video.ended) || (!endRendered && (topBar.contains(document.activeElement) ||
        bottomBar.contains(document.activeElement))) ||
      (card.contains(document.activeElement) && document.activeElement !== card.querySelector('button'));
    if (limit >= 2 && episodeRun + 1 >= limit && !stillPrompted) {
      if (paused()) return;
      stopCountdown();
      stillPrompted = true;
      const next = pb.nextEpisode;
      video.pause();
      card.replaceChildren(el('h3', {}, 'Still watching?'), el('p', {}, 'Continue with ' + next.title + '?'),
        el('button', { class: 'vp-pill primary', onclick: () => { episodeRun = -1; playNext(next, true); } }, 'Continue watching'),
        el('button', { class: 'vp-pill', onclick: leavePlayer }, 'Stop for now'));
      card.querySelector('button')?.focus();
      showChrome();
      return;
    }
    if (stillPrompted) return;
    if (countdownRemaining === null) countdownRemaining = Math.max(3, Math.min(30, Number(preferences.countdownSeconds) || 10)) * 1000;
    if (label) label.textContent = 'Next episode in ' + Math.ceil(countdownRemaining / 1000) + 's';
    if (!countdownTimer) {
      countdownLast = performance.now();
      countdownTimer = setInterval(() => {
        const now = performance.now(), elapsed = now - countdownLast;
        countdownLast = now;
        if (closed || upNextDismissed || card.hidden || !preferences.autoNextEpisode) { stopCountdown(); return; }
        if (paused()) {
          if (label) label.textContent = 'Autoplay paused';
          return;
        }
        countdownRemaining = Math.max(0, countdownRemaining - elapsed);
        const text = card.querySelector('.vp-next-countdown');
        if (text) text.textContent = 'Next episode in ' + Math.ceil(countdownRemaining / 1000) + 's';
        if (countdownRemaining <= 0) { stopCountdown(); playNext(pb.nextEpisode, true); }
      }, 200);
    }
  }
  async function playNext(next, automatic = false) {
    if (closed || navigatingNext || !next || unresolvedConflict) return;
    navigatingNext = true;
    stopCountdown();
    const ms = video.currentTime * 1000;
    const complete = actualEnd || pb?.markers?.some(m => m.type === 'credits' && m.final && ms >= m.startMs && ms < m.endMs);
    const raw = encodeURIComponent(next.id) + '?start=0' + (automatic ? '&autonext=1' : '');
    statusPill.hidden = false;
    statusPill.textContent = 'Loading next episode…';
    try {
      // Keep the old surface and its Back action alive until the next title is ready.
      const metadata = await Promise.all([
        ctx.api('/api/video/items/' + encodeURIComponent(next.id)),
        ctx.api('/api/video/prefs').catch(() => preferences),
        ctx.preview ? ctx.api('/api/video/profile').catch(() => ({})) : Promise.resolve({}),
      ]);
      if (closed || ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return;
      actualEnd = complete || actualEnd;
      await savePosition(true);
      if (closed || unresolvedConflict || ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return;
      try { sessionStorage.setItem('unison-episode-run', String(automatic ? episodeRun + 1 : 0)); } catch {}
      const origin = ctx.discoverFilters?.episodeOrigin;
      if (origin && origin.show === metadata[0].showId) Object.assign(origin, { id: next.id, season: next.seasonNum });
      if (!ctx.advanceEpisode) {
        close();
        location.replace('#/watch/play/' + raw);
        return;
      }
      if (!ctx.advanceEpisode(raw)) return;
      close();
      await openPlayer(raw, ctx, { host, metadata });
    } catch {
      if (!closed) {
        statusPill.textContent = 'Could not open the next episode. Select Next episode to retry.';
        const label = endCard.querySelector('.vp-next-countdown');
        if (endRendered && label) label.textContent = 'Could not load · Try again';
        upNextDismissed = true;
      }
    } finally { navigatingNext = false; }
  }

  function watchCredits() {
    upNextDismissed = true;
    stopCountdown();
    upNextBox.hidden = true;
    playBtn.focus();
    showChrome();
  }

  function showUpNext(next) {
    if (!upNextBox.hidden) return;
    if (isPreview()) {
      const autoplay = el('input', { type: 'checkbox', 'aria-label': 'Automatically play the next episode at the end' });
      autoplay.checked = !!preferences.autoNextEpisode;
      autoplay.addEventListener('change', () => {
        const enabled = autoplay.checked;
        preferences.autoNextEpisode = enabled;
        ctx.api('/api/video/profile', { method: 'PUT', body: { autoNextEpisode: enabled } }).catch(() => {});
        updateTimeline();
      });
      upNextBox.replaceChildren(
        el('div', { class: 'vp-next-eyebrow' }, 'UP NEXT', el('span', { class: 'vp-next-countdown' })),
        el('p', { class: 'vp-next-series' }, detail.showTitle || displayTitle),
        el('h3', {}, next.title),
        el('p', { class: 'vp-next-meta' }, `Season ${next.seasonNum} · Episode ${next.episodeNum}`),
        el('div', { class: 'v-ccard-actions' },
          el('button', { class: 'vp-pill primary', onclick: () => playNext(next) }, 'Play next ›'),
          el('button', { class: 'vp-pill', onclick: watchCredits }, 'Watch credits')),
        el('label', { class: 'vp-autoplay' }, autoplay, 'Play next automatically'),
      );
      upNextBox.hidden = false;
      if (stage.classList.contains('vp-idle') && sidePanel.hidden && !scrubbing && !askingConflict && !document.hidden) upNextBox.querySelector('button')?.focus();
      return;
    }
    upNextBox.replaceChildren(
      el('div', { class: 'caption' }, `UP NEXT · S${next.seasonNum} E${next.episodeNum}`),
      el('h3', {}, `${next.episodeNum}. ${next.title}`),
      el('div', { class: 'v-ccard-actions' },
        el('button', { class: 'btn primary', onclick: () => playNext(next) }, 'Play Next'),
        el('button', { class: 'btn outline', onclick: watchCredits }, 'Watch Credits'),
      ),
    );
    upNextBox.hidden = false;
  }

  let openPanelName = null;
  function stopDiagnostics() {
    clearTimeout(diagnosticsTimer);
    diagnosticsTimer = null;
    diagnosticsGeneration++;
  }
  function diagnosticsOpen() {
    return !closed && isPreview() && openPanelName === 'info' && !sidePanel.hidden;
  }
  function updateDiagnostics() {
    if (!diagnosticsOpen() || !infoUI) return;
    const i = pb.playbackInfo;
    const d = serverDiagnostics || {};
    const positive = value => Number.isFinite(value) && value > 0;
    const available = value => Number.isFinite(value) && value >= 0;
    const rate = value => `${(value / 1000000).toFixed(2)} Mbps`;
    const set = (key, value) => {
      const row = infoUI.rows[key];
      row.label.hidden = row.value.hidden = value === null || value === undefined || value === '';
      row.value.textContent = value ?? '';
    };
    infoUI.mode.textContent = { direct: 'Direct Play', remux: 'Remux', audio: 'Audio conversion', transcode: 'Video transcode' }[d.mode || i.mode] || 'Playback';
    const adaptive = d.adaptive ?? /\/master\.m3u8$/.test(new URL(pb.streamUrl, location.origin).pathname);
    infoUI.badge.textContent = adaptive ? 'Adaptive' : 'Original / fixed';
    set('resolution', video.videoWidth && video.videoHeight ? `${video.videoWidth} × ${video.videoHeight}` : 'Waiting for video');
    let buffer = 0;
    const at = video.currentTime || 0;
    for (let n = 0; n < video.buffered.length; n++) {
      if (video.buffered.start(n) <= at && video.buffered.end(n) >= at) buffer = video.buffered.end(n) - at;
    }
    set('buffer', `${buffer.toFixed(1)} s`);
    const frames = video.getVideoPlaybackQuality?.();
    const dropped = frames?.droppedVideoFrames ?? video.webkitDroppedFrameCount;
    const total = frames?.totalVideoFrames ?? video.webkitDecodedFrameCount;
    set('frames', available(dropped) ? `${dropped.toLocaleString()}${positive(total) ? ` / ${total.toLocaleString()}` : ''}` : null);
    const bandwidth = positive(hls?.bandwidthEstimate) ? hls.bandwidthEstimate : throughputBps;
    set('throughput', positive(bandwidth) ? rate(bandwidth) : null);
    set('player', hls ? (adaptive ? 'HLS · automatic levels' : 'HLS') : adaptive ? 'Native HLS' : 'Browser media');
    set('engine', d.engine);
    set('rendition', d.rendition);
    set('encoder', typeof d.active === 'boolean' && (d.mode || i.mode) === 'transcode' ? (d.active ? 'Working' : 'Idle') : null);
    set('bitrate', positive(d.bitrateKbps) ? rate(d.bitrateKbps * 1000) : null);
    set('segment', positive(d.segmentMs) ? `${d.segmentMs.toLocaleString()} ms` : null);
    set('speed', positive(d.speedX) ? `${d.speedX.toFixed(2)}×` : null);
    set('switches', available(d.switches) ? String(d.switches) : null);
    set('fallbacks', available(d.fallbacks) ? String(d.fallbacks) : null);
    set('gpuEncode', available(d.gpuEncodePct) ? `${d.gpuEncodePct}%` : null);
    set('gpuDecode', available(d.gpuDecodePct) ? `${d.gpuDecodePct}%` : null);
    set('gpuMemory', available(d.gpuMemoryMiB) ? `${d.gpuMemoryMiB.toLocaleString()}${positive(d.gpuTotalMiB) ? ` / ${d.gpuTotalMiB.toLocaleString()}` : ''} MiB` : null);
    set('gpuTemp', available(d.gpuTempC) ? `${d.gpuTempC} °C` : null);
    infoUI.gpu.hidden = !['gpuEncodePct', 'gpuDecodePct', 'gpuMemoryMiB', 'gpuTempC'].some(key => available(d[key]));
    set('source', [i.videoCodec?.toUpperCase(), i.resolution, i.hdr].filter(Boolean).join(' · '));
    set('audio', [i.audioCodec?.toUpperCase(), positive(i.audioChannels) ? `${i.audioChannels} ch` : null].filter(Boolean).join(' · '));
    set('subtitles', selectedSubtitle() ? (i.subtitleMode === 'burn' ? 'Burned into video' : 'Browser captions · WebVTT') : 'Off');
    set('reason', i.reason);
  }
  function startDiagnostics() {
    stopDiagnostics();
    if (!diagnosticsOpen() || !pb.sessionId) return;
    const ticket = diagnosticsGeneration;
    const sessionId = pb.sessionId;
    const current = () => ticket === diagnosticsGeneration && diagnosticsOpen() && pb.sessionId === sessionId;
    const poll = async () => {
      if (!current()) return;
      updateDiagnostics();
      try {
        const data = await ctx.api('/api/video/sessions/' + encodeURIComponent(pb.sessionId) + '/diagnostics');
        if (!current()) return;
        serverDiagnostics = data;
        infoUI.status.textContent = 'Live · refreshes every 3 seconds';
      } catch {
        if (!current()) return;
        serverDiagnostics = null;
        infoUI.status.textContent = 'Server diagnostics unavailable · retrying';
      }
      if (!current()) return;
      updateDiagnostics();
      diagnosticsTimer = setTimeout(poll, 3000);
    };
    void poll();
  }
  function previewInfo() {
    if (!infoUI || !sidePanel.contains(infoUI.root)) {
      const rows = {};
      const group = (title, entries, note) => {
        const list = el('dl', { class: 'vp-info' });
        for (const [key, label] of entries) {
          rows[key] = { label: el('dt', { hidden: true }, label), value: el('dd', { hidden: true }) };
          list.append(rows[key].label, rows[key].value);
        }
        return el('section', { class: 'vp-diagnostic-section' }, el('h4', {}, title), note ? el('p', { class: 'vp-diagnostic-note' }, note) : null, list);
      };
      const mode = el('strong', { class: 'vp-diagnostic-mode' });
      const badge = el('span', { class: 'vp-diagnostic-badge' });
      const status = el('p', { class: 'vp-diagnostic-note', role: 'status' }, 'Connecting to server diagnostics…');
      const gpu = group('Server GPU', [['gpuEncode', 'Encode'], ['gpuDecode', 'Decode'], ['gpuMemory', 'Memory'], ['gpuTemp', 'Temperature']], 'GPU-wide usage across all sessions');
      const root = el('div', { class: 'vp-diagnostics' },
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Playback Info'), el('button', { class: 'vp-pill', onclick: () => togglePanel('info') }, 'Done')),
        el('div', { class: 'vp-diagnostic-summary' }, mode, badge), status,
        group('Client · playing now', [['resolution', 'Resolution'], ['buffer', 'Buffer ahead'], ['frames', 'Dropped frames'], ['throughput', 'Network estimate'], ['player', 'Player']]),
        group('Server · delivery', [['engine', 'Engine'], ['rendition', 'Rendition'], ['encoder', 'Encoder'], ['bitrate', 'Bitrate'], ['segment', 'Last segment'], ['speed', 'Encode speed'], ['switches', 'Switches'], ['fallbacks', 'Fallbacks']]),
        gpu,
        group('Stream & tracks', [['source', 'Video'], ['audio', 'Audio'], ['subtitles', 'Subtitles'], ['reason', 'Decision']]));
      infoUI = { root, rows, mode, badge, status, gpu };
      sidePanel.replaceChildren(root);
    }
    updateDiagnostics();
    startDiagnostics();
  }
  function togglePanel(name, refresh = false) {
    stopDiagnostics();
    if (!refresh && openPanelName === name && !sidePanel.hidden) {
      sidePanel.hidden = true;
      openPanelName = null;
      moreBtn.setAttribute('aria-expanded', 'false');
      ccBtn.setAttribute('aria-expanded', 'false');
      (name === 'tracks' ? ccBtn : moreBtn).focus();
      showChrome();
      if (actualEnd && video.ended) finishScreen();
      return;
    }
    const previous = openPanelName;
    openPanelName = name;
    sidePanel.hidden = false;
    ccBtn.setAttribute('aria-expanded', String(name === 'tracks'));
    moreBtn.setAttribute('aria-expanded', String(name !== 'tracks'));
    showChrome();
    queueMicrotask(() => {
      if (closed || sidePanel.hidden || openPanelName !== name) return;
      const choices = [...sidePanel.querySelectorAll('button')].filter(btn => !btn.hidden && !btn.disabled);
      const prior = name === 'more' && { chapters: chaptersBtn, info: infoBtn, quality: qualBtn }[previous];
      const target = choices.includes(prior) ? prior : choices.find(btn => btn.classList.contains('on')) || choices[1] || choices[0];
      target?.focus();
    });
    if (name === 'more') {
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'More options'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        chaptersBtn, qualBtn,
        el('button', { class: 'vp-choice', onclick: () => { togglePanel(name); seekTo(0); } }, 'Restart'),
        infoBtn,
      );
      return;
    }
    if (name === 'chapters' && isPreview()) {
      const current = chapterAt(video.currentTime * 1000);
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Chapters'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('p', { class: 'vp-panel-note' }, 'Find your place in the story.'),
        ...chapters().map((chapter, index) => el('button', {
          class: `vp-choice vp-chapter-choice ${chapter === current ? 'on' : ''}`,
          'aria-label': `${chapter.title || 'Chapter ' + (index + 1)}, ${fmtClock(chapter.startMs)}`,
          'aria-current': chapter === current ? 'true' : 'false',
          onclick: () => { seekTo(chapter.startMs / 1000); togglePanel(name); },
        }, el('span', { class: 'vp-chapter-number' }, String(index + 1).padStart(2, '0')),
        el('span', {}, chapter.title || `Chapter ${index + 1}`), el('span', { class: 'vp-chapter-time' }, fmtClock(chapter.startMs)))),
      );
      return;
    }
    if (name === 'info' && isPreview()) { previewInfo(); return; }
    if (name === 'info') {
      if (!pb?.playbackInfo) {
        sidePanel.replaceChildren(
          el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Playback Info'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
          el('p', { class: 'muted' }, 'Loading playback info…'),
        );
        return;
      }
      const i = pb.playbackInfo;
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Playback Info'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('dl', { class: 'vp-info' },
          el('dt', {}, 'Mode'), el('dd', {}, isPreview() ? playbackModeLabel() : (i.mode === 'direct' ? 'Direct Play' : `Transcode (${i.backend})`)),
          el('dt', {}, 'Reason'), el('dd', {}, i.reason),
          el('dt', {}, 'Video'), el('dd', {}, `${(i.videoCodec || '').toUpperCase()} · ${i.resolution} ${i.hdr || ''}`),
          el('dt', {}, 'Audio'), el('dd', {}, `${(i.audioCodec || '').toUpperCase()} (${i.audioChannels} ch)`),
          el('dt', {}, 'Subtitles'), el('dd', {}, isPreview() ? (selectedSubtitle() ? (i.subtitleMode === 'burn' ? 'Burned into video' : 'WebVTT · browser captions') : 'Off') : i.subtitleMode),
          el('dt', {}, 'Bitrate'), el('dd', {}, i.bitrateKbps ? `${(i.bitrateKbps / 1000).toFixed(2)} Mbps` : '—'),
        ),
      );
    } else if (name === 'tracks') {
      if (!pb) {
        sidePanel.replaceChildren(
          el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Audio & Subtitles'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
          el('p', { class: 'muted' }, 'Loading audio & subtitle tracks…'),
        );
        return;
      }
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Audio & Subtitles'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('div', { class: 'caption' }, 'AUDIO'),
        ...(pb.audioTracks || []).map(a => el('button', {
          class: `vp-choice ${(audioStreamId || pb.selectedAudioId) === a.id ? 'on' : ''}`,
          onclick: () => { audioStreamId = a.id; startStream(Math.floor((video.currentTime || 0) * 1000)); togglePanel(name); },
        }, a.title || a.language || a.codec)),
        el('div', { class: 'caption', style: 'margin-top:12px' }, 'SUBTITLES'),
        el('button', {
          class: `vp-choice ${(isPreview() ? !selectedSubtitle() : subtitleStreamId === 'off') ? 'on' : ''}`,
          onclick: () => chooseSubtitle('off'),
        }, 'Off'),
        ...(isPreview() && !pb.subtitleTracks?.length
          ? [el('p', { class: 'muted' }, 'No subtitle tracks found for this file.')] : []),
        ...(pb.subtitleTracks || []).map(s => el('button', {
          class: `vp-choice ${(subtitleStreamId ?? pb.selectedSubtitleId) === s.id ? 'on' : ''}`,
          onclick: () => chooseSubtitle(s.id),
        }, (s.title || s.language || s.codec) + (isPreview() && !isWebText(s) ? ' · burns into video' : ''))),
      );
    } else if (name === 'quality') {
      const qualities = pb?.playbackInfo?.backend === 'preview'
        ? [['original', 'Auto (prefer original)'], ['adaptive', 'Adaptive · adjusts to your connection'], ['1080p', '1080p'], ['720p', '720p'], ['480p', '480p']]
        : [['original', 'Original (Direct Play)'], ['1080p', '1080p · 8 Mbps'], ['720p', '720p · 4 Mbps'], ['480p', '480p · 1.5 Mbps']];
      sidePanel.replaceChildren(
        el('div', { class: 'vp-panel-head' }, el('h3', {}, 'Quality & Speed'), el('button', { class: 'vp-pill', onclick: () => togglePanel(name) }, 'Done')),
        el('div', { class: 'caption' }, 'QUALITY'),
        ...qualities.map(([k, l]) =>
          el('button', {
            class: `vp-choice ${quality === k ? 'on' : ''}`,
            'aria-pressed': String(quality === k),
            onclick: () => { quality = k; qualBtn.textContent = qualityLabel(); startStream(Math.floor((video.currentTime || 0) * 1000)); togglePanel(name); },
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
    if (closed || starting || !resumeApplied || !pb) return;
    if (ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return;
    if (!force && unresolvedConflict) return;
    if (isPreview() && actualEnd && completionSent) return positionQueue;
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || detail.durationMs || 0)));
    if (!force && Math.abs(posMs - lastSavedPos) < 3000) return;
    const prevSavedPos = lastSavedPos;
    lastSavedPos = posMs;
    const ended = isPreview() && actualEnd;
    const finished = isPreview() ? (actualEnd || !!(detail.place?.finished || detail.place?.watched)) : undefined;
    if (ended) completionSent = true;
    try {
      const saved = await (positionQueue = positionQueue.catch(() => {}).then(() => {
        if (closed || ctx.isSuppressed?.() || (ctx.token && ctx.token() !== openedToken)) return null;
        const q = !force && Number.isFinite(lastServerUpdated) && lastServerUpdated >= 0 ? `?base=${lastServerUpdated}` : '';
        return ctx.api(`/api/video/items/${encodeURIComponent(itemId)}/position${q}`, {
          method: 'PUT', body: { positionMs: posMs, durationMs: durMs, ...(finished === undefined ? {} : { finished }) },
        });
      }));
      if (!saved || closed) return;
      if (ended) detail.place = { ...detail.place, finished: true };
      if (saved?.updated) lastServerUpdated = saved.updated;
      positionDirty = false;
      unresolvedConflict = false;
    } catch (err) {
      lastSavedPos = prevSavedPos;
      if (ended) completionSent = false;
      if (closed) return;
      if (err?.status === 409 && err?.body?.place) {
        const remote = err.body.place;
        unresolvedConflict = true;
        if (Math.abs(remote.positionMs - posMs) > 120000) {
          if (askingConflict) return;
          askingConflict = true;
          video.pause();
          try {
            const choice = await ctx.askConflict(displayTitle, fmtClock(remote.positionMs), fmtClock(posMs), remote.deviceName || '');
            if (closed) return;
            if (choice === true) {
              lastServerUpdated = remote.updated || lastServerUpdated;
              lastSavedPos = remote.positionMs;
              positionDirty = false;
              unresolvedConflict = false;
              video.currentTime = remote.positionMs / 1000;
              video.play().catch(() => {});
            } else if (choice === false) {
              lastServerUpdated = remote.updated || lastServerUpdated;
              unresolvedConflict = false;
              await savePosition(true);
              if (closed) return;
              video.play().catch(() => {});
            }
            // choice === null (Escape / dismissed): stay paused with unresolvedConflict = true and do not overwrite.
          } finally {
            askingConflict = false;
          }
        } else {
          lastServerUpdated = remote.updated || lastServerUpdated;
          unresolvedConflict = false;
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

  let lastControl = playBtn;
  bottomBar.addEventListener('focusin', e => {
    if (e.target.tagName === 'BUTTON') lastControl = e.target;
  });
  function onKey(e) {
    if (typeof document !== 'undefined' && document.querySelector?.('dialog[open]')) return;
    if (e.key === 'Escape' && !sidePanel.hidden) {
      e.preventDefault();
      togglePanel(['tracks', 'more'].includes(openPanelName) ? openPanelName : 'more');
      return;
    }
    const scope = !sidePanel.hidden ? sidePanel : !endCard.hidden ? endCard :
      !upNextBox.hidden && upNextBox.contains(e.target) ? upNextBox : null;
    if (scope) {
      if (e.key === 'Escape') {
        e.preventDefault();
        if (scope === upNextBox) {
          watchCredits();
        } else leavePlayer();
        return;
      }
      if (['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Tab', 'Home', 'End'].includes(e.key)) {
        e.preventDefault();
        const choices = [...scope.querySelectorAll('button, input')].filter(node => !node.hidden && !node.disabled);
        const dir = e.key === 'Tab' ? (e.shiftKey ? -1 : 1) : ['ArrowLeft', 'ArrowUp'].includes(e.key) ? -1 : 1;
        const index = choices.indexOf(e.target);
        const destination = e.key === 'Home' ? 0 : e.key === 'End' ? choices.length - 1 :
          (index + dir + choices.length) % choices.length;
        choices[destination]?.focus();
      }
      return;
    }
    // A focused button belongs to a row. Left and Right seek only on the timeline or video.
    if (['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(e.key) && e.target !== volume) {
      const top = topBar.contains(e.target);
      const bottom = bottomBar.contains(e.target);
      const vertical = e.key === 'ArrowUp' || e.key === 'ArrowDown';
      if (vertical && (!e.target || !/input|textarea|select/i.test(e.target.tagName) || e.target === scrub)) {
        e.preventDefault();
        const up = e.key === 'ArrowUp';
        const between = !upNextBox.hidden ? upNextBox.querySelector('button') : !skipBtn.hidden ? skipBtn : null;
        const target = top ? (up ? e.target : between || scrub)
          : e.target === scrub ? (up ? between || backBtn : lastControl.hidden ? playBtn : lastControl)
          : bottom ? (up ? scrub : e.target)
          : e.target === skipBtn ? (up ? backBtn : scrub)
          : between || (up ? playBtn : scrub);
        target.focus();
        return;
      }
      if (!vertical && (top || bottom) && e.target !== scrub) {
        const buttons = [...(top ? topBar : bottomBar).querySelectorAll('button')].filter(b => !b.hidden && !b.disabled);
        const i = buttons.indexOf(e.target);
        if (i >= 0) {
          e.preventDefault();
          buttons[i + (e.key === 'ArrowLeft' ? -1 : 1)]?.focus();
          return;
        }
      }
    }
    if (e.target === scrub && ['ArrowLeft', 'ArrowRight'].includes(e.key)) {
      e.preventDefault();
      seekBy((e.key === 'ArrowLeft' ? -1 : 1) * (e.shiftKey ? 30 : 10));
      return;
    }
    if (e.target && /input|textarea|select/i.test(e.target.tagName)) return;
    if ((e.code === 'Space' || e.key === 'Enter') && e.target?.closest('button,a')) return;
    if (e.code === 'Space' || e.key === 'k' || e.key === 'K') { e.preventDefault(); togglePlay(); }
    else if (e.key === 'ArrowLeft' || e.key === 'j' || e.key === 'J') { e.preventDefault(); seekBy(e.shiftKey ? -30 : -10); }
    else if (e.key === 'ArrowRight' || e.key === 'l' || e.key === 'L') { e.preventDefault(); seekBy(e.shiftKey ? 30 : 10); }
    else if (e.key === 'f' || e.key === 'F') { e.preventDefault(); toggleFullscreen(); }
    else if (e.key === 'm' || e.key === 'M') { e.preventDefault(); video.muted = !video.muted; }
    else if (e.key === 'c' || e.key === 'C') {
      e.preventDefault();
      if (isPreview()) { togglePanel('tracks'); return; }
      const tracks = Array.from(video.textTracks || []);
      const anyOn = tracks.some(t => t.mode === 'showing');
      tracks.forEach((t, idx) => { t.mode = !anyOn && idx === 0 ? 'showing' : 'disabled'; });
    }
    else if (e.key === 'i' || e.key === 'I') { e.preventDefault(); togglePanel('info'); }
    else if ((e.key === 'h' || e.key === 'H') && chapters().length) { e.preventDefault(); togglePanel('chapters'); }
    else if (e.key === 'Escape') {
      if (!sidePanel.hidden) togglePanel(openPanelName);
      else leavePlayer();
    }
  }
  document.addEventListener('keydown', onKey);
  const onPageHide = () => close();
  window.addEventListener('pagehide', onPageHide);

  function close(skipSave = false) {
    if (closed) return;
    closed = true;
    unregister?.();
    streamGeneration++;
    pendingApplyResume = null;
    ctx.closeConflict?.();
    stopDiagnostics();
    stopMarkerPolling();
    hideSeekPreview();
    clearPreviewText();
    clearTimeout(hideTimer);
    clearInterval(hbTimer);
    stopCountdown();
    document.removeEventListener('keydown', onKey);
    window.removeEventListener('pagehide', onPageHide);
    const tokenMatches = !ctx.token || ctx.token() === openedToken;
    const allowSave = !skipSave && !ctx.isSuppressed?.() && tokenMatches;
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor(((video.duration && isFinite(video.duration)) ? video.duration * 1000 : (pb?.durationMs || 0)));
    const changedSinceSave = positionDirty || Math.abs(posMs - lastSavedPos) >= 1000;
    if (allowSave && !starting && resumeApplied && pb && !unresolvedConflict && changedSinceSave && posMs > 0 && !(isPreview() && actualEnd && completionSent)) {
      const q = Number.isFinite(lastServerUpdated) && lastServerUpdated >= 0 ? `?base=${lastServerUpdated}` : '';
      ctx.sendKeepalive(`/api/video/items/${encodeURIComponent(itemId)}/position${q}`, {
        method: 'POST', body: JSON.stringify({ positionMs: posMs, durationMs: durMs,
          ...(isPreview() ? { finished: actualEnd || !!(detail.place?.finished || detail.place?.watched) } : {}),
        }),
      }, openedToken);
    }
    if (allowSave && pb?.sessionId) ctx.api(`/api/video/sessions/${encodeURIComponent(pb.sessionId)}`, { method: 'DELETE' }).catch(() => {});
    if (hls) { hls.destroy(); hls = null; }
    video.pause();
    video.removeAttribute('src');
    video.load();
  }

  activePlayer = { close };
  unregister = ctx.onLeave(close);
  await startStream(startMs);
}
